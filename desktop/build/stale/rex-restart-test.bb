#!/usr/bin/env snabb
;; desktop/bin/rex-restart against a throwaway Rex server (its own HOME,
;; state and runtime dir, never yours): sessions and panes come back, the new
;; server holds SSL_CERT_FILE, and a program with no resume rule that does not
;; come back fails the restart.
(require '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.string :as str])
(def root (str (fs/parent (fs/parent (fs/parent (fs/parent (fs/real-path *file*)))))))
(def tmp (str (fs/create-temp-dir {:prefix "rex-restart-test-"})))
(def env {"HOME" tmp "PATH" (System/getenv "PATH") "SHELL" "bash"
          "XDG_RUNTIME_DIR" (str tmp "/run") "XDG_CONFIG_HOME" (str tmp "/config")
          "XDG_STATE_HOME" (str tmp "/state") "XDG_DATA_HOME" (str tmp "/data")
          "REX_RUNTIME_DIR" (str tmp "/run") "REX_HOME" (str tmp "/rex")})
(fs/create-dirs (str tmp "/run"))
(fs/create-dirs (str tmp "/config/rex"))
(spit (str tmp "/config/rex/init.lua") "")
(defn rex [& args] (apply p/sh {:env env :continue true :in ""} "rex" "--autostart=false" args))
(defn restart []
  (p/sh {:env (assoc env "REX_RESTART_OWN_ENV" "1" "SSL_CERT_FILE" "/etc/ssl/certs/ca-certificates.crt" "REX_RESTART_WAIT_MS" "3000")
         :continue true :in ""}
        "bb" (str root "/desktop/bin/rex-restart")))
(defn server-env []
  (let [pid (second (re-find #"pid: (\d+)" (:out (rex "server" "status"))))]
    (when pid (String. (java.nio.file.Files/readAllBytes (fs/path "/proc" pid "environ"))))))

(def results
  (try
    (p/sh {:env env :continue true :in ""} "rex" "server" "start" "--env" "HOME" "--env" "XDG_STATE_HOME" "--env" "XDG_CONFIG_HOME")
    (rex "new" "a" "-c" tmp)
    (rex "new" "b" "-c" tmp)
    (rex "split" "-s" "b" "-c" tmp)
    (Thread/sleep 1000)
    (let [before (server-env)
          ok (restart)
          after (server-env)
          _ (rex "split" "-s" "a" "-c" tmp "--" "sleep" "600")
          _ (Thread/sleep 1000)
          lost (restart)]
      [["the throwaway server starts without SSL_CERT_FILE" (and before (not (str/includes? before "SSL_CERT_FILE=")))]
       ["rex-restart brings back every session and pane" (and (zero? (:exit ok)) (str/includes? (:out ok) "every session, pane and program is back"))]
       ["the new server holds SSL_CERT_FILE" (and after (str/includes? after "SSL_CERT_FILE="))]
       ["a program that does not come back fails the restart, by name" (and (= 1 (:exit lost)) (str/includes? (:err lost) "program sleep"))]])
    (finally (rex "server" "stop") (fs/delete-tree tmp))))

(doseq [[label ok] results] (println (if ok "ok  " "FAIL") label))
(System/exit (if (every? second results) 0 1))
