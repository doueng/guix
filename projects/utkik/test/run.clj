#!/usr/bin/env snabb
;; snabb test/run.clj [NS...]: utkik's tests, through the compiled Malm core.
(require '[clojure.test :as t])
(let [root (-> (java.io.File. *file*) .getAbsoluteFile .getParentFile .getParentFile)]
  (doseq [d ["src" "test"]]
    (babashka.classpath/add-classpath (str (java.io.File. root d)))))
(def namespaces
  (or (seq (map symbol *command-line-args*))
      '[utkik.core-test utkik.store-test utkik.outbox-test utkik.super-test utkik.ticket-lifecycle-test utkik.exec-assign-test utkik.server-test utkik.reads-test utkik.cli-test utkik.varv-conn-test utkik.agy-conn-test
        utkik.acp-props-test utkik.agy-acp-test]))
(apply require namespaces)
(let [{:keys [fail error]} (apply t/run-tests namespaces)]
  (shutdown-agents)
  (System/exit (if (zero? (+ fail error)) 0 1)))
