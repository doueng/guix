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

(defn build! [out]
  (let [stage (str (fs/create-temp-dir {:prefix "malm-site-"}))]
    (try
      (doseq [f ["builder.malm" "wasm.zig"]] (fs/copy (str here "/" f) (str stage "/" f)))
      (run! stage malm-bin "emit-module" "builder.malm" "-o" "builder_malm.zig")
      (run! stage (zig) "build-exe" "-target" "wasm32-freestanding" "-fno-entry" "-rdynamic"
            "-OReleaseSafe" "-fstrip" "wasm.zig" "-femit-bin=builder.wasm")
      (let [b64 (.encodeToString (java.util.Base64/getEncoder) (fs/read-all-bytes (str stage "/builder.wasm")))]
        (spit out (str/replace (slurp (str here "/page.html")) "__WASM_BASE64__" b64))
        out)
      (finally (fs/delete-tree stage)))))

(when (= *file* (System/getProperty "babashka.file"))
  (let [args *command-line-args*
        opt (fn [k] (second (drop-while #(not= k %) args)))]
    (println (build! (or (opt "-o") (str here "/index.html"))))))
