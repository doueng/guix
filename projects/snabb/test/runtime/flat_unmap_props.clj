(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.edn :as edn]
         '[clojure.string :as str]
         '[clojure.test.check :as tc]
         '[clojure.test.check.generators :as gen]
         '[clojure.test.check.properties :as prop])

;; Promise: a value read by snabb.flat, and every view of it, reads the same
;; after snabb.flat/unmap! as before it, and the memory still goes back.
;; Commands run in a child process, because the failure to catch is a SIGSEGV.
;; Replay a failure: snabb flat_unmap_props.clj <snabb> <seed>. Soak: add <trials>.

(def child-file (str (fs/parent *file*) "/flat_unmap_child.clj"))

(def gen-leaf
  (gen/one-of [(gen/return nil) gen/boolean gen/large-integer
               (gen/elements [0.5 -2.5 :a :ns/b 'sym 'ns/s \c 100000000000000000000N 1/3])
               (gen/fmap #(str/join (repeat % "é")) (gen/frequency [[30 (gen/elements [0 1 7 8 40])] [1 (gen/return 5000)]]))]))

(defn gen-coll
  "Widths sit on both sides of the array-map, hash-map and vector-tail limits."
  [inner]
  (gen/bind (gen/elements [0 1 2 8 9 17 32 33 70])
            (fn [n]
              (gen/one-of [(gen/vector inner n)
                           (gen/fmap #(apply list %) (gen/vector inner n))
                           (gen/fmap #(into {} (map-indexed (fn [i x] [(if (odd? i) i (str "k" i)) x]) %)) (gen/vector inner n))
                           (gen/fmap #(with-meta % {:line n}) (gen/vector inner n))
                           (gen/fmap set (gen/vector gen-leaf n))]))))

(def gen-value
  (gen/frequency [[1 gen-leaf]
                  [3 (gen-coll gen-leaf)]
                  [2 (gen-coll (gen/frequency [[8 gen-leaf] [1 (gen-coll gen-leaf)]]))]]))

(def gen-slot (gen/elements [0 1 2 3]))

(def command-gens
  {:open (gen/tuple (gen/return :open) gen-slot (gen/elements [:file :memfd :framed]) gen-value)
   :view (gen/tuple (gen/return :view) gen-slot (gen/elements [:child :seq :rest :subvec :grow :subs]) gen/nat gen-slot)
   :drop (gen/tuple (gen/return :drop) gen-slot)
   :unmap (gen/tuple (gen/return :unmap) gen-slot)
   :churn (gen/tuple (gen/return :churn) (gen/elements [0 1 6]))})

(def gen-soup
  "Each case draws its own weights, zero included, so some never drop a value
  and others unmap nearly everything they open."
  (gen/bind (gen/tuple (gen/elements [1 3]) (gen/elements [0 1 4]) (gen/elements [0 1 3]) (gen/elements [1 3]) (gen/elements [1 2]))
            (fn [weights]
              (gen/bind (gen/elements [3 12 30])
                        (fn [n]
                          (gen/vector (gen/frequency (mapv (fn [w k] [w (command-gens k)]) weights [:open :view :drop :unmap :churn]))
                                      n (* 2 n)))))))

(def gen-lifetime
  "The states the promise is about, in few steps: a region unmapped through a
  view of it and again through its root while both are held, beside regions
  that nothing holds any more. Random commands reach them too rarely. Four such
  regions, because the runtime was seen to keep the last two it unmapped."
  (gen/let [[s t u _] (gen/shuffle [0 1 2 3])
            open-s (gen/tuple (gen/return :open) (gen/return s) (gen/elements [:file :memfd :framed]) (gen-coll (gen-coll gen-leaf)))
            open-u (gen/tuple (gen/return :open) (gen/return u) (gen/elements [:file :memfd]) gen-value)
            i gen/nat
            churn (gen/elements [6 12])]
    (-> [open-s [:view s :child i t] [:unmap t] [:unmap s]]
        (into cat (repeat 4 [open-u [:unmap u]]))
        (conj [:drop u] [:churn churn]))))

(def gen-commands
  (gen/frequency [[1 gen-soup]
                  [1 gen-lifetime]
                  [1 (gen/fmap (fn [[a b]] (into a b)) (gen/tuple gen-lifetime gen-soup))]]))

(def reached (atom {}))

(defn run-case [snabb cmds]
  (let [dir (str (fs/create-temp-dir {:prefix "snabb-flat-unmap"}))]
    (try
      (spit (str dir "/commands.edn") (binding [*print-meta* true] (pr-str cmds)))
      (let [{:keys [exit out err]} (p/sh {:extra-env {"FBB_GC_BUDGET_KB" "64"}} snabb child-file "commands" dir (str dir "/commands.edn"))]
        (if (and (zero? exit) (str/starts-with? out "OK "))
          (do (doseq [k (edn/read-string (subs out 3))] (swap! reached update k (fnil inc 0)))
              nil)
          {:exit exit :out out :err err}))
      (finally (fs/delete-tree dir)))))

(def labels #{:held-across-unmap :view-across-unmap :unmap-twice :unmap-through-view :released :released-beside-held})

(defn check-commands [snabb seed trials]
  (let [last-bad (atom nil)
        r (tc/quick-check trials
                          (prop/for-all [cmds gen-commands]
                            (if-let [bad (run-case snabb cmds)] (do (reset! last-bad bad) false) true))
                          :seed seed)
        missed (remove @reached labels)]
    (cond
      (not (:pass? r)) (println "FAIL seed" (:seed r) "shrunk:" (pr-str (:smallest (:shrunk r))) "\n" (pr-str @last-bad))
      (seq missed) (println "FAIL seed" (:seed r) "never reached" (vec missed))
      :else (do (println "ok   flat values outlive unmap!" (pr-str {:seed (:seed r) :trials trials :reached (into (sorted-map) @reached)}))
                true))))

(def loop-reads 12000)
(def loop-mapped-max
  "The runtime retires at most 4096 mappings per collection; twice that leaves
  room for one full batch that a stale word on the stack kept."
  8192)

(defn check-loop
  "Under the default budget the values' bytes alone would not bring on a
  collection, and the kernel stops mapping at 65530."
  [snabb]
  (let [{:keys [exit out err]} (p/sh snabb child-file "loop" (str loop-reads))
        most (parse-long (str/trim out))]
    (if (and (zero? exit) most (< 0 most loop-mapped-max))
      (do (println "ok   reading and unmapping" loop-reads "values held at most" most "mappings") true)
      (println "FAIL loop:" (pr-str {:exit exit :most most :err err})))))

(let [[snabb seed trials] *command-line-args*
      seed (if seed (parse-long seed) 977)
      trials (if trials (parse-long trials) 20)
      oks [(check-commands snabb seed trials) (check-loop snabb)]]
  (System/exit (if (every? true? oks) 0 1)))
