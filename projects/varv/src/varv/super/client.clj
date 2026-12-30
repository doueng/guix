(ns varv.super.client
  "What every surface and Worker needs to talk to `varv super`: where it lives
  and `call!`. This loads no database, so the CLI, the website and the Inbox
  start without libsqlite3."
  (:require [varv.sysenv :as sysenv]
            [babashka.fs :as fs]
            [varv.super.verbs :as verbs]
            [varv.version :as version]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.net Socket]))

(defn data-dir []
  (fs/path (sysenv/app-dir (or (sysenv/getenv "XDG_DATA_HOME") (fs/expand-home "~/.local/share")))))

(defn super-dir [] (str (fs/path (data-dir) "super")))

(defn policy-file
  "~/.config/varv/policy.edn, the controller's policy."
  []
  (fs/path (sysenv/app-dir (or (sysenv/getenv "XDG_CONFIG_HOME") (fs/expand-home "~/.config"))) "policy.edn"))

(defn listeners-dir [dir] (fs/path dir "listeners"))

(defn register-view!
  "Remember the Inbox view listening on PORT so commits reload it."
  [dir port]
  (fs/create-dirs (listeners-dir dir))
  (spit (str (fs/path (listeners-dir dir) (str port))) (str port)))

(defonce ^:private hooks (atom {}))

(defn on-change!
  "Call (F) after each commit under DIR that changes what views show, in this
  process, as notify-views! tells registered ports. KEY names the hook, so a
  second registration replaces the first."
  [dir key f]
  (swap! hooks assoc-in [(str dir) key] f))

(defn changed!
  "Run the hooks registered for DIR. One that throws does not stop the rest."
  [dir]
  (doseq [f (vals (get @hooks (str dir)))]
    (try (f) (catch Exception _ nil))))

(defn new-id
  "A command id for a caller that has none: unique and never repeated."
  []
  (format "c-%d-%04x" (System/currentTimeMillis) (rand-int 0x10000)))

(defonce ^:private local-handlers (atom {}))

(defn register-local!
  "Register an in-process controller HANDLE-FN and OWNER-TOKEN for DIR."
  [dir handle-fn owner-token]
  (swap! local-handlers assoc (str dir) {:handle handle-fn :token owner-token}))

(defn unregister-local!
  "Remove any in-process controller dispatch for DIR."
  [dir]
  (swap! local-handlers dissoc (str dir)))

(defn call!
  "Send REQUEST {:command :args :id :token} to the controller under DIR and
  return its response map, {:ok ...} or {:error ...}. The token defaults to
  VARV_SUPER_TOKEN, else the owner's in <dir>/token; the id to a fresh one.
  Uses direct in-process dispatch when DIR is served by this process."
  ([request] (call! (super-dir) request))
  ([dir {:keys [token id] :as request}]
   (if-let [{:keys [handle] owner-token :token} (get @local-handlers (str dir))]
     (let [tok (or token (sysenv/getenv "VARV_SUPER_TOKEN") owner-token)]
       (handle (assoc request :token tok :id (or id (new-id)))))
     (let [port-file (fs/path dir "port")
           _ (when-not (fs/exists? port-file) (throw (ex-info "varv super is not running" {:dir dir :error :down})))
           port (parse-long (str/trim (slurp (str port-file))))
           token (or token (sysenv/getenv "VARV_SUPER_TOKEN") (str/trim (slurp (str (fs/path dir "token")))))]
       (with-open [sock (Socket. "127.0.0.1" (int port))
                   out (io/writer (.getOutputStream sock))
                   in (io/reader (.getInputStream sock))]
         (.write out (pr-str (assoc request :token token :id (or id (new-id)))))
         (.write out "\n")
         (.flush out)
         (edn/read-string (.readLine in)))))))

(defn machine-line
  "One line for `varv super list` from the last health pass's MACHINE report:
  memory, swap, and live sessions against active Workers, stale ones named,
  and earlyoom's last kill."
  [{:keys [mem-available-mb swap-used-mb sessions worker-sessions active-workers stale mail-timers timers-swept earlyoom-last]}]
  (str (format "%s MB available, %s MB swap used; %d sessions live, %d of them Workers' for %d active Workers"
               (or mem-available-mb "?") (or swap-used-mb "?") (or sessions 0) (or worker-sessions 0) (or active-workers 0))
       (when mail-timers (format "; %d mailbox timers" mail-timers))
       (when (some-> timers-swept pos?) (format " (%d leftover cancelled)" timers-swept))
       (when (seq stale) (str "; stale: " (str/join ", " stale)))
       (when earlyoom-last (str "; last earlyoom kill: " earlyoom-last))))

