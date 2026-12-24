;; The trial budget, reach claims and failure report every property shares
;; (after varv's test/varv/props.clj). MALM_PROPS=full runs PROPS_SCALE
;; (default 20) times the trials; MALM_PROP_SEED replays one seed;
;; MALM_PROP_ONLY filters properties by substring for fast single-property replay.
(ns malm.props
  (:require [clojure.set :as set]
            [clojure.string :as str]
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

(defn selected? [name]
  (if-let [only (System/getenv "MALM_PROP_ONLY")]
    (str/includes? name only)
    true))

(defn check
  "Runs property for trials (times scale) and returns true when it passed and
  every label of reach was recorded; prints the seed, the shrunk smallest input,
  explanation and the replay command otherwise. explain turns the smallest args
  into a story."
  [name trials property & {:keys [reach explain max-size]}]
  (if-not (selected? name)
    (do (println (str "skip " name " (MALM_PROP_ONLY)"))
        true)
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
        (let [smallest (get-in result [:shrunk :smallest] (:fail result))
              why (when explain
                    (try (apply explain smallest)
                         (catch Throwable t (str "explain threw: " t))))]
          (println (str "FAIL " name " with seed " (:seed result) " after " (:num-tests result) " trials"))
          (println "seed:" (:seed result))
          (println "shrunk:" (pr-str smallest))
          (when (and (:shrunk result) (not= smallest (:fail result)))
            (println "initial:" (pr-str (:fail result))))
          (println "explain:" (if explain (pr-str why) "(none)"))
          (println (str "replay: MALM_PROP_SEED=" (:seed result) " MALM_PROP_ONLY=" (pr-str name) " snabb test"))
          false)
        (seq missing)
        (do (println (str "FAIL " name " passed " (:num-tests result) " trials (seed " (:seed result) ") but never reached " (pr-str missing)
                          ": aim the generator (property-tests skill, section 3)"))
            (println (str "replay: MALM_PROP_SEED=" (:seed result) " MALM_PROP_ONLY=" (pr-str name) " snabb test"))
            false)
        :else
        (do (println (str "ok   " name ": " (:num-tests result) " trials, seed " (:seed result) ", "
                          (- (System/currentTimeMillis) t0) " ms" (when reach (str ", reached " (count reach) "/" (count reach)))))
            true)))))
