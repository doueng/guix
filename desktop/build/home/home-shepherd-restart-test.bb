#!/usr/bin/env snabb
;; desktop/bin/home-shepherd-restart on a throwaway Home Shepherd (T465): its
;; own runtime directory and HOME, an on-first-login that does what Guix Home's
;; does (claim the flag, start Shepherd unless its socket exists), and one
;; service. The restart must leave a new Shepherd answering, running that
;; service, and the old one gone. Kills only the Shepherds it started, by pid.
(require '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.string :as str])

(def root (str (fs/parent (fs/parent (fs/parent (fs/parent (fs/real-path *file*)))))))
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
;; Every XDG directory too: Shepherd logs to $XDG_STATE_HOME/shepherd, and the
;; person's real log is what obs reads for crashes (T475: a run here wrote its
;; Shepherds' lines, and a sandboxed Home's 28 exits, into it).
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
(defn wait-for [f ms] (loop [n (quot ms 100)] (cond (f) true (zero? n) false :else (do (Thread/sleep 100) (recur (dec n))))))

(assert (not= (str (fs/home)) home))
(def results (atom []))
(defn check [name ok] (swap! results conj [name (boolean ok)]))
(try
  (sh first-login)
  (wait-for napper-running? 10000)
  (let [before (shepherd-pids)]
    (check "the first login's Shepherd answers and runs its service" (and (= 1 (count before)) (napper-running?)))
    (let [r (sh "snabb" (str root "/desktop/bin/home-shepherd-restart") "--detached" "--wait" "30")
          after (shepherd-pids)]
      (check "the restart exits 0" (zero? (:exit r)))
      (check "the old Shepherd is gone and one new one answers" (and (= 1 (count after)) (empty? (filter before after))))
      (check "the new Shepherd runs the service again" (wait-for napper-running? 10000))
      (check "the first-login flag is set again" (fs/exists? (str run-dir "/on-first-login-executed")))
      (check "its Shepherds log inside the sandbox" (fs/exists? (str state-dir "/shepherd/shepherd.log")))))
  (finally
    (herd "stop" "root")
    (Thread/sleep 300)
    (doseq [pid (shepherd-pids)] (p/sh {:continue true} "kill" (str pid)))
    (when (some (complement second) @results) (println (slurp (str tmp "/out.log"))))
    (fs/delete-tree tmp)))

(doseq [[n ok] @results] (println (if ok "ok  " "FAIL") n))
(System/exit (if (every? second @results) 0 1))
