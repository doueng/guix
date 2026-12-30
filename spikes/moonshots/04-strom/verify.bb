#!/usr/bin/env snabb
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.string :as str])

(def dir (str (fs/parent (fs/real-path *file*))))
(def repo-root (str (fs/parent (fs/parent (fs/parent dir)))))

(defn env-or [k default]
  (or (not-empty (System/getenv k)) default))

(def zig (env-or "ZIG" "/gnu/store/sjs9ris3fapl5g8dv2aa61zp6mrm9249-zig-0.17.1/bin/zig"))
(def z3 (env-or "Z3" "/gnu/store/z58aam052rjj9fmzxq8rrfg1lhn3v1b5-z3-4.13.0/bin/z3"))
(def snabb-bin (env-or "SNABB" "/gnu/store/7mrlh03s3dqjh011nqkyysqfi2xxqn20-snabb-0.5.0/bin/snabb"))
(def quint (env-or "QUINT" "/gnu/store/46bgprhpxds4vll6zvw4y43hn0pwg49x-quint-0.34.0/bin/quint"))
(def taskset (env-or "TASKSET" "/run/current-system/profile/bin/taskset"))
(def factd-bin (env-or "FACTD" "/home/engstrand/.guix-home/profile/bin/factd"))
(def apalache-dir (str (fs/parent (env-or "APALACHE" "/home/engstrand/.guix-home/profile/bin/apalache-mc"))))
(def malm (env-or "MALM" (str repo-root "/projects/malm/bin/malm")))

(def base-env
  (merge (into {} (System/getenv))
         {"MALM_ZIG" zig
          "MALM_Z3" z3
          "MALM_QUINT" quint
          "PATH" (str (fs/parent snabb-bin) ":" (fs/parent zig) ":" (fs/parent z3) ":" (fs/parent quint) ":" apalache-dir ":" (System/getenv "PATH"))}))

(defn free-port []
  (with-open [s (java.net.ServerSocket. 0)]
    (.getLocalPort s)))

(defn run!
  ([cmd] (run! {} cmd))
  ([opts cmd]
   (let [res (apply p/sh (merge {:dir dir :extra-env base-env :out :inherit :err :inherit :continue true} opts) cmd)]
     (when-not (zero? (:exit res))
       (binding [*out* *err*]
         (println "FAIL (" (:exit res) "):" (str/join " " cmd)))
       (System/exit (:exit res)))
     res)))

(defn capture!
  ([cmd] (capture! {} cmd))
  ([opts cmd]
   (apply p/sh (merge {:dir dir :extra-env base-env :continue true} opts) cmd)))

(defn cleanup-binaries! []
  (doseq [f ["strom_bench" "strom_bench_safe" "strom_bench_fast" "factd_latency_bench"]]
    (let [p (fs/path dir f)]
      (when (fs/exists? p) (fs/delete p))))
  (let [ap (fs/path dir "_apalache-out")]
    (when (fs/exists? ap) (fs/delete-tree ap))))

(defn run-isolated-factd-latency! []
  (if-not (fs/executable? factd-bin)
    (println "[SKIP] Isolated real factd latency check (factd binary not found at" factd-bin ")")
    (let [tmp (str (fs/create-temp-dir {:prefix "strom-factd-iso-"}))
          sdir (str tmp "/state")
          rdir (str tmp "/run")
          sock (str rdir "/factd.sock")
          iso-env (merge base-env {"VIRKE_FACTS_DIR" sdir "VIRKE_FACTS_RUNTIME_DIR" rdir})]
      (fs/create-dirs sdir)
      (fs/create-dirs rdir)
      (let [proc (p/process [factd-bin "--dir" sdir "--runtime-dir" rdir]
                            {:dir tmp :extra-env iso-env :out :string :err :string})]
        (try
          (loop [i 0]
            (when (and (< i 60) (not (fs/exists? sock)))
              (Thread/sleep 50)
              (recur (inc i))))
          (when-not (fs/exists? sock)
            (throw (ex-info "Isolated factd failed to create socket" {:sock sock})))
          ;; Seed 1 datom so hot segment exists before watcher opens store
          (run! {:dir tmp :extra-env iso-env}
                [snabb-bin "-e"
                 "(let [r (snabb.facts/ring-open \"bench\" 13) e (snabb.facts/entity-id \"bench/lat\" \"1\")] (snabb.facts/ring-push! r e :bench/ping (System/currentTimeMillis)) (loop [i 0] (when (and (< i 40) (zero? (:hot-datoms (snabb.facts/status)))) (Thread/sleep 25) (recur (inc i)))) (snabb.facts/ring-close! r))"])
          (let [watch-code
                "(let [n 60 lats (atom [])] (snabb.facts/watch {:attrs #{:bench/lat} :max-events n} (fn [d] (swap! lats conj (/ (double (- (System/nanoTime) (:v d))) 1000.0)))) (let [s (vec (sort @lats)) c (count s) pct (fn [p] (nth s (min (dec c) (max 0 (dec (int (Math/ceil (/ (* c p) 100.0))))))))] (println (format \"Isolated real factd (srv.step(50)) n=%d/%d: min=%.2f ms  p50=%.2f ms  p95=%.2f ms  p99=%.2f ms  max=%.2f ms\" c n (/ (first s) 1000.0) (/ (pct 50) 1000.0) (/ (pct 95) 1000.0) (/ (pct 99) 1000.0) (/ (last s) 1000.0)))))"
                wproc (p/process [snabb-bin "-e" watch-code]
                                 {:dir tmp :extra-env iso-env :out :inherit :err :inherit})]
            (try
              (Thread/sleep 120)
              (run! {:dir tmp :extra-env iso-env}
                    [snabb-bin "-e"
                     "(let [n 60 r (snabb.facts/ring-open \"bench\" 13) e (snabb.facts/entity-id \"bench/lat\" \"1\")] (dotimes [i n] (Thread/sleep (+ 11 (mod (* i 17) 27))) (snabb.facts/ring-push! r e :bench/lat (System/nanoTime))) (Thread/sleep 150) (snabb.facts/ring-close! r))"])
              (let [res @wproc]
                (when-not (zero? (:exit res))
                  (throw (ex-info "Isolated factd watcher exited non-zero" {:exit (:exit res)}))))
              (finally
                (when (p/alive? wproc) (p/destroy wproc)))))
          (finally
            (when (p/alive? proc) (p/destroy proc))
            (try @proc (catch Throwable _ nil))
            (fs/delete-tree tmp)))))))

