(ns bbh.super.frontend
  "Which editor shows the super-agent to you: :emacs, the bbh-super daemon's
  Inbox and agent-shell buffers, or :tern, the Tern editor's bbh module
  (T258). Either way the bbh-super Emacs daemon still hosts the Router's and
  Workers' sessions; this picks only where `bbh inbox`, a notification's
  click and Alt+Space i take you.

  The choice, first that is set: BBH_FRONTEND; ~/.local/state/bbh/frontend,
  which `bbh frontend tern|emacs` writes and `bbh frontend default` removes;
  ~/.config/bbh/frontend, which Guix Home writes from
  feature-familiar-bbh-web's #:frontend; else :emacs."
  (:require [babashka.fs :as fs]
            [bbh.sysenv :as sysenv]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.net InetSocketAddress Socket]))

(def frontends #{:emacs :tern})

(defn- parse [s]
  (let [k (some-> s str str/trim not-empty (str/replace #"^:" "") keyword)]
    (frontends k)))

(defn- state-home [] (or (sysenv/getenv "XDG_STATE_HOME") (str (fs/expand-home "~/.local/state"))))
(defn- config-home [] (or (sysenv/getenv "XDG_CONFIG_HOME") (str (fs/expand-home "~/.config"))))

(defn override-file [] (fs/path (state-home) "bbh" "frontend"))
(defn config-file [] (fs/path (config-home) "bbh" "frontend"))

(defn- read-file [f] (when (fs/exists? f) (slurp (str f))))

(defn frontend
  "The frontend in use: :emacs or :tern."
  []
  (or (parse (sysenv/getenv "BBH_FRONTEND"))
      (parse (read-file (override-file)))
      (parse (read-file (config-file)))
      :emacs))

(defn host
  "What hosts the Router's and Workers' sessions: :emacs, the bbh-super
  daemon, or :headless, bbh.super.host. BBH_HOST picks; else Tern as the
  frontend means the headless host."
  []
  (or (#{:emacs :headless} (some-> (sysenv/getenv "BBH_HOST") str/trim not-empty keyword))
      (if (= :tern (frontend)) :headless :emacs)))

(defn set-override!
  "Use FRONTEND (:emacs or :tern) whatever Guix Home says, or with nil go
  back to what it says."
  [frontend]
  (let [f (override-file)]
    (if (nil? frontend)
      (fs/delete-if-exists f)
      (do (when-not (frontends frontend) (throw (ex-info (str "no frontend " frontend) {:error :invalid})))
          (fs/create-dirs (fs/parent f))
          (spit (str f) (name frontend))))))

;; A running Tern leaves {:port :tty} in ~/.local/state/bbh/tern/PORT for
;; the port its bbh module listens on (tern.mod.bbh/listen!).

(defn tern-dir [] (fs/path (state-home) "bbh" "tern"))

(defn tern-views
  "The running Terns that registered, newest first."
  []
  (->> (when (fs/exists? (tern-dir)) (fs/list-dir (tern-dir)))
       (keep #(try (assoc (edn/read-string (slurp (str %))) :file (str %)) (catch Exception _ nil)))
       (sort-by #(- (.toMillis (fs/last-modified-time (:file %)))))))

(defn tell-tern!
  "Send BODY, such as \"goto T12 a3\", to the Tern listening on PORT.
  Whether it took it; a port that refuses is forgotten."
  [{:keys [port file]} body]
  (try (with-open [sock (doto (Socket.) (.connect (InetSocketAddress. "127.0.0.1" (int port)) 1000))
                   out (io/writer (.getOutputStream sock))]
         (.write out (str "POST / HTTP/1.1\r\nHost: 127.0.0.1\r\nContent-Length: " (count (.getBytes ^String body "UTF-8")) "\r\n\r\n" body))
         (.flush out)
         true)
       (catch java.io.IOException _
         (some-> file fs/delete-if-exists)
         false)))

(defn tern-goto!
  "Have the newest running Tern show the Inbox at THREAD and ASK. The view
  it reached ({:port :tty}), or nil when none runs."
  [thread ask]
  (some #(when (tell-tern! % (str/join " " (remove nil? ["goto" thread ask]))) %) (tern-views)))

(defn tern-command
  "The shell command that opens Tern on VIEW (TERN_BBH's value, such as
  \"goto T12 a3\") in a new terminal window."
  [view]
  (str "ghostty -e env TERN_BBH='" (str/replace view #"[^A-Za-z0-9 ._-]" "") "' tern"))

(defn -main
  "bbh frontend: print the frontend; bbh frontend tern|emacs|default sets it."
  [& [choice]]
  (case choice
    nil (println (name (frontend)))
    "default" (do (set-override! nil) (println (str (name (frontend)) ", from " (if (fs/exists? (config-file)) (str (config-file)) "bbh's default"))))
    ("tern" "emacs") (do (set-override! (keyword choice)) (println choice))
    (do (println "usage: bbh frontend [tern|emacs|default]") (System/exit 2))))
