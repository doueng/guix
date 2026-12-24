;; snabb.facts/q: joins and aggregates.
;;
;; The promise: a query answers the same whichever way its patterns are
;; joined, and that answer is the one its clauses mean. For random stores
;; (part sealed, part hot, with retractions, an entity forgotten, clocks that
;; run backwards) and random queries:
;;
;; - :join :nested, :hash and :auto give the same multiset of rows;
;; - that multiset is the one MODEL below gives: a query evaluated clause by
;;   clause over a plain vector of datoms, with Clojure's own =, compare and +'.
;;   The model leaves out :as-of and entities forgotten or tombstoned, which only the first
;;   half covers.
;;
;;   snabb facts_query.clj [SNABB DAEMON [SEED [TRIALS]]]  the property
;;   snabb facts_query.clj --reach                         the labels that 1000 runs miss
;;   snabb facts_query.clj --bench SNABB DAEMON            hash join against nested loop
;;
;; DAEMON is build/facts-daemon. The seed is fixed, so one commit
;; gives one answer; a soak passes a seed and more trials.
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.edn :as edn]
         '[clojure.java.io :as io]
         '[clojure.string :as str]
         '[clojure.test.check :as tc]
         '[clojure.test.check.generators :as gen]
         '[clojure.test.check.properties :as prop])

(def this-file *file*)

(defn logic-var? [x] (and (symbol? x) (str/starts-with? (name x) "?")))
(defn nan? [x] (and (double? x) (not (== x x))))
(defn same? [a b] (and (not (nan? a)) (= a b)))

