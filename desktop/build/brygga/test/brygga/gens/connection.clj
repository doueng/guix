(ns brygga.gens.connection
  (:require [clojure.test.check.generators :as gen]))

(def gen-replay
  (gen/fmap #(vector :replay %) (gen/frequency [[1 (gen/return -1)] [3 (gen/choose 0 40)]])))

(def gen-move
  (gen/frequency [[6 (gen/return :process)] [3 (gen/return :answer)] [2 (gen/return :fire)]
                  [1 (gen/return :die)] [1 (gen/return :answer-die)] [1 (gen/return :revive)] [1 (gen/return :hangup)]
                  [1 gen-replay]]))

(def gen-burst
  (gen/bind gen-move
            (fn [mv] (gen/fmap #(repeat % mv) (gen/frequency [[8 (gen/return 1)] [1 (gen/choose 2 4)]])))))

(def gen-answer-late
  (gen/fmap #(cons :answer %) (gen/vector gen-replay 2 3)))

(def gen-answer-die-late
  (gen/fmap #(vector :answer :die :process %) gen-replay))

(def gen-moves
  (gen/fmap #(vec (take 80 (apply concat %)))
            (gen/vector (gen/frequency [[12 gen-burst] [1 gen-answer-late] [1 gen-answer-die-late]]) 0 80)))

(def gen-case
  (gen/tuple (gen/elements [:local :rex-server :remote]) gen/boolean gen-moves))
