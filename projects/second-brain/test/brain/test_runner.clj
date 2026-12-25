(ns brain.test-runner
  (:require [clojure.test :as t]))

(def namespaces '[brain.url-test brain.db-test brain.chrome-test brain.html-test
                  brain.x-test brain.x-api-test brain.enrich-test brain.summarize-test brain.export-test
                  brain.web-test])

(defn run [& _]
  (apply require namespaces)
  (let [{:keys [fail error]} (apply t/run-tests namespaces)]
    (System/exit (if (zero? (+ fail error)) 0 1))))
