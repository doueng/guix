#!/usr/bin/env snabb
(require '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.string :as str]
         '[clojure.test.check :as tc] '[clojure.test.check.generators :as gen] '[clojure.test.check.properties :as prop])

(def self (str (fs/real-path *file*)))
(def here (str (fs/parent self)))

;; switch.bb takes its roots directory from XDG_CACHE_HOME as it loads, so the test runs in a child with its own.
(when-not (System/getenv "ROOTS_TEST")
  (let [cache (str (fs/create-temp-dir {:prefix "switch-roots-test-"}))
        exit (:exit (p/shell {:continue true :extra-env {"ROOTS_TEST" "1" "XDG_CACHE_HOME" cache}} "snabb" self))]
    (fs/delete-tree cache)
    (System/exit exit)))

(load-file (str here "/switch.bb"))

(def run-id (str (random-uuid)))
(def reached (atom #{}))

(defn collected?
  "Asks the store's GC to delete PATHS, as mcron's hourly run would. It stops at the first one a root holds."
  [& paths]
  (apply p/shell {:out :string :err :string :continue true} guix "gc" "-D" paths)
  (not-any? fs/exists? paths))

(defn switch!
  "One switch up to its activation: plan, build, then the GC while sudo waits.
  FINISHED? activates and releases; otherwise the switch dies there, roots and all."
  [tag {:keys [activate? gc-planned? finished?]}]
  (let [leftover? (boolean (seq (fs/glob roots-dir "build*")))
        [drv act] (str/split-lines (out! {} guix "repl" "--" (str here "/roots-test.scm") tag (fresh-root! "plan")))
        plan-kept? (or (not gc-planned?) (not-any? collected? [drv act]))
        {:keys [system activate]} (system-build! here {} nil {:drv drv :activate-drv act :planned (drv-output drv) :activate activate?})
        built (remove nil? [activate system])
        kept? (not-any? collected? built)
        runs? (or (not activate?) (and kept? (= tag (:out (p/shell {:out :string} activate)))))]
    (when leftover? (swap! reached conj :after-a-dead-switch))
    (when activate? (swap! reached conj :activates))
    (when gc-planned? (swap! reached conj :gc-before-build))
    (when finished?
      (swap! reached conj :finished)
      (release-roots! "plan" "build"))
    (and plan-kept? kept? runs?
         (or (not finished?) (apply collected? built)))))

(defn switch-gen [finished]
  (gen/hash-map :activate? (gen/frequency [[3 (gen/return true)] [1 (gen/return false)]])
                :gc-planned? (gen/frequency [[3 (gen/return true)] [1 (gen/return false)]])
                :finished? finished))

;; The first switch dies, so the next always meets leftover roots; the last one finishes.
(def switches-gen
  (gen/let [died (switch-gen (gen/return false))
            between (gen/vector (switch-gen gen/boolean) 0 1)
            finished (switch-gen (gen/return true))]
    (vec (concat [died] between [finished]))))

(def runs (atom 0))

(def rooted
  (prop/for-all [switches switches-gen]
    (let [run (swap! runs inc)]
      (every? true? (map-indexed (fn [i s] (switch! (str run-id "-" run "-" i) s)) switches)))))

(defn home-kept? []
  (let [snap (str (fs/create-temp-dir {:prefix "switch-roots-home-"}))]
    (try
      (fs/create-dirs (fs/parent (str snap "/" home-config)))
      (fs/copy (str here "/roots-home.scm") (str snap "/" home-config))
      (not (collected? (home-build! snap (str repo "/modules") {} nil)))
      (finally (fs/delete-tree snap)))))

(let [result (tc/quick-check 4 rooted :seed (or (some-> (System/getenv "SEED") parse-long) (System/currentTimeMillis)))
      missed (remove @reached [:activates :gc-before-build :finished :after-a-dead-switch])
      checks [[(str "the GC spares a planned and built system until its switch is done, then takes it " (dissoc result :result-data)) (:pass? result)]
              [(str "every risky state was reached" (when (seq missed) (str ", except " (str/join " " missed)))) (empty? missed)]
              ["the GC spares a built Home that waits for activation" (home-kept?)]]]
  (release-roots! "plan" "build" "home")
  (doseq [[name ok?] checks] (println (if ok? "ok  " "FAIL") name))
  (System/exit (if (every? second checks) 0 1)))
