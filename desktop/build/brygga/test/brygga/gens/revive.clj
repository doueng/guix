(ns brygga.gens.revive
  (:require [clojure.test.check.generators :as gen]))

(def gen-pane
  (gen/hash-map :kind (gen/elements [:bare :resumed])
                :start (gen/choose 0 5)
                :reports (gen/frequency [[3 (gen/return true)] [1 (gen/return false)]])
                :shows-shell gen/boolean
                :window (gen/elements ["varv" ""])
                :shell (gen/elements ["bash" "fish" "skal"])))

(def gen-case gen-pane)
