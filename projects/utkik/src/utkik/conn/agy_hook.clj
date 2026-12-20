(ns utkik.conn.agy-hook
  "bin/utkik-agy-hook: an Antigravity hook that tells utkik serve a session
  started or finished a turn. agy passes {conversationId, cwd, ...} as JSON on
  stdin; the phase (pre, post, stop) comes from argv, else the payload's hook
  event name. It sends one :upsert-thread! with a short timeout, stays silent
  when utkik is down, and always answers {} so it never changes the turn.
  It loads only utkik.client, so it starts fast.

  The jump also names the interactive agy that ran the hook (:agy-pid,
  :agy-start) and its Kaj pane (:kaj-pane, :kaj-token): an agy started bare,
  without --conversation, holds its conversation as surely as a resumed one,
  and utkik must find it before it writes to that conversation itself."
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]
            [utkik.client :as client]))

(defn phase
  "pre, post or stop: ARG when given, else from the payload's hook event name
  (PreInvocation is pre), else post."
  [arg payload]
  (let [ev (str (or (get payload "hookEventName") (get payload "hook_event_name") ""))]
    (cond (not (str/blank? arg)) (str/lower-case arg)
          (str/starts-with? (str/lower-case ev) "pre") "pre"
          (str/starts-with? (str/lower-case ev) "stop") "stop"
          :else "post")))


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
                :work-state (if (= "pre" phase) :working :idle)
                :jump (cond-> {:kind :agy :conversation id}
                        cwd (assoc :cwd cwd)
                        (not (str/blank? token)) (assoc :kaj-token token)
                        (not (str/blank? (:kaj-pane owner))) (assoc :kaj-pane (:kaj-pane owner))
                        (and (:agy-pid owner) (:agy-start owner)) (assoc :agy-pid (:agy-pid owner) :agy-start (:agy-start owner)))}
         cwd (assoc :project (str (fs/file-name cwd))))))))

(defn run
  "Reads the payload from IN, sends the upsert to the daemon under DIR within
  TIMEOUT-MS, and returns what was sent (nil when nothing was). Never throws."
  [args in {:keys [dir env timeout-ms proc-dir pid] :or {timeout-ms 1500}}]
  (try
    (let [payload (json/parse-string (slurp in))
          owner (merge {:kaj-pane (get env "KAJ_PANE")}
                       (when pid (agy-ancestor (or proc-dir "/proc") pid)))
          a (thread-args payload (phase (first args) payload) (get env "OSC7577_TOKEN") owner)]
      (when a
        (let [r (client/call! (or dir (client/data-dir)) {:command :upsert-thread! :args a :timeout-ms timeout-ms})]
          (when (contains? r :ok) a))))
    (catch Throwable _ nil)))

(defn -main [& args]
  (run args *in* {:env (into {} (System/getenv)) :pid (.pid (ProcessHandle/current))})
  ;; A hook answers with JSON; {} changes nothing in the turn.
  (println "{}")
  (flush))
