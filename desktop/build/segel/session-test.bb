#!/usr/bin/env bb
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
;; state and keyway socket are temporary, Chrome gets its own profile, and only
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

(defn children [pid]
  (remove str/blank? (str/split-lines (:out (p/sh "pgrep" "-P" (str pid))))))

(defn wait-for [pred ms]
  (let [end (+ (System/currentTimeMillis) ms)]
    (loop [] (or (pred) (when (< (System/currentTimeMillis) end) (Thread/sleep 100) (recur))))))

(defn unit []
  (let [dir (str (fs/create-temp-dir {:prefix "segel-session-test-"}))
        wrap (fn [& args]
               (p/process (concat ["guile" "--no-auto-compile" script] args)
                          {:dir dir :extra-env {"XDG_STATE_HOME" (str dir "/state")}
                           :out :string :err :string}))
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
          (check "the core moves to the state directory" (and (= 1 (count (cores dir))) (not (fs/exists? (str dir "/core"))))
                 (pr-str (cores dir)))))
      (let [w (wrap sleep-bin "30")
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
                    (assoc "KEYWAY_SOCKET" (str dir "/keyway.sock")
                           "SEGEL_LISTEN_SOCKET" (str dir "/segel.sock")
                           "SEGEL_SOCKET" (str dir "/segel.sock")
                           "DBUS_SESSION_BUS_ADDRESS" (str "unix:path=" dir "/bus")
                           "SEGEL_NO_AUTOSTART" "1" "SEGEL_LOG" "1"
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
              (check "segel's core is kept" (= 1 (count (cores dir))) (pr-str (cores dir)))))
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
