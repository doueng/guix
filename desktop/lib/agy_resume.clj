;; agy (Antigravity CLI) PreInvocation hook: tell Kaj, over OSC 7577, to bring this
;; tab back as `agy --conversation <id>` after a restart. agy runs hooks with its own
;; environment (OSC7577_TOKEN) and controlling terminal, and passes the conversation
;; on stdin; desktop/configs/antigravity/hooks.json wires it up.
(ns agy-resume
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]
            [resume])
  (:import [java.security MessageDigest]))

(defn report-for
  "The resume report for one hook payload, or nil when it names no conversation
  or a subagent's: the tab comes back with the root conversation."
  [{:strs [conversationId rootConversationId cwd]}]
  (when (and (string? conversationId) (re-matches #"[A-Za-z0-9-]{1,64}" conversationId)
             (or (str/blank? rootConversationId) (= rootConversationId conversationId)))
    (cond-> {:argv ["agy" "--conversation" conversationId]}
      (and (string? cwd) (str/starts-with? cwd "/")) (assoc :cwd cwd))))

(defn- hex8 [^String s]
  (let [d (.digest (MessageDigest/getInstance "SHA-256") (.getBytes s "UTF-8"))]
    (apply str (map #(format "%02x" (bit-and % 0xff)) (take 8 d)))))

(defn- marker
  "PreInvocation runs before every model call, so remember per Kaj pane (its token)
  what was last reported and stay quiet until the conversation or cwd changes."
  [dir token]
  (str (fs/path dir (hex8 token))))

(defn report-once!
  "Report `payload` to `tty` unless the same report already went to this pane.
  Returns the sequence written, or nil."
  [payload {:keys [env tty dir]}]
  (let [token (resume/token env)
        report (report-for payload)
        seen (pr-str report)
        m (when token (marker dir token))]
    (when (and report token (not (and (fs/exists? m) (= seen (slurp m)))))
      (when-let [s (resume/report! (assoc report :pid (.pid (java.lang.ProcessHandle/current)))
                                   {:env env :tty tty})]
        (fs/create-dirs dir)
        (spit m seen)
        s))))

(defn -main []
  (try
    (let [env (into {} (System/getenv))]
      (report-once! (json/parse-string (slurp *in*))
            {:env env
             :tty "/dev/tty"
             :dir (str (fs/path (or (get env "XDG_RUNTIME_DIR") "/tmp") "agy-resume"))}))
    (catch Exception _ nil))
  ;; A hook answers with JSON; {} changes nothing in the turn.
  (println "{}"))
