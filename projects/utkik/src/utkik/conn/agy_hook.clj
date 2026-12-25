(ns utkik.conn.agy-hook
  "bin/utkik-agy-hook: an Antigravity hook that tells utkik serve a session
  started, asks its owner something, or finished a turn. agy passes
  {conversationId, cwd, ...} as JSON on stdin; the phase (start, pre, tool,
  post, stop) comes from argv, else the payload's hook event name. It sends
  one :upsert-thread! with a short timeout, stays silent when utkik is down,
  and always answers {} so it never changes the turn. It loads only
  utkik.client, so it starts fast.

  hooks.json matches the tool phase to the ask_* tools alone: a hook on every
  tool would start a process per call, and agy reads an answer without a
  decision as \"allow\", which must not reach a tool that needs permission.

  PreInvocation runs before every model call, so what was last sent is kept
  per conversation (sent-file) and an unchanged report is not sent again for
  resend-ms. The first call of a turn is always sent: utkik may have marked the
  thread idle since, as when a turn was cancelled without its Stop hook.

  The jump also names the interactive agy that ran the hook (:agy-pid,
  :agy-start) and its Kaj pane (:kaj-pane, :kaj-token): an agy started bare,
  without --conversation, holds its conversation as surely as a resumed one,
  and utkik must find it before it writes to that conversation itself."
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]
            [utkik.client :as client]))

(defn phase
  "start, pre, tool, post or stop: ARG when given, else from the payload's
  hook event name (PreInvocation is pre), else post."
  [arg payload]
  (let [ev (str/lower-case (str (or (get payload "hookEventName") (get payload "hook_event_name") "")))]
    (cond (not (str/blank? arg)) (str/lower-case arg)
          (= "sessionstart" ev) "start"
          (= "pretooluse" ev) "tool"
          (str/starts-with? ev "pre") "pre"
          (str/starts-with? ev "stop") "stop"
          :else "post")))

(defn clean-line
  "The first line of S that is not blank, trimmed to at most N characters, or
  nil."
  [s n]
  (when-let [l (some->> (str/split-lines (str s)) (map str/trim) (remove str/blank?) first)]
    (if (> (count l) n) (str (subs l 0 (dec n)) "…") l)))

