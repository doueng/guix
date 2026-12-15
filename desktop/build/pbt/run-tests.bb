#!/usr/bin/env snabb
;; run-tests.bb FILE...: run the clojure.test namespaces of test FILES and exit
;; 1 when any test fails, the command mut runs per mutant in a Clojure repo
;; ({tests} in pbt/gate.edn). Give the repo's classpath with -cp.
(require '[clojure.string :as str] '[clojure.test :as t])

(def nss
  (vec (for [f *command-line-args*]
         (symbol (second (re-find #"\(ns\s+(?:\^\{[^}]*\}\s+)?([^\s)]+)" (slurp f)))))))

(when (empty? nss) (println "run-tests.bb: no test files") (System/exit 0))
(apply require nss)
(let [{:keys [fail error]} (apply t/run-tests nss)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
