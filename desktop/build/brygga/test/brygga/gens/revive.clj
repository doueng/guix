(ns brygga.gens.revive
  "Generators for brygga.revive-test. Agents may rewrite this file to explore
  more of the client's revive after a Rex restart (desktop/build/pbt, bb try
  brygga-revive); the property and the simulated pane stay in the test file."
  (:require [clojure.test.check.generators :as gen]))

(def gen-pane
  "A restored pane: :bare when Rex resumed nothing; :resumed when it started
  a program at START (0 to 2, before the client's second look at 3) that
  reports again or not, and that Rex may keep showing as its shell."
  (gen/hash-map :kind (gen/elements [:bare :resumed])
                :start (gen/choose 0 2)
                :reports (gen/frequency [[3 (gen/return true)] [1 (gen/return false)]])
                :shows-shell gen/boolean
                :window (gen/elements ["varv" ""])
                :shell (gen/elements ["bash" "fish"])))

(def gen-case gen-pane)
