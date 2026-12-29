#!/usr/bin/env snabb
(require '[clojure.test :as t])
(let [root (-> (java.io.File. *file*) .getAbsoluteFile .getParentFile .getParentFile)]
  (doseq [d ["src" "test"]]
    (babashka.classpath/add-classpath (str (java.io.File. root d)))))
(def namespaces
  (or (seq (map symbol *command-line-args*))
      '[spejare.gate-test spejare.broker-test spejare.boundary-test spejare.controls-test spejare.mcp-test spejare.sim-test
        spejare.agent-test]))
(apply require namespaces)
(let [{:keys [fail error]} (apply t/run-tests namespaces)]
  (shutdown-agents)
  (System/exit (if (zero? (+ fail error)) 0 1)))