(defn term [row t]
  (cond (= '_ t) ::unbound (logic-var? t) (get row t ::unbound) :else t))

(defn unify [row t v]
  (cond (nil? row) nil
        (= '_ t) row
        (and (logic-var? t) (not (contains? row t))) (assoc row t v)
        (same? (term row t) v) row))

(defn holds? [op a b]
  (cond (or (= ::unbound a) (= ::unbound b)) false
        (= '= op) (same? a b)
        (= 'not= op) (not (same? a b))
        (and (number? a) (number? b)) (({'< < '> > '<= <= '>= >=} op) (double a) (double b))
        (and (string? a) (string? b)) (({'< neg? '> pos? '<= (complement pos?) '>= (complement neg?)} op) (compare a b))
        :else false))

(defn clause-kind [c]
  (cond (not (seq? (first c))) :pattern
        (= 'near? (ffirst c)) :near
        (= 'optional (ffirst c)) :optional
        :else :pred))

(declare rows-of)

(defn step [datoms rows clause]
  (let [[op x y z] (when (seq? (first clause)) (first clause))]
    (case (clause-kind clause)
      :pred (filterv #(holds? op (term % x) (term % y)) rows)
      :near (filterv #(let [a (term % x) b (term % y)]
                        (and (not= ::unbound a) (not= ::unbound b) (<= (abs (- a b)) (* z 1000000))))
                     rows)
      :optional (vec (mapcat #(or (seq (rows-of datoms [%] (rest (first clause)))) [%]) rows))
      :pattern (let [[e a v t] clause]
                 (doseq [r rows :let [x (term r e)]]
                   (when-not (or (= ::unbound x) (number? x)) (throw (ex-info "an entity is a number" {}))))
                 (vec (for [r rows d datoms
                            :let [r (-> r (unify e (:e d)) (unify a (:a d)) (unify v (:v d)) (unify (or t '_) (:t d)))]
                            :when r]
                        r))))))

(defn rows-of [datoms rows clauses] (reduce (partial step datoms) rows clauses))

(defn best [op xs]
  (let [better? (fn [a b]
                  (if (and (number? a) (number? b))
                    (cond (nan? b) false
                          (nan? a) true
                          (== a b) (and (int? a) (double? b))
                          :else ((if (= 'min op) < >) a b))
                    ((if (= 'min op) neg? pos?) (compare a b))))]
    (reduce #(if (better? %2 %1) %2 %1) xs)))

(defn total
  "A sum that fits a long is one, though +' stays a BigInt once a sum on the
  way did not fit: else the order of the rows would show."
  [xs]
  (let [longs (reduce +' 0 (filter int? xs))
        longs (if (<= Long/MIN_VALUE longs Long/MAX_VALUE) (long longs) longs)
        others (remove int? xs)]
    (if (seq others) (+ (reduce + 0.0 others) (double longs)) longs)))

(defn aggregate [op xs]
  (let [xs (vec (remove nil? xs))]
    (cond (= 'count op) (count xs)
          (empty? xs) nil
          (= 'sum op) (total xs)
          :else (best op xs))))

(defn find-key [f]
  (if (seq? f) (keyword (str (first f) "-" (subs (name (second f)) 1))) (keyword (subs (name f) 1))))

(defn project [find rows]
  (let [plain (remove seq? find)
        group-key (fn [r] (mapv #(let [v (get r %)] (if (nan? v) (Object.) v)) plain))]
    (if (= find plain)
      (mapv (fn [r] (into {} (map (juxt find-key #(get r %))) find)) rows)
      (vec (for [g (vals (group-by group-key rows))]
             (into {} (for [f find]
                        [(find-key f) (if (seq? f)
                                        (aggregate (first f) (map #(get % (second f)) g))
                                        (get (first g) f))])))))))

(defn visible [datoms {:keys [since until]}]
  (filterv #(and (= :assert (:op %)) (<= (or since 0) (:t %)) (or (nil? until) (<= (:t %) until))) datoms))

(defn printed
  "A multiset of rows, printed: 1 and 1.0 differ, NaN is itself. Which of the
  equal 0.0 and -0.0 stands for both is left to the engine."
  [rows]
  (frequencies (map #(str/replace (pr-str (into (sorted-map) %)) "-0.0" "0.0") rows)))

(defn attempt [f] (try (printed (f)) (catch Exception _ :error)))

(declare vars-of)

(defn model
  "What Q means. An aggregate of a variable that :where never names is an error,
  where a plain one is nil."
  [datoms q]
  (if (every? (set (vars-of (:where q))) (map second (filter seq? (:find q))))
    (attempt #(project (:find q) (rows-of (visible datoms q) [{}] (:where q))))
    :error))

(def values
  "Pairs that are equal, or nearly: 1 and 1.0, 0.0 and -0.0, longs a double
  cannot tell apart, longs whose sum leaves a long. 1, 2 and 3 are entities."
  [0 1 2 3 -1 1.0 1.5 -2.5 0.0 -0.0 ##NaN 9007199254740992 9007199254740993 9.007199254740992E15
   Long/MAX_VALUE Long/MIN_VALUE "" "a" "b" :k/x :k/y true false nil [1] [1 2]])

(def numbers (filterv number? values))
(def attrs [:test/a :test/b :test/c])
(def ms 1000000)

(defn subset [xs] (gen/fmap #(vec (distinct %)) (gen/vector (gen/elements xs) 1 5)))

(defn gen-datoms [vals]
  (gen/let [n (gen/frequency [[1 (gen/choose 0 3)] [4 (gen/choose 4 25)] [1 (gen/choose 26 120)]])
            es (gen/choose 1 6)
            retracts (gen/elements [0 0 1 5])
            back (gen/elements [0 0 3])
            raw (gen/vector (gen/tuple (gen/choose 1 es) (gen/elements attrs) (gen/elements vals)
                                       (gen/choose 0 3) (gen/choose 0 9) (gen/choose 0 9))
                            n)]
    (vec (first (reduce (fn [[out t] [e a v dt r b]]
                          (let [t (+ t dt)]
                            [(conj out {:e e :a a :v v :op (if (< r retracts) :retract :assert)
                                        :t (* ms (if (< b back) (max 1 (- t 5)) t))})
                             t]))
                        [[] 10] raw)))))

(defn gen-pattern [vals]
  (gen/let [e (gen/frequency [[8 (gen/elements '[?e ?e ?f])] [1 (gen/choose 1 4)] [1 (gen/return '_)] [1 (gen/return '?v)]])
            a (gen/frequency [[8 (gen/elements attrs)] [2 (gen/elements '[?a ?a ?b])]])
            v (gen/frequency [[8 (gen/elements '[?v ?w ?x])] [2 (gen/elements '[?e ?f])] [2 (gen/elements vals)] [1 (gen/return '_)]])
            t (gen/frequency [[4 (gen/return nil)] [4 (gen/elements '[?t ?u])] [1 (gen/return '_)]])]
    (cond-> [e a v] t (conj t))))

(defn gen-pred [vals]
  (gen/let [op (gen/elements '[< > <= >= = not=])
            v (gen/elements '[?v ?w ?x])
            other (gen/frequency [[4 (gen/elements vals)] [2 (gen/elements numbers)]
                                  [1 (gen/return (if (= '?v v) '?w '?v))]])]
    [(list op v other)]))

(def gen-near
  "A second clock beside the first, and how far apart they may be."
  (gen/fmap (fn [[e a v n order]] [[e a v '?u] [(list* 'near? (concat order [n]))]])
            (gen/tuple (gen/elements '[?e ?f _]) (gen/elements attrs) (gen/elements '[?w ?x _])
                       (gen/elements [0 1 2 10 1000]) (gen/elements '[[?t ?u] [?u ?t]]))))

(defn gen-clauses [vals]
  (gen/let [weights (gen/vector (gen/choose 0 3) 3)
            n (gen/choose 0 4)
            head (gen/frequency [[1 (gen-pattern vals)] [1 (gen/fmap #(conj (vec (take 3 %)) '?t) (gen-pattern vals))]])
            more (gen/vector (gen/frequency [[4 (gen/fmap vector (gen-pattern vals))]
                                             [(inc (weights 0)) (gen/tuple (gen-pattern vals) (gen-pred vals))]
                                             [(weights 1) gen-near]
                                             [(weights 2) (gen/fmap (fn [cs] [[(list* 'optional cs)]])
                                                                    (gen/one-of [(gen/tuple (gen-pattern vals))
                                                                                 (gen/tuple (gen-pattern vals) (gen-pred vals))
                                                                                 (gen/fmap (fn [a] [['?e a '?o]]) (gen/elements attrs))
                                                                                 gen-near]))]])
                             n)]
    (into [head] (apply concat more))))

(defn vars-of [clauses] (vec (distinct (filter logic-var? (flatten (map #(map (fn [x] (if (seq? x) (tree-seq coll? seq x) x)) %) clauses))))))

(def max-rows
  "Patterns that share no variable multiply; a clause that passes this is left out."
  400)

(defn trim [datoms clauses]
  (loop [kept [] rows [{}] [c & more] clauses]
    (if (nil? c)
      kept
      (let [next (try (step datoms rows c) (catch Exception _ ::error))]
        (cond (= ::error next) (conj kept c)
              (> (count next) max-rows) (recur kept rows more)
              :else (recur (conj kept c) next more))))))

(defn gen-shape
  "The :where, and what :find must hold: anything, or a shape that chance alone
  reaches too seldom."
  [vals]
  (gen/let [a (gen/elements attrs)
            b (gen/elements (remove #{a} attrs))
            clauses (gen-clauses vals)
            near gen-near
            pred (gen-pred vals)
            as-of (gen/choose 10 100)]
    (gen/frequency [[5 (gen/return {:clauses clauses})]
                    [2 (gen/return {:clauses [['?e a '?v]] :must-find '[(sum ?v)]})]
                    [3 (gen/return {:clauses [['?e a '?v] [(list 'optional ['?e b '?o])]] :must-find '[?o]})]
                    [2 (gen/return {:clauses (into [['?e a '?v '?t]] near)})]
                    [2 (gen/return {:clauses [['?e a '?v] ['?e b '?w] pred]})]
                    [1 (gen/return {:clauses [['?e a '?v] ['?e b '?w]] :at as-of})]])))

(defn gen-query [datoms vals]
  (gen/let [{:keys [clauses must-find at]} (gen-shape vals)
            since (gen/frequency [[3 (gen/return nil)] [1 (gen/choose 0 60)]])
            until (gen/frequency [[3 (gen/return nil)] [1 (gen/choose 5 200)]])
            as-of (gen/frequency [[4 (gen/return nil)] [1 (gen/choose 5 100)]])
            picks (gen/vector (gen/tuple (gen/elements [nil nil 'count 'min 'max 'sum]) gen/nat) 1 4)]
    (let [q (cond-> {} since (assoc :since (* ms since)) until (assoc :until (* ms until)) (or at as-of) (assoc :as-of (* ms (or at as-of))))
          where (trim (visible datoms (dissoc q :as-of)) clauses)
          where (if (seq where) where [(first clauses)])
          vs (vars-of where)
          find (when (seq vs)
                 (vec (distinct (concat must-find
                                        (for [[op i] picks :let [v (nth vs (mod i (count vs)))]] (if op (list op v) v))))))]
      (assoc q :where where :find (or find [])))))

(defn gen-aim
  "Datoms, of entities no other datom has, and a query that together reach what
  random ones seldom do. Added to a random case, so that a fixed share of the
  cases reaches each, whatever else they hold."
  [vals]
  (gen/let [[a b] (gen/shuffle attrs)
            v (gen/elements vals)
            word (gen/elements ["a" nil :k/x])
            past (gen/elements [1 Long/MAX_VALUE])
            tie (gen/shuffle [2 2.0])
            [low high] (gen/elements [[-2 -1.5] [-2.5 -1.5] [-3 -2.5]])
            [over under] (gen/elements '[[> <] [>= <=]])
            extreme (gen/elements '[min max])
            tombstone (gen/fmap (partial zipmap [:t :sealed]) (gen/tuple (gen/choose 1 40) gen/boolean))]
    (gen/elements
     [{:plant [[8 a v] [8 b word] [9 a v]]
       :query {:find '[?e ?v] :where [['?e a '?v] [(list 'optional ['?e b '?f])] ['?f a '?v]]}}
      {:plant [[8 a v] [8 b v]] :tombstone (assoc tombstone :e 8)
       :query {:find '[?e ?v ?w] :where [['?e a '?v] ['?e b '?w]]}}
      {:plant [[8 a nil] [8 a v]] :query {:find '[(count ?v)] :where [['?e a '?v]]}}
      {:plant [[8 a Long/MAX_VALUE] [8 a past]] :query {:find '[(sum ?v)] :where [[8 a '?v]]}}
      {:plant (mapv #(vector 8 a %) tie) :query {:find [(list extreme '?v)] :where [[8 a '?v]]}}
      {:plant [[8 a high] [8 a (- high)]]
       :queries [{:find '[?v] :where [['?e a '?v] [(list over '?v low)]]}
                 {:find '[?v] :where [['?e a '?v] [(list under '?v (- low))]]}]}])))

(def gen-case
  (gen/let [some-vals (gen/frequency [[1 (subset values)] [1 (subset numbers)]
                                      [2 (gen/elements [[Long/MAX_VALUE Long/MIN_VALUE 1] [Long/MAX_VALUE 1] [Long/MAX_VALUE]
                                                        [1 1.5] [2 1.0 0.0 ##NaN] [nil 1 2] [1 1.0 2 2.0] [-2.5 -1.5 -2 -1 1]])]])
            aim (gen/frequency [[1 (gen/return nil)] [3 (gen-aim some-vals)]])
            datoms (gen/fmap (partial into (vec (map-indexed (fn [i [e a v]] {:e e :a a :v v :op :assert :t (* ms (inc i))}) (:plant aim))))
                             (gen-datoms some-vals))
            cuts (gen/vector (gen/tuple gen/nat gen/boolean) 0 4)
            forget (if aim (gen/return nil) (gen/one-of [(gen/return nil) (gen/choose 1 3)]))
            queries (gen/vector (gen-query datoms some-vals) 2 6)]
    {:datoms datoms :forget forget :tombstone (:tombstone aim)
     :queries (into queries (or (:queries aim) (some-> (:query aim) vector)))
     :cuts (into (sorted-map) (map (fn [[i seal?]] [(mod i (inc (count datoms))) seal?])) cuts)}))

(defn commands
  "The case's datoms as commits, with a seal at each cut that asks for one.
  A tombstone alone is what a reader sees of a forget that is under way; a
  finished one leaves neither the entity nor its tombstone."
  [{:keys [datoms cuts forget tombstone]}]
  (let [n (count datoms)
        bounds (concat (filter #(< 0 % n) (keys cuts)) [n])
        commits (mapcat (fn [from to] (cond-> [[:commit (subvec datoms from to)]] (get cuts to) (conj [:seal])))
                        (cons 0 bounds) bounds)]
    (cond-> (vec (when (pos? n) commits))
      tombstone (conj [:commit [{:e (:e tombstone) :a :facts/tombstone :v true :op :tombstone :t (* ms (:t tombstone))}]])
      (:sealed tombstone) (conj [:seal])
      (and forget (pos? n)) (conj [:forget forget]))))

(defn patterns [q] (filter #(= :pattern (clause-kind %)) (:where q)))

(defn entity-bound-in-some?
  "Whether an optional clause leaves the entity of the pattern after it unbound
  in some rows and in others no number: an error only a lookup per row sees."
  [datoms {[p o then] :where}]
  (when (and then (= [:pattern :optional :pattern] (map clause-kind [p o then])) (logic-var? (first then)))
    (let [found (map #(term % (first then)) (try (rows-of datoms [{}] [p o]) (catch Exception _ nil)))]
      (and (some #{::unbound} found) (some #(not (or (= ::unbound %) (number? %))) found)))))

(defn reach
  "The states a case visits that the promise is about, found by the model alone."
  [{:keys [datoms queries forget tombstone] :as c}]
  (into (cond-> #{}
          (some #(= :retract (:op %)) datoms) (conj :retraction)
          (not= (map :t datoms) (sort (map :t datoms))) (conj :clock-back)
          (and forget (some #(= forget (:e %)) datoms)) (conj :forgotten)
          (let [cs (commands (dissoc c :tombstone :forget))] (and (some #{[:seal]} cs) (= :commit (first (peek cs))))) (conj :sealed-and-hot))
        (mapcat
         (fn [q]
           (let [seen (visible datoms q)
                 [rows answer] (try (let [rows (rows-of seen [{}] (:where q))] [rows (project (:find q) rows)])
                                    (catch Exception _ nil))
                 kinds (set (map clause-kind (:where q)))
                 aggs (filter seq? (:find q))
                 plain (remove seq? (:find q))
                 values-of (fn [v] (keep #(get % v) rows))
                 [[_ a v] second-clause] (:where q)
                 [than than-v bound] (when (and second-clause (= :pred (clause-kind second-clause))) (first second-clause))]
             (cond->>
               (cond
                 (nil? rows) (cond-> [:error] (and (not (:as-of q)) (entity-bound-in-some? seen q)) (conj :entity-bound-in-some))
                 (:as-of q) (when (and (seq rows) (next (patterns q))) [:as-of-join])
                 :else
                 (concat
                  (when (and (seq rows) (some #(> (val %) 1) (frequencies (mapcat #(distinct (filter logic-var? %)) (patterns q))))) [:join])
                  (when (next rows) (keep {:near :near :pred :pred} kinds))
                  (when (and tombstone (some #(= (:e tombstone) (get % '?e)) rows) (<= (* ms (:t tombstone)) (or (:until q) Long/MAX_VALUE))
                             (next (filter #(= '?e (first %)) (patterns q))))
                    [:joins-tombstoned])
                  (when (and (keyword? a) (= v than-v) (number? bound))
                    (let [doubles (filter double? (values-of v))]
                      (cond (and ('#{> >=} than) (some neg? doubles)) [:range-of-negative-doubles]
                            (and ('#{< <=} than) (some pos? doubles)) [:range-of-positive-doubles])))
                  (when (some (fn [[op v]] (and (= 'count op) (some #(and (contains? % v) (nil? (get % v))) rows))) aggs) [:counts-past-nil])
                  (when (and (:optional kinds) (> (count (distinct (map count rows))) 1)) [:optional-misses-some])
                  (when (and (seq aggs) (empty? rows)) [:aggregate-of-nothing])
                  (when (and (seq aggs) (next plain) (next answer)) [:groups-by-two])
                  (mapcat (fn [[op v]]
                            (let [xs (values-of v)]
                              (when (next xs)
                                (cond-> [(keyword op)]
                                  (and ('#{min max} op) (every? number? xs)
                                       (let [b (best op xs)] (and (some #(and (== b %) (double? %)) xs) (int? b))))
                                  (conj :long-ties-double)
                                  (and (= 'sum op) (every? number? xs) (some int? xs) (some double? xs)) (conj :mixed-sum)
                                  (and (= 'sum op) (every? int? xs) (not (int? (total xs)))) (conj :sum-past-long)))))
                          aggs)))
               ;; Without the model's answer, all three joins could be wrong alike.
               (or forget tombstone) (filter #{:joins-tombstoned :as-of-join}))))
         queries)))

(def reach-labels
  #{:retraction :clock-back :forgotten :sealed-and-hot :error :as-of-join :join :near :pred :optional-misses-some
    :entity-bound-in-some :joins-tombstoned :range-of-negative-doubles :range-of-positive-doubles :counts-past-nil :long-ties-double
    :aggregate-of-nothing :groups-by-two :count :min :max :sum :mixed-sum :sum-past-long})

(defn wait-ready
  "The daemon's socket file exists before it listens, so only its ready line
  says that a write will be answered."
  [daemon]
  (let [rd (io/reader (:out daemon))
        line (deref (future (.readLine rd)) 30000 ::timeout)]
    (when-not (= "factd: ready" line) (throw (ex-info "the daemon did not get ready" {:line line})))))

(defn with-store [daemon-bin f]
  (let [root (str (fs/create-temp-dir {:prefix "snabb-facts-query-"}))
        dir (str root "/state")
        run (str root "/run")]
    (fs/create-dirs dir)
    (fs/create-dirs run)
    (let [daemon (p/process [daemon-bin "serve"] {:extra-env {"VIRKE_FACTS_DIR" dir "VIRKE_FACTS_RUNTIME_DIR" run
                                                               "TEST_PRODUCER_CLOCK" "1"}
                                                  :err (io/file root "daemon.log")})]
      (try (wait-ready daemon)
           (f {:root root :dir dir :sock (str run "/factd.sock")})
           (finally (p/destroy daemon) @daemon (fs/delete-tree root))))))

(defn commit! [sock cmds]
  (doseq [[op x] cmds]
    (case op
      :commit (snabb.facts/emit-sync! sock x)
      :seal (snabb.facts/seal! sock)
      :forget (snabb.facts/forget! sock x))))

(defn run-child
  "In the snabb under test: commits the case, then prints each query's rows by :join."
  [dir sock case-file]
  (let [{:keys [cmds queries]} (edn/read-string (slurp case-file))]
    (commit! sock cmds)
    (let [h (snabb.facts/open dir)]
      (prn (vec (for [q queries]
                  (into {} (for [j [:nested :hash :auto]] [j (attempt #(snabb.facts/q h (assoc q :join j)))]))))))))

(defn child
  "A small collector budget makes collections land inside the queries."
  [snabb & args]
  (let [r @(p/process (into [snabb this-file] args) {:extra-env {"FBB_GC_BUDGET_KB" "64"} :out :string :err :string})]
    (if (zero? (:exit r))
      (edn/read-string (:out r))
      {:exit (:exit r) :err (subs (:err r) 0 (min 1500 (count (:err r))))})))

(defn wrong
  "The queries of a case whose answers differ from each other or the model."
  [snabb daemon c]
  (let [got (with-store daemon
              (fn [{:keys [root dir sock]}]
                (let [f (str root "/case.edn")]
                  (spit f (pr-str {:cmds (commands c) :queries (:queries c)}))
                  (child snabb "--child" dir sock f))))]
    (if (map? got)
      [got]
      (vec (for [[q by-join] (map vector (:queries c) got)
                 :let [want (when-not (or (:as-of q) (:forget c) (:tombstone c)) (model (:datoms c) q))
                       answers (cond-> by-join want (assoc :model want))]
                 :when (not (apply = (vals answers)))]
             {:query q :answers answers})))))

(defn without-runs
  "XS without the runs, longest first, that FAILS? does without. test.check
  would redraw what gen/let made from what it shrinks."
  [fails? xs]
  (loop [xs (vec xs) n (max 1 (quot (count xs) 2))]
    (if-let [ys (some #(let [ys (into (subvec xs 0 %) (subvec xs (min (count xs) (+ % n))))] (when (fails? ys) ys))
                      (range 0 (count xs) n))]
      (recur ys (max 1 (min n (count ys))))
      (if (= 1 n) xs (recur xs (quot n 2))))))

(defn smallest [snabb daemon c]
  (let [fails? #(seq (wrong snabb daemon %))
        c (or (first (filter fails? (map #(assoc c :queries [%]) (:queries c)))) c)
        c (assoc c :datoms (without-runs #(fails? (assoc c :datoms %)) (:datoms c)))
        c (assoc c :queries [(update (first (:queries c)) :where
                                     (fn [w] (without-runs #(and (seq %) (fails? (assoc-in c [:queries 0 :where] %))) w)))])]
    {:case c :wrong (wrong snabb daemon c)}))

(def trials 80)

(defn check [snabb daemon seed trials]
  (let [reached (atom #{})
        r (tc/quick-check trials
                          (prop/for-all [c (gen/no-shrink gen-case)]
                            (swap! reached into (reach c))
                            (empty? (wrong snabb daemon c)))
                          :seed seed :max-size 60)
        missed (vec (sort (remove @reached reach-labels)))
        ok (and (true? (:pass? r)) (empty? missed))]
    (println (if ok "ok  " "FAIL") "snabb.facts/q answers as its clauses mean, however it joins"
             (pr-str (cond-> {:seed seed :trials (:num-tests r)}
                       (and (:pass? r) (seq missed)) (assoc :unreached missed)
                       (not (:pass? r)) (merge (smallest snabb daemon (first (:fail r)))))))
    ok))

(defn reach-misses
  "How many of 1000 runs miss each label; needs no store."
  []
  (let [runs (for [seed (range 1000)]
               (let [reached (atom #{})]
                 (tc/quick-check trials (prop/for-all [c (gen/no-shrink gen-case)] (swap! reached into (reach c)) true)
                                 :seed seed :max-size 60)
                 @reached))
        n (frequencies (mapcat #(remove % reach-labels) runs))]
    (prn (into (sorted-map) (map #(vector % (get n % 0))) reach-labels))))

(defn bench-child
  "Milliseconds, best of 3, of samples joined to their entity's label."
  [dir sock rows entities seal]
  (let [rows (parse-long rows) entities (parse-long entities)]
    (doseq [b (partition-all 2000 (concat (for [e (range entities)] {:e e :a :b/label :v (str "l" e) :t 1})
                                          (for [i (range rows)] {:e (mod (* i 7919) entities) :a :b/ms :v i :t (+ 2 i)})))]
      (snabb.facts/emit-sync! sock (vec b)))
    (when (= "seal" seal) (snabb.facts/seal! sock))
    (let [h (snabb.facts/open dir)
          q '{:find [?l (sum ?ms)] :where [[?e :b/ms ?ms] [?e :b/label ?l]]}
          timed (fn [j] (apply min (for [_ (range 3)]
                                     (let [t (System/nanoTime)]
                                       (snabb.facts/q h (assoc q :join j))
                                       (/ (- (System/nanoTime) t) 1e6)))))]
      (prn {:rows rows :entities entities :store (keyword (if (= "seal" seal) "sealed" "hot"))
            :nested-ms (timed :nested) :hash-ms (timed :hash) :auto-ms (timed :auto)}))))

(defn bench [snabb daemon]
  (doseq [[rows entities] [[100 10] [1000 100] [10000 1000] [10000 10]] seal ["hot" "seal"]]
    (with-store daemon
      (fn [{:keys [dir sock]}]
        (println (str/trim (:out (p/shell {:out :string} snabb this-file "--bench-child" dir sock (str rows) (str entities) seal))))))))

(let [[a b c d e f] *command-line-args*
      env #(System/getenv %)]
  (case a
    "--child" (run-child b c d)
    "--bench-child" (bench-child b c d e f)
    "--reach" (reach-misses)
    "--bench" (bench b c)
    (let [snabb (or a (env "SNABB_UNDER_TEST"))
          daemon (or b (env "FACTS_DAEMON"))]
      (System/exit (if (check snabb daemon (if c (parse-long c) 863) (if d (parse-long d) trials)) 0 1)))))
