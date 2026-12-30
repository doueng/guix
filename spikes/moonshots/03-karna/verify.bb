#!/usr/bin/env snabb
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.edn :as edn]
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
(def objdump (env-or "OBJDUMP" "/home/engstrand/.guix-home/profile/bin/objdump"))
(def malm (env-or "MALM" (str repo-root "/projects/malm/bin/malm")))

(def base-env
  (merge (into {} (System/getenv))
         {"MALM_ZIG" zig
          "MALM_Z3" z3
          "MALM_QUINT" quint
          "PATH" (str (fs/parent snabb-bin) ":" (fs/parent zig) ":" (fs/parent z3) ":" (fs/parent quint) ":" (System/getenv "PATH"))}))

(defn fail! [& msg]
  (binding [*out* *err*]
    (apply println "ERROR:" msg))
  (System/exit 1))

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

;; Stage-0 deterministic build-time HMAC-SHA256 attestation key.
;; Note: Stage 2/4 replaces this symmetric key with an offline Ed25519 signing
;; key whose public key is embedded in Ring-0.
(def trust-root-key-bytes
  (byte-array (map unchecked-byte
                   [0x4b 0x41 0x52 0x4e 0x41 0x2d 0x5a 0x33
                    0x2d 0x50 0x52 0x4f 0x4f 0x46 0x2d 0x47
                    0x41 0x54 0x45 0x2d 0x56 0x31 0x2d 0x4b
                    0x45 0x59 0x2d 0x30 0x30 0x30 0x31 0x21])))

(defn sha256-bytes [^bytes data]
  (let [md (java.security.MessageDigest/getInstance "SHA-256")]
    (.digest md data)))

(defn hmac-sha256 [^bytes key-bs ^bytes msg]
  (let [mac (javax.crypto.Mac/getInstance "HmacSHA256")
        spec (javax.crypto.spec.SecretKeySpec. key-bs "HmacSHA256")]
    (.init mac spec)
    (.doFinal mac msg)))

(defn le-bytes [val n]
  (mapv (fn [i] (unchecked-byte (bit-and (unsigned-bit-shift-right val (* 8 i)) 0xff)))
        (range n)))

