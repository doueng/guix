(ns varv.super.frontend
  "Tern, the editor that shows the super-agent to you (T258): its varv
  module is where `varv inbox`, a notification's click and Alt+Space i take
  you. The Router's and Workers' sessions run in the headless host
  (varv.super.host)."
  (:require [babashka.fs :as fs]
            [varv.sysenv :as sysenv]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.net InetSocketAddress Socket]))

(defn- state-home [] (or (sysenv/getenv "XDG_STATE_HOME") (str (fs/expand-home "~/.local/state"))))

;; A running Tern leaves {:port :tty} in ~/.local/state/varv/tern/PORT for
;; the port its varv module listens on (tern.mod.varv/listen!).

(defn tern-dir [] (fs/path (sysenv/app-dir (state-home)) "tern"))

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
  "The shell command that opens Tern on VIEW (TERN_VARV's value, such as
  \"goto T12 a3\") in a new Kaj tab."
  [view]
  (str "kaj ctl tab.new --env 'TERN_VARV=" (str/replace view #"[^A-Za-z0-9 ._-]" "") "' -- tern"))
