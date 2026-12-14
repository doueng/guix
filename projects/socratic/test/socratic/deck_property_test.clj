(ns socratic.deck-property-test
  "The review queue holds exactly the live cards that are due, learning first,
  then reviews, then new cards within the day's limit."
  (:require [clojure.test :refer [deftest is]]
            [socratic.spec :refer [defspec]]
            [clojure.test.check.properties :as prop]
            [socratic.deck :as deck]
            [socratic.gens.deck :as g]))

(defn check [d]
  (let [q (deck/queue d)
        card #(get-in d [:cards %])
        st #(get-in d [:mem % :state])
        due #(get-in d [:mem % :due])
        rank #(case (st %) (1 3) 0 2 1 0 2)
        live-due (set (for [[id c] (:cards d) :when (deck/active? c) :when (and (pos? (st id)) (<= (due id) (:now d)))] id))
        ;; Counted from the generated times, not with deck/new-today, the code under test.
        today (count (filter #(>= % g/day-start) (:first-reviews d)))
        room (max 0 (- (:new-per-day d) today))
        live-new (filter #(and (deck/active? (card %)) (zero? (st %))) (keys (:cards d)))
        dues-of (fn [r] (map due (filter #(and (pos? (st %)) (= r (rank %))) q)))]
    (cond-> []
      (not= (count q) (count (distinct q))) (conj :duplicate)
      (some #(not (deck/active? (card %))) q) (conj :suspended-or-deleted)
      (not= live-due (set (remove #(zero? (st %)) q))) (conj :not-exactly-the-due-cards)
      (not= (filter #(zero? (st %)) q) (take room (map :id (sort-by (juxt :created-at :id) (map card live-new)))))
      (conj :not-the-oldest-new-cards-within-the-limit)
      (some #(and (next %) (not (apply <= %))) [(dues-of 0) (dues-of 1)]) (conj :not-oldest-due-first)
      (not= (map rank q) (sort (map rank q))) (conj :out-of-order))))

(defn observe [d]
  {:steps [{:state (frequencies (map :state (vals (:mem d)))) :action :queue}]
   :labels (cond-> #{} (zero? (:new-per-day d)) (conj :no-new) (empty? (deck/queue d)) (conj :nothing-due))})

(defspec queue-is-the-due-cards 300
  (prop/for-all [d g/gen-deck] (empty? (check d))))

(deftest study-days-roll-over-at-four
  (let [t (+ (* 1000 86400000) (* 3 3600000))]
    (is (= (deck/day-start t 0) (deck/day-start (- t 3600000) 0)))
    (is (not= (deck/day-start t 0) (deck/day-start (+ t 3600000) 0)))))
