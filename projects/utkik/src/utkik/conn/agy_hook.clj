(ns utkik.conn.agy-hook
  "bin/utkik-agy-hook: an Antigravity hook that tells utkik serve a session
  started or finished a turn. agy passes {conversationId, cwd, ...} as JSON on
  stdin; the phase (pre, post, stop) comes from argv, else the payload's hook
  event name. It sends one :upsert-thread! with a short timeout, stays silent
  when utkik is down, and always answers {} so it never changes the turn.
  It loads only utkik.client, so it starts fast."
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

(defn thread-args
  "The :upsert-thread! args for hook PAYLOAD in PHASE with Kaj pane TOKEN
  (OSC7577_TOKEN), or nil when the payload names no conversation."
  [payload phase token]
  (let [id (get payload "conversationId")
        cwd (get payload "cwd")
        cwd (when (and (string? cwd) (str/starts-with? cwd "/")) cwd)]
    (when (and (string? id) (re-matches #"[A-Za-z0-9-]{1,64}" id))
      (cond-> {:id (str "agy:" id)
               :handle (subs id 0 (min 8 (count id)))
               :work-state (if (= "pre" phase) :working :idle)
               :jump (cond-> {:kind :agy :conversation id}
                       cwd (assoc :cwd cwd)
                       (not (str/blank? token)) (assoc :kaj-token token))}
        cwd (assoc :project (str (fs/file-name cwd)))))))

(defn run
  "Reads the payload from IN, sends the upsert to the daemon under DIR within
  TIMEOUT-MS, and returns what was sent (nil when nothing was). Never throws."
  [args in {:keys [dir env timeout-ms] :or {timeout-ms 1500}}]
  (try
    (let [payload (json/parse-string (slurp in))
          a (thread-args payload (phase (first args) payload) (get env "OSC7577_TOKEN"))]
      (when a
        (let [r (client/call! (or dir (client/data-dir)) {:command :upsert-thread! :args a :timeout-ms timeout-ms})]
          (when (contains? r :ok) a))))
    (catch Throwable _ nil)))

(defn -main [& args]
  (run args *in* {:env (into {} (System/getenv))})
  ;; A hook answers with JSON; {} changes nothing in the turn.
  (println "{}")
  (flush))
