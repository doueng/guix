#!/usr/bin/env snabb
(require '[babashka.classpath :as classpath] '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.string :as str])

(def root (str (fs/parent (fs/parent (fs/parent (fs/parent (fs/real-path *file*)))))))
(classpath/add-classpath (str root "/desktop/lib"))
(require '[test-env :as te])
(def tmp (str (fs/create-temp-dir {:prefix "hsr-"})))
(def run-dir (str tmp "/run"))
(def home (str tmp "/home"))
(def conf (str tmp "/shepherd.conf"))
(fs/create-dirs run-dir)
(fs/set-posix-file-permissions run-dir "rwx------")
(fs/create-dirs (str home "/.guix-home"))
(spit conf "(use-modules (shepherd service))
(register-services
 (list (service '(napper) #:start (make-forkexec-constructor '(\"sleep\" \"600\")) #:stop (make-kill-destructor))))
(perform-service-action root-service 'daemonize)
(start-in-the-background '(napper))
")
(def first-login (str home "/.guix-home/on-first-login"))
(spit first-login (str "#!/usr/bin/env snabb
(require '[babashka.fs :as fs] '[babashka.process :as p])
(let [rt (System/getenv \"XDG_RUNTIME_DIR\") flag (str rt \"/on-first-login-executed\")]
  (when-not (fs/exists? flag)
    (spit flag \"\")
    (when-not (fs/exists? (str rt \"/shepherd/socket\"))
      (p/shell \"shepherd\" \"--silent\" \"--config\" " (pr-str conf) "))))
"))
(fs/set-posix-file-permissions first-login "rwx------")
;; Isolate XDG dirs so Shepherd logs stay out of the real $XDG_STATE_HOME/shepherd.
(def state-dir (str home "/.local/state"))
(def env {"XDG_RUNTIME_DIR" run-dir "HOME" home "XDG_STATE_HOME" state-dir
          "XDG_CONFIG_HOME" (str home "/.config") "XDG_DATA_HOME" (str home "/.local/share")
          "XDG_CACHE_HOME" (str home "/.cache")})

;; Output to a file: a Shepherd that daemonizes keeps the pipes it was given.
(defn sh [& args]
  (let [out (str tmp "/out.log")]
    (apply p/shell {:continue true :extra-env env :in "" :out :append :out-file (fs/file out) :err :append :err-file (fs/file out)} args)))
(defn herd [& args] (apply p/sh {:continue true :extra-env env} "herd" args))
(defn shepherd-pids []
  (set (keep #(let [pid (str (fs/file-name %))]
                (when (try (str/includes? (slurp (str % "/cmdline")) conf) (catch Exception _ false)) (parse-long pid)))
             (filter #(re-matches #"\d+" (str (fs/file-name %))) (fs/list-dir "/proc")))))
(defn napper-running? [] (str/includes? (:out (herd "status" "napper")) "running"))
(defn one-shepherd
  "The pids once a single Shepherd is left. One that is starting a service has
  forked a child, which shows the parent's command line until it execs."
  []
  (te/eventually #(let [pids (shepherd-pids)] (when (= 1 (count pids)) pids))))

(assert (not= (str (fs/home)) home))
(def results (atom []))
(defn check [name ok] (swap! results conj [name (boolean ok)]))
(try
  (sh first-login)
  (te/eventually napper-running?)
  (let [before (one-shepherd)]
    (check "the first login's Shepherd answers and runs its service" (and before (napper-running?)))
    (let [r (sh "snabb" (str root "/desktop/bin/home-shepherd-restart") "--detached" "--wait" "60")
          after (one-shepherd)]
      (check "the restart exits 0" (zero? (:exit r)))
      (check "the old Shepherd is gone and one new one answers" (and after (not-any? before after)))
      (check "the new Shepherd runs the service again" (te/eventually napper-running?))
      (check "the first-login flag is set again" (fs/exists? (str run-dir "/on-first-login-executed")))
      (check "its Shepherds log inside the sandbox" (fs/exists? (str state-dir "/shepherd/shepherd.log")))))
  (finally
    (herd "stop" "root")
    (te/eventually #(empty? (shepherd-pids)) 5000)
    (doseq [pid (shepherd-pids)] (p/sh {:continue true} "kill" (str pid)))
    (when (some (complement second) @results) (println (slurp (str tmp "/out.log"))))
    (fs/delete-tree tmp)))

(doseq [[n ok] @results] (println (if ok "ok  " "FAIL") n))
(System/exit (if (every? second @results) 0 1))