(def list-limit
  "How many threads `varv super list` shows per section unless --limit or
  --all says otherwise."
  10)

(defn list-opts
  "The options of `varv super list ARGS`: {:all bool :limit n}. Throws on a
  flag it does not know."
  [args]
  (loop [[a & more] args opts {:all false :limit list-limit}]
    (cond (nil? a) opts
          (= "--all" a) (recur more (assoc opts :all true))
          (= "--limit" a) (let [n (some-> (first more) parse-long)]
                            (when-not (and n (pos? n)) (throw (ex-info "varv super list: --limit takes a positive number" {:error :invalid})))
                            (recur (rest more) (assoc opts :limit n)))
          :else (throw (ex-info (str "varv super list: unknown argument " a "; usage: varv super list [--limit N] [--all]") {:error :invalid})))))

(defn list-text
  "What `varv super list` prints for the :sections read RESPONSE. By default
  it is short whatever the history: one line per thread (id, status, title),
  at most LIMIT per section, and archived threads only counted. ALL lists
  every thread with its summary line, as the Inbox does."
  [{:keys [badge sections machine]} {:keys [all limit] :or {limit list-limit}} status-line]
  (str/join
   "\n"
   (concat
    [(format "%d need you" badge) status-line]
    (when machine [(machine-line machine)])
    (mapcat (fn [{:keys [section title threads]}]
              (let [n (count threads)
                    shown (cond all threads (= :archived section) [] :else (take limit threads))
                    hidden (- n (count shown))]
                (concat ["" (str (str/upper-case title) (when (and (not all) (= :archived section)) (format " (%d)" n)))]
                        (for [{:keys [id title status line came-back model]} shown
                              row (cons (format "  %-5s %-8s %s%s%s" id (some-> status name) title
                                                (if came-back "  (came back)" "") (if (and all model) (str "  [" model "]") ""))
                                        (when (and all line) [(str "        " line)]))]
                          row)
                        (when (pos? hidden) [(format "  ... %d more (--all%s)" hidden (if (= :archived section) "" " or --limit N"))]))))
            sections)
    (when-not all ["" "One thread in full: varv super thread '{:id \"T12\"}'"]))))

(defn- print-list! [response opts]
  (println (list-text response opts (version/status-line (data-dir)))))