(try
  (println "=== STRÖM (Project 04) Audited Verification & Experiment Suite ===")
  (println "--- Gate 1: Malm/Z3 scalar DBSP helpers, hysteresis & bounded ring invariant ---")
  (run! [malm "verify" "dbsp_core.malm" "--fail-on-unknown"])
  (run! [malm "emit-rt" "-o" "malm_rt.zig"])
  (run! [malm "emit-module" "dbsp_core.malm" "-o" "dbsp_core_malm.zig" "--shared-rt" "./malm_rt.zig" "--mode" "fast"])

  (println "--- Gate 2: Quint randomized simulation (NOT exhaustive proof) + coverage witness ---")
  (run! [quint "run" "strom_timetravel.qnt" "--invariant=invAll" "--max-samples=2000" "--max-steps=40" "--seed=0x424242" "--verbosity=1"])
  (let [w (capture! [quint "run" "strom_timetravel.qnt" "--invariant=invWitnessNeverReached" "--max-samples=500" "--max-steps=40" "--seed=0x424242" "--verbosity=1"])]
    (when (zero? (:exit w))
      (binding [*out* *err*]
        (println "FAIL: Coverage witness invWitnessNeverReached was NOT violated — simulator failed to reach tombstone+post-assert+scrub state!"))
      (System/exit 1))
    (println "[CHECK] Quint coverage witness (invWitnessNeverReached violated -> post-tombstone asserts + scrub reached): PASS"))

  (println "--- Gate 2b: Apalache symbolic bounded model check (quint verify --main=strom_timetravel_bmc --max-steps=4) ---")
  (let [apa-dir (str (fs/create-temp-dir {:prefix "strom-apalache-"}))
        port (free-port)]
    (try
      (run! {:dir apa-dir}
            [quint "verify" (str "--server-endpoint=localhost:" port)
             "--main=strom_timetravel_bmc" "--invariant=invAll" "--max-steps=4"
             (str dir "/strom_timetravel.qnt")])
      (finally
        (fs/delete-tree apa-dir))))

  (println "--- Gate 3: Build & run strom_bench in BOTH -O ReleaseSafe (contracts ON) and -O ReleaseFast ---")
  (run! [zig "build-exe" "strom_bench.zig" "-O" "ReleaseSafe" "-femit-bin=strom_bench_safe"])
  (run! [zig "build-exe" "strom_bench.zig" "-O" "ReleaseFast" "-femit-bin=strom_bench_fast"])
  (run! [taskset "-c" "4" "./strom_bench_safe" "--cpu" "4"])
  (run! [taskset "-c" "4" "./strom_bench_fast" "--cpu" "4"])

  (println "--- Gate 3b: 30-trial variance sweeps (ReleaseFast & ReleaseSafe x CPU 4 P-core & CPU 0 E-core) ---")
  (run! [taskset "-c" "4" "./strom_bench_fast" "--cpu" "4" "--trials" "30" "--trials-only"])
  (run! [taskset "-c" "0" "./strom_bench_fast" "--cpu" "0" "--trials" "30" "--trials-only"])
  (run! [taskset "-c" "4" "./strom_bench_safe" "--cpu" "4" "--trials" "30" "--trials-only"])
  (run! [taskset "-c" "0" "./strom_bench_safe" "--cpu" "0" "--trials" "30" "--trials-only"])

  (println "--- Gate 4: Isolated transport latency (real factd 50 ms poll vs SPSC + Linux eventfd) ---")
  (run! [zig "build-exe" "factd_latency_bench.zig" "-O" "ReleaseFast" "-femit-bin=factd_latency_bench"])
  (run! ["./factd_latency_bench"])
  (run-isolated-factd-latency!)

  (println "ALL STRÖM CHECKS PASSED")
  (finally
    (cleanup-binaries!)))
