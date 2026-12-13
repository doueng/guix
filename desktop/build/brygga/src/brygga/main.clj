(ns brygga.main
  "Shared hub helpers for the brygga client: config loading, local Rex server
  startup and orphan cleanup, Tailscale serving, and M-x Client: reload."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [rex-snapshot]
            [rexmux.engine :as engine]))

;; ---- configuration ----

(defn- expand-home [p] (if (and (string? p) (str/starts-with? p "~")) (str (fs/home) (subs p 1)) p))

(defn config-path []
  (or (not-empty (System/getenv "BRYGGA_CONFIG"))
      (str (fs/path (or (System/getenv "XDG_CONFIG_HOME") (str (fs/path (fs/home) ".config"))) "brygga" "config.edn"))))

(defn shell-path
  "The configured shell, a bare name resolved on PATH: a tab Rex restores
  after a reboot runs a login shell whose PATH may lack it."
  [sh]
  (when sh
    (if (or (str/includes? sh "/") (= sh "none")) sh (or (some-> (fs/which sh) str) sh))))

(defn load-config [path]
  (let [c (engine/read-config path)]
    (cond-> c
      (get-in c [:startup :cwd]) (update-in [:startup :cwd] expand-home)
      true (assoc :shell (shell-path (or (not-empty (System/getenv "BRYGGA_SHELL")) (:shell c)))))))

(defn server-env?
  "Whether a new Rex server should get variable K from the session. Rex
  starts its server from an allowlist that keeps WAYLAND_DISPLAY but drops
  the rest of the Guix session env: SEGEL_SOCKET, so segel ctl in every pane
  fails (T216), and SSL_CERT_FILE, GIT_SSL_CAINFO and
  GUIX_LOCPATH, so jj git push failed certificate checks (T219). So pass
  everything but what describes this terminal or process."
  [k]
  (not (or (#{"TERM" "TERMINFO" "TERM_PROGRAM" "TERM_PROGRAM_VERSION" "PWD" "OLDPWD"
              "SHLVL" "_" "INSIDE_EMACS"} k)
           (re-find #"^(REX_|BRYGGA_|GHOSTTY_)" k))))

(defn start-args
  "rex server start, passing the variables of ENV that server-env? keeps,
  and --tailscale when TAILSCALE?, so the server serves the phone from its
  start (T282)."
  [env & [tailscale?]]
  (cond-> (into ["server" "start"] (mapcat #(when (server-env? %) ["--env" %])) (sort (keys env)))
    tailscale? (conj "--tailscale")))

(defn tailnet-on!
  "Serve the local Rex server's API on the tailnet, at rex.<tailnet>.ts.net,
  where the Rex phone app connects (T248). rex server tailscale on is
  runtime-only and a server any rex command autostarts has no --tailscale
  (start-local! passes it only to the servers the client starts), so
  every server restart took the phone offline until someone ran it again
  (T282). The client runs it each time it connects to the local server; it is
  idempotent and quick once the node is signed in. --autostart=false, so it
  never starts a server of its own. Returns the exit code."
  [log]
  (let [{:keys [exit out err]} (p/sh {:continue true :in "" :timeout 30000}
                                     (or (System/getenv "BRYGGA_REX") "rex")
                                     "--autostart=false" "server" "tailscale" "on")]
    (log "rex server tailscale on" exit (str/trim (str out err)))
    exit))

(defn lock-holder
  "The server rex server start's error ERR says holds the saved sessions:
  {:pid :since :lock}, read from the lock file the error names, else nil."
  [err]
  (when-let [lock (second (re-find #"\(lock file ([^)]+)\)" (str err)))]
    (let [h (try (json/parse-string (slurp lock) true) (catch Exception _ nil))]
      (when (integer? (:pid h))
        {:pid (:pid h) :since (:since h) :lock lock}))))

(defn- proc-argv [pid]
  (try (str/split (String. (java.nio.file.Files/readAllBytes (fs/path "/proc" (str pid) "cmdline"))) #"\x00")
       (catch Exception _ nil)))

(defn orphan?
  "Whether HOLDER, a server holding the saved sessions while nothing answers
  at the socket, is one to stop: a live rex server run of this user that
  took the lock over 30 s before NOW-MS, so not one starting up. It is a
  server from an earlier login, whose socket went with that login's runtime
  dir (elogind removes /run/user/UID at logout), or one stuck stopping."
  [{:keys [pid since]} now-ms]
  (let [argv (proc-argv pid)
        t (try (.toEpochMilli (java.time.Instant/parse since)) (catch Exception _ nil))]
    (boolean (and (some #(str/ends-with? % "rex") (take 1 argv))
                  (some #{"server"} argv) (some #{"run"} argv)
                  (= (str (fs/owner (str "/proc/" pid))) (System/getProperty "user.name"))
                  ;; BRYGGA_ORPHAN_AGE_MS: tests, whose server is seconds old.
                  t (> (- now-ms t) (or (some-> (System/getenv "BRYGGA_ORPHAN_AGE_MS") parse-long) 30000))))))

(defn start-local!
  "Start the local Rex server, which rex server start does only when none
  answers, replacing a socket a dead one left. When a server that does not
  answer still holds the saved sessions (orphan?), as one from an earlier
  login does for as long as it lives, SIGTERM it, which saves every session
  and exits, then start again. Returns news for the echo line, else nil.
  OPTS :tailscale starts it with --tailscale. A snapshot no server holds
  first gets its renamed shells migrated (rex-snapshot), so the server that
  restores it finds them."
  [log & [{:keys [tailscale]}]]
  (let [start #(do (doseq [r (rex-snapshot/migrate-shells!)] (log "rex snapshot shells" r))
                   (apply p/sh {:continue true :in ""} (or (System/getenv "BRYGGA_REX") "rex") (start-args (System/getenv) tailscale)))
        {:keys [exit out err]} (start)
        _ (log "rex server start" exit (str/trim (str out err)))
        holder (when-not (zero? exit) (lock-holder err))]
    (cond
      (zero? exit) nil
      (and holder (orphan? holder (System/currentTimeMillis)))
      (let [pid (:pid holder)]
        (log "stopping unreachable Rex server" pid "since" (:since holder))
        (p/sh "kill" "-TERM" (str pid))
        (loop [n 0] (when (and (seq (proc-argv pid)) (< n 150)) (Thread/sleep 100) (recur (inc n))))
        (let [r (start)]
          (log "rex server start" (:exit r) (str/trim (str (:out r) (:err r))))
          (str "Rex server " pid " from an earlier login held the sessions out of reach; stopped it"
               (if (zero? (:exit r)) ", started a new one" (str ", but the new one failed: " (first (str/split-lines (str (:err r)))))))))
      :else (str "rex server start failed: " (or (first (str/split-lines (str/trim (str err)))) exit)))))

(def reload-command
  "M-x Client: reload, also rex -C brygga do mx.client.reload and make
  refresh: the hub starts again from the checkout's bb code and config on the
  session it showed, keeping every open pane window."
  {:id :client/reload :title "Client: reload its bb code and config" :category "help" :source :local
   :doc "Run the brygga hub anew on this session, so an edit to its bb code or config.edn takes effect. Rex keeps the panes and their programs, and brygga-panes keeps their windows."
   :run (fn [_ _] [[:client/reload {}]])})
