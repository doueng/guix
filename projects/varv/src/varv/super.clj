(ns varv.super
  "The super-agent controller: `varv super serve`. Commands arrive on a loopback
  socket as one EDN line each with a token, are run through the store as one
  transaction, and the dispatcher drains the outbox into varv mailboxes. `call!`
  is the client every surface and Worker uses."
  (:require [varv.sysenv :as sysenv]
            [babashka.fs :as fs]
            [varv.biogate :as biogate]
            [varv.facts :as facts]
            [varv.heavy :as heavy]
            [varv.inbox :as inbox]
            [varv.conversation :as conversation]
            [varv.runs :as runs]
            [varv.super.client :as client :refer [call! data-dir new-id super-dir]]
            [varv.super.final :as final]
            [varv.super.host :as host]
            [varv.super.lock :as lock]
            [varv.super.merge-train :as merge-train]
            [varv.super.model :as model]
            [varv.super.notify :as notify]
            [varv.super.process :as process]
            [varv.super.sessions :as sessions]
            [varv.super.skill-review :as skill-review]
            [varv.super.store :as store]
            [varv.super.vents :as vents]
            [varv.super.workspace :as workspace]
            [varv.version :as version]
            [varv.wake :as wake]
            [varv.workflow :as workflow]
            [bencode.core :as bencode]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.net ServerSocket Socket InetAddress]
           [java.security MessageDigest SecureRandom]))

