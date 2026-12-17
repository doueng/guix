;; Builds the builder's site: site/index.html, one static file with
;; builder.malm and the snapshot compiled by malm and Zig to wasm32 and
;; inlined as base64, so it opens from disk with no server.
;; Usage: snabb site/build.clj [--snapshot] [--root DIR] [--from SNAP.malm] [-o OUT]
;;   --snapshot  first retake site/snapshot.malm (site/snapshot.clj, --root DIR)
;;   --from F    build from the snapshot F instead (the tests' fixture)
;; Zig 0.17: MALM_ZIG, else zig on PATH.
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.string :as str])

(def here (str (fs/parent (fs/absolutize *file*))))
(def malm-bin (str (fs/parent here) "/bin/malm"))

(defn zig []
  (or (System/getenv "MALM_ZIG") (some-> (fs/which "zig") str)
      (throw (ex-info "no Zig: set MALM_ZIG (check.sh prints one)" {}))))

(defn run! [dir & cmd]
  (let [{:keys [exit out err]} (apply p/shell {:dir dir :out :string :err :string :continue true} cmd)]
    (when-not (zero? exit)
      (throw (ex-info (str (str/join " " cmd) " failed:\n" err out) {:exit exit})))
    out))

(defn build!
  "Compiles builder.malm with the snapshot snap to wasm32 and writes the page
  to out. Returns out."
  [snap out]
  (let [stage (str (fs/create-temp-dir {:prefix "malm-site-"}))]
    (try
      (doseq [f ["builder.malm" "wasm.zig"]] (fs/copy (str here "/" f) (str stage "/" f)))
      (fs/copy snap (str stage "/snapshot.malm"))
      (run! stage malm-bin "emit-module" "snapshot.malm" "-o" "snapshot_malm.zig")
      (run! stage malm-bin "emit-module" "builder.malm" "-o" "builder_malm.zig")
      ;; ReleaseSafe keeps malm's checks (bounds, overflow): a trap stops the wasm
      (run! stage (zig) "build-exe" "-target" "wasm32-freestanding" "-fno-entry" "-rdynamic"
            "-OReleaseSafe" "-fstrip" "wasm.zig" "-femit-bin=builder.wasm")
      (let [b64 (.encodeToString (java.util.Base64/getEncoder) (fs/read-all-bytes (str stage "/builder.wasm")))]
        (spit out (str/replace (slurp (str here "/page.html")) "__WASM_BASE64__" b64))
        out)
      (finally (fs/delete-tree stage)))))

(when (= *file* (System/getProperty "babashka.file"))
  (let [args *command-line-args*
        opt (fn [k] (second (drop-while #(not= k %) args)))
        snap (or (opt "--from") (str here "/snapshot.malm"))]
    (when (some #{"--snapshot"} args)
      (print (apply run! here "snabb" (str here "/snapshot.clj") "-o" snap
                    (when-let [r (opt "--root")] ["--root" r]))))
    (println (build! snap (or (opt "-o") (str here "/index.html"))))))
