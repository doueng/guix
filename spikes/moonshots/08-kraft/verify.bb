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

(println "=== KRAFT (Project 08) Algebraic-Effect & Axios Store Suite ===")
(def out-dir (str dir "/out"))
(fs/create-dirs out-dir)
(def env2 (assoc base-env "KRAFT_OUT_DIR" out-dir))
(run! {:extra-env env2} [gcc "-O3" "-Wall" "-Wextra" "-Werror" "-std=c11" "effect_switch.c" "-lm" "-o" "effect_switch"])
(run! {:extra-env env2} ["./effect_switch"])
(run! {:extra-env env2} [snabb-bin "-cp" (str repo-root "/desktop/lib") "kraft.clj"])
(let [cr (capture! {:extra-env env2 :out :inherit :err :inherit}
                   [snabb-bin "-cp" (str repo-root "/desktop/lib") "kraft.clj" "--durable-crash-at" "25"])]
  (when-not (= 99 (:exit cr))
    (binding [*out* *err*] (println "Expected crash exit 99, got" (:exit cr)))
    (System/exit 1)))
(run! {:extra-env env2} [snabb-bin "-cp" (str repo-root "/desktop/lib") "kraft.clj" "--durable-resume"])
(run! [quint "typecheck" "kraft_effects.qnt"])
(run! [quint "test" "--main=kraft_effects" "kraft_effects.qnt"])
(run! [quint "run" "--main=kraft_effects" "--max-steps=50" "--max-samples=2000" "--verbosity=1" "--invariant=all_invariants" "kraft_effects.qnt"])
(doseq [probe ["reach_cutoff_probe" "reach_replay_probe" "reach_early_window_probe"]]
  (let [r (capture! [quint "run" "--main=kraft_effects" "--max-steps=50" "--max-samples=500" "--verbosity=0" (str "--invariant=" probe) "kraft_effects.qnt"])]
    (when (zero? (:exit r))
      (binding [*out* *err*] (println "FAIL: non-vacuity probe not reached:" probe))
      (System/exit 1))
    (println "REACHED:" probe)))
(run! [malm "verify" "kraft_core.malm" "--fail-on-unknown"])
(run! [malm "emit-module" "kraft_core.malm" "-o" "kraft_core_malm.zig"])
(println "ALL KRAFT CHECKS PASSED")
