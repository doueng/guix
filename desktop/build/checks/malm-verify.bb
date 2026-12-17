#!/usr/bin/env snabb
;; Runs `malm verify` and `malm quint` on one or more .malm modules.
;; Used by checks.edn rules for roder, root-helper, and beatdropd-pw.
(ns malm-verify
  (:require [babashka.fs :as fs]
            [clojure.java.shell :as sh]
            [clojure.string :as str]))

(defn find-malm []
  (or (System/getenv "MALM")
      (let [cands [(str (System/getProperty "user.home") "/projects/malm/bin/malm")]]
        (first (filter fs/executable? cands)))
      "malm"))

(defn run-cmd [cmd args]
  (let [r (apply sh/sh cmd args)]
    (when-not (str/blank? (:out r)) (print (:out r)))
    (when-not (str/blank? (:err r)) (binding [*out* *err*] (print (:err r))))
    (flush)
    (zero? (:exit r))))

(let [files *command-line-args*
      malm (find-malm)]
  (when (empty? files)
    (binding [*out* *err*] (println "usage: malm-verify.bb FILE.malm ..."))
    (System/exit 2))
  (let [ok? (every? (fn [f]
                      (and (run-cmd malm ["verify" f])
                           (run-cmd malm ["quint" f])))
                    files)]
    (System/exit (if ok? 0 1))))
