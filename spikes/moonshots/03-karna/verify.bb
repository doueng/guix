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

(println "=== KÄRNA (Project 03) Bare-Metal M1 OS Verification Suite ===")
(run! [malm "verify" "sched_cell.malm" "--fail-on-unknown"])
(run! [malm "verify" "sched_cell_v2.malm" "--fail-on-unknown"])
(let [bad (capture! [malm "verify" "sched_cell_bad.malm" "--fail-on-unknown"])
      combined (str (:out bad) (:err bad))]
  (when (or (zero? (:exit bad)) (not (str/includes? combined "FAILED")))
    (binding [*out* *err*] (println "ERROR: sched_cell_bad.malm did not fail Z3 as expected!"))
    (System/exit 1))
  (println "[OK] Z3 rejected sched_cell_bad.malm cleanly."))
(run! [quint "test" "karna_hotswap.qnt"])
(run! [quint "run" "--invariant=all_invariants" "--max-samples=5000" "--max-steps=30" "--verbosity=1" "karna_hotswap.qnt"])
(run! [malm "emit-rt" "-o" "malm_rt.zig"])
(run! [malm "emit-module" "sched_cell.malm" "--shared-rt" "malm_rt" "-o" "sched_cell_v1.zig"])
(run! [malm "emit-module" "sched_cell_v2.malm" "--shared-rt" "malm_rt" "-o" "sched_cell_v2.zig"])
(run! [malm "emit-module" "sched_cell_bad.malm" "--shared-rt" "malm_rt" "-o" "sched_cell_bad.zig"])
(run! [zig "build-exe" "-target" "aarch64-freestanding-none" "-mcpu" "apple_m1" "-O" "ReleaseSmall"
       "-fno-stack-check" "-fstrip" "-T" "linker.ld"
       "--dep" "malm_rt" "--dep" "sched_cell_v1" "--dep" "sched_cell_v2" "--dep" "sched_cell_bad"
       "-Mroot=karna_kernel.zig" "-Mmalm_rt=malm_rt.zig"
       "--dep" "malm_rt" "-Msched_cell_v1=sched_cell_v1.zig"
       "--dep" "malm_rt" "-Msched_cell_v2=sched_cell_v2.zig"
       "--dep" "malm_rt" "-Msched_cell_bad=sched_cell_bad.zig"
       "-femit-bin=karna.elf"])
(run! [zig "objcopy" "-O" "binary" "karna.elf" "karna.bin"])
(println "Built karna.bin:" (fs/size (str dir "/karna.bin")) "bytes")
(run! [gcc "-O2" "-Wall" "-Wextra" "-o" "boot_karna" "boot_karna.c"])
(run! ["./boot_karna" "--bin" "karna.bin" "--dump-ppm" "karna_fb.ppm" "--bench-boot" "30"])
(println "ALL KÄRNA CHECKS PASSED")
