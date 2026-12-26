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
  ([label] (reached! label true))
  ([label cond]
   (when (and cond *reached*) (swap! *reached* update label (fnil inc 0)))
   cond))

(defn fast?
  []
  (= "fast" (System/getenv "VARV_TEST_BUDGET")))

(defn scale
  []
  (if (= "full" (System/getenv "VARV_PROPS"))
    (or (some-> (System/getenv "PROPS_SCALE") parse-long) 20)
    1))

(defn report
  [name {:keys [seed shrunk fail num-tests]}]
  (str name " failed with seed " seed " after " num-tests " trials.\n"
       "Smallest input: " (pr-str (:smallest shrunk fail)) "\n"
       "Replay: VARV_PROP_SEED=" seed " snabb test   (or snabb test:props)"))

(defn unreached
  [reach reached]
  (let [seen (set (if (map? reached) (keys reached) reached))]
    (vec (sort-by str (set/difference (set reach) seen)))))

(defn audit-reach
  "Run PROPERTY across SEEDS deterministic seeds (TRIALS each) and return
  {:seeds N :trials T :misses {label [seed ...]} :failed [result ...]}.
  Used to verify a generator's reach miss rate stays below 1/1000."
  [trials property reach & {:keys [seeds max-size start-seed] :or {seeds 200 start-seed 1}}]
  (let [reach-set (set reach)]
    (loop [s start-seed remaining seeds misses {} failed []]
      (if (zero? remaining)
        {:seeds seeds :trials trials :misses misses :failed failed}
        (let [seen (atom {})
              r (binding [*reached* seen]
                  (apply tc/quick-check trials property
                         (concat [:seed s] (when max-size [:max-size max-size]))))
              missing (when (:pass? r) (unreached reach-set @seen))]
          (recur (inc s) (dec remaining)
                 (reduce (fn [m lbl] (update m lbl (fnil conj []) s)) misses missing)
                 (if (:pass? r) failed (conj failed r))))))))

(defn check
  [name trials property & {:keys [explain max-size full fast reach]}]
  (let [seed (some-> (System/getenv "VARV_PROP_SEED") parse-long)
        audit-seeds (some-> (System/getenv "VARV_REACH_AUDIT") parse-long)
        seen (atom {})
        fast-mode? (and (fast?) (<= (scale) 1))
        n-trials (cond
                   (and full (> (scale) 1)) full
                   (> (scale) 1) (* trials (scale))
                   (and fast-mode? fast) fast
                   fast-mode? (max 4 (quot (+ trials 3) 4))
                   :else trials)
        run-once (fn [n s]
                   (binding [*reached* seen]
                     (apply tc/quick-check n property
                            (concat (when s [:seed s]) (when max-size [:max-size max-size])))))
        result (run-once n-trials seed)
        topup? (and fast-mode? (not seed) (seq reach) (:pass? result)
                    (< n-trials trials) (seq (unreached reach @seen)))
        result (if topup?
                 (let [extra (run-once (- trials n-trials) (inc (:seed result)))]
                   (update extra :num-tests + (:num-tests result)))
                 result)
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
    (when (and audit-seeds (pos? audit-seeds) (seq reach) (:pass? result) (empty? missing) (not seed))
      (let [{:keys [misses failed]} (audit-reach trials property reach :seeds audit-seeds :max-size max-size)]
        (is (empty? failed) (str name " failed during VARV_REACH_AUDIT on seed " (:seed (first failed))))
        (is (empty? misses)
            (str name " missed reach claim(s) under VARV_REACH_AUDIT=" audit-seeds
                 " (" trials " trials/seed): "
                 (pr-str (into (sorted-map)
                               (map (fn [[k ss]] [k {:misses (count ss) :first-seed (first ss)}]) misses)))))))
    (cond-> result reach (assoc :reached (set (keys counts)) :reached-counts counts))))
