#!/usr/bin/env snabb
;; desktop/lib/rex_snapshot.clj against a throwaway Rex server (its own HOME,
;; state and runtime dir, never yours): a pane saved with the shell
;; .../bin/cljsh, a path that no longer exists, comes back after the migration
;; running .../bin/skal in its own folder, where without it Rex restores the
;; pane with default options; a snapshot a live process holds is left alone.
(require '[babashka.classpath :as classpath] '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.string :as str])
(def root (str (fs/parent (fs/parent (fs/parent (fs/parent (fs/real-path *file*)))))))
(classpath/add-classpath (str root "/desktop/lib"))
(require '[rex-snapshot])
(def tmp (str (fs/create-temp-dir {:prefix "rex-snapshot-test-"})))
(def env {"HOME" tmp "PATH" (System/getenv "PATH") "SHELL" "bash"
          "XDG_RUNTIME_DIR" (str tmp "/run") "XDG_CONFIG_HOME" (str tmp "/config")
          "XDG_STATE_HOME" (str tmp "/state") "XDG_DATA_HOME" (str tmp "/data")
          "REX_RUNTIME_DIR" (str tmp "/run") "REX_HOME" (str tmp "/rex")})
(def pane-dir (str tmp "/work"))
(doseq [d ["/run" "/config/rex" "/bin" "/work"]] (fs/create-dirs (str tmp d)))
(spit (str tmp "/config/rex/init.lua") "")
;; skal's stand-in; bin/cljsh, its old name, is gone, as after the switch.
(fs/create-sym-link (str tmp "/bin/skal") (str (fs/which "bash")))
(def state (str tmp "/state/rex"))
(def old-shell (str tmp "/bin/cljsh"))

(defn rex [& args] (apply p/sh {:env env :continue true :in ""} "rex" "--autostart=false" args))
(defn start [] (rex "server" "start" "--env" "HOME" "--env" "XDG_STATE_HOME" "--env" "XDG_CONFIG_HOME"))
(defn server-pid [] (some-> (re-find #"pid: (\d+)" (:out (rex "server" "status"))) second parse-long))
(defn stop []
  (let [pid (server-pid)]
    (rex "server" "stop")
    (loop [n 0] (when (and pid (fs/exists? (str "/proc/" pid)) (< n 100)) (Thread/sleep 100) (recur (inc n))))))
(defn dbs [] (map str (fs/glob tmp "**/servers/*/snapshot/snapshot.db")))
(defn sqlite [db q] (str/trim (:out (p/sh {:continue true} "sqlite3" db q))))
(defn saved-shells [db]
  (re-seq #"\"shell\":\"[^\"]*\"" (str (sqlite db "select layout from sessions") (sqlite db "select cast(options as text) from blocks"))))
(defn shell-children
  "The argv0 of each process the server PID started."
  [pid]
  (for [d (fs/list-dir "/proc") :let [c (parse-long (str (fs/file-name d)))] :when c
        :let [st (try (slurp (str d "/status")) (catch Exception _ ""))]
        :when (= (str pid) (second (re-find #"(?m)^PPid:\s+(\d+)" st)))]
    [(first (str/split (try (String. (java.nio.file.Files/readAllBytes (fs/path (str d) "cmdline"))) (catch Exception _ "")) #"\x00"))
     (try (str (fs/read-link (str d "/cwd"))) (catch Exception _ nil))]))

(def results
  (try
    (start)
    (rex "new" "a" "-c" pane-dir)
    (Thread/sleep 1000)
    (stop)
    (let [db (first (dbs))
          lock (str (fs/path (fs/parent (fs/parent db)) "snapshot.lock"))
          ;; A pane brygga opened before the rename: its block names cljsh.
          _ (sqlite db (str "update sessions set layout = replace(layout, '\"options\":{', '\"options\":{\"shell\":\"" old-shell "\",');"
                            "update blocks set options = cast(replace(cast(options as text), '{\"cwd', '{\"shell\":\"" old-shell "\",\"cwd') as blob);"))
          before (saved-shells db)
          saved-lock (slurp lock)
          _ (spit lock (str "{\"v\":1,\"pid\":" (.pid (java.lang.ProcessHandle/current)) "}"))
          held (rex-snapshot/migrate-shells! state)
          held-after (saved-shells db)
          _ (spit lock saved-lock)
          done (rex-snapshot/migrate-shells! state)
          after (saved-shells db)
          again (rex-snapshot/migrate-shells! state)
          _ (start)
          _ (Thread/sleep 1500)
          kids (shell-children (server-pid))
          log (str/join "\n" (map (comp slurp str) (fs/glob tmp "**/servers/*.log")))]
      [["the saved pane names bin/cljsh, which does not exist" (and (= 2 (count before)) (every? #(str/includes? % "/bin/cljsh") before) (not (fs/exists? old-shell)))]
       ["a snapshot a live process holds is left alone" (and (empty? held) (= before held-after))]
       ["the migration points the pane at bin/skal" (and (= [{:db db :changed 2}] done) (= 2 (count after)) (every? #(str/includes? % (str tmp "/bin/skal")) after))]
       ["a second run changes nothing" (empty? again)]
       ["the restored pane runs skal, as a login shell, in its own folder" (some (fn [[argv0 cwd]] (and (= "-skal" argv0) (= pane-dir cwd))) kids)]
       ["Rex restored it with its own options" (not (str/includes? log "restoring with default options"))]])
    (finally (stop) (fs/delete-tree tmp))))

(doseq [[label ok] results] (println (if ok "ok  " "FAIL") label))
(System/exit (if (every? second results) 0 1))
