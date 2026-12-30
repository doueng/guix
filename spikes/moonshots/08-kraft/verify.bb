#!/usr/bin/env snabb
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.edn :as edn]
         '[clojure.string :as str])

(def dir (str (fs/parent (fs/real-path *file*))))
(def repo-root (str (fs/parent (fs/parent (fs/parent dir)))))

(defn env-or [k default]
  (or (not-empty (System/getenv k)) default))

(def zig (env-or "ZIG" "/gnu/store/sjs9ris3fapl5g8dv2aa61zp6mrm9249-zig-0.17.1/bin/zig"))
(def z3 (env-or "Z3" "/gnu/store/z58aam052rjj9fmzxq8rrfg1lhn3v1b5-z3-4.13.0/bin/z3"))
(def snabb-bin (env-or "SNABB" "/gnu/store/7mrlh03s3dqjh011nqkyysqfi2xxqn20-snabb-0.5.0/bin/snabb"))
(def quint (env-or "QUINT" "/gnu/store/46bgprhpxds4vll6zvw4y43hn0pwg49x-quint-0.34.0/bin/quint"))
(def gcc (env-or "GCC" "/gnu/store/g7gzks9wzsnrkid81cvmx3q121h61gbz-gcc-14.3.0/bin/gcc"))
(def perf-bin (env-or "PERF" "/gnu/store/kjpqsz1ih059wk7nf50701zbpr4pl4j1-perf-7.3.9/bin/perf"))
(def taskset-bin (env-or "TASKSET" "/run/current-system/profile/bin/taskset"))
(def sqlite-lib (env-or "SQLITE_LIB" "/gnu/store/c3zrin1n8gk1kqnbanqaamfd4lyq0npj-sqlite-3.53.4/lib/libsqlite3.so.0"))
(def malm (env-or "MALM" (str repo-root "/projects/malm/bin/malm")))

(def base-env
  (merge (into {} (System/getenv))
         {"MALM_ZIG" zig
          "MALM_Z3" z3
          "MALM_QUINT" quint
          "SQLITE_LIB" sqlite-lib
          "PATH" (str (fs/parent snabb-bin) ":" (fs/parent zig) ":" (fs/parent z3) ":" (fs/parent quint) ":" (System/getenv "PATH"))}))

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