(defn parse-schema-hash [zig-path]
  (let [txt (slurp zig-path)
        m (re-find #"pub const SchedCellVTable_schema_hash: u64 = 0x([0-9a-fA-F]+);" txt)]
    (when-not m
      (fail! "Could not find SchedCellVTable_schema_hash in" zig-path))
    [(second m) (.longValue (java.math.BigInteger. (second m) 16))]))

(defn build-attestation-payload
  [schema-hash abi-version ^bytes code-sha ^bytes manifest-sha proved failed unknown verified? uncond?]
  (let [baos (java.io.ByteArrayOutputStream. 84)]
    (doseq [b (le-bytes schema-hash 8)] (.write baos (int (bit-and b 0xff))))
    (doseq [b (le-bytes abi-version 4)] (.write baos (int (bit-and b 0xff))))
    (.write baos code-sha 0 32)
    (.write baos manifest-sha 0 32)
    (doseq [b (le-bytes proved 2)] (.write baos (int (bit-and b 0xff))))
    (doseq [b (le-bytes failed 2)] (.write baos (int (bit-and b 0xff))))
    (doseq [b (le-bytes unknown 2)] (.write baos (int (bit-and b 0xff))))
    (.write baos (if verified? 1 0))
    (.write baos (if uncond? 1 0))
    (.toByteArray baos)))

(defn zig-byte-array [^bytes bs]
  (str ".{ " (str/join ", " (map #(format "0x%02x" (bit-and % 0xff)) bs)) " }"))

(defn check-manifest! [label m]
  (let [{:keys [proved failed unknown skipped proved-unconditional]} (:counts m)]
    (when-not (and (zero? failed)
                   (zero? unknown)
                   (zero? skipped)
                   (pos? proved)
                   (= proved proved-unconditional)
                   (empty? (:assumptions m))
                   (seq (:contracts m)))
      (fail! label "manifest failed strict proof check:" (pr-str m)))))

(defn make-cert-spec [zig-path manifest-path verified?]
  (let [[hex-str schema-u64] (parse-schema-hash zig-path)
        code-sha (sha256-bytes (fs/read-all-bytes zig-path))
        zero32 (byte-array 32)]
    (if verified?
      (let [m-bytes (fs/read-all-bytes manifest-path)
            m-edn (edn/read-string (String. m-bytes "UTF-8"))
            _ (check-manifest! zig-path m-edn)
            counts (:counts m-edn)
            proved (:proved counts)
            failed (:failed counts)
            unknown (:unknown counts)
            uncond? (= proved (:proved-unconditional counts))
            manifest-sha (sha256-bytes m-bytes)
            payload (build-attestation-payload schema-u64 1 code-sha manifest-sha
                                               proved failed unknown true uncond?)
            tag (hmac-sha256 trust-root-key-bytes payload)]
        {:hex hex-str :schema schema-u64 :verified true :uncond uncond?
         :proved proved :failed failed :unknown unknown
         :code-sha code-sha :manifest-sha manifest-sha :tag tag})
      {:hex hex-str :schema schema-u64 :verified false :uncond false
       :proved 0 :failed 1 :unknown 0
       :code-sha code-sha :manifest-sha zero32 :tag zero32})))

(defn emit-cert-zig [const-name c]
  (str "pub const " const-name ": ProofCert = .{\n"
       "    .verified_ok = " (if (:verified c) "true" "false") ",\n"
       "    .unconditional = " (if (:uncond c) "true" "false") ",\n"
       "    .proved_fns = " (:proved c) ",\n"
       "    .failed_fns = " (:failed c) ",\n"
       "    .unknown_fns = " (:unknown c) ",\n"
       "    .code_sha256 = " (zig-byte-array (:code-sha c)) ",\n"
       "    .manifest_sha256 = " (zig-byte-array (:manifest-sha c)) ",\n"
       "    .hmac_tag = " (zig-byte-array (:tag c)) ",\n"
       "};\n"))

(defn free-port []
  (with-open [s (java.net.ServerSocket. 0)]
    (.getLocalPort s)))

(defn assert-contains! [haystack needle label]
  (when-not (str/includes? haystack needle)
    (fail! (str "Transcript assertion failed [" label "]: expected substring `" needle "`"))))

(println "=== KÄRNA (Project 03) Freestanding AArch64 EL1 Verification Suite ===")

(let [tmp-dir (str (fs/create-temp-dir {:prefix "karna-verify-"}))]
  (try
    ;; 1. Z3 Formal Verification + Manifest Generation
    (let [v1-mf (str tmp-dir "/v1.manifest.edn")
          v2-mf (str tmp-dir "/v2.manifest.edn")]
      (run! [malm "verify" "sched_cell.malm" "--fail-on-unknown" "--manifest" "--manifest-out" v1-mf])
      (run! [malm "verify" "sched_cell_v2.malm" "--fail-on-unknown" "--manifest" "--manifest-out" v2-mf])

      (let [bad (capture! [malm "verify" "sched_cell_bad.malm" "--fail-on-unknown"])
            combined (str (:out bad) (:err bad))]
        (when (or (zero? (:exit bad))
                  (not (str/includes? combined "FAILED"))
                  (not (str/includes? combined "{:trap :contract}")))
          (fail! "sched_cell_bad.malm did not fail Z3 with {:trap :contract} as expected!"))
        (println "[OK] Z3 rejected sched_cell_bad.malm ({:trap :contract})."))

      (let [abi-bad (capture! [malm "verify" "sched_cell_abi_bad.malm" "--fail-on-unknown"])
            combined (str (:out abi-bad) (:err abi-bad))]
        (when (or (zero? (:exit abi-bad))
                  (not (str/includes? combined "FAILED"))
                  (not (str/includes? combined "{:trap :contract}")))
          (fail! "sched_cell_abi_bad.malm did not fail Z3 with {:trap :contract} as expected!"))
        (println "[OK] Z3 rejected ABI-compatible malicious sched_cell_abi_bad.malm ({:trap :contract})."))

      ;; 2. Quint Specification Checks (scenario tests + pinned simulation + Apalache BMC)
      (run! [quint "test" "karna_hotswap.qnt"])
      (println "[Quint] Running randomized trace simulation (5,000 traces x 30 steps, pinned seed)...")
      (run! [quint "run" "--invariant=all_invariants" "--max-samples=5000" "--max-steps=30"
             "--seed=0x20460c7d" "--verbosity=1" "karna_hotswap.qnt"])
      (let [apa-dir (str tmp-dir "/apalache")
            port (free-port)]
        (fs/create-dirs apa-dir)
        (println (str "[Quint] Running Apalache SMT bounded model check (max-steps=8, port=" port ")..."))
        (run! {:dir apa-dir}
              [quint "verify" (str "--server-endpoint=localhost:" port)
               "--invariant=all_invariants" "--max-steps=8"
               (str dir "/karna_hotswap.qnt")]))

      ;; 3. Emit Malm Modules & Verify Experiment 2 Schema-Hash Collision
      (run! [malm "emit-rt" "-o" "malm_rt.zig"])
      (run! [malm "emit-module" "sched_cell.malm" "--shared-rt" "malm_rt" "-o" "sched_cell_v1.zig"])
      (run! [malm "emit-module" "sched_cell_v2.malm" "--shared-rt" "malm_rt" "-o" "sched_cell_v2.zig"])
      (run! [malm "emit-module" "sched_cell_bad.malm" "--shared-rt" "malm_rt" "-o" "sched_cell_bad.zig"])
      (run! [malm "emit-module" "sched_cell_abi_bad.malm" "--shared-rt" "malm_rt" "-o" "sched_cell_abi_bad.zig"])

      (let [c-v1 (make-cert-spec (str dir "/sched_cell_v1.zig") v1-mf true)
            c-v2 (make-cert-spec (str dir "/sched_cell_v2.zig") v2-mf true)
            c-bad (make-cert-spec (str dir "/sched_cell_bad.zig") nil false)
            c-abi-bad (make-cert-spec (str dir "/sched_cell_abi_bad.zig") nil false)]
        (when-not (= (:hex c-v1) (:hex c-v2))
          (fail! "v1/v2 schema_hash mismatch:" (:hex c-v1) (:hex c-v2)))
        (when (= (:hex c-v1) (:hex c-bad))
          (fail! "sched_cell_bad unexpectedly matched v1 schema_hash!"))
        (when-not (= (:hex c-v1) (:hex c-abi-bad))
          (fail! "Experiment 2 failed: sched_cell_abi_bad did not emit matching schema_hash!"))
        (println (str "[OK] Experiment 2 confirmed: sched_cell_abi_bad failed Z3 yet emitted identical schema_hash 0x"
                      (:hex c-abi-bad)))

        ;; 4. Emit Cryptographic HMAC-SHA256 Proof Certificates (`proof_certs.zig`)
        (let [certs-src
              (str "//! Generated by verify.bb from `malm verify --manifest-out` + emitted Zig SHA-256.\n"
                   "//! Binds Z3 verification manifests via HMAC-SHA256 into Ring-0 hot-swap descriptors.\n\n"
                   "pub const ProofCert = struct {\n"
                   "    verified_ok: bool,\n"
                   "    unconditional: bool,\n"
                   "    proved_fns: u16,\n"
                   "    failed_fns: u16,\n"
                   "    unknown_fns: u16,\n"
                   "    code_sha256: [32]u8,\n"
                   "    manifest_sha256: [32]u8,\n"
                   "    hmac_tag: [32]u8,\n"
                   "};\n\n"
                   "pub const TRUST_ROOT_HMAC_KEY: [32]u8 = " (zig-byte-array trust-root-key-bytes) ";\n\n"
                   (emit-cert-zig "cert_v1" c-v1) "\n"
                   (emit-cert-zig "cert_v2" c-v2) "\n"
                   (emit-cert-zig "cert_bad" c-bad) "\n"
                   (emit-cert-zig "cert_abi_bad" c-abi-bad))]
          (spit (str dir "/proof_certs.zig") certs-src)))

      ;; 5. Build Freestanding AArch64 EL1 Binary & Inspect ELF Sections
      (run! [zig "build-exe" "-target" "aarch64-freestanding-none" "-mcpu" "apple_m1" "-O" "ReleaseSmall"
             "-fno-stack-check" "-fstrip" "-T" "linker.ld"
             "--dep" "malm_rt" "--dep" "sched_cell_v1" "--dep" "sched_cell_v2"
             "--dep" "sched_cell_bad" "--dep" "sched_cell_abi_bad" "--dep" "proof_certs"
             "-Mroot=karna_kernel.zig"
             "-Mmalm_rt=malm_rt.zig"
             "--dep" "malm_rt" "-Msched_cell_v1=sched_cell_v1.zig"
             "--dep" "malm_rt" "-Msched_cell_v2=sched_cell_v2.zig"
             "--dep" "malm_rt" "-Msched_cell_bad=sched_cell_bad.zig"
             "--dep" "malm_rt" "-Msched_cell_abi_bad=sched_cell_abi_bad.zig"
             "-Mproof_certs=proof_certs.zig"
             "-femit-bin=karna.elf"])
      (run! [zig "objcopy" "-O" "binary" "karna.elf" "karna.bin"])
      (println "Built karna.elf:" (fs/size (str dir "/karna.elf")) "bytes")
      (println "Built karna.bin:" (fs/size (str dir "/karna.bin")) "bytes")
      (run! [objdump "-h" "karna.elf"])

      ;; 6. Build KVM Harness & Execute Full Verification Session with Transcript Assertions
      (run! [gcc "-O2" "-Wall" "-Wextra" "-o" "boot_karna" "boot_karna.c"])
      (let [res (capture! ["./boot_karna" "--bin" "karna.bin" "--bench-boot" "30"])
            out (:out res)
            err (:err res)]
        (print out)
        (when-not (str/blank? err) (binding [*out* *err*] (print err)))
        (when-not (zero? (:exit res))
          (fail! "boot_karna exited with" (:exit res)))

        ;; Assert every single security, ABI, proof-gate, capability, and real-IRQ property!
        (assert-contains! out "\n42\n" "S-expr arithmetic")
        (assert-contains! out "(hotswap-unpriv :ok false :err_code 8 " "CAP_HOTSWAP enforcement")
        (assert-contains! out "(hotswap :ok true :from_to v1->v2 :schema 0x231cc2145f6cefbd :hmac_verified true " "Verified v1->v2 swap")
        (assert-contains! out "(hotswap-bad :ok false :err_code 3 " "ABI schema_hash rejection")
        (assert-contains! out "(probe-schema-only-vuln :schema_match true :schema 0x231cc2145f6cefbd :tick_dropped_ticks 1 :live_dropped_ticks 0)" "Schema-only vulnerability proof")
        (assert-contains! out "(hotswap-abi-bad :ok false :err_code 7 " "HMAC proof-manifest rejection")
        (assert-contains! out "(hotswap-abi-bad-forged :ok false :err_code 7 " "Forged-metadata HMAC rejection")
        (assert-contains! out "(hotswap-bench :iters 1000 :ok 1000 :ok_fast 1000 " "1000/1000 hot-swap bench")
        (assert-contains! out "(hotswap-irq-bench :swaps 20000 :swaps_ok 20000 " "20000/20000 IRQ hot-swap bench")
        (let [m (re-find #":irq_ticks (\d+) :expected_irq_ticks (\d+) :catchups (\d+) :dropped_irq_ticks (\d+) :sched_ticks_delta (\d+) :valid_after (\d+)" out)]
          (when-not m
            (fail! "Could not parse hotswap-irq-bench metrics from transcript"))
          (let [[_ irq-ticks exp-ticks _ dropped sched-delta valid-after] m
                irq-n (parse-long irq-ticks)
                exp-n (parse-long exp-ticks)
                drop-n (parse-long dropped)
                delta-n (parse-long sched-delta)
                valid-n (parse-long valid-after)]
            (when-not (and (pos? irq-n) (pos? exp-n) (zero? drop-n) (= irq-n delta-n) (= 1 valid-n))
              (fail! "IRQ hot-swap assertion failed:"
                     {:irq_ticks irq-n :expected exp-n :dropped drop-n :sched_delta delta-n :valid_after valid-n}))
            (println (str "[OK] Real GICv3+CNTV IRQ assertion passed: "
                          irq-n " timer IRQs delivered (expected " exp-n "), 0 dropped, "
                          delta-n " scheduler ticks executed across 20,000 live hot-swaps."))))
        (assert-contains! out "(fb-bench :bytes 1024000 " "Warm FB benchmark")
        (assert-contains! out "[KARNA] clean halt requested." "Clean halt"))

      (println "ALL KÄRNA CHECKS PASSED"))
    (finally
      (fs/delete-tree tmp-dir))))
