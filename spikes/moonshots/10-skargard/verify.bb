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
(def openssl (env-or "OPENSSL" "/gnu/store/r91nkd2y1cr1mb8ckjpl5y44svzad490-openssl-3.5.7/bin/openssl"))
(def py-bin (let [p (env-or "PYTHON3" "/gnu/store/4fiydi4cwbx94n1w147lyq8fmpc3xq8h-python-3.12.15/bin/python3")]
              (if (fs/executable? p) p "python3")))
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

(defn capture!
  ([cmd] (capture! {} cmd))
  ([opts cmd]
   (apply p/sh (merge {:dir dir :extra-env base-env :continue true} opts) cmd)))

(println "=== SKÄRGÅRD (Project 10) Post-Quantum Capability Mesh Suite (Post-Audit) ===")
(run! [quint "typecheck" "skargard_cap.qnt"])
(run! [quint "test" "skargard_cap.qnt" "--main=skargard_cap" "--max-samples=100"])

(println "--- Quint Apalache bounded SMT verification (--max-steps=1, inv_all) ---")
(let [apa-tmp (str (fs/create-temp-dir {:prefix "skargard-apalache-"}))]
  (try
    (run! {:dir apa-tmp}
          [quint "verify" (str dir "/skargard_cap.qnt") "--main=skargard_cap" "--invariant=inv_all" "--max-steps=1"])
    (finally
      (fs/delete-tree apa-tmp))))

(println "--- Quint randomized simulation (200 traces x 40 steps; NOT exhaustive proof) ---")
(run! [quint "run" "skargard_cap.qnt" "--main=skargard_cap" "--invariant=inv_all" "--max-steps=40" "--max-samples=200" "--seed=0x5ca1a9d" "--verbosity=1"])

(println "--- Malm Z3 SMT verification (26 functions) & inductive defmachine check ---")
(run! [malm "verify" "cap_mesh_core.malm" "--fail-on-unknown" "--manifest"])
(run! [malm "quint" "cap_mesh_core.malm"])

(let [bad (capture! [malm "verify" "cap_mesh_bad.malm" "--fail-on-unknown"])
      combined (str (:out bad) (:err bad))]
  (when (or (zero? (:exit bad)) (not (str/includes? combined "FAILED")))
    (binding [*out* *err*] (println "ERROR: cap_mesh_bad.malm unexpectedly passed Z3!"))
    (System/exit 1))
  (println "[OK] Z3 rejected cap_mesh_bad.malm cleanly:")
  (doseq [line (take 4 (remove str/blank? (str/split-lines combined)))]
    (println "  " line)))

(run! [malm "emit-module" "cap_mesh_core.malm" "-o" "cap_mesh_core_malm.zig" "--fmt"])

(try
  (println "--- Zig ReleaseSafe build & adversarial verify-path self-tests (12/12) ---")
  (run! [zig "build-exe" "-O" "ReleaseSafe" "skargard_bench.zig" "-femit-bin=skargard_bench_safe"])
  (run! ["./skargard_bench_safe"])

  (println "--- Zig ReleaseFast build, adversarial self-tests (12/12) & N=10,000 P-core 4 benchmarks ---")
  (run! [zig "build-exe" "-O" "ReleaseFast" "skargard_bench.zig" "-femit-bin=skargard_bench"])
  (if (fs/executable? taskset)
    (run! [taskset "-c" "4" "./skargard_bench"])
    (run! ["./skargard_bench"]))

  (when (fs/executable? openssl)
    (println "--- OpenSSL 3.5.7 P-core 4 cross-check (Ed25519 vs ML-DSA-65) ---")
    (if (fs/executable? taskset)
      (do
        (run! [taskset "-c" "4" openssl "speed" "-seconds" "1" "ed25519"])
        (run! [taskset "-c" "4" openssl "speed" "-seconds" "1" "-signature-algorithms" "ML-DSA-65"]))
      (do
        (run! [openssl "speed" "-seconds" "1" "ed25519"])
        (run! [openssl "speed" "-seconds" "1" "-signature-algorithms" "ML-DSA-65"]))))

  (run! [py-bin "skargard_sim.py"])
  (finally
    (fs/delete-if-exists (fs/path dir "skargard_bench_safe"))
    (fs/delete-if-exists (fs/path dir "skargard_bench"))
    (fs/delete-tree (fs/path dir "_apalache-out"))))

(println "ALL SKÄRGÅRD CHECKS PASSED")
