(ns socratic.gens.deck
  "Generators for the queue property: a deck at some moment, with cards in
  every state, some suspended or deleted, and the day's earlier reviews."
  (:require [clojure.test.check.generators :as gen]))

(def now (* 1000 86400000))

(def gen-deck
  (gen/let [n (gen/choose 0 30)
            states (gen/vector (gen/choose 0 3) n)
            dues (gen/vector (gen/choose -3 3) n)
            flags (gen/vector (gen/elements [nil :suspended :deleted nil nil]) n)
            reviewed-today (gen/choose 0 25)
            new-per-day (gen/choose 0 25)]
    (let [ids (map #(str "c" %) (range n))]
      {:now now :new-per-day new-per-day :offset-min 0
       :cards (into {} (map (fn [id i f] [id (cond-> {:id id :subject "s" :created-at i} f (assoc f true))]) ids (range) flags))
       :mem (into {} (map (fn [id s d] [id {:state s :due (+ now (* d 3600000))}]) ids states dues))
       :logs-by-card (into {} (for [i (range reviewed-today)] [(str "old" i) [{:id (str "l" i) :at (- now 1000)}]]))})))