(defn run-sigkill-experiment!
  "Experiment 3: Real OS SIGKILL (kill -9) watchdog test comparing:
     - :naive post-exec SQLite commit (proves at-least-once duplicates!)
     - :two-phase intent record + idempotency key (proves 0 logical duplicates!)"
  [env2 out-dir]
  (let [cp-lib (str repo-root "/desktop/lib")
        ;; Delays in ms chosen to land across the compile->sleep(45ms)->commit windows
        delays [140 190 240 290 340 390 165 215 265 315]
        run-suite
        (fn [mode]
          (let [flag (if (= mode :naive) "--sigkill-naive-run" "--sigkill-twophase-run")
                mode-dir (fs/path out-dir (str "sigkill-" (name mode)))]
            (when (fs/exists? mode-dir) (fs/delete-tree mode-dir))
            (fs/create-dirs mode-dir)
            (reduce
             (fn [acc [idx delay-ms]]
               (let [run-id (format "%s-%02d" (name mode) idx)
                     db-path (str (fs/path mode-dir (str run-id ".db")))
                     sink-path (str (fs/path mode-dir (str run-id "-sink.db")))
                     child (p/process [snabb-bin "-cp" cp-lib "kraft.clj" flag db-path sink-path run-id "45"]
                                      {:dir dir :extra-env env2 :out :string :err :string})]
                 (Thread/sleep (long delay-ms))
                 (let [killed? (when (.isAlive ^Process (:proc child))
                                 (.destroyForcibly ^Process (:proc child))
                                 true)
                       res1 @child]
                   ;; Resume in a completely fresh OS process (with window=0 so recovery finishes fast)
                   (let [res2 (capture! {:extra-env env2}
                                        [snabb-bin "-cp" cp-lib "kraft.clj" flag db-path sink-path run-id "0"])
                         _ (when-not (zero? (:exit res2))
                             (throw (ex-info "SIGKILL resume failed" {:mode mode :run-id run-id :err (:err res2)})))
                         summary2 (edn/read-string (str/trim (:out res2)))
                         insp (capture! {:extra-env env2}
                                        [snabb-bin "-cp" cp-lib "kraft.clj" "--sigkill-inspect" (name mode) sink-path run-id])
                         insp-edn (edn/read-string (str/trim (:out insp)))
                         dup-cnt (count (:duplicates insp-edn))
                         tel (:telemetry summary2)]
                     (-> acc
                         (update :trials inc)
                         (update :sigkills + (if (and killed? (= 137 (:exit res1))) 1 0))
                         (update :dup-trials + (if (pos? dup-cnt) 1 0))
                         (update :dup-events + dup-cnt)
                         (update :replayed + (:replayed tel 0))
                         (update :reconciled-pending + (:reconciled-pending tel 0))
                         (update :sink-dedups + (:sink-dedups tel 0)))))))
             {:mode mode :trials 0 :sigkills 0 :dup-trials 0 :dup-events 0
              :replayed 0 :reconciled-pending 0 :sink-dedups 0}
             (map-indexed vector delays))))]
    (println "\n=========================================================================")
    (println "KRAFT Experiment 3 — Real SIGKILL (kill -9) Crash-Resume Watchdog Suite")
    (println "=========================================================================")
    (let [naive-res (run-suite :naive)
          tp-res (run-suite :two-phase)]
      (println (format "  Naive post-exec SQLite commit (%d trials, %d SIGKILLs exit=137):"
                       (:trials naive-res) (:sigkills naive-res)))
      (println (format "    Trials with duplicate side-effect exec: %d/%d (%d total duplicate step execs; %d steps replayed)"
                       (:dup-trials naive-res) (:trials naive-res) (:dup-events naive-res) (:replayed naive-res)))
      (println (format "  Two-phase intent + idempotency key (%d trials, %d SIGKILLs exit=137):"
                       (:trials tp-res) (:sigkills tp-res)))
      (println (format "    Logical duplicate side effects: %d/%d | Pending intents reconciled: %d (sink dedups: %d) | Committed replayed: %d"
                       (:dup-events tp-res) (:trials tp-res) (:reconciled-pending tp-res)
                       (:sink-dedups tp-res) (:replayed tp-res)))
      (assert (>= (:sigkills naive-res) 5) "Naive suite must land real SIGKILLs (exit 137)")
      (assert (pos? (:dup-trials naive-res))
              "Naive post-exec commit MUST demonstrate at-least-once duplicates under SIGKILL!")
      (assert (>= (:sigkills tp-res) 5) "Two-phase suite must land real SIGKILLs (exit 137)")
      (assert (pos? (:reconciled-pending tp-res))
              "Two-phase suite must hit real pending-intent crash windows!")
      (assert (zero? (:dup-events tp-res))
              "Two-phase intent + idempotency key MUST have 0 logical duplicates!")
      (println "  SIGKILL_CRASH_RESUME_EXPERIMENT: PASS (at-least-once naive duplicates reproduced; two-phase idempotent recovery 0 logical duplicates)"))))

(println "=== KRAFT (Project 08) Audit-Revised Verification & Experiment Suite ===")
(def out-dir (str dir "/out"))
(def env2 (assoc base-env "KRAFT_OUT_DIR" out-dir))

