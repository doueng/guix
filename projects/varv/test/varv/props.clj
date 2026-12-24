(ns varv.props
  "The trial budget and failure report every property test shares. `snabb test`
  runs each property with its default trials, a few seconds in all; `snabb
  test:props` sets VARV_PROPS=full and runs them PROPS_SCALE times as many
  (default 20). VARV_PROP_SEED replays one seed. A failure names the seed,
  the shrunk input and the command that replays it.

  A property can also name reach claims: the risky states it must visit for
  a pass to mean anything. The property calls `reached!` when one holds, and
  `check` fails when a claimed state never occurred in the whole run."
  (:require [clojure.set :as set]
            [clojure.test :refer [is]]
            [clojure.test.check :as tc]))

(def ^:dynamic *reached*
  "Map of label -> hit count recorded by `reached!` during the current `check`, or nil outside one."
  nil)

(defn reached!
  "Record that the state named LABEL occurred, or do so only when COND is
  truthy. Returns COND (true without one), so it can sit inside a property's
  logic. Outside `check` it does nothing."
  ([label] (reached! label true))
  ([label cond]
   (when (and cond *reached*) (swap! *reached* update label (fnil inc 0)))
   cond))

(defn fast?
  "True when VARV_TEST_BUDGET=fast (Tier 1 iteration loop): shrinks high-trial
  property budgets while keeping 100% of reach assertions and regression tests."
  []
  (= "fast" (System/getenv "VARV_TEST_BUDGET")))

(defn scale
  "How many times its default trials a property runs."
  []
  (if (= "full" (System/getenv "VARV_PROPS"))
    (or (some-> (System/getenv "PROPS_SCALE") parse-long) 20)
    1))

(defn report
  "The failure message for quick-check RESULT of property NAME."
  [name {:keys [seed shrunk fail num-tests]}]
  (str name " failed with seed " seed " after " num-tests " trials.\n"
       "Smallest input: " (pr-str (:smallest shrunk fail)) "\n"
       "Replay: VARV_PROP_SEED=" seed " snabb test   (or snabb test:props)"))

(defn unreached
  "The labels of REACH that the run never recorded in REACHED, sorted."
  [reach reached]
  (let [seen (set (if (map? reached) (keys reached) reached))]
    (vec (sort-by str (set/difference (set reach) seen)))))

(defn check
  "Run PROPERTY for TRIALS times (scale) trials, or FULL trials when given and
  VARV_PROPS=full, for a property too slow to scale, and assert it passed. On
  VARV_PROP_SEED it runs that seed. EXPLAIN, given the smallest failing
  arguments, says what broke. REACH is a set of labels the property must
  record with `reached!` at least once over the run; a replayed seed skips
  that claim, since one case need not visit every state. Returns the
  quick-check result, with :reached and :reached-counts when REACH was given."
  [name trials property & {:keys [explain max-size full fast reach]}]
  (let [seed (some-> (System/getenv "VARV_PROP_SEED") parse-long)
        seen (atom {})
        n-trials (cond
                   (and full (> (scale) 1)) full
                   (> (scale) 1) (* trials (scale))
                   (and (fast?) fast) fast
                   (fast?) (max 4 (quot (+ trials 3) 4))
                   :else trials)
        result (binding [*reached* seen]
                 (apply tc/quick-check n-trials property
                        (concat (when seed [:seed seed]) (when max-size [:max-size max-size]))))
        counts @seen
        missing (when (and reach (:pass? result) (not seed)) (unreached reach counts))]
    (is (:pass? result)
        (str (report name result)
             (when (and explain (not (:pass? result)))
               (str "\nWhy: " (pr-str (apply explain (get-in result [:shrunk :smallest])))))))
    (when (seq missing)
      (is (empty? missing)
          (str name " passed " (:num-tests result) " trials but never reached " (pr-str missing)
               " (reached counts: " (pr-str (into (sorted-map) counts)) ")"
               ", so the pass says nothing about those states. Aim the generator at them (skills/property-tests section 3).")))
    (cond-> result reach (assoc :reached (set (keys counts)) :reached-counts counts))))
