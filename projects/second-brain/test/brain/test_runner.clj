(ns brain.test-runner
  (:require [clojure.test :as t]))

(def namespaces '[brain.url-test brain.db-test brain.index-test brain.chrome-test brain.html-test brain.folder-tags-test
                  brain.x-test brain.x-api-test brain.github-test brain.enrich-test brain.retry-test brain.summarize-test brain.radar-test brain.export-test
                  brain.web-test brain.api-test])

(defn run [& _]
  (apply require namespaces)
  (let [{:keys [fail error]} (apply t/run-tests namespaces)]
    (System/exit (if (zero? (+ fail error)) 0 1))))
