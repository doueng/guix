#!/usr/bin/env snabb
;; snabb test/run.clj: utkik's tests, through the compiled Malm core.
(require '[clojure.test :as t])
(let [root (-> (java.io.File. *file*) .getAbsoluteFile .getParentFile .getParentFile)]
  (doseq [d ["src" "test"]]
    (babashka.classpath/add-classpath (str (java.io.File. root d)))))
(require 'utkik.core-test)
(let [{:keys [fail error]} (t/run-tests 'utkik.core-test)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
