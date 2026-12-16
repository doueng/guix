;; Building and running emitted Zig for the tests and the benchmark.
;; MALM_ZIG names the compiler (check.sh sets it); MALM_WORK the scratch
;; root (default <tmpdir>/malm-work). Each process builds in its own run-*
;; directory under it, so two test runs at once do not overwrite each
;; other's binaries (T514), and all share the root's .zig-cache, which makes
;; rebuilds of unchanged sources cheap (Zig locks its cache entries).
(ns malm.zig
  (:require [babashka.fs :as fs]
            [clojure.java.shell :as sh]
            [clojure.string :as str]))

(defn zig-bin [] (or (System/getenv "MALM_ZIG") "zig"))

(defn work-root []
  (doto (or (System/getenv "MALM_WORK") (str (System/getProperty "java.io.tmpdir") "/malm-work"))
    fs/create-dirs))

(defn cache-flags
  "Arguments that point a zig build-exe or zig test at the shared cache."
  []
  ["--cache-dir" (str (work-root) "/.zig-cache")])

(def ^:private run-dir
  (delay (let [d (str (fs/create-temp-dir {:dir (work-root) :prefix "run-"}))]
           (.addShutdownHook (Runtime/getRuntime) (Thread. #(fs/delete-tree d)))
           d)))

(defn work-dir
  "This process's own build directory."
  []
  @run-dir)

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
  ;; timeout: a hang is an outcome too (T500: rem MIN -1 spun forever)
  (let [{:keys [exit out err]} (apply sh/sh "timeout" "10" bin args)]
    (cond (zero? exit) {:value (str/trim out)}
          (= 70 exit) (if-let [k (some (fn [[msg k]] (when (str/includes? err msg) k)) trap-kinds)]
                        {:trap k} {:other err :exit exit})
          :else {:other err :exit exit})))
