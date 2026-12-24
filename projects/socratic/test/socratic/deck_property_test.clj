(ns socratic.deck-property-test
  "Property tests for socratic.deck: queue membership/ordering/caps/filtering,
  day-start laws, new-today, forecast, true-retention, counts, reviews-per-day,
  and add-logs."
  (:require [clojure.test :refer [deftest is]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [socratic.deck :as deck]
            [socratic.gens.deck :as g]
            [socratic.spec :refer [defspec reached!]]))

(defn- live?
  "Independent oracle for active cards (does not call deck/active?)."
  [c]
  (and (not (:deleted c)) (not (:suspended c))))

(defn- eff-state [d cid]
  (or (get-in d [:mem cid :state]) 0))

(defn- eff-due [d cid]
  (or (get-in d [:mem cid :due]) (get-in d [:cards cid :created-at])))

(defn- eff-offset [d]
  (or (:offset-min d) 0))

(defn- eff-new-per-day [d]
  (or (:new-per-day d) 20))

(defn- ref-new-today [logs-by-card now offset-min]
  (let [d0 (g/ref-day-start now offset-min)
        d1 (+ d0 deck/day-ms)]
    (count (filter (fn [[_ ls]]
                     (when (seq ls)
                       (let [first-at (apply min (map :at ls))]
                         (and (>= first-at d0) (< first-at d1)))))
                   logs-by-card))))

(defspec queue-excludes-inactive-and-duplicates 200
  {:reach #{:suspended :deleted :both-flags :missing-mem :nil-state}}
  (prop/for-all [d g/gen-deck]
    (let [q (deck/queue d)
          cards (:cards d)]
      (doseq [[id c] cards]
        (reached! :suspended (and (:suspended c) (not (:deleted c))))
        (reached! :deleted (and (:deleted c) (not (:suspended c))))
        (reached! :both-flags (and (:suspended c) (:deleted c)))
        (reached! :missing-mem (not (contains? (:mem d) id)))
        (reached! :nil-state (and (contains? (:mem d) id) (nil? (get-in d [:mem id :state])))))
      (and (= (count q) (count (distinct q)))
           (every? #(and (contains? cards %) (live? (cards %))) q)))))

(defspec queue-exact-due-membership-and-tier-order 250
  {:reach #{:learning :relearning :review :new :due-tie :boundary-due-eq :boundary-due-plus1}}
  (prop/for-all [d g/gen-deck]
    (let [q (deck/queue d)
          subj (:subject d)
          in-scope? (fn [c] (and (live? c) (or (nil? subj) (= subj (:subject c)))))
          scoped (filter in-scope? (vals (:cards d)))
          due-learning (->> scoped
                            (filter #(#{1 3} (eff-state d (:id %))))
                            (filter #(<= (eff-due d (:id %)) (:now d)))
                            (sort-by (juxt #(eff-due d (:id %)) :id))
                            (map :id))
          due-review (->> scoped
                          (filter #(= 2 (eff-state d (:id %))))
                          (filter #(<= (eff-due d (:id %)) (:now d)))
                          (sort-by (juxt #(eff-due d (:id %)) :id))
                          (map :id))
          q-non-new (vec (remove #(zero? (eff-state d %)) q))
          rank #(case (eff-state d %) (1 3) 0 2 1 0 2)
          ranks (map rank q)]
      (doseq [c scoped]
        (let [st (eff-state d (:id c))
              due (eff-due d (:id c))]
          (reached! :learning (and (= 1 st) (<= due (:now d))))
          (reached! :relearning (and (= 3 st) (<= due (:now d))))
          (reached! :review (and (= 2 st) (<= due (:now d))))
          (reached! :new (= 0 st))
          (reached! :boundary-due-eq (and (pos? st) (= due (:now d))))
          (reached! :boundary-due-plus1 (and (pos? st) (= due (inc (:now d)))))))
      (let [review-dues (map #(eff-due d %) due-review)
            learn-dues (map #(eff-due d %) due-learning)]
        (reached! :due-tie (or (< (count (distinct review-dues)) (count review-dues))
                               (< (count (distinct learn-dues)) (count learn-dues)))))
      (and (= q-non-new (vec (concat due-learning due-review)))
           (= ranks (sort ranks))))))

(defspec queue-new-card-cap-and-oldest-first 250
  {:reach #{:capped :uncapped :zero-room :created-at-tie :default-new-per-day :nil-new-per-day}}
  (prop/for-all [d g/gen-deck]
    (let [q (deck/queue d)
          subj (:subject d)
          live-new (->> (vals (:cards d))
                        (filter #(and (live? %)
                                      (or (nil? subj) (= subj (:subject %)))
                                      (zero? (eff-state d (:id %)))))
                        (sort-by (juxt :created-at :id)))
          today (ref-new-today (:logs-by-card d) (:now d) (eff-offset d))
          room (max 0 (- (eff-new-per-day d) today))
          expected-new (mapv :id (take room live-new))
          actual-new (vec (filter #(zero? (eff-state d %)) q))]
      (reached! :capped (> (count live-new) room))
      (reached! :uncapped (and (pos? (count live-new)) (<= (count live-new) room)))
      (reached! :zero-room (zero? room))
      (reached! :created-at-tie (< (count (distinct (map :created-at live-new))) (count live-new)))
      (reached! :default-new-per-day (not (contains? d :new-per-day)))
      (reached! :nil-new-per-day (and (contains? d :new-per-day) (nil? (:new-per-day d))))
      (= actual-new expected-new))))

(defspec queue-subject-filter 200
  {:reach #{:filtered :unfiltered :empty-subject}}
  (prop/for-all [d g/gen-deck]
    (let [q (deck/queue d)
          subj (:subject d)]
      (reached! :filtered (and (some? subj) (seq q)))
      (reached! :unfiltered (and (nil? subj) (seq q)))
      (reached! :empty-subject (and (= subj "unmatched-subject") (empty? q)))
      (if (nil? subj)
        true
        (every? #(= subj (get-in d [:cards % :subject])) q)))))

(defspec day-start-laws 300
  {:reach #{:negative-local :half-hour-offset :boundary :nil-offset}}
  (prop/for-all [[offset-min t] (gen/let [o g/gen-offset-min
                                          t (g/gen-now-for o)]
                                  [o t])
                 k (gen/choose -10 10)]
    (let [off (or offset-min 0)
          shift (- (* off 60000) (* 4 3600000))
          local (+ t shift)
          d (deck/day-start t offset-min)]
      (reached! :negative-local (neg? local))
      (reached! :half-hour-offset (not (zero? (mod off 60))))
      (reached! :nil-offset (nil? offset-min))
      (reached! :boundary (= t d))
      (and (<= d t)
           (< t (+ d deck/day-ms))
           (zero? (mod (+ d shift) deck/day-ms))
           (= d (deck/day-start d offset-min))
           (= (+ d (* k deck/day-ms)) (deck/day-start (+ t (* k deck/day-ms)) offset-min))
           (= (- d deck/day-ms) (deck/day-start (dec d) offset-min))
           (= d (deck/day-start (+ d (dec deck/day-ms)) offset-min))
           (= (+ d deck/day-ms) (deck/day-start (+ d deck/day-ms) offset-min))))))

(defspec new-today-bounds-and-unsorted-logs 250
  {:reach #{:empty-logs :multi-log-unsorted :future-log :boundary-start :boundary-end}}
  (prop/for-all [[offset-min now entries]
                 (gen/let [offset-min g/gen-offset-min
                           now (g/gen-now-for offset-min)
                           entries (gen/vector (g/gen-card-logs now (g/ref-day-start now offset-min)) 0 18)]
                   [offset-min now entries])]
    (let [d0 (g/ref-day-start now offset-min)
          d1 (+ d0 deck/day-ms)
          logs-by-card (into {}
                             (map-indexed
                              (fn [i ls]
                                [(str "c" i)
                                 (vec (map-indexed #(assoc %2 :id (str "l" i "-" %1)) ls))])
                              entries))
          shuffled (into {} (map (fn [[k v]] [k (vec (reverse v))]) logs-by-card))
          expected (ref-new-today logs-by-card now offset-min)]
      (doseq [ls (vals logs-by-card)]
        (reached! :empty-logs (empty? ls))
        (when (seq ls)
          (let [ats (map :at ls)
                first-at (apply min ats)]
            (reached! :multi-log-unsorted (and (> (count ls) 1) (not (apply <= ats))))
            (reached! :future-log (>= first-at d1))
            (reached! :boundary-start (or (= first-at d0) (= first-at (dec d0))))
            (reached! :boundary-end (or (= first-at d1) (= first-at (dec d1)))))))
      (and (= expected (deck/new-today logs-by-card now offset-min))
           (= expected (deck/new-today shuffled now offset-min))))))

(defspec forecast-buckets-and-totals 200
  {:reach #{:overdue :today :future-day :beyond-horizon :inactive-excluded :nil-state}}
  (prop/for-all [d g/gen-deck
                 n (gen/choose 0 14)]
    (let [d0 (g/ref-day-start (:now d) (eff-offset d))
          res (deck/forecast d n)
          eligible (for [[id c] (:cards d)
                         :when (live? c)
                         :let [m (get (:mem d) id)]
                         :when (and m (pos? (or (:state m) 0)))]
                     (max 0 (Math/floorDiv (long (- (:due m) d0)) (long deck/day-ms))))
          expected (mapv (fn [day] (count (filter #(= day %) eligible))) (range n))]
      (doseq [[id c] (:cards d)]
        (let [m (get (:mem d) id)]
          (reached! :inactive-excluded (and (not (live? c)) m (pos? (or (:state m) 0))))
          (reached! :nil-state (and m (nil? (:state m))))
          (when (and (live? c) m (pos? (or (:state m) 0)))
            (let [k (Math/floorDiv (long (- (:due m) d0)) (long deck/day-ms))]
              (reached! :overdue (neg? k))
              (reached! :today (zero? k))
              (reached! :future-day (and (pos? k) (< k n)))
              (reached! :beyond-horizon (>= k n))))))
      (and (= n (count res))
           (every? #(and (int? %) (not (neg? %))) res)
           (= expected res)))))

(defspec true-retention-bounds-and-window 200
  {:reach #{:empty :all-pass :some-fail :future-excluded :old-excluded :non-review-excluded}}
  (prop/for-all [{:keys [input days]} g/gen-retention-input]
    (let [{:keys [logs-by-card states-before now]} input
          from (- now (* days deck/day-ms))
          {:keys [n passed rate]} (deck/true-retention input days)
          pairs (for [[cid ls] logs-by-card
                      [l st] (map vector ls (get states-before cid))]
                  [l st])
          in-win (filter (fn [[l st]] (and (= 2 st) (>= (:at l) from) (<= (:at l) now))) pairs)
          exp-n (count in-win)
          exp-passed (count (remove (fn [[l _]] (= 1 (:rating l))) in-win))]
      (doseq [[l st] pairs]
        (reached! :future-excluded (and (= 2 st) (> (:at l) now)))
        (reached! :old-excluded (and (= 2 st) (< (:at l) from)))
        (reached! :non-review-excluded (and (not= 2 st) (>= (:at l) from) (<= (:at l) now))))
      (reached! :empty (zero? exp-n))
      (reached! :all-pass (and (pos? exp-n) (= exp-passed exp-n)))
      (reached! :some-fail (and (pos? exp-n) (< exp-passed exp-n)))
      (and (= n exp-n)
           (= passed exp-passed)
           (<= 0 passed n)
           (if (zero? n)
             (nil? rate)
             (= rate (/ passed n)))))))

(defspec counts-partition-non-deleted-cards 200
  {:reach #{:new :learning :review :suspended :deleted-and-suspended :missing-mem :nil-state}}
  (prop/for-all [d g/gen-deck]
    (let [c (deck/counts d)
          cards (vals (:cards d))
          non-deleted (remove :deleted cards)
          exp-suspended (count (filter :suspended non-deleted))
          active (remove :suspended non-deleted)
          exp-new (count (filter #(= 0 (eff-state d (:id %))) active))
          exp-learning (count (filter #(#{1 3} (eff-state d (:id %))) active))
          exp-review (count (filter #(= 2 (eff-state d (:id %))) active))]
      (reached! :new (pos? exp-new))
      (reached! :learning (pos? exp-learning))
      (reached! :review (pos? exp-review))
      (reached! :suspended (pos? exp-suspended))
      (reached! :deleted-and-suspended (boolean (some #(and (:deleted %) (:suspended %)) cards)))
      (reached! :missing-mem (boolean (some #(not (contains? (:mem d) (:id %))) active)))
      (reached! :nil-state (boolean (some #(and (contains? (:mem d) (:id %)) (nil? (get-in d [:mem (:id %) :state]))) active)))
      (and (= c {:new exp-new :learning exp-learning :review exp-review :suspended exp-suspended})
           (= (+ (:new c) (:learning c) (:review c) (:suspended c)) (count non-deleted))))))

(defspec reviews-per-day-window-and-order 200
  {:reach #{:today :past-day :future-excluded :too-old-excluded :half-hour-offset}}
  (prop/for-all [d g/gen-deck
                 n (gen/choose 0 12)]
    (let [off (eff-offset d)
          d0 (g/ref-day-start (:now d) off)
          res (deck/reviews-per-day d n)
          all-logs (mapcat val (:logs-by-card d))
          day-offsets (map #(Math/floorDiv (long (- d0 (g/ref-day-start (:at %) off))) (long deck/day-ms)) all-logs)
          expected (mapv (fn [k] (count (filter #(= k %) day-offsets))) (reverse (range n)))]
      (reached! :half-hour-offset (not (zero? (mod off 60))))
      (doseq [k day-offsets]
        (reached! :today (and (pos? n) (zero? k)))
        (reached! :past-day (and (pos? k) (< k n)))
        (reached! :future-excluded (neg? k))
        (reached! :too-old-excluded (and (pos? n) (>= k n))))
      (and (= n (count res))
           (= expected res)
           (= (reduce + 0 res) (count (filter #(and (<= 0 %) (< % n)) day-offsets)))))))

(defspec add-logs-associative-dedupe-and-sorted 250
  {:reach #{:intra-batch-dup :cross-batch-dup :at-tie :multi-card}}
  (prop/for-all [[a b] g/gen-log-batches]
    (let [combined (deck/add-logs {} (concat a b))
          split (deck/add-logs (deck/add-logs {} a) b)
          replayed (deck/add-logs split (concat a b))
          all-out (mapcat val combined)
          a-ids (set (map :id a))
          b-ids (set (map :id b))]
      (reached! :intra-batch-dup (or (< (count a-ids) (count a)) (< (count b-ids) (count b))))
      (reached! :cross-batch-dup (boolean (some a-ids b-ids)))
      (reached! :multi-card (> (count combined) 1))
      (reached! :at-tie (boolean (some (fn [[_ ls]] (< (count (distinct (map :at ls))) (count ls))) combined)))
      (and (= combined split)
           (= split replayed)
           (= (count all-out) (count (set (map :id (concat a b)))))
           (every? (fn [[cid ls]]
                     (and (every? #(= cid (:card %)) ls)
                          (= ls (vec (sort-by (juxt :at :id) ls)))))
                   combined)))))

(deftest study-days-roll-over-at-four
  (let [t (+ (* 1000 86400000) (* 3 3600000))]
    (is (= (deck/day-start t 0) (deck/day-start (- t 3600000) 0)))
    (is (not= (deck/day-start t 0) (deck/day-start (+ t 3600000) 0)))))
