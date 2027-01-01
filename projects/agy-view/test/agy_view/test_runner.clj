(ns agy-view.test-runner
  (:require [agy-view.integration-test]
            [clojure.test :as t]))

(defn -main [& _args]
  (let [{:keys [fail error]} (t/run-tests 'agy-view.integration-test)]
    (System/exit (if (zero? (+ fail error)) 0 1))))
