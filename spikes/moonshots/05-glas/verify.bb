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
(def spirv-val (env-or "SPIRV_VAL" "/gnu/store/q1gcqwr8dcv48nkmjlrwbxgzs1w7m543-spirv-tools-1.4.335.0/bin/spirv-val"))
(def taskset (env-or "TASKSET" "/run/current-system/profile/bin/taskset"))
(def vk-inc (env-or "VK_INC" "/gnu/store/3rlhj9ng3af0309z6nxs28lxakvh8ss3-vulkan-headers-1.4.335.0/include"))
(def vk-lib (env-or "VK_LIB" "/gnu/store/2z5sj8h73vp86h29wqxpx8hg944s3ki3-vulkan-loader-1.4.357.0/lib"))
(def asahi-icd (env-or "ASAHI_VK_ICD" "/gnu/store/fg4502nqxapg9fznr4fagbpxy4sqws6g-mesa-26.2.6/share/vulkan/icd.d/asahi_icd.aarch64.json"))
(def py-bin (let [p (env-or "PYTHON3" "/gnu/store/4fiydi4cwbx94n1w147lyq8fmpc3xq8h-python-3.12.15/bin/python3")]
              (if (fs/executable? p) p "python3")))
(def malm (env-or "MALM" (str repo-root "/projects/malm/bin/malm")))

(def base-env
  (merge (into {} (System/getenv))
         {"MALM_ZIG" zig
          "MALM_Z3" z3
          "MALM_QUINT" quint
          "SPIRV_VAL" spirv-val
          "ASAHI_VK_ICD" asahi-icd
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

(def scratch-artifacts
  ["glas_engine_safe"
   "glas_engine"
   "vk_glyph_runner"
   "vello_glyph.spv"
   "index.dom.edn"
   "mmap-fact-store-design.dom.edn"])

(defn cleanup! []
  (doseq [f scratch-artifacts]
    (fs/delete-if-exists (fs/path dir f))))

(try
  (println "=== GLAS (Project 05) Verified Top-Sites & Docs Engine Suite ===")
  (run! [malm "verify" "css_box_core.malm" "--fail-on-unknown" "--edn"])
  (run! [malm "emit-rt" "-o" "malm_rt.zig"])
  (run! [malm "emit-module" "css_box_core.malm" "--rt" "malm_rt.zig" "-o" "css_box_core_malm.zig"])
  (run! [py-bin "z3_scaling_bench.py"])

  ;; Prototype B: Build BOTH -OReleaseSafe (active Malm runtime contracts!) AND -OReleaseFast
  (run! [zig "build-exe" "-OReleaseSafe" "glas_engine.zig" "-femit-bin=glas_engine_safe"])
  (run! [zig "build-exe" "-OReleaseFast" "glas_engine.zig" "-femit-bin=glas_engine"])

  (println "--- [B1] ReleaseSafe regression & malformed-input fuzz suite (Malm contracts ON) ---")
  (run! ["./glas_engine_safe" "--self-test"])
  (run! [taskset "-c" "4" "./glas_engine_safe" (str repo-root "/docs/index.html") "--bench" "20" "--viewport-w" "1600" "--viewport-h" "1000"])
  (run! [taskset "-c" "4" "./glas_engine_safe" (str repo-root "/docs/mmap-fact-store-design.html") "--bench" "20" "--viewport-w" "1600" "--viewport-h" "1000"])

  (println "--- [B2] ReleaseFast pinned P-core (CPU 4) ---")
  (run! [taskset "-c" "4" "./glas_engine" (str repo-root "/docs/index.html") "--edn-out" "index.dom.edn" "--bench" "50" "--viewport-w" "1600" "--viewport-h" "1000"])
  (run! [taskset "-c" "4" "./glas_engine" (str repo-root "/docs/mmap-fact-store-design.html") "--edn-out" "mmap-fact-store-design.dom.edn" "--bench" "50" "--viewport-w" "1600" "--viewport-h" "1000"])

  (println "--- [B3] ReleaseFast pinned E-core (CPU 0) ---")
  (run! [taskset "-c" "0" "./glas_engine" (str repo-root "/docs/index.html") "--bench" "50" "--viewport-w" "1600" "--viewport-h" "1000"])
  (run! [taskset "-c" "0" "./glas_engine" (str repo-root "/docs/mmap-fact-store-design.html") "--bench" "50" "--viewport-w" "1600" "--viewport-h" "1000"])

  (run! [snabb-bin "query_dom.clj" "index.dom.edn" "mmap-fact-store-design.dom.edn"])

  ;; Prototype C: Compile GLSL -> SPIR-V 1.5, validate with spirv-val, run live AGX GPU compute dispatch
  (run! [glslang "-V" "--target-env" "vulkan1.2" "vello_glyph.comp" "-o" "vello_glyph.spv"])
  (run! [spirv-val "--target-env" "vulkan1.2" "vello_glyph.spv"])
  (when (and (fs/exists? vk-inc) (fs/exists? vk-lib) (fs/exists? asahi-icd))
    (run! [gcc "-O2" "-Wall" "-Wextra" (str "-I" vk-inc) "vk_glyph_runner.c"
           (str "-L" vk-lib) (str "-Wl,-rpath," vk-lib) "-lvulkan" "-o" "vk_glyph_runner"]))
  (run! [py-bin "verify_shader_and_glyph.py"])
  (println "ALL GLAS CHECKS PASSED")
  (finally
    (cleanup!)))
