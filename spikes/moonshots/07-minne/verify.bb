#!/usr/bin/env snabb
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[cheshire.core :as json]
         '[clojure.string :as str])

(def dir (str (fs/parent (fs/real-path *file*))))
(def repo-root (str (fs/parent (fs/parent (fs/parent dir)))))

(defn env-or [k default]
  (or (not-empty (System/getenv k)) default))

(def zig (env-or "ZIG" "/gnu/store/sjs9ris3fapl5g8dv2aa61zp6mrm9249-zig-0.17.1/bin/zig"))
(def z3 (env-or "Z3" "/gnu/store/z58aam052rjj9fmzxq8rrfg1lhn3v1b5-z3-4.13.0/bin/z3"))
(def snabb-bin (env-or "SNABB" "/gnu/store/7mrlh03s3dqjh011nqkyysqfi2xxqn20-snabb-0.5.0/bin/snabb"))
(def quint (env-or "QUINT" "/gnu/store/46bgprhpxds4vll6zvw4y43hn0pwg49x-quint-0.34.0/bin/quint"))
(def taskset (env-or "TASKSET" "/run/current-system/profile/bin/taskset"))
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

(defn fail! [msg]
  (binding [*out* *err*]
    (println "ASSERTION FAILED:" msg))
  (System/exit 1))

(defn assert! [cond msg]
  (when-not cond (fail! msg)))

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
   (let [res (apply p/sh (merge {:dir dir :extra-env base-env :continue true} opts) cmd)]
     (when-not (zero? (:exit res))
       (binding [*out* *err*]
         (println "FAIL (" (:exit res) "):" (str/join " " cmd))
         (println (:err res)))
       (System/exit (:exit res)))
     res)))

(defn parse-p50-us [text label-re]
  (when-let [m (re-find (re-pattern (str label-re ".*p50=\\s*([0-9.]+)\\s*us")) text)]
    (Double/parseDouble (second m))))

(println "=== MINNE (Project 07) Audit-Fixed Epistemic Engine Suite ===")
(def out-dir (str dir "/out"))
(fs/create-dirs out-dir)

;; 1. Z3 Formal Verification of epistemic_core.malm (--fail-on-unknown)
(run! [malm "verify" "epistemic_core.malm" "--fail-on-unknown"])

;; 2. Interpreter vs Native ARM64 Zig Differential Parity
(let [ir (capture! [malm "run" "epistemic_core.malm"])
      interp-val (last (str/split-lines (str/trim (:out ir))))]
  (run! [malm "build" "epistemic_core.malm" "--mode" "fast" "-o" (str out-dir "/epistemic_core")])
  (let [nr (capture! [(str out-dir "/epistemic_core")])
        native-val (last (str/split-lines (str/trim (:out nr))))]
    (assert! (and (= interp-val native-val) (= native-val "900002"))
             (str "Malm interpreter/native mismatch: " interp-val " vs " native-val))
    (println "Interpreter & Native ARM64 match:" native-val)))

;; 3. Quint Typecheck + Randomized Simulation of Fixed Quarantine Spec (NOT exhaustive proof)
(run! [quint "typecheck" "epistemic_lifecycle.qnt"])
(println "--- Quint randomized simulation (2,000 traces x 50 steps; NOT exhaustive model check) ---")
(run! [quint "run" "epistemic_lifecycle.qnt" "--invariant=inv_all" "--max-samples=2000" "--max-steps=50" "--verbosity=1" "--seed=0x4d494e4e45"])

;; 4. Prototype B (Real Corpus, Multi-Claim Ledger, Security/Backfill, Experiment B Unboosted Eval)
(run! [py-bin "minne_proto.py"])

