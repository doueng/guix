(ns spejare.props
  (:require [clojure.test :refer [is]]
            [clojure.test.check :as tc]))

(defonce ^:private hits (atom #{}))

(defn reached!
  [label]
  (swap! hits conj label)
  true)

(defn- env-long [k default] (or (some-> (System/getenv k) parse-long) default))

(defn- count-misses [name trials reach prop runs]
  (let [missed (frequencies (mapcat (fn [seed]
                                      (reset! hits #{})
                                      (is (:pass? (tc/quick-check trials prop :seed seed)) (str name " seed " seed))
                                      (remove @hits reach))
                                    (let [from (env-long "SPEJARE_PROP_SEED" 0)] (range from (+ from runs)))))]
    (println name "misses in" runs "runs of" trials "trials:" (into (sorted-map) (map (juxt identity #(get missed % 0))) reach))))

(defn check
  [name trials reach prop]
  (if-let [runs (env-long "SPEJARE_REACH_RUNS" nil)]
    (count-misses name trials reach prop runs)
    (let [seed (env-long "SPEJARE_PROP_SEED" (System/currentTimeMillis))
          _ (reset! hits #{})
          r (tc/quick-check (* trials (env-long "SPEJARE_PROPS_SCALE" 1)) prop :seed seed)]
      (when-not (:pass? r)
        (println (str name " failed; replay with SPEJARE_PROP_SEED=" seed))
        (println "  shrunk:" (pr-str (get-in r [:shrunk :smallest])))
        (when-let [e (get-in r [:shrunk :result])]
          (println "  because:" (if (instance? Throwable e) (ex-message e) (pr-str e)))))
      (is (:pass? r) (str name " (SPEJARE_PROP_SEED=" seed ")"))
      (when (:pass? r)
        (doseq [l reach]
          (is (contains? @hits l) (str name ": reach claim " l " never fired (SPEJARE_PROP_SEED=" seed ")")))))))
