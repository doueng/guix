#!/usr/bin/env snabb
;; Tests desktop/build/segel/segel-session.scm, segel's SDDM session wrapper (T311).
;;
;;   bb desktop/build/segel/session-test.bb          stand-ins for segel: exit status,
;;                                                  stderr, abort with core, SIGTERM
;;   bb desktop/build/segel/session-test.bb --e2e [SEGEL-PKG]
;;       the built package's bin/segel-session (default: guix build of
;;       modules/engstrand/packages/segel.scm) runs segel --nested on a hidden
;;       test display with a private bus; segel spawns chrome-unified as the
;;       launcher's Open Chrome row does, Chrome maps and segel stays up; then
;;       segel is aborted and session.log names SIGABRT and keeps its core.
;;
;; Nothing reaches the user's session: the display is test-display's, the bus,
;; state and roder socket are temporary, Chrome gets its own profile, and only
;; processes this test started are killed, by pid.

(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.string :as str])

(def repo (str (fs/parent (fs/parent (fs/parent (fs/parent (fs/absolutize *file*)))))))
(def script (str repo "/desktop/build/segel/segel-session.scm"))
(def failures (atom 0))

(defn check [what ok? & [detail]]
  (println (if ok? "ok:  " "FAIL:") what (if (and (not ok?) detail) (str "-- " detail) ""))
  (when-not ok? (swap! failures inc)))

