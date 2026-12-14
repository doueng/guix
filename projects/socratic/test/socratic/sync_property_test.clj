(ns socratic.sync-property-test
  "Whatever order batches arrive in, and however often, the store ends with
  every valid log exactly once and, for each card, its latest edit."
  (:require [socratic.spec :refer [defspec]]
            [clojure.test.check.properties :as prop]
            [socratic.gens.sync :as g]
            [clojure.string :as str]
            [socratic.sync :as sync]))

(defn- apply-batch [store batch]
  (let [m (sync/merge-batch {:stored-cards (:cards store) :stored-log-ids (set (keys (:logs store)))} batch)]
    (-> store
        (update :cards into (map (juxt :id identity)) (:cards m))
        (update :logs into (map (juxt :id identity)) (:logs m)))))

(defn run [history] (reduce apply-batch {:cards {} :logs {}} history))

(defn- expected-cards
  "Each card as the rule keeps it, folding CARDS in arrival order: a later
  edit wins only when it is strictly newer, so a tie keeps the stored one."
  [cards]
  (reduce (fn [m c] (if (or (nil? (m (:id c))) (> (:updated-at c) (:updated-at (m (:id c))))) (assoc m (:id c) c) m))
          {} cards))

(defn check
  "Problems with the store after HISTORY; [] when the property holds. Which
  logs are valid comes from the generator (its bad rows have ids starting
  bad-), not from sync/valid-log?, the code under test."
  [history]
  (let [store (run history)
        valid-logs (remove #(str/starts-with? (:id %) "bad-") (mapcat :logs history))
        cards (mapcat :cards history)
        latest (fn [id] (apply max (map :updated-at (filter #(= id (:id %)) cards))))]
    (cond-> []
      (not= (set (map :id valid-logs)) (set (keys (:logs store))))
      (conj :logs-not-the-set-of-valid-logs)
      (some (fn [[id c]] (not= (:updated-at c) (latest id))) (:cards store))
      (conj :card-not-its-latest-edit)
      (not= (expected-cards cards) (:cards store))
      (conj :tie-replaced-the-stored-card)
      (not= (set (map :id cards)) (set (keys (:cards store))))
      (conj :card-missing)
      (not= store (run (concat history history)))
      (conj :replaying-everything-changes-the-store)
      (not= (:logs store) (:logs (run (reverse history))))
      (conj :logs-depend-on-arrival-order))))

(defn observe
  "What a history exercised, for the pbt harness: labels and steps."
  [history]
  (let [steps (reductions apply-batch {:cards {} :logs {}} history)]
    {:steps (mapv (fn [s b] {:state [(count (:cards s)) (count (:logs s))] :action [(count (:cards b)) (count (:logs b))]}) steps history)
     :labels (cond-> #{}
               (some #(seq (filter (complement sync/valid-log?) (:logs %))) history) (conj :bad-log)
               (not= (count history) (count (distinct history))) (conj :retry)
               (some #(:deleted %) (mapcat :cards history)) (conj :deletion))}))

(defspec sync-converges 300
  (prop/for-all [h g/gen-history] (empty? (check h))))
