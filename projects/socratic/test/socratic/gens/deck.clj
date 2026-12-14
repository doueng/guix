(ns socratic.gens.deck
  "Generators for the queue property: a deck at some moment, with cards in
  every state, some suspended or deleted, and earlier first reviews placed
  around the 04:00 start of the study day."
  (:require [clojure.test.check.generators :as gen]))

(def now (* 1000 86400000))

(def day-start
  "The study day holding NOW starts at 04:00 UTC, 20 hours before NOW (midnight)."
  (- now (* 20 3600000)))

(def gen-deck
  (gen/let [specs (gen/vector (gen/tuple (gen/choose 0 3) (gen/choose -3 3) (gen/elements [nil :suspended :deleted nil nil])) 0 30)
            first-reviews (gen/vector (gen/elements [(dec day-start) day-start (inc day-start) (- now 1000) (- day-start 86400000)]) 0 25)
            new-per-day (gen/choose 0 25)]
    (let [n (count specs)
          states (map first specs)
          dues (map second specs)
          flags (map #(nth % 2) specs)
          ids (map #(str "c" %) (range n))]
      {:now now :new-per-day new-per-day :offset-min 0
       :cards (into {} (map (fn [id i f] [id (cond-> {:id id :subject "s" :created-at i} f (assoc f true))]) ids (range) flags))
       :mem (into {} (map (fn [id s d] [id {:state s :due (+ now (* d 3600000))}]) ids states dues))
       :first-reviews first-reviews
       :logs-by-card (into {} (map-indexed (fn [i at] [(str "old" i) [{:id (str "l" i) :at at}]]) first-reviews))})))
