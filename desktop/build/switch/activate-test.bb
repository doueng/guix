#!/usr/bin/env snabb
;; The activation's Shepherd step against throwaway shepherds, with real processes of an old and
;; a new store item standing in for the system's services.
;; Usage: activate-test.bb [SEED [CASES]]
(require '[babashka.classpath :as classpath] '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.edn :as edn]
         '[clojure.string :as str])

(def here (str (fs/parent (fs/real-path *file*))))
(def repo (str (fs/normalize (fs/path here ".." ".." ".."))))
(classpath/add-classpath (str repo "/desktop/lib"))
(require '[test-env :as te] '[stale.collect :as collect])
(def guix (or (System/getenv "GUIX") (str (fs/home) "/.config/guix/current/bin/guix")))

(def order ["j313-schedd" "root-helper" "biogate" "cap-execd" "bio-ssh-agent"])

(defn random-case
  "What each service is before the switch and does after it, whether the old
  segel runs and whether bio-ssh-agent has its key."
  [^java.util.Random r]
  (let [pick #(nth % (.nextInt r (count %)))]
    {:services (into (array-map)
                     (for [n order] [n {:before (pick (if (= n "bio-ssh-agent") [:old :stopped] [:old :old :current :stopped]))
                                        :mode (pick [:ok :ok :ok :broken])}]))
     :old-segel? (.nextBoolean r)
     :key? (.nextBoolean r)}))

;; Every outcome the oracle tells apart, whatever the seed draws.
(def pinned
  {:services (array-map "j313-schedd" {:before :old :mode :broken} "root-helper" {:before :current :mode :ok}
                        "biogate" {:before :old :mode :ok} "cap-execd" {:before :old :mode :ok}
                        "bio-ssh-agent" {:before :stopped :mode :ok})
   :old-segel? true :key? true})

(defn due? [{:keys [key?]} name {:keys [before]}]
  (case before :old true :current false :stopped (and key? (= name "bio-ssh-agent"))))

(defn run-case [{:keys [services old-segel? key?] :as c}]
  (let [dir (str (fs/create-temp-dir {:prefix "activate-test-"}))
        sock (str dir "/socket")
        root (str dir "/root")
        state-file (str dir "/restarts.edn")
        herd (fn [& args] (:out (apply p/shell {:out :string :err :string :continue true} "herd" "-s" sock args)))
        status #(into {} (for [[_ mark name] (re-seq #"(?m)^ ([+-]) (\S+)" (herd "status"))] [name (= "+" mark)]))
        pid #(some->> (herd "status" % "-n" "0") (re-find #"Main PID: (\d+)") second parse-long)
        pids #(into {} (for [n order] [n (pid n)]))
        started #(let [s (slurp (java.io.FileReader. (str "/proc/" % "/stat")))]
                   (parse-long (nth (str/split (subs s (+ 2 (str/last-index-of s ")"))) #" ") 19)))
        restarts #(try (edn/read-string (slurp state-file)) (catch Exception _ nil))
        [program new old] (str/split-lines
                           (:out (p/shell {:dir repo :out :string
                                           :extra-env {"RESTART_CASE" (str/join " " (for [[n {:keys [mode]}] services] (str n "=" (name mode))))}}
                                          guix "repl" "-L" "modules" "--" "desktop/build/switch/activate-test.scm")))
        segel (str root "/proc/77")]
    (spit (str dir "/init.scm")
          (str "(use-modules (shepherd service) (shepherd service transient))
(define (simple name . req) (service (list name) #:requirement req #:start (const #t) #:stop (const #f)))
(define (daemon name item)
  (service (list name) #:start (make-forkexec-constructor (list (string-append item \"/bin/sleep\") \"1000\"))
           #:stop (make-kill-destructor)))
(register-services (list (transient-service) (simple 'a) (simple 'b 'a) (simple 'c) (simple 'old)"
               (str/join (for [[n {:keys [before]}] services] (format "\n (daemon '%s \"%s\")" n (if (= before :current) new old))))
               "))\n(for-each start-service (map lookup-service '(transient a b old "
               (str/join " " (for [[n {:keys [before]}] services :when (not= before :stopped)] n)) ")))"))
    (fs/create-dirs segel)
    (fs/create-sym-link (str segel "/exe") (if old-segel? "/gnu/store/old-segel/bin/segel" "/gnu/store/x/bin/not-it"))
    (spit (str segel "/cmdline") "/run/current-system/profile/bin/segel\u0000")
    (when key? (fs/create-dirs (str root "/var/lib/bio-ssh-agent")) (spit (str root "/var/lib/bio-ssh-agent/key") ""))
    (let [shepherd (p/process {:out (str dir "/out") :err (str dir "/err")}
                              "shepherd" "-I" "-s" sock "-c" (str dir "/init.scm") "-l" (str dir "/log"))
          due (set (for [[n s] services :when (due? c n s)] n))
          waits? (and old-segel? (contains? due "biogate"))
          held (set (when waits? (filter due (drop-while #(not= "biogate" %) order))))]
      (try
        (let [before (te/eventually #(let [s (status)] (when (s "old") s)))
              pids-before (pids)
              ;; The sh between them is the activation, whose exit the restarts wait for.
              run (p/shell {:continue true :out :string :err :string
                            :extra-env {"SHEPHERD_SOCKET" sock "SWITCH_RESTARTS_FILE" state-file "SWITCH_RESTARTS_ROOT" root}}
                           "sh" "-c" (str program "; exit $?"))
              after (status)
              planned (restarts)
              waiting (when waits? (te/eventually #(when (= :waiting (:state (restarts))) (restarts)) 60000))
              pids-waiting (when waits? (pids))
              _ (fs/delete-tree (str root "/proc/77"))
              done (te/eventually #(when (= :done (:state (restarts))) (restarts)) 90000)
              pids-after (pids)
              ok-name? (fn [n] (= :ok (get-in services [n :mode])))]
          {:info {:case c :before before :after after :planned planned :waiting waiting :done done
                  :pids [pids-before pids-waiting pids-after] :err (:err run)}
           :checks
           [["the program exits 0" (zero? (:exit run))]
            ["a stays running, d starts, e is loaded but stopped"
             (and (after "a") (after "d") (false? (after "e")))]
            ["services gone from the target are unloaded (old, c, and b, though it needs the kept a)"
             (not-any? after ["b" "c" "old"])]
            ["root is never unloaded" (contains? after "root")]
            ["it plans just the services on an old build, and bio-ssh-agent stopped with its key made"
             (= due (set (keys (:services planned))))]
            ["with an old segel, biogate and what follows it wait on their old processes; what precedes it is done"
             (or (not waits?)
                 (and (= held (set (keep (fn [[n r]] (when (nil? r) n)) (:services waiting))))
                      (every? #(= (pids-before %) (pids-waiting %)) held)))]
            ["each due service then runs the new build in a new process, or its state says why not"
             (every? #(if (ok-name? %)
                        (and (= "ok" (get-in done [:services %])) (pids-after %) (not= (pids-before %) (pids-after %)))
                        (not (contains? #{nil "ok"} (get-in done [:services %]))))
                     due)]
            ["no other service is touched"
             (every? #(= (pids-before %) (pids-after %)) (remove due order))]
            ["they restart in order, so cap-execd and bio-ssh-agent start after the biogate whose key they read"
             (let [starts (keep #(when (and (due %) (ok-name? %)) (some-> (pids-after %) started)) order)]
               (or (empty? starts) (apply <= starts)))]]})
        (finally
          (te/stop! shepherd)
          (fs/delete-tree dir))))))

(let [seed (or (some-> (first *command-line-args*) parse-long) 887)
      n (or (some-> (second *command-line-args*) parse-long) 2)
      r (java.util.Random. seed)
      results (doall (for [c (cons pinned (repeatedly n #(random-case r)))]
                       (let [{:keys [checks info]} (run-case c)
                             bad (remove second checks)]
                         (doseq [[label ok] checks :when (or (not ok) (= c pinned))] (println (if ok "ok  " "FAIL") label))
                         (when (seq bad) (println "seed" seed (pr-str info)))
                         (empty? bad))))
      listed (collect/switch-restarted repo)]
  (println (count (filter true? results)) "of" (count results) "cases hold")
  (println (if (= (set order) listed) "ok  " "FAIL") "make status reads the same services from activate.scm")
  (when-not (and (every? true? results) (= (set order) listed)) (System/exit 1)))
