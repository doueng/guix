(ns rexmux.test-runner
  (:require [clojure.test :as t]))

(def namespaces '[rexmux.schema-test rexmux.registry-test rexmux.agents-test rexmux.engine-test])

(defn -main [& _]
  (apply require namespaces)
  (let [{:keys [fail error]} (apply t/run-tests namespaces)]
    (System/exit (if (zero? (+ fail error)) 0 1))))
