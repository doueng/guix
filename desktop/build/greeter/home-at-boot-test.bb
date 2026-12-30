#!/usr/bin/env snabb
;; Runs home-at-boot.scm against a scratch root and home with a real Shepherd.
(require '[babashka.classpath :as classpath] '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.string :as str])

(def repo (str (fs/parent (fs/parent (fs/parent (fs/parent (fs/real-path *file*)))))))
(classpath/add-classpath (str repo "/desktop/lib"))
(require '[test-env :as te])

(def launcher (str repo "/desktop/build/greeter/home-at-boot.scm"))
(def guile (or (some-> (fs/which "guile") str) "/run/current-system/profile/bin/guile"))
(def bash (str (fs/which "bash")))
(def uid (str/trim (:out (p/sh "id" "-u"))))
(def failures (atom 0))

(defn check! [ok? what & [detail]]
  (println (str (if ok? "  ok   " "  FAIL ") what (when (and detail (not ok?)) (str " - " detail))))
  (when-not ok? (swap! failures inc)))

(defn put [f s] (fs/create-dirs (fs/parent f)) (spit f s) f)

(defn machine []
  (let [dir (str (fs/create-temp-dir {:prefix "home-at-boot-"}))
        home (str dir "/home")]
    (put (str dir "/etc/environment") "ALSA_CONFIG_UCM2=/ucm2\n")
    (put (str dir "/etc/profile") (str "export PATH='" (System/getenv "PATH") "' PROFILE_READ=1\n"))
    (put (str home "/.bashrc") "export BASHRC_READ=1\n")
    (put (str home "/.guix-home/setup-environment") "export XDG_STATE_HOME=\"$HOME/state\" HOME_ENV_SEEN=\"$HOME_ENVIRONMENT\"\n")
    (put (str dir "/shepherd.conf") "(perform-service-action root-service 'daemonize)\n")
    {:dir dir :home home :run (str (fs/path dir "run" "user" uid))}))

(defn first-login!
  "on-first-login as Guix Home writes it: an exclusive flag, then a Shepherd."
  [{:keys [dir home]} shepherd]
  (let [f (str home "/.guix-home/on-first-login")]
    (put (str f ".new") (str "#!" bash "\necho x >> " dir "/runs\nenv > " dir "/env\n"
                            "(set -C; : > \"$XDG_RUNTIME_DIR/on-first-login-executed\") 2>/dev/null || exit 0\n"
                            "[ -S \"$XDG_RUNTIME_DIR/shepherd/socket\" ] || " shepherd "\n"))
    (fs/set-posix-file-permissions (str f ".new") "rwx------")
    (fs/move (str f ".new") f)))

(defn runtime-dir! [{:keys [run]}]
  (fs/create-dirs run)
  (fs/set-posix-file-permissions run "rwx------"))

(defn boot!
  "Start the launcher with only what the Shepherd service gives it. Output goes
  to a file: the daemonized Shepherd keeps the descriptors it was given."
  [{:keys [dir home]} timeout]
  (let [out (fs/file (str dir "/log"))]
    (p/process [guile "--no-auto-compile" launcher "--root" dir "--timeout" (str timeout)]
               {:env {"HOME" home "USER" "engstrand" "LOGNAME" "engstrand"
                      "PATH" (str (fs/parent bash))}
                :in "" :out :append :out-file out :err :append :err-file out})))

(defn log [{:keys [dir]}] (let [f (str dir "/log")] (if (fs/exists? f) (slurp f) "")))
(defn runs [{:keys [dir]}] (let [f (str dir "/runs")] (if (fs/exists? f) (count (str/split-lines (slurp f))) 0)))
(defn herd [{:keys [run]} & args] (apply p/sh {:continue true} "herd" "-s" (str run "/shepherd/socket") args))
(defn shepherds [{:keys [dir]}]
  (set (filter #(try (let [c (slurp (str "/proc/" % "/cmdline"))]
                       (and (str/includes? c (str dir "/shepherd.conf")) (str/includes? c "shepherd")))
                     (catch Exception _ false))
               (filter #(re-matches #"\d+" %) (map #(str (fs/file-name %)) (fs/list-dir "/proc"))))))

(defn with-machine [f]
  (let [m (machine)]
    (try (f m)
         (finally
           (herd m "stop" "root")
           (te/eventually #(empty? (shepherds m)) 5000)
           (doseq [pid (shepherds m)] (p/sh {:continue true} "kill" pid))
           (fs/delete-tree (:dir m))))))

(with-machine
 (fn [m]
   (let [real (str "shepherd --silent --config " (:dir m) "/shepherd.conf")
         booting (boot! m 30)]
     (check! (te/eventually #(str/includes? (log m) "waiting for")) "it says what it waits for" (log m))
     (runtime-dir! m)
     (first-login! m real)
     (check! (zero? (:exit @booting)) "a runtime dir and home that appear late are waited for" (log m))
     (check! (zero? (:exit (herd m "status"))) "and the Home Shepherd answers" (log m))
     (let [env (into {} (map #(str/split % #"=" 2)) (str/split-lines (slurp (str (:dir m) "/env"))))
           before (te/eventually #(let [s (shepherds m)] (when (= 1 (count s)) s)))]
       (check! (= {"HOME" (:home m) "USER" "engstrand" "LOGNAME" "engstrand"
                   "XDG_RUNTIME_DIR" (:run m) "DBUS_SESSION_BUS_ADDRESS" (str "unix:path=" (:run m) "/bus")
                   "ALSA_CONFIG_UCM2" "/ucm2" "PROFILE_READ" "1" "HOME_ENV_SEEN" (str (:home m) "/.guix-home")}
                  (select-keys env ["HOME" "USER" "LOGNAME" "XDG_RUNTIME_DIR" "DBUS_SESSION_BUS_ADDRESS"
                                    "ALSA_CONFIG_UCM2" "PROFILE_READ" "HOME_ENV_SEEN" "BASHRC_READ"]))
               "with a login's environment and no .bashrc" (pr-str env))
       (check! (some? before) "there is one Shepherd")
       (check! (zero? (:exit @(boot! m 30))) "a second start (make switch) succeeds" (log m))
       (check! (= 1 (runs m)) "without running on-first-login again")
       (p/sh {:extra-env {"XDG_RUNTIME_DIR" (:run m) "HOME" (:home m)}} (str (:home m) "/.guix-home/on-first-login"))
       (check! (= before (shepherds m)) "and the graphical login after it adds no second Shepherd")))))

(with-machine
 (fn [m]
   (first-login! m "false")
   (check! (= 1 (:exit @(boot! m 1))) "no runtime dir: fails after the timeout")
   (check! (str/includes? (log m) (str "no " (:run m))) "and names it" (log m))
   (check! (zero? (runs m)) "without running on-first-login")
   (check! (not (fs/exists? (:run m))) "or making the directory itself")))

(with-machine
 (fn [m]
   (runtime-dir! m)
   (first-login! m "false")
   (check! (= 1 (:exit @(boot! m 1))) "a Home Shepherd that does not start is a failure" (log m))))

(println (if (zero? @failures) "home-at-boot: all passed" (str "home-at-boot: " @failures " failed")))
(System/exit (if (zero? @failures) 0 1))
