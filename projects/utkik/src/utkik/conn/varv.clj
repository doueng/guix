(ns utkik.conn.varv
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [utkik.connector :as connector])
  (:import [java.net InetSocketAddress Socket]
           [java.time Instant LocalDate ZoneId]))

(defn super-dir
  "VARV_SUPER_DIR, else the first of ~/.local/share/varv/super and
  ~/.local/share/bbh/super that has a port file, else the first that exists,
  else the first."
  ([] (or (System/getenv "VARV_SUPER_DIR")
          (super-dir (fs/path (System/getProperty "user.home") ".local" "share"))))
  ([share]
   (let [dirs (map #(str (fs/path share % "super")) ["varv" "bbh"])]
     (or (first (filter #(fs/exists? (fs/path % "port")) dirs))
         (first (filter fs/directory? dirs))
         (first dirs)))))

(defn- down! [dir msg] (throw (ex-info (str "varv super is down: " msg) {:error :down :dir dir})))

(defn socket-call
  "Sends {:command COMMAND :args ARGS} to varv super under DIR and returns its
  response map. The token is DIR's owner token, else VARV_SUPER_TOKEN. Throws
  {:error :down} when varv is not running or does not answer within
  TIMEOUT-MS. varv runs an ID once and answers a repeat with the first result."
  [dir command args & {:keys [timeout-ms id] :or {timeout-ms 30000}}]
  (let [pf (fs/path dir "port")
        tf (fs/path dir "token")
        _ (when-not (fs/exists? pf) (down! dir (str "no " pf)))
        port (parse-long (str/trim (slurp (str pf))))
        token (or (when (fs/exists? tf) (str/trim (slurp (str tf)))) (System/getenv "VARV_SUPER_TOKEN"))]
    (try
      (with-open [sock (doto (Socket.)
                         (.connect (InetSocketAddress. "127.0.0.1" (int port)) 5000)
                         (.setSoTimeout (int timeout-ms)))
                  out (io/writer (.getOutputStream sock))
                  in (io/reader (.getInputStream sock))]
        (.write out (pr-str {:command command :args args :token token
                             :id (or id (format "utkik-%d-%08x" (System/currentTimeMillis) (rand-int Integer/MAX_VALUE)))}))
        (.write out "\n")
        (.flush out)
        (if-let [line (.readLine in)]
          (edn/read-string line)
          (down! dir "it closed the connection")))
      (catch java.io.IOException e (down! dir (ex-message e))))))

(defn caller
  "The (fn [command args & [id]] response) OPTS name: its :call, else socket-call on
  its :dir (or :dir-fn, default super-dir, resolved per call so starting while
  varv is down still finds it when it comes up)."
  [opts]
  (or (:call opts)
      (let [dir-fn (cond (:dir opts) (constantly (:dir opts))
                         (:dir-fn opts) (:dir-fn opts)
                         :else super-dir)
            timeout-ms (:timeout-ms opts 30000)]
        (fn [command args & [id]]
          (socket-call (dir-fn) command args
                       :id id
                       :timeout-ms (if (= :wait command)
                                     (* 1000 (+ 10 (:timeout-s args 30)))
                                     timeout-ms))))))

(defn- ok!
  [command response]
  (if (contains? response :ok)
    (:ok response)
    (let [err-name (some-> (:error response) name)
          msg (:message response)
          field (some-> (get-in response [:data :field]) name)
          detail (cond
                   (and (not (str/blank? msg)) (not= msg err-name)) msg
                   field (str "field :" field)
                   :else "")]
      (throw (ex-info (str/trim (str "varv " (name command) ": " err-name " " detail))
                      (assoc response :varv-command command))))))

(defn- varv! [call command args & [id]] (ok! command (call command args id)))

(def work-state-of
  {:none :idle :queued :queued :starting :working :working :working :cancelling :working
   :waiting :waiting :done :done :failed :failed :cancelled :cancelled})

(defn thread-id [varv-id] (str "varv:" varv-id))

(defn varv-id
  [tid]
  (second (re-matches #"varv:(.+)" (str tid))))

(defn- first-line [s]
  (when-let [l (some->> (str/split-lines (str s)) (map str/trim) (remove str/blank?) first)]
    (if (> (count l) 160) (str (subs l 0 159) "…") l)))

(defn- recommended-index
  [options recommended]
  (when (some? recommended)
    (or (some (fn [[i o]] (when (= (str recommended) (str (if (map? o) (:id o) o))) (inc i)))
              (map-indexed vector options))
        recommended)))

(defn ask-card
  "The utkik card for open ask ASK of varv thread ROW: :choice for a question
  or an ask with options, else :approval (a review or an action)."
  ([row ask] (ask-card row ask false))
  ([row {:keys [id kind text options recommended details evidence revision evidence-sha]} tag-thread?]
   (let [options (vec options)]
     {:short-id id
      :kind (if (and (not= :review kind) (or (= :question kind) (seq options))) :choice :approval)
      :text text
      :options options
      :recommended (recommended-index options recommended)
      :details details
      :evidence evidence
      :blocking true
      :stale-meta (cond-> {:asks-version (:asks-version row) :revision revision :evidence-sha evidence-sha
                           :varv-kind kind}
                    tag-thread? (assoc :varv-thread (:id row)))})))

(defn followup-card
  ([row fu] (followup-card row fu false))
  ([row {:keys [id title severity why brief evidence due]} tag-thread?]
   (cond-> {:short-id id :kind :triage :text title :severity severity :why why :details brief :evidence evidence
            :due (boolean due) :blocking false}
     tag-thread? (assoc :stale-meta {:varv-thread (:id row)}))))

(defn rows
  "Every thread row of a varv :sections response, with the open :low
  follow-ups of its :backlog added to their threads' :followups."
  [{:keys [sections backlog]}]
  (let [low (group-by :thread (map :item backlog))]
    (for [s sections t (:threads s)]
      (update t :followups #(vec (distinct (concat % (low (:id t)))))))))

(defn project-row
  "varv thread row ROW as utkik :upsert-thread! args with its open :cards.
  When OWNER-TID (a ticket:U<n> thread id) is given, projects only the varv
  cards onto the owning ticket thread (leaving work-state/final/jump to
  utkik's ticket lifecycle) instead of creating a duplicate varv:T<n> thread."
  ([row] (project-row row nil))
  ([row owner-tid]
   (let [ws (work-state-of (:execution row) :idle)
         trouble (when (or (= :needs-attention (:section row)) (= :stuck (:status row)))
                   (or (first-line (:line row)) "needs attention"))
         worker (or (:worker row) (peek (:history row)))
         cards (vec (concat (map #(ask-card row % (boolean owner-tid)) (filter #(= :open (:state % :open)) (:asks row)))
                            (map #(followup-card row % (boolean owner-tid)) (:followups row))))]
     (if owner-tid
       {:id owner-tid
        :owner-ticket? true
        :varv-id (:id row)
        :cards cards}
       {:id (thread-id (:id row))
        :handle (:id row)
        :title (or (:title row) (:id row))
        :preview (or (first-line (:line row)) (first-line (:final-preview row)))
        :project (or (:project row) (some-> (:repo row) str fs/file-name str))
        :work-state ws
        :trouble trouble
        :final (:final row)
        :final-from (:final-from row)
        :read (false? (:unread row))
        :updated-at (:updated-at row)
        :meta {:varv {:resolved-at (:resolved-at row) :section (:section row)}}
        :jump {:kind :varv-thread :thread (:id row) :worker worker}
        :cards cards}))))

(def ^:private sent-fields [:handle :title :preview :project :work-state :trouble :final :final-from :updated-at :meta :jump])

(def ^:private compared-fields (vec (remove #{:updated-at} sent-fields)))

(def ^:private compared-card-fields [:kind :text :options :recommended :details :evidence :severity :why :due :blocking :stale-meta])

(defn- same?
  [ks a b]
  (let [norm #(into {} (remove (comp nil? val)) (select-keys % ks))]
    (= (norm a) (norm b))))

(defn plan
  "The utkik commands that bring CURRENT, the varv threads utkik has
  ({tid view with its live :cards}), to PROJECTED (project-row
  results). A projected card that utkik lacks or no longer has live is
  (re)opened; a live card varv no longer shows is resolved, except a
  :deferred one, which waits in utkik until its date. A thread new here that
  the owner has read in varv starts read. A thread varv newly
  archived is archived here too, marked :from-source so it is not sent back."
  [current projected]
  (let [by-id (into {} (map (juxt :id identity)) projected)]
    (vec
     (concat
      (for [{:keys [id cards owner-ticket?] :as p} projected
            :let [cur (get current id)
                  p (if (and (not owner-ticket?) cur (nil? (:final p)) (some? (:final cur))
                             (or (nil? (:final-from p)) (= (:final-from p) (:final-from cur))))
                      (assoc p :final (:final cur) :final-from (:final-from cur))
                      p)
                  live (into {} (map (juxt :short-id identity)) (:cards cur))
                  cards' (vec (for [c cards
                                    :let [l (live (:short-id c))]
                                    :when (or (nil? l) (not (same? compared-card-fields c l)))]
                                (cond-> c (nil? l) (assoc :state :open))))
                  fields (if owner-ticket? {} (select-keys p sent-fields))
                  changed (if owner-ticket?
                            (and (some? cur) (boolean (seq cards')))
                            (or (nil? cur) (seq cards') (not (same? compared-fields p cur))))
                  resolved-at (when-not owner-ticket? (get-in p [:meta :varv :resolved-at]))
                  archive (and resolved-at (not= resolved-at (get-in cur [:meta :varv :resolved-at])))
                  new-final (and (not owner-ticket?) cur (:final p) (not= (:final-from p) (:final-from cur)))]
            c (concat (when changed
                        [{:command :upsert-thread!
                          :args (cond-> (assoc fields :id id :cards cards')
                                  new-final (assoc :message {:text (:final p) :from :them}))}])
                      (when (and (not owner-ticket?) (nil? cur) (:read p))
                        [{:command :read! :args {:thread id}}])
                      (when archive
                        [{:command :archive! :args {:thread id :from-source true}}]))]
        c)
      (for [[tid {:keys [cards]}] current
            :let [p (by-id tid)
                  open (set (map :short-id (:cards p)))]
            c cards
            :when (and (or (varv-id tid) (get-in c [:stale-meta :varv-thread]))
                       (not (open (:short-id c)))
                       (not= :deferred (:state c)))]
        {:command :resolve-card! :args {:thread tid :card (:short-id c) :state :resolved}})))))

(defonce ^:private lock (Object.))

(defn- ucall!
  [ctx command args]
  (let [r ((:call ctx) command args)]
    (if (contains? r :ok) (:ok r) (throw (ex-info (str "utkik " (name command) ": " (:message r)) r)))))

(defn current-threads
  "The varv threads utkik has, by id, each with its live cards: whole views,
  since plan compares fields that a list row leaves out."
  [ctx]
  (into {} (for [s (:sections (ucall! ctx :sections {:source :varv :include-archived true :full true}))
                 t (:threads s)]
             [(:id t) t])))

(defn- log! [& xs] (binding [*out* *err*] (apply println "utkik varv:" xs)))

(defn- ended-as
  [call {:keys [id execution resolved-at]}]
  (let [state (if (and resolved-at (= :none execution))
                (:state (last (:workers (varv! call :thread {:id id}))))
                execution)]
    (#{:done :failed :cancelled} state)))

(defn- settle-assignments!
  [ctx call rows]
  (let [row-of (into {} (map (juxt :id identity)) rows)
        ours #(filter (fn [a] (= :varv (:executor a))) (ucall! ctx :assignments {}))]
    (doseq [{:keys [id external-session state]} (ours)
            :let [row (when (= :running state) (row-of external-session))
                  outcome (when row (ended-as call row))]
            :when outcome]
      (ucall! ctx :assignment-ended!
              {:assignment id :outcome outcome
               :summary (if (= :failed outcome) (or (:line row) (:final row)) (or (:final row) (:line row)))}))
    (let [done (set (map :id (filter #(= :done (:outcome %)) (ours))))]
      (doseq [t (ucall! ctx :tickets {})
              :when (and (= :verifying (:phase t)) (done (:active-assignment t)))]
        (ucall! ctx :pass-verify! {:ticket (:id t)})))))

(defn- ticket-ownership
  "Returns {:active {varv-id ticket-tid} :retired {varv-id ticket-tid}
  :all #{varv-id ...}} from utkik's assignments. Only the varv thread of a
  ticket's active assignment projects cards onto the ticket. :retired has the
  threads of tickets that varv no longer works on, whose cards left there are
  to be cleared. No thread in :all gets a varv:T<n> thread of its own."
  [ctx]
  (let [asgns (filter #(and (= :varv (:executor %)) (:external-session %) (:ticket %))
                      (ucall! ctx :assignments {}))
        held (set (keep :active-assignment (ucall! ctx :tickets {})))
        owned (fn [as] (into {} (map (juxt :external-session #(str "ticket:" (:ticket %)))) as))
        active (owned (filter (comp held :id) asgns))
        working (set (vals active))]
    {:active active
     :retired (into {} (remove (comp working val)) (owned asgns))
     :all (set (map :external-session asgns))}))

(defn- project-rows
  [rows {:keys [active retired all]}]
  (vec (keep (fn [row]
               (let [vid (:id row)]
                 (cond
                   (active vid) (project-row row (active vid))
                   (retired vid) {:id (retired vid) :owner-ticket? true :varv-id vid :cards []}
                   (all vid) nil
                   :else (project-row row nil))))
             rows)))

(defn current-threads-for
  "Only the utkik views for target thread ids TIDS (varv:T... or ticket:U...),
  avoiding a full-inbox scan on incremental sync."
  [ctx tids]
  (into {}
        (keep (fn [tid]
                (let [r ((:call ctx) :thread {:id tid})]
                  (when-let [t (:ok r)]
                    [tid t]))))
        (distinct tids)))

(defn- dedup-duplicate-varv-threads!
  "Quietly archive any legacy duplicate varv:T<n> threads whose T<n> is owned
  by an utkik ticket:U<n> thread, so each task appears once in utkik."
  [ctx all-owned current]
  (doseq [vid all-owned
          :let [dup-id (thread-id vid)
                cur (get current dup-id)]
          :when (and cur (not (:archived-at cur)))]
    ((:call ctx) :archive! {:thread dup-id :from-source true :dismiss true})))

(defn sync-threads!
  "Incremental sync for only CHANGED-IDS (varv thread ids like \"T42\").
  Avoids reading and diffing all 1000+ historical threads on every event, and
  merges ticket-owned varv threads onto their owning ticket:U<n> thread."
  [ctx opts changed-ids]
  (locking lock
    (let [ids (vec (distinct (remove nil? changed-ids)))
          id-set (set ids)
          call (caller opts)
          own (ticket-ownership ctx)
          snap (varv! call :sections {:final :full :threads ids})
          rows (filterv (comp id-set :id) (rows snap))
          projected (project-rows rows own)
          target-tids (mapv :id projected)
          dup-tids (keep #(when ((:all own) %) (thread-id %)) ids)
          cur (current-threads-for ctx (concat target-tids dup-tids))
          cmds (plan (select-keys cur target-tids) projected)
          refused (atom 0)]
      (doseq [{:keys [command args]} cmds]
        (let [r ((:call ctx) command args)]
          (when (:error r)
            (swap! refused inc)
            (log! command (or (:id args) (:thread args)) "refused:" (:message r)))))
      (dedup-duplicate-varv-threads! ctx (filter (:all own) ids) cur)
      (settle-assignments! ctx call rows)
      {:threads (count projected) :commands (count cmds) :refused @refused :incremental true})))

(def ^:private ignored-global-events
  #{:machine-observed :router-registered :router-paused :router-resumed :health})

(defn sync!
  "One full sync: varv's :sections projected into utkik through CTX, merging
  ticket-owned varv threads onto their ticket:U<n> thread and settling ended
  assignments. Uses :final :active so historical quiet threads do not stall
  startup. Returns {:threads :commands :refused}. Throws {:error :down} when
  varv is down."
  [ctx opts]
  (locking lock
    (let [call (caller opts)
          own (ticket-ownership ctx)
          snap (varv! call :sections {:final :active})
          rows (rows snap)
          projected (project-rows rows own)
          cur-varv (current-threads ctx)
          owner-tids (distinct (concat (vals (:active own)) (vals (:retired own))))
          cur-tickets (current-threads-for ctx owner-tids)
          cur-all (merge (apply dissoc cur-varv (map thread-id (:all own))) cur-tickets)
          cmds (plan cur-all projected)
          refused (atom 0)]
      (doseq [{:keys [command args]} cmds]
        (let [r ((:call ctx) command args)]
          (when (:error r)
            (swap! refused inc)
            (log! command (or (:id args) (:thread args)) "refused:" (:message r)))))
      (dedup-duplicate-varv-threads! ctx (:all own) cur-varv)
      (settle-assignments! ctx call rows)
      {:threads (count projected) :commands (count cmds) :refused @refused})))

(defn- wait-events
  [call {:keys [timeout-s poll-ms] :or {timeout-s 30 poll-ms 2000}} cursor stop?]
  (let [r (call :wait {:after cursor :timeout-s timeout-s})
        events (if (contains? r :ok)
                 (vec (:events (:ok r)))
                 (let [es (vec (varv! call :events {:after cursor}))]
                   (when (and (empty? es) (not (stop?))) (Thread/sleep (long poll-ms)))
                   es))]
    {:events events :cursor (reduce max cursor (keep :seq events))}))

(defn run-loop!
  "The background sync loop of HANDLE (from start): a full sync, then wait
  for varv events and sync incrementally for changed threads (falling back to
  full sync only on structural non-thread events), until :stopped. While varv
  is down it backs off (doubling up to the max) and syncs in full when varv is
  back."
  [ctx opts {:keys [stopped status]}]
  (let [call (caller opts)
        [b0 bmax] (or (:backoff-ms opts) [1000 30000])
        min-sync (or (:min-sync-ms opts) 1000)
        stop? #(deref stopped)]
    (loop [cursor nil backoff b0]
      (when-not (stop?)
        (let [[cursor' backoff']
              (try
                (let [cursor (or cursor (varv! call :cursor {}))]
                  (when-not (= :up (:state @status))
                    (let [r (sync! ctx opts)]
                      (when (= :down (:state @status)) (log! "varv is back"))
                      (swap! status assoc :state :up :last-sync (System/currentTimeMillis) :last r :error nil
                             :syncs (inc (:syncs @status 0)))))
                  (let [{:keys [events] :as w} (wait-events call opts cursor stop?)
                        changed (vec (distinct (keep :thread events)))
                        global? (some #(and (nil? (:thread %))
                                            (not (ignored-global-events (some-> (:kind %) keyword))))
                                      events)]
                    (when (and (or (seq changed) global?) (not (stop?)))
                      (let [since (- (System/currentTimeMillis) (:last-sync @status 0))]
                        (when (< since min-sync) (Thread/sleep (long (- min-sync since)))))
                      (let [r (if global? (sync! ctx opts) (sync-threads! ctx opts changed))]
                        (swap! status assoc :last-sync (System/currentTimeMillis) :last r :syncs (inc (:syncs @status 0)))))
                    [(:cursor w) b0]))
                (catch Exception e
                  (when (not= :down (:state @status))
                    (log! "sync failed, retrying with backoff:" (ex-message e)))
                  (swap! status assoc :state :down :error (ex-message e))
                  (let [deadline (+ (System/currentTimeMillis) backoff)]
                    (while (and (not (stop?)) (< (System/currentTimeMillis) deadline)) (Thread/sleep 50)))
                  [nil (min bmax (* 2 backoff))]))]
          (recur cursor' backoff'))))))

(defn start
  "Starts the background sync loop. Returns its handle {:thread :stopped
  :status}."
  [ctx]
  (let [opts (get-in ctx [:options :varv])
        h {:stopped (atom false) :status (atom {:state :starting})}
        body (fn [] (try (run-loop! ctx opts h)
                         (catch Throwable e (log! "loop ended:" (ex-message e)))))
        t (doto (Thread. ^Runnable body "utkik-varv") (.setDaemon true) (.start))]
    (assoc h :thread t)))

(defn stop [{:keys [stopped ^Thread thread]}]
  (reset! stopped true)
  (when thread (.join thread 3000))
  nil)

(defn- date-of [epoch-ms]
  (str (LocalDate/ofInstant (Instant/ofEpochMilli (long epoch-ms)) (ZoneId/systemDefault))))

(defn- option-id [card n]
  (let [o (nth (vec (:options card)) (dec n) nil)]
    (if (map? o) (:id o) o)))

(defn- message!
  [call t text id]
  (let [vt (varv! call :thread {:id t})]
    (if (seq (filter #(= :open (:state %)) (:asks vt)))
      (varv! call :reply! {:thread t :asks-version (:asks-version vt) :picks {} :note text} id)
      (let [r (call :steer! {:thread t :text text} id)]
        (when-not (#{:no-worker :not-running} (:error r))
          (ok! :steer! r))))))

(defn- attachment-line
  [path]
  (if (re-find #"(?i)\.(?:png|jpe?g)$" (str path))
    (format "[Image from the utkik: %s. See it with (look \"your question\" \"%s\").]" path path)
    (str "Attached file: " path)))

(defn- with-attachments
  [text attachments]
  (if (seq attachments)
    (str/join "\n" (remove str/blank? (cons text (map attachment-line attachments))))
    text))

(defn implementer-brief
  "Structured Worker brief for an Opus assignment dispatched to varv."
  [{:keys [ticket parent spec-path spec-sha text attachments]}]
  (str "Utkik Implementer Assignment [" ticket "]"
       (when parent (str " (parent design: " parent ")"))
       "\n"
       (when spec-path
         (str "Approved Design Spec: " spec-path
              (when spec-sha (str " (sha256: " (subs spec-sha 0 (min 12 (count spec-sha))) ")"))
              "\n"))
       "\nTask:\n" (with-attachments text attachments)
       "\n\nStop-by-impact rule: Implement strictly within the approved design/mandate. "
       "If you hit an architectural contradiction or missing design invariant, do NOT improvise — "
       "escalate to Gemini Neon with: utkik escalate " (or parent ticket) " \"<reason>\""))

(defn- assign-varv! [call {:keys [ticket assignment project workflow model text request-id withdrawn] :as decision}]
  (let [project (or (not-empty (str project)) "guix")
        title (str "[" ticket "] " (or (first-line text) ticket))
        vt (varv! call :thread! {:title title} (some-> request-id (str "/thread")))
        wf (or workflow :change)
        brief (implementer-brief decision)]
    (varv! call :start-worker! (cond-> {:thread vt :workflow wf :brief brief :backend :claude :project project}
                                 model (assoc :model model))
           (some-> request-id (str "/worker")))
    (if withdrawn
      (let [r (call :cancel! {:thread vt :reason "Cancelled from utkik"} (some-> request-id (str "/cancel")))]
        (when-not (#{:not-running :no-worker} (:error r)) (ok! :cancel! r))
        [])
      [{:command :assignment-started!
        :args {:assignment assignment
               :external-session vt
               :jump {:kind :varv-thread :thread vt}}}])))

(defn outbound
  "Carries DECISION to varv with CALL. Returns the utkik commands that
  follow: the card it settled, resolved, or :assignment-started! for :assign.
  Each write goes under an id made from DECISION's :request-id, so sending the
  decision again does nothing twice."
  [call {:keys [action thread card text attachments draft request-id] :as decision}]
  (if (= :assign action)
    (assign-varv! call decision)
    (let [t (or (:varv-thread decision)
                (get-in card [:stale-meta :varv-thread])
                (varv-id thread)
                (throw (ex-info (str "not a varv thread: " thread) {:error :invalid})))
          text (with-attachments text attachments)
          sid (:short-id card)
          meta (:stale-meta card)
          triage? (= :triage (:kind card))
          resolved [{:command :resolve-card! :args {:thread thread :card sid :state :resolved}}]
          write! (fn [command args] (varv! call command args request-id))
          reply (fn [extra] (write! :reply! (merge {:thread t :asks-version (:asks-version meta) :picks {} :note ""} extra)))]
      (case action
        :send
        (if card
          (do (reply (cond (:option draft) {:picks {sid (option-id card (:option draft))}}
                           (not (str/blank? (:text draft))) {:answers {sid (:text draft)}}
                           :else (throw (ex-info (str sid " has nothing to send") {:error :invalid}))))
              resolved)
          (do (message! call t text request-id) []))

        :note (do (message! call t text request-id) [])

        :approve
        (do (if (:revision meta)
              (write! :approve! {:thread t :ask sid :revision (:revision meta) :evidence-sha (:evidence-sha meta)})
              (reply {:answers {sid "Approved"}}))
            resolved)

        :accept
        (do (when-not triage? (throw (ex-info "accept takes a follow-up" {:error :invalid})))
            (write! :accept-followups! {:ids [sid]})
            resolved)

        :defer
        (do (write! :triage-followups!
                   (merge {:ids [sid] :to :deferred}
                          (if (:after decision)
                            {:after (:after decision)}
                            {:until (date-of (or (:due-at card) (+ (System/currentTimeMillis) 86400000)))})))
            [])

        :dismiss
        (do (cond triage? (write! :triage-followups! {:ids [sid] :to :dismissed})
                  (:archiving decision) nil
                  card (reply {:dismiss [sid]})
                  :else (write! :dismiss! {:thread t}))
            [])

        :cancel
        (let [r (call :cancel! {:thread t :reason (or (:reason decision) "Cancelled from utkik")} request-id)]
          (when-not (#{:not-running :no-worker} (:error r))
            (ok! :cancel! r))
          [])

        :archive
        (let [vt (varv! call :thread {:id t})]
          (when (or (not (:resolved-at vt)) (some #(= :open (:state %)) (:asks vt)))
            (write! :archive! {:thread t}))
          [])

        []))))

(defn dispatch [ctx decision]
  (let [call (caller (get-in ctx [:options :varv]))
        vid (or (varv-id (:thread decision))
                (get-in decision [:card :stale-meta :varv-thread])
                (when-let [t (:ok ((:call ctx) :thread {:id (:thread decision)}))]
                  (when (= :varv-thread (get-in t [:jump :kind]))
                    (get-in t [:jump :thread]))))
        decision (cond-> decision vid (assoc :varv-thread vid))]
    (locking lock (outbound call decision))))

(connector/register! {:source :varv :start start :stop stop :dispatch dispatch :attachments true})
