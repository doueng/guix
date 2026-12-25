(ns utkik.main
  "bin/utkik: the CLI. Every subcommand but serve and inbox is one request to
  the daemon. Threads are named by canonical id (local:L1) or by a handle
  that matches one thread (L1)."
  (:require [babashka.classpath :as classpath]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [utkik.client :as client]))

(def usage
  "usage: utkik COMMAND [ARGS]
  serve                         run the daemon (UTKIK_DATA_DIR, UTKIK_PORT)
  status                        whether it runs, and how many decisions wait
  list [--source S] [--all]     threads by bucket (--all adds archived and previews)
  show ID                       one thread: cards, options, messages
  new [--source local|agy] [--cwd DIR] [--add-dir DIR]... [--model M] [--effort E] [--mode M] TITLE [BODY]
                                create a thread: local (L1, L2, ...), or an agy
                                session in DIR (default home), which may work
                                in each --add-dir too, with BODY as its first
                                prompt
  fork ID [TITLE]               copy an agy session with its history into a new
                                thread; prints the new id
  emit EDN                      send {:command :upsert-thread! :args {...}} (or a vector of them)
  pick ID N [CARD]              draft option N (1-9, or . for the recommended one)
  answer ID CARD TEXT           draft a free-text answer (CARD - for the thread itself)
  note ID TEXT                  add a note to the thread
  send ID [CARD]                send the drafted answer
  approve ID [CARD]             approve an approval card
  triage ID CARD accept|defer|dismiss [WHEN]
  dismiss ID [CARD]             dismiss a card; with archive ID --dismiss, all that need you
  snooze ID WHEN                WHEN: tomorrow, next week, YYYY-MM-DD or epoch ms
  archive ID [--dismiss] | reopen ID | cancel ID | open ID
  read ID...|all | unread ID...
  register PORT                 reload the view on PORT after each change
  policy                        show current policy version, accept-mode and spec-dir
  budget                        show rolling 24h Claude/Gemini usage, agy's live quota and throttle flags
  mode off|observe|auto         change inferred-work accept-mode; it outlives restarts and
                                overrides policy.edn
  ingest [--source S] [--inferred] [--project P] [--severity S] [--signature SIG] [--evidence F] TEXT
                                ingest a trigger through the Z3 policy gate and Jev tier classifier
  tickets | ticket ID           list tickets or show one ticket and its mandate
  propose-plan ID SPEC SUMMARY  submit a Neon design spec (under guix/docs) for owner approval
  approve-design ID             approve a proposed design spec and dispatch Opus child tickets
  escalate ID REASON            escalate an implementation design gap back to Gemini Neon
  stop-ticket ID [REASON]       withdraw a ticket's mandate and stop it and its open child
                                tickets permanently, cancelling their running agents
  outbox [--state S]            inspect pending/done/dead outbox effects
  inbox                         open the inbox in Tern")

(defn- fail! [msg]
  (binding [*out* *err*] (println msg))
  (throw (ex-info msg {::exit 1})))

(defn- req! [command args]
  (try (client/request! command args)
       (catch clojure.lang.ExceptionInfo e
         (fail! (str "utkik: " (some-> (:error (ex-data e)) name) ": " (ex-message e))))))

(defn- card-arg [s] (when-not (contains? #{nil "-" ""} s) s))

(defn- option-arg [s]
  (cond (= "." s) :recommended
        (re-matches #"\d+" (str s)) (parse-long s)
        :else (fail! (str "utkik: not an option: " s "; use 1-9 or ."))))

;; ---------------------------------------------------------------- text

(defn- source-tag [t] (str (some-> (:source t) name)))

(defn- card-line [c]
  (format "  [%s] %s %s v%d%s  %s" (:short-id c) (name (:kind c)) (name (:state c)) (:version c)
          (if-let [d (:draft c)] (str " draft: " (or (:text d) (str (:option d) ". " (:label d)))) "")
          (or (:text c) "")))

(defn- column
  "F of each thread in THREADS, padded to the longest of them and to LEAST. A
  long handle is not cut, since it is what the person types back."
  [least f threads]
  (let [width (reduce max least (map (comp count str f) threads))]
    #(format (str "%-" width "s") (str (f %)))))

(defn list-text
  "What `utkik list` prints for a :sections response. ALL adds previews."
  [{:keys [badge sources sections]} all]
  (let [shown (mapcat :threads sections)
        handle (column 10 :handle shown)
        source (column 6 source-tag shown)
        status (column 8 (comp name :status) shown)]
    (str/join
     "\n"
     (concat
      [(str badge " need you"
            (when (seq sources)
              (str "  (" (str/join ", " (map #(str (name (:source %)) " " (:threads %)) sources)) ")")))]
      (mapcat (fn [{:keys [title threads]}]
                (concat ["" (str/upper-case title)]
                        (for [t threads
                              row (cons (str "  " (handle t) " " (source t) " " (status t) " " (:title t)
                                             (if (pos? (:badge t)) (str "  [" (:badge t) "]") ""))
                                        (concat (map card-line (:cards t))
                                                (when (and all (:preview t)) [(str "             " (:preview t))])))]
                          row)))
              sections)))))

(defn budget-text
  "What `utkik budget` prints for the daemon's :budget answer at NOW-MS."
  [{:keys [claude-teq daily-claude-teq claude-ratio agy-tokens daily-agy-tokens agy-ratio
           downgrade-varv? downgrade-agy? pause-inferred?] {:keys [at pools error]} :live-quota} now-ms]
  (let [window (fn [label {:keys [disabled remaining-pct]}]
                 (str label " " (cond disabled "off" remaining-pct (format "%.0f%% left" remaining-pct) :else "unknown")))
        pool (fn [label {:keys [five-hour weekly]}] (str label ": " (window "5h" five-hour) ", " (window "week" weekly)))]
    (str (format "claude: %d / %d teq (%.0f%%)  agy: %d / %d tok (%.0f%%)  downgrade-varv=%s  downgrade-agy=%s  pause-inferred=%s"
                 claude-teq daily-claude-teq (* 100.0 claude-ratio)
                 agy-tokens daily-agy-tokens (* 100.0 agy-ratio)
                 downgrade-varv? downgrade-agy? pause-inferred?)
         "\nagy quota  "
         (if pools
           (format "%s  %s  (read %d min ago)" (pool "gemini" (:gemini pools)) (pool "claude/gpt" (:claude-gpt pools))
                   (quot (- now-ms at) 60000))
           (str "unknown: " (or error "not read yet"))))))

(defn show-text [t]
  (str/join
   "\n"
   (concat
    [(format "%s  %s  %s" (:id t) (name (:status t)) (:title t))
     (str "bucket " (name (:bucket t)) ", work " (name (:work-state t))
          (when (:unread t) ", unread")
          (when (:project t) (str ", project " (:project t)))
          (when (:trouble t) (str ", trouble: " (:trouble t))))]
    (when-let [d (:draft t)] [(str "draft: " (:text d))])
    (when (seq (:cards t)) ["" "CARDS"])
    (mapcat (fn [c]
              (concat [(card-line c)]
                      (map-indexed (fn [i o] (format "      %d. %s%s" (inc i) (if (map? o) (or (:label o) (pr-str o)) o)
                                                     (if (#{(inc i) o} (:recommended c)) "  (recommended)" "")))
                                   (:options c))
                      (when (:details c) [(str "      " (:details c))])))
            (:cards t))
    (when (seq (:messages t)) ["" "MESSAGES"])
    (for [m (:messages t)] (format "  %-6s %s" (name (:from m)) (:text m))))))

;; ---------------------------------------------------------------- inbox

(defn- desktop-lib []
  (or (System/getenv "UTKIK_DESKTOP_LIB")
      (let [d (str (fs/path (System/getProperty "user.home") "guix" "desktop" "lib"))]
        (when (fs/exists? (fs/path d "resume.clj")) d))))

(defn inbox! []
  (let [env (assoc (into {} (System/getenv)) "TERN_UTKIK" "inbox")]
    (if-let [lib (desktop-lib)]
      (do (classpath/add-classpath lib)
          ((requiring-resolve 'resume/exec!) {:argv ["tern"] :env env :report {:argv ["utkik" "inbox"]} :arg0 "utkik"}))
      (p/exec {:env env} "tern"))))

;; ---------------------------------------------------------------- main

(defn new-args
  "The :new-thread! args of `utkik new ARGS`."
  [args]
  (let [flags {"--source" :source "--cwd" :cwd "--add-dir" :dirs "--model" :model "--effort" :effort "--mode" :mode}]
    (loop [[x & more] args o {} pos []]
      (cond (nil? x) (let [[title body & extra] pos]
                       (when (or (str/blank? title) (seq extra)) (fail! usage))
                       (cond-> (assoc o :title title)
                         body (assoc :body body)
                         (:source o) (update :source keyword)
                         (:dirs o) (update :dirs (partial mapv #(str (fs/absolutize %))))
                         (:cwd o) (update :cwd #(str (fs/absolutize %)))))
            (flags x) (if (or (empty? more) (str/starts-with? (first more) "--"))
                        (fail! (str "utkik new: " x " needs a value"))
                        (recur (rest more)
                               (if (= "--add-dir" x)
                                 (update o :dirs (fnil conj []) (first more))
                                 (assoc o (flags x) (first more)))
                               pos))
            (str/starts-with? x "--") (fail! (str "utkik new: unknown flag " x))
            :else (recur more o (conj pos x))))))

(defn- emit! [s]
  (let [x (try (edn/read-string s) (catch Exception e (fail! (str "utkik emit: not EDN: " (ex-message e)))))
        reqs (if (map? x) [x] x)]
    (doseq [r reqs]
      (when-not (and (map? r) (:command r)) (fail! "utkik emit: each request is {:command kw :args map}"))
      (prn (req! (:command r) (:args r))))))

(defn ingest-args
  "Parses `utkik ingest ...` arguments into :ingest! args."
  [args]
  (let [flags {"--source" :source "--actor" :actor "--project" :project "--severity" :severity
               "--signature" :signature "--evidence" :evidence "--fix" :fix "--id" :id "--title" :title}]
    (loop [[x & more] args o {} pos []]
      (cond (nil? x) (let [text (str/join " " pos)]
                       (when (str/blank? text) (fail! usage))
                       (cond-> (assoc o :text text)
                         (:source o) (update :source keyword)
                         (:actor o) (update :actor keyword)
                         (:severity o) (update :severity keyword)))
            (= "--inferred" x) (recur more (assoc o :kind :inferred) pos)
            (flags x) (if (or (empty? more) (str/starts-with? (first more) "--"))
                        (fail! (str "utkik ingest: " x " needs a value"))
                        (recur (rest more) (assoc o (flags x) (first more)) pos))
            (str/starts-with? x "--") (fail! (str "utkik ingest: unknown flag " x))
            :else (recur more o (conj pos x))))))

(defn run
  "Runs the CLI on ARGS. Returns nil, or throws ex-info with ::exit."
  [[cmd & args]]
  (let [[a b c d] args
        need (fn [n] (when (< (count args) n) (fail! usage)))]
    (case cmd
      "serve" ((requiring-resolve 'utkik.server/serve!) {})
      "status" (let [{:keys [seq threads badge]} (req! :ping {})]
                 ;; A daemon started before :ping had a :badge still answers.
                 (println (format "utkik serving %s: %d threads, %s need you, event %d" (client/data-dir) threads (or badge "?") seq)))
      "list" (let [opts (loop [[x & more] args o {}]
                          (cond (nil? x) o
                                (= "--all" x) (recur more (assoc o :all true))
                                (= "--source" x) (recur (rest more) (assoc o :source (some-> (first more) keyword)))
                                :else (fail! (str "utkik list: unknown argument " x))))]
               (println (list-text (req! :sections {:source (:source opts) :include-archived (:all opts)}) (:all opts))))
      "show" (do (need 1) (println (show-text (req! :thread {:id a}))))
      "new" (do (need 1) (println (req! :new-thread! (new-args args))))
      "fork" (do (need 1) (println (req! :fork-thread! (cond-> {:thread a}
                                                           (next args) (assoc :title (str/join " " (rest args)))))))
      "emit" (do (need 1) (emit! a))
      "pick" (do (need 2) (prn (req! :pick! {:thread a :option (option-arg b) :card (card-arg c)})))
      "answer" (do (need 3) (prn (req! :answer! {:thread a :card (card-arg b) :text (str/join " " (drop 2 args))})))
      "note" (do (need 2) (prn (req! :note! {:thread a :text (str/join " " (rest args))})))
      "send" (do (need 1) (prn (req! :send! {:thread a :card (card-arg b)})))
      "approve" (do (need 1) (prn (req! :approve! {:thread a :card (card-arg b)})))
      "triage" (do (need 3) (prn (req! :triage! {:thread a :card (card-arg b) :decision (keyword c)
                                                       :until (when d (str/join " " (drop 3 args)))})))
      "dismiss" (do (need 1) (prn (req! :dismiss! {:thread a :card (card-arg b)})))
      "snooze" (do (need 2) (prn (req! :snooze! {:thread a :until (str/join " " (rest args))})))
      "archive" (do (need 1)
                    (when-not (contains? #{nil "--dismiss"} b) (fail! (str "utkik archive: unknown argument " b)))
                    (prn (req! :archive! (cond-> {:thread a} b (assoc :dismiss true)))))
      "reopen" (do (need 1) (prn (req! :reopen! {:thread a})))
      "cancel" (do (need 1) (prn (req! :cancel! {:thread a})))
      "open" (do (need 1) (prn (req! :open! {:thread a})))
      "read" (do (need 1) (prn (req! :read! (if (= ["all"] args) {:all true} {:threads (vec args)}))))
      "unread" (do (need 1) (doseq [id args] (prn (req! :unread! {:thread id}))))
      "register" (do (need 1) (prn (req! :register-view! {:port a})))
      "policy" (let [{:keys [policy-ver accept-mode spec-dir]} (req! :policy {})]
                 (println (format "policy %s  accept-mode=%s  spec-dir=%s" policy-ver (name accept-mode) spec-dir)))
      "budget" (println (budget-text (req! :budget {}) (System/currentTimeMillis)))
      "mode" (do (need 1) (prn (req! :set-accept-mode! {:mode (keyword a)})))
      "ingest" (do (need 1) (prn (req! :ingest! (ingest-args args))))
      "tickets" (doseq [{:keys [id phase title mandate]} (req! :tickets {})]
                  (println (format "%-6s %-24s %-14s %s" id (name phase) (name (:tier mandate)) title)))
      "ticket" (do (need 1) (prn (req! :ticket {:id a})))
      "propose-plan" (do (need 3)
                         (let [spec (str (fs/absolutize (fs/expand-home b)))]
                           (when-not (fs/regular-file? spec) (fail! (str "utkik propose-plan: no spec file " spec)))
                           (prn (req! :propose-plan! {:ticket a :spec-path spec :spec-body (slurp spec)
                                                      :summary (str/join " " (drop 2 args))}))))
      "approve-design" (do (need 1) (prn (req! :approve-design! {:ticket a})))
      "escalate" (do (need 2) (prn (req! :escalate-design! {:ticket a :reason (str/join " " (rest args))})))
      "stop-ticket" (do (need 1) (prn (req! :stop-ticket! {:ticket a :reason (when b (str/join " " (rest args)))})))
      "outbox" (doseq [r (req! :outbox (when (and (= "--state" a) b) {:state (keyword b)}))]
                 (prn (select-keys r [:id :state :source :thread :attempts :last-error])))
      "inbox" (inbox!)
      ("help" "--help" "-h" nil) (println usage)
      (fail! (str "utkik: unknown command " cmd "\n" usage)))))

(defn -main [& args]
  (try (run args)
       (catch clojure.lang.ExceptionInfo e
         (if-let [code (::exit (ex-data e))]
           (System/exit code)
           (throw e)))))
