(ns brain.props
  "The trial budget, reach claims and failure report every property shares.
  BRAIN_PROP_SEED replays one seed; PROPS_SCALE multiplies the trials."
  (:require [clojure.set :as set]
            [clojure.test.check :as tc]))

(def ^:dynamic *reached* nil)

(defn reached!
  "Record that the state LABEL occurred."
  [label]
  (some-> *reached* (swap! conj label)))

(defn check
  "True when PROPERTY held for TRIALS and every label in REACH occurred. Prints
  the seed and the smallest failing input otherwise."
  [title trials reach property]
  (let [seed (some-> (System/getenv "BRAIN_PROP_SEED") parse-long)
        scale (or (some-> (System/getenv "PROPS_SCALE") parse-long) 1)
        seen (atom #{})
        result (binding [*reached* seen]
                 (tc/quick-check (* scale trials) property :seed (or seed (System/nanoTime)) :max-size 30))
        missing (when-not seed (set/difference (set reach) @seen))
        ok? (and (:pass? result) (empty? missing))]
    (println (if ok? "ok  " "FAIL") title (str "BRAIN_PROP_SEED=" (:seed result)) (:num-tests result) "trials")
    (when-not (:pass? result)
      (println "smallest:" (pr-str (get-in result [:shrunk :smallest])))
      (println "result:" (pr-str (get-in result [:shrunk :result]))))
    (when (seq missing) (println "never reached:" missing))
    ok?))
