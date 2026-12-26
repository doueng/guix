(ns brain.props
  "The trial budget, reach claims and failure report every property shares.
  BRAIN_PROP_SEED replays one seed; PROPS_SCALE multiplies the trials."
  (:require [clojure.set :as set]
            [clojure.test.check :as tc]))

(def ^:dynamic *reached* nil)

(defn reached! [label]
  (some-> *reached* (swap! conj label)))

(defn check
  "True when PROPERTY held for TRIALS and every label in REACH occurred. Prints
  the seed and the smallest failing input otherwise."
  [title trials reach property]
  (let [seed (some-> (System/getenv "BRAIN_PROP_SEED") parse-long)
        scale-env (some-> (System/getenv "PROPS_SCALE") parse-long)
        fast? (and (nil? scale-env) (= "fast" (System/getenv "TEST_BUDGET")))
        full (* (or scale-env 1) trials)
        n (if fast? (max 20 (quot (+ trials 1) 2)) full)
        seen (atom #{})
        run-once (fn [k s] (binding [*reached* seen] (tc/quick-check k property :seed s :max-size 30)))
        s0 (or seed (System/nanoTime))
        result (run-once n s0)
        result (if (and fast? (not seed) (:pass? result) (< n full) (seq (set/difference (set reach) @seen)))
                 (update (run-once (- full n) (inc s0)) :num-tests + (:num-tests result))
                 result)
        missing (when-not seed (set/difference (set reach) @seen))
        ok? (and (:pass? result) (empty? missing))]
    (println (if ok? "ok  " "FAIL") title (str "BRAIN_PROP_SEED=" (:seed result)) (:num-tests result) "trials")
    (when-not (:pass? result)
      (println "smallest:" (pr-str (get-in result [:shrunk :smallest])))
      (println "result:" (pr-str (get-in result [:shrunk :result]))))
    (when (seq missing) (println "never reached:" missing))
    ok?))
