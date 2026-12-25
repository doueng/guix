(ns utkik.sim-test
  "Deterministic simulation of the daemon on failing storage (utkik.sim.world).

  Promises, while writes tear, the disk fills, fsync fails, the WAL lock is
  refused and the power goes at any write or between any two, and while varv is
  down or its answer is lost:
  - what utkik acknowledged is in the log after every restart, in place, and a
    commit is there whole or not at all
  - a command sent again under its id runs once
  - varv carries each outbox row out once, first tries in commit order, and in
    the end every row is delivered or its failure told
  - utkik knows every Worker varv started for it, and stops those of a stopped
    ticket. The exception is a ticket stopped while the answer to its start is
    lost, whose Worker utkik cannot name
  - the same seed and tape give the same run, byte for byte.

  Soak: UTKIK_PROPS_SCALE=50 snabb test/run.clj utkik.sim-test.
  utkik.sim-mutations-test plants the bugs the simulation must catch."
  (:require [clojure.test :refer [deftest]]
            [clojure.test.check.properties :as prop]
            [utkik.props :as props]
            [utkik.sim.world :as world]))

(deftest storage-faults-lose-and-repeat-nothing
  (props/check
   "utkik on a failing disk" 60
   #{:crash :short-write :enospc :fsync :busy :recovered :restarted :retried :dead :client-resent :ticket-done
     :stopped-worker :answer-lost :power-cut-after-delivery :acknowledged-then-power-cut :varv-answered-a-repeat}
   (prop/for-all [c world/g-case]
     (let [{:keys [violation reach]} (world/run-tape c)]
       (run! props/reached! reach)
       (or (nil? violation) (throw (ex-info (pr-str violation) violation)))))))

(deftest the-same-seed-gives-the-same-run
  (props/check
   "double run" 15 #{:compared-a-crash}
   (prop/for-all [c world/g-case]
     (let [a (world/run-tape c)]
       (when (:crash (:reach a)) (props/reached! :compared-a-crash))
       (world/same-run? a (world/run-tape c))))))
