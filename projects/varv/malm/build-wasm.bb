#!/usr/bin/env snabb
;; Verify proofroom_safety.malm with Z3 and compile it to wasm32-freestanding
;; for src/varv/web/proofroom_safety.wasm (zero Bun, zero runtime Node).
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[cheshire.core :as json]
         '[clojure.string :as str])

(def here (str (fs/parent (fs/absolutize *file*))))
(def repo (str (fs/normalize (fs/path here ".." ".." ".."))))
(def malm-bin (str repo "/projects/malm/bin/malm"))
(def out-wasm (str repo "/projects/varv/src/varv/web/proofroom_safety.wasm"))

(defn zig []
  (or (System/getenv "MALM_ZIG")
      (some-> (fs/which "zig") str)
      (try (:zig (json/parse-string (slurp (str repo "/guix-tools.lock.json")) true))
           (catch Exception _ nil))
      (throw (ex-info "no Zig found; set MALM_ZIG" {}))))

(defn run! [dir & cmd]
  (let [{:keys [exit out err]} (apply p/shell {:dir dir :out :string :err :string :continue true} cmd)]
    (when-not (zero? exit)
      (throw (ex-info (str (str/join " " cmd) " failed:\n" err out) {:exit exit})))
    out))

(let [stage (str (fs/create-temp-dir {:prefix "proofroom-malm-wasm-"}))]
  (try
    (doseq [f ["proofroom_safety.malm" "wasm.zig"]]
      (fs/copy (str here "/" f) (str stage "/" f)))
    (println (str/trim (run! stage malm-bin "verify" "proofroom_safety.malm")))
    (run! stage malm-bin "emit-module" "proofroom_safety.malm" "-o" "proofroom_safety_malm.zig")
    (run! stage (zig) "build-exe" "-target" "wasm32-freestanding" "-fno-entry" "-rdynamic"
          "-OReleaseSafe" "-fstrip" "wasm.zig" "-femit-bin=proofroom_safety.wasm")
    (fs/copy (str stage "/proofroom_safety.wasm") out-wasm {:replace-existing true})
    (println "Built" out-wasm "(" (fs/size out-wasm) "bytes )")
    (finally
      (fs/delete-tree stage))))
