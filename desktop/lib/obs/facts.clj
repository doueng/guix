(ns obs.facts
  "obs answers from the fact store (virke.facts), which obs-sampler writes all
  host and process samples into. A function here returns nil only where the
  store cannot answer (no store, or >47h rolled-up :proc/* queries), letting
  callers fall back gracefully."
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

(defn latest-sample-ms
  "Epoch ms of the newest :obs/mem-avail-kb fact, or nil.
  Queries the recent 10-minute window first before falling back to an unbounded
  scan so fresh hosts avoid scanning full fact history."
  ([] (latest-sample-ms q (System/currentTimeMillis)))
  ([query] (latest-sample-ms query (System/currentTimeMillis)))
  ([query now-ms]
   (or (some-> (query {:find '[(max ?t)] :since (ns-of (- now-ms (* 10 60000))) :where '[[_ :obs/mem-avail-kb _ ?t]]})
               first :max-t (quot 1000000))
       (some-> (query {:find '[(max ?t)] :where '[[_ :obs/mem-avail-kb _ ?t]]})
               first :max-t (quot 1000000)))))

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
  [:obs/mem-total-kb :obs/mem-avail-kb :obs/swap-used-kb :obs/cpu-pct :obs/load1
   :obs/bat-pct :obs/bat-status :obs/power-mw :obs/heatpipe-mw :obs/temp-max-c
   :obs/collector-ms :obs/collector-rss-kb
   :obs/swap-in-kb :obs/swap-out-kb :obs/majflt :obs/allocstall
   :obs/scan-direct :obs/refault :obs/oom-kill
   :obs/psi-some-ms :obs/psi-full-ms :obs/zram-orig-kb :obs/zram-used-kb])

(defn psi-window-ms
  "The time a sample's PSI figures cover, given the newest sample times: they
  count since the sample before, 5 s back under pressure and else a minute."
  [times]
  (let [[a b] (take-last 2 times)]
    (if (and a b) (max 1 (min 60000 (- b a))) 60000)))

(defn- series-multi
  "Like series for a collection of ATTRS in a single fact-store scan."
  [attrs since-ms query]
  (let [want (set attrs)
        grouped (reduce (fn [acc {:keys [a v t]}]
                          (if (contains? want a)
                            (update acc a (fnil conj []) {:t (quot t 1000000) :v v})
                            acc))
                        {}
                        (query {:find '[?a ?v ?t] :since (ns-of since-ms) :where '[[_ ?a ?v ?t]]}))]
    (into {} (for [a attrs]
               [a (vec (sort-by :t (distinct (get grouped a))))]))))

(defn host-latest
  "The newest host sample, keyed as obs.db's host row is, with :at and
  :psi-window-ms; nil without one in the last ten minutes."
  ([now-ms] (host-latest now-ms q))
  ([now-ms query]
   (let [by-attr (series-multi host-attrs (- now-ms latest-ms) query)]
     (some-> (latest by-attr)
             (assoc :psi-window-ms (psi-window-ms (map :t (:obs/mem-avail-kb by-attr))))))))

(defn sched-latest
  "What j313-sched was last told: {:at :regime :allow-p-spill? :heatpipe-ewma-mw} or nil."
  ([now-ms] (sched-latest now-ms q))
  ([now-ms query]
   (latest (series-multi [:sched/regime :sched/allow-p-spill? :sched/heatpipe-ewma-mw]
                         (- now-ms latest-ms) query))))

(defn- round1 [x]
  (when (some? x) (/ (Math/round (* 10.0 (double x))) 10.0)))

(defn- avg-vals [xs]
  (when (seq xs) (/ (reduce + 0.0 xs) (double (count xs)))))

(defn- min-vals [xs] (when (seq xs) (apply min xs)))
(defn- max-vals [xs] (when (seq xs) (apply max xs)))
(defn- div-mb [kb] (when (some? kb) (quot (long kb) 1024)))

(defn- raw-series
  "ATTR's samples since SINCE-MS keeping exact nanosecond :t-ns, oldest first."
  [attr since-ms query]
  (->> (query {:find '[?v ?t] :since (ns-of since-ms) :where [['_ attr '?v '?t]]})
       (map (fn [{:keys [v t]}] {:t-ns (long t) :t (quot (long t) 1000000) :v v}))
       (sort-by :t-ns)
       vec))

(defn- floor-anchor
  "Return the greatest anchor timestamp in sorted vector ANCHORS with a <= T-NS
  (within max-diff-ns), or nil. obs-sampler always emits :obs/mem-avail-kb first
  for each sample, so every host and proc fact of that sample has t-ns >= its
  anchor and strictly < the next sample's anchor."
  [anchors t-ns max-diff-ns]
  (let [n (count anchors)]
    (when (pos? n)
      (loop [lo 0 hi (dec n) best -1]
        (if (> lo hi)
          (when (>= best 0)
            (let [anc (nth anchors best)]
              (when (<= (- t-ns anc) max-diff-ns) anc)))
          (let [mid (quot (+ lo hi) 2)
                a (nth anchors mid)]
            (if (<= a t-ns)
              (recur (inc mid) hi mid)
              (recur lo (dec mid) best))))))))

(defn- host-rows
  "Reconstruct host sample maps {:at ms, <attr-name> v ...} since SINCE-MS,
  anchored on each :obs/mem-avail-kb transaction timestamp (ns) using O(N + M)
  two-pointer merge over sorted anchors and sorted attribute series."
  [attrs since-ms query]
  (let [anchors (raw-series :obs/mem-avail-kb since-ms query)]
    (when (seq anchors)
      (let [anchor-ts (mapv :t-ns anchors)
            n-anc (count anchor-ts)
            max-diff-ns (ns-of sample-ms)
            init (reduce (fn [m {:keys [t-ns t v]}]
                           (assoc m t-ns {:at t :mem-avail-kb v}))
                         {}
                         anchors)
            by-t (reduce (fn [m a]
                           (if (= a :obs/mem-avail-kb)
                             m
                             (let [k (keyword (name a))
                                   series (raw-series a since-ms query)]
                               (loop [i 0 cur 0 m m]
                                 (if (>= i (count series))
                                   m
                                   (let [{:keys [t-ns v]} (nth series i)
                                         cur (loop [c cur]
                                               (let [nxt (inc c)]
                                                 (if (and (< nxt n-anc) (<= (nth anchor-ts nxt) t-ns))
                                                   (recur nxt)
                                                   c)))
                                         anc (nth anchor-ts cur)
                                         m (if (and (<= anc t-ns) (<= (- t-ns anc) max-diff-ns))
                                             (assoc m anc (assoc (get m anc) k v))
                                             m)]
                                     (recur (inc i) cur m)))))))
                         init
                         attrs)]
        (mapv by-t (dedupe anchor-ts))))))

(defn host-summary
  "obs.store/host-summary's map computed directly from :obs/* facts, or nil."
  ([since-ms] (host-summary since-ms q))
  ([since-ms query]
   (let [rows (host-rows [:obs/mem-avail-kb :obs/swap-used-kb :obs/cpu-pct :obs/load1
                          :obs/temp-max-c :obs/power-mw :obs/bat-pct
                          :obs/collector-ms :obs/collector-rss-kb]
                         since-ms query)]
     (when (seq rows)
       {:samples (count rows)
        :first-at (:at (first rows))
        :last-at (:at (peek rows))
        :mem-avail-min-mb (div-mb (min-vals (keep :mem-avail-kb rows)))
        :swap-max-mb (div-mb (max-vals (keep :swap-used-kb rows)))
        :cpu-mean-pct (round1 (avg-vals (keep :cpu-pct rows)))
        :cpu-max-pct (max-vals (keep :cpu-pct rows))
        :load1-max (max-vals (keep :load1 rows))
        :temp-max-c (max-vals (keep :temp-max-c rows))
        :power-mean-mw (some-> (avg-vals (keep :power-mw rows)) Math/round double)
        :power-max-mw (max-vals (keep :power-mw rows))
        :bat-min-pct (min-vals (keep :bat-pct rows))
        :bat-max-pct (max-vals (keep :bat-pct rows))
        :collector-mean-ms (round1 (avg-vals (keep :collector-ms rows)))
        :collector-rss-max-kb (max-vals (keep :collector-rss-kb rows))}))))

(defn host-series
  "obs.store/host-series's bucketed rows from :obs/* facts, or nil."
  ([since-ms bucket-ms] (host-series since-ms bucket-ms q))
  ([since-ms bucket-ms query]
   (let [rows (host-rows [:obs/cpu-pct :obs/mem-avail-kb :obs/swap-used-kb
                          :obs/temp-max-c :obs/power-mw :obs/bat-pct]
                         since-ms query)]
     (when (seq rows)
       (->> (group-by #(* bucket-ms (quot (:at %) bucket-ms)) rows)
            (sort-by key)
            (mapv (fn [[at rs]]
                    {:at at
                     :cpu-pct (round1 (avg-vals (keep :cpu-pct rs)))
                     :mem-avail-mb (div-mb (min-vals (keep :mem-avail-kb rs)))
                     :swap-mb (div-mb (max-vals (keep :swap-used-kb rs)))
                     :temp-c (max-vals (keep :temp-max-c rs))
                     :power-mw (some-> (avg-vals (keep :power-mw rs)) Math/round double)
                     :bat-pct (min-vals (keep :bat-pct rs))})))))))

(defn pressure-series
  "obs.store/pressure-series's bucketed rows from :obs/* facts, or nil."
  ([since-ms bucket-ms] (pressure-series since-ms bucket-ms q))
  ([since-ms bucket-ms query]
   (let [rows (host-rows [:obs/mem-avail-kb :obs/swap-used-kb :obs/zram-used-kb
                          :obs/swap-in-kb :obs/swap-out-kb :obs/majflt :obs/allocstall
                          :obs/scan-direct :obs/refault :obs/oom-kill
                          :obs/psi-some-ms :obs/psi-full-ms]
                         since-ms query)
         sum-k (fn [rs k] (let [vs (keep k rs)] (when (seq vs) (reduce + 0 vs))))]
     (when (seq rows)
       (->> (group-by #(* bucket-ms (quot (:at %) bucket-ms)) rows)
            (sort-by key)
            (mapv (fn [[at rs]]
                    {:at at
                     :avail-mb (div-mb (min-vals (keep :mem-avail-kb rs)))
                     :swap-mb (div-mb (max-vals (keep :swap-used-kb rs)))
                     :zram-ram-mb (div-mb (max-vals (keep :zram-used-kb rs)))
                     :swap-in-mb (div-mb (sum-k rs :swap-in-kb))
                     :swap-out-mb (div-mb (sum-k rs :swap-out-kb))
                     :majflt (sum-k rs :majflt)
                     :allocstall (sum-k rs :allocstall)
                     :scan-direct (sum-k rs :scan-direct)
                     :refault (sum-k rs :refault)
                     :oom-kill (sum-k rs :oom-kill)
                     :psi-some-s (some-> (sum-k rs :psi-some-ms) (/ 1000.0) round1)
                     :psi-full-s (some-> (sum-k rs :psi-full-ms) (/ 1000.0) round1)})))))))

(defn- sample-sums
  "SAMPLES ([{:t :v}], oldest first) as one point per sampling: processes that
  share a label each assert under it, so their values add up."
  [samples]
  (reduce (fn [acc {:keys [t v]}]
            (if (and (seq acc) (< (- t (:t (peek acc))) sample-ms))
              (update-in acc [(dec (count acc)) :v] + v)
              (conj acc {:t t :v v})))
          [] samples))

(defn- proc-sample-clusters
  "Group raw [{:name :t-ns :t :kb}] facts into per-(sample-anchor, name) totals:
  [{:at ms :name s :kb long :n int}], anchored on :obs/mem-avail-kb tx timestamps
  so rapid consecutive samples never merge their memory totals."
  [anchors rows]
  (let [anchor-ts (mapv :t-ns anchors)
        max-diff-ns (ns-of sample-ms)
        by-anchor (group-by #(or (floor-anchor anchor-ts (:t-ns %) max-diff-ns) (:t-ns %)) rows)]
    (for [[anc-ns rs] (sort-by key by-anchor)
          [nm nrs] (group-by :name rs)]
      {:at (quot anc-ns 1000000) :name nm :kb (reduce + 0 (map :kb nrs)) :n (count nrs)})))

(defn mem-top
  "obs.store/mem-top's rows from :proc/pss-kb facts (<= 47h), or nil."
  ([now-ms since-ms opts] (mem-top now-ms since-ms opts q))
  ([now-ms since-ms {:keys [by n label] :or {by :label n 15}} query]
   (when (<= (- now-ms since-ms) whole-ms)
     (let [anchors (raw-series :obs/mem-avail-kb since-ms query)]
       (when (seq anchors)
         (let [lbls (labels since-ms query)
               raw (for [{:keys [e v t]} (query {:find '[?e ?v ?t] :since (ns-of since-ms) :where '[[?e :proc/pss-kb ?v ?t]]})
                         :let [l (lbls e)]
                         :when l
                         :let [nm (if (= :group by) (first (str/split l #" ")) l)]
                         :when (or (nil? label) (= label nm))]
                     {:name nm :t-ns (long t) :t (quot (long t) 1000000) :kb (long v)})]
           (if (empty? raw)
             []
             (let [per (vec (proc-sample-clusters anchors raw))
                   last-at (apply max (map :at per))]
               (->> (group-by :name per)
                    (map (fn [[nm rs]]
                           (let [peak (apply max-key :kb rs)
                                 now-row (first (filter #(= last-at (:at %)) rs))]
                             {:name nm
                              :peak-mb (quot (:kb peak) 1024)
                              :mean-mb (long (quot (reduce + 0 (map :kb rs)) (* (count rs) 1024)))
                              :now-mb (when now-row (quot (:kb now-row) 1024))
                              :swap-peak-mb 0
                              :procs (apply max (map :n rs))
                              :peak-at (:at peak)})))
                    (sort-by (juxt (comp - :peak-mb) :name))
                    (take n)
                    vec)))))))))

(defn label-series
  "obs.store/label-series's bucketed rows from :proc/pss-kb facts (<= 47h), or nil."
  ([now-ms label since-ms bucket-ms] (label-series now-ms label since-ms bucket-ms q))
  ([now-ms label since-ms bucket-ms query]
   (when (<= (- now-ms since-ms) whole-ms)
     (let [anchors (raw-series :obs/mem-avail-kb since-ms query)]
       (when (seq anchors)
         (let [lbls (labels since-ms query)
               raw (for [{:keys [e v t]} (query {:find '[?e ?v ?t] :since (ns-of since-ms) :where '[[?e :proc/pss-kb ?v ?t]]})
                         :when (= label (lbls e))]
                     {:name label :t-ns (long t) :t (quot (long t) 1000000) :kb (long v)})]
           (if (empty? raw)
             []
             (->> (proc-sample-clusters anchors raw)
                  (group-by #(* bucket-ms (quot (:at %) bucket-ms)))
                  (sort-by key)
                  (mapv (fn [[at rs]]
                          {:at at
                           :peak-mb (quot (apply max (map :kb rs)) 1024)
                           :procs (apply max (map :n rs))}))))))))))

(defn- entity-samples [e attr since-ms query]
  (->> (query {:find '[?v ?t] :since (ns-of since-ms) :where [[e attr '?v '?t]]})
       (map (fn [{:keys [v t]}] {:t (quot t 1000000) :v v}))
       (sort-by :t)))

(defn proc-history
  "LABEL's {:pss-kb [{:t :v}] :cpu-ms [{:t :v}]} since SINCE-MS, summed over the
  processes that share the label; nil when no sample names it. Batches into 2
  attribute queries instead of 2*|es| N+1 queries and sorts once per series."
  ([label since-ms] (proc-history label since-ms q))
  ([label since-ms query]
   (when-let [es (seq (keep (fn [[e l]] (when (= l label) e)) (labels since-ms query)))]
     (let [es-set (set es)]
       (into {} (for [[k attr] {:pss-kb :proc/pss-kb :cpu-ms :proc/cpu-ms}]
                  [k (sample-sums
                      (->> (query {:find '[?e ?v ?t] :since (ns-of since-ms) :where [['?e attr '?v '?t]]})
                           (keep (fn [{:keys [e v t]}]
                                   (when (contains? es-set e)
                                     {:t (quot t 1000000) :v v})))
                           (sort-by :t)))]))))))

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

(def compiler-attrs
  [:malm/file :malm/fn :malm/mode
   :malm/ir-before :malm/ir-after :malm/code-bytes
   :malm/inlined-count :malm/not-inlined-count :malm/inlined :malm/not-inlined
   :malm/loops-vectorized :malm/loops-not-vectorized :malm/loops
   :malm/may-throw :malm/may-trap :malm/may-error
   :malm/allocates :malm/mutates :malm/syscall
   :malm/effect-witnesses :malm/verify])

(defn compiler-facts
  "Latest per-function Malm compiler facts from factd (:malm/* attributes) since
  SINCE-MS. Supports optional filters: :file (substring), :fn (substring),
  :effect (keyword/string e.g. :allocates, :syscall, :may-throw),
  :not-inlined? (only fns with un-inlined calls), :not-vectorized? (only fns
  with un-vectorized loops), and :n (limit)."
  ([since-ms opts] (compiler-facts since-ms opts q))
  ([since-ms {:keys [file effect not-inlined? not-vectorized? n] fn-filter :fn} query]
   (let [since-ns (when since-ms (ns-of since-ms))
         base-q (fn [attr]
                  (cond-> {:find '[?e ?v ?t] :where [['?e attr '?v '?t]]}
                    since-ns (assoc :since since-ns)))
         fn-rows (query (base-q :malm/fn))]
     (when (seq fn-rows)
       (let [by-e (atom {})]
         (doseq [attr compiler-attrs
                 :let [k (keyword (name attr))]
                 {:keys [e v t]} (query (base-q attr))
                 :let [t-ns (long t)]]
           (swap! by-e (fn [m]
                         (let [prev-t (get-in m [e ::ts k] Long/MIN_VALUE)]
                           (if (>= t-ns prev-t)
                             (-> m
                                 (assoc-in [e k] v)
                                 (assoc-in [e ::ts k] t-ns)
                                 (update-in [e :at] (fnil max 0) (quot t-ns 1000000)))
                             m)))))
         (let [eff-k (when effect (keyword (str/replace (name effect) "_" "-")))
               rows (->> (vals @by-e)
                         (map #(dissoc % ::ts))
                         (filter #(and (:fn %)
                                       (or (nil? file) (and (:file %) (str/includes? (:file %) file)))
                                       (or (nil? fn-filter) (str/includes? (:fn %) fn-filter))
                                       (or (nil? eff-k) (boolean (get % eff-k)))
                                       (or (not not-inlined?) (pos? (or (:not-inlined-count %) (count (:not-inlined %)) 0)))
                                       (or (not not-vectorized?) (pos? (or (:loops-not-vectorized %) 0)))))
                         (sort-by (juxt (comp - #(or (:code-bytes %) 0))
                                        (comp - #(or (:ir-after %) 0))
                                        :file :fn)))]
           (vec (if n (take n rows) rows))))))))
