(ns obs.facts
  "obs answers from the fact store, which obs-sampler writes the same samples
  to as obs.db. A function here gives nil where the store cannot answer, and
  its caller then asks obs.db. The readers of samples take the query function
  last, so a test can answer from facts of its own."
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
  [since-ms query]
  (into {} (map (juxt :e :l))
        (query {:find '[?e ?l (count ?t)] :since (ns-of (- since-ms 60000)) :where '[[?e :proc/label ?l ?t]]})))

(defn cpu-top
  "obs.store/cpu-top's rows, or nil when only obs.db can tell."
  [now-ms since-ms {:keys [by n] :or {by :label n 15}}]
  (when-let [first-ms (when (<= (- now-ms since-ms) whole-ms) (first-sample-ms since-ms))]
    (let [span-s (max 1 (/ (- now-ms first-ms) 1000.0))
          label (labels since-ms q)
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

(defn series
  "ATTR's samples since SINCE-MS, oldest first: [{:t epoch-ms :v value}]."
  ([attr since-ms] (series attr since-ms q))
  ([attr since-ms query]
   (->> (query {:find '[?v ?t] :since (ns-of since-ms) :where [['_ attr '?v '?t]]})
        (map (fn [{:keys [v t]}] {:t (quot t 1000000) :v v}))
        distinct
        (sort-by :t)
        vec)))

(def latest-ms "How far back the newest sample may lie; the sampler takes one a minute." (* 10 60000))

(def sample-ms
  "Facts this close in time come from one sample: one sample's are written within
  milliseconds, and the sampler never takes two within 5 s."
  2000)

(defn- latest
  "The newest sample of ATTRS as {:at ms, name value}, without an attribute that
  sample lacks, or nil. SERIES has each attribute's samples."
  [by-attr]
  (let [ends (keep (fn [[a s]] (when-let [p (peek s)] [a p])) by-attr)]
    (when (seq ends)
      (let [at (apply max (map (comp :t second) ends))]
        (into {:at at} (for [[a {:keys [t v]}] ends :when (< (- at t) sample-ms)] [(keyword (name a)) v]))))))

(def host-attrs
  [:obs/mem-avail-kb :obs/psi-some-ms :obs/psi-full-ms :obs/zram-used-kb
   :obs/power-mw :obs/temp-max-c :obs/cpu-pct :obs/load1])

(defn psi-window-ms
  "The time a sample's PSI figures cover, given the newest sample times: they
  count since the sample before, 5 s back under pressure and else a minute."
  [times]
  (let [[a b] (take-last 2 times)]
    (if (and a b) (max 1 (min 60000 (- b a))) 60000)))

(defn host-latest
  "The newest host sample, keyed as obs.db's host row is, with :at and
  :psi-window-ms; nil without one in the last ten minutes."
  ([now-ms] (host-latest now-ms q))
  ([now-ms query]
   (let [by-attr (into {} (for [a host-attrs] [a (series a (- now-ms latest-ms) query)]))]
     (some-> (latest by-attr)
             (assoc :psi-window-ms (psi-window-ms (map :t (:obs/mem-avail-kb by-attr))))))))

(defn sched-latest
  "What j313-sched was last told: {:at :regime :allow-p-spill? :heatpipe-ewma-mw} or nil."
  ([now-ms] (sched-latest now-ms q))
  ([now-ms query]
   (latest (into {} (for [a [:sched/regime :sched/allow-p-spill? :sched/heatpipe-ewma-mw]]
                      [a (series a (- now-ms latest-ms) query)])))))

(defn- sample-sums
  "SAMPLES ([{:t :v}], oldest first) as one point per sampling: processes that
  share a label each assert under it, so their values add up."
  [samples]
  (reduce (fn [acc {:keys [t v]}]
            (if (and (seq acc) (< (- t (:t (peek acc))) sample-ms))
              (update-in acc [(dec (count acc)) :v] + v)
              (conj acc {:t t :v v})))
          [] samples))

(defn- entity-samples [e attr since-ms query]
  (->> (query {:find '[?v ?t] :since (ns-of since-ms) :where [[e attr '?v '?t]]})
       (map (fn [{:keys [v t]}] {:t (quot t 1000000) :v v}))
       (sort-by :t)))

(defn proc-history
  "LABEL's {:pss-kb [{:t :v}] :cpu-ms [{:t :v}]} since SINCE-MS, summed over the
  processes that share the label; nil when no sample names it."
  ([label since-ms] (proc-history label since-ms q))
  ([label since-ms query]
   (when-let [es (seq (keep (fn [[e l]] (when (= l label) e)) (labels since-ms query)))]
     (into {} (for [[k attr] {:pss-kb :proc/pss-kb :cpu-ms :proc/cpu-ms}]
                [k (sample-sums (sort-by :t (mapcat #(entity-samples % attr since-ms query) es)))])))))

(defn procs-latest
  "The newest process sample by label, largest PSS first: [{:label :count :pss-kb}], or nil."
  ([now-ms] (procs-latest now-ms q))
  ([now-ms query]
   (let [since-ms (- now-ms latest-ms)
         label (labels since-ms query)
         facts (for [{:keys [e v t]} (query {:find '[?e ?v ?t] :since (ns-of since-ms) :where '[[?e :proc/pss-kb ?v ?t]]})
                     :when (label e)]
                 {:label (label e) :pss-kb v :t (quot t 1000000)})]
     (when (seq facts)
       (let [at (apply max (map :t facts))]
         (->> (filter #(< (- at (:t %)) sample-ms) facts)
              (group-by :label)
              (map (fn [[l fs]] {:label l :count (count fs) :pss-kb (reduce + (map :pss-kb fs))}))
              (sort-by (juxt (comp - :pss-kb) :label))
              vec))))))
