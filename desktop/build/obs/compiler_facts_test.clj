(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[cheshire.core :as json]
         '[clojure.edn :as edn]
         '[clojure.java.io :as io]
         '[clojure.string :as str])

(defn run! [env & cmd]
  (let [{:keys [exit out err]} (apply p/sh {:extra-env env} cmd)]
    (when-not (zero? exit)
      (throw (ex-info (str (first cmd) " exited with " exit ": " err "\n" out) {:cmd cmd})))
    out))

(let [factd (System/getenv "FACTD")
      snabb (System/getenv "SNABB_UNDER_TEST")
      obs-cp (or (System/getenv "OBS_CLASSPATH") "desktop/lib")
      malm-cp (or (System/getenv "MALM_CLASSPATH") "projects/malm/src")
      clip-malm (or (System/getenv "CLIP_MALM") "projects/malm/bench/clip.malm")
      zig (System/getenv "MALM_ZIG")
      root (str (fs/create-temp-dir {:prefix "obs-compiler-facts-"}))
      mk #(let [d (str root "/" %)] (fs/create-dirs d) d)
      facts-dir (mk "facts")
      run-dir (mk "run")
      facts-json (str root "/clip-facts.json")
      env (cond-> {"VIRKE_FACTS_DIR" facts-dir
                   "VIRKE_FACTS_RUNTIME_DIR" run-dir}
            zig (assoc "MALM_ZIG" zig))
      daemon (p/process [factd "serve"] {:extra-env env :err (io/file root "factd.log")})]
  (try
    ;; Wait for factd readiness line on stdout
    (.readLine (io/reader (:out daemon)))
    ;; 1. Run malm map --facts=... --emit-facts against isolated temp factd
    (let [map-out (run! env snabb "-cp" malm-cp "-m" "malm.main"
                        "map" clip-malm
                        (str "--facts=" facts-json)
                        "--mode" "fast"
                        "--emit-facts"
                        (str "--facts-sock=" run-dir "/factd.sock"))
          m (edn/read-string map-out)
          j (json/parse-string (slurp facts-json) true)]
      (assert (= true (:codegen m)) (str "expected codegen true: " (pr-str m)))
      (assert (= true (get-in m [:factd :ok])) (str "expected factd publish ok: " (pr-str m)))
      (assert (= "malm-facts/1" (:schema j)) "expected malm-facts/1 schema")

      ;; 2. Query back via obs compiler (EDN + filters + JSON)
      (let [all-out (edn/read-string (run! env snabb "-cp" obs-cp "-m" "obs.cli" "compiler" "--file" "clip.malm"))
            ni-out (edn/read-string (run! env snabb "-cp" obs-cp "-m" "obs.cli" "compiler" "--not-inlined"))
            nv-out (edn/read-string (run! env snabb "-cp" obs-cp "-m" "obs.cli" "compiler" "--not-vectorized"))
            mut-out (edn/read-string (run! env snabb "-cp" obs-cp "-m" "obs.cli" "compiler" "--effect" "mutates"))
            json-out (json/parse-string (run! env snabb "-cp" obs-cp "-m" "obs.cli" "compiler" "--fn" "main" "--json") true)
            by-fn (into {} (map (juxt :fn identity) (:functions all-out)))
            j-by-fn (into {} (map (juxt :name identity) (:functions j)))]
        ;; Exact parity between facts.json and factd/obs for every function
        (assert (= (count (:functions j)) (:count all-out))
                (str "count mismatch: json=" (count (:functions j)) " obs=" (:count all-out)))
        (doseq [[nm jf] j-by-fn
                :let [of (get by-fn nm)]]
          (assert (some? of) (str "missing fn in obs compiler: " nm))
          (assert (= (:ir_before jf) (:ir-before of)) (str "ir_before mismatch on " nm))
          (assert (= (:ir_after jf) (:ir-after of)) (str "ir_after mismatch on " nm))
          (assert (= (:code_bytes jf) (:code-bytes of)) (str "code_bytes mismatch on " nm)))
        ;; Filter assertions
        (assert (some #(= "main" (:fn %)) (:functions ni-out))
                (str "expected main in --not-inlined: " (pr-str ni-out)))
        (assert (some #(= "boxes-subtract!" (:fn %)) (:functions nv-out))
                (str "expected boxes-subtract! in --not-vectorized: " (pr-str nv-out)))
        (assert (some #(= "main" (:fn %)) (:functions mut-out))
                (str "expected main in --effect mutates: " (pr-str mut-out)))
        (assert (= 1 (:count json-out))
                (str "expected 1 fn for --fn main --json: " (pr-str json-out))))
      (println "ok   obs compiler facts E2E: malm --facts --emit-facts -> factd -> obs compiler parity verified"))
    (finally
      (p/destroy daemon)
      @daemon
      (fs/delete-tree root))))