(try
  (fs/create-dirs out-dir)
  ;; 1. Prototype A: Native AArch64 Stack-Switching + Real HW PMU + 8-Frame Outer-Return RAS Test
  (run! {:extra-env env2} [gcc "-O3" "-Wall" "-Wextra" "-Werror" "-std=c11" "effect_switch.c" "-lm" "-o" "effect_switch"])
  (run! {:extra-env env2} ["./effect_switch"])
  (when (and (fs/executable? perf-bin) (fs/executable? taskset-bin))
    (println "\n=== Independent perf stat Cross-Check (Firestorm CPU 4, 2M ops, deep8 outer-return RAS) ===")
    (doseq [variant ["deep8_ret" "deep8_bl_br" "deep8_adr_b"]]
      (let [r (capture! {:extra-env env2}
                        [perf-bin "stat" "-e"
                         "apple_firestorm_pmu/cycles/u,apple_firestorm_pmu/instructions/u,apple_firestorm_pmu/branches/u,apple_firestorm_pmu/branch-misses/u"
                         taskset-bin "-c" "4" "./effect_switch" "--run" variant "4" "2000000"])]
        (when-not (zero? (:exit r))
          (binding [*out* *err*] (println "perf stat failed for" variant ":" (:err r)))
          (System/exit 1))
        (println (str "  [" variant "]"))
        (doseq [line (str/split-lines (str (:out r) "\n" (:err r)))
                :when (or (str/includes? line "apple_firestorm_pmu")
                          (str/includes? line "time elapsed"))]
          (println "   " (str/trim line))))))

  ;; 2. Prototype B: Audited Store, Authentic DAG, M1 Regressions, Real /gnu/store ELF FastCDC
  (run! {:extra-env env2} [snabb-bin "-cp" (str repo-root "/desktop/lib") "kraft.clj"])

  ;; 3. Experiment 3: Real SIGKILL (kill -9) Naive vs Two-Phase Intent + Idempotency Key
  (run-sigkill-experiment! env2 out-dir)

  ;; 4. Prototype C: Quint 0.34.0 Typecheck, Witness Tests, TLC Exhaustive Verify, & Randomized Sim
  (println "\n=== Prototype C — Quint 0.34.0 (TLC Model Check + Randomized Simulation) ===")
  (run! [quint "typecheck" "kraft_effects.qnt"])
  (run! [quint "test" "--main=kraft_effects" "kraft_effects.qnt"])
  (let [tlc-naive (capture! [quint "verify" "--backend=tlc" "--main=kraft_effects"
                             "--step=naiveOnlyStep" "--invariant=inv_naive_no_duplicate" "kraft_effects.qnt"])
        combined-naive (str (:out tlc-naive) "\n" (:err tlc-naive))]
    (when (or (zero? (:exit tlc-naive))
              (not (str/includes? combined-naive "Error: Invariant q_inv is violated")))
      (binding [*out* *err*]
        (println "FAIL: TLC did not refute inv_naive_no_duplicate as expected!")
        (println combined-naive))
      (System/exit 1))
    (println "TLC_REFUTED: inv_naive_no_duplicate (expected 4-state crash-between-exec-and-commit counterexample found!)"))
  (let [tlc-tp (capture! [quint "verify" "--backend=tlc" "--main=kraft_effects"
                          "--step=twoPhaseOnlyStep" "--invariant=durable_sound_invariants" "kraft_effects.qnt"])
        combined-tp (str (:out tlc-tp) "\n" (:err tlc-tp))]
    (when (or (not (zero? (:exit tlc-tp)))
              (not (str/includes? combined-tp "Model checking completed. No error has been found.")))
      (binding [*out* *err*]
        (println "FAIL: TLC exhaustive check of twoPhaseOnlyStep failed!")
        (println combined-tp))
      (System/exit 1))
    (doseq [line (str/split-lines combined-tp)
            :when (or (str/includes? line "Model checking completed")
                      (str/includes? line "states generated")
                      (str/includes? line "depth of the complete"))]
      (println "TLC_EXHAUSTIVE:" (str/trim line))))
  (println "QUINT_RANDOMIZED_SIM (NOT a proof; pinned seed 0x4b5241465408, 2000 x 60 steps):")
  (run! [quint "run" "--main=kraft_effects" "--max-steps=60" "--max-samples=2000"
         "--seed=0x4b5241465408" "--verbosity=1" "--invariant=all_sound_invariants" "kraft_effects.qnt"])
  (doseq [probe ["reach_revert_hit_probe" "reach_twophase_dedup_probe" "reach_naive_dup_probe"]]
    (let [r (capture! [quint "run" "--main=kraft_effects" "--max-steps=60" "--max-samples=800"
                       "--seed=0x4b5241465408" "--verbosity=1" (str "--invariant=" probe) "kraft_effects.qnt"])
          out (str (:out r) "\n" (:err r))]
      (when (or (zero? (:exit r)) (not (str/includes? out "[violation]")))
        (binding [*out* *err*] (println "FAIL: non-vacuity probe did not emit [violation]:" probe))
        (System/exit 1))
      (println "REACHED [violation]:" probe)))

  ;; 5. Prototype D: Malm + Z3 4.13.0 Verified Decision Guard Kernels
  (println "\n=== Prototype D — Malm + Z3 4.13.0 Verified Guard Kernels ===")
  (run! [malm "verify" "kraft_core.malm" "--fail-on-unknown"])
  (run! [malm "emit-module" "kraft_core.malm" "-o" "kraft_core_malm.zig"])
  (println "ALL KRAFT CHECKS PASSED")
  (finally
    ;; Keep workspace clean of compiled binaries & scratch artifacts
    (fs/delete-if-exists (fs/path dir "effect_switch"))
    (when (fs/exists? (fs/path dir "_apalache-out"))
      (fs/delete-tree (fs/path dir "_apalache-out")))
    (when (fs/exists? (fs/path dir "tmp"))
      (fs/delete-tree (fs/path dir "tmp")))
    (when (fs/exists? out-dir)
      (fs/delete-tree out-dir))))
