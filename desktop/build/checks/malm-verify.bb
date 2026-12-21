#!/usr/bin/env snabb
;; Runs `malm verify` and `malm quint` on one or more .malm modules.
;; Used by checks.edn rules for roder, root-helper, and beatdropd-pw.
;; --fresh also requires each module's checked-in <name>_malm.zig to equal a fresh
;; `malm emit-module --fmt`, so the Zig a daemon runs is the Zig Z3 and Quint checked
;; (needs zig: MALM_ZIG or zig on PATH).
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

(defn fresh? [malm f]
  (let [checked-in (str/replace f #"\.malm$" "_malm.zig")
        out (str (fs/create-temp-file {:suffix ".zig"}))]
    (try
      (cond
        (not (fs/exists? checked-in))
        (do (println (str "FAIL " f ": no checked-in " checked-in)) false)
        (not (run-cmd malm ["emit-module" f "-o" out "--fmt"])) false
        (not= (slurp out) (slurp checked-in))
        (do (println (str "FAIL " checked-in " is stale: run malm emit-module " f " -o " checked-in " --fmt")) false)
        :else (do (println (str "fresh " checked-in)) true))
      (finally (fs/delete-if-exists out)))))

(let [fresh-flag (some #{"--fresh"} *command-line-args*)
      files (remove #{"--fresh"} *command-line-args*)
      malm (find-malm)]
  (when (empty? files)
    (binding [*out* *err*] (println "usage: malm-verify.bb [--fresh] FILE.malm ..."))
    (System/exit 2))
  (let [ok? (every? (fn [f]
                      (and (or (not fresh-flag) (fresh? malm f))
                           (run-cmd malm ["verify" f])
                           (run-cmd malm ["quint" f])))
                    files)]
    (System/exit (if ok? 0 1))))
