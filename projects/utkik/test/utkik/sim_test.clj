(ns utkik.sim-test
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
