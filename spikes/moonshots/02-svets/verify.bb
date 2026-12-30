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
(def clang (env-or "CLANG" "/gnu/store/ws2zc9xbdcyaxl51ji817dkma1jdyscf-clang-19.1.7/bin/clang"))
(def glslang (env-or "GLSLANG" "/gnu/store/vwphkzrj8nilys085kdr634a3kivhd68-glslang-1.4.357.0/bin/glslangValidator"))
(def spirv-val (env-or "SPIRV_VAL" "/gnu/store/q1gcqwr8dcv48nkmjlrwbxgzs1w7m543-spirv-tools-1.4.335.0/bin/spirv-val"))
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
          "ZIG" zig
          "GCC" gcc
          "CLANG" clang
          "OBJDUMP" objdump
          "LLVM_OBJDUMP" llvm-objdump
          "MALM" malm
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

(println "=== SVETS (Project 02) Multi-Silicon Verification & Audit Suite ===")

(let [tmp-dir (str (fs/create-temp-dir {:prefix "svets-verify-"}))
      diff-bin (str tmp-dir "/diff_route_export")
      amx-bin (str tmp-dir "/probe_amx")
      j313-src (str repo-root "/desktop/build/j313-sched/src")]
  (try
    ;; Prototype A + Experiments 1 & 2: Malm -> Z3 -> EM_BPF + prod C diff + kernel BPF_PROG_LOAD probe
    (run! [malm "verify" "select_cpu.malm"])
    (run! [snabb-bin "-cp" (str repo-root "/projects/malm/src")
           "malm_bpf.clj" "select_cpu.malm" "select_cpu.bpf.o" "select_cpu_oracle.tsv"])
    (run! [gcc "-O2" (str "-I" j313-src) (str j313-src "/route_export.c") "diff_route_export.c" "-o" diff-bin])
    (run! [diff-bin "select_cpu_oracle.tsv"])
    (run! [py-bin "verify_bpf_elf.py" "select_cpu.bpf.o" "select_cpu_oracle.tsv" diff-bin])
    (run! [py-bin "probe_bpf_load.py" "select_cpu.bpf.o"])
    (if (fs/executable? llvm-objdump)
      (run! [llvm-objdump "-h" "-t" "select_cpu.bpf.o"])
      (run! [objdump "-h" "-t" "select_cpu.bpf.o"]))

    ;; Prototype B + Experiment 4: H13 .anec dissection, exact tsk_size chain, null baseline & strict LOO CV
    (run! [py-bin "dissect_anec.py"])

    ;; Prototype C: M1 AMX SIGILL probe + dual-cluster Apple PMU NEON baseline
    (run! [gcc "-O3" "-march=armv8.4-a+fp16" "probe_amx.c" "-o" amx-bin])
    (run! [amx-bin])

    ;; Prototype D + Experiment 3: Real LLVM/GCC AArch64+BPF disassembly audit + synthetic Z3 TV mechanic demo
    (run! [py-bin "egraph_superopt.py"])

    ;; Prototype D2 + Experiment 6: Hand-written GLSL 450 -> SPIR-V 1.5 + real spirv-val validation
    (run! [glslang "-V" "--target-env" "vulkan1.2" "blur_agx.comp" "-o" "blur_agx.spv"])
    (run! [spirv-val "--target-env" "vulkan1.2" "blur_agx.spv"])
    (run! [spirv-val "--target-env" "spv1.5" "blur_agx.spv"])
    (run! [py-bin "-c"
           (str "import struct; b=open('blur_agx.spv','rb').read(); w=struct.unpack_from('<5I',b,0); "
                "print(f'spirv-val (vulkan1.2 & spv1.5): PASS | size={len(b)} B ({len(b)//4} words) "
                "magic=0x{w[0]:08x} ver=0x{w[1]:08x} gen=0x{w[2]:08x} bound={w[3]} schema={w[4]}')")])
    (finally
      (fs/delete-tree tmp-dir))))

(println "ALL SVETS PROTOTYPES & AUDIT CHECKS PASSED")
