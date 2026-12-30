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
(def malm (env-or "MALM" (str repo-root "/projects/malm/bin/malm")))

(def base-env
  (merge (into {} (System/getenv))
         {"MALM_ZIG" zig
          "MALM_Z3" z3
          "MALM_QUINT" quint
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

(defn cleanup! []
  (doseq [f ["grove_bench" "grove_bench_safe"]]
    (fs/delete-if-exists (fs/path dir f)))
  (doseq [d ["_apalache-out" "tmp"]]
    (let [p (fs/path dir d)]
      (when (fs/exists? p)
        (fs/delete-tree p)))))

(try
  (println "=== RUNA (Project 06) Grove AST-CRDT, Fractional PosKey & Moldable Suite ===")

  ;; Prototype A: Quint typecheck, sequential order-independence tests, Apalache SMT BMC,
  ;; and pinned-seed randomized simulation + 5 non-vacuous coverage observations.
  (run! [quint "typecheck" "grove.qnt"])
  (run! [quint "test" "--main=grove" "grove.qnt"])
  (run! [quint "verify" "--main=grove_bmc" "--max-steps=4" "--invariant=bmcInvariants" "grove.qnt"])
  (run! [quint "run" "--main=grove" "--seed=0x5edcf0f9db5628df" "--max-steps=60" "--max-samples=3000" "--invariant=allInvariants" "--verbosity=1" "grove.qnt"])
  (doseq [[obs seed] [["obs_cycle_conflict_materialized" "0x17b1a5ac2c77843b"]
                      ["obs_ref_conflict_materialized" "0xfa705d842e2a2db3"]
                      ["obs_slot_conflict_materialized" "0x20f12f36b37edb62"]
                      ["obs_divergent_order_converged" "0xd080cbc37771e3b5"]
                      ["obs_concurrent_sibling_insert_clean" "0x42a1b2c3d4e5f607"]]]
    (run! [quint "run" "--main=grove" (str "--seed=" seed) "--max-steps=60" "--max-samples=1000" "--no-invariant" (str "--observation=" obs) "--verbosity=1" "grove.qnt"]))

  ;; Prototype B: Malm Z3 verification (34/34), formatted Zig emission, ReleaseSafe check,
  ;; and ReleaseFast pinned Firestorm P-core deep-forest diff-fuzzer & full-pipeline benchmark
  ;; (running BOTH Z3-verified Malm `would_create_cycle` and DSU side-by-side!).
  (run! [malm "verify" "grove_core.malm" "--fail-on-unknown" "--manifest"])
  (run! [malm "emit-module" "grove_core.malm" "-o" "grove_core_malm.zig" "--fmt"])
  (run! [zig "ast-check" "grove_core_malm.zig"])
  (run! [zig "build-exe" "-O" "ReleaseSafe" "grove_bench.zig" "-femit-bin=grove_bench_safe"])
  (run! ["./grove_bench_safe"])
  (run! [zig "build-exe" "-O" "ReleaseFast" "grove_bench.zig" "-femit-bin=grove_bench"])
  (run! [taskset "-c" "4" "./grove_bench"])

  ;; Prototype C: Lossless CST round-trip across ALL .malm & .clj files, real jj line vs word
  ;; baseline, GumTree-style text-to-AST differ, adversarial capture + fractional sibling insert,
  ;; negative typecheck + dual-branch slot-conflict eval, honest unrooted counts, snabb scaling,
  ;; strict segel natives.zig-conformant micro_instrument.edn, and real jj log conflict audit.
  (run! [snabb-bin "runa_proto.clj"])
  (println "ALL RUNA CHECKS PASSED")
  (finally
    (cleanup!)))
