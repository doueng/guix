;; bb verify:reconnect: the windows hub reconnects on its own, with what
;; happened on its echo line, against a throwaway Rex server under a temp
;; HOME and runtime dir (never yours). No display: the hub opens no windows
;; (GHOSTTY_REX_OPEN=none, GHOSTTY_REX_WM=none) and its echoes go to a file.
;;
;; 1. The server stops under the hub: it says not connected, starts a server
;;    and is connected again.
;; 2. A logout (T225, o4729): the runtime dir goes, as elogind removes
;;    /run/user/UID, but the server lives on, holding the saved sessions with
;;    no socket. Before the fix every new server failed on its lock until that
;;    one died, minutes later, and the hub said not connected all along. Now
;;    the next hub stops it, starts a server that restores the session, and
;;    says so.
(ns rexg.reconnect-e2e
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def ^:private here (str (fs/parent (fs/parent (fs/parent (fs/absolutize *file*))))))
(def results (atom []))

(defn- check! [name ok & [detail]]
  (swap! results conj {:name name :ok (boolean ok)})
  (println (if ok "PASS" "FAIL") (str "reconnect: " name) (if detail (str "- " detail) ""))
  ok)

(defn- wait-for [ms f]
  (loop [t 0]
    (or (try (f) (catch Exception _ nil))
        (when (< t ms) (Thread/sleep 200) (recur (+ t 200))))))

(defn- env [root]
  {"HOME" root "PATH" (System/getenv "PATH") "SHELL" "bash" "TERM" "xterm-256color"
   "XDG_RUNTIME_DIR" (str root "/run") "XDG_CONFIG_HOME" (str root "/config")
   "XDG_STATE_HOME" (str root "/state") "XDG_DATA_HOME" (str root "/data")
   ;; The hub looks for XDG_RUNTIME_DIR/rex/server.sock, where this puts it.
   "REX_RUNTIME_DIR" (str root "/run/rex") "REX_HOME" (str root "/rex")})

(defn- address [root] (str "unix://" root "/run/rex/server.sock"))

(defn- rex
  "The rex CLI on the test's server only: -S names it, since rex server stop
  and status otherwise act on the account's own server, yours (T210)."
  [root & args]
  (apply p/sh {:env (env root) :continue true :in ""} "rex" "--autostart=false" "-S" (address root) args))

(defn- server-pid
  "The test server's pid, only when its status names the test's socket."
  [root]
  (let [out (:out (rex root "server" "status"))]
    (when (str/includes? out (str "endpoint: " (address root)))
      (some-> (re-find #"pid: (\d+)" out) second parse-long))))

(defn- hub-connected? [root]
  (let [{:keys [exit out]} (rex root "client" "ls" "--json")]
    (and (zero? exit)
         (some (fn [c] (and (= "ghostty-rex-e2e" (get-in c [:info :label])) (= "connected" (:connection_state c))))
               (:clients (json/parse-string out true))))))

(defn- has-session? [root label]
  (some (fn [l] (= label (first (str/split (str/trim l) #"\s+"))))
        (rest (str/split-lines (:out (rex root "ls"))))))

(defn- start-hub! [root n]
  (p/process {:env (merge (env root)
                          {"GHOSTTY_REX_OPEN" "none" "GHOSTTY_REX_WM" "none" "GHOSTTY_REX_PANES" "ghostty"
                           "GHOSTTY_REX_WINDOWS_SOCKET" (str root "/hub" n ".sock")
                           "REXG_CONFIG" (str root "/config.edn") "REXG_LABEL" "ghostty-rex-e2e"
                           "REXG_LOG" (str root "/hub" n ".log") "REXG_ECHO_FILE" (str root "/echo")
                           "REXG_ORPHAN_AGE_MS" "0" "REXG_PICK_CMD" "true"})
              :dir here :out (str root "/hub" n ".out") :err (str root "/hub" n ".out")}
             (str (fs/which "bb")) "-Xmx64m" "windows"))

(defn- echoes [root] (try (slurp (str root "/echo")) (catch Exception _ "")))

(defn run! [root]
  (fs/create-dirs (str root "/run"))
  (fs/create-dirs (str root "/config/rex"))
  (spit (str root "/config/rex/init.lua") "")
  (spit (str root "/config.edn")
        (pr-str {:servers [{:label "local" :address nil}] :mode :windows :shell "bash"
                 :startup {:label "main" :cwd root :windows [{:label "shell"}]}}))
  (rex root "server" "start")
  (when-not (server-pid root) (throw (ex-info "the test server did not start at its own socket" {})))
  (let [hub (start-hub! root 1)]
    (try
      (check! "the hub connects and makes the startup session"
              (wait-for 20000 #(and (hub-connected? root) (has-session? root "main"))))
      ;; 1. The server stops under the hub.
      (let [old (server-pid root)]
        (when old (rex root "server" "stop"))
        (check! "after rex server stop the hub starts a server and reconnects"
                (wait-for 20000 #(and (not= old (server-pid root)) (hub-connected? root))))
        (check! "it said so: not connected, then connected again"
                (wait-for 5000 #(let [e (echoes root)]
                                  (and (str/includes? e "not connected") (str/includes? e "connected again"))))
                (pr-str (echoes root))))
      (finally (p/destroy-tree hub) (deref hub 5000 nil))))
  ;; 2. A logout: the hub and the runtime dir go, the server stays.
  (let [orphan (server-pid root)
        _ (fs/delete-tree (str root "/run"))
        _ (fs/create-dirs (str root "/run"))
        _ (spit (str root "/echo") "")
        t0 (System/currentTimeMillis)
        hub (start-hub! root 2)]
    (try
      (check! "the old server outlives its runtime dir" (and orphan (fs/exists? (str "/proc/" orphan))) orphan)
      (check! "after a logout the new hub reconnects within 30 s" (wait-for 30000 #(hub-connected? root))
              (str (- (System/currentTimeMillis) t0) " ms"))
      (check! "the old server is stopped" (not (fs/exists? (str "/proc/" orphan))))
      (check! "the new server restored the session" (has-session? root "main"))
      (check! "the echo line names what happened"
              (wait-for 5000 #(str/includes? (echoes root) (str "Rex server " orphan " from an earlier login")))
              (pr-str (echoes root)))
      (finally
        (p/destroy-tree hub) (deref hub 5000 nil)
        ;; Without the fix the orphan lives on, and has no socket to stop it by.
        (when (and orphan (fs/exists? (str "/proc/" orphan))) (p/sh "kill" "-TERM" (str orphan)))))))

(defn -main [& args]
  (let [root (str (fs/create-temp-dir {:prefix "rexg-reconnect-"}))]
    (try (run! root)
         (catch Exception e (check! (str "ran without error: " (ex-message e)) false))
         (finally
           (when (server-pid root) (rex root "server" "stop"))
           (if (some #{"--keep"} args) (println "kept" root) (fs/delete-tree root))))
    (let [bad (remove :ok @results)]
      (println (str (- (count @results) (count bad)) "/" (count @results) " reconnect checks pass"))
      (System/exit (if (seq bad) 1 0)))))
