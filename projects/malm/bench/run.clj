;; The benchmark: each bench/*.malm against its hand-written bench/*.zig.
;; Measures what the design promises: run time within 5% of Zig
;; (ReleaseFast, hyperfine), binary size (ReleaseSmall, stripped), the front
;; end's time (snabb: read, expand, check, emit) and Zig's compile time per
;; mode. Writes results/bench.edn. Run alone on a quiet machine:
;;   MALM_ZIG=... snabb -cp src:test bench/run.clj
(ns malm.bench
  (:require [babashka.fs :as fs]
            [clojure.java.shell :as sh]
            [cheshire.core :as json]
            [clojure.pprint]
            [clojure.string :as str]
            [malm.core :as m]))

(def zig (or (System/getenv "MALM_ZIG") "zig"))
(def out-dir (str (fs/create-dirs (str (System/getProperty "java.io.tmpdir") "/malm-bench"))))

(defn ms [t0] (/ (- (System/nanoTime) t0) 1e6))

(defn compile! [src stem mode]
  (let [t0 (System/nanoTime)
        bin (str out-dir "/" stem "-" mode)
        {:keys [exit err]} (apply sh/sh zig "build-exe" (str "-O" mode) (str "-femit-bin=" bin)
                                  (concat (when (= mode "ReleaseSmall") ["-fstrip"]) [src :dir out-dir]))]
    (when-not (zero? exit) (throw (ex-info err {})))
    {:bin bin :compile-ms (ms t0) :bytes (fs/size bin)}))

(defn hyperfine [bins]
  (let [json (str out-dir "/hf.json")]
    ;; Pinned to one performance core (CPU 4 on the M1): unpinned, a run
    ;; that lands on an efficiency core takes twice as long.
    (apply sh/sh "hyperfine" "-N" "-w" "2" "-r" "15" "--export-json" json (map #(str "taskset -c 4 " %) bins))
    (mapv (fn [{s :summary}]
            {:median-ms (* 1000 (get-in s [:time_wall_clock :median]))
             :min-ms (* 1000 (get-in s [:time_wall_clock :min]))
             :instructions (get-in s [:instructions :max])
             :peak-rss (get-in s [:memory_peak_resident :max])})
          (:results (json/parse-string (slurp json) true)))))

(defn front-end-ms
  "Median of 21 runs of the whole front end on source s, warm."
  [s]
  (let [ts (sort (for [_ (range 21)] (let [t0 (System/nanoTime)] (m/zig s) (ms t0))))]
    (nth ts 10)))

(defn bench [k]
  (let [malm-src (slurp (str "bench/" k ".malm"))
        zig-out (str out-dir "/" k "-malm.zig")
        _ (spit zig-out (m/zig malm-src))
        hand (str (fs/absolutize (str "bench/" k ".zig")))
        builds (into {} (for [[who src] [[:malm zig-out] [:zig hand]]
                              mode ["ReleaseFast" "ReleaseSafe" "ReleaseSmall"]]
                          [[who mode] (compile! src (str k "-" (name who)) mode)]))
        outputs (into {} (for [who [:malm :zig]] [who (str/trim (:out (sh/sh (:bin (builds [who "ReleaseFast"])))))]))
        [fast-m fast-z safe-m safe-z] (hyperfine (map #(:bin (builds %)) [[:malm "ReleaseFast"] [:zig "ReleaseFast"] [:malm "ReleaseSafe"] [:zig "ReleaseSafe"]]))]
    {:kernel k
     :same-output (apply = (vals outputs)) :output (:malm outputs)
     :front-end-ms (front-end-ms malm-src)
     :run {:fast {:malm fast-m :zig fast-z :ratio (/ (:median-ms fast-m) (:median-ms fast-z))}
           :safe {:malm safe-m :zig safe-z :ratio (/ (:median-ms safe-m) (:median-ms safe-z))}}
     :small-bytes {:malm (:bytes (builds [:malm "ReleaseSmall"])) :zig (:bytes (builds [:zig "ReleaseSmall"]))}
     :compile-ms (into {} (for [[[who mode] b] builds] [(str (name who) " " mode) (Math/round (:compile-ms b))]))}))

(let [rs (mapv bench ["collatz" "fnv" "clip"])]
  (fs/create-dirs "results")
  (spit "results/bench.edn" (with-out-str (clojure.pprint/pprint rs)))
  (clojure.pprint/pprint rs))
