(ns socratic.sync-property-test
  "Property tests for socratic.sync: G-Set log convergence & commutativity,
  LWW card merge with tie-keeps-stored, replay idempotence, merge-batch delta
  minimality & exact rejection counts, card-wins? laws, and accept+reject
  validation."
  (:require [clojure.string :as str]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [socratic.gens.sync :as g]
            [socratic.spec :refer [defspec reached!]]
            [socratic.sync :as sync]))

(defn- apply-batch [store batch]
  (let [m (sync/merge-batch {:stored-cards (:cards store)
                             :stored-log-ids (set (keys (:logs store)))}
                            batch)]
    (-> store
        (update :cards into (map (juxt :id identity)) (:cards m))
        (update :logs into (map (juxt :id identity)) (:logs m)))))

(defn run [history]
  (reduce apply-batch {:cards {} :logs {}} history))

(defn- expected-cards
  "Independent LWW oracle: fold valid cards in arrival order, strictly newer
  :updated-at wins and a tie keeps the stored card."
  [cards]
  (reduce (fn [m c]
            (let [cur (get m (:id c))]
              (if (or (nil? cur) (> (:updated-at c) (:updated-at cur)))
                (assoc m (:id c) c)
                m)))
          {}
          cards))

(defspec valid-logs-g-set-and-shuffle-commutativity 250
  {:reach #{:bad-log :retry :at-tie}}
  (prop/for-all [[h perm] g/gen-history-and-perm]
    (let [s1 (run h)
          s2 (run perm)
          all-logs (mapcat :logs h)
          good-logs (filter g/gen-good-log? all-logs)
          bad-logs (remove g/gen-good-log? all-logs)
          good-by-id (into {} (map (juxt :id identity)) good-logs)
          ats (map :at (vals (:logs s1)))]
      (reached! :bad-log (boolean (seq bad-logs)))
      (reached! :retry (< (count (distinct h)) (count h)))
      (reached! :at-tie (< (count (distinct ats)) (count ats)))
      (and (= good-by-id (:logs s1))
           (= (:logs s1) (:logs s2))))))

(defspec lww-card-merge-and-tie-keeps-stored 250
  {:reach #{:tie :overwrite :stale-ignored :bad-card :deletion}}
  (prop/for-all [h g/gen-history]
    (let [store (run h)
          all-cards (mapcat :cards h)
          good-cards (filter g/gen-good-card? all-cards)
          bad-cards (remove g/gen-good-card? all-cards)]
      (reached! :bad-card (boolean (seq bad-cards)))
      (reached! :deletion (boolean (some :deleted good-cards)))
      (reduce (fn [m c]
                (let [cur (get m (:id c))]
                  (when cur
                    (reached! :tie (and (= (:updated-at c) (:updated-at cur)) (not= c cur)))
                    (reached! :overwrite (> (:updated-at c) (:updated-at cur)))
                    (reached! :stale-ignored (< (:updated-at c) (:updated-at cur))))
                  (if (or (nil? cur) (> (:updated-at c) (:updated-at cur)))
                    (assoc m (:id c) c)
                    m)))
              {}
              good-cards)
      (= (expected-cards good-cards) (:cards store)))))

(defspec replay-idempotence 200
  {:reach #{:retry :bad-card :bad-log}}
  (prop/for-all [h g/gen-history]
    (let [s1 (run h)
          s2 (run (concat h h))]
      (reached! :retry (< (count (distinct h)) (count h)))
      (reached! :bad-card (boolean (some (complement g/gen-good-card?) (mapcat :cards h))))
      (reached! :bad-log (boolean (some (complement g/gen-good-log?) (mapcat :logs h))))
      (= s1 s2))))

(defspec merge-batch-exact-rejected-sorted-logs-and-minimal-delta 250
  {:reach #{:rejected-card :rejected-log :at-tie :already-stored :intra-batch-overwrite}}
  (prop/for-all [h g/gen-history]
    (loop [store {:cards {} :logs {}}
           [b & more] h]
      (if-not b
        true
        (let [stored-cards (:cards store)
              stored-log-ids (set (keys (:logs store)))
              m (sync/merge-batch {:stored-cards stored-cards :stored-log-ids stored-log-ids} b)
              bad-c (count (remove g/gen-good-card? (:cards b)))
              bad-l (count (remove g/gen-good-log? (:logs b)))
              good-c (filter g/gen-good-card? (:cards b))
              good-l (filter g/gen-good-log? (:logs b))
              out-cards (:cards m)
              out-logs (:logs m)]
          (reached! :rejected-card (pos? bad-c))
          (reached! :rejected-log (pos? bad-l))
          (reached! :already-stored (boolean (some #(contains? stored-log-ids (:id %)) good-l)))
          (reached! :at-tie (< (count (distinct (map :at out-logs))) (count out-logs)))
          (reached! :intra-batch-overwrite
                    (boolean (some (fn [[_ cs]] (> (count (distinct (map :updated-at cs))) 1))
                                   (group-by :id good-c))))
          (if (and (= (:rejected m) (+ bad-c bad-l))
                   (= out-logs (vec (sort-by (juxt :at :id) out-logs)))
                   (= (count out-cards) (count (distinct (map :id out-cards))))
                   (= (count out-logs) (count (distinct (map :id out-logs))))
                   (every? #(not (contains? stored-log-ids (:id %))) out-logs)
                   (every? (fn [c]
                             (let [prev (get stored-cards (:id c))]
                               (or (nil? prev) (> (:updated-at c) (:updated-at prev)))))
                           out-cards))
            (recur (-> store
                       (update :cards into (map (juxt :id identity)) out-cards)
                       (update :logs into (map (juxt :id identity)) out-logs))
                   more)
            false))))))

(defspec card-wins-laws 200
  {:reach #{:nil-stored :newer :older :tie}}
  (prop/for-all [a g/gen-card
                 b g/gen-card
                 c g/gen-card]
    (reached! :nil-stored true)
    (reached! :newer (> (:updated-at b) (:updated-at a)))
    (reached! :older (< (:updated-at b) (:updated-at a)))
    (reached! :tie (= (:updated-at b) (:updated-at a)))
    (and (true? (sync/card-wins? nil a))
         (false? (sync/card-wins? a a))
         (if (sync/card-wins? a b) (not (sync/card-wins? b a)) true)
         (if (and (sync/card-wins? a b) (sync/card-wins? b c)) (sync/card-wins? a c) true)
         (if (= (:updated-at a) (:updated-at b)) (false? (sync/card-wins? a b)) true))))

(defspec valid-card-and-valid-log-accept-and-reject 250
  {:reach #{:non-map-card :bad-refs :blank-field :non-map-log :bad-duration :bad-device}}
  (prop/for-all [good-card g/gen-card
                 bad-card g/gen-bad-card
                 table g/gen-log-table
                 bad-log g/gen-bad-log]
    (reached! :non-map-card (not (map? bad-card)))
    (reached! :bad-refs (and (map? bad-card)
                             (some? (:refs bad-card))
                             (or (not (sequential? (:refs bad-card)))
                                 (not (every? string? (:refs bad-card))))))
    (reached! :blank-field (and (map? bad-card)
                                (boolean (some #(and (string? %) (str/blank? %))
                                               (vals (select-keys bad-card [:id :subject :front :back]))))))
    (reached! :non-map-log (not (map? bad-log)))
    (reached! :bad-duration (and (map? bad-log) (contains? bad-log :duration-ms)))
    (reached! :bad-device (and (map? bad-log) (contains? bad-log :device)))
    (and (true? (sync/valid-card? good-card))
         (false? (boolean (sync/valid-card? bad-card)))
         (every? #(true? (sync/valid-log? %)) table)
         (false? (boolean (sync/valid-log? bad-log))))))
