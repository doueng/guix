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
(def gcc (env-or "GCC" "/gnu/store/g7gzks9wzsnrkid81cvmx3q121h61gbz-gcc-14.3.0/bin/gcc"))
(def glslang (env-or "GLSLANG" "/gnu/store/vwphkzrj8nilys085kdr634a3kivhd68-glslang-1.4.357.0/bin/glslangValidator"))
(def objcopy (env-or "OBJCOPY" "/home/engstrand/.guix-home/profile/bin/objcopy"))
(def objdump (env-or "OBJDUMP" "/home/engstrand/.guix-home/profile/bin/objdump"))
(def llvm-objdump (env-or "LLVM_OBJDUMP" "/gnu/store/6x9z27z4b46l5vvqih6114yjmaz092z3-llvm-19.1.7/bin/llvm-objdump"))
(def sqlite-lib (env-or "SQLITE_LIB" "/gnu/store/c3zrin1n8gk1kqnbanqaamfd4lyq0npj-sqlite-3.53.4/lib/libsqlite3.so.0"))
(def py-bin (let [p (env-or "PYTHON3" "/gnu/store/4fiydi4cwbx94n1w147lyq8fmpc3xq8h-python-3.12.15/bin/python3")]
              (if (fs/executable? p) p "python3")))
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

(println "=== SKÄRGÅRD (Project 10) Post-Quantum Capability Mesh Suite ===")
(run! [quint "typecheck" "skargard_cap.qnt"])
(run! [quint "test" "skargard_cap.qnt" "--main=skargard_cap" "--max-samples=100"])
(run! [quint "run" "skargard_cap.qnt" "--main=skargard_cap" "--invariant=inv_all" "--max-steps=60" "--max-samples=3000" "--seed=0x5ca1a9d" "--verbosity=1"])
(run! [malm "verify" "cap_mesh_core.malm" "--fail-on-unknown" "--manifest"])
(let [bad (capture! [malm "verify" "cap_mesh_bad.malm" "--fail-on-unknown"])
      combined (str (:out bad) (:err bad))]
  (when (or (zero? (:exit bad)) (not (str/includes? combined "FAILED")))
    (binding [*out* *err*] (println "ERROR: cap_mesh_bad.malm unexpectedly passed Z3!"))
    (System/exit 1))
  (println "[OK] Z3 rejected cap_mesh_bad.malm cleanly."))
(run! [malm "emit-module" "cap_mesh_core.malm" "-o" "cap_mesh_core_malm.zig" "--fmt"])
(run! [zig "build-exe" "-O" "ReleaseFast" "skargard_bench.zig" "-femit-bin=skargard_bench"])
(run! ["./skargard_bench"])
(run! [py-bin "skargard_sim.py"])
(println "ALL SKÄRGÅRD CHECKS PASSED")
