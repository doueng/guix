(ns varv.sim-perf-test
  "Throughput gate for the Stage 1 VOPR simulation sweep, kept separate from
  varv.sim-test so wall-clock timing is never mixed into functional DST runs."
  (:require [clojure.test :refer [deftest is use-fixtures]]
            [varv.hermetic :as hermetic]
            [varv.sim-test :as sim-test]))

(use-fixtures :once hermetic/own-fixture)

(deftest ^:perf hundred-thousand-virtual-hours-run-within-two-minutes
  (let [t0 (System/currentTimeMillis)
        _ (sim-test/hundred-thousand-hour-sweep)
        elapsed-ms (- (System/currentTimeMillis) t0)]
    (is (< elapsed-ms 120000) (str "100k virtual hours must run in < 2 min, took " elapsed-ms " ms"))))
