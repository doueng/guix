(ns obs.facts
  "obs answers from the fact store, which obs-sampler writes the same samples
  to as obs.db. A function here gives nil where the store cannot answer, and
  its caller then asks obs.db."
  (:require [clojure.string :as str]))

(def whole-ms
  "factd thins :proc facts older than 48 h to each hour's extremes (virke's
  rollup.zig), so a sum over them would come out short."
  (* 47 3600000))

(defn- q
  "Rows of QUERY, or nil without a store or with a snabb too old to run it."
  [query]
  (when-let [f (resolve 'snabb.facts/q)]
    (try (seq (f query)) (catch Exception _ nil))))

(defn- ns-of [ms] (* 1000000 ms))

(defn- first-sample-ms [since-ms]
  (some-> (q {:find '[(min ?t)] :since (ns-of since-ms) :where '[[_ :obs/mem-avail-kb _ ?t]]})
          first :min-t (quot 1000000)))

(defn- labels
  "Entity to process label. Every sample asserts the label again, so joining it
  to the CPU facts would count each of them once a sample. A sample's facts get
  one time each: from a minute earlier, none is cut off from its label."
  [since-ms]
  (into {} (map (juxt :e :l))
        (q {:find '[?e ?l (count ?t)] :since (ns-of (- since-ms 60000)) :where '[[?e :proc/label ?l ?t]]})))

(defn cpu-top
  "obs.store/cpu-top's rows, or nil when only obs.db can tell."
  [now-ms since-ms {:keys [by n] :or {by :label n 15}}]
  (when-let [first-ms (when (<= (- now-ms since-ms) whole-ms) (first-sample-ms since-ms))]
    (let [span-s (max 1 (/ (- now-ms first-ms) 1000.0))
          label (labels since-ms)
          named (fn [e] (cond-> (label e) (= :group by) (-> (str/split #" ") first)))]
      (->> (q {:find '[?e (sum ?ms)] :since (ns-of since-ms) :where '[[?e :proc/cpu-ms ?ms]]})
           (filter (comp label :e))
           (reduce (fn [m {:keys [e sum-ms]}] (update m (named e) (fnil + 0) sum-ms)) {})
           (sort-by val >)
           (take n)
           (mapv (fn [[name ms]]
                   (let [cpu-s (/ ms 1000.0)]
                     {:name name :cpu-s cpu-s
                      :core-pct (/ (Math/round (* 1000.0 (/ cpu-s span-s))) 10.0)})))))))
