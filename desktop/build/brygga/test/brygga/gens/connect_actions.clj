(ns brygga.gens.connect-actions
  (:require [clojure.test.check.generators :as gen]))

(def base-weights
  {:tryConnect 4 :answer 4 :late 1 :deliver 5 :startLocal 2 :timer 2
   :hangup 1 :serverStops 1 :serverStarts 1})

(def action-gens
  {:tryConnect (gen/return [:tryConnect nil])
   :answer (gen/tuple (gen/return :answer) (gen/choose 0 3))
   :late (gen/return [:late nil])
   :deliver (gen/tuple (gen/return :deliver) (gen/choose 0 5))
   :startLocal (gen/tuple (gen/return :startLocal) gen/boolean)
   :timer (gen/return [:timer nil])
   :hangup (gen/tuple (gen/return :hangup) gen/boolean)
   :serverStops (gen/return [:serverStops nil])
   :serverStarts (gen/return [:serverStarts nil])})

(defn gen-action-with
  [weights]
  (gen/frequency (vec (for [[k w] weights :when (pos? w)] [w (action-gens k)]))))

(def gen-action (gen-action-with base-weights))

(def gen-weights
  (gen/frequency
   [[2 (gen/return base-weights)]
    [1 (gen/return (assoc base-weights :deliver 1 :answer 5 :late 2))]
    [1 (gen/return (assoc base-weights :hangup 3 :serverStops 3 :serverStarts 3 :late 2))]]))

(def race-fragments
  [[[:tryConnect nil] [:answer 0] [:serverStops nil] [:deliver 0] [:deliver 0]]
   [[:tryConnect nil] [:answer 0] [:hangup true] [:deliver 0] [:startLocal true] [:deliver 0]]
   [[:tryConnect nil] [:answer 0] [:deliver 0] [:late nil] [:hangup false] [:deliver 0] [:deliver 0]]
   [[:tryConnect nil] [:answer 0] [:deliver 0] [:serverStops nil] [:serverStarts nil] [:deliver 0] [:timer nil] [:tryConnect nil]]])

(defn gen-chunk
  [weights]
  (gen/frequency [[4 (gen/vector (gen-action-with weights) 2 16)]
                  [1 (gen/elements race-fragments)]]))

(def gen-input
  (gen/hash-map :up gen/boolean :local gen/boolean
                :actions (gen/bind gen-weights
                                   (fn [w] (gen/fmap #(vec (take 60 (apply concat %)))
                                                     (gen/vector (gen-chunk w) 0 10))))))