(defn- sha256 [^String s]
  (let [d (.digest (MessageDigest/getInstance "SHA-256") (.getBytes s "UTF-8"))]
    (apply str (map #(format "%02x" %) d))))

(defn- now-ms [c]
  ((or (:now c) #(System/currentTimeMillis))))

(defn- now-inst [c]
  (java.time.Instant/ofEpochMilli (long (now-ms c))))

(defn- next-id [c]
  ((or (:new-id c) new-id)))

(defn- new-token
  ([] (new-token nil))
  ([rng]
   (let [b (if (fn? rng)
             (rng 24)
             (let [arr (byte-array 24)]
               (.nextBytes ^java.util.Random (or rng (SecureRandom.)) arr)
               arr))]
     (apply str (map #(format "%02x" (bit-and 0xff (int %))) b)))))

(defn- default-http-post! [port body]
  (with-open [sock (Socket. "127.0.0.1" (int port))
              out (io/writer (.getOutputStream sock))]
    (.write out (str "POST / HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Length: " (count body) "\r\n\r\n" body))
    (.flush out)))

(defn notify-views!
  "Tell every Inbox view registered under DIR to reload its rows, and the hooks
  of this process, such as the website's stream. A port that refuses the
  connection is forgotten."
  ([dir] (notify-views! dir default-http-post!))
  ([dir http-post!]
   (let [post! (or http-post! default-http-post!)]
     (client/changed! dir)
     (doseq [f (when (fs/exists? (client/listeners-dir dir))
                 (sort-by str (fs/list-dir (client/listeners-dir dir))))]
       ;; Another process may forget a view between the listing and the read.
       (try (when-let [port (parse-long (str/trim (slurp (str f))))] (post! port "changed"))
            (catch java.io.IOException _ (fs/delete-if-exists f)))))))

(defn- shown
  "STATE without what no view shows: delivery outbox, counters, tokens,
  timers, notifications, Worker jobs/effects, health timestamps, and
  per-event thread :updated-at stamps (real visible changes update thread
  fields, workers, asks, replies or followups)."
  [state]
  (-> (dissoc state :notified :outbox :counters :tokens :timers)
      (update :threads update-vals #(dissoc % :updated-at))
      (update :workers update-vals
              #(-> (dissoc % :jobs :effects)
                   (cond-> (:health %) (update :health dissoc :at :since))))))

(defn- mirror-changes!
  "Tell C's :mirror! of CHANGES (varv.facts/super-changes). super.db is the
  record and the facts a copy of it, so a mirror that fails costs only its facts."
  [{:keys [mirror!]} changes]
  (when mirror!
    (try (doseq [change (changes)] (mirror! change))
         (catch Throwable e (binding [*out* *err*] (println "varv super: mirroring facts failed:" (ex-message e)))))))

(defn- run!
  "Commit COMMAND for PRINCIPAL on controller C. Serialized: the controller is
  the single writer. A commit that changed what the Inbox views show reloads
  them; a health pass that found nothing new does not."
  [{:keys [db state dir] :as c} principal command]
  (let [[before r] (locking db
                     (let [before @state
                           r (store/commit! db before principal command)]
                       (reset! state (:state r))
                       ;; Under the lock, so the facts change in commit order.
                       (mirror-changes! c #(facts/super-changes before (:state r)))
                       [before r]))]
    (when-not (:repeat? r)
      ;; A new commit may owe a send, a cancel or a timer: the dispatcher looks now.
      (some-> (:wake c) wake/poke!)
      (when-not (= (shown before) (shown (:state r)))
        (if-let [nv (:notify-views! c)]
          (nv dir)
          (notify-views! dir (:http-post c)))))
    r))

(defn- policy
  "The controller's policy over the defaults: its :policy when given, else
  ~/.config/varv/policy.edn."
  [c]
  (merge model/default-policy
         (or (:policy c)
             (let [f (client/policy-file)]
               (when (fs/exists? f) (edn/read-string (slurp (str f))))))))

(defn wf-start!
  "The wf run for WORKER in WORKSPACE, its brief as the task."
  [workspace {:keys [workflow brief check bench repro]}]
  (workflow/start! workflow {:cwd workspace :task brief :check check :bench bench :repro repro}))

(defn wf-close!
  "Close wf run WF-RUN of a Worker that ended in STATE for REASON: a run still
  active or blocked is abandoned with the reason, so it is nobody's default
  run. A run that is done, abandoned or was never written stays as it is."
  [{:keys [wf-run state reason]}]
  (when (fs/exists? (fs/path (workflow/state-root) wf-run "journal.edn"))
    (when (#{:active :blocked} (:status (workflow/status wf-run)))
      (workflow/abandon! wf-run (str "its Worker ended " (name state) (when-not (str/blank? reason) (str ": " reason)))))))

(defn wf-status
  "The status of wf run WF-RUN, :active, :blocked, :done or :abandoned, or nil
  when it was never written."
  [wf-run]
  (when (fs/exists? (fs/path (workflow/state-root) wf-run "journal.edn"))
    (:status (workflow/status wf-run))))

(defn open!
  "The Worker's session in the host: a varv session on the
  Worker's conversation in its jj workspace, with its token and wf run in the
  session's environment, named after the thread, its MODEL as VARV_MODEL, and
  low effort for :quick/:investigation workflows unless EFFORT overrides it.
  Returns the session's name."
  [{:keys [workspace thread worker title conversation token wf-run model workflow effort]}]
  (let [eff (or effort (when (#{:investigation :quick} (some-> workflow keyword)) "low"))]
    (host/call! :open
                {:conversation conversation :dir workspace :title (str thread " " title)
                 :env (cond-> {"VARV_SUPER_TOKEN" token "WF_RUN" wf-run "VARV_ROLE" "worker"
                               "JJ_OP_USERNAME" (workspace/op-user thread worker)
                               "ZIG_GLOBAL_CACHE_DIR" (or (sysenv/getenv "ZIG_GLOBAL_CACHE_DIR")
                                                          (str (fs/path (or (sysenv/getenv "XDG_CACHE_HOME")
                                                                            (fs/path (fs/home) ".cache"))
                                                                        "zig")))}
                        model (assoc "VARV_MODEL" model)
                        eff (assoc "VARV_EFFORT" (name eff)))})))

(defn release!
  "Move the live session of CONVERSATION out of its workspace into DIR,
  so deleting the workspace cannot leave it stuck busy. Returns its buffer name,
  or nil when none runs."
  [{:keys [conversation dir]}]
  (host/call! :release {:conversation conversation :dir dir}))

(declare run! promote!)

(defn- launch-steps! [{:keys [dir state launch] :as c} w token]
  (let [{:keys [workspace! wf-start! open!]} launch
        t (get-in @state [:threads (:thread w)])
        workspace (workspace! dir (assoc w :title (:title t)))
        conversation (conversation/dir (:conversations c) (str "super-" (:id w)))
        _ (fs/create-dirs conversation)
        wf-run (or (:wf-run w) (wf-start! workspace w))
        _ (run! c :controller {:id (str "prepared-" (:id w)) :command :worker-prepared!
                                :args {:worker (:id w) :workspace workspace :wf-run wf-run
                                       :conversation (fs/file-name conversation) :started-at (now-ms c)}})]
    ;; Cancelled or finished while the workspace was made: its end owes the
    ;; cleanup now, and no session opens for it.
    (when (= :starting (get-in @state [:workers (:id w) :state]))
      (let [buffer (open! {:repo (:repo w) :workspace workspace :thread (:thread w) :worker (:id w) :title (:title t) :model (:model w)
                           :workflow (:workflow w) :effort (:effort w)
                           :conversation (fs/file-name conversation) :token token :wf-run wf-run})]
        (when (= :starting (get-in @state [:workers (:id w) :state]))
          (let [wf-brief (try (str/trim (workflow/format-status (workflow/status wf-run)))
                              (catch Exception _ nil))]
            (run! c :controller {:id (str "running-" (:id w)) :command :worker-running!
                                 :args (cond-> {:started-at (now-ms c) :worker (:id w) :conversation (fs/file-name conversation)
                                                :wf-run wf-run :workspace workspace :buffer buffer}
                                         (seq wf-brief) (assoc :wf-brief wf-brief))})))))))

(defn- launch!
  "The side effects that make Worker W a process, then the commit that records
  them. Each step is idempotent by the Worker's name, so a repeat after a crash
  reuses what exists. A step that throws fails the Worker with its reason, so it
  frees its slot and its thread shows why, and the caller still gets the error,
  except a session that could not open because the host is down: that Worker waits."
  [c w token]
  (swap! (:launching c) conj (:id w))
  (try (launch-steps! c w token)
       (catch Exception e
         (if (and (= :no-host (:error (ex-data e))) (not ((get-in c [:launch :host-up?]))))
           (binding [*out* *err*] (println "varv super:" (:id w) "waits for the host:" (ex-message e)))
           (do (run! c :controller {:id (str "launch-failed-" (:id w)) :command :finish-worker!
                                    :args {:worker (:id w) :state-after :failed :reason (str "Launch failed: " (ex-message e))}})
               (promote! c)
               (throw e))))
       (finally (swap! (:launching c) disj (:id w)))))

(defn- promote!
  "Start the next queued Worker that may run now, if any. Choosing it, moving
  it to :starting and issuing its token is one commit, so two
  callers at once never launch the same Worker or pass a :workers limit."
  [{:keys [state] :as c}]
  (let [t (new-token (:rng c))]
    (when-let [id (:result (run! c :controller {:id (str "promote-" (sha256 t)) :command :promote-worker!
                                                 :token-hash (sha256 t) :policy (policy c)}))]
      (launch! c (get-in @state [:workers id]) t)
      id)))

(defn- promote-all!
  "Start queued Workers until none may start now, as after a health pass or an
  archive that freed slots. A failed launch fails only that Worker."
  [{:keys [state] :as c}]
  (loop [n (count (filter #(= :queued (:state %)) (vals (:workers @state))))]
    (when (and (pos? n)
               (try (promote! c)
                    (catch Exception e
                      (binding [*out* *err*] (println "varv super: promotion failed:" (ex-message e)))
                      true)))
      (recur (dec n)))))

(defn- expand-home [path]
  (let [p (str path)]
    (if (str/starts-with? p "~/") (str (fs/path (fs/home) (subs p 2))) p)))

(defn- listed-projects
  "Policy :projects with ~ expanded in :repo."
  [c]
  (into {} (for [[n p] (:projects (policy c))] [(name n) (update p :repo expand-home)])))

(defn- retired-standalone-map
  "Map of normalized legacy standalone repo path -> [project-name project-entry]
  for listed monorepo projects (those with :subdir), e.g.
  \"/home/engstrand/projects/segel\" -> [\"segel\" {:repo \"/home/engstrand/guix\" :subdir \"projects/segel\" ...}].
  Computed as (fs/path (fs/parent (:repo p)) (:subdir p)) so it works for both
  ~/guix -> ~/projects/<name> and temp-dir test layouts."
  [listed]
  (into {}
        (for [[n p] listed
              :when (and (:subdir p) (:repo p))
              :let [current (str (fs/normalize (:repo p)))
                    parent (fs/parent current)]
              :when parent
              :let [legacy (str (fs/normalize (fs/path parent (:subdir p))))]
              :when (not= legacy current)]
          [legacy [n p]])))

(defn projects
  "The repositories Workers can start in, by name: policy :projects, with ~
  expanded, then every other repository a Worker has used and that still
  exists, named after its folder, with that Worker's check. A listed project
  wins over a used one. A used repository that was moved, retired into the
  monorepo, or removed drops out, so its old name cannot bring back an empty
  or stale standalone repository at its old path."
  [c]
  (let [listed (listed-projects c)
        retired (retired-standalone-map listed)
        listed-repos (set (map (comp str fs/normalize :repo) (vals listed)))
        used (->> (vals (:workers @(:state c)))
                  (filter #(some-> (:repo %) fs/exists?))
                  (sort-by (comp model/id-order :id))
                  (remove #(let [r (str (fs/normalize (:repo %)))]
                             (or (listed-repos r) (contains? retired r))))
                  (map (fn [w] [(str (fs/file-name (:repo w))) {:repo (:repo w) :check (:check w) :used true}]))
                  (into {}))]
    (merge used listed)))

(defn- quick-workflow-model
  "Policy's :quick-model when WORKFLOW is :investigation or :quick and that
  model is allowed by :worker-models, so read-only research and small scoped
  fixes use Sonnet instead of burning top-tier Opus quota."
  [pol workflow]
  (when (and (#{:investigation :quick} (some-> workflow keyword))
             (:quick-model pol)
             (some #{(:quick-model pol)} (:worker-models pol)))
    (:quick-model pol)))

(defn- resolve-start
  "ARGS of start-worker! with what they leave out filled in, so a thread and a
  brief are enough to continue a thread. :project names a project, which brings
  its :repo and :check; an unknown name is refused with the known ones. Without
  one, the thread's last Worker brings its :repo, :check and :bench — unless that
  Worker's repo has since been retired into the monorepo in policy :projects, in
  which case it migrates automatically to the listed monorepo project. An
  explicit :repo pointing at a retired standalone checkout is refused. A :repo
  that is a known project's brings that project's :check. What ARGS name always
  wins. A last Worker's repo that no longer exists is refused rather than made
  anew, so a moved project is named again instead of returning empty at its old
  path."
  [c {:keys [thread project] :as args}]
  (let [listed (listed-projects c)
        retired (retired-standalone-map listed)
        all (projects c)
        last-w (->> (vals (:workers @(:state c))) (filter #(= thread (:thread %))) (sort-by (comp model/id-order :id)) last)
        p (when project
            (or (get all (name project))
                (throw (ex-info (str "no project " (pr-str (name project)) "; known: " (str/join ", " (sort (keys all))))
                                {:error :no-such-project :projects (vec (sort (keys all)))}))))
        _ (when (and (not p) (:repo args))
            (when-let [[pname lp] (get retired (str (fs/normalize (expand-home (:repo args)))))]
              (throw (ex-info (str "repo " (:repo args) " moved into the monorepo; use :project " (pr-str pname)
                                   " (" (:repo lp) ", subdir " (:subdir lp) ")")
                              {:error :retired-repo :repo (:repo args) :project pname :target (:repo lp) :subdir (:subdir lp)}))))
        migrated-last (when (and (not p) (not (:repo args)) last-w)
                        (or (some-> (:repo last-w) expand-home fs/normalize str retired)
                            (when-let [lp (some-> (:project last-w) listed)]
                              (when (not= (str (fs/normalize (:repo lp)))
                                          (some-> (:repo last-w) expand-home fs/normalize str))
                                [(:project last-w) lp]))))
        from (cond p (cond-> (select-keys p [:repo :check :subdir])
                       project (assoc :project (name project)))
                   migrated-last (let [[pname lp] migrated-last]
                                   (assoc (select-keys lp [:repo :check :subdir]) :project pname))
                   (and last-w (or (nil? (:repo args)) (= (:repo args) (:repo last-w)))) (select-keys last-w [:repo :check :bench :subdir :project]))
        _ (when (and (not p) (not (:repo args)) (:repo from) (not (fs/exists? (:repo from))))
            (throw (ex-info (str "thread " thread "'s last repo " (:repo from) " is gone; name a :project or :repo")
                            {:error :no-such-repo :repo (:repo from)})))
        args (merge (select-keys last-w [:workflow]) from (dissoc args :project))
        known (when-let [r (:repo args)]
                (when-not (:subdir args)
                  (some #(when (and (not (:subdir %)) (= (str (fs/normalize r)) (str (fs/normalize (:repo %))))) %) (vals all))))
        qm (when-not (:model args) (quick-workflow-model (policy c) (:workflow args)))]
    (cond-> args
      (and (not (:check args)) (:check known)) (assoc :check (:check known))
      qm (assoc :model qm))))

(defn- start-command
  "Start-worker! CMD as the controller commits it, with a new token: its
  args resolved, the workflow's requirements and the policy. Returns [cmd token]."
  [c cmd]
  (let [{:keys [args] :as cmd} (update cmd :args #(resolve-start c %))
        t (new-token (:rng c))
        requires (try (:requires (workflow/load-workflow (:workflow args)))
                      (catch Exception _ (throw (ex-info (str "unknown workflow " (pr-str (:workflow args))) {:error :unknown-workflow}))))]
    [(assoc cmd :token-hash (sha256 t) :policy (policy c) :requires requires) t]))

(defn- start-worker*
  "Commit start-worker! CMD for PRINCIPAL with the workflow's requirements and
  the policy, launch the Worker unless it queued or this is a repeat, and return
  its result with where it runs."
  [c principal cmd]
  (let [[cmd t] (start-command c cmd)
        r (run! c principal cmd)
        w (get-in @(:state c) [:workers (:id (:result r))])]
    (when (and (not (:repeat? r)) (= :starting (:state w)))
      (launch! c w t))
    (merge (:result r) (select-keys (get-in @(:state c) [:workers (:id (:result r))]) [:state :workspace :buffer :conversation :wf-run]))))

(defn- accept*
  "Accept follow-ups for PRINCIPAL: one Worker takes the items CMD's :ids
  name, on :thread or else a new thread linked to the one they came from,
  with a brief built from them (model/accept-plan). Its repo and check come
  from the source thread's last Worker unless :project or :repo say otherwise.
  Low/medium follow-ups with a check default to the lightweight :quick workflow
  (no verify.md or separate Opus review), while :high items default to :change;
  all-:low accepts also use policy's :quick-model when allowed in :worker-models.
  The start records the items accepted in the same commit, so a refused start
  accepts nothing; a new thread and its start are first decided on a copy of
  the state, so a start the model would refuse makes no empty thread. Returns
  the start's result with its :thread."
  [c principal {:keys [id args] :as cmd}]
  (let [st @(:state c)
        {:keys [ids source title brief]} (model/accept-plan st (:ids args) (:brief args))
        fs (map #(get-in st [:followups %]) ids)
        small? (not-any? #(= :high (:severity %)) fs)
        all-low? (every? #(= :low (:severity %)) fs)
        pol (policy c)
        quick-model (when (and all-low? (nil? (:model args)) (:quick-model pol)
                               (some #{(:quick-model pol)} (:worker-models pol)))
                      (:quick-model pol))
        ;; What the source thread's last Worker or the named project brings.
        base (dissoc (resolve-start c (merge (select-keys args [:project :repo :check :model]) {:thread source})) :thread)
        ;; Low/medium follow-ups with a check take :quick; :high takes :change; without a check, the source's workflow.
        workflow (or (some-> (:workflow args) keyword)
                     (if (:check base) (if small? :quick :change) (or (:workflow base) :change)))
        start (fn [thread] (assoc cmd :command :start-worker!
                                  :args (cond-> (merge base {:workflow workflow :thread thread :brief brief :accepts ids} (select-keys args [:for]))
                                          quick-model (assoc :model quick-model))))
        thread-cmd {:id (str id "-thread") :command :thread! :args {:title title :parent source}}]
    (when-not (:thread args)
      ;; The seq only orders, so a provisional one past every event will do.
      (let [{:keys [events result]} (model/decide st principal thread-cmd)
            st' (reduce model/fold st (map-indexed (fn [i e] (assoc e :seq (+ Integer/MAX_VALUE i) :at (str (now-inst c)) :v (model/version-of (:kind e)))) events))]
        (model/decide st' principal (first (start-command c (start result))))))
    (let [thread (or (:thread args) (:result (run! c principal thread-cmd)))]
      (assoc (start-worker* c principal (start thread)) :thread thread))))

(defn- reopen!
  "Open resumed Worker WORKER's buffer on its conversation and wf run with
  its new TOKEN, for the command with id ID. A buffer that does not open is an
  error, and the Worker shows as ended again on the next health pass."
  [{:keys [state launch] :as c} worker token id]
  (let [w (get-in @state [:workers worker])
        buffer ((:open! launch) {:repo (:repo w) :workspace (:workspace w) :thread (:thread w) :worker (:id w) :model (:model w)
                                 :title (get-in @state [:threads (:thread w) :title])
                                 :conversation (:conversation w) :token token :wf-run (:wf-run w)})]
    (run! c :controller {:id (str "resumed-" id) :command :worker-prepared! :args {:worker worker :buffer buffer}})))

(defn- resume*
  "Commit resume! CMD for PRINCIPAL, then reopen the Worker's buffer unless
  its session lives and a usage limit only paused it. Returns the Worker's id."
  [c principal cmd]
  (let [st @(:state c)
        w (get-in st [:workers (get-in st [:threads (get-in cmd [:args :thread]) :worker])])
        live? (and w (not (model/session-ended? w)))
        t (new-token (:rng c))
        r (run! c principal (assoc cmd :token-hash (sha256 t) :policy (policy c)))]
    (when-not (or live? (:repeat? r)) (reopen! c (:result r) t (:id cmd)))
    (:result r)))

(defn- steer*
  "Commit steer! CMD for PRINCIPAL. When it resumed a Worker whose session
  ended, reopen its buffer, which then takes the steering text."
  [c principal cmd]
  (let [t (new-token (:rng c))
        r (run! c principal (assoc cmd :token-hash (sha256 t) :policy (policy c)))]
    (when (and (:resumed (:result r)) (not (:repeat? r))) (reopen! c (:worker (:result r)) t (:id cmd)))
    (:result r)))

(defn- answer*
  "Commit reply! or approve! CMD for PRINCIPAL. When it resumed a Worker
  whose session ended, which issues the fresh token, reopen its buffer, which
  then reads the reply."
  [c principal cmd]
  (let [t (new-token (:rng c))
        r (run! c principal (assoc cmd :token-hash (sha256 t)))]
    (when-let [[_ worker] (and (not (:repeat? r)) (get-in (:state r) [:tokens (sha256 t) :principal]))]
      (reopen! c worker t (:id cmd)))
    (:result r)))

(defn- principal-of [state token]
  (when (string? token)
    (let [t (get-in state [:tokens (sha256 token)])]
      (when (and t (not (:revoked t))) (:principal t)))))

(defn evidence-sha
  "sha256 of wf run ID's evidence under ROOT (the wf state root): each file's
  path under the evidence directory and its bytes, in path order. \"none\" for a
  Worker without a wf run, whose approval then binds to the revision alone."
  [root id]
  (if-not id
    "none"
    (let [root (fs/path root id "evidence")
          md (MessageDigest/getInstance "SHA-256")]
      (doseq [f (sort-by str (filter fs/regular-file? (fs/glob root "**")))]
        (.update md (.getBytes (str (fs/relativize root f) "\n") "UTF-8"))
        (.update md (fs/read-all-bytes f)))
      (apply str (map #(format "%02x" %) (.digest md))))))

(defn- final-worker
  "Thread T's latest Worker when it may have a last message (finished or
  waiting on a stopping ask, with a conversation), or nil."
  [st t]
  (let [w (get-in st [:workers (or (:worker t) (peek (:history t)))])]
    (when (and (:conversation w) (#{:done :failed :cancelled :waiting} (model/shown-state st w)))
      w)))

(defn- final-of
  "The last message of the latest Worker of thread T in ST, as {:worker
  :text :preview}, once that Worker's turn is over: it finished, or waits on
  a stopped ask. A Worker still in its turn, or one that never ran, has none."
  [{:keys [conversations]} st t]
  (when-let [w (final-worker st t)]
    (let [dir (conversation/dir conversations (:conversation w))]
      (when-let [{:keys [text preview]} (and (fs/exists? dir) (final/entry (conversation/root dir)))]
        {:worker (:id w) :text text :preview preview}))))

(defn- with-final
  "Thread row T with its latest Worker's last message: :final-from and a
  one-line :final-preview, and with FULL the whole text as :final."
  [c st full t]
  (if-let [{:keys [worker text preview]} (final-of c st t)]
    (cond-> (assoc t :final-from worker :final-preview preview)
      full (assoc :final text))
    t))

(defn- with-final-marker
  "Thread row T with only :final-from from in-memory Worker state (no disk
  reads), so split views know whether to show a detail placeholder while
  fetching the selected thread."
  [st t]
  (if-let [w (final-worker st t)]
    (assoc t :final-from (:id w))
    t))

(defn- sections-with-final
  "SECTIONS with each row's last message: a preview by default, the whole text
  outside Archived when FINAL is :full (outline view), or only :final-from
  without disk reads when FINAL is :none (split view)."
  [c st sections final]
  (vec (for [{:keys [section] :as s} sections]
         (update s :threads
                 #(mapv (if (= :none final)
                          (partial with-final-marker st)
                          (partial with-final c st (and (= :full final) (not= :archived section))))
                        %)))))

(defn vents-file
  "The log of harness problems Workers and the Router report with super-vent!
  (varv.super.vents)."
  [c]
  (vents/log-file (:dir c)))

(defn- principal-name [c principal]
  (let [[kind id] (if (vector? principal) principal [principal])]
    [(or id (name kind)) (when (= :worker kind) (get-in @(:state c) [:workers id :thread]))]))

(defn- vent!
  "Record PRINCIPAL's report ARGS (vents/report) and return its vent, a new one or
  the open one it repeats."
  [c principal args]
  (let [[from thread] (principal-name c principal)
        vent (vents/append! (:dir c) (cond-> (merge {:at (str (now-inst c)) :from from} (vents/report args)) thread (assoc :thread thread)))]
    ;; A new vent may make a skill review due.
    (some-> (:wake c) wake/poke!)
    vent))

(defn- read-command
  "Reads never write and need no command id."
  [{:keys [db state] :as c} {:keys [command args]}]
  (let [st @state]
    (case command
      :health (into {} (map (fn [[id w]] [id (cond-> (:health w) (#{:done :cancelled} (:state w)) (assoc :classification :done) (= :failed (:state w)) (assoc :classification :needs-human))]) (:workers st)))
      :threads (model/threads-view st args)
      :thread (let [{:keys [id events]} args
                    t (some->> (get-in st [:threads id]) (model/thread-view st))
                    of (fn [kind order] (vec (sort-by order (keep #(when (= id (:thread %)) (model/linked st kind (:id %))) (vals (kind st))))))]
                (when t
                  (cond-> (assoc (with-final c st true t) :asks (of :asks :seq) :replies (of :replies :seq) :workers (of :workers :generation)
                                 :followups (model/followups-view st {:thread id :now ((:now c))}))
                    events (assoc :events (locking db (store/events db 0 id))))))
      :followups (model/followups-view st (assoc args :now ((:now c))))
      ;; Under the commit lock, so a read never sees a transaction's events before it commits.
      :events (locking db (store/events db (or (:after args) 0) (:thread args)))
      :cursor (locking db (store/last-seq db))
      :ask (model/linked st :asks (:id args))
      :reply (model/linked st :replies (:id args))
      :worker (model/linked st :workers (:id args))
      :projects (projects c)
      :vents (vents/listing (:dir c) args)
      :machine @(:machine c)
      :sections (let [now ((:now c))
                      sections (model/sections st now)
                      {held :sections fresh :fresh} (when (:shown args) (model/hold (:shown args) sections))
                      base (or held sections)
                      lim (:limit args)
                      inc-arch? (not (false? (:include-archived args)))
                      compact? (boolean (:compact args))
                      trimmed (if (or lim (not inc-arch?))
                                (vec (for [{:keys [section threads] :as s} base]
                                       (cond
                                         (and (= :archived section) (not inc-arch?))
                                         (assoc s :threads [] :total (count threads) :more (pos? (count threads)))
                                         (and lim (#{:quiet :archived} section) (> (count threads) lim))
                                         (assoc s :threads (subvec threads 0 lim) :total (count threads) :more true)
                                         :else
                                         (assoc s :total (count threads) :more false))))
                                base)]
                  (cond-> {:sections (sections-with-final c st trimmed (:final args))
                           :badge (model/badge sections)
                           :needs-you (model/needs-you sections)
                           :backlog (model/backlog-followups st now)
                           :fresh (or fresh 0)
                           ;; The page must tell a Router that is off for good from one that is only down.
                           :router (if (false? (:router-enabled (policy c)))
                                     {:enabled false}
                                     (model/router-view st))}
                    (not compact?) (assoc :machine @(:machine c) :order (model/order sections))
                    compact? (assoc :vents-open (vents/open-count (:dir c)))))
      ::unknown)))

(declare reconcile! ensure-router! conversation-root conversation-jobs override-budget!)

(def ^:private land-lock (Object.))

(defn- merge-check-for
  "Pre-land :merge-check command for Worker W from policy :projects, or nil when
  merge train is not configured. Prefers an exact :project match (critical when
  multiple monorepo projects share :repo), then falls back to :repo match
  preferring a root entry without :subdir."
  [c w]
  (when-let [repo (:repo w)]
    (let [pol (policy c)]
      (when-not (false? (:merge-train pol))
        (let [projs (:projects pol)
              by-project (when-let [pname (:project w)]
                           (let [p (or (get projs pname) (get projs (name pname)))]
                             (when (and (:merge-check p) (not (false? (:merge-train p))))
                               (:merge-check p))))]
          (or by-project
              (let [norm (fn [p] (try (str (fs/real-path (fs/expand-home p))) (catch Exception _ (str (fs/normalize (fs/expand-home p))))))
                    target (norm repo)
                    matches (for [[_ {:keys [repo merge-check merge-train subdir]}] projs
                                  :when (and repo merge-check (not (false? merge-train)) (= target (norm repo)))]
                              {:cmd merge-check :root? (nil? subdir)})]
                (:cmd (or (first (filter :root? matches)) (first matches))))))))))

(defn- land-worker!
  "Land the revision of the Worker that CMD, a :done finish by PRINCIPAL, ends,
  before the finish is committed, so a refusal leaves it running.
  Returns what land! returns, or nil when there is nothing to land."
  [{:keys [state launch] :as c} principal cmd]
  (let [st @state
        {:keys [worker onto]} (:args (model/authorize st principal cmd))
        w (get-in st [:workers worker])]
    (when (and (:workspace w) (fs/exists? (:workspace w)) (not (#{:done :failed :cancelled} (:state w))))
      ((:land! launch) {:workspace (:workspace w) :onto onto :thread (:thread w) :landed (workspace/landed-ids st (:repo w))}))))

(defn- advance-worker!
  "After Worker WORKER landed TIP, move the user's working copy onto it with
  advance!. When it stays, the thread gets a milestone saying why and how to
  take the work, so the user decides. Called under land-lock."
  [{:keys [state launch] :as c} worker tip]
  (let [{:keys [repo thread]} (get-in @state [:workers worker])
        r ((:advance! launch) {:repo repo :tip tip :move (:move-working-copy (policy c))})]
    (when-let [text (workspace/kept-milestone {:worker worker :repo repo :tip tip} r)]
      (run! c :owner {:id (str "kept-" worker) :command :milestone! :args {:thread thread :text text :news true}}))
    r))

(defn- stop-jobs!
  "Stop the detached jobs of Worker WORKER that are still running, now that it
  ended, each marked exited 137. Jobs whose identity cannot be verified are
  left alone."
  [{:keys [state] :as c} worker]
  (when-let [conversation (get-in @state [:workers worker :conversation])]
    (doseq [j (conversation-jobs c conversation)
            :when (and (= :running (:state j)) (process/stop-job! j))]
      (spit (str (:base j) ".exit") "137\n"))))

(defn- release-session!
  "Move Worker W's session out of its workspace before the workspace goes. Its
  transcript outlives the Worker, so the person can still read it, and a session
  whose directory is deleted stays busy forever. With the host down there is no
  session to move, so a failure is logged and the retire goes on."
  [{:keys [launch]} w]
  (when (:conversation w)
    (try ((:release! launch) {:conversation (:conversation w)
                              :dir (str (if (some-> (:repo w) fs/directory?) (:repo w) (fs/home)))})
         (catch Exception e (binding [*out* *err*] (println "varv super: releasing" (:id w) "failed:" (ex-message e)))))))

(defn- known-repos
  "The checkouts Worker W may have added a workspace to: its own and each project's in the policy."
  [c w]
  (->> (cons (:repo w) (map :repo (vals (:projects (policy c)))))
       (keep #(when % (let [p (fs/expand-home %)] (when (fs/exists? p) (str (fs/real-path p))))))
       distinct vec))

(defn- retire-worker!
  "Remove Worker WORKER's workspace, and the scratch ones it added in /tmp, when
  it is retirable?, keeping work that did not land under a bookmark. When the Worker finished :done, promote its
  warm build caches into the rolling Btrfs cache pool before removing it."
  [{:keys [state launch] :as c} worker]
  (let [st @state
        w (get-in st [:workers worker])]
    (when (and (:workspace w) (workspace/retirable? st w))
      (release-session! c w)
      (when (= :done (:state w))
        (workspace/save-warm-cache! (:repo w) (:workspace w)))
      ((:retire! launch) (assoc w :keep? (not= :done (:state w)) :scratch-repos (known-repos c w))))))

(defn- effect!
  "Run effect KIND that finished Worker W owes. Each can run again after a
  crash: a stopped job, a closed run, a working copy already on the tip and a
  workspace already gone are all left as they are."
  [{:keys [launch] :as c} w kind]
  (case kind
    :stop-jobs (stop-jobs! c (:id w))
    :close-wf ((:wf-close! launch) (select-keys w [:id :wf-run :state :reason]))
    :advance (advance-worker! c (:id w) (:landed w))
    :retire (retire-worker! c (:id w))))

(defn- settle!
  "Run what finished Workers still owe (model/obligations), in order, and
  record each under a fixed id, effect-<worker>-<kind> when done, so a repeat
  records nothing twice. A Worker's first failure logs to stderr and ends its
  pass; the next health pass tries again. Under land-lock, since an effect
  moves the person's working copy."
  [{:keys [state] :as c}]
  (locking land-lock
    (doseq [id (keep #(when (:owes %) (:id %)) (vals (:workers @state)))]
      (loop []
        (let [st @state
              w (get-in st [:workers id])]
          (when-let [kind (first (model/obligations st w))]
            (when (try (effect! c w kind)
                       (run! c :controller {:id (str "effect-" id "-" (name kind)) :command :effect-done! :args {:worker id :kind kind}})
                       true
                       (catch Exception e
                         (binding [*out* *err*] (println "varv super:" (name kind) "of" id "failed:" (ex-message e)))
                         false))
              (recur))))))))

(defn- sweep!
  "The workspace directories under DIR/workspaces that no live Worker owns, as
  {:workspace :worker :state :repo}. With CONFIRM, each is retired as its
  Worker's finish would have been, work off the line kept under a bookmark."
  [{:keys [dir state launch] :as c} confirm]
  (let [st @state]
    (vec (for [{d :workspace :as row} (workspace/orphans dir st)
               :let [w (get-in st [:workers (:worker row)])]]
           (if confirm
             (do (when w (release-session! c w))
                 (assoc row :bookmark ((:retire! launch) {:repo (:repo row) :workspace d :keep? (not= :done (:state w))})))
             row)))))

(defn- land-queued!
  "Take Worker ID's landing queued by event SEQ through the merge train and end
  it: the Worker finishes, or gets mail saying what stopped it. A controller
  that is stopping leaves a failure unrecorded, since stopping may have killed
  the check; the next one lands it again."
  [{:keys [dir state launch stopped] :as c} id seq]
  (let [w (get-in @state [:workers id])
        landed-ids #(workspace/landed-ids @state (:repo w))
        landing {:super-dir dir :repo (:repo w) :workspace (:workspace w) :thread (:thread w)
                 :onto (get-in w [:landing :onto]) :landed (landed-ids) :landed-fn landed-ids
                 :wanted? #(model/landing? @state id seq) :land-lock land-lock}
        outcome (try (let [l (if-let [mc (merge-check-for c w)]
                               (merge-train/enqueue-and-land! (assoc landing :merge-check mc
                                                                     :worker-check (:check w)
                                                                     :builder-check (get-in (policy c) [:builder-checks mc])))
                               ;; The policy dropped its merge check since.
                               (locking land-lock ((:land! launch) landing)))]
                       (if (:conflicts l) {:failed (:todo l)} {:landed (:landed l)}))
                     (catch Exception e {:failed (or (ex-message e) (str e))}))]
    (when-not (and (:failed outcome) @stopped)
      (locking land-lock
        (run! c :controller {:id (str "landing-" id "-" seq) :command :landing-ended! :args (merge {:worker id :seq seq} outcome)}))
      (when-not (:failed outcome)
        (settle! c)
        (promote! c)))))

(defn- drive-landings!
  "Give each queued landing a thread of its own, once. Each counts as in
  flight, so the controller does not restart on new code under a running check."
  [{:keys [state landings in-flight] :as c}]
  (doseq [w (vals (:workers @state))
          :let [id (:id w) seq (get-in w [:landing :seq])]
          :when seq
          :let [[before _] (swap-vals! landings conj [id seq])]
          :when (not (before [id seq]))]
    (swap! in-flight inc)
    (doto (Thread. (fn []
                     (try (land-queued! c id seq)
                          (catch Throwable e (binding [*out* *err*] (println "varv super: landing" id "failed:" (ex-message e))))
                          (finally (swap! in-flight dec)))))
      (.setDaemon true) (.start))))

(defn- merge-train?
  "Whether the :done finish of Worker W with ARGS has commits that wait for a
  merge check. Throws what stops them from landing, so the Worker hears it at once."
  [{:keys [state launch] :as c} w args]
  (boolean
   (and (str/blank? (:override args))
        (= (:land! launch) workspace/land!)
        (:workspace w) (fs/exists? (:workspace w))
        (not (#{:done :failed :cancelled} (:state w)))
        (merge-check-for c w)
        (seq (:commits (workspace/unlanded {:workspace (:workspace w) :onto (:onto args)
                                            :landed (workspace/landed-ids @state (:repo w))}))))))

(defn- finish*
  "Finish the Worker that CMD names for PRINCIPAL. A :done finish lands its
  revision first, under land-lock with the commit, so the next landing sees this
  one, and moves the user's working copy onto it. A landing that left conflicts
  commits nothing and returns them, so the Worker resolves them and finishes
  again. Then settle! runs what its end owes and a queued Worker may take its
  slot. A revision that needs a merge check, which takes longer than a caller
  can wait, is queued instead: that returns model/landing-queued, as does a
  repeat, and drive-landings! finishes the Worker later."
  [c principal cmd]
  ;; A Worker's finish without its follow-up list, or a :done one past a wf
  ;; run that has not passed its gates or with open vents its brief cites, is
  ;; refused before landing, so it lands nothing. The run's status goes to decide* as data.
  (let [st @(:state c)
        w (get-in st [:workers (:worker (:args (model/authorize st principal cmd)))])
        run (:wf-run w)
        ;; :queue? is finish*'s own word to decide*, never a caller's.
        {:keys [args] :as cmd} (-> (update cmd :args dissoc :queue?)
                                   (assoc-in [:args :wf-status] (when run ((:wf-status (:launch c)) run))))
        done? (= :done (keyword (:state-after args)))]
    (if (and done? (:landing w) (str/blank? (:override args)))
      (model/landing-queued (:id w))
      (let [_ (model/finish-followups! principal args)
            _ (model/landing-gate! principal (assoc args :wf-run run) (model/override-approval st (:id w)))
            _ (vents/landing-gate! (:dir c) principal w args)
            queue? (and done? (merge-train? c w args))
            r (cond queue? (run! c principal (assoc-in cmd [:args :queue?] true))
                    done? (locking land-lock
                            (let [l (land-worker! c principal cmd)]
                              (if (:conflicts l)
                                {:conflicts (select-keys l [:conflicts :todo])}
                                (run! c principal (assoc-in cmd [:args :landed] (:landed l))))))
                    :else (run! c principal cmd))]
        (cond (:conflicts r) (:conflicts r)
              queue? (do (drive-landings! c) (:result r))
              :else (do (settle! c)
                        (when-not (:repeat? r) (promote! c))
                        (:result r)))))))

(defn- review-ask-guard
  "Refuse ask ARGS from WORKER when it is the live skill review run's Worker
  and the ask breaks the reviewer's rules (skill-review/ask-refusal)."
  [{:keys [dir] :as c} st worker args]
  (when (and worker (= worker (:worker (skill-review/live-run (skill-review/runs dir)))))
    (let [opened (count (filter #(= worker (:worker %)) (vals (:asks st))))]
      (when-let [why (skill-review/ask-refusal (skill-review/limits (policy c)) opened args)]
        (throw (ex-info why {:error :invalid :field :ask}))))))

(defn handle
  "The response for one request map on controller C."
  [c {:keys [token id command args]}]
  (try
    (if (= :poke (keyword command))
      ;; Unauthenticated: it only asks for a dispatcher pass, which reads what changed.
      (do (some-> (:wake c) wake/poke!) {:ok true})
      (let [principal (or (principal-of @(:state c) token) (throw (ex-info "unauthorized" {:error :unauthorized})))
            command (keyword command)
            read (read-command c {:command command :args args})]
        (if (not= ::unknown read)
          {:ok read}
          (let [cmd {:id (or id (next-id c)) :command command :args (or args {}) :policy (policy c)}]
            (case command
              :register-router!
              (let [t (new-token (:rng c))
                    r (run! c principal (assoc cmd :token-hash (sha256 t)))]
                {:ok (cond-> (:result r) (not (:repeat? r)) (assoc :token t))})
              :start-worker! {:ok (start-worker* c principal cmd)}
              :accept-followups!
              (if (#{:owner :router} principal)
                {:ok (accept* c principal cmd)}
                {:error :forbidden :message "only the person or the Router accepts follow-ups"})
              :resume! {:ok (resume* c principal cmd)}
              :steer! {:ok (steer* c principal cmd)}
              :cancel!
              (let [r (run! c principal cmd)]
                (reconcile! c)
                (settle! c)
                {:ok (:result r)})
              :archive!
              (let [r (run! c principal cmd)]
                (doseq [w (vals (:workers @(:state c))) :when (and (= (:thread args) (:thread w)) (not (:owes w)))]
                  (try (retire-worker! c (:id w))
                       (catch Exception e (binding [*out* *err*] (println "varv super: retiring" (:id w) "failed:" (ex-message e))))))
                (settle! c)
                (promote-all! c)
                {:ok (:result r)})
              :sweep!
              (if (= :owner principal)
                {:ok (sweep! c (:confirm args))}
                {:error :forbidden :message "only the owner sweeps workspaces"})
              (:ask! :approve!)
              (let [st @(:state c)
                    worker (if (= :ask! command)
                             (or (when (vector? principal) (second principal)) (get-in st [:threads (:thread args) :worker]))
                             (get-in st [:asks (:ask args) :worker]))
                    sha (evidence-sha (or (:wf-root c) (workflow/state-root)) (get-in st [:workers worker :wf-run]))
                    _ (when (= :ask! command) (review-ask-guard c st worker args))
                    cmd (if (= :ask! command)
                          (cond-> cmd (= :review (keyword (:kind args))) (assoc-in [:args :evidence-sha] sha))
                          (assoc-in cmd [:args :current-sha] sha))]
                {:ok (if (= :ask! command) (:result (run! c principal cmd)) (answer* c principal cmd))})
              :reply! {:ok (answer* c principal cmd)}
              :finish-worker! {:ok (finish* c principal cmd)}
              :vent! {:ok (vent! c principal args)}
              :override-budget! {:ok (override-budget! c principal args)}
              :close-vent! {:ok (vents/close! (:dir c) (first (principal-name c principal)) args)}
              {:ok (:result (run! c principal cmd))})))))
    (catch clojure.lang.ExceptionInfo e
      {:error (or (:error (ex-data e)) :failed) :message (ex-message e) :data (dissoc (ex-data e) :error)})
    (catch Exception e
      {:error :failed :message (ex-message e)})))

(defn- ensure-owner-token!
  "The owner's token, from <dir>/token when the store still knows it, else a
  new one issued and written there, readable by the user only."
  [{:keys [dir state] :as c}]
  (let [f (fs/path dir "token")
        known (when (fs/exists? f) (str/trim (slurp (str f))))]
    (if (= :owner (principal-of @state known))
      known
      (let [t (new-token (:rng c))]
        (run! c :controller {:id (str "token-" (sha256 t)) :command :issue-token! :token-hash (sha256 t) :args {:principal :owner}})
        ;; Created owner-only before the token is written, so it is never readable by others.
        (fs/delete-if-exists f)
        (fs/create-file f {:posix-file-permissions "rw-------"})
        (spit (str f) t)
        t))))

(defn- serve-client [c ^Socket sock]
  (with-open [sock sock
              in (io/reader (.getInputStream sock))
              out (io/writer (.getOutputStream sock))]
    (let [line (.readLine in)
          response (try (handle c (edn/read-string line))
                        (catch Exception e {:error :bad-request :message (ex-message e)}))]
      (.write out (pr-str response))
      (.write out "\n")
      (.flush out))))

(defn- conversation-root [{:keys [conversations]} id]
  (let [dir (conversation/dir conversations id)]
    (if (fs/exists? dir) (conversation/root dir) dir)))

(defn- repl-dirs
  "Where conversation ID's REPL may keep repl.port and jobs/. A REPL writes
  them where it started and keeps running when its session continues, so
  that can be any conversation in the chain."
  [c id]
  (conversation/chain (conversation-root c id)))

(defn- conversation-jobs [c id]
  (into [] (mapcat process/jobs) (repl-dirs c id)))

(defn- read-job-tail
  "Last N lines (capped at MAX-CHARS) of log file PATH, or nil when absent/empty.
  Strips embedded NUL bytes that sparse/binary logs can leave behind."
  [path n max-chars]
  (when (fs/exists? path)
    (try
      (let [txt (str/replace (slurp path) "\u0000" "")
            lines (take-last n (str/split-lines txt))
            joined (str/trim (str/join "\n" lines))]
        (when-not (str/blank? joined)
          (if (> (count joined) max-chars)
            (str "…\n" (subs joined (- (count joined) max-chars)))
            joined)))
      (catch Exception _ nil))))

(defn observe-jobs!
  "Rediscover completed detached jobs from their durable exit markers. Running
  jobs are left alone. No execution is launched here, including after restart.
  The event and its outbox row commit together with a stable worker/job id.
  Includes a compact log tail so Workers woken from an async yield can act on
  pass/fail output immediately without an extra turn."
  [{:keys [state] :as c}]
  (doseq [w (vals (:workers @state))
          :when (and (:conversation w) (= :working (:state w)))
          dir (repl-dirs c (:conversation w))
          f (fs/glob (conversation/file dir :jobs) "*.exit")
          :let [job (str/replace (fs/file-name f) #"\.exit$" "")
                base (fs/path (fs/parent f) job)]
          :when (and (not (get-in w [:jobs job])) (fs/exists? (str base ".cmd")))
          :let [exit (try (parse-long (str/trim (slurp (str f))))
                          (catch java.io.IOException _ nil))
                waiting-until (some-> (process/read-text (str base ".waiting")) parse-long)]
          :when (and (some? exit) (not (and waiting-until (< (now-ms c) waiting-until))))
          :let [seen (fs/exists? (str base ".seen"))
                tail (when-not seen
                       (let [out-t (read-job-tail (str base ".log") (if (zero? exit) 8 30) 2800)
                             err-t (read-job-tail (str base ".err") 15 1000)]
                         (str/join "\n" (remove str/blank? [out-t err-t]))))]]
    (run! c :controller {:id (str "job-exited-" (pr-str [(:id w) job])) :command :job-exited!
                         :args (cond-> {:worker (:id w) :job job :exit exit :log (str base ".log") :seen seen}
                                 (not (str/blank? tail)) (assoc :tail tail))})))

(defn end-session!
  "Tell the host that CONVERSATION's Worker ended, so it ends its session
  and never starts it again (T55)."
  [{:keys [conversation]}]
  (host/call! :end {:conversation conversation}))

(defn sweep-host!
  "Have the host end the sessions of the Workers that ended,
whose conversations are ENDED, cancel leftover mailbox timers and drop old
ended Workers' buffers. Returns {:shells-ended :timers-swept :mail-timers
:buffers-dropped}, :mail-timers being the mailbox timers still running (T163)."
  [ended]
  (let [[shells swept watching dropped] (host/call! :sweep {:ended (vec ended)})]
    {:shells-ended shells :timers-swept swept :mail-timers watching :buffers-dropped dropped}))

(def session-io
  "How the controller reads and ends sessions; a test passes its own as :sessions."
  {:live sessions/live :kill! sessions/kill! :end! end-session! :machine sessions/machine :sweep! sweep-host!})

(def stub-session-io
  "The sessions of a controller whose launch opens none (a stub :open!, as
  tests and Tern's e2e start): none live, and no host to sweep, so a
  throwaway controller never lists, reaps or sweeps the person's (T265)."
  (assoc session-io :live (constantly []) :sweep! nil))

(defn- session-agents
  "Each conversation of SESSIONS to its announced session, from agent.json."
  [c sessions]
  (into {} (keep #(when-let [a (inbox/agent (conversation-root c (:conversation %)))] [(:conversation %) a])) sessions))

(defn- reap!
  "End session S of a Worker that ended: the host first, so it does not
  respawn, then its process group. Returns whether it is gone."
  [{:keys [sessions]} s]
  (try ((:end! sessions) s)
       (catch Exception e (binding [*out* *err*] (println "varv super: the host did not end" (:conversation s) "-" (ex-message e)))))
  (let [gone ((:kill! sessions) s)]
    (println "varv super: reaped the session of" (:conversation s) (if gone "" "(still running)"))
    gone))

(defn- reap-sessions!
  "Kill the SESSIONS of this controller's Workers that ended, each once it is
  idle or after the grace. Returns {conversation gone?} for each it tried."
  [{:keys [state stale-since reap-grace-ms] :as c} sessions & {:keys [all?]}]
  (let [agents (session-agents c sessions)
        {:keys [kill since stale]} (sessions/plan @state sessions agents @stale-since
                                                  (now-ms c) (or reap-grace-ms sessions/default-grace-ms))
        _ (swap! stale-since #(merge (if all? (select-keys % (map :conversation stale)) %) since))
        tried (into {} (map (juxt :conversation #(boolean (reap! c %)))) kill)]
    (swap! stale-since #(apply dissoc % (keep (fn [[conversation gone]] (when gone conversation)) tried)))
    tried))

(defn observe-machine!
  "The health pass's sweep and log line: reap the sessions of Workers that
  ended, have the host end their sessions and cancel leftover mailbox timers, then
  record MemAvailable, swap used, live sessions against active Workers and
  the mailbox timers still running as a :machine-observed event, kept for varv
  super list."
  [{:keys [state sessions machine] :as c}]
  (let [live ((:live sessions))
        tried (reap-sessions! c live :all? true)
        reaped (keep (fn [[conversation gone]] (when gone conversation)) tried)
        live (remove (comp (set reaped) :conversation) live)
        ended (keep (fn [[conversation w]] (when (#{:done :failed :cancelled} (:state w)) conversation))
                    (sessions/owners @state))
        swept (when-let [sweep! (:sweep! sessions)]
                (try (sweep! ended)
                     (catch Exception e (binding [*out* *err*] (println "varv super: sweeping the host failed:" (ex-message e))))))
        report (merge ((:machine sessions))
                      (sessions/report @state live (session-agents c live) (sessions/stale @state live) reaped)
                      swept
                      {:at (now-ms c)})]
    (reset! machine report)
    (run! c :controller {:id (next-id c) :command :machine-observed! :args report})
    report))

(defn- reap-when-idle!
  "Watch the session of Worker WORKER, which just ended, and reap it once its
  turn ends, as after the Worker's super-done! and report, or after the grace.
  Stops when the session is gone or the Worker runs again."
  [{:keys [state stopped] :as c} worker]
  (doto (Thread. #(loop []
                    (let [w (get-in @state [:workers worker])
                          a (some->> (:conversation w) (conversation-root c) inbox/agent)
                          s (some-> a (select-keys [:pid :start]) (assoc :conversation (:conversation w)))]
                      (when (and s (not @stopped) (not (sessions/holds-session? w))
                                 (= {} (try (reap-sessions! c [s])
                                            (catch Exception e (binding [*out* *err*] (println "varv super: reaping" worker "failed:" (ex-message e)))))))
                        (Thread/sleep 2000)
                        (recur))))
               (str "reap-" worker))
    (.setDaemon true) (.start)))

(defn- watch-ended!
  "Start reap-when-idle! for each Worker that left the active states since the
  last scan. Workers that ended while the controller was down are the health
  pass's to sweep."
  [{:keys [state was-active] :as c}]
  (let [active (set (keep #(when (sessions/holds-session? %) (:id %)) (vals (:workers @state))))
        ended (remove active @was-active)]
    (reset! was-active active)
    (when-not (:single-threaded? c)
      (doseq [id ended :when (get-in @state [:workers id :conversation])]
        (reap-when-idle! c id)))))

(defn- repl-answering? [dir]
  (try
    (let [port (some-> (process/read-text (conversation/file dir :repl-port)) parse-long)]
      (when port
        (with-open [s (Socket.)]
          (.connect s (java.net.InetSocketAddress. "127.0.0.1" (int port)) 300)
          (.setSoTimeout s 300)
          (bencode/write-bencode (.getOutputStream s) {"op" "describe" "id" "health"})
          (.flush (.getOutputStream s))
          (boolean (bencode/read-bencode (java.io.PushbackInputStream. (.getInputStream s)))))))
    (catch Exception _ false)))

(defn- perform!
  "Perform one effect of a model plan, such as model/cancel-plan's. Returns
  false when the plan should stop here."
  [c [kind x y]]
  (case kind
    :command (do (run! c :controller (cond-> x (nil? (:id x)) (assoc :id (next-id c)))) true)
    :job/stop (if (process/stop-job! x)
                (do (spit (str (:base x) ".exit") "137\n") true)
                false)
    :promote (do (promote! c) true)
    :mailbox/send (let [{:keys [message-id text] delivery :kind} y
                        m (inbox/send! (conversation-root c x) text nil (cond-> {:message-id message-id} delivery (assoc :kind delivery)))]
                    ;; outbox-plan records the send under message-id; the file must be it.
                    (assert (= message-id (:id m)) (str "mailbox wrote " (:id m) ", not " message-id))
                    (when-let [wake-host! (get-in c [:launch :wake-host!])] (wake-host!))
                    true)
    :mailbox/delete (do (inbox/ack! {:root (conversation-root c x)} y) true)
    (throw (ex-info (str "varv super: unknown effect " (pr-str kind)) {:error :unknown-effect :effect kind}))))

(defn- perform-plan!
  "Perform the effects of PLAN in order, up to the first that fails."
  [c plan]
  (reduce (fn [_ effect] (or (perform! c effect) (reduced false))) true plan))

(defn reconcile!
  "Observe before acting, including after sleep/restart. A Worker whose
  session ended (a reboot or crash) is resumed once two passes saw it and the
  host is up, up to the policy's :auto-resumes; past them it waits for the
  person. Nothing here relaunches its jobs."
  [{:keys [state] :as c}]
  (locking (:recovery-lock c)
    (let [now (now-ms c)
          grace (or (:restart-grace-ms c) 30000)
          host-up? (delay ((get-in c [:launch :host-up?])))]
      ;; Read anew for each: the end of one Worker may just have launched the next.
      (doseq [id (keys (:workers @state))
              :let [w (get-in @state [:workers id])]
              :when (or (model/active-states (:state w)) (= :queued (:state w)))
              :let [root (when (:conversation w) (conversation-root c (:conversation w)))
                    agent (when root (inbox/agent root))
                    jobs (if root (conversation-jobs c (:conversation w)) [])
                    health (model/health
                            @state w
                            {:agent agent :jobs jobs
                             :wf (when (:wf-run w) (try (select-keys (workflow/status (:wf-run w)) [:status :phase]) (catch Exception _ {:status :missing})))
                             :repl? (boolean (and agent (some repl-answering? (repl-dirs c (:conversation w)))))
                             :waits (into {}
                                          (for [o (vals (:outbox @state))
                                                :when (and root (= :sent (:state o)) (= (:conversation w) (:conversation o)))
                                                :let [ms (some->> (inbox/waiting-since root (:message o)) (- now))]
                                                :when ms]
                                            [(:id o) ms]))}
                            now (* 60000 (:stale-delivery-minutes (policy c))))]]
        (when (model/health-changed? w health)
          (run! c :controller {:id (next-id c) :command :health! :args {:worker (:id w) :health health :at now}}))
        (cond
          (and agent (= :starting (:state w)) (:wf-run w))
          (run! c :controller {:id (str "running-" (:id w)) :command :worker-running!
                               :args (merge (select-keys w [:conversation :wf-run :workspace :buffer :started-at]) {:worker (:id w)})})

          (= :cancelling (:state w))
          (perform-plan! c (model/cancel-plan @state w {:agent agent :jobs jobs}))

          (and (model/auto-resume? (get-in @state [:workers (:id w)]) (policy c)) @host-up?)
          (try (resume* c :controller {:id (str "auto-resume-" (:id w) "-" (get-in @state [:workers (:id w) :auto-resumes] 0))
                                       :command :resume! :args {:thread (:thread w)}})
               ;; A full cap refuses it until a slot frees; a failed open
               ;; shows as ended on the next pass, which tries again.
               (catch Exception e
                 (when-not (= :cap-full (:error (ex-data e)))
                   (binding [*out* *err*] (println "varv super: resuming" (:id w) "failed:" (ex-message e))))))

          ;; Its launch died with an earlier controller before it recorded a
          ;; workspace, or failed here and could not record that either. The
          ;; grace is for one just committed whose launch has yet to begin.
          (and (= :starting (:state w)) (not (:workspace w)) (not (contains? @(:launching c) (:id w)))
               (or (< (:state-at w Long/MAX_VALUE) (:boot-at c)) (> (- now (:state-at w Long/MAX_VALUE)) grace))
               @host-up?)
          (let [token (new-token (:rng c))]
            (run! c :controller {:id (next-id c) :command :issue-token! :token-hash (sha256 token) :args {:principal [:worker (:id w)]}})
            (try (launch! c w token)
                 (catch Exception e
                   (binding [*out* *err*] (println "varv super: launching" (:id w) "again failed:" (ex-message e))))))

          (and (not agent) (= :starting (:state w)) (:workspace w) (:conversation w)
               (> (- now (or (:started-at w) (:boot-at c))) grace)
               @host-up?)
          (let [token (new-token (:rng c))]
            (run! c :controller {:id (next-id c) :command :issue-token! :token-hash (sha256 token) :args {:principal [:worker (:id w)]}})
            (try
              (let [buffer ((get-in c [:launch :open!])
                            {:repo (:repo w) :workspace (:workspace w) :thread (:thread w) :worker (:id w) :model (:model w)
                             :title (get-in @state [:threads (:thread w) :title])
                             :conversation (:conversation w) :token token :wf-run (:wf-run w)})]
                (run! c :controller {:id (str "running-" (:id w)) :command :worker-running!
                                     :args (merge (select-keys w [:conversation :wf-run :workspace :started-at]) {:worker (:id w) :buffer buffer})}))
              (catch Exception e
                (run! c :controller {:id (str "launch-failed-" (:id w)) :command :finish-worker!
                                     :args {:worker (:id w) :state-after :failed :reason (str "Launch failed: " (ex-message e))}})
                (promote! c))))))
      (doseq [w (vals (:workers @state)) :when (#{:done :failed} (:state w))]
        (stop-jobs! c (:id w)))
      (try (ensure-router! c)
           (catch Exception e (binding [*out* *err*] (println "varv super: the Router did not start:" (ex-message e))))))))

(defn- ensure-router!
  "With :manage-router (and unless :router-enabled is false in policy.edn for
  utkik Worker-Host mode), start the Router session and the Inbox when no
  Router session runs and the host is up, at most once a restart grace. A new
  registration revokes the token of the session that died."
  [{:keys [state launch] :as c}]
  (when (and (:manage-router c) (not= false (:router-enabled (policy c))))
    (let [conversation (or (get-in @state [:router :router :conversation]) "router")
          now (now-ms c)]
      (when (and (not (inbox/agent (conversation-root c conversation)))
                 (> (- now @(:router-tried c)) (or (:restart-grace-ms c) 30000))
                 ((:host-up? launch)))
        (reset! (:router-tried c) now)
        (let [t (new-token (:rng c))]
          (run! c :controller {:id (next-id c) :command :register-router! :token-hash (sha256 t) :args {:conversation conversation}})
          ((:open-router! launch) {:conversation conversation :token t :model (:router-model (policy c))}))))))

(def router-restart-file
  "The file in the super directory that asks the controller to restart the
  Router on new code once it is idle. make refresh writes it."
  "restart-router")

(defn restart-router-when-idle!
  "With :manage-router, act on <dir>/restart-router: once the Router has been
  idle on two looks at least :router-idle-ms (5 s) apart, with no turn running, an empty
  mailbox and no prompt typed in the last minute, drop the request and open the
  Router again. That replaces its session with one on the current code that
  resumes the same conversation, as a new Router token does. With no Router
  running the request is dropped, since ensure-router! starts one on the
  current code. A reopen waits out the restart grace since the last one.
  Returns :restarted, :dropped, :waiting or nil."
  [{:keys [dir state launch] :as c}]
  (let [f (fs/path dir router-restart-file)
        idle-ms (or (:router-idle-ms c) 5000)
        quiet-ms 60000]
    (when (and (:manage-router c) (not= false (:router-enabled (policy c))) (fs/exists? f))
      (let [conversation (or (get-in @state [:router :router :conversation]) "router")
            root (conversation-root c conversation)
            a (inbox/agent root)
            now (now-ms c)
            idle? (and a (not (:busy a)) (empty? (inbox/pending root))
                       (> (- now (or (:prompted-at a) 0)) quiet-ms))
            since @(:router-idle-since c)]
        (cond (nil? a) (do (fs/delete-if-exists f) (reset! (:router-idle-since c) nil) :dropped)
              (not idle?) (do (reset! (:router-idle-since c) nil) :waiting)
              (nil? since) (do (reset! (:router-idle-since c) now) :waiting)
              (< (- now since) idle-ms) :waiting
              ;; A failed reopen keeps the request and tries again after the restart grace.
              (< (- now @(:router-tried c)) (or (:restart-grace-ms c) 30000)) :waiting
              :else (let [t (new-token (:rng c))]
                      (reset! (:router-idle-since c) nil)
                      (reset! (:router-tried c) now)
                      (println "varv super: restarting the idle Router on the current code")
                      (run! c :controller {:id (next-id c) :command :register-router! :token-hash (sha256 t) :args {:conversation conversation}})
                      ((:open-router! launch) {:conversation conversation :token t :model (:router-model (policy c))})
                      (fs/delete-if-exists f)
                      :restarted))))))

(defn observe-limits!
  "Pause each session whose agent.json names a usage limit newer than the last
  one recorded: the Router and the working Workers. A limit is committed under
  an id of its session and time, so a pass that sees it again changes nothing."
  [{:keys [state] :as c}]
  (let [st @state
        router (get-in st [:router :router :conversation])]
    (doseq [[subject conversation] (cons ["router" router]
                                         (for [w (vals (:workers st)) :when (= :working (:state w))] [(:id w) (:conversation w)]))
            :let [{:keys [at until window text]} (some->> conversation (conversation-root c) inbox/agent :limit)
                  seen (if (= "router" subject) (get-in st [:router :router :limit-seen]) (get-in st [:workers subject :limit-seen]))]
            :when (and (integer? at) (> at (or seen 0)))]
      (run! c :controller {:id (str "limit-" subject "-" at) :command :limit-hit!
                           :args {:subject subject :at at :until (when (integer? until) until) :window window :text text}}))))

(def ^:private compact-ms
  "How often the controller compacts its state and snapshots it."
  86400000)

(defn- compact!
  "Once a day, and once after each start: archive what no view needs any more
  (model/compactable) and snapshot the state, so a start folds only the events
  since and each dispatcher pass scans less (docs/varv-memory.html)."
  [{:keys [db state last-compact] :as c}]
  (let [now (now-ms c)]
    (when (> (- now @last-compact) compact-ms)
      (reset! last-compact now)
      (run! c :controller {:id (str "compact-" (next-id c)) :command :compact! :args {}})
      (locking db (store/snapshot! db @state)))))

(defn dispatch!
  "One pass: read which sent rows' mailbox files are still there, then perform
  model/outbox-plan, which sends, acks and drops outbox rows."
  [{:keys [state] :as c}]
  (let [st @state
        waiting (set (for [o (vals (:outbox st))
                           :when (and (= :sent (:state o)) (inbox/waiting-since (conversation-root c (:conversation o)) (:message o)))]
                       (:id o)))]
    (perform-plan! c (model/outbox-plan st waiting))))

(defn- fire-timers!
  "One pass over what is due on C's state by its clock: each Worker deadline is
  recorded, and what waits on the person is notified and then recorded, so a
  controller that dies in between shows it again and never loses it."
  [{:keys [state notifier now] :as c}]
  (let [now (now)]
    (doseq [cmd (model/due @state now)] (run! c :controller cmd))
    (when notifier
      (doseq [[k item] (notify/tick! notifier @state now (policy c))]
        (run! c :controller (notify/timer k (:at item)))))))

(defn- serve-web!
  "Serve the website from controller C with WEB's options for `varv.web/serve!`.
  While its port is taken, as by a varv web still running on its own, try again
  every 30 s."
  [{:keys [dir conversations stopped] :as c} web]
  (let [serve! (requiring-resolve 'varv.web/serve!)]
    (doto (Thread. #(loop []
                      (when-not @stopped
                        (if-let [w (serve! (merge {:conversations conversations :super-dir dir} web))]
                          (do (reset! (:web c) w) (println "varv super: serving the website"))
                          (do (Thread/sleep 30000) (recur))))))
      (.setDaemon true) (.start))))

(def machine-idle-ms
  "How often the machine is observed while no Worker holds a session: its
  record only feeds varv super list, so an idle controller writes it rarely."
  1800000)

(defn- router-busy?
  "Whether the Router's session is in a turn, per its agent.json."
  [{:keys [state] :as c}]
  (boolean (some->> (get-in @state [:router :router :conversation]) (conversation-root c) inbox/agent :busy)))

(defn- cadence
  "How soon controller C looks at what no event tells it of, in ms, or nil
  when nothing needs looking at until a poke or the next deadline: often
  while a Worker is cancelling; every SCAN-MS while a Worker holds a session
  (its jobs' exit markers and usage limits), a sent message waits for its
  reader, the Router is in a turn (its usage limit) or a Router restart waits
  for it to be idle."
  [{:keys [state dir scan-ms] :as c}]
  (let [st @state
        ws (vals (:workers st))]
    (cond (some #(= :cancelling (:state %)) ws) (min scan-ms 1000)
          (or (some sessions/holds-session? ws)
              (some #(= :sent (:state %)) (vals (:outbox st)))
              (and (:manage-router c) (fs/exists? (fs/path dir router-restart-file)))
              (router-busy? c))
          scan-ms)))

(defn- review-limits
  "The skill reviewer's limits on controller C, or nil when C does not run it
  (only the served controller does) or policy turns it off."
  [c]
  (when (:skill-review c)
    (let [l (skill-review/limits (policy c))]
      (when (:enabled l) l))))

(defn- run-spend
  "What review run Worker W has spent so far, from its transcripts."
  [c w]
  (skill-review/spend (some->> (:conversation w) (repl-dirs c))))

(defn- review-past
  "The proposals earlier review runs raised on THREAD, with the person's answers."
  [st thread]
  (let [picks (into {} (mapcat :picks) (filter #(= thread (:thread %)) (vals (:replies st))))]
    (vec (for [a (sort-by :seq (filter #(= thread (:thread %)) (vals (:asks st))))]
           {:text (:text a) :answer (or (get picks (:id a)) (when (not= :open (:state a)) "dismissed unanswered"))}))))

(defn- start-review!
  "Start a review run's Worker on the Skill review thread under LIMITS."
  [{:keys [dir state conversations] :as c} limits runs vs]
  (let [st @state
        thread (or (some #(when (get-in st [:threads (:thread %)]) (:thread %)) (rseq (vec runs)))
                   (:result (run! c :owner {:id (str "skill-review-thread-" (new-id)) :command :thread! :args {:title skill-review/thread-title}})))
        skills (skill-review/all-skills workflow/skills-dir)
        init (fs/path workflow/skills-dir ".." "config" "init.clj")
        uses (skill-review/usage conversations (map skill-review/usage-pattern skills) 30)
        brief (skill-review/brief limits {:vents vs :past (review-past @state thread)
                                          :clauses (when (fs/exists? init) (skill-review/prompt-clauses (slurp (str init))))
                                          :skills (mapv #(assoc % :uses (get uses (skill-review/usage-pattern %))) skills)
                                          :conversation-of #(let [d (conversation/dir conversations (str "super-" %))]
                                                              (when (fs/exists? d) (str (fs/path d "messages.jsonl"))))})
        r (start-worker* c :owner {:id (str "skill-review-" (next-id c)) :command :start-worker!
                                   :args (cond-> {:thread thread :brief brief :project (:project limits) :workflow :skill-review}
                                           (:model limits) (assoc :model (:model limits)))})]
    (skill-review/record! dir (cond-> {:event "started" :at (str (now-inst c)) :worker (:id r) :thread thread}
                                (skill-review/last-vent vs) (assoc :last-vent (skill-review/last-vent vs))))
    (println "varv super: started skill review" (:id r) "on" thread)))

(defn review-pass!
  "Run the skill reviewer's part of a pass on C: end the live run's ledger
  entry when its Worker finished, and cancel it when it is over its budget
  (time stops counting once the person answered one of its asks), looking at
  most once a minute; else start a run when one is due and the
  month's cap allows, or look again in an hour when the cap or a failed start
  stops it."
  [{:keys [dir state] :as c}]
  (when-let [limits (review-limits c)]
    (when (>= (now-ms c) @(:review-at c))
      (let [runs (skill-review/runs dir)]
        (if-let [{:keys [worker thread]} (skill-review/live-run runs)]
          (let [_ (reset! (:review-at c) (+ (now-ms c) 60000))
                w (get-in @state [:workers worker])
                spent (run-spend c w)
                ;; An ask is :sent once the person replies, and :answered once the Worker acts on it.
                landing? (some #(and (= worker (:worker %)) (#{:sent :answered} (:state %))) (vals (:asks @state)))
                ended! #(skill-review/record! dir (assoc spent :event "ended" :at (str (now-inst c)) :worker worker :why %))]
            (cond (or (nil? w) (#{:done :failed :cancelled} (:state w))) (ended! (name (or (:state w) :gone)))
                  :else (when-let [why (skill-review/over-budget limits spent landing?)]
                          (try (run! c :owner {:id (str "skill-review-cancel-" worker) :command :cancel! :args {:thread thread :reason (str "skill review " why)}})
                               (reconcile! c) (settle! c)
                               (catch Exception e (binding [*out* *err*] (println "varv super: cancelling skill review" worker "failed:" (ex-message e)))))
                          (ended! (str "budget: " why)))))
          (let [vs (vents/all dir)
                d (skill-review/due limits runs vs (now-inst c))]
            (cond (:start d)
                  (try (start-review! c limits runs vs)
                       (catch Exception e
                         ;; Try again in an hour, not every minute.
                         (reset! (:review-at c) (+ (now-ms c) 3600000))
                         (binding [*out* *err*] (println "varv super: starting a skill review failed:" (ex-message e) (pr-str (ex-data e))))))
                  (:blocked d) (reset! (:review-at c) (+ (now-ms c) 3600000)))))))))

(defn- override-budget!
  "Raise THREAD's spend threshold by EXTRA-TOKENS token-equivalents for
  PRINCIPAL, and let its Worker be warned again at the new one. Where the
  policy has a :budget.override rule, biogate asks the person first; without
  one only the owner may. Held in memory like the warnings, so a restarted
  controller warns early rather than late."
  [{:keys [state budget-extra budget-warned] :as c} principal {:keys [thread extra-tokens usd-cap]}]
  (let [pol (policy c)
        own (when (vector? principal) (get-in @state [:workers (second principal) :thread]))
        thread (or thread own)
        w (get-in @state [:threads thread :worker])
        refuse (fn [error message] (throw (ex-info message {:error error})))
        grant! (fn [_]
                 (swap! budget-warned disj w)
                 {:thread thread :threshold (+ (:worker-budget-tokens pol)
                                               (get (swap! budget-extra update thread (fnil + 0) extra-tokens) thread))})]
    (cond (and (vector? principal) (not= thread own)) (refuse :forbidden "a Worker raises its own thread's budget only")
          (not (get-in @state [:threads thread])) (refuse :no-such-thread (str "no thread " (pr-str thread)))
          (not (pos-int? extra-tokens)) (refuse :invalid ":extra-tokens must be a positive integer")
          (not (and (number? usd-cap) (>= usd-cap 0))) (refuse :invalid ":usd-cap must be a number, 0 when no API dollars may be spent")
          (biogate/rule-of pol :budget.override)
          (biogate/gate! pol :budget.override {:thread-id thread :extra-tokens extra-tokens :usd-cap usd-cap} grant!)
          (= :owner principal) (grant! nil)
          :else (refuse :forbidden "only the person raises a budget, as policy.edn has no :budget.override gate"))))

(defn- check-budgets!
  "Warn a working Worker once via steering when its conversation chain passes
  policy's :worker-budget-tokens (default 10M teq, ~half a 5h window) plus what
  override-budget! added for its thread, so
  runaway threads wrap up or ask the person before burning a full window."
  [{:keys [state dir budget-warned budget-extra] :as c}]
  (when-let [cap (:worker-budget-tokens (policy c))]
    (when (pos? cap)
      (let [review-worker (:worker (skill-review/live-run (skill-review/runs dir)))]
        (doseq [w (vals (:workers @state))
                :when (and (= :working (:state w))
                           (:conversation w)
                           (not= (:id w) review-worker)
                           (not (contains? @budget-warned (:id w))))
                :let [teq (runs/chain-teq (conversation-root c (:conversation w)))
                      extra (get @budget-extra (:thread w) 0)
                      cap (+ cap extra)]
                :when (>= teq cap)]
          (swap! budget-warned conj (:id w))
          ;; Each threshold warns once, also across restarts.
          (try (run! c :owner {:id (str "budget-" (:id w) (when (pos? extra) (str "-" cap))) :command :steer!
                               :args {:thread (:thread w)
                                      :text (format "[Budget] This thread has spent %.1fM token-equivalents (~%d%% of a 5h window, over the %.1fM warning threshold). Wrap up and finish if you are close, or use (super-ask! {:kind :question :stopped true ...}) before spending more."
                                                    (/ teq 1e6) (Math/round (* 100.0 (/ teq 22000000.0))) (/ (double cap) 1e6))}})
               (catch Exception e
                 (binding [*out* *err*] (println "varv super: budget steer for" (:id w) "failed:" (ex-message e))))))))))

(defn- mirror-heavy!
  "Mirror who holds the heavy-job slots when that changed since C's last pass."
  [{:keys [heavy-seen] :as c}]
  (when (:mirror! c)
    (let [holders (try (seq (map #(or (:who %) (str "pid " (:pid %))) (heavy/running (heavy/lock-file))))
                       (catch Exception _ nil))
          holder (str/join "," holders)]
      (when (not= holder @heavy-seen)
        (reset! heavy-seen holder)
        (mirror-changes! c (constantly [{:heavy-holder (not-empty holder)}]))))))

(defn- pass!
  "One dispatcher pass of C. EVERY is its cadence: the health pass runs every
  health-ms, and while a Worker is cancelling; the machine is observed every
  health-ms while anything is live, else every machine-idle-ms."
  [{:keys [health-ms machine-ms] :as c} every]
  (let [now (now-ms c)]
    (when (or (some (fn [w] (= :cancelling (:state w))) (vals (:workers @(:state c))))
              (>= (- now @(:last-health c)) health-ms))
      (reset! (:last-health c) now)
      (reconcile! c) (settle! c) (promote-all! c) (check-budgets! c))
    (when (>= (- (now-ms c) @(:last-machine c)) (if every health-ms machine-ms))
      (reset! (:last-machine c) (now-ms c))
      (try (observe-machine! c)
           (catch Exception e (binding [*out* *err*] (println "varv super: observing sessions failed:" (ex-message e)))))))
  (observe-jobs! c) (observe-limits! c) (dispatch! c) (watch-ended! c)
  (mirror-heavy! c)
  (fire-timers! c)
  (try (compact! c)
       (catch Exception e (binding [*out* *err*] (println "varv super: compacting failed:" (ex-message e)))))
  (try (restart-router-when-idle! c)
       (catch Exception e (binding [*out* *err*] (println "varv super: restarting the Router failed:" (ex-message e)))))
  (try (review-pass! c)
       (catch Exception e (binding [*out* *err*] (println "varv super: the skill review pass failed:" (ex-message e))))))

(defn next-wait-ms
  "How long the dispatcher of C may sleep after a pass that found cadence
  EVERY: until the nearest of its deadlines (the health pass, the machine
  record, the daily compaction, the model's timers and the notifications
  due) or EVERY, and at least a moment, so a deadline already past cannot
  spin it. Commits and pokes wake it sooner."
  [{:keys [state notifier now health-ms machine-ms scan-ms last-health last-machine last-compact] :as c} every]
  (let [clock (now)
        st @state
        due (model/next-due st)
        note (when notifier (notify/next-at st (policy c) clock))
        waits (cond-> [(- (+ @last-health health-ms) clock)
                       (- (+ @last-machine (if every health-ms machine-ms)) clock)
                       (- (+ @last-compact compact-ms) clock)]
                every (conj every)
                due (conj (- due clock))
                ;; One already past due: look again each scan.
                note (conj (if (> note clock) (- note clock) scan-ms)))]
    (max (min scan-ms 100) (apply min waits))))

(defn step-pass!
  "Run one synchronous controller pass on C (for single-threaded DST drivers).
  Returns the next cadence wait in ms."
  ([c] (step-pass! c (cadence c)))
  ([c every]
   (pass! c every)
   (next-wait-ms c every)))

(defn handle-request!
  "Handle one decoded EDN request map on C synchronously (for single-threaded DST)."
  [c req]
  (handle c req))

(defn init-controller!
  "Create a controller map C without starting accept/dispatcher threads or a
  ServerSocket (for single-threaded DST). Accepts optional :db, :store-opts,
  :rng, :new-id, :notify-views!, :http-post, :single-threaded?, :skip-lock?
  and :mirror!, called with each change of the super state's facts
  (varv.facts/mirror-super-state!); without it nothing is mirrored."
  [{:keys [dir conversations scan-ms launch policy health-ms machine-ms restart-grace-ms router-idle-ms wf-root manage-router sessions reap-grace-ms notify now lock-opts skill-review
           db store-opts rng new-id notify-views! http-post mirror! single-threaded? skip-lock?]
    :or {scan-ms 5000 health-ms 120000 machine-ms machine-idle-ms now #(System/currentTimeMillis)}}]
  (fs/create-dirs dir)
  (let [channel (when-not skip-lock? (lock/acquire! dir lock-opts))
        now-inst-fn #(java.time.Instant/ofEpochMilli (long (now)))
        db (or db (store/open (str (fs/path dir "super.db"))
                              (merge {:now-inst now-inst-fn} store-opts)))
        initial-state (store/replay db)
        c {:dir dir :conversations (or conversations (conversation/base))
           :launch (merge workspace/impl
                          {:wf-start! wf-start! :wf-close! wf-close! :wf-status wf-status :open! open! :release! release!
                           :open-router! client/open-router!
                           :host-up? (if (:open! launch) (constantly true) #(host/up?))
                           :wake-host! (if (:open! launch) (constantly nil) #(host/poke!))}
                          launch)
           :policy policy
           :sessions (merge (if (:open! launch) stub-session-io session-io) sessions)
           :machine (atom nil) :stale-since (atom {}) :was-active (atom #{}) :last-machine (atom 0) :reap-grace-ms reap-grace-ms
           :scan-ms scan-ms :health-ms health-ms :machine-ms machine-ms :wake (when-not single-threaded? (wake/waker))
           :boot-at (now) :launching (atom #{}) :now now :rng rng :new-id new-id :notify-views! notify-views! :http-post http-post
           :single-threaded? (boolean single-threaded?)
           :recovery-lock (Object.) :restart-grace-ms restart-grace-ms
           :last-health (atom (if (or manage-router (seq (:workers initial-state))) 0 (now)))
           :last-compact (atom 0) :wf-root wf-root
           :db db :state (atom initial-state) :server nil :lock channel :stopped (atom false) :dispatcher (atom nil)
           :in-flight (atom 0) :landings (atom #{}) :skill-review skill-review :review-at (atom 0) :budget-warned (atom #{}) :budget-extra (atom {}) :mirror! mirror! :heavy-seen (atom nil) :manage-router manage-router :router-tried (atom 0) :router-idle-since (atom nil) :router-idle-ms router-idle-ms :web (atom nil)
           :notifier (some-> notify (notify/new-notifier (fs/path dir "notifications.edn") (- (now) notify/replay-grace-ms)))}]
    (let [owner-tok (ensure-owner-token! c)]
      (mirror-changes! c #(facts/renewal @(:state c)))
      (some-> (:notifier c) (notify/resume! @(:state c) (now)))
      (assoc c :owner-token owner-tok))))

(defn start!
  "Open the store under DIR, listen on a loopback port written to <dir>/port,
  and run the dispatcher: a pass after each commit or poke, at each deadline,
  and every SCAN-MS while something it cannot hear of is live (`cadence`).
  Returns the controller; `stop!` ends it.
  The controller is the store's only writer, so a second start on the same
  directory is refused while the holder of <dir>/lock answers; one that stays
  silent is stopped (`varv.super.lock/acquire!`, LOCK-OPTS)."
  [{:keys [dir scan-ms web] :or {scan-ms 5000} :as opts}]
  (let [c (init-controller! opts)
        server (ServerSocket. 0 50 (InetAddress/getByName "127.0.0.1"))
        c (assoc c :server server)]
    (spit (str (fs/path dir "port")) (str (.getLocalPort server)))
    (client/register-local! dir
                            (fn [req]
                              (swap! (:in-flight c) inc)
                              (try (handle c req)
                                   (finally (swap! (:in-flight c) dec))))
                            (:owner-token c))
    (doto (Thread. #(while (not @(:stopped c))
                      (try (let [sock (.accept server)]
                             (.setSoTimeout sock 10000)
                             (swap! (:in-flight c) inc)
                             (doto (Thread. (fn [] (try (serve-client c sock)
                                                        (catch Exception e (when-not @(:stopped c) (binding [*out* *err*] (println "varv super:" (ex-message e)))))
                                                        (finally (swap! (:in-flight c) dec)))))
                               (.setDaemon true) (.start)))
                           (catch Exception e (when-not @(:stopped c) (binding [*out* *err*] (println "varv super:" (ex-message e))))))))
      (.setDaemon true) (.start))
    (reset! (:dispatcher c)
     (doto (Thread. #(while (not @(:stopped c))
                      (let [every (try (cadence c) (catch Exception _ scan-ms))]
                        (try (pass! c every)
                             (catch Exception e (binding [*out* *err*] (println "varv super dispatch:" (ex-message e)))))
                        (wake/wait! (:wake c) (try (next-wait-ms c every) (catch Exception _ scan-ms))))))
      (.setDaemon true) (.start)))
    (when web (serve-web! c web))
    ;; Those a crash or restart cut short.
    (drive-landings! c)
    c))

(defn stop! [{:keys [stopped server db dir lock dispatcher in-flight web notifier wake]}]
  (reset! stopped true)
  (client/unregister-local! dir)
  (some-> wake wake/poke!)
  (some-> notifier notify/stop!)
  (some-> web deref :stop (apply [:timeout 5000]))
  (some-> ^ServerSocket server .close)
  (let [deadline (+ (System/currentTimeMillis) 30000)]
    (while (and (pos? @in-flight) (< (System/currentTimeMillis) deadline)) (Thread/sleep 50)))
  (when-let [t @dispatcher] (.join ^Thread t))
  (fs/delete-if-exists (fs/path dir "port"))
  (locking db (store/close! db))
  (some-> ^java.nio.channels.FileChannel lock .close))

(defn serve!
  "Run the controller on DIR, and the website when WEB, recording its version
  under DATA-DIR, until it exits: when the source changes and it is idle, so its service restarts it on
  the new code, or when DIR is deleted, as a test's temp directory is."
  [{:keys [dir data-dir interval-ms] :as opts}]
  (let [boot (version/fingerprint)
        c (start! (dissoc opts :data-dir :interval-ms))]
    (version/record! data-dir "controller" boot)
    (println "varv super on" dir "running" boot)
    (version/follow! {:boot boot :interval-ms (or interval-ms 10000)
                      :idle? #(and (zero? @(:in-flight c)) (zero? (or (some-> (:web c) deref :in-flight deref) 0)))
                      :gone? #(not (fs/exists? (fs/path dir "super.db")))
                      :exit! (fn [why]
                               (println "varv super: exiting because" why)
                               (try (stop! c) (catch Exception _))
                               (System/exit 0))})
    @(promise)))

(defn -main
  "varv super serve: run the controller until killed or its code changes."
  []
  (serve! {:dir (super-dir) :data-dir (str (data-dir)) :manage-router true :skill-review true :mirror! facts/mirror-super-state! :web {:publish? true} :notify notify/desktop
           :interval-ms (some-> (sysenv/getenv "VARV_SUPER_FOLLOW_MS") parse-long)}))
