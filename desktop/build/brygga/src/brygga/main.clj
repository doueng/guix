(ns brygga.main
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [rex-snapshot]
            [rexmux.engine :as engine]))

(defn- expand-home [p] (if (and (string? p) (str/starts-with? p "~")) (str (fs/home) (subs p 1)) p))

(defn config-path []
  (or (not-empty (System/getenv "BRYGGA_CONFIG"))
      (str (fs/path (or (System/getenv "XDG_CONFIG_HOME") (str (fs/path (fs/home) ".config"))) "brygga" "config.edn"))))

;; Resolve bare shell name: Rex restored login shells may lack it on PATH.
(defn shell-path [sh]
  (when sh
    (if (or (str/includes? sh "/") (= sh "none")) sh (or (some-> (fs/which sh) str) sh))))

(defn load-config [path]
  (let [c (engine/read-config path)]
    (cond-> c
      (get-in c [:startup :cwd]) (update-in [:startup :cwd] expand-home)
      true (assoc :shell (shell-path (or (not-empty (System/getenv "BRYGGA_SHELL")) (:shell c)))))))

;; Rex's default server env allowlist drops Guix session vars (SEGEL_SOCKET, SSL_CERT_FILE, GUIX_LOCPATH).
(defn server-env? [k]
  (not (or (#{"TERM" "TERMINFO" "TERM_PROGRAM" "TERM_PROGRAM_VERSION" "PWD" "OLDPWD"
              "SHLVL" "_" "INSIDE_EMACS"} k)
           (re-find #"^(REX_|BRYGGA_|GHOSTTY_)" k))))

(defn start-args [env & [tailscale?]]
  (cond-> (into ["server" "start"] (mapcat #(when (server-env? %) ["--env" %])) (sort (keys env)))
    tailscale? (conj "--tailscale")))

;; rex server tailscale on is runtime-only; re-enable on each local connect.
(defn tailnet-on! [log]
  (let [{:keys [exit out err]} (p/sh {:continue true :in "" :timeout 30000}
                                     (or (System/getenv "BRYGGA_REX") "rex")
                                     "--autostart=false" "server" "tailscale" "on")]
    (log "rex server tailscale on" exit (str/trim (str out err)))
    exit))

(defn lock-holder [err]
  (when-let [lock (second (re-find #"\(lock file ([^)]+)\)" (str err)))]
    (let [h (try (json/parse-string (slurp lock) true) (catch Exception _ nil))]
      (when (integer? (:pid h))
        {:pid (:pid h) :since (:since h) :lock lock}))))

(defn- proc-argv [pid]
  (try (str/split (String. (java.nio.file.Files/readAllBytes (fs/path "/proc" (str pid) "cmdline"))) #"\x00")
       (catch Exception _ nil)))

;; elogind removes /run/user/UID on logout, leaving orphaned Rex servers holding the state lock.
(defn orphan? [{:keys [pid since]} now-ms]
  (let [argv (proc-argv pid)
        t (try (.toEpochMilli (java.time.Instant/parse since)) (catch Exception _ nil))]
    (boolean (and (some #(str/ends-with? % "rex") (take 1 argv))
                  (some #{"server"} argv) (some #{"run"} argv)
                  (= (str (fs/owner (str "/proc/" pid))) (System/getProperty "user.name"))
                  t (> (- now-ms t) (or (some-> (System/getenv "BRYGGA_ORPHAN_AGE_MS") parse-long) 30000))))))

(defn start-local! [log & [{:keys [tailscale]}]]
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
  {:id :client/reload :title "Client: reload its bb code and config" :category "help" :source :local
   :doc "Run the brygga hub anew on this session, so an edit to its bb code or config.edn takes effect. Rex keeps the panes and their programs, and brygga-panes keeps their windows."
   :run (fn [_ _] [[:client/reload {}]])})
