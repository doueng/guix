(ns brygga.gens.connection
  "Generators for brygga.connection-test. Agents may rewrite this file to
  explore more of the control connection (desktop/build/pbt, bb try
  brygga-connection); the property and the simulated server stay in the test
  file."
  (:require [clojure.test.check.generators :as gen]))

(def gen-replay
  "[:replay i]: the i-th answer the client already handled (modulo how many)
  arrives again; -1 is the latest."
  (gen/fmap #(vector :replay %) (gen/frequency [[1 (gen/return -1)] [3 (gen/choose 0 40)]])))

(def gen-move
  "One move: the client handles an event, the server answers or dies, a
  timer fires, the network drops, a late answer."
  (gen/frequency [[6 (gen/return :process)] [3 (gen/return :answer)] [2 (gen/return :fire)]
                  [1 (gen/return :die)] [1 (gen/return :answer-die)] [1 (gen/return :revive)] [1 (gen/return :hangup)]
                  [1 gen-replay]]))

(def gen-burst
  "A move once, or a burst of the same move: late answers that arrive
  together and pile up in the client's queue before it handles them."
  (gen/bind gen-move
            (fn [mv] (gen/fmap #(repeat % mv) (gen/frequency [[8 (gen/return 1)] [1 (gen/choose 2 4)]])))))

(def gen-answer-late
  "The server answers the attempt in flight and, with it, two or three
  answers the client already handled arrive again: when that answer is a
  failure the client starts the local server with the late ones queued."
  (gen/fmap #(cons :answer %) (gen/vector gen-replay 2 3)))

(def gen-answer-die-late
  "The server answers and dies before the client handles that answer: the
  client adopts a connection whose close is already queued, and a late
  answer arrives behind that close."
  (gen/fmap #(vector :answer :die :process %) gen-replay))

(def gen-moves
  "What happens next, a move, a burst, an answer with late ones or
  an answer the server dies after at a time, at most 80 moves."
  (gen/fmap #(vec (take 80 (apply concat %)))
            (gen/vector (gen/frequency [[12 gen-burst] [1 gen-answer-late] [1 gen-answer-die-late]]) 0 80)))

(def gen-case
  "[kind starts-work? moves]: the server the client talks to, whether starting
  a local one brings it up, and the moves."
  (gen/tuple (gen/elements [:local :rex-server :remote]) gen/boolean gen-moves))
