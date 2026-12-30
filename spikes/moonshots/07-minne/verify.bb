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

(println "=== MINNE (Project 07) Bitemporal Epistemic Engine Suite ===")
(def out-dir (str dir "/out"))
(fs/create-dirs out-dir)
(run! [malm "verify" "epistemic_core.malm" "--fail-on-unknown"])
(let [ir (capture! [malm "run" "epistemic_core.malm"])
      interp-val (last (str/split-lines (str/trim (:out ir))))]
  (run! [malm "build" "epistemic_core.malm" "--mode" "fast" "-o" (str out-dir "/epistemic_core")])
  (let [nr (capture! [(str out-dir "/epistemic_core")])
        native-val (last (str/split-lines (str/trim (:out nr))))]
    (when-not (and (= interp-val native-val) (= native-val "900002"))
      (binding [*out* *err*] (println "Mismatch:" interp-val native-val))
      (System/exit 1))
    (println "Interpreter & Native ARM64 match:" native-val)))
(run! [quint "typecheck" "epistemic_lifecycle.qnt"])
(run! [quint "run" "epistemic_lifecycle.qnt" "--invariant=inv_all" "--max-samples=2000" "--max-steps=50" "--verbosity=1" "--seed=0x4d494e4e45"])
(run! [py-bin "minne_proto.py"])
(run! [zig "build-exe" "-OReleaseFast" "-mcpu=apple_m1" "vecidx_bench.zig" (str "-femit-bin=" out-dir "/vecidx_bench")])
(run! [(str out-dir "/vecidx_bench")])
(println "ALL MINNE CHECKS PASSED")
