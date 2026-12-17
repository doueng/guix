(ns socratic.spec
  "defspec for runtimes whose test.check lacks clojure-test: a deftest that
  runs quick-check with seed/multiplier support, reachability claims, and full
  failure reporting (including exceptions)."
  (:require [clojure.set :as set]
            [clojure.test :as t]
            [clojure.test.check :as tc]))

(def ^:dynamic *reached*
  "Atom of labels recorded by `reached!` during the current defspec, or nil."
  nil)

(defn reached!
  "Record that LABEL occurred, or only when COND is truthy. Returns COND (true
  when omitted) so it can sit inside a property's logic."
  ([label] (reached! label true))
  ([label cond]
   (when (and cond *reached*)
     (swap! *reached* conj label))
   cond))

(defn- env-long [k]
  (some-> (System/getenv k) parse-long))

(defn- format-result [res]
  (if (instance? Throwable res)
    (str (.getName (class res)) ": " (ex-message res))
    (pr-str res)))

(defn report-failure [ns-sym prop-name r]
  (let [res (if (contains? (:shrunk r) :result)
              (get-in r [:shrunk :result])
              (:result r))
        smallest (or (get-in r [:shrunk :smallest]) (:fail r))]
    (str prop-name " failed with seed " (:seed r) " after " (:num-tests r) " trials.\n"
         "Result: " (format-result res) "\n"
         "Smallest input: " (pr-str smallest) "\n"
         "Replay: SOCRATIC_PBT_SEED=" (:seed r) " snabb test " ns-sym)))

(defn run-spec [ns-sym prop-name n opts property]
  (let [seed (env-long "SOCRATIC_PBT_SEED")
        mult (max 1 (or (env-long "SOCRATIC_PBT_MULT") 1))
        trials (* n mult)
        reach (:reach opts)
        max-size (:max-size opts)
        seen (atom #{})
        r (binding [*reached* seen]
            (apply tc/quick-check trials property
                   (concat (when seed [:seed seed])
                           (when max-size [:max-size max-size]))))]
    (t/is (true? (:pass? r))
          (report-failure ns-sym prop-name r))
    (when (and reach (true? (:pass? r)) (not seed))
      (let [missing (vec (sort-by str (set/difference (set reach) @seen)))]
        (t/is (empty? missing)
              (str prop-name " passed " (:num-tests r) " trials but never reached "
                   (pr-str missing) " (seed " (:seed r) ")"))))
    r))

(defmacro defspec
  ([name n property]
   `(defspec ~name ~n {} ~property))
  ([name n opts property]
   `(t/deftest ~name
      (run-spec '~(ns-name *ns*) '~name ~n ~opts ~property))))
