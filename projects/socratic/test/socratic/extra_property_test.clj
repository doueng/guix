(ns socratic.extra-property-test
  "Additional surface PBTs (vocab, optimiser/due?, db model-based sync & cursor
  pagination) and scale probes (1,200-item SQLite batch, 1,000-card/5,000-log
  deck, >80-line guide section, 100-citation split)."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [socratic.db :as db]
            [socratic.deck :as deck]
            [socratic.gens.sync :as gsync]
            [socratic.guide :as guide]
            [socratic.optimiser :as optimiser]
            [socratic.refs :as refs]
            [socratic.spec :refer [defspec reached!]]
            [socratic.sync :as sync]
            [socratic.vocab :as vocab]))

;; --- socratic.vocab ---

(defspec vocab-kind-of-and-unit-heading-resilience 200
  {:reach #{:play :guide :string-kind :symbol-kind :unknown-kind :non-named-kind :nil-subject}}
  (prop/for-all [subj (gen/one-of
                       [(gen/elements [nil 42 "play" [] {}])
                        (gen/hash-map :kind (gen/elements [:play :guide "play" "guide" 'play 'guide
                                                           :other "other" "" nil 123 true [] {:a 1}]))])
                 part (gen/choose 1 10)
                 unit (gen/choose 1 10)]
    (let [raw (when (map? subj) (:kind subj))
          k (vocab/kind subj)
          v (vocab/of subj)
          h (vocab/unit-heading subj part unit)]
      (reached! :nil-subject (not (map? subj)))
      (reached! :play (= k :play))
      (reached! :guide (= k :guide))
      (reached! :string-kind (string? raw))
      (reached! :symbol-kind (symbol? raw))
      (reached! :unknown-kind (and (or (keyword? raw) (string? raw))
                                   (not (contains? #{:play :guide "play" "guide"} raw))))
      (reached! :non-named-kind (and (some? raw)
                                     (not (keyword? raw))
                                     (not (string? raw))
                                     (not (symbol? raw))))
      (and (contains? #{:play :guide} k)
           (map? v)
           (string? (:part v))
           (string? (:unit v))
           (map? (:card-kinds v))
           (set? (:needs-ref v))
           (every? #(contains? vocab/card-kinds %) (keys (:card-kinds v)))
           (= h (str (:part v) " " part ", " (:unit v) " " unit))))))

;; --- socratic.optimiser/due? ---

(defspec optimiser-due-threshold-ratio-and-monotonicity 300
  {:reach #{:below-400 :exact-400-nil :odd-last-below :odd-last-at-ceil :exact-ratio}}
  (prop/for-all [[reviews last-fit]
                 (gen/frequency
                  [[2 (gen/return [400 nil])]
                   [2 (gen/let [l (gen/fmap #(inc (* 2 %)) (gen/choose 200 500))
                                delta (gen/elements [0 1])]
                        [(+ (quot (* 3 l) 2) delta) l])]
                   [2 (gen/let [l (gen/fmap #(* 2 %) (gen/choose 200 500))]
                        [(* 3 (quot l 2)) l])]
                   [2 (gen/tuple (gen/choose 0 399) (gen/one-of [(gen/return nil) (gen/choose 0 400)]))]
                   [4 (gen/tuple (gen/choose 0 2000) (gen/one-of [(gen/return nil) (gen/choose 0 1500)]))]])]
    (let [res (boolean (optimiser/due? {:reviews reviews :last-fit-reviews last-fit}))
          expected (and (>= reviews 400)
                        (or (nil? last-fit)
                            (>= (* 2 reviews) (* 3 last-fit))))
          mono-up (if res
                    (boolean (optimiser/due? {:reviews (inc reviews) :last-fit-reviews last-fit}))
                    true)
          mono-last (if (and (some? last-fit) (pos? last-fit) res)
                      (boolean (optimiser/due? {:reviews reviews :last-fit-reviews (dec last-fit)}))
                      true)]
      (reached! :below-400 (< reviews 400))
      (reached! :exact-400-nil (and (= reviews 400) (nil? last-fit)))
      (reached! :odd-last-below (and (some? last-fit) (odd? last-fit)
                                     (>= reviews 400) (= (* 2 reviews) (dec (* 3 last-fit)))))
      (reached! :odd-last-at-ceil (and (some? last-fit) (odd? last-fit)
                                       (>= reviews 400) (= (* 2 reviews) (inc (* 3 last-fit)))))
      (reached! :exact-ratio (and (some? last-fit) (pos? last-fit)
                                  (>= reviews 400) (= (* 2 reviews) (* 3 last-fit))))
      (and (= res expected) mono-up mono-last))))

;; --- socratic.db model-based PBT ---

(defn- norm-card [c]
  (-> c
      (select-keys sync/card-keys)
      (update :refs #(vec (or % [])))
      (update :suspended boolean)
      (update :deleted boolean)))

(defn- norm-log [l]
  (select-keys (merge {:duration-ms nil :device nil} l) sync/log-keys))

(defspec db-apply-batch-and-changes-since-match-sync-model 60
  {:reach #{:new-card :card-update :card-tie :new-log :dup-log :rejected :empty-delta}}
  (prop/for-all [history gsync/gen-history]
    (db/open! nil)
    (try
      (loop [model {:cards {} :logs {}}
             follower {:cards {} :logs {}}
             cursor 0
             [batch & more] history]
        (if-not batch
          (let [full (db/changes-since 0)
                full-cards (into {} (map (juxt :id norm-card)) (:cards full))
                full-logs (into {} (map (juxt :id norm-log)) (:logs full))]
            (and (= model follower)
                 (= model {:cards full-cards :logs full-logs})
                 (= cursor (:cursor full))
                 (= (count (:logs model)) (db/review-count))))
          (let [m-ref (sync/merge-batch {:stored-cards (:cards model)
                                         :stored-log-ids (set (keys (:logs model)))}
                                        batch)
                m-db (db/apply-batch! batch)
                delta (db/changes-since cursor)
                next-cursor (:cursor delta)
                next-model (-> model
                               ;; SQLite put-card! preserves the first-stored :created-at on update.
                               (update :cards (fn [cs]
                                                (reduce (fn [acc c]
                                                          (let [nc (norm-card c)
                                                                prev (get acc (:id nc))]
                                                            (assoc acc (:id nc)
                                                                   (if prev
                                                                     (assoc nc :created-at (:created-at prev))
                                                                     nc))))
                                                        cs
                                                        (:cards m-ref))))
                               (update :logs into (map (fn [l] [(:id l) (norm-log l)])) (:logs m-ref)))
                next-follower (-> follower
                                  (update :cards into (map (fn [c] [(:id c) (norm-card c)])) (:cards delta))
                                  (update :logs into (map (fn [l] [(:id l) (norm-log l)])) (:logs delta)))]
            (doseq [c (:cards m-ref)]
              (if (contains? (:cards model) (:id c))
                (reached! :card-update)
                (reached! :new-card)))
            (doseq [c (filter gsync/gen-good-card? (:cards batch))]
              (when-let [cur (get (:cards model) (:id c))]
                (reached! :card-tie (= (:updated-at c) (:updated-at cur)))))
            (reached! :new-log (boolean (seq (:logs m-ref))))
            (reached! :dup-log (boolean (some #(contains? (:logs model) (:id %))
                                              (filter gsync/gen-good-log? (:logs batch)))))
            (reached! :rejected (pos? (:rejected m-ref)))
            (reached! :empty-delta (and (empty? (:cards m-ref)) (empty? (:logs m-ref))))
            (if (and (= (:rejected m-ref) (:rejected m-db))
                     (= (mapv norm-card (:cards m-ref)) (mapv norm-card (:cards m-db)))
                     (= (mapv norm-log (:logs m-ref)) (mapv norm-log (:logs m-db)))
                     (if (and (empty? (:cards m-ref)) (empty? (:logs m-ref)))
                       (and (= next-cursor cursor) (empty? (:cards delta)) (empty? (:logs delta)))
                       (> next-cursor cursor))
                     (= next-model next-follower))
              (recur next-model next-follower next-cursor more)
              false))))
      (finally
        (db/close!)))))

;; --- Scale probes ---

(deftest scale-db-batch-exceeds-sqlite-bind-limit
  (db/open! nil)
  (try
    (let [n 1200
          cards (mapv (fn [i]
                        {:id (str "card-" i) :subject "laptop" :kind "fact"
                         :front (str "Q " i) :back (str "A " i) :refs ["1.1.1"]
                         :created-at i :updated-at 10 :suspended false :deleted false})
                      (range n))
          logs (mapv (fn [i]
                       {:id (str "log-" i) :card (str "card-" i) :rating (inc (mod i 4))
                        :at (+ 1000000 i) :duration-ms 500 :device "phone"})
                     (range n))
          r1 (db/apply-batch! {:cards cards :logs logs})
          c1 (db/changes-since 0)
          ;; Second batch updates half the cards and retries all 1,200 logs.
          cards2 (mapv #(assoc % :front (str (:front %) " v2") :updated-at 20) (take 600 cards))
          r2 (db/apply-batch! {:cards cards2 :logs logs})
          c2 (db/changes-since (:cursor c1))]
      (is (= n (count (:cards r1))))
      (is (= n (count (:logs r1))))
      (is (zero? (:rejected r1)))
      (is (= n (count (:cards c1))))
      (is (= n (count (:logs c1))))
      (is (= 600 (count (:cards r2))))
      (is (zero? (count (:logs r2))))
      (is (= 600 (count (:cards c2))))
      (is (zero? (count (:logs c2))))
      (is (= n (db/review-count))))
    (finally
      (db/close!))))

(deftest scale-deck-1000-cards-5000-logs
  (let [n-cards 1000
        n-logs 5000
        now 1700000000000
        cards (into {}
                    (map (fn [i]
                           (let [id (str "c" i)]
                             [id {:id id
                                  :subject (if (even? i) "laptop" "julius-caesar")
                                  :created-at i
                                  :suspended (zero? (mod i 25))
                                  :deleted (zero? (mod i 40))}]))
                         (range n-cards)))
        mem (into {}
                  (map (fn [i]
                         [(str "c" i)
                          {:state (mod i 4)
                           :due (+ now (* (- (mod i 21) 10) deck/day-ms))}])
                       (range n-cards)))
        raw-logs (mapv (fn [i]
                         {:id (str "l" i)
                          :card (str "c" (mod i n-cards))
                          :rating (inc (mod i 4))
                          :at (- now (* (mod i 30) 3600000))})
                       (range n-logs))
        logs-by-card (deck/add-logs {} raw-logs)
        states-before (into {} (map (fn [[cid ls]] [cid (vec (repeat (count ls) 2))]) logs-by-card))
        d {:cards cards :mem mem :logs-by-card logs-by-card :states-before states-before
           :now now :new-per-day 20 :offset-min 330}
        q (deck/queue d)
        fc (deck/forecast d 14)
        cts (deck/counts d)
        rpd (deck/reviews-per-day d 7)
        ret (deck/true-retention d 7)]
    (is (= n-logs (reduce + (map count (vals logs-by-card)))))
    (is (= (count q) (count (distinct q))))
    (is (= 14 (count fc)))
    (is (= (+ (:new cts) (:learning cts) (:review cts) (:suspended cts))
           (count (remove :deleted (vals cards)))))
    (is (= 7 (count rpd)))
    (is (= n-logs (:n ret)))
    (is (<= 0 (:passed ret) (:n ret)))))

(deftest scale-guide-over-80-line-section-and-100-citations
  (testing "guide with an 85-line section compiles; 80-line ref succeeds, 81-line ref fails"
    (let [body (str/join "\n"
                         (map (fn [i]
                                (cond
                                  (= i 1) "Line 1 {#l1}"
                                  (= i 80) "Line 80 {#l80}"
                                  (= i 81) "Line 81 {#l81}"
                                  :else (str "Line " i)))
                              (range 1 86)))
          ok-guide (str "# Big Chapter\n## Big Section\n" body "\n+ concept [l1..l80] Front => Back")
          bad-guide (str "# Big Chapter\n## Big Section\n" body "\n+ concept [l1..l81] Front => Back")
          compiled (guide/compile-guide ok-guide {:id "big" :title "Big"})
          idx (refs/index (:lines compiled))]
      (is (= 85 (count (:lines compiled))))
      (is (= ["1.1.1-80"] (:refs (first (:cards compiled)))))
      (is (= 80 (count (refs/passage idx "1.1.1-80"))))
      (is (thrown? clojure.lang.ExceptionInfo
                   (guide/compile-guide bad-guide {:id "big" :title "Big"})))))
  (testing "100 inline citations split and reconstruct cleanly"
    (let [cites (mapv #(str "1.1." (inc %)) (range 100))
          text (apply str (interpose " prose " (map #(str "[[" % "]]") cites)))
          split (refs/split-citations text)]
      (is (= cites (refs/citations text)))
      (is (= 201 (count split)))
      (is (= text (apply str (map-indexed (fn [i x] (if (odd? i) (str "[[" x "]]") x)) split)))))))
