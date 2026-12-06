(ns brygga.gens.keep
  "Generators for brygga.keep-test. Agents may rewrite this file to explore
  more of how panes live through a day and a reboot (desktop/build/pbt, bb
  try brygga-keep); the property and the simulated Rex stay in the test file."
  (:require [clojure.test.check.generators :as gen]))

(def gen-exit-code
  "How a program ends: an exit status, or -1 when a signal ended it."
  (gen/frequency [[3 (gen/return 0)] [1 (gen/choose 1 3)] [1 (gen/return 143)] [2 (gen/return -1)]]))

(def gen-heard
  "How the client hears of an exit: its stream, a block event, both, or a
  later look at the pane's process."
  (gen/elements [:stream :event :both :process]))

(defn gen-day
  "What happens while the client runs: a pane's program exits (I, CODE, and
  how the client hears it), or time passes."
  [n]
  (gen/vector (gen/one-of [(gen/tuple (gen/return :exit) (gen/choose 0 (dec n)) gen-exit-code gen-heard)
                           (gen/tuple (gen/return :tick) (gen/elements [100 300 500 800 2000]))])
              0 8))

(def gen-case
  "N panes, a day, then a reboot: each program still running gets the last
  SIGTERM at a time of its own and ends with a code, and the client dies at
  CLIENT-DIES ms."
  (gen/bind (gen/choose 1 5)
            (fn [n]
              (gen/hash-map :panes (gen/return n)
                            :day (gen-day n)
                            :shutdown (gen/vector (gen/tuple (gen/choose 0 400) gen-exit-code gen-heard) n)
                            :client-dies (gen/frequency [[3 (gen/choose 0 400)] [1 (gen/choose 400 1500)]])))))
