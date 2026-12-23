;; Building and running emitted Zig for the tests and the benchmark.
;; MALM_ZIG names the compiler (check.sh sets it). Each process builds in its
;; own directory (malm.scratch), so two test runs at once do not overwrite each
;; other's binaries, and all share the .zig-cache beside it.
(ns malm.zig
  (:require [clojure.java.shell :as sh]
            [clojure.string :as str]
            [malm.scratch :as scratch]))

(defn zig-bin [] (or (System/getenv "MALM_ZIG") "zig"))

(defn cache-flags
  "Arguments that point a zig build-exe or zig test at the shared cache."
  []
  ["--cache-dir" (str scratch/shared-root "/.zig-cache")])

(defn work-dir
  "This process's own build directory."
  []
  scratch/dir)

(defn build!
  "Compiles source to an executable named stem in the work directory with
  Zig's mode (\"ReleaseSafe\", ...). {:bin path} or {:error text}."
  [source stem mode & extra]
  (let [dir (work-dir)
        src (str dir "/" stem ".zig")
        bin (str dir "/" stem)]
    (spit src source)
    (let [{:keys [exit err]} (apply sh/sh (zig-bin) "build-exe" (str "-O" mode) (str "-femit-bin=" bin)
                                    (concat (cache-flags) extra [src :dir dir]))]
      (if (zero? exit) {:bin bin :src src} {:error err :src src}))))

(def trap-kinds
  {"integer overflow" :overflow
   "division by zero" :div-zero
   "integer does not fit in destination type" :cast
   "integer part of floating point value out of bounds" :cast
   "index out of bounds" :bounds
   "precondition failed" :precondition
   "postcondition failed" :postcondition
   "struct invariant failed" :contract
   "loop bound exceeded" :bound})

(defn outcome
  "What running bin with args gave: {:value text}, {:trap kind} or {:other ...}."
  [bin & args]
  ;; A hang is an outcome too (rem MIN -1 once spun forever). The limit is
  ;; CPU time, which a busy machine does not use up while the program waits its
  ;; turn; timeout only ends a program that sleeps.
  (let [{:keys [exit out err]} (apply sh/sh "timeout" "300" "sh" "-c" "ulimit -t 10; exec \"$0\" \"$@\"" bin args)]
    (cond (zero? exit) {:value (str/trim out)}
          (= 70 exit) (if-let [k (some (fn [[msg k]] (when (str/includes? err msg) k)) trap-kinds)]
                        {:trap k} {:other err :exit exit})
          :else {:other err :exit exit})))