(defn user-text
  "The first clean line of a user input's CONTENT: what is inside
  <USER_REQUEST> when it is there, with agy's other tagged blocks dropped."
  [content]
  (let [s (str content)
        req (second (re-find #"(?s)<USER_REQUEST>(.*?)</USER_REQUEST>" s))]
    (clean-line (or req (str/replace s #"(?s)<([A-Z_]+)>.*?</\1>" "")) 80)))

(defn subagent?
  "Whether the hook of PAYLOAD ran for a subagent: its conversation is not the
  root one. agy 1.6.1 names the root in the payload and leaves
  ANTIGRAVITY_ROOT_CONVERSATION_ID empty for hooks, so ENV is the second place
  to look."
  [payload env]
  (let [differs? (fn [root id] (and (not (str/blank? root)) (not (str/blank? id)) (not= root id)))
        id (get payload "conversationId")]
    (boolean (or (differs? (get payload "rootConversationId") id)
                 (differs? (get env "ANTIGRAVITY_ROOT_CONVERSATION_ID")
                           (or (not-empty (get env "ANTIGRAVITY_CONVERSATION_ID")) id))))))


(def print-flags #{"-p" "--print" "--prompt"})

(defn interactive-agy?
  "Whether ARGV is agy's interactive TUI: not `agy acp` (utkik's own ACP
  server) and not a one-shot -p run, neither of which holds a conversation
  open for a person."
  [argv]
  (and (= "agy" (some-> (first argv) fs/file-name str))
       (not-any? #{"acp"} (rest argv))
       (not-any? #(or (print-flags %) (some (fn [f] (str/starts-with? % (str f "="))) print-flags)) (rest argv))))

(defn proc-stat
  "{:ppid :start} from /proc/PID/stat under PROC-DIR, or nil. :start is
  field 22, the start time in clock ticks since boot: a reused pid has
  another, so (pid, start) names one process for good. The fields count
  from after the last ')', since the command name may hold spaces and
  parentheses."
  [proc-dir pid]
  (try (let [s (slurp (str (fs/path proc-dir (str pid) "stat")))
             fields (str/split (str/trim (subs s (inc (str/last-index-of s ")")))) #" +")]
         {:ppid (parse-long (nth fields 1)) :start (parse-long (nth fields 19))})
       (catch Exception _ nil)))

(defn cmdline
  "The argv of process PID under PROC-DIR, or nil."
  [proc-dir pid]
  (try (vec (remove str/blank? (str/split (slurp (str (fs/path proc-dir (str pid) "cmdline"))) #"\u0000")))
       (catch Exception _ nil)))

(defn agy-ancestor
  "{:agy-pid :agy-start} of the nearest interactive agy (interactive-agy?)
  among PID and its ancestors under PROC-DIR, or nil. The hook runs a few
  shells below the agy that called it."
  [proc-dir pid]
  (loop [pid pid n 0]
    (when (and pid (pos? pid) (< n 64))
      (let [st (proc-stat proc-dir pid)]
        (if (and st (interactive-agy? (cmdline proc-dir pid)))
          {:agy-pid pid :agy-start (:start st)}
          (recur (:ppid st) (inc n)))))))

(defn thread-args
  "The :upsert-thread! args for hook PAYLOAD in PHASE with Kaj pane TOKEN
  (OSC7577_TOKEN), or nil when the payload names no conversation. OWNER is
  {:kaj-pane :agy-pid :agy-start}, what of it is known."
  ([payload phase token] (thread-args payload phase token nil))
  ([payload phase token owner]
   (let [id (get payload "conversationId")
         cwd (get payload "cwd")
         cwd (when (and (string? cwd) (str/starts-with? cwd "/")) cwd)]
     (when (and (string? id) (re-matches #"[A-Za-z0-9-]{1,64}" id))
       (cond-> {:id (str "agy:" id)
                :handle (subs id 0 (min 8 (count id)))
                :work-state (case phase ("start" "pre") :working "tool" :waiting :idle)
                :jump (cond-> {:kind :agy :conversation id}
                        cwd (assoc :cwd cwd)
                        (not (str/blank? token)) (assoc :kaj-token token)
                        (not (str/blank? (:kaj-pane owner))) (assoc :kaj-pane (:kaj-pane owner))
                        (and (:agy-pid owner) (:agy-start owner)) (assoc :agy-pid (:agy-pid owner) :agy-start (:agy-start owner)))}
         cwd (assoc :project (str (fs/file-name cwd))))))))

(defn with-details
  "Upsert args A plus what PAYLOAD says of its thread, now THREAD (nil when
  new): the request as the title while the thread has only its id for a name,
  and the model. The title is remembered as :request-title, so the name agy
  gives the conversation later still replaces it."
  [a payload thread]
  (let [title (user-text (get payload "lastUserInput"))
        title (when (contains? (hash-set nil "" (:handle a) (subs (:id a) 4)) (:title thread)) title)
        model (not-empty (get payload "modelName"))
        agy (get-in thread [:meta :agy])
        agy' (cond-> agy model (assoc :model-name model) title (assoc :request-title title))]
    (cond-> a
      title (assoc :title title)
      (not= agy agy') (assoc :meta (assoc (:meta thread) :agy agy')))))

(def resend-ms
  "How long an unchanged report stays unsent: utkik may have marked the thread
  idle in between, and the next one after this corrects it."
  60000)

(defn sent-file
  "Where the report last sent for conversation ID is kept: under
  XDG_RUNTIME_DIR in ENV, else the temp directory."
  [env id]
  (fs/path (or (not-empty (get env "XDG_RUNTIME_DIR")) (fs/temp-dir)) "utkik-agy-hook" id))

(defn- sent? [file report now-ms]
  (try (and (= report (slurp (str file)))
            (< -1 (- now-ms (fs/file-time->millis (fs/last-modified-time file))) resend-ms))
       (catch Exception _ false)))

(defn- keep-sent!
  "Keeps REPORT in FILE through a rename, so a hook running beside this one
  never reads half of it."
  [file report]
  (try (fs/create-dirs (fs/parent file))
       (let [tmp (fs/create-temp-file {:dir (fs/parent file)})]
         (spit (str tmp) report)
         (fs/move tmp file {:replace-existing true :atomic-move true}))
       (catch Exception _ nil)))

(defn run
  "Reads the payload from IN, sends the upsert to the daemon under DIR within
  TIMEOUT-MS, and returns what was sent (nil when nothing was). Never throws."
  [args in {:keys [dir env timeout-ms proc-dir pid] :or {timeout-ms 1500}}]
  (try
    (let [payload (json/parse-string (slurp in))
          phase (phase (first args) payload)
          dir (str (or dir (client/data-dir)))
          owner (merge {:kaj-pane (get env "KAJ_PANE")}
                       (when pid (agy-ancestor (or proc-dir "/proc") pid)))
          a (when-not (subagent? payload env)
              (thread-args payload phase (get env "OSC7577_TOKEN") owner))]
      (when a
        (let [file (sent-file env (get payload "conversationId"))
              report (pr-str [dir (into (sorted-map) (update a :jump #(into (sorted-map) %)))])
              call! (fn [command args] (client/call! dir {:command command :args args :timeout-ms timeout-ms}))]
          (when-not (and (= "pre" phase) (not= 0 (get payload "invocationNum" 0)) (sent? file report (System/currentTimeMillis)))
            (let [t (when (or (get payload "lastUserInput") (get payload "modelName")) (call! :thread {:id (:id a)}))
                  ;; Any other failure is no news about the thread, and taking
                  ;; it for a new one would overwrite its title and meta.
                  a (if (or (:ok t) (= :not-found (:error t))) (with-details a payload (:ok t)) a)]
              (when (contains? (call! :upsert-thread! a) :ok)
                (if (= "stop" phase) (fs/delete-if-exists file) (keep-sent! file report))
                a))))))
    (catch Throwable _ nil)))

(defn -main [& args]
  (run args *in* {:env (into {} (System/getenv)) :pid (.pid (ProcessHandle/current))})
  ;; A hook answers with JSON; {} changes nothing in the turn.
  (println "{}")
  (flush))
