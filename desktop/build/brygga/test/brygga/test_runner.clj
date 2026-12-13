(ns brygga.test-runner
  (:require [clojure.test :as t]
            [brygga.cells-test]
            [brygga.connect-mbt-test]
            [brygga.connection-test]
            [brygga.external-test]
            [brygga.revive-test]
            [brygga.hints-test]
            [brygga.keep-test]
            [brygga.keys-test]
            [brygga.latency-test]
            [brygga.model-test]
            [brygga.obs-latency-test]
            [brygga.names-test]
            [brygga.rex-test]
            [brygga.start-local-test]
            [brygga.stream-test]
            [brygga.windows-test]))

(defn -main [& _]
  (let [{:keys [fail error]} (t/run-tests 'brygga.cells-test 'brygga.keys-test 'brygga.model-test 'brygga.hints-test 'brygga.connection-test 'brygga.connect-mbt-test 'brygga.names-test 'brygga.rex-test 'brygga.stream-test 'brygga.revive-test 'brygga.keep-test 'brygga.windows-test 'brygga.external-test 'brygga.latency-test 'brygga.obs-latency-test 'brygga.start-local-test)]
    (System/exit (if (zero? (+ fail error)) 0 1))))