(def wait-kinds
  "The event kinds `varv super wait` returns by default: what someone watching
  Workers must look at."
  #{:worker-finished :ask-opened :milestone :followup-filed :session-paused :thread-resolved})

(defn- brief-event
  [e]
  (update e :data #(if (map? %) (dissoc % :brief :check :token-hash :policy) %)))

(defn wait!
  "Block until an event of KINDS (default `wait-kinds`) lands on THREADS (or
  :thread; every thread when neither) after seq AFTER, or TIMEOUT-S passes.
  Returns {:events [...] :cursor seq} or {:events [] :cursor seq :timeout true}.
  CALL! sends one request and returns the response. The cursor is a seq in
  the controller's event log, so a watcher that loses its own timer, as on a
  restart, calls wait again with its last cursor and gets what it missed at
  once; without AFTER it starts from now. Nothing wakes a watcher by itself:
  it must run wait again, so keep the cursor where a restart leaves it. While the controller is down or
  restarting, wait keeps trying until the timeout."
  [call! {:keys [thread threads after kinds timeout-s poll-ms] :or {timeout-s 600 poll-ms 2000}}]
  (let [threads (set (or (seq threads) (when thread [thread])))
        query (if (= 1 (count threads)) {:thread (first threads)} {})
        watched? (if (seq threads) (comp threads :thread) any?)
        kinds (if (seq kinds) (set kinds) wait-kinds)
        deadline (+ (System/currentTimeMillis) (* 1000 timeout-s))
        try-call (fn [req]
                   (let [r (try (call! req) (catch Exception e {:error :down :message (ex-message e)}))]
                     (cond (contains? r :ok) (:ok r)
                           (#{:down} (:error r)) ::down
                           :else (throw (ex-info (str "varv super wait: " (name (:error r)) " " (:message r)) r)))))
        over? #(>= (System/currentTimeMillis) deadline)
        pause #(Thread/sleep (long (max 0 (min poll-ms (- deadline (System/currentTimeMillis))))))]
    (loop [cursor after]
      (if (nil? cursor)
        (let [c (try-call {:command :cursor})]
          (cond (not= ::down c) (recur c)
                (over?) {:events [] :cursor nil :timeout true}
                :else (do (pause) (recur nil))))
        (let [batch (try-call {:command :events :args (assoc query :after cursor)})
              seen (if (= ::down batch) [] batch)
              cursor' (reduce max cursor (map :seq seen))
              hits (vec (sort-by :seq (filter #(and (watched? %) (kinds (:kind %))) seen)))]
          (cond (seq hits) {:events (mapv brief-event hits) :cursor cursor'}
                (over?) {:events [] :cursor cursor' :timeout true}
                :else (do (pause) (recur cursor'))))))))

(defn command-help
  "What `varv super help COMMAND` prints: how the REPL verbs that send COMMAND
  (\"thread!\" or :thread!) are called and what they return, or nil when no
  verb sends it."
  [command]
  (let [k (keyword (str/replace (name command) #"^:" ""))
        specs (sort-by key (into {} (filter #(= k (:command (val %)))) (merge verbs/router
                                                                               verbs/worker)))]
    (when (seq specs)
      (str/join "\n" (concat [(str "varv super " (name k) " [EDN-ARGS]   prints {:ok RESULT}, or exits 1 with the error on stderr")]
                             (for [[sym spec] specs]
                               (str "  " (verbs/usage sym spec) "\n    " (:doc spec))))))))

(defn- item-glyph [st]
  (case (keyword st)
    :done "✓"
    :running "●"
    :needs-you "?"
    :stopped "!"
    :ready "○"
    :waiting "○"
    "·"))

(defn goal-text
  "Plain-text rendering of Goal view G for `varv goal show G4` (used by humans
  and Workers reading the same map)."
  [g]
  (if-not g
    "No such goal."
    (let [{:keys [id title done-when state moving-summary waves log]} g
          render-wave (fn [label items]
                        (when (seq items)
                          (cons (str "\n" label)
                                (for [{:keys [item-key title state after-keys thread id landed]} items]
                                  (str "  " (item-glyph state) " " (or item-key id) " " title
                                       (when (and thread (not= thread id)) (str " (" thread ")"))
                                       (when landed (str " · landed " (subs landed 0 (min 8 (count landed)))))
                                       (when (seq after-keys) (str "  after " (str/join ", " after-keys))))))))]
      (str/join "\n"
                (concat [(str id " " title "  [" (name (or state :active)) "]  " moving-summary)]
                        (when done-when [(str "Done when: " done-when)])
                        (render-wave "NOW" (:now waves))
                        (render-wave "NEXT" (:next waves))
                        (render-wave "LATER" (:later waves))
                        (when (seq log)
                          (cons "\nLOG" (for [{:keys [text]} (take-last 8 log)] (str "  " text)))))))))

(defn goals-text
  "Plain-text summary of all Goals for `varv goal list`."
  [gs]
  (if (empty? gs)
    "No goals."
    (str/join "\n"
              (for [{:keys [id title state strip counts]} gs
                    :let [sq (apply str (for [{:keys [state]} strip]
                                          (case (keyword state) :done "■" :running "■" :needs-you "?" :stopped "!" "□")))
                          note (cond (pos? (:stopped counts 0)) (str (:stopped counts) " stopped")
                                     (pos? (:needs-you counts 0)) (str (:needs-you counts) " needs you")
                                     (pos? (:running counts 0)) (str (:running counts) " running")
                                     (= (:done counts 0) (:total counts 0)) "all done"
                                     :else (str (:ready counts 0) " ready"))]]
                (format "%-4s %-40s %s  %s%s"
                        id title sq note (if (= :closed (keyword state)) " [closed]" ""))))))

(defn ready-text
  "Plain-text list of ready items for `varv ready`."
  [items]
  (if (empty? items)
    "Nothing ready to start."
    (str/join "\n"
              (for [{:keys [id label title by severity blocking-count]} items]
                (str "○ " label " " title "  [" id " · " (name (or severity :medium))
                     (when by (str " · filed by " by))
                     (when (pos? (or blocking-count 0)) (str " · blocks " blocking-count)) "]")))))

(defn goal-main
  "CLI entry for `varv goal [list|show G4|create TITLE [--done-when TEXT]|close G4]`."
  [& [sub a & more]]
  (let [run! (fn [req]
               (let [r (call! req)]
                 (if (:error r)
                   (do (binding [*out* *err*] (println "varv goal:" (name (:error r)) (or (:message r) "")))
                       (System/exit 1))
                   (:ok r))))]
    (case sub
      (nil "list") (println (goals-text (run! {:command :goals})))
      "show" (if a
               (println (goal-text (run! {:command :goal :args {:id (str/upper-case a)}})))
               (do (binding [*out* *err*] (println "usage: varv goal show G4")) (System/exit 2)))
      "create" (if a
                 (let [dw (when (= "--done-when" (first more)) (str/join " " (rest more)))
                       id (run! {:command :goal! :args (cond-> {:title a} dw (assoc :done-when dw))})]
                   (println id))
                 (do (binding [*out* *err*] (println "usage: varv goal create \"Title\" [--done-when \"...\"]")) (System/exit 2)))
      "close" (if a
                (do (run! {:command :close-goal! :args {:id (str/upper-case a) :reason (str/join " " more)}})
                    (println (str "closed " (str/upper-case a))))
                (do (binding [*out* *err*] (println "usage: varv goal close G4 [reason]")) (System/exit 2)))
      (do (binding [*out* *err*] (println "usage: varv goal [list|show G4|create TITLE [--done-when TEXT]|close G4]")) (System/exit 2)))))

(defn ready-main
  "CLI entry for `varv ready`."
  [& _]
  (let [r (call! {:command :ready})]
    (if (:error r)
      (do (binding [*out* *err*] (println "varv ready:" (name (:error r)) (or (:message r) "")))
          (System/exit 1))
      (println (ready-text (:ok r))))))

(defn -main
  "Client-side `varv super` subcommands (`list`, `wait`, `help`, or `COMMAND`).
  Daemon subcommands (`serve`, `host`, `start-router`, `notify-test`) are
  dispatched by `varv.main` so client stays below server/host layers."
  [& [command & args]]
  (case command
    "wait" (let [r (try (wait! call! (some-> (first args) edn/read-string))
                        (catch clojure.lang.ExceptionInfo e (binding [*out* *err*] (println (ex-message e))) (System/exit 1)))]
             (prn {:ok r}))
    ("help" "--help" nil)
    (if-let [text (if (= "wait" (first args)) (:doc (meta #'wait!)) (some-> (first args) command-help))]
      (println text)
      (println (str/join "\n" ["usage: varv super serve"
                               "       varv super list [--limit N] [--all]"
                               "       varv super start-router"
                               "       varv super wait ['{:threads [\"T12\"] :after CURSOR :timeout-s 600}']   block until a Worker on those threads finishes, asks, files a follow-up or marks a milestone"
                               "       varv super notify-test [--critical] [T [ASK]]   send one real notification; a click opens the Inbox there"
                               "       varv super COMMAND [EDN-ARGS] [--id ID]"
                               "commands: thread! start-worker! finish-worker! steer! cancel! health say! ask! reply! dismiss! archive! sweep! note! milestone! answered! threads thread events sections"
                               "Every COMMAND prints {:ok RESULT} or exits 1. RESULT is the command's own value, not always a map:"
                               "  varv super thread! '{:title \"Alt+W closes windows\"}'   =>  {:ok \"T12\"}   (the new thread's id)"
                               "  varv super thread '{:id \"T12\"}'                       =>  {:ok {:id \"T12\" :title ... :workers [...]}}"
                               "varv super help COMMAND shows a command's arguments and result."
                               "wait prints {:ok {:events [...] :cursor N}} (:timeout true when none came). Pass :after N next time: the cursor lives in the"
                               "  controller's event log, so a watcher whose own timer was lost (a restart) runs wait again with it and gets what it missed."
                               "list is short by default: active sections, id/status/title, at most 10 per section; --limit N or --all for more."])))
    (let [list-opts (when (= "list" command)
                      (try (list-opts args)
                           (catch clojure.lang.ExceptionInfo e (binding [*out* *err*] (println (ex-message e))) (System/exit 2))))
          [edn-args & more] (if (= "list" command) [nil] args)
          id (second (drop-while #(not= "--id" %) more))
          response (try (call! {:command (if (= "list" command) :sections (keyword command))
                                :args (when edn-args (edn/read-string edn-args)) :id id})
                        (catch clojure.lang.ExceptionInfo e {:error (or (:error (ex-data e)) :failed) :message (ex-message e)}))]
      (cond (:error response) (do (binding [*out* *err*] (println "varv super:" (name (:error response)) (or (:message response) ""))) (System/exit 1))
            (= "list" command) (print-list! (:ok response) list-opts)
            :else (prn response)))))
