(ns varv.workflow
  "Runs pstack workflows as state machines. Gates run here, so a claim alone never advances a phase."
  (:require [varv.sysenv :as sysenv]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [varv.comments :as comments]
            [varv.conversation :as conversation]
            [varv.heavy :as heavy]
            [varv.prereview :as prereview]
            [varv.models :as models]
            [varv.session :as session]
            [clojure.string :as str]))

(def default-max-visits 3)

(defn state-root []
  (str (fs/path (sysenv/app-dir (or (sysenv/getenv "XDG_STATE_HOME") (fs/expand-home "~/.local/state")))
                "workflows")))

(defn session-run-file
  "The file that holds the run this varv conversation started. It sits beside the conversation's repl.port.
  Nil outside a varv conversation."
  []
  (when-let [port (sysenv/getenv "VARV_PORT_FILE")]
    (conversation/file (fs/parent port) :wf-run)))

(defn session-run-id
  "The run this varv conversation started, or nil when it has none."
  []
  (when-let [file (session-run-file)]
    (when (fs/exists? file) (str/trim (slurp file)))))

(defn- run-dir [id] (str (fs/path (state-root) id)))
(defn- journal-file [id] (str (fs/path (run-dir id) "journal.edn")))
(defn- evidence-dir [id] (str (fs/path (run-dir id) "evidence")))

