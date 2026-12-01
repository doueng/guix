(ns rexg.test-runner
  (:require [clojure.test :as t]
            [rexg.connect-mbt-test]
            [rexg.connection-test]
            [rexg.external-test]
            [rexg.revive-test]
            [rexg.hints-test]
            [rexg.keep-test]
            [rexg.keys-test]
            [rexg.latency-test]
            [rexg.model-test]
            [rexg.names-test]
            [rexg.pane-test]
            [rexg.replies-test]
            [rexg.resize-mbt-test]
            [rexg.rex-test]
            [rexg.screen-test]
            [rexg.start-local-test]
            [rexg.stream-test]
            [rexg.windows-test]))

(defn -main [& _]
  (let [{:keys [fail error]} (t/run-tests 'rexg.keys-test 'rexg.model-test 'rexg.hints-test 'rexg.screen-test 'rexg.connection-test 'rexg.connect-mbt-test 'rexg.names-test 'rexg.rex-test 'rexg.stream-test 'rexg.resize-mbt-test 'rexg.pane-test 'rexg.replies-test 'rexg.revive-test 'rexg.keep-test 'rexg.windows-test 'rexg.external-test 'rexg.latency-test 'rexg.start-local-test)]
    (System/exit (if (zero? (+ fail error)) 0 1))))