;; Explicit non-trivial assertions on Prototype B structured report (Fixes M10!)
(let [rpt (json/parse-string (slurp (str out-dir "/minne_proto_report.json")) true)
      xan (:xanadu rpt)
      bit (:bitemporal rpt)
      sec (:security_and_temporal rpt)
      slc (:slicer_benchmark rpt)
      bm25-mrr (get-in slc [:ablation :bm25 :mean_mrr])
      hyb-mrr (get-in slc [:ablation :hybrid :mean_mrr])
      hyb-p5 (get-in slc [:ablation :hybrid :mean_p_at_5])]
  (assert! (= (:docs_ok xan) (:docs_total xan)) (str "Doc audit incomplete: " (:docs_verified xan)))
  (assert! (= (:spans_ok xan) (:spans_total xan)) (str "Span audit incomplete: " (:spans_verified xan)))
  (assert! (= (:edges_ok xan) (:edges_total xan)) (str "Edge audit incomplete: " (:hyperedge_citations_verified xan)))
  (assert! (zero? (get-in bit [:overlap_audit :overlaps])) "Bitemporal overlap > 0")
  (assert! (true? (get-in bit [:backfill_test :passed])) "Out-of-order backfill test failed")
  (assert! (true? (:prompt_injection_blocked_sec1_and_sec2 sec)) "Prompt-injection isolation failed")
  (assert! (true? (:as_of_date_passage_gating_passed sec)) "as_of_date passage gating failed")
  (assert! (== 0.0 (:boost_used slc)) (str "Non-zero domain boost found: " (:boost_used slc)))
  (assert! (>= bm25-mrr 0.75) (str "Unboosted BM25 MRR too low: " bm25-mrr))
  (assert! (>= hyb-mrr 0.75) (str "Unboosted Hybrid MRR too low: " hyb-mrr))
  (assert! (>= hyb-p5 0.45) (str "Unboosted Hybrid P@5 too low: " hyb-p5))
  (assert! (<= (:primary_slice_tokens_chars4 slc) (:primary_slice_budget slc))
           "Primary slice exceeded token budget")
  (println (format "verify.bb report gates OK: spans=%s overlaps=0 backfill=ok sec=ok boost=0.0 bm25_mrr=%.3f hyb_mrr=%.3f hyb_p5=%.3f rss=%.2fMiB"
                   (:spans_verified xan) (double bm25-mrr) (double hyb-mrr) (double hyb-p5) (double (:peak_rss_mib rpt)))))

;; 5. Experiment A: Real file-backed mmap ARM64 NEON Scan (Pinned P-core vs Pinned E-core)
(run! [zig "build-exe" "-OReleaseFast" "-mcpu=apple_m1" "vecidx_bench.zig" (str "-femit-bin=" out-dir "/vecidx_bench")])
(let [p-res (capture! [taskset "-c" "4" (str out-dir "/vecidx_bench")])
      e-res (capture! [taskset "-c" "0" (str out-dir "/vecidx_bench")])
      p-out (:out p-res)
      e-out (:out e-res)
      p-10k (parse-p50-us p-out "chunks=\\s*10000")
      e-10k (parse-p50-us e-out "chunks=\\s*10000")]
  (println "--- Pinned Firestorm P-core (taskset -c 4) ---")
  (print p-out)
  (println "--- Pinned Icestorm E-core (taskset -c 0) ---")
  (print e-out)
  (assert! (str/includes? p-out "REAL minne.vecidx") "P-core bench did not scan real out/minne.vecidx")
  (assert! (str/includes? p-out "cpu=4..4 (mig=0)") "P-core bench migrated off CPU 4")
  (assert! (str/includes? e-out "cpu=0..0 (mig=0)") "E-core bench migrated off CPU 0")
  (assert! (and p-10k e-10k (< p-10k e-10k))
           (str "Expected P-core 10k p50 < E-core 10k p50, got P=" p-10k "us E=" e-10k "us"))
  (println (format "verify.bb mmap NEON gates OK: P-core 10k=%.2fus < E-core 10k=%.2fus (%.2fx faster)"
                   p-10k e-10k (/ e-10k p-10k))))

(println "ALL MINNE CHECKS PASSED")
