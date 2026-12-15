;; The trial budget, reach claims and failure report every property shares
;; (after varv's test/varv/props.clj). MALM_PROPS=full runs PROPS_SCALE
;; (default 20) times the trials; MALM_PROP_SEED replays one seed.
(ns malm.props
  (:require [clojure.set :as set]
            [clojure.test.check :as tc]))

(def ^:dynamic *reached* nil)

(defn reached!
  "Record that state label occurred (when cond holds). Returns cond."
  ([label] (reached! label true))
  ([label cond]
   (when (and cond *reached*) (swap! *reached* conj label))
   cond))

(defn scale []
  (if (= "full" (System/getenv "MALM_PROPS"))
    (or (some-> (System/getenv "PROPS_SCALE") parse-long) 20)
    1))

(defn check
  "Runs property for trials (times scale) and returns true when it passed and
  every label of reach was recorded; prints the seed, the smallest input and
  the replay command otherwise. explain turns the smallest args into a story."
  [name trials property & {:keys [reach explain max-size]}]
  (let [seed (some-> (System/getenv "MALM_PROP_SEED") parse-long)
        seen (atom #{})
        t0 (System/currentTimeMillis)
        result (binding [*reached* seen]
                 (apply tc/quick-check (* trials (scale)) property
                        (concat (when seed [:seed seed]) (when max-size [:max-size max-size]))))
        missing (when (and reach (:pass? result) (not seed))
                  (vec (sort-by str (set/difference (set reach) @seen))))]
    (cond
      (not (:pass? result))
      (do (println (str "FAIL " name " with seed " (:seed result) " after " (:num-tests result) " trials"))
          (println "smallest input:" (pr-str (get-in result [:shrunk :smallest] (:fail result))))
          (when explain (println "why:" (apply explain (get-in result [:shrunk :smallest] (:fail result)))))
          (println (str "replay: MALM_PROP_SEED=" (:seed result) " snabb test"))
          false)
      (seq missing)
      (do (println (str "FAIL " name " passed " (:num-tests result) " trials but never reached " (pr-str missing)
                        ": aim the generator (property-tests skill, section 3)"))
          false)
      :else
      (do (println (str "ok   " name ": " (:num-tests result) " trials, seed " (:seed result) ", "
                        (- (System/currentTimeMillis) t0) " ms" (when reach (str ", reached " (count reach) "/" (count reach)))))
          true))))
