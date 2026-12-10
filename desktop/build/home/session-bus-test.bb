#!/usr/bin/env snabb
;; desktop/build/home/session-bus.scm against real dbus-daemons on a temp
;; socket, as at a quick re-login (T311): the previous login's bus still runs
;; when the new login's starts, and the old Shepherd stops it afterwards.
;;
;;   bb desktop/build/home/session-bus-test.bb [HOME]
;;
;; TODO(T315): elogind linger (Guix bug 76998, PR 12720) makes this
;; unnecessary; see docs/shepherd-multi-login.html, then remove with
;; session-bus.scm and its checks.edn commands.
;;
;; With HOME, a built Home such as ~/.guix-home or make build NAME=home's
;; output, its own dbus service also starts in a throwaway Shepherd while a
;; previous login's bus holds the socket.
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.string :as str])

(def root (str (fs/canonicalize (fs/path (fs/parent *file*) "../../.."))))
(def clear-scm (str root "/desktop/build/home/session-bus.scm"))
(def dir (str (fs/create-temp-dir {:prefix "session-bus-test-"})))
(def socket (str dir "/bus"))
(def other (str dir "/other-bus"))
(def failures (atom 0))
(def started (atom []))

(defn check [name ok & [detail]]
  (when-not ok (swap! failures inc))
  (println (str (if ok "PASS " "FAIL ") name (when detail (str " - " detail))))
  ok)

(defn daemon! [path]
  (let [proc (p/process ["dbus-daemon" "--nofork" "--session" (str "--address=unix:path=" path)]
                        {:out :discard :err :discard})]
    (swap! started conj proc)
    (loop [n 40]
      (when (and (pos? n) (not (fs/exists? path)))
        (Thread/sleep 50)
        (recur (dec n))))
    proc))

(defn pid [proc] (.pid (:proc proc)))
(defn alive? [proc] (.isAlive (:proc proc)))
(defn reachable? [path] (zero? (:exit (p/sh "busctl" (str "--address=unix:path=" path) "status"))))

(defn clear!
  "Run session-bus.scm on SOCKET in Guile, as the dbus service's start does,
  and return the pids it killed."
  [path]
  (let [{:keys [exit out err]}
        (p/sh "guile" "--no-auto-compile" "-c"
              (format "(write ((primitive-load %s) %s))" (pr-str clear-scm) (pr-str path)))]
    (when-not (zero? exit) (throw (ex-info (str "guile failed: " err) {})))
    (read-string (str/replace out "#" ""))))

(defn shepherd-case!
  "Start HOME's dbus service in a throwaway Shepherd whose XDG_RUNTIME_DIR
  holds a previous login's bus."
  [home]
  (let [run (str (fs/create-temp-dir {:prefix "session-bus-shepherd-"}))
        _ (fs/set-posix-file-permissions run "rwx------")
        path (str run "/bus")
        first-login (slurp (str home "/on-first-login"))
        shepherd (re-find #"/gnu/store/[^\s\"]+/bin/shepherd" first-login)
        conf (re-find #"/gnu/store/[^\s\"]+-shepherd\.conf" first-login)
        svc (re-find #"/gnu/store/[^\s\"']+-shepherd-dbus\.scm" (slurp conf))
        old (daemon! path)
        _ (spit (str run "/conf.scm")
                (format "(register-services (list (primitive-load %s)))\n(start-in-the-background '(dbus))\n" (pr-str svc)))
        shep (p/process [shepherd "--socket" (str run "/herd") "--config" (str run "/conf.scm")
                         "--logfile" (str run "/shepherd.log")]
                        {:extra-env {"XDG_RUNTIME_DIR" run "XDG_STATE_HOME" run} :out :discard :err :discard})]
    (try
      (let [up (loop [n 60]
                 (cond (str/includes? (str (:out (p/sh "pgrep" "-a" "-f" path))) "/gnu/store/") true
                       (pos? n) (do (Thread/sleep 100) (recur (dec n)))
                       :else false))]
        (check (str "Home's dbus service starts (" svc ")") up)
        (check "Home's dbus service kills the previous login's bus first" (not (alive? old)))
        (p/sh "kill" "-TERM" (str (pid old)))
        (Thread/sleep 300)
        (check "Home's bus stays reachable after the old login's late stop" (reachable? path)))
      (finally
        (.destroy (:proc shep))
        (deref shep 5000 nil)
        (fs/delete-tree run)))))

(try
  (when-let [home (first *command-line-args*)]
    (shepherd-case! (str (fs/canonicalize home))))
  (let [old (daemon! socket)
        bystander (daemon! other)]
    (check "the previous login's bus is up" (reachable? socket))
    (let [killed (clear! socket)]
      (check "clearing kills the previous login's bus on the socket" (= [(pid old)] killed) (pr-str killed))
      (Thread/sleep 200)
      (check "it is gone" (not (alive? old)))
      (check "a bus on another socket is left alone" (and (alive? bystander) (reachable? other))))
    (let [new (daemon! socket)]
      (check "the new login's bus binds over the leftover socket file" (reachable? socket))
      ;; The old Shepherd's late stop of its dbus service: SIGTERM to a pid
      ;; that is already dead deletes nothing.
      (p/sh "kill" "-TERM" (str (pid old)))
      (Thread/sleep 300)
      (check "the old login's late stop leaves the new bus reachable"
             (and (alive? new) (fs/exists? socket) (reachable? socket)))))
  (finally
    (doseq [proc @started] (.destroy (:proc proc)))
    (fs/delete-tree dir)))

(println (if (zero? @failures) "session-bus-test: all passed" (str "session-bus-test: " @failures " failed")))
(System/exit (if (zero? @failures) 0 1))
