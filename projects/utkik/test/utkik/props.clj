(ns utkik.props
  (:require [clojure.test :refer [is]]
            [clojure.test.check :as tc]))

(defonce ^:private hits (atom #{}))

(defn reached!
  [label]
  (swap! hits conj label))

(defn check
  [name trials reach prop]
  (let [seed (or (some-> (System/getenv "UTKIK_PROP_SEED") parse-long) (System/currentTimeMillis))
        scale-env (some-> (System/getenv "UTKIK_PROPS_SCALE") parse-long)
        fast? (and (nil? scale-env) (= "fast" (System/getenv "TEST_BUDGET")))
        full (* (or scale-env 1) trials)
        n (if fast? (max (min trials 40) (quot (+ trials 1) 2)) full)
        _ (reset! hits #{})
        r (tc/quick-check n prop :seed seed)
        r (if (and fast? (:pass? r) (< n full) (some #(not (contains? @hits %)) reach))
            (tc/quick-check (- full n) prop :seed (inc seed))
            r)]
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
