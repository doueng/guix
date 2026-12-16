(ns brygga.gens.keep
  (:require [clojure.test.check.generators :as gen]))

(def gen-exit-code
  (gen/frequency [[3 (gen/return 0)] [1 (gen/choose 1 3)] [1 (gen/return 143)] [2 (gen/return -1)]]))

(def gen-heard
  (gen/elements [:stream :event :both :process]))

(defn gen-day
  [n]
  (gen/vector (gen/one-of [(gen/tuple (gen/return :exit) (gen/choose 0 (dec n)) gen-exit-code gen-heard)
                           (gen/tuple (gen/return :tick) (gen/elements [100 300 500 800 2000]))])
              0 8))

(def gen-case
  (gen/bind (gen/choose 1 5)
            (fn [n]
              (gen/hash-map :panes (gen/return n)
                            :day (gen-day n)
                            :shutdown (gen/vector (gen/tuple (gen/choose 0 400) gen-exit-code gen-heard) n)
                            :client-dies (gen/frequency [[3 (gen/choose 0 400)] [1 (gen/choose 400 1500)]])))))
