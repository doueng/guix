(ns utkik.props
  "test.check runs with reach claims and replayable seeds. UTKIK_PROP_SEED
  replays a run; UTKIK_PROPS_SCALE multiplies the trials, so a soak is
  UTKIK_PROPS_SCALE=20 snabb test/run.clj utkik.varv-conn-test utkik.agy-conn-test."
  (:require [clojure.test :refer [is]]
            [clojure.test.check :as tc]))

(defonce ^:private hits (atom #{}))

(defn reached!
  "Marks reach claim LABEL as fired in the current run: the state it names
  happened at least once."
  [label]
  (swap! hits conj label))

(defn check
  "Runs property PROP for TRIALS trials (times UTKIK_PROPS_SCALE) under a seed
  (UTKIK_PROP_SEED, else the clock), asserts it passed, and asserts each label
  in REACH fired. A failure prints the seed and the shrunk input."
  [name trials reach prop]
  (let [seed (or (some-> (System/getenv "UTKIK_PROP_SEED") parse-long) (System/currentTimeMillis))
        scale (or (some-> (System/getenv "UTKIK_PROPS_SCALE") parse-long) 1)
        _ (reset! hits #{})
        r (tc/quick-check (* scale trials) prop :seed seed)]
    (when-not (:pass? r)
      (println (str name " failed; replay with UTKIK_PROP_SEED=" seed))
      (println "  shrunk:" (pr-str (get-in r [:shrunk :smallest])))
      (when-let [e (get-in r [:shrunk :result])]
        (println "  because:" (if (instance? Throwable e) (ex-message e) (pr-str e)))))
    (is (:pass? r) (str name " (UTKIK_PROP_SEED=" seed ")"))
    (when (:pass? r)
      (doseq [l reach]
        (is (contains? @hits l) (str name ": reach claim " l " never fired (UTKIK_PROP_SEED=" seed ")"))))
    r))
