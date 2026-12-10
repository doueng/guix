#!/usr/bin/env snabb
;; A rex command in the Guix session env must never start a Rex server
;; without SSL_CERT_FILE (T219). Rex autostart passes only an allowlist of the
;; env, so the Home environment (modules/engstrand/features/dotfiles.scm) sets
;; REX_AUTOSTART=false. This runs plain `rex ls` against a throwaway runtime
;; dir with this process's env, SSL_CERT_FILE and Home's variables, as after a
;; login, and checks that no server started, or that one holds SSL_CERT_FILE.
(require '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.string :as str])
(def root (str (fs/parent (fs/parent (fs/parent (fs/parent (fs/real-path *file*)))))))
(def home-vars
  (into {} (for [[_ k v] (re-seq #"\(\"([A-Z_]+)\" \. \"([^\"$]*)\"\)"
                                 (slurp (str root "/modules/engstrand/features/dotfiles.scm")))]
             [k v])))
(def tmp (str (fs/create-temp-dir {:prefix "rex-autostart-test-"})))
(def env (merge (into {} (System/getenv))
                {"SSL_CERT_FILE" "/etc/ssl/certs/ca-certificates.crt"
                 "HOME" tmp "XDG_STATE_HOME" (str tmp "/state") "XDG_CONFIG_HOME" (str tmp "/config")
                 "REX_RUNTIME_DIR" (str tmp "/run") "REX_HOME" (str tmp "/rex")}
                home-vars))
(fs/create-dirs (str tmp "/run"))
(defn rex [& args] (apply p/sh {:env env :continue true :in ""} "rex" args))
(def result
  (try
    (rex "ls")
    (let [pid (second (re-find #"pid: (\d+)" (:out (rex "--autostart=false" "server" "status"))))
          senv (when pid (String. (java.nio.file.Files/readAllBytes (fs/path "/proc" pid "environ"))))]
      (cond (nil? pid) [true "rex ls started no server (REX_AUTOSTART=false)"]
            (str/includes? senv "SSL_CERT_FILE=") [true (str "rex ls started server " pid " with SSL_CERT_FILE")]
            :else [false (str "rex ls started server " pid " without SSL_CERT_FILE, so git and jj in its panes fail certificate checks")]))
    (finally (rex "--autostart=false" "server" "stop") (fs/delete-tree tmp))))
(println (if (first result) "ok  " "FAIL") (second result))
(System/exit (if (first result) 0 1))