(def gate-kinds #{:command :artifact :verdict :comments})

(def principles-dir
  "The pstack principles in desktop/build/varv/principles, found from this source file so the wf binary and the tests read the same copy."
  (str (fs/normalize (fs/path (fs/parent (str (fs/file (io/resource "varv/workflow.clj"))))
                              ".." ".." "principles"))))

(def skills-dir
  "varv's own skills, beside principles-dir. init.clj lists them for every Worker."
  (str (fs/normalize (fs/path principles-dir ".." "skills"))))

(def property-test-checklist
  "What `wf review` adds to every review brief, so a reviewer judges any changed test or .qnt spec by the same testing policy and checklist the Worker wrote it with."
  (str "When the diff adds or changes any test file or .qnt spec, apply the testing policy and Review checklist in "
       (fs/path skills-dir "property-tests" "SKILL.md")
       " to every test and spec it touches; hand-written example or mocked unit tests outside the 4 allowed kinds, new with-redefs or Thread/sleep, source-file string greps, unlinked .qnt specs, or any concrete checklist gap with the bug it lets through is a blocking problem."))

(def gate-weakening-check
  "What `wf review` adds to every review brief, so a pass bought by weakening a gate is caught (rattle's \"never get a pass by weakening a contract\")."
  (str "Treat any weakened gate in the diff as a blocking problem unless the task or the person asked for it: "
       "a test, property, generator, check step, lint rule or policy loosened or removed, an assertion relaxed, "
       "or a new skip, ok-marker, exemption, allowlist row or opt-out comment that lets the change pass."))

(def comment-checklist
  "What `wf review` adds to every review brief, for the comment rules a script cannot judge. The :comments gate catches the mechanical ones."
  (str "Read every comment and docstring the diff adds or edits. "
       "Fail only when a comment or docstring actively contradicts the code or names a thread or task (T123, W456); "
       "report minor comment wording, restatement, or verbosity issues as non-blocking nits rather than failing the review."))

(defn principle-file [principle]
  (str (fs/path principles-dir (str "principle-" principle) "SKILL.md")))

(defn principles-text
  "The full text of each named principle skill, without its YAML header and with absolute links,
  so a phase brief carries the rules it names wherever the agent runs."
  [principles]
  (str/join "\n\n"
            (for [p principles]
              (str "<principle name=\"" p "\">\n"
                   (-> (slurp (principle-file p))
                       (str/replace #"(?s)\A---\n.*?\n---\n" "")
                       (str/replace "](../" (str "](" principles-dir "/"))
                       str/trim)
                   "\n</principle>"))))

(def run-commands #{:repro :check :bench})

(defn workflow-problems
  "Why a workflow definition cannot run, as strings. Empty when it can.
  A reference to a missing phase would otherwise enter a phase with no gates and finish the run."
  [wf]
  (let [phases (:phases wf)
        ref-problem (fn [where target]
                      (when-not (contains? phases target)
                        (str where " names missing phase " (pr-str target))))]
    (vec
     (concat
      (when-not (and (map? phases) (seq phases)) ["no :phases"])
      (keep identity [(ref-problem ":start" (:start wf))])
      (for [r (:requires wf) :when (not (#{:check :bench} r))]
        (str ":requires names unknown flag " (pr-str r)))
      (for [[p spec] phases
            problem (concat
                     [(when (some? (:next spec)) (ref-problem (str p " :next") (:next spec)))
                      (when (some? (:on-fail spec)) (ref-problem (str p " :on-fail") (:on-fail spec)))]
                     (let [ps (:principles spec)]
                       (cond (nil? ps) nil
                             (not (and (vector? ps) (every? string? ps)))
                             [(str p " :principles is not a vector of strings")]
                             :else (for [pr ps :when (not (fs/exists? (principle-file pr)))]
                                     (str p " names missing principle " (pr-str pr)))))
                     (map-indexed
                      (fn [i {:keys [kind cmd path] :as g}]
                        (let [at (str p " gate " i)]
                          (cond
                            (not (gate-kinds kind)) (str at " has unknown :kind " (pr-str kind))
                            (and (= :command kind) (not (or (run-commands cmd) (string? cmd))))
                            (str at " has :cmd " (pr-str cmd) ", not a string or one of " (pr-str run-commands))
                            (and (= :artifact kind) (not (string? path))) (str at " has no string :path")
                            (and (= :verdict kind) (not (string? (:criteria g)))) (str at " has no string :criteria")
                            (and (some? (:observe-until g)) (not (and (string? (:observe-until g)) (re-matches #"\d{4}-\d\d-\d\d" (:observe-until g)))))
                            (str at " has :observe-until " (pr-str (:observe-until g)) ", not a yyyy-mm-dd date"))))
                      (:gates spec)))
            :when problem]
        problem)))))

(defn validate-workflow [wf]
  (when-let [problems (seq (workflow-problems wf))]
    (throw (ex-info (str "invalid workflow " (some-> (:workflow wf) name) ": " (str/join "; " problems))
                    {:workflow (:workflow wf) :problems (vec problems)})))
  wf)

(defn load-workflow [wf-name]
  (if-let [res (io/resource (str "varv/workflows/" (name wf-name) ".edn"))]
    (validate-workflow (edn/read-string (slurp res)))
    (throw (ex-info (str "unknown workflow " (name wf-name)) {:workflow wf-name}))))

(defn run-workflow
  "The definition a run started with, so editing a workflow file never changes a run in progress.
  Runs started before definitions were journaled fall back to the current file."
  [st]
  (or (:definition st) (load-workflow (:workflow st))))

(defn fold-event [st {:keys [type] :as e}]
  (case type
    :start   (merge st (select-keys e [:id :workflow :definition :cwd :task :repro :check :bench :phase])
                    {:status :active :visits {(:phase e) 1} :verdicts []})
    :verdict (update st :verdicts conj e)
    :attest  (assoc st :last-attest e)
    :enter   (-> st
                 (assoc :phase (:phase e))
                 (assoc-in [:visits (:phase e)] (:visit e)))
    :set     (merge st (select-keys e [:repro :check :bench]))
    :abandon (assoc st :status :abandoned :abandon-reason (:reason e))
    :done    (assoc st :status :done)
    :block   (assoc st :status :blocked :block-reason (:reason e))))

(defn replay [events] (reduce fold-event {} events))

(defn- verdict-for [st phase visit]
  (last (filter #(and (= phase (:phase %)) (= visit (:visit %))) (:verdicts st))))

(defn- enter [wf st phase]
  (let [visit (inc (get-in st [:visits phase] 0))
        cap (get (get-in wf [:phases phase]) :max-visits default-max-visits)]
    (cond
      (not (contains? (:phases wf) phase))
      [{:type :block :phase phase :reason (str "unknown phase " (pr-str phase))}]
      (> visit cap)
      [{:type :block :phase phase :reason (str "phase " (name phase) " exceeded " cap " visits")}]
      :else [{:type :enter :phase phase :visit visit}])))

(defn- failed? [g] (and (not (:pass? g)) (not (:pending? g))))

(defn outcome
  "A failed gate outranks a pending one, so missing evidence never hides behind a waiting verdict."
  [results]
  (cond (some failed? results) :fail
        (some :pending? results) :pending
        :else :pass))

(defn decide
  "Events that follow one attest. Pure: the phase spec and the gate results decide.
  CASCADED? marks an attest that a pass in the phase before ran on its own
  (see attest!): its fail records nothing more, so an early attest never costs
  the phase a visit."
  [wf st results & {:keys [cascaded?]}]
  (let [phase (:phase st)
        spec (get-in wf [:phases phase])]
    (cond
      (= :pending (outcome results)) []
      (and cascaded? (= :fail (outcome results))) []
      (= :pass (outcome results)) (if-let [nxt (:next spec)]
                                   (enter wf st nxt)
                                   [{:type :done}])
      :else (enter wf st (or (:on-fail spec) phase)))))

(defn- sha256 [s]
  (let [digest (.digest (java.security.MessageDigest/getInstance "SHA-256")
                        (.getBytes ^String s "UTF-8"))]
    (apply str (map #(format "%02x" (bit-and % 0xff)) digest))))

(defn- command-text [st cmd]
  (if (keyword? cmd) (get st cmd) cmd))

(def default-timeout-seconds 600)

(defn- shell-quote [s]
  (str "'" (str/replace (str s) "'" "'\\''") "'"))

(def check-cache-ttl-ms
  "How long a verified passing :check result for an unchanged jj tree stays
  reusable, avoiding back-to-back duplicate heavy runs between implement and wf attest."
  (* 30 60 1000))

(defn- check-cache-dir []
  (str (fs/path (state-root) "check-cache")))

(defn- jj-tree-id [dir ignore-wc?]
  (when (and dir (fs/exists? (fs/path dir ".jj")))
    (try
      (let [args (cond-> ["jj"] ignore-wc? (conj "--ignore-working-copy")
                         true (into ["log" "--no-graph" "-r" "@" "-T" "commit_id"]))
            {:keys [exit out]} (apply p/shell {:dir dir :out :string :err :discard :continue true} args)]
        (when (zero? exit) (not-empty (str/trim out))))
      (catch Exception _ nil))))

(defn tree-fingerprint
  "Content identity of the jj working tree at DIR plus any jj repo linked under
  DIR/deps. Returns nil outside a jj repo so non-jj temp dirs never reuse cache."
  [dir]
  (when-let [tid (jj-tree-id dir false)]
    (let [deps-dir (fs/path dir "deps")
          deps (when (fs/directory? deps-dir)
                 (into (sorted-map)
                       (for [entry (sort-by #(str (fs/file-name %)) (fs/list-dir deps-dir))
                             :let [real (try (str (fs/real-path entry)) (catch Exception _ nil))
                                   dtid (when real (jj-tree-id real true))]
                             :when dtid]
                         [(str (fs/file-name entry)) dtid])))]
      {:tree-id tid :deps (or deps {})})))

(defn- repo-identity
  "Shared repository identity for DIR so all jj workspaces of the same repo
  share wf's check cache, while distinct repos (including temp test repos) stay
  isolated."
  [dir]
  (let [jj-repo (fs/path dir ".jj" "repo")]
    (try
      (cond
        (fs/regular-file? jj-repo)
        (let [target (str/trim (slurp (str jj-repo)))]
          (str (fs/canonicalize (if (fs/absolute? target) target (fs/path (fs/parent jj-repo) target)))))
        (fs/directory? jj-repo)
        (str (fs/canonicalize jj-repo))
        :else
        (str (fs/normalize (str dir))))
      (catch Exception _ (str (fs/normalize (str dir)))))))

(defn check-cache-key
  "Cache key for passing command CMD in DIR at tree fingerprint FP. Keys on the
  shared jj repository identity rather than workspace path so sibling Workers on
  the same tree share green check results."
  [dir cmd fp]
  (let [env-sig (str/join "|" (map #(or (sysenv/getenv %) "") ["PATH" "ZIG" "MALM" "GUIX_ENVIRONMENT"]))]
    (sha256 (pr-str [(repo-identity dir) cmd fp env-sig]))))

(defn check-cache-lookup
  "Cached passing output {:out :err :at :tree-id} for CMD in DIR at FP, or nil
  when absent, expired, or bypassed via WF_FRESH=1."
  [dir cmd fp]
  (when (and fp (not= "1" (sysenv/getenv "WF_FRESH")))
    (let [f (fs/path (check-cache-dir) (str (check-cache-key dir cmd fp) ".edn"))]
      (when (fs/regular-file? f)
        (try
          (let [m (edn/read-string (slurp (str f)))
                age (- (System/currentTimeMillis) (long (or (:at m) 0)))]
            (when (and (= 0 (:exit m)) (<= 0 age check-cache-ttl-ms))
              m))
          (catch Exception _ nil))))))

(defn check-cache-store!
  "Record a passing run of CMD in DIR at unchanged tree fingerprint FP."
  [dir cmd out err fp]
  (when fp
    (try
      (let [d (check-cache-dir)
            f (str (fs/path d (str (check-cache-key dir cmd fp) ".edn")))
            tmp (str f "." (System/nanoTime) ".tmp")]
        (fs/create-dirs d)
        (spit tmp (pr-str {:at (System/currentTimeMillis) :exit 0 :cmd cmd :tree-id (:tree-id fp)
                           :out (str out) :err (str err)}))
        (fs/move tmp f {:replace-existing true}))
      (catch Exception _ nil))))

(defn- wrap-heavy-with-timeout
  "Wrap CMD with a timeout of LIMIT seconds inside the heavy slot, letting a
  leading `guix shell ... -- <heavy>` resolve its profile outside the lock.
  A gate gives up on the slot after default-timeout-s, even in a job. A check
  guix-builder can run goes there first, with the same limit (heavy/builder-first)."
  [cmd limit dir]
  (let [wrap #(heavy/wrap (str "timeout " limit " sh -c " (shell-quote %)) :timeout-s (heavy/default-timeout-s))]
    (if-let [{:keys [prefix inner cd-dir]} (heavy/split-guix-shell cmd)]
      (let [eff-dir (if (and cd-dir dir) (str (fs/path (fs/expand-home (str dir)) (fs/expand-home cd-dir))) (or cd-dir dir))]
        (if (= :heavy (heavy/slot-kind inner :dir eff-dir))
          (str prefix " bash -c " (shell-quote (wrap inner)))
          (wrap cmd)))
      (heavy/builder-first cmd (wrap cmd) :limit-s limit))))

(defn- run-command [id st phase visit i gate]
  (if-let [cmd (command-text st (:cmd gate))]
    (let [limit (get gate :timeout default-timeout-seconds)
          ;; Run heavy check commands under the machine-wide heavy-job slot so
          ;; concurrent Workers' wf attest gates serialize instead of thrashing
          ;; the laptop, and time only the check itself, not queue wait.
          ;; A check.sh marked to take the slot itself (heavy/self-marker) runs
          ;; outside it, so an all-cached check needs no slot; the limit then
          ;; applies once it holds the slot, and the outer timeout leaves room
          ;; for its wait.
          dir (or (:cwd st) (str (fs/cwd)))
          cacheable? (and (= :check (:cmd gate)) (= :zero (get gate :expect :zero)))
          fp-before (when cacheable? (tree-fingerprint dir))
          cached (when fp-before (check-cache-lookup dir cmd fp-before))
          evidence (str (evidence-dir id) "/" (name phase) "-" visit "-" i ".txt")]
      (if cached
        (let [text (str (:out cached) (:err cached) "\n[wf check cache hit for tree " (:tree-id cached) "]")]
          (spit evidence (str "$ " cmd "\n" text "\nexit 0\n"))
          {:index i :kind :command :cmd cmd :exit 0 :evidence evidence :sha256 (sha256 text)
           :timed-out? false :cached? true :pass? true})
        (let [heavy? (and (= :heavy (heavy/slot-kind cmd :dir dir)) (not (heavy/held?)))
              self? (and (not heavy?) (not (heavy/held?)) (heavy/self-slotted? cmd :dir dir))
              {:keys [exit out err]} (cond
                                       heavy?
                                       (p/shell {:dir (:cwd st) :out :string :err :string :continue true}
                                                "bash" "-c" (wrap-heavy-with-timeout cmd limit dir))
                                       self?
                                       (p/shell {:dir (:cwd st) :out :string :err :string :continue true
                                                 :extra-env {heavy/run-timeout-var (str limit)
                                                             heavy/timeout-var (str (heavy/default-timeout-s))}}
                                                "timeout" (str (+ limit (heavy/default-timeout-s) 60)) "sh" "-c" cmd)
                                       :else
                                       (p/shell {:dir (:cwd st) :out :string :err :string :continue true}
                                                "timeout" (str limit) "sh" "-c" cmd))
              timed-out? (= 124 exit)
              ;; The slot wrapper gave up waiting, or the person took the check out
              ;; of the queue, so it has no result: the gate is pending, which
              ;; records the attest without spending a visit.
              cancelled? (str/includes? (str err) heavy/cancelled-line)
              ;; A signal, such as job-kill!'s, that ended the wait: the check never began.
              killed? (and (or heavy? self?) (#{130 137 143} exit) (heavy/ended-waiting? err))
              queued? (or killed?
                          (and (or heavy? self?) (= heavy/timeout-exit exit)
                               (or cancelled? (str/includes? (str err) "varv: gave up after "))))
              text (str out err (when timed-out? (str "\ntimed out after " limit "s")))
              res (cond-> {:index i :kind :command :cmd cmd :exit exit :evidence evidence :sha256 (sha256 text)
                           :timed-out? timed-out?
                           :pass? (and (not timed-out?) (not queued?)
                                       (if (= :zero (get gate :expect :zero)) (zero? exit) (not (zero? exit))))}
                    queued? (assoc :queued? true :pending? true)
                    killed? (assoc :killed? true)
                    (and queued? cancelled?) (assoc :cancelled? true))]
          (when (and cacheable? (:pass? res) fp-before (= fp-before (tree-fingerprint dir)))
            (check-cache-store! dir cmd out err fp-before))
          (spit evidence (str "$ " cmd "\n" text "\nexit " exit "\n"))
          res)))
    (if (:optional gate)
      {:index i :kind :command :skipped? true :pass? true}
      {:index i :kind :command :pass? false
       :detail (str "no " (name (:cmd gate)) " command was given; add one with wf set --" (name (:cmd gate)) " CMD")})))

(defn- run-comments
  "The :comments gate: the added comments of the run's repo that break a
  rule (varv.comments), written to the evidence. A directory with no jj repo
  or no trunk has no diff to read, so the gate passes there, marked skipped."
  [id st phase visit i]
  (let [{:keys [diff skipped]} (comments/repo-diff (:cwd st))
        found (when diff (comments/findings diff))
        evidence (str (evidence-dir id) "/" (name phase) "-" visit "-" i ".txt")]
    (spit evidence (if skipped (str "skipped: " skipped "\n") (comments/report found)))
    (cond-> {:index i :kind :comments :evidence evidence :pass? (empty? found) :count (count found)}
      skipped (assoc :skipped? true :detail skipped))))

(defn- run-artifact [id i gate]
  (let [f (fs/path (evidence-dir id) (:path gate))]
    {:index i :kind :artifact :path (str f)
     :pass? (boolean (and (fs/exists? f) (pos? (fs/size f))))}))

(defn today
  "Today's date in UTC as yyyy-mm-dd, which :observe-until compares with."
  []
  (str (java.time.LocalDate/now java.time.ZoneOffset/UTC)))

(defn observing?
  "Whether verdict GATE only records its verdict today: it has an
  :observe-until date still ahead."
  [gate]
  (boolean (when-let [until (:observe-until gate)] (neg? (compare (today) until)))))

(defn- diff-hash [sources] (sha256 (pr-str sources)))

(defn- run-verdict
  "The verdict gate's result. In observe mode a fail passes too, marked
  :observed, so the verdict is recorded without blocking the run.
  An early review verdict (recorded before entering the review phase) counts
  only while its diff hash still matches the current diff and evidence."
  [id st phase visit i gate]
  (if-let [v (verdict-for st phase visit)]
    (let [stale-early? (and (:early v) (:diff v)
                            (not= (:diff v) (diff-hash (prereview/sources (:cwd st) (evidence-dir id)))))
          observed? (observing? gate)]
      (if stale-early?
        {:index i :kind :verdict :criteria (:criteria gate) :pending? true :detail "early review diff changed; re-run wf review"}
        (cond-> {:index i :kind :verdict :criteria (:criteria gate) :reviewer (:reviewer v)
                 :pass? (or observed? (= :pass (:verdict v)))}
          observed? (assoc :observed (:verdict v) :observe-until (:observe-until gate)))))
    {:index i :kind :verdict :criteria (:criteria gate) :pending? true}))

(defn- run-gates [wf id st]
  (let [phase (:phase st)
        visit (get-in st [:visits phase])
        gates (get-in wf [:phases phase :gates])]
    (loop [idx 0 xs gates acc [] fast-failed? false]
      (if-let [gate (first xs)]
        (let [res (case (:kind gate)
                    :command (if fast-failed?
                               {:index idx :kind :command :cmd (command-text st (:cmd gate))
                                :skipped? true :pass? true :detail "skipped: earlier fast gate failed"}
                               (run-command id st phase visit idx gate))
                    :artifact (run-artifact id idx gate)
                    :comments (run-comments id st phase visit idx)
                    :verdict  (run-verdict id st phase visit idx gate))
              now-failed? (or fast-failed? (and (= :comments (:kind gate)) (not (:pass? res))))]
          (recur (inc idx) (rest xs) (conj acc res) now-failed?))
        acc))))

(defn- read-journal
  "A torn last line is what a crash mid-write leaves. It was never committed, so it is dropped and the file is
  rewritten without it. A bad line anywhere else means corruption, and reading stops."
  [id]
  (let [lines (vec (remove str/blank? (str/split-lines (slurp (journal-file id)))))
        parsed (mapv #(try (let [v (edn/read-string %)] (if (and (map? v) (:type v)) v ::torn))
                           (catch Exception _ ::torn))
                     lines)
        torn (keep-indexed (fn [i v] (when (= ::torn v) i)) parsed)]
    (cond
      (empty? torn) parsed
      (= [(dec (count lines))] (vec torn))
      (do (spit (journal-file id) (apply str (map #(str % "\n") (butlast lines))))
          (binding [*out* *err*] (println "wf: dropped a torn last journal line in run" id))
          (vec (butlast parsed)))
      :else (throw (ex-info (str "journal corrupt at line " (inc (first torn)) " of run " id) {:id id})))))

(defn- current [id]
  (when-not (fs/exists? (journal-file id))
    (throw (ex-info (str "no run named " id) {:id id})))
  (replay (read-journal id)))

(defn- locked
  "F's value, called while this process holds run ID's lock file, which closing
  the channel releases, so one wf's read-decide-append never interleaves with
  another's."
  [id f]
  (locking locked
    (with-open [ch (java.nio.channels.FileChannel/open
                    (fs/path (run-dir id) "lock")
                    (into-array java.nio.file.OpenOption [java.nio.file.StandardOpenOption/CREATE
                                                          java.nio.file.StandardOpenOption/WRITE]))]
      (.lock ch)
      (f))))

(defn- append! [id event]
  (let [e (assoc event :at (str (java.time.Instant/now)))]
    (spit (journal-file id) (str (pr-str e) "\n") :append true)
    e))

(def ^:private required-flag-help
  {:check "a command that proves the change"
   :bench "a command that measures the metric"})

(defn start! [wf-name {:keys [cwd task repro check bench]}]
  (let [wf (load-workflow wf-name)
        given {:check check :bench bench}]
    (doseq [req (:requires wf)]
      (when (nil? (get given req))
        (throw (ex-info (str (name wf-name) " needs --" (name req) ", " (required-flag-help req))
                        {:workflow wf-name}))))
    (let [id (str (.format (java.time.LocalDateTime/now)
                           (java.time.format.DateTimeFormatter/ofPattern "yyyyMMdd-HHmmss-SSS"))
                  "-" (name wf-name))]
      (fs/create-dirs (evidence-dir id))
      (append! id {:type :start :id id :workflow wf-name :definition wf
                   :cwd (str (fs/canonicalize (or cwd ".")))
                   :task task :repro repro :check check :bench bench :phase (:start wf)})
      (when-let [file (session-run-file)] (spit file id))
      id)))

(defn set-commands!
  "Gives active run ID new run commands, a map with any of :repro :check :bench. The next attest uses them."
  [id cmds]
  (locked id #(let [st (current id)
                    cmds (into {} (filter (comp some? val)) (select-keys cmds [:repro :check :bench]))]
                (when-not (= :active (:status st))
                  (throw (ex-info (str "run is " (name (:status st))) {:id id})))
                (when (empty? cmds)
                  (throw (ex-info "set needs --repro, --check or --bench" {:id id})))
                (append! id (merge {:type :set} cmds)))))

(defn abandon!
  "Retires run ID so it no longer counts as the default run. Done runs stay done."
  [id reason]
  (locked id #(let [st (current id)]
                (when-not (#{:active :blocked} (:status st))
                  (throw (ex-info (str "run is " (name (:status st)) ", nothing to abandon") {:id id})))
                (append! id {:type :abandon :reason reason}))))

(defn- abandoned? [id]
  (try (= :abandoned (:status (current id))) (catch Exception _ false)))

(defn- live? [id]
  (and (fs/exists? (journal-file id)) (not (abandoned? id))))

(defn status [id]
  (let [st (current id)]
    (assoc st :brief (get-in (run-workflow st) [:phases (:phase st) :brief])
              :principles (get-in (run-workflow st) [:phases (:phase st) :principles])
              :evidence (evidence-dir id))))

(declare attest-once!)

(defn- refuse-stale-fail!
  "Throws when run ST waits on a review whose fail judged a diff that has
  changed since. Attesting would spend a visit on a verdict the fix may have
  answered. A fail on the current diff still sends the run back, and an
  observed one blocks nothing, so both go through."
  [wf id st]
  (let [phase (:phase st)
        {:keys [verdict diff]} (verdict-for st phase (get-in st [:visits phase]))]
    (when (and (= :fail verdict) diff
               (some #(and (= :verdict (:kind %)) (not (observing? %))) (get-in wf [:phases phase :gates]))
               (not= diff (diff-hash (prereview/sources (:cwd st) (evidence-dir id)))))
      (throw (ex-info "the diff changed since the latest review failed it: run wf review first. Nothing was recorded and no visit was spent."
                      {:id id})))))

(defn attest!
  "Runs the gates of run ID's phase, then records them and what follows. The
  gates can take minutes, so the record is made only if the run is still
  active at the phase and visit they ran for; otherwise nothing is recorded.

  In a workflow with :cascade, a pass goes straight on to the next phase that
  has gates and attests it with the same claim, so one attest passes every
  gate that is ready. It stops at a pending or failing gate, or at a phase
  without gates, whose attest is the claim itself. Returns the last step's
  {:outcome :results}, with every step under :steps."
  [id claim]
  (loop [steps [] cascaded? false]
    (let [r (attest-once! id claim cascaded?)
          steps (conj steps (-> r (assoc :phase (:attested r)) (dissoc :attested)))
          st (current id)
          wf (run-workflow st)]
      (if (and (:cascade wf) (= :pass (:outcome r)) (= :active (:status st))
               (seq (get-in wf [:phases (:phase st) :gates]))
               (< (count steps) (count (:phases wf))))
        (recur steps true)
        (-> r (dissoc :attested) (assoc :steps steps))))))

(defn- attest-once! [id claim cascaded?]
  (let [st (current id)
        at (fn [s] [(:status s) (:phase s) (get-in s [:visits (:phase s)])])]
    (when-not (= :active (:status st))
      (throw (ex-info (str "run is " (name (:status st))) {:id id})))
    (let [wf (run-workflow st)
          _ (refuse-stale-fail! wf id st)
          results (run-gates wf id st)
          result (outcome results)]
      (locked id #(let [now (current id)]
                    (when (not= (at st) (at now))
                      (let [[status phase visit] (at now)]
                        (throw (ex-info (str "the run moved while the gates ran, to phase " (name phase) " visit " visit
                                             " status " (name status) "; nothing was recorded")
                                        {:id id}))))
                    (let [attested (append! id (cond-> {:type :attest :phase (:phase st)
                                                        :visit (get-in st [:visits (:phase st)])
                                                        :claim claim :outcome result :gates results}
                                                 cascaded? (assoc :cascaded true)))]
                      (doseq [e (decide wf (fold-event st attested) results :cascaded? cascaded?)]
                        (append! id e)))))
      {:outcome result :results results :attested (:phase st)})))

(defn verdict!
  "Records a verdict from a named human. Agents use review!, which runs a reviewer they do not control."
  [id reviewer verdict note]
  (when (str/blank? reviewer)
    (throw (ex-info "verdict needs --human NAME" {})))
  (when-not (#{:pass :fail} verdict)
    (throw (ex-info "verdict must be pass or fail" {:verdict verdict})))
  (locked id #(let [st (current id)]
                (append! id {:type :verdict :phase (:phase st) :visit (get-in st [:visits (:phase st)])
                             :reviewer reviewer :source :human :verdict verdict :note note}))))

(defn- last-assistant-text [messages]
  (let [c (:content (last (filter #(= "assistant" (:role %)) messages)))]
    (cond (string? c) c
          (sequential? c) (str/join "\n" (keep :text c))
          :else "")))

(defn- parse-verdict [text]
  (when-let [m (last (re-seq #"(?m)^\s*VERDICT:\s*(pass|fail)\b" text))]
    (keyword (second m))))

(def default-review-model
  "A reviewer must be at least as strong as the agent it judges. Haiku accepted a sloppy mechanism note that Sonnet
  rejected, and the agents doing the work include Opus and Fable."
  models/opus)

(def sonnet-review-model
  "Cheaper reviewer for small, low-risk diffs with no formal specs, security
  surfaces, or cross-boundary shape.md contracts."
  "claude/claude-sonnet-5-5")

(def ^:private high-risk-review-path-re
  #"(?i)(\.malm$|\.qnt$|policy\.edn$|biogate|sandbox|auth|security|MODULE\.bazel$)")

(defn small-low-risk-diff?
  "Whether SOURCES (list of [name git-diff] pairs) and optional EV-DIR represent
  a small (< 150 changed lines), low-risk diff eligible for Sonnet review:
  non-empty, no high-risk paths (Malm/Quint/policy/biogate/sandbox/auth/Bazel),
  and no boundary-crossing shape.md in EV-DIR."
  ([sources] (small-low-risk-diff? sources nil))
  ([sources ev-dir]
   (if (and ev-dir (fs/regular-file? (fs/path ev-dir "shape.md")))
     false
     (let [{:keys [changed risky?]}
           (reduce
            (fn [acc [_ diff]]
              (reduce
               (fn [{:keys [changed risky?] :as st} line]
                 (cond
                   (or (str/starts-with? line "+++ b/") (str/starts-with? line "--- a/"))
                   (let [p (subs line 6)]
                     (cond-> st (re-find high-risk-review-path-re p) (assoc :risky? true)))
                   (or (str/starts-with? line "+++ ") (str/starts-with? line "--- "))
                   st
                   (or (str/starts-with? line "+") (str/starts-with? line "-"))
                   (assoc st :changed (inc changed))
                   :else st))
               acc (str/split-lines (str diff))))
            {:changed 0 :risky? false}
            sources)]
       (and (pos? changed) (< changed 150) (not risky?))))))

(defn review-model
  "The model `wf review` runs on: explicit MODEL, else WF_REVIEW_MODEL, else
  VARV_MODEL when the Worker itself runs on a Fable model (so a Fable Worker is
  not reviewed by a weaker Opus), else sonnet-review-model when :small-low-risk?
  holds, else default-review-model."
  ([model] (review-model model nil))
  ([model {:keys [small-low-risk?]}]
   (or model
       (sysenv/getenv "WF_REVIEW_MODEL")
       (let [wm (sysenv/getenv "VARV_MODEL")]
         (when (and wm (str/includes? wm "fable")) wm))
       (when small-low-risk? sonnet-review-model)
       default-review-model)))

(def ^:private verdict-nudges
  "Follow-ups asking for the missing VERDICT line. A turn that ends in text is a report, not always the end of the work."
  2)

(defn- cap-text [s max-chars label]
  (when (and s (not (str/blank? s)))
    (if (<= (count s) max-chars)
      s
      (str (subs s 0 max-chars) "\n... [" label " truncated: " (count s) " chars total; inspect repo/evidence directly for the rest]"))))

(def ^:private own-commits
  "The revset of the commits a review judges: those under the working copy that
  have not landed, or its last five mutable ones in a repo with no trunk."
  (str "coalesce(" comments/landed-heads " ~ root(), roots(ancestors(@, 5) & mutable())-)..@"))

(defn- review-packet
  "Pre-bundle the run's own commits, their git-format diff, evidence file listing, key
  notes, and the latest gate log into turn 1 so the reviewer does not burn
  initial turns discovering them or re-running the heavy check suite."
  [cwd ev-dir]
  (let [sh (fn [& args]
             (try (let [{:keys [exit out]} (apply p/shell {:dir cwd :out :string :err :discard :continue true} args)]
                    (when (zero? exit) (not-empty (str/trim out))))
                  (catch Exception _ nil)))
        jj? (and cwd (fs/exists? (fs/path cwd ".jj")))
        log (when jj? (sh "jj" "log" "--no-graph" "-r" own-commits "-T" "change_id.short() ++ \" \" ++ description.first_line() ++ \"\\n\""))
        diff (when jj? (cap-text (sh "jj" "diff" "--git" "-r" own-commits) 40000 "diff"))
        ev-files (when (and ev-dir (fs/directory? ev-dir))
                   (->> (fs/list-dir ev-dir) (map #(str (fs/file-name %))) sort vec))
        notes (for [name ["shape.md" "mechanism.md"]
                    :let [p (fs/path ev-dir name)]
                    :when (fs/regular-file? p)]
                (str "--- evidence/" name " ---\n" (cap-text (slurp (str p)) 12000 name)))
        gate-logs (->> ev-files (filter #(re-matches #"(implement|verify|reproduce)-\d+-\d+\.txt" %)) sort)
        cmd-gate (last (filter #(str/ends-with? % "-0.txt") gate-logs))
        last-gate (last gate-logs)
        picked-gates (distinct (remove nil? [cmd-gate last-gate]))
        gate-sections (for [g picked-gates
                            :let [s (slurp (str (fs/path ev-dir g)))]]
                        (str "--- evidence/" g " (tail) ---\n"
                             (if (> (count s) 8000) (str "...\n" (subs s (- (count s) 8000))) s)))
        parts (remove str/blank?
                      [(when log (str "--- commits ---\n" log))
                       (when diff (str "--- diff ---\n" diff))
                       (when (seq ev-files) (str "--- evidence files ---\n" (str/join ", " ev-files)))
                       (when (seq notes) (str/join "\n\n" notes))
                       (when (seq gate-sections) (str/join "\n\n" gate-sections))])]
    (when (seq parts)
      (str "\n\nPre-bundled review packet:\n\n" (str/join "\n\n" parts)))))

(defn re-review-note
  "The brief section for a re-review: the last failed verdict recorded for
  PHASE in VERDICTS, so the reviewer checks those blockers first and does not
  re-derive a whole new list. Nil when no review has failed yet."
  [verdicts phase]
  (when-let [prev (last (filter #(and (= phase (:phase %)) (= :fail (:verdict %)) (string? (:note %))) verdicts))]
    (str "This is a re-review. The last review failed with the note below. First check each blocker it names is fixed. "
         "Fail again only for a blocker still unfixed, or for a defect the new diff introduces that you show with a command or a quoted line; "
         "a first review was exhaustive, so do not widen the scope.\n\nPrevious failed review:\n"
         (cap-text (:note prev) 6000 "previous note") "\n\n")))

(defn- find-verdict-phase
  "Return [phase gate] for the workflow's verdict gate (for --early parallel review)."
  [wf]
  (some (fn [[p defn]]
          (when-let [g (first (filter #(= :verdict (:kind %)) (:gates defn)))]
            [p g]))
        (:phases wf)))

(defn review!
  "Runs a fresh varv conversation that judges the verdict gate, then records its verdict.
  The reviewer shares no context with the agent that did the work.
  With :early true, allows running the review concurrently with earlier phases
  (such as :implement) and records the verdict for the upcoming :review visit,
  bound to the current diff hash."
  [id & {:keys [model early]}]
  (let [st (current id)
        wf (run-workflow st)
        cur-phase (:phase st)
        cur-gate (first (filter #(= :verdict (:kind %)) (get-in wf [:phases cur-phase :gates])))
        [phase visit gate early?]
        (cond
          cur-gate [cur-phase (get-in st [:visits cur-phase]) cur-gate false]
          early (if-let [[vp vg] (find-verdict-phase wf)]
                  [vp (inc (get-in st [:visits vp] 0)) vg true]
                  (throw (ex-info "workflow has no review gate" {})))
          :else (throw (ex-info (str "phase " (name cur-phase) " has no review gate"
                                     (when (:cascade wf) "; run wf attest first, or pass --early to run review in parallel with checks")) {})))
        sources (prereview/sources (:cwd st) (evidence-dir id))
        {:keys [findings report]} (prereview/lint sources)
        _ (when (seq findings)
            (throw (ex-info (str "wf review: no reviewer started and no verdict recorded, as the diff breaks " (count findings)
                                 " rule(s) a reviewer would fail it for. Fix them and run wf review again.\n\n" report)
                            {:findings findings})))
        dir (str (run-dir id) "/reviews/" (name phase) "-" visit "-" (System/currentTimeMillis))
        rereview (re-review-note (:verdicts st) phase)
        small? (small-low-risk-diff? sources (evidence-dir id))
        brief (str "You are an independent reviewer. Judge one claim. Do not change any files.\n\n"
                   rereview
                   "Criteria: " (:criteria gate) "\n"
                   "Task: " (:task st) "\n"
                   "Repo: " (:cwd st) "\n"
                   "Evidence directory: " (evidence-dir id) "\n\n"
                   property-test-checklist "\n\n"
                   gate-weakening-check "\n\n"
                   comment-checklist "\n\n"
                   "The diff, commits, and key evidence are pre-bundled below. Do not re-run the full check suite (which contends for the heavy-job slot) when the diff and gate logs already establish it; run only fast targeted checks if something looks inconsistent. "
                   "Complete the full review in one pass and report every blocking problem together rather than stopping at the first issue. "
                   "Fail only for a blocking problem you can show: a command you ran and its output, or a quoted line of the evidence or the repo that breaks the criteria. Mention non-blocking nits or suggestions without failing the review. "
                   "Finish with one line, VERDICT: pass or VERDICT: fail, then a short reason that names that proof."
                   (review-packet (:cwd st) (evidence-dir id)))
        s (session/new-session (cond-> {:dir dir :init nil :cwd (:cwd st)
                                        :model (review-model model {:small-low-risk? small?})
                                        :make-engine models/engine :emit (fn [_])}
                                 rereview (assoc :effort "low")))]
    (try
      (session/start-repl! s)
      (session/prompt! s brief)
      (loop [n 0]
        (when (and (< n verdict-nudges) (not (parse-verdict (last-assistant-text (:messages @s)))))
          (session/prompt! s "Your reply has no VERDICT line yet. Finish the review, then end with one line, VERDICT: pass or VERDICT: fail, and a short reason.")
          (recur (inc n))))
      (let [text (last-assistant-text (:messages @s))
            v (parse-verdict text)]
        (when-not v
          (throw (ex-info "reviewer gave no VERDICT line" {:reply text})))
        (append! id (cond-> {:type :verdict :phase phase :visit visit :reviewer (str "varv-review/" (fs/file-name dir))
                             :source :review :verdict v :note text :diff (diff-hash sources)}
                      early? (assoc :early true)))
        {:verdict v :reviewer (str "varv-review/" (fs/file-name dir)) :reply text})
      (finally (session/close! s)))))

(defn observed-row
  "What run ID's journal EVENTS say about its observed verdicts and the fix
  that followed, or nil when no attest recorded one: the observed verdicts in
  order, the run's status, the implement and verify visits, and the outcome
  of its first verify attest (:pass means the fix worked the first time)."
  [id events]
  (let [observed (for [e events :when (= :attest (:type e)) g (:gates e) :when (:observed g)] [(:phase e) (:observed g)])]
    (when (seq observed)
      (let [st (replay events)
            first-verify (first (filter #(and (= :attest (:type %)) (= :verify (:phase %))) events))]
        {:run id :workflow (:workflow st) :phase (first (first observed)) :verdicts (mapv second observed)
         :status (:status st) :implement-visits (get-in st [:visits :implement] 0)
         :verify-visits (get-in st [:visits :verify] 0) :verify-first (:outcome first-verify)}))))

(defn observed-rows
  "observed-row of every run under the state root, oldest first."
  []
  (if-not (fs/exists? (state-root))
    []
    (->> (fs/list-dir (state-root)) (map (comp str fs/file-name)) sort
         (keep #(try (when (fs/exists? (journal-file %)) (observed-row % (read-journal %)))
                     (catch Exception _ nil)))
         vec)))

(defn observe-summary
  "ROWS (observed-row) grouped by each run's last observed verdict: how many
  runs, how many finished done, how many verify attests passed the first
  time, and the mean implement visits. A fail verdict earns its block when
  its runs fix worse than the pass verdict's."
  [rows]
  (into (sorted-map)
        (for [[v rs] (group-by (comp last :verdicts) rows)]
          [v {:runs (count rs)
              :done (count (filter #(= :done (:status %)) rs))
              :verify-first-pass (count (filter #(= :pass (:verify-first %)) rs))
              :verify-reached (count (filter :verify-first rs))
              :mean-implement-visits (double (/ (reduce + (map :implement-visits rs)) (count rs)))}])))

(defn- print-observe [rows]
  (println (str "observed verdicts: " (count rows) " runs"))
  (doseq [[v {:keys [runs done verify-first-pass verify-reached mean-implement-visits]}] (observe-summary rows)]
    (println (format "  %-5s %3d runs, %3d done, verify passed first try in %d of %d, %.1f implement visits on average"
                     (name v) runs done verify-first-pass verify-reached mean-implement-visits)))
  (doseq [{:keys [run verdicts status implement-visits verify-first]} rows]
    (println (str "  " run "  " (str/join "," (map name verdicts)) "  " (name status)
                  "  implement x" implement-visits "  first verify " (if verify-first (name verify-first) "-")))))

(defn- run-cwd [id]
  (try (some-> (journal-file id) slurp str/split-lines first edn/read-string :cwd)
       (catch Exception _ nil)))

(defn latest-id
  "The newest run started for DIR or a directory containing it, or the newest run of all without DIR."
  ([] (latest-id nil))
  ([dir]
   (when (fs/exists? (state-root))
     (let [here (when dir (str (fs/canonicalize dir)))
           mine? (fn [id] (or (nil? here)
                              (when-let [cwd (run-cwd id)]
                                (or (= here cwd) (str/starts-with? here (str cwd "/"))))))]
       (->> (fs/list-dir (state-root)) (map (comp str fs/file-name)) sort reverse
            (filter mine?) (remove abandoned?) first)))))

(defn default-id
  "The run a command means when it names none: $WF_RUN, else the run this varv conversation started, else the
  newest run for the current directory. Other agents' runs in other repositories never qualify. Abandoned runs
  only qualify through $WF_RUN, and a session run missing from this state root is skipped."
  []
  (or (sysenv/getenv "WF_RUN")
      (some-> (session-run-id) (as-> id (when (live? id) id)))
      (latest-id (fs/cwd))))

(defn- configured-session-dir [files]
  (reduce (fn [acc file]
            (if-not (fs/exists? file)
              acc
              (let [v (:sessionDir (json/parse-string (slurp (str file)) true))]
                (cond (nil? v) acc
                      (or (not (string? v)) (str/blank? v))
                      (throw (ex-info (str "Invalid sessionDir in " file) {:file (str file)}))
                      :else v))))
          nil files))

(defn session-dir
  "Pi's session directory for a workspace. Resolution order matches the Pi settings docs."
  ([workspace] (session-dir workspace nil))
  ([workspace explicit]
   (let [env (sysenv/getenv)
         cwd (str (fs/normalize (fs/absolutize (or workspace "."))))
         home (or (get env "HOME") (System/getProperty "user.home"))
         resolve-path (fn [value]
                        (let [v (cond (= value "~") home
                                      (str/starts-with? value "~/") (str home (subs value 1))
                                      :else value)]
                          (str (fs/normalize (fs/path cwd v)))))
         agent (resolve-path (or (get env "PI_CODING_AGENT_DIR") (str home "/.pi/agent")))]
     (if-let [override (or explicit (get env "PI_CODING_AGENT_SESSION_DIR"))]
       (resolve-path override)
       (if-let [configured (configured-session-dir [(fs/path agent "settings.json")
                                                    (fs/path cwd ".pi" "settings.json")])]
         (resolve-path configured)
         (let [slug (-> cwd
                        (str/replace #"^[/\\]" "")
                        (str/replace #"[/\\:]" "-"))]
           (str (fs/path agent "sessions" (str "--" slug "--")))))))))

(defn describe-gate [g]
  (case (:kind g)
    :command (cond (:skipped? g) (or (:detail g) "optional check skipped, none given at start")
                   (:cancelled? g) (str "`" (:cmd g) "` has no result: the person cancelled it from the heavy queue, so no visit was spent; ask before you attest again (" (:evidence g) ")")
                   (:killed? g) (str "`" (:cmd g) "` was killed while it waited for the heavy-job slot, before the check started, so no visit was spent; attest again (" (:evidence g) ")")
                   (:queued? g) (str "`" (:cmd g) "` queued: it gave up waiting for the heavy-job slot and did not run, so no visit was spent; attest again (" (:evidence g) ")")
                   (:detail g) (:detail g)
                   (:timed-out? g) (str "`" (:cmd g) "` timed out, output in " (:evidence g))
                   :else (str "`" (:cmd g) "` exited " (:exit g) ", output in " (:evidence g)))
    :artifact (str "artifact " (:path g))
    :comments (cond (:skipped? g) (str "comments not checked: " (:detail g))
                    (:pass? g) "no added comment breaks a rule"
                    :else (str (:count g) " added comment(s) to delete or rewrite, listed in " (:evidence g)))
    :verdict (cond (:pending? g) (str "verdict pending: " (:criteria g))
                   (:observed g) (str "verdict " (name (:observed g)) " by " (:reviewer g)
                                      ", recorded only: this review observes until " (:observe-until g) " and does not block")
                   :else (str "verdict " (if (:pass? g) "pass" "fail") " by " (:reviewer g)))))

(defn- print-attest [{:keys [steps]}]
  (doseq [{:keys [phase outcome results]} steps]
    (println (str "attest" (when (next steps) (str " " (name phase))) ": " (name outcome)))
    (doseq [g results]
      (println (str "  [" (cond (:pending? g) "wait" (:pass? g) "ok" :else "FAIL") "] " (describe-gate g))))))

(defn- phase-order
  "Phases in the order a run takes them: from :start along :next, then any phase that walk never reaches."
  [wf]
  (let [walk (loop [p (:start wf), acc []]
               (if (or (nil? p) (some #{p} acc))
                 acc
                 (recur (get-in wf [:phases p :next]) (conj acc p))))]
    (vec (concat walk (remove (set walk) (keys (:phases wf)))))))

(defn- spec-gate-text
  "How the panel describes a gate in the spec. Commands show the run's own text, such as its check."
  [st gate]
  (case (:kind gate)
    :artifact (str "artifact " (:path gate))
    :comments "added comments say why, not what (wf comments)"
    :command (str "command `" (get st (:cmd gate)) "`")
    :verdict (str "verdict: " (:criteria gate))
    (str (name (:kind gate)))))

(defn status-json
  "Read-only view of a run for other programs, such as the Emacs panel. Writes nothing."
  [st]
  (let [wf (run-workflow st)]
    {:run (:id st)
     :workflow (name (:workflow st))
     :status (name (:status st))
     :phase (name (:phase st))
     :visit (get-in st [:visits (:phase st)])
     :block_reason (:block-reason st)
     :phases (mapv (fn [p]
                     (let [spec (get-in wf [:phases p])]
                       {:name (name p)
                        :brief (:brief spec)
                        :principles (vec (:principles spec))
                        :visits (get-in st [:visits p] 0)
                        :gates (mapv #(spec-gate-text st %) (:gates spec))}))
                   (phase-order wf))}))

(defn- print-status
  "Prints run ST. The phase's principles are named with their paths, one read
  away; FULL? (wf status --full) prints their text instead."
  [st & {:keys [full?]}]
  (println (str "run " (:id st)))
  (println (str "workflow " (name (:workflow st)) "  phase " (name (:phase st))
                "  visit " (get-in st [:visits (:phase st)]) "  status " (name (:status st))))
  (when (:block-reason st) (println (str "blocked: " (:block-reason st))))
  (when (= :abandoned (:status st)) (println (str "abandoned: " (or (:abandon-reason st) "no reason given"))))
  (when-not (= :done (:status st))
    (println (str "brief: " (:brief st)))
    (when-let [ps (seq (:principles st))]
      (if full?
        (do (println (str "principles: " (str/join ", " ps) ". Apply each where it bears on this phase."))
            (println (principles-text ps)))
        (println (str "principles, to read where they bear on this phase: "
                      (str/join ", " (map #(str % " (" (principle-file %) ")") ps)))))))
  (println (str "evidence: " (:evidence st))))

(defn format-status
  "String representation of run ST, as `wf status` prints it. FULL? includes the
  full text of the current phase's principles."
  [st & {:keys [full?]}]
  (with-out-str (print-status st :full? full?)))

(def ^:private usage
  "usage:
  wf start <workflow> [--task T] [--repro CMD] [--check CMD] [--bench CMD] [--cwd DIR]
  wf status [RUN] [--json] [--full]
  wf attest [RUN] --claim TEXT
  wf set [RUN] [--repro CMD] [--check CMD] [--bench CMD]   replace run commands; the next attest uses them
  wf abandon [RUN] [--reason T]         retire a run so it is no longer the default
  wf review [RUN] [--early]             fresh reviewer judges the verdict gate (--early runs in parallel with checks)
  wf verdict [RUN] --human NAME --verdict pass|fail [--note TEXT]
  wf observe [--workflow W] [--json]    verdicts of reviews in observe mode, against how each fix went
  wf comments [DIR]                     added comments that the :comments gate rejects, against trunk
  wf session-dir [WORKSPACE] [DIR]
RUN defaults to $WF_RUN, else the newest run started for this directory or one containing it.")

(defn- parse-args [args]
  (loop [xs args, pos [], flags {}]
    (cond
      (empty? xs) {:pos pos :flags flags}
      (str/starts-with? (first xs) "--")
      (recur (drop 2 xs) pos (assoc flags (keyword (subs (first xs) 2)) (second xs)))
      :else (recur (rest xs) (conj pos (first xs)) flags))))

(defn -main [& argv]
  (let [json? (boolean (some #{"--json"} argv))
        full? (boolean (some #{"--full"} argv))
        early? (boolean (some #{"--early"} argv))
        argv (remove #{"--json" "--full" "--early"} argv)
        [cmd & more] argv
        {:keys [pos flags]} (parse-args more)
        run-id (fn [] (or (first pos) (default-id) (throw (ex-info "no runs for this directory; pass RUN or set WF_RUN" {}))))]
    (try
      (case (if (some #{"--help" "-h"} argv) "--help" cmd)
        "--help" (println usage)
        "start" (let [wf-name (or (first pos) (throw (ex-info (str "wf start needs a workflow, such as change or bug-fix\n" usage) {})))]
                  (print-status (status (start! (keyword wf-name) (select-keys flags [:cwd :task :repro :check :bench])))))
        "status" (if json?
                    (println (json/generate-string (status-json (status (run-id)))))
                    (print-status (status (run-id)) :full? full?))
        "attest" (let [id (run-id)]
                     (print-attest (attest! id (or (:claim flags)
                                                   (throw (ex-info "attest needs --claim" {})))))
                     (print-status (status id)))
        "set" (let [id (run-id)]
                (set-commands! id (select-keys flags [:repro :check :bench]))
                (print-status (status id)))
        "abandon" (let [id (run-id)]
                    (abandon! id (:reason flags))
                    (print-status (status id)))
        "comments" (let [{:keys [diff skipped]} (comments/repo-diff (or (first pos) "."))
                         found (when diff (comments/findings diff))]
                     (print (if skipped (str "skipped: " skipped "\n") (comments/report found)))
                     (flush)
                     (when (seq found) (System/exit 1)))
        "session-dir" (println (session-dir (first pos) (second pos)))
        "observe" (let [rows (cond->> (observed-rows)
                                (:workflow flags) (filter #(= (keyword (:workflow flags)) (:workflow %))))]
                    (if json?
                      (println (json/generate-string {:summary (observe-summary rows) :runs rows}))
                      (print-observe rows)))
        "review" (let [id (run-id)
                       {:keys [verdict reviewer reply]} (review! id :early early?)]
                   (println (str "review: " (name verdict) " by " reviewer))
                   (println (str/trim reply))
                   (print-status (status id)))
        "verdict" (let [id (run-id)]
                    (when-not (contains? flags :human)
                      (throw (ex-info "agents run wf review; wf verdict --human NAME is for a person" {})))
                    (when-not (System/console)
                      (throw (ex-info "wf verdict needs a terminal; agents have none, so they run wf review" {})))
                    (print (str "Type the run id " id " to confirm: ")) (flush)
                    (when-not (= id (str/trim (or (read-line) "")))
                      (throw (ex-info "confirmation did not match the run id; no verdict recorded" {})))
                    (verdict! id (:human flags) (keyword (:verdict flags)) (:note flags))
                    (print-status (status id)))
        (do (println usage) (System/exit 2)))
      (catch clojure.lang.ExceptionInfo e
        (if json?
          (println (json/generate-string {:error (ex-message e)}))
          (binding [*out* *err*] (println (ex-message e))))
        (System/exit 1)))))
