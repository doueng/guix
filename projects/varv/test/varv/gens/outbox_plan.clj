(ns varv.gens.outbox-plan
  "Generators for varv.outbox-plan-property-test. Agents may rewrite this file
  to explore more of model/outbox-plan (desktop/build/pbt, snabb try
  outbox-plan); the property and what it checks stay in the test file."
  (:require [clojure.test.check.generators :as gen]))

(def gen-row
  (gen/hash-map :state (gen/elements [:pending :pending :sent :done :dropped])
                :conversation (gen/elements ["router" "c1" "c2" "c3"])
                :delivery (gen/elements [nil nil :summary :steer :cancel])
                ;; A :sent row whose file the session has not taken yet.
                :file? gen/boolean))

(def gen-round
  "One round: a pass that crashes after CRASH effects (nil: it completes),
  then the sessions that scan their mailbox (one flag per conversation)."
  ;; A send is followed by its :outbox-sent! command, so an odd count often
  ;; crashes between the two: the resend-after-crash path.
  (gen/hash-map :crash (gen/frequency [[2 (gen/return nil)] [1 (gen/choose 0 6)] [2 (gen/elements [1 3 5 7])]])
                :scans (gen/vector gen/boolean 4)))

(def gen-worker-entry
  (gen/hash-map :state (gen/elements [:queued :starting :working :working :cancelling :done :failed :cancelled])
                :paused? (gen/frequency [[4 (gen/return false)] [1 (gen/return true)]])))

(def gen-case
  "{:rows :workers :router-paused? :rounds}: the outbox, each conversation's
  Worker state (with optional :paused), Router pause state, and the passes run."
  (gen/hash-map
   :rows (gen/frequency
          [[4 (gen/vector gen-row 0 8)]
           ;; All-summary Router batch to ensure summary-holding is regularly exercised.
           [1 (gen/let [n (gen/choose 1 3)
                        extra (gen/vector (gen/hash-map :state (gen/elements [:pending :sent])
                                                        :conversation (gen/elements ["c1" "c2" "c3"])
                                                        :delivery (gen/elements [nil :steer :cancel])
                                                        :file? gen/boolean) 0 3)]
                (into (vec (repeat n {:state :pending :conversation "router" :delivery :summary :file? false})) extra))]])
   :router-paused? (gen/frequency [[4 (gen/return false)] [1 (gen/return true)]])
   :workers (gen/hash-map "c1" gen-worker-entry
                          "c2" gen-worker-entry
                          "c3" gen-worker-entry)
   :rounds (gen/vector gen-round 2 7)))