(defn session-log [dir] (let [f (str dir "/state/segel/session.log")] (if (fs/exists? f) (slurp f) "")))
(defn cores [dir] (map str (fs/glob (str dir "/state/segel") "core-*")))
;; Whether the kernel pipes cores to the system's handler (T458), which keeps
;; them in /var/lib/cores; else they land in the working directory.
(def piped? (str/starts-with? (str/trim (slurp "/proc/sys/kernel/core_pattern")) "|"))
(defn core-kept? [dir log]
  (if piped?
    (boolean (re-find #"core saved: /var/lib/cores/core\." log))
    (and (= 1 (count (cores dir))) (not (fs/exists? (str dir "/core"))))))

(defn children [pid]
  (remove str/blank? (str/split-lines (:out (p/sh "pgrep" "-P" (str pid))))))

(defn wait-for [pred ms]
  (let [end (+ (System/currentTimeMillis) ms)]
    (loop [] (or (pred) (when (< (System/currentTimeMillis) end) (Thread/sleep 100) (recur))))))

(defn unit []
  (let [dir (str (fs/create-temp-dir {:prefix "segel-session-test-"}))
        wrap-env (fn [env & args]
                   (p/process (concat ["guile" "--no-auto-compile" script] args)
                              {:dir dir :extra-env (merge {"XDG_STATE_HOME" (str dir "/state")} env)
                               :out :string :err :string}))
        ;; The abort cases below are about a session that ends; restarts have their own.
        wrap (fn [& args] (apply wrap-env {"SEGEL_SESSION_RESTARTS" "0"} args))
        ;; A stand-in segel that notes each start in starts.txt, then runs BODY.
        stand-in (fn [name body]
                   (let [f (str dir "/" name)]
                     (spit f (str "#!" (fs/which "sh") "\necho \"" name " ${SEGEL_RESTARTED:-first}\" >> " dir "/starts.txt\n" body "\n"))
                     (fs/set-posix-file-permissions f "rwxr-xr-x")
                     f))
        starts (fn [] (let [f (str dir "/starts.txt")] (if (fs/exists? f) (str/split-lines (slurp f)) [])))
        sh-bin (str (fs/which "sh"))
        sleep-bin (str (fs/which "sleep"))]
    (try
      (let [r @(wrap sh-bin "-c" "echo from-segel-stderr >&2; exit 3")
            log (session-log dir)]
        (check "the wrapper exits as segel did" (= 3 (:exit r)) (:err r))
        (check "session.log has segel's stderr" (str/includes? log "from-segel-stderr") log)
        (check "session.log has the exit status" (str/includes? log "exited with status 3") log))
      (let [w (wrap sleep-bin "30")
            child (wait-for #(first (children (.pid (:proc w)))) 5000)]
        (p/sh "kill" "-ABRT" (str child))
        (let [r @w log (session-log dir)]
          (check "an aborted segel: the wrapper exits 134" (= 134 (:exit r)) (:err r))
          (check "session.log names SIGABRT and the core" (str/includes? log "killed by SIGABRT, core dumped") log)
          (check (if piped? "session.log names the handler's core" "the core moves to the state directory")
                 (core-kept? dir log) (pr-str (cores dir)))))
      ;; segel restart: status 75 starts the newest segel, which says why.
      (let [old (stand-in "old" "exit 75")
            new (stand-in "new" "exit 0")
            r @(wrap-env {"SEGEL_RESTART_BIN" new} old)]
        (check "exit 75 starts the newest segel, as an upgrade; its exit 0 ends the session"
               (and (= 0 (:exit r)) (= ["old first" "new upgrade"] (starts))) (pr-str (starts) (:err r)))
        (check "session.log says segel asked to restart" (str/includes? (session-log dir) "segel asked to restart: starting ") (session-log dir)))
      (fs/delete (str dir "/starts.txt"))
      ;; A crash starts segel again, until the third within a minute.
      (let [crasher (stand-in "crasher" "kill -SEGV $$")
            r @(wrap-env {"SEGEL_RESTART_BIN" crasher} crasher)]
        (check "crashes restart segel, and the third in a minute ends the session as it did"
               (and (= 139 (:exit r)) (= ["crasher first" "crasher crash" "crasher crash"] (starts))) (pr-str (:exit r) (starts)))
        (check "session.log says segel crashed and starts again" (str/includes? (session-log dir) "segel crashed: starting ") (session-log dir)))
      ;; A new build that fails before it is healthy: the old one comes back.
      (doseq [[what body] [["crashes" "kill -SEGV $$"] ["exits 1" "exit 1"]]]
        (fs/delete-if-exists (str dir "/starts.txt"))
        (let [old (stand-in "old" "if [ -z \"$SEGEL_RESTARTED\" ]; then sleep 1.3; exit 75; fi; exit 0")
              new (stand-in "new" body)
              r @(wrap-env {"SEGEL_RESTART_BIN" new "SEGEL_SESSION_HEALTH_S" "1"} old)]
          (check (str "a new segel that " what " at start: the old one runs again, the login stays")
                 (and (= 0 (:exit r)) (= ["old first" "new upgrade" "old crash"] (starts))) (pr-str (:exit r) (starts)))
          (check "session.log says it rolled back" (str/includes? (session-log dir) "rolling back to ") (session-log dir))))
      ;; The reviewer's case: the old segel restarts at once, the new one segfaults.
      (fs/delete-if-exists (str dir "/starts.txt"))
      (let [old (stand-in "old" "if [ -z \"$SEGEL_RESTARTED\" ]; then exit 75; fi; exit 0")
            new (stand-in "new" "kill -SEGV $$")
            r @(wrap-env {"SEGEL_RESTART_BIN" new} old)]
        (check "a segel that served segel restart counts as good: a crashing new one falls back to it"
               (and (= 0 (:exit r)) (= ["old first" "new upgrade" "old crash"] (starts))) (pr-str (:exit r) (starts))))
      ;; Ending the session never restarts segel.
      (let [w (wrap-env {} sleep-bin "30")
            child (wait-for #(first (children (.pid (:proc w)))) 5000)
            t0 (System/currentTimeMillis)]
        (p/sh "kill" "-TERM" (str (.pid (:proc w))))
        (let [r (deref w 5000 nil) log (session-log dir)]
          (check "SIGTERM to the wrapper ends segel at once" (and r (= 143 (:exit r)) (< (- (System/currentTimeMillis) t0) 3000))
                 (pr-str (select-keys r [:exit :err])))
          (check "session.log names SIGTERM" (str/includes? log "killed by SIGTERM") log)
          (when-not r (p/sh "kill" "-9" (str child)))))
      (finally (fs/delete-tree dir)))))

(defn kill-matching! [pattern]
  (let [pids #(remove str/blank? (str/split-lines (:out (p/sh "pgrep" "-f" pattern))))]
    (doseq [pid (pids)] (p/sh "kill" pid))
    (Thread/sleep 1000)
    (doseq [pid (pids)] (p/sh "kill" "-9" pid))))

(defn e2e [pkg]
  (let [pkg (or pkg (str/trim (:out (p/sh {:dir repo :err :inherit} (str (fs/expand-home "~/.config/guix/current/bin/guix"))
                                          "build" "-L" "modules" "-e" "(@ (engstrand packages segel) segel)"))))
        session (str pkg "/bin/segel-session")
        desktop (slurp (str pkg "/share/wayland-sessions/segel.desktop"))
        display (str "segel-session-" (System/currentTimeMillis))
        dir (str (fs/create-temp-dir {:prefix "segel-session-e2e-"}))
        profile (str "/tmp/" (fs/file-name dir) "-chrome")]
    (check "segel.desktop runs the wrapper" (str/includes? desktop (str "Exec=" session)) desktop)
    (try
      (let [td (:out (p/sh "test-display" "--name" display "--size" "1600x1000" "start"))
            outer (into {} (for [[_ k v] (re-seq #"export (\w+)=\"([^\"]*)\"" td)] [k v]))
            env (-> (into {} (System/getenv))
                    (dissoc "WAYLAND_DISPLAY" "DISPLAY" "SWAYSOCK")
                    (merge outer)
                    (assoc "RODER_SOCKET" (str dir "/roder.sock")
                           "SEGEL_LISTEN_SOCKET" (str dir "/segel.sock")
                           "SEGEL_SOCKET" (str dir "/segel.sock")
                           "DBUS_SESSION_BUS_ADDRESS" (str "unix:path=" dir "/bus")
                           "SEGEL_NO_AUTOSTART" "1" "SEGEL_LOG" "1"
                           ;; The abort below ends the session: no restart of the system's segel.
                           "SEGEL_SESSION_RESTARTS" "0"
                           "XDG_STATE_HOME" (str dir "/state")
                           "CHROME_UNIFIED_ARGS" (str "--user-data-dir=" profile " --no-first-run --no-default-browser-check")
                           ;; chrome-unified would restart the user's document portal when no
                           ;; flatpak app runs: a missing doc dir and no-op pkill and busctl
                           ;; make it start Chrome without the portal instead.
                           "CHROME_UNIFIED_DOC_DIR" (str dir "/no-doc")
                           "PATH" (str dir "/shim:" (System/getenv "PATH"))))
            _ (doseq [tool ["pkill" "busctl"]]
                (let [f (str dir "/shim/" tool)]
                  (fs/create-dirs (fs/parent f))
                  (spit f "#!/bin/sh\nexit 0\n")
                  (fs/set-posix-file-permissions f "rwxr-xr-x")))
            bus (p/process ["dbus-daemon" "--session" "--nofork" (str "--address=unix:path=" dir "/bus")]
                           {:env env :out :discard :err :discard})
            _ (wait-for #(fs/exists? (str dir "/bus")) 5000)
            w (p/process [session "--nested"] {:env env :dir dir :out :discard :err :discard})
            segel-log (str dir "/state/segel/segel.log")
            up? (wait-for #(and (fs/exists? segel-log) (str/includes? (slurp segel-log) "segel ready")) 15000)
            ctl (fn [expr] (:out (p/sh {:env env} (str pkg "/bin/segel") "ctl" expr)))]
        (try
          (check "segel starts under the wrapper" up? (session-log dir))
          (when up?
            (ctl "(segel.default/spawn! (str (System/getenv \"HOME\") \"/.local/bin/chrome-unified\"))")
            (let [mapped? (wait-for #(str/includes? (str (ctl "(mapv :class (segel.main/windows))")) "google-chrome") 30000)]
              (check "Chrome from the launcher maps in segel" mapped? (ctl "(mapv :class (segel.main/windows))"))
              (Thread/sleep 3000)
              (check "segel is still up after Chrome opened" (p/alive? w) (session-log dir))))
          (kill-matching! profile)
          (let [segel-pid (first (children (.pid (:proc w))))]
            (when segel-pid (p/sh "kill" "-ABRT" segel-pid))
            (let [r (deref w 30000 nil) log (session-log dir)]
              (check "an aborted segel: the wrapper exits 134" (= 134 (:exit r)) (pr-str (:exit r)))
              (check "session.log names SIGABRT" (str/includes? log "killed by SIGABRT, core dumped") log)
              (check "segel's core is kept" (core-kept? dir log) (pr-str (cores dir)))))
          (finally
            (when (p/alive? w) (p/destroy-tree w))
            (p/destroy bus))))
      (finally
        (kill-matching! profile)
        (p/sh "test-display" "--name" display "stop")
        (fs/delete-tree dir)
        (fs/delete-tree profile)))))

(let [[flag pkg] *command-line-args*]
  (if (= flag "--e2e") (e2e pkg) (unit))
  (println (if (zero? @failures) "all passed" (str @failures " failed")))
  (System/exit (if (zero? @failures) 0 1)))
