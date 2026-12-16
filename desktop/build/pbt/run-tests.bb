#!/usr/bin/env snabb
(require '[clojure.string :as str] '[clojure.test :as t])

(def nss
  (vec (for [f *command-line-args*]
         (symbol (second (re-find #"\(ns\s+(?:\^\{[^}]*\}\s+)?([^\s)]+)" (slurp f)))))))

(when (empty? nss) (println "run-tests.bb: no test files") (System/exit 0))
(apply require nss)
(let [{:keys [fail error]} (apply t/run-tests nss)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
