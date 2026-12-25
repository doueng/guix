#!/usr/bin/env snabb
;; snabb test/run.clj [NS...]: the property tests, through build/spejare-gate.
(require '[clojure.test :as t])
(let [root (-> (java.io.File. *file*) .getAbsoluteFile .getParentFile .getParentFile)]
  (doseq [d ["src" "test"]]
    (babashka.classpath/add-classpath (str (java.io.File. root d)))))
(def namespaces
  (or (seq (map symbol *command-line-args*))
      '[spejare.gate-test spejare.broker-test spejare.boundary-test spejare.mcp-test]))
(apply require namespaces)
(let [{:keys [fail error]} (apply t/run-tests namespaces)]
  (shutdown-agents)
  (System/exit (if (zero? (+ fail error)) 0 1)))
