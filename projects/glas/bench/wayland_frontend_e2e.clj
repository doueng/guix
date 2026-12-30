#!/usr/bin/env snabb
;; End-to-end check of the optional Wayland frontend: renders a doc on the AGX via Honeykrisp,
;; exports the frame as a DMA-BUF and presents + scrolls it in a *nested* segel
;; (desktop/lib/nested_segel.clj, never the live one).
;; usage: snabb wayland_frontend_e2e.clj <docs_reader_bin> [html]
(require '[babashka.classpath :as classpath] '[babashka.fs :as fs]
         '[babashka.process :as p] '[clojure.string :as str])
(def glas (str (fs/canonicalize (fs/path (fs/parent *file*) ".."))))
(def root (str (fs/canonicalize (fs/path glas "../.."))))
(classpath/add-classpath (str root "/desktop/lib"))
(require '[nested-segel :as nested])

(def store "/gnu/store/")
(def wl (str store "2d1557m1h0lfwig1s2qcwd2kbvbws965-wayland-1.26.0"))
(def wlp (str store "mxg17gcl9qp0496yxbg4q3za6pzzh2a0-wayland-protocols-1.49/share/wayland-protocols"))
(def vk-inc (str store "3rlhj9ng3af0309z6nxs28lxakvh8ss3-vulkan-headers-1.4.335.0/include"))
(def vk-lib (str store "2z5sj8h73vp86h29wqxpx8hg944s3ki3-vulkan-loader-1.4.357.0/lib"))
(def icd (str store "fg4502nqxapg9fznr4fagbpxy4sqws6g-mesa-26.2.6/share/vulkan/icd.d/asahi_icd.aarch64.json"))
(def glslang (str store "vwphkzrj8nilys085kdr634a3kivhd68-glslang-1.4.357.0/bin/glslangValidator"))

(defn sh! [opts & cmd]
  (let [r (apply p/sh (assoc opts :out :string :err :string :continue true) cmd)]
    (when-not (zero? (:exit r)) (println (:out r) (:err r)) (System/exit 1))
    (:out r)))

(let [[reader html] *command-line-args*
      html (or html (str root "/docs/index.html"))
      tmp (str (fs/create-temp-dir {:prefix "glas-wl-"}))
      display (str "glas-wl-" (.pid (java.lang.ProcessHandle/current)))
      protos {"xdg-shell" "stable/xdg-shell/xdg-shell.xml"
              "linux-dmabuf-v1" "stable/linux-dmabuf/linux-dmabuf-v1.xml"
              "viewporter" "stable/viewporter/viewporter.xml"}]
  (try
    (doseq [[n x] protos]
      (sh! {} (str wl "/bin/wayland-scanner") "client-header" (str wlp "/" x) (str tmp "/" n "-client-protocol.h"))
      (sh! {} (str wl "/bin/wayland-scanner") "private-code" (str wlp "/" x) (str tmp "/" n "-client-protocol.c")))
    (sh! {} glslang "-V" "--target-env" "vulkan1.2" (str glas "/gpu/vello_glyph.comp") "-o" (str tmp "/g.spv"))
    (sh! {} "gcc" "-O2" "-Wall" "-Wextra" (str "-I" tmp) (str "-I" glas "/gpu") (str "-I" vk-inc) (str "-I" wl "/include")
         (str glas "/gpu/vk_glyph_runner.c") (str glas "/gpu/glas_wl.c")
         (str tmp "/xdg-shell-client-protocol.c") (str tmp "/linux-dmabuf-v1-client-protocol.c") (str tmp "/viewporter-client-protocol.c")
         (str "-L" vk-lib) (str "-Wl,-rpath," vk-lib) (str "-L" wl "/lib") (str "-Wl,-rpath," wl "/lib")
         "-lvulkan" "-lwayland-client" "-o" (str tmp "/glas-wl"))
    (sh! {} reader html "--fonts-dir" (str glas "/assets/fonts") "--viewport-w" "1600" "--viewport-h" "3000"
         "--gpu-scene-out" (str tmp "/scene.bin"))
    (p/sh "test-display" "--name" display "--size" "1600x1000" "start")
    (let [v (nested/start! tmp display (str root "/desktop/configs/segel") {"SEGEL_NO_AUTOSTART" "1"})]
      (try
        (let [out (sh! {:extra-env (assoc (nested/env v true) "VK_ICD_FILENAMES" icd)}
                       (str tmp "/glas-wl") (str tmp "/g.spv") (str tmp "/scene.bin") (str tmp "/o.rgba") "--wayland" "8" "1000")]
          (println out)
          (assert (str/includes? out "exported frame as dma-buf"))
          (assert (re-find #"presented 8 frames, final scroll=2000/2000" out))
          (println "PASS glas wayland frontend: dma-buf presented and scrolled in nested segel"))
        (finally (nested/stop! v))))
    (finally
      (p/sh "test-display" "--name" display "stop")
      (fs/delete-tree tmp))))
