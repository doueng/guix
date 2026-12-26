#!/usr/bin/env snabb
;; Promise: after a Home generation drops a service, make refresh leaves the
;; running Shepherd with the services that generation defines, and disturbs none.
;; Each case is a random old and new set of services in a real Shepherd, moved
;; from old to new the way Guix Home's activation does it: herd load root.
(require '[babashka.classpath :as classpath] '[babashka.fs :as fs] '[babashka.process :as p]
         '[clojure.string :as str]
         '[clojure.test.check :as tc] '[clojure.test.check.generators :as gen]
         '[clojure.test.check.properties :as prop])

(def root (str (fs/parent (fs/parent (fs/parent (fs/parent (fs/real-path *file*)))))))
(classpath/add-classpath (str root "/desktop/lib"))
(require '[test-env :as te])

(def names ["s0" "s1" "s2" "s3" "s4" "s5"])

(def gen-service
  (gen/hash-map :fate (gen/frequency [[4 (gen/return :retired)] [3 (gen/return :kept)] [1 (gen/return :transient)]])
                :start? (gen/frequency [[3 (gen/return true)] [1 (gen/return false)]])
                :alias? gen/boolean
                :quoted? gen/boolean
                :needs (gen/frequency [[1 (gen/return nil)] [1 (gen/choose 0 4)]])))

(defn acyclic
  "Each service may need an earlier one only, never a transient or a crashing one."
  [services]
  (vec (map-indexed
        (fn [i {:keys [needs] :as s}]
          (assoc s :name (names i)
                 :needs (when (and needs (< needs i) (not (:crash? (services needs)))
                                   (not= :transient (:fate (services needs))))
                          (names needs))))
        services)))

(def gen-case (gen/fmap acyclic (gen/vector gen-service 3 6)))

;; The first is retired and gone from disk, so it crashed until Shepherd
;; disabled it. The next two: one healthy, one a kept service still needs.
(def pinned
  (acyclic [{:fate :retired :start? true :crash? true}
            {:fate :retired :start? true}
            {:fate :retired :start? true}
            {:fate :kept :start? true :needs 2}
            {:fate :kept :start? true :alias? true}
            {:fate :transient :start? true}]))

(defn provisions [{:keys [name alias?]}] (cond-> [name] alias? (conj (str name "-alias"))))

;; A provision that is not (quote (...)) stands for the services, such as
;; log-rotation, whose file leaves it to a default.
(defn service-form [{:keys [needs fate crash? quoted?] :as s}]
  (format "(apply service %s #:requirement (quote (%s)) #:transient? %s #:respawn? %s #:start (make-forkexec-constructor (list %s)) #:stop (make-kill-destructor) (quote ()))"
          (if quoted?
            (str "(quote (" (str/join " " (provisions s)) "))")
            (str "(list " (str/join " " (map #(str "'" %) (provisions s))) ")"))
          (or needs "") (if (= fate :transient) "#t" "#f") (if crash? "#t" "#f")
          (if crash? "\"/nonexistent/clipboard-history\" \"watch\"" "\"sleep\" \"1000\"")))

(defn write-home!
  "A Home generation in DIR that defines SERVICES, laid out as Guix writes it."
  [dir services]
  (fs/create-dirs dir)
  (let [files (vec (for [s services :let [f (str dir "/x-shepherd-" (str/join "-" (provisions s)) ".scm")]] (do (spit f (service-form s)) f)))
        conf (str dir "/x-shepherd.conf")]
    (spit conf (str "(use-modules (shepherd service))\n(register-services (map load (quote (" (str/join " " (map pr-str files)) "))))\n"))
    (spit (str dir "/on-first-login") (format "(system* \"/x-shepherd-1.0.9/bin/shepherd\" \"--silent\" \"--config\" \"%s\")" conf))
    conf))

(defn retained
  "The retired services that a running service which stays still needs, directly or not."
  [services running]
  (let [by-name (into {} (map (juxt :name identity) services))]
    (set (for [s services :when (and (not= :retired (:fate s)) (running (:name s)))
               n (rest (take-while some? (iterate #(:needs (by-name %)) (:name s))))
               :when (= :retired (:fate (by-name n)))]
           n))))

(def reached (atom #{}))

(defn run-case [services]
  (let [te (te/scratch! "retired")
        home (str (:root te) "/home")
        env (merge (te/isolate (into {} (System/getenv)) te)
                   {"HOME" home "XDG_STATE_HOME" (str home "/.local/state") "XDG_DATA_HOME" (str home "/.local/share")
                    "XDG_CACHE_HOME" (str home "/.cache") "XDG_CONFIG_HOME" (str home "/.config")})
        herd (fn [& args] (apply p/sh {:continue true :env env} "herd" args))
        listed #(set (map second (re-seq #"(?m)^ \S (\S+)" (:out (herd "status")))))
        running #(set (map second (re-seq #"(?m)^ \+ (\S+)" (:out (herd "status")))))
        pid #(some->> (:out (herd "status" % "-n" "0")) (re-find #"Main PID: (\d+)") second)
        old (write-home! (str (:root te) "/old") services)
        kept (filterv #(= :kept (:fate %)) services)
        new (write-home! (str (:root te) "/new")
                         (conj (mapv #(update % :needs (set (map :name kept))) kept) {:name "added" :fate :kept}))]
    (fs/create-dirs home)
    (fs/create-dirs (str (:runtime te) "/shepherd"))
    (fs/set-posix-file-permissions (str (:runtime te) "/shepherd") "rwx------")
    (fs/create-sym-link (str home "/.guix-home") (str (:root te) "/new"))
    (let [shepherd (p/process {:env env :out (str (:root te) "/out") :err (str (:root te) "/err")}
                              "shepherd" "-I" "-c" old "-l" (str (:root te) "/log"))]
      (try
        (te/eventually #(contains? (listed) "root"))
        (doseq [{:keys [name start? crash? fate]} services :when (or start? (= fate :transient))]
          (herd "start" name)
          (when crash? (te/eventually #(str/includes? (:out (herd "status" name)) "It is disabled"))))
        (herd "load" "root" new)
        (let [up (running)
              held (retained services up)
              retired (set (map :name (filter #(= :retired (:fate %)) services)))
              stays (set (map :name (remove #(= :retired (:fate %)) services)))
              stays-up (filter up stays)
              transient-up (set (map :name (filter #(= :transient (:fate %)) services)))
              pids (into {} (map (juxt identity pid)) stays-up)
              r (p/sh {:continue true :env env :dir root} "snabb" (str root "/desktop/bin/stale") "refresh" "home:")
              after (listed)
              want (into #{"root" "added"} (concat stays held))
              ok? (and (zero? (:exit r)) (= want after) (= pids (into {} (map (juxt identity pid)) stays-up)))]
          (swap! reached into (remove nil? [(when (seq held) :needed-by-kept)
                                            (when (some up (remove held retired)) :running-retired)
                                            (when (some (complement up) retired) :stopped-retired)
                                            (when (seq transient-up) :transient)]))
          (when-not ok?
            (println "case" (pr-str services))
            (println "  want" (sort want) "\n  got " (sort after) "\n  pids" pids "exit" (:exit r))
            (println (str/join "\n" (filter #(str/starts-with? % "refresh:") (str/split-lines (:out r))))))
          ok?)
        (finally
          (te/stop! shepherd)
          (te/cleanup! te))))))

(let [seed (or (some-> (System/getenv "PROP_SEED") parse-long) 1004)
      n (or (some-> (first *command-line-args*) parse-long) 3)
      pinned-ok? (run-case pinned)
      r (when pinned-ok? (tc/quick-check n (prop/for-all [c gen-case] (run-case c)) :seed seed :max-size 20))
      missed (remove @reached [:needed-by-kept :running-retired :stopped-retired :transient])]
  (println (if pinned-ok? "ok  " "FAIL") "a retired service that crashed, a healthy one and one still needed: refresh leaves what the new Home defines")
  (when r
    (println (if (:pass? r) "ok  " "FAIL") (:num-tests r) "random Home changes, seed" seed)
    (when-not (:pass? r) (println "shrunk to" (pr-str (get-in r [:shrunk :smallest])))))
  (when (and pinned-ok? (seq missed)) (println "FAIL never reached" missed))
  (System/exit (if (and pinned-ok? (:pass? r) (empty? missed)) 0 1)))
