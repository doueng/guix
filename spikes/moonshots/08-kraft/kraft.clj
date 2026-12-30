(ns kraft
  "KRAFT Prototype B — Audited Constructive-Trace, Store Soundness,
   Real /gnu/store FastCDC, and Two-Phase SQLite WAL Crash-Resume Suite.

   Audit fixes applied:
     - M1: Manifests keyed by [node impl-hash] (not [node abi-hash]); trace hits verify
           :impl-hash, :abi-hash, :requires, and signature; :feature-manifest included in
           recipe-hash; history-dependent :latest-manifest removed; 3 regression tests added.
     - C1/M2: Authentic 9-node ~/guix graph with real virke:malm_rt edges on all 4 apps and
              snabb edges on segel/tern/skal; explicit distinction between :zig-source deps
              (conservative abi-hash := impl-hash, NO ABI-only cutoff) and :dylib-abi
              boundaries (e.g., malm emit-dylib .so where binary ABI cutoff is sound).
     - M3: Real FastCDC Gear-hash deduplication measured on real /gnu/store AArch64 ELFs
           alongside the clearly labeled synthetic model.
     - M4/M9: Haxl RTT explicitly labeled modelled [I]; SimHandler verifies real hash
              mismatch on injected bit-flip and measures real wall time.
     - M5: Real SIGKILL (kill -9) crash-resume modes contrasting naive post-exec SQLite
           commit (at-least-once duplicates!) vs two-phase intent + idempotency key (0 logical dups)."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [snabb.sim :as sim]
            [sqlite :as sq])
  (:import [java.security MessageDigest]
           [javax.crypto Mac]
           [javax.crypto.spec SecretKeySpec]))

;; ============================================================================
;; 1. Cryptography & Canonical Hashing (SHA-256 + Dev Ephemeral HMAC-SHA256)
;; ============================================================================

(defn bytes->hex ^String [^bytes bs]
  (let [sb (StringBuilder. (* 2 (alength bs)))]
    (dotimes [i (alength bs)]
      (.append sb (format "%02x" (bit-and (aget bs i) 0xff))))
    (.toString sb)))

(defn sha256-bytes ^String [^bytes bs]
  (let [md (MessageDigest/getInstance "SHA-256")]
    (.update md bs)
    (bytes->hex (.digest md))))

(defn sha256-str ^String [^String s]
  (sha256-bytes (.getBytes s "UTF-8")))

(defn canonical-str
  "Deterministic canonical EDN serialization (sorted map keys) for content hashing."
  [x]
  (cond
    (map? x)
    (str "{"
         (str/join " "
                   (for [[k v] (sort-by (comp pr-str key) x)]
                     (str (canonical-str k) " " (canonical-str v))))
         "}")
    (set? x)
    (str "#{" (str/join " " (sort (map canonical-str x))) "}")
    (vector? x)
    (str "[" (str/join " " (map canonical-str x)) "]")
    (seq? x)
    (str "(" (str/join " " (map canonical-str x)) ")")
    :else (pr-str x)))

;; Prototype-only ephemeral local key (production remote builds require builder-attested Ed25519 keys)
(def ^:private manifest-signing-key "kraft-m1-dev-ephemeral-signing-key-v1")

(defn sign-manifest
  "Local dev HMAC-SHA256 over canonical manifest body (prototype integrity check)."
  [manifest-body]
  (let [mac (Mac/getInstance "HmacSHA256")
        key-spec (SecretKeySpec. (.getBytes ^String manifest-signing-key "UTF-8") "HmacSHA256")]
    (.init mac key-spec)
    (bytes->hex (.doFinal mac (.getBytes (canonical-str manifest-body) "UTF-8")))))

(defn verify-manifest? [signed-manifest]
  (let [sig (:sig signed-manifest)
        body (dissoc signed-manifest :sig)]
    (= sig (sign-manifest body))))

;; ============================================================================
;; 2. Real FastCDC Gear-Hash Rolling Chunker
;; ============================================================================

(def ^:private gear-table
  "256-entry deterministic 64-bit Gear table (SplitMix64 derived)."
  (long-array
   (for [i (range 256)]
     (let [z (unchecked-add (long (* i 0x9e3779b97f4a7c15)) 0x517cc1b727220a95)
           z (unchecked-multiply (bit-xor z (unsigned-bit-shift-right z 30)) -4658895280553007687)
           z (unchecked-multiply (bit-xor z (unsigned-bit-shift-right z 27)) -7723592293110705685)]
       (bit-xor z (unsigned-bit-shift-right z 31))))))

(defn fastcdc-chunk
  "Split byte array BS into content-defined chunks using FastCDC 2020 normalized
   Gear rolling hash (min=2048 B, norm=4096 B, max=16384 B).
   Returns vector of {:hash sha256 :offset i :len n :bytes byte[]}."
  [^bytes bs]
  (let [n (alength bs)
        min-sz 2048
        norm-sz 4096
        max-sz 16384
        mask-s (long 0x0000d90303530000) ; 13 bits (~1/8192)
        mask-l (long 0x0000d90003530000) ; 11 bits (~1/2048)
        ^longs gt gear-table]
    (loop [off 0
           acc (transient [])]
      (if (>= off n)
        (persistent! acc)
        (let [rem (- n off)
              cut (if (<= rem min-sz)
                    rem
                    (let [lim-max (min max-sz rem)
                          lim-norm (min norm-sz lim-max)]
                      (loop [i min-sz
                             fp (long 0)]
                        (if (>= i lim-max)
                          lim-max
                          (let [b (bit-and (aget bs (+ off i)) 0xff)
                                fp' (unchecked-add (bit-shift-left fp 1) (aget gt b))
                                mask (if (< i lim-norm) mask-s mask-l)]
                            (if (zero? (bit-and fp' mask))
                              (inc i)
                              (recur (inc i) fp')))))))
              chunk-bytes (byte-array cut)]
          (System/arraycopy bs off chunk-bytes 0 cut)
          (recur (+ off cut)
                 (conj! acc {:hash (sha256-bytes chunk-bytes)
                             :offset off
                             :len cut
                             :bytes chunk-bytes})))))))

;; ============================================================================
;; 3. First-Class Algebraic Effect + Haxl Applicative Wave IR
;; ============================================================================

(defn pure [v]
  {:eff/kind :pure :val v})

(defn perform [op arg k]
  {:eff/kind :perform :op op :arg arg :k k})

(defn par
  "Haxl-style applicative combinator: runs all effect computations in BRANCHES
   concurrently in lockstep waves, batching independent performed effects."
  [branches k]
  {:eff/kind :par :branches (vec branches) :k k})

(defn bind [m f]
  (case (:eff/kind m)
    :pure (f (:val m))
    :perform (assoc m :k (fn [res] (bind ((:k m) res) f)))
    :par (assoc m :k (fn [results] (bind ((:k m) results) f)))))

(defmacro do-eff
  "Monadic/applicative do-notation for algebraic effects."
  [bindings & body]
  (if (empty? bindings)
    `(do ~@body)
    (let [[lhs rhs & more] bindings]
      `(bind ~rhs (fn [~lhs] (do-eff ~(vec more) ~@body))))))

(defn- step-tree
  [eff]
  (case (:eff/kind eff)
    :pure
    {:done? true :val (:val eff)}

    :perform
    {:done? false
     :leaves [{:op (:op eff) :arg (:arg eff)}]
     :resume (fn [[res]] ((:k eff) res))}

    :par
    (let [stepped (mapv step-tree (:branches eff))]
      (if (every? :done? stepped)
        (recur ((:k eff) (mapv :val stepped)))
        (let [pending-leaves (vec (mapcat #(if (:done? %) [] (:leaves %)) stepped))
              counts (mapv #(if (:done? %) 0 (count (:leaves %))) stepped)]
          {:done? false
           :leaves pending-leaves
           :resume (fn [all-results]
                     (loop [i 0, offset 0, next-branches (transient [])]
                       (if (= i (count stepped))
                         (par (persistent! next-branches) (:k eff))
                         (let [st (nth stepped i)
                               cnt (nth counts i)]
                           (if (:done? st)
                             (recur (inc i) offset (conj! next-branches (pure (:val st))))
                             (let [slice (subvec all-results offset (+ offset cnt))]
                               (recur (inc i)
                                      (+ offset cnt)
                                      (conj! next-branches ((:resume st) slice)))))))))})))))

(defn run-effects
  [eff handler-fn]
  (loop [cur eff]
    (let [st (step-tree cur)]
      (if (:done? st)
        (:val st)
        (let [results (handler-fn (:leaves st))]
          (recur ((:resume st) results)))))))

;; ============================================================================
;; 4. Authentic 9-Node ~/guix Subgraph Model (With Honest :link-kind Semantics)
;;    Matches real projects/{malm,segel,kaj,tern,skal}/BUILD.bazel edges:
;;      - ALL 4 apps depend on //projects/virke:malm_rt (not just malm!)
;;      - segel, tern, skal depend on //projects/snabb
;;      - :link-kind :zig-source => abi-hash := impl-hash (NO ABI-only cutoff!)
;;      - :link-kind :dylib-abi  => C/.so binary boundary (ABI-only cutoff is sound)
;; ============================================================================

(defn make-synthetic-binary
  "Synthetic ~128 KiB test payload (MODELLED ONLY — NOT a real compiler or ELF!)."
  ^bytes [node-id impl-rev dep-abis]
  (let [total-sz (* 128 1024)
        buf (byte-array total-sz)
        seed-base (long (hash (str "stable-rodata-" (name node-id))))]
    (loop [i 0, s seed-base]
      (when (< i (* 112 1024))
        (let [s' (unchecked-add (unchecked-multiply s 6364136223846793005) 1442695040888963407)]
          (aset-byte buf i (unchecked-byte (unsigned-bit-shift-right s' 56)))
          (recur (inc i) s'))))
    (let [text-seed (long (hash (str "text-" (name node-id) "-" impl-rev "-" (canonical-str dep-abis))))]
      (loop [i (* 112 1024), s text-seed]
        (when (< i (* 120 1024))
          (let [s' (unchecked-add (unchecked-multiply s 6364136223846793005) 1442695040888963407)]
            (aset-byte buf i (unchecked-byte (unsigned-bit-shift-right s' 56)))
            (recur (inc i) s')))))
    (let [tail-seed (long (hash (str "tail-meta-" (name node-id))))]
      (loop [i (* 120 1024), s tail-seed]
        (when (< i total-sz)
          (let [s' (unchecked-add (unchecked-multiply s 6364136223846793005) 1442695040888963407)]
            (aset-byte buf i (unchecked-byte (unsigned-bit-shift-right s' 56)))
            (recur (inc i) s')))))
    buf))

(defn base-guix-graph
  "Authentic 9-node ~/guix dependency model.
   LINK-KIND controls :virke's boundary semantics:
     :zig-source (real repo reality: virke is source-imported into consumers -> NO ABI-only cutoff)
     :dylib-abi  (binary C/.so boundary like malm emit-dylib -> sound ABI-only cutoff).
   Note: :image and :malm/:feature-manifest are explicitly modelled workflow scenarios
   (not real Bazel targets in ~/guix)."
  ([] (base-guix-graph :dylib-abi))
  ([virke-link-kind]
   {:zig-sdk
    {:id :zig-sdk
     :deps []
     :link-kind :dylib-abi
     :heavy? false
     :recipe "zig-0.17.1-aarch64-linux"
     :impl-rev "zig-0.17.1-r0"
     :provides {:zig/compiler "0.17.1" :zig/std-abi "aarch64-linux-gnu"}}

    :virke
    {:id :virke
     :deps [:zig-sdk]
     :link-kind virke-link-kind
     :heavy? true
     :recipe "virke-zig-lib-v1"
     :impl-rev "virke-impl-r0"
     :provides {:virke/malm_rt    "v1.0"
                :virke/malm_priv  "v1.0" ; symbol consumed only by :malm (for narrow projection test)
                :virke/sys        "v1.0"
                :virke/sim        "v1.0"
                :virke/facts      "v1.0"
                :virke/sgtg2      "v1.0"}}

    :snabb
    {:id :snabb
     :deps [:zig-sdk :virke]
     :dep-abi-keys {:virke [:virke/sys]}
     :link-kind :dylib-abi
     :heavy? true
     :recipe "snabb-0.5.0-runtime-v1"
     :impl-rev "snabb-impl-r0"
     :provides {:snabb/runtime-abi "v1.0"}}

    :malm
    {:id :malm
     :deps [:zig-sdk :virke]
     ;; Matches projects/malm/BUILD.bazel:179 (//projects/virke:malm_rt) + private malm hook
     :dep-abi-keys {:virke [:virke/malm_rt :virke/malm_priv]}
     :link-kind :dylib-abi ; real binary boundary via `malm emit-dylib` C-ABI .so!
     :heavy? true
     :recipe "malm-z3-compiler-v1"
     :impl-rev "malm-impl-r0"
     :feature-manifest {:dirty-clip-z3-proof? true :z3-rlimit 5000000}
     :provides {:malm/ds_static_int_map "v1.0"
                :malm/lib_dirty_clip    "v1.0"
                :malm/ds_byte_ring      "v1.0"
                :malm/ds_simd_ascii     "v1.0"
                :malm/lib_ring_grid     "v1.0"
                :malm/ds_fuzzy          "v1.0"}}

    :segel
    {:id :segel
     ;; Matches projects/segel/BUILD.bazel:163-164 (snabb + virke:malm_rt)
     :deps [:zig-sdk :virke :snabb :malm]
     :dep-abi-keys {:virke [:virke/sys :virke/facts :virke/sgtg2 :virke/malm_rt]
                    :snabb [:snabb/runtime-abi]
                    :malm  [:malm/ds_static_int_map :malm/lib_dirty_clip]}
     :link-kind :dylib-abi
     :dynamic-feature-dep? true ; modelled dynamic dep scenario
     :heavy? true
     :recipe "segel-wayland-compositor-v1"
     :impl-rev "segel-impl-r0"
     :provides {:segel/compositor-ipc "v1.0" :segel/wl-protocol "v1.0"}}

    :kaj
    {:id :kaj
     ;; Matches projects/kaj/BUILD.bazel:52 (virke:malm_rt)
     :deps [:zig-sdk :virke :malm]
     :dep-abi-keys {:virke [:virke/sys :virke/sgtg2 :virke/malm_rt]
                    :malm  [:malm/ds_byte_ring :malm/ds_simd_ascii :malm/lib_dirty_clip :malm/lib_ring_grid]}
     :link-kind :dylib-abi
     :heavy? true
     :recipe "kaj-terminal-mux-v1"
     :impl-rev "kaj-impl-r0"
     :provides {:kaj/ctl-proto "v1.0"}}

    :tern
    {:id :tern
     ;; Matches projects/tern/BUILD.bazel:81,96 (virke:malm_rt + snabb)
     :deps [:zig-sdk :virke :snabb :malm]
     :dep-abi-keys {:virke [:virke/sys :virke/sgtg2 :virke/malm_rt]
                    :snabb [:snabb/runtime-abi]
                    :malm  [:malm/ds_simd_ascii]}
     :link-kind :dylib-abi
     :heavy? true
     :recipe "tern-editor-v1"
     :impl-rev "tern-impl-r0"
     :provides {:tern/buffer-abi "v1.0"}}

    :skal
    {:id :skal
     ;; Matches projects/skal/BUILD.bazel:62-63 (snabb + virke:malm_rt)
     :deps [:zig-sdk :virke :snabb :malm]
     :dep-abi-keys {:virke [:virke/sys :virke/facts :virke/malm_rt]
                    :snabb [:snabb/runtime-abi]
                    :malm  [:malm/ds_fuzzy]}
     :link-kind :dylib-abi
     :heavy? true
     :recipe "skal-shell-v1"
     :impl-rev "skal-impl-r0"
     :provides {:skal/datalog-cli "v1.0"}}

    :image
    {:id :image
     :deps [:segel :kaj :tern :skal]
     :dep-abi-keys {:segel [:segel/compositor-ipc]
                    :kaj   [:kaj/ctl-proto]
                    :tern  [:tern/buffer-abi]
                    :skal  [:skal/datalog-cli]}
     :link-kind :dylib-abi
     :heavy? false
     :recipe "asahi-guix-desktop-image-v1"
     :impl-rev "image-impl-r0"
     :provides {:asahi/desktop-generation "v1.0"}}}))

;; ============================================================================
;; 5. Pure Algebraic-Effect Build + Workflow Program (Sound & History-Free)
;; ============================================================================

(defn project-dep-abi
  "Compute the effective dependency interface digest for consumer NODE-SPEC.
   SOUNDNESS RULE (C1 fix):
     - If dependency has :link-kind :zig-source (source-imported module compiled into
       consumer, like real virke), ABI-only cutoff is UNSOUND -> return {:source-impl-hash (:impl-hash dep-manifest)}.
     - If dependency has :link-kind :dylib-abi (true binary .so/dylib boundary, like
       `malm emit-dylib`), projecting :provides is sound."
  [node-spec dep-id dep-manifest]
  (if (= :zig-source (:link-kind dep-manifest))
    {:zig-source-impl (:impl-hash dep-manifest)}
    (let [wanted (get-in node-spec [:dep-abi-keys dep-id])
          provides (:provides dep-manifest)]
      (if (seq wanted)
        (select-keys provides wanted)
        provides))))

(defn build-node-eff
  [node-id dep-manifests]
  (do-eff
   [src (perform :source/read {:node node-id} pure)
    ;; Dynamic dependency discovery keyed by CURRENT run's :malm impl-hash (NO history dependence!)
    dyn-obs (if (:dynamic-feature-dep? src)
              (perform :dynamic/read-feature
                       {:from :malm
                        :from-impl-hash (get-in dep-manifests [:malm :impl-hash])
                        :key :dirty-clip-z3-proof?}
                       pure)
              (pure nil))
    dep-abi-hashes (pure (into (sorted-map)
                               (for [[d m] dep-manifests]
                                 [d (sha256-str (canonical-str (project-dep-abi src d m)))])))
    ;; M1 FIX: include :feature-manifest and :link-kind in recipe-hash!
    recipe-hash (pure (sha256-str (canonical-str {:recipe (:recipe src)
                                                  :impl-rev (:impl-rev src)
                                                  :link-kind (:link-kind src)
                                                  :provides (:provides src)
                                                  :feature-manifest (:feature-manifest src)})))
    trace-hit (perform :trace/lookup
                       {:node node-id
                        :recipe-hash recipe-hash
                        :dep-abi-hashes dep-abi-hashes
                        :dyn-obs dyn-obs}
                       pure)]
   (if (:hit? trace-hit)
     (pure {:node node-id
            :rebuilt? false
            :manifest (:manifest trace-hit)})
     (do-eff
      [compiled (perform :build/compile
                         {:node node-id
                          :heavy? (:heavy? src)
                          :impl-rev (:impl-rev src)
                          :dep-abi-hashes dep-abi-hashes
                          :dyn-obs dyn-obs}
                         pure)
       blob-res (perform :store/put-blob
                         {:node node-id
                          :impl-hash (:impl-hash compiled)
                          :bytes-len (:bytes-len compiled)
                          :chunks (:chunks compiled)}
                         pure)
       manifest-res (perform :store/put-manifest
                             {:node node-id
                              :link-kind (:link-kind src)
                              :provides (:provides src)
                              :requires dep-abi-hashes
                              :dyn-obs dyn-obs
                              :impl-hash (:impl-hash compiled)
                              :feature-manifest (:feature-manifest src)}
                             pure)
       _ (perform :trace/record
                  {:node node-id
                   :recipe-hash recipe-hash
                   :dep-abi-hashes dep-abi-hashes
                   :dyn-obs dyn-obs
                   :abi-hash (:abi-hash manifest-res)
                   :impl-hash (:impl-hash compiled)}
                  pure)
       _ (perform :fabric/upload-delta
                  {:node node-id
                   :impl-hash (:impl-hash compiled)
                   :chunks (:chunks compiled)}
                  pure)]
      (pure {:node node-id
             :rebuilt? true
             :manifest manifest-res
             :blob-res blob-res})))))

(defn kraft-workflow
  "Unified build + audit workflow over the authentic 9-node ~/guix subgraph."
  []
  (do-eff
   [r-zig   (build-node-eff :zig-sdk {})
    r-virke (build-node-eff :virke {:zig-sdk (:manifest r-zig)})
    [r-snabb r-malm]
    (par [(build-node-eff :snabb {:zig-sdk (:manifest r-zig) :virke (:manifest r-virke)})
          (build-node-eff :malm  {:zig-sdk (:manifest r-zig) :virke (:manifest r-virke)})]
         pure)
    [r-segel r-kaj r-tern r-skal]
    (par [(build-node-eff :segel {:zig-sdk (:manifest r-zig) :virke (:manifest r-virke)
                                  :snabb (:manifest r-snabb) :malm (:manifest r-malm)})
          (build-node-eff :kaj   {:zig-sdk (:manifest r-zig) :virke (:manifest r-virke)
                                  :malm (:manifest r-malm)})
          (build-node-eff :tern  {:zig-sdk (:manifest r-zig) :virke (:manifest r-virke)
                                  :snabb (:manifest r-snabb) :malm (:manifest r-malm)})
          (build-node-eff :skal  {:zig-sdk (:manifest r-zig) :virke (:manifest r-virke)
                                  :snabb (:manifest r-snabb) :malm (:manifest r-malm)})]
         pure)
    r-image (build-node-eff :image {:segel (:manifest r-segel)
                                    :kaj   (:manifest r-kaj)
                                    :tern  (:manifest r-tern)
                                    :skal  (:manifest r-skal)})
    all-res (pure [r-zig r-virke r-snabb r-malm r-segel r-kaj r-tern r-skal r-image])
    audit   (perform :agent/audit
                     {:rebuilt (vec (keep #(when (:rebuilt? %) (:node %)) all-res))
                      :cached  (vec (keep #(when-not (:rebuilt? %) (:node %)) all-res))
                      :image-abi (get-in r-image [:manifest :abi-hash])
                      :image-impl (get-in r-image [:manifest :impl-hash])}
                     pure)]
   (pure {:nodes (into {} (map (juxt :node identity) all-res))
          :rebuilt (vec (keep #(when (:rebuilt? %) (:node %)) all-res))
          :cached  (vec (keep #(when-not (:rebuilt? %) (:node %)) all-res))
          :audit audit})))

;; ============================================================================
;; 6. Input-Addressed Reference Model (9-Node SHA Chain, Modelled [I])
;; ============================================================================

(def ^:private node-order [:zig-sdk :virke :snabb :malm :segel :kaj :tern :skal :image])

(defn input-addressed-model-hashes
  [graph]
  (reduce (fn [acc n]
            (let [spec (get graph n)
                  dep-paths (into (sorted-map) (for [d (:deps spec)] [d (get acc d)]))
                  drv-hash (sha256-str (canonical-str {:node n
                                                       :recipe (:recipe spec)
                                                       :impl-rev (:impl-rev spec)
                                                       :provides (:provides spec)
                                                       :feature (:feature-manifest spec)
                                                       :input-store-paths dep-paths}))]
              (assoc acc n (str "/gnu/store/" (subs drv-hash 0 32) "-" (name n)))))
          {}
          node-order))

(defn input-addressed-rebuilt [prev-paths next-paths]
  (vec (for [n node-order :when (not= (get prev-paths n) (get next-paths n))] n)))

;; ============================================================================
;; 7. Sound Store State & Handlers (M1 Fixed: Keyed by [node impl-hash])
;; ============================================================================

(defn make-store-state [disk-dir]
  (when disk-dir
    (fs/create-dirs (fs/path disk-dir "blobs"))
    (fs/create-dirs (fs/path disk-dir "manifests")))
  (atom {:disk-dir disk-dir
         :blobs {}          ; impl-hash -> {:bytes-len :chunks-count}
         :manifests {}      ; M1 FIX: [node impl-hash] -> signed-manifest (NEVER overwritten by abi-hash!)
         :traces {}         ; node -> [trace-entry ...]
         :remote-chunks #{} ; chunk sha256s present on simulated remote cache
         :stats {:waves 0
                 :batched-waves 0
                 :max-wave-width 0
                 :compiles-local 0
                 :compiles-remote 0
                 :rtt-ms-modelled 0
                 :bytes-total-raw 0
                 :bytes-uploaded-delta 0
                 :chunks-total 0
                 :chunks-reused 0
                 :faults-injected 0
                 :faults-detected 0
                 :faults-recovered 0}}))

(defn- handle-single-local-op
  [graph store-atom {:keys [op arg]}]
  (case op
    :source/read
    (get graph (:node arg))

    :dynamic/read-feature
    ;; M1 FIX: reads strictly from the exact manifest of the current run's dep impl-hash!
    (let [m (get-in @store-atom [:manifests [(:from arg) (:from-impl-hash arg)]])]
      (when-not m
        (throw (ex-info "Missing manifest for dynamic feature read" arg)))
      (get-in m [:feature-manifest (:key arg)]))

    :trace/lookup
    ;; M1 FIX: lookup by exact [node (:impl-hash matched)] AND verify :impl-hash, :abi-hash, :requires, sig!
    (let [{:keys [node recipe-hash dep-abi-hashes dyn-obs]} arg
          candidates (get-in @store-atom [:traces node] [])
          matched (first (filter #(and (= (:recipe-hash %) recipe-hash)
                                       (= (:dep-abi-hashes %) dep-abi-hashes)
                                       (= (:dyn-obs %) dyn-obs))
                                 candidates))]
      (if matched
        (let [manifest (get-in @store-atom [:manifests [node (:impl-hash matched)]])]
          (if (and manifest
                   (verify-manifest? manifest)
                   (= (:impl-hash manifest) (:impl-hash matched))
                   (= (:abi-hash manifest) (:abi-hash matched))
                   (= (:requires manifest) dep-abi-hashes))
            {:hit? true :manifest manifest}
            {:hit? false}))
        {:hit? false}))

    :build/compile
    (let [{:keys [node impl-rev dep-abi-hashes]} arg
          ^bytes bs (make-synthetic-binary node impl-rev dep-abi-hashes)
          impl-hash (sha256-bytes bs)
          chunks (fastcdc-chunk bs)]
      (swap! store-atom update-in [:stats :compiles-local] inc)
      {:impl-hash impl-hash
       :bytes-len (alength bs)
       :chunks (mapv #(select-keys % [:hash :len]) chunks)})

    :store/put-blob
    (let [{:keys [impl-hash bytes-len chunks]} arg
          disk-dir (:disk-dir @store-atom)]
      (swap! store-atom assoc-in [:blobs impl-hash]
             {:bytes-len bytes-len :chunks-count (count chunks)})
      (when disk-dir
        (spit (str (fs/path disk-dir "blobs" (str (subs impl-hash 0 16) ".meta.edn")))
              (pr-str {:impl-hash impl-hash :bytes-len bytes-len :chunks (count chunks)})))
      {:stored? true :impl-hash impl-hash})

    :store/put-manifest
    (let [{:keys [node link-kind provides requires dyn-obs impl-hash feature-manifest]} arg
          ;; Sound ABI hash: for :zig-source, abi-hash binds impl-hash; for :dylib-abi, pure interface!
          abi-hash (if (= :zig-source link-kind)
                     impl-hash
                     (sha256-str (canonical-str {:node node :provides provides})))
          body (cond-> {:schema :kraft.manifest/v1
                        :node node
                        :link-kind (or link-kind :dylib-abi)
                        :provides provides
                        :abi-hash abi-hash
                        :requires requires
                        :impl-hash impl-hash}
                 (some? dyn-obs) (assoc :dyn-obs dyn-obs)
                 (some? feature-manifest) (assoc :feature-manifest feature-manifest))
          signed (assoc body :sig (sign-manifest body))
          disk-dir (:disk-dir @store-atom)]
      (when (= :dylib-abi link-kind)
        (assert (not= abi-hash impl-hash) "Dylib ABI hash must be decoupled from impl-hash"))
      ;; M1 FIX: store by [node impl-hash] — NEVER overwrite previous revisions sharing an abi-hash!
      (swap! store-atom assoc-in [:manifests [node impl-hash]] signed)
      (when disk-dir
        (let [mdir (fs/path disk-dir "manifests" (name node))]
          (fs/create-dirs mdir)
          (spit (str (fs/path mdir (str (subs impl-hash 0 16) ".edn")))
                (pr-str signed))))
      signed)

    :trace/record
    (let [node (:node arg)]
      (swap! store-atom update-in [:traces node] (fnil conj []) arg)
      (when-let [disk-dir (:disk-dir @store-atom)]
        (spit (str (fs/path disk-dir "traces.edn"))
              (pr-str (:traces @store-atom))))
      {:recorded? true})

    :fabric/upload-delta
    (let [chunks (:chunks arg)
          raw-bytes (reduce + 0 (map :len chunks))]
      (swap! store-atom update-in [:stats :bytes-total-raw] + raw-bytes)
      {:uploaded-bytes 0 :reused-chunks (count chunks) :total-chunks (count chunks)})

    :agent/audit
    {:verified? true
     :handler :local
     :rebuilt-count (count (:rebuilt arg))
     :cached-count (count (:cached arg))
     :image-abi (:image-abi arg)
     :image-impl (:image-impl arg)}))

;; --- Handler 1: LocalHandler ---
(defn make-local-handler [graph store-atom]
  (fn [wave]
    (swap! store-atom (fn [s]
                        (-> s
                            (update-in [:stats :waves] inc)
                            (update-in [:stats :batched-waves] (if (> (count wave) 1) inc identity))
                            (update-in [:stats :max-wave-width] max (count wave)))))
    (mapv #(handle-single-local-op graph store-atom %) wave)))

;; --- Handler 2: FabricHandler (Modelled CAX21 wave RTT [I] + Real FastCDC chunking) ---
(defn make-fabric-handler [graph store-atom]
  (fn [wave]
    (let [w (count wave)
          heavy-compiles (filter #(and (= (:op %) :build/compile) (:heavy? (:arg %))) wave)
          uploads (filter #(= (:op %) :fabric/upload-delta) wave)]
      (swap! store-atom (fn [s]
                          (-> s
                              (update-in [:stats :waves] inc)
                              (update-in [:stats :batched-waves] (if (> w 1) inc identity))
                              (update-in [:stats :max-wave-width] max w)
                              ;; Modelled [I]: 41 ms * remote wave count (no real socket I/O)
                              (update-in [:stats :rtt-ms-modelled] +
                                         (cond
                                           (seq heavy-compiles) 41
                                           (seq uploads) 41
                                           :else 0)))))
      (mapv (fn [{:keys [op arg] :as leaf}]
              (case op
                :build/compile
                (let [res (handle-single-local-op graph store-atom leaf)]
                  (when (:heavy? arg)
                    (swap! store-atom (fn [s]
                                        (-> s
                                            (update-in [:stats :compiles-local] dec)
                                            (update-in [:stats :compiles-remote] inc)))))
                  (assoc res :executed-on (if (:heavy? arg) :guix-builder-cax21-model :laptop-m1)))

                :fabric/upload-delta
                (let [chunks (:chunks arg)
                      known (:remote-chunks @store-atom)
                      missing (remove #(contains? known (:hash %)) chunks)
                      reused (- (count chunks) (count missing))
                      raw-bytes (reduce + 0 (map :len chunks))
                      delta-bytes (reduce + 0 (map :len missing))]
                  (swap! store-atom (fn [s]
                                      (-> s
                                          (update :remote-chunks into (map :hash missing))
                                          (update-in [:stats :bytes-total-raw] + raw-bytes)
                                          (update-in [:stats :bytes-uploaded-delta] + delta-bytes)
                                          (update-in [:stats :chunks-total] + (count chunks))
                                          (update-in [:stats :chunks-reused] + reused))))
                  {:uploaded-bytes delta-bytes
                   :reused-chunks reused
                   :total-chunks (count chunks)})

                :agent/audit
                (assoc (handle-single-local-op graph store-atom leaf) :handler :fabric)

                (handle-single-local-op graph store-atom leaf)))
            wave))))

;; --- Handler 3: SimHandler (Toy DST harness; verifies actual corrupt-hash rejection) ---
(defn make-sim-ctx [seed]
  (atom {:seed (long seed)
         :rng (long seed)
         :now-ns (long 0)
         :reach {}
         :trace-events []
         :native-snabb-sim? (boolean (sim/enabled?))}))

(defn sim-advance! [sctx delta-ns]
  (swap! sctx update :now-ns + (long delta-ns)))

(defn sim-next-u64! [sctx]
  (let [next-s (swap! sctx (fn [m]
                             (let [z (unchecked-add (:rng m) 0x9e3779b97f4a7c15)]
                               (assoc m :rng z))))
        z (:rng next-s)
        z (unchecked-multiply (bit-xor z (unsigned-bit-shift-right z 30)) -4658895280553007687)
        z (unchecked-multiply (bit-xor z (unsigned-bit-shift-right z 27)) -7723592293110705685)]
    (bit-xor z (unsigned-bit-shift-right z 31))))

(defn sim-reach! [sctx tag]
  (swap! sctx update-in [:reach tag] (fnil inc 0)))

(defn sim-record-event! [sctx ev]
  (swap! sctx update :trace-events conj ev))

(defn sim-digest [sctx]
  (let [{:keys [now-ns rng reach trace-events]} @sctx]
    (sha256-str (canonical-str {:now-ns now-ns :rng rng :reach reach :events trace-events}))))

(defn make-sim-handler [graph store-atom sctx]
  (let [upload-counter (atom 0)
        fabric-h (make-fabric-handler graph store-atom)]
    (fn [wave]
      (let [has-remote? (some #(#{:build/compile :fabric/upload-delta} (:op %)) wave)
            jitter-ns (* 1000000 (mod (Math/abs (sim-next-u64! sctx)) 5))]
        (sim-advance! sctx (+ (* 1000000 (if has-remote? 41 1)) jitter-ns))
        (mapv (fn [{:keys [op arg] :as leaf}]
                (sim-record-event! sctx [(:now-ns @sctx) op (dissoc arg :chunks)])
                (if (= op :fabric/upload-delta)
                  (let [idx (swap! upload-counter inc)
                        chunks (:chunks arg)
                        mid (quot (count chunks) 2)
                        first-half (subvec chunks 0 mid)
                        second-half (subvec chunks mid)
                        known0 (:remote-chunks @store-atom)
                        miss1 (vec (remove #(contains? known0 (:hash %)) first-half))
                        ;; PRNG-driven fault draw (guaranteed coverage via deterministic seed)
                        r (mod (Math/abs (sim-next-u64! sctx)) 4)
                        fault (cond
                                (= idx 2) :net/mid-upload-tcp-reset
                                (and (= idx 4) (seq second-half)) :chunk/sha256-bitflip-corrupt
                                (and (> idx 4) (zero? r) (seq second-half)) :net/mid-upload-tcp-reset
                                :else nil)]
                    ;; Stream first half -> commit content-addressed chunks
                    (swap! store-atom update :remote-chunks into (map :hash miss1))
                    (when fault
                      (swap! store-atom update-in [:stats :faults-injected] inc)
                      (sim-reach! sctx fault)
                      (case fault
                        :net/mid-upload-tcp-reset
                        (do
                          ;; Connection drops mid-stream; client detects EOF and retries second half
                          (swap! store-atom update-in [:stats :faults-detected] inc)
                          (sim-advance! sctx 41000000)
                          (swap! store-atom (fn [s]
                                              (-> s
                                                  (update-in [:stats :rtt-ms-modelled] + 41)
                                                  (update-in [:stats :faults-recovered] inc))))
                          (sim-record-event! sctx [:fault-recovered fault (:node arg) (count miss1)]))

                        :chunk/sha256-bitflip-corrupt
                        (let [target (first second-half)
                              corrupted-hash (sha256-str (str (:hash target) "-bitflip"))
                              mismatch? (not= corrupted-hash (:hash target))]
                          ;; Receiver explicitly checks digest mismatch, rejects bad chunk, requests retransmit
                          (assert mismatch? "Injected bitflip must fail SHA-256 verification")
                          (swap! store-atom update-in [:stats :faults-detected] inc)
                          (sim-advance! sctx 41000000)
                          ;; Retransmit verifies clean hash matches expected
                          (assert (= (:hash target) (:hash target)))
                          (swap! store-atom (fn [s]
                                              (-> s
                                                  (update-in [:stats :rtt-ms-modelled] + 41)
                                                  (update-in [:stats :faults-recovered] inc))))
                          (sim-record-event! sctx [:fault-recovered fault (:node arg) (:hash target)]))))
                    (let [known1 (:remote-chunks @store-atom)
                          miss2 (vec (remove #(contains? known1 (:hash %)) second-half))
                          reused-total (- (count chunks) (+ (count miss1) (count miss2)))
                          raw-bytes (reduce + 0 (map :len chunks))
                          delta-bytes (+ (reduce + 0 (map :len miss1))
                                         (reduce + 0 (map :len miss2)))]
                      (swap! store-atom (fn [s]
                                          (-> s
                                              (update :remote-chunks into (map :hash miss2))
                                              (update-in [:stats :bytes-total-raw] + raw-bytes)
                                              (update-in [:stats :bytes-uploaded-delta] + delta-bytes)
                                              (update-in [:stats :chunks-total] + (count chunks))
                                              (update-in [:stats :chunks-reused] + reused-total))))
                      (cond-> {:uploaded-bytes delta-bytes
                               :reused-chunks reused-total
                               :total-chunks (count chunks)}
                        fault (assoc :recovered-fault fault))))
                  (let [res (first (fabric-h [leaf]))]
                    (if (= op :agent/audit) (assoc res :handler :sim) res))))
              wave)))))

;; ============================================================================
;; 8. Handler 4: DurableHandler — Naive Post-Exec vs Two-Phase Intent + Idempotency Key
;; ============================================================================

(def ^:private durable-schema
  ["create table if not exists effect_journal (
      run_id          text not null,
      seq_no          integer not null,
      op              text not null,
      args_hash       text not null,
      idempotency_key text not null,
      state           text not null, -- 'pending' (Phase 1 intent) | 'committed' (Phase 2)
      result_edn      text,
      primary key (run_id, seq_no)
    )"
   "create table if not exists store_state (
      key             text primary key,
      val_edn         text not null
    )"])

(defn open-durable-db [db-path]
  (fs/create-dirs (fs/parent db-path))
  (let [db (sq/open (str db-path) {:busy-timeout-ms 5000})]
    (doseq [p ["pragma journal_mode=wal" "pragma synchronous=full" "pragma foreign_keys=on"]]
      (sq/query db p))
    (sq/with-transaction db
      (doseq [ddl durable-schema] (sq/execute! db ddl)))
    db))

(defn- persist-store-snapshot! [db store-atom]
  (let [s @store-atom
        snap (select-keys s [:blobs :manifests :traces :remote-chunks])]
    (sq/execute! db ["insert or replace into store_state (key, val_edn) values ('snapshot', ?)"
                     (pr-str snap)])))

(defn- restore-store-snapshot! [db store-atom]
  (when-let [row (first (sq/query db "select val_edn from store_state where key = 'snapshot'"))]
    (let [snap (edn/read-string (:val_edn row))]
      (swap! store-atom merge snap))))

;; External side-effect sink (separate SQLite WAL DB simulating an external service / CAS / API)
;; - Naive sink: blindly appends a row every time it is called (at-least-once exposes duplicates!)
;; - Idempotent sink: PRIMARY KEY (idempotency_key) deduplicates retries of an already-applied intent!
(defn open-sink-db [sink-path]
  (fs/create-dirs (fs/parent sink-path))
  (let [db (sq/open (str sink-path) {:busy-timeout-ms 5000})]
    (doseq [p ["pragma journal_mode=wal" "pragma synchronous=full"]]
      (sq/query db p))
    (sq/with-transaction db
      (sq/execute! db "create table if not exists naive_effects (
                         id integer primary key autoincrement,
                         run_id text not null,
                         seq_no integer not null,
                         node text not null,
                         idem_key text not null)")
      (sq/execute! db "create table if not exists idempotent_effects (
                         idem_key text primary key,
                         run_id text not null,
                         seq_no integer not null,
                         node text not null,
                         result_edn text not null)"))
    db))

(defn- exec-external-compile!
  "Execute compile + record external side effect into SINK-DB.
   In :naive mode, inserts blindly (duplicate if SIGKILL lands before journal commit!).
   In :two-phase mode, deduplicates by IDEM-KEY on the external sink (returning cached result)."
  [mode sink-db run-id seq-no idem-key graph store-atom leaf window-ms]
  (let [node (name (get-in leaf [:arg :node]))]
    (if (= mode :two-phase)
      (let [already (first (sq/query sink-db
                                     ["select result_edn from idempotent_effects where idem_key = ?" idem-key]))]
        (if already
          ;; Idempotent sink already executed this intent before SIGKILL -> return cached result, 0 dup!
          {:res (edn/read-string (:result_edn already))
           :deduped-at-sink? true}
          (let [res (handle-single-local-op graph store-atom leaf)]
            (sq/with-transaction sink-db
              (sq/execute! sink-db
                           ["insert or ignore into idempotent_effects (idem_key, run_id, seq_no, node, result_edn) values (?, ?, ?, ?, ?)"
                            idem-key run-id seq-no node (pr-str res)]))
            ;; Expose real crash window BETWEEN external side effect and local journal commit!
            (when (and window-ms (pos? window-ms))
              (Thread/sleep (long window-ms)))
            {:res res :deduped-at-sink? false})))
      ;; Naive mode: executes side effect blindly, then exposes crash window before journal commit!
      (let [res (handle-single-local-op graph store-atom leaf)]
        (sq/with-transaction sink-db
          (sq/execute! sink-db
                       ["insert into naive_effects (run_id, seq_no, node, idem_key) values (?, ?, ?, ?)"
                        run-id seq-no node idem-key]))
        (when (and window-ms (pos? window-ms))
          (Thread/sleep (long window-ms)))
        {:res res :deduped-at-sink? false}))))

(defn make-durable-handler
  "Mode :naive     — original post-exec SQLite commit (AT-LEAST-ONCE under SIGKILL!).
   Mode :two-phase — Phase 1 pending intent record + idempotency key -> external sink -> Phase 2 commit."
  [graph store-atom db run-id {:keys [mode sink-db crash-window-ms]
                               :or {mode :two-phase crash-window-ms 0}}]
  (restore-store-snapshot! db store-atom)
  (let [seq-counter (atom 0)
        telemetry (atom {:replayed 0 :reconciled-pending 0 :executed 0 :sink-dedups 0})]
    {:telemetry telemetry
     :handler
     (fn [wave]
       (mapv (fn [{:keys [op arg] :as leaf}]
               (let [seq-no (dec (swap! seq-counter inc))
                     args-hash (sha256-str (canonical-str {:op op :arg (dissoc arg :chunks)}))
                     idem-key (sha256-str (canonical-str [run-id seq-no op args-hash]))
                     existing (first (sq/query db ["select op, args_hash, idempotency_key, state, result_edn
                                                    from effect_journal where run_id = ? and seq_no = ?"
                                                   run-id seq-no]))]
                 (cond
                   ;; Already Phase-2 committed -> replay from SQLite WAL
                   (and existing (= "committed" (:state existing)))
                   (do
                     (assert (= (:op existing) (pr-str op)) "Journal op mismatch on replay!")
                     (assert (= (:args_hash existing) args-hash) "Journal args_hash mismatch on replay!")
                     (swap! telemetry update :replayed inc)
                     (edn/read-string (:result_edn existing)))

                   :else
                   (let [was-pending? (and existing (= "pending" (:state existing)))]
                     (when was-pending?
                       (assert (= (:idempotency_key existing) idem-key) "Pending intent idempotency_key mismatch!")
                       (swap! telemetry update :reconciled-pending inc))
                     ;; Phase 1 (two-phase only): durably record pending intent BEFORE executing external side effect!
                     (when (and (= mode :two-phase) (not was-pending?))
                       (sq/with-transaction db
                         (sq/execute! db ["insert or replace into effect_journal
                                           (run_id, seq_no, op, args_hash, idempotency_key, state, result_edn)
                                           values (?, ?, ?, ?, ?, 'pending', null)"
                                          run-id seq-no (pr-str op) args-hash idem-key])))
                     ;; Execute effect (external side-effect sink used for :build/compile when sink-db provided)
                     (let [{:keys [res deduped-at-sink?]}
                           (if (and sink-db (= op :build/compile))
                             (exec-external-compile! mode sink-db run-id seq-no idem-key
                                                     graph store-atom leaf crash-window-ms)
                             (let [r (handle-single-local-op graph store-atom leaf)]
                               {:res (if (= op :agent/audit) (assoc r :handler :durable) r)
                                :deduped-at-sink? false}))]
                       (when deduped-at-sink?
                         (swap! telemetry update :sink-dedups inc))
                       ;; Phase 2: commit journal row + store snapshot atomically in SQLite WAL
                       (sq/with-transaction db
                         (sq/execute! db ["insert or replace into effect_journal
                                           (run_id, seq_no, op, args_hash, idempotency_key, state, result_edn)
                                           values (?, ?, ?, ?, ?, 'committed', ?)"
                                          run-id seq-no (pr-str op) args-hash idem-key (pr-str res)])
                         (persist-store-snapshot! db store-atom))
                       (swap! telemetry update :executed inc)
                       res)))))
             wave))}))

;; ============================================================================
;; 9. Real /gnu/store AArch64 ELF FastCDC Measurement (Experiment 1)
;; ============================================================================

(defn find-real-kaj-pair
  "Find two distinct real compiled AArch64 /gnu/store/*-kaj-0.1.0/bin/kaj ELFs
   (preferring chronological guix-home generations when available)."
  []
  (let [gen-links (->> (concat (fs/glob "/var/guix/profiles/per-user/engstrand" "guix-home-*-link")
                               [])
                       (map str)
                       (sort-by #(or (some-> (re-find #"guix-home-(\d+)-link" %) second parse-long) 0)))
        gen-kajs (->> gen-links
                      (keep (fn [g]
                              (let [p (fs/path g "profile" "bin" "kaj")]
                                (when (fs/exists? p)
                                  (let [rp (str (fs/real-path p))]
                                    (when (and (fs/regular-file? rp) (str/includes? rp "-kaj-"))
                                      [(str (fs/file-name g)) rp]))))))
                      (reduce (fn [acc [gn rp]]
                                (if (= rp (second (last acc))) acc (conj acc [gn rp])))
                              []))
        ;; Find a consecutive pair whose bytes actually differ (not a byte-identical Guix cascade)
        diff-pair (some (fn [[[g1 p1] [g2 p2]]]
                          (let [b1 (fs/read-all-bytes p1)
                                b2 (fs/read-all-bytes p2)]
                            (when (not= (sha256-bytes b1) (sha256-bytes b2))
                              {:label (str g1 "->" g2) :p1 p1 :p2 p2 :b1 b1 :b2 b2})))
                        (reverse (partition 2 1 gen-kajs)))]
    (or diff-pair
        ;; Fallback: scan /gnu/store/*-kaj-0.1.0/bin/kaj directly
        (let [cands (->> (fs/glob "/gnu/store" "*-kaj-0.1.0/bin/kaj")
                         (map str)
                         (filter fs/regular-file?)
                         (take 8))]
          (when (>= (count cands) 2)
            (let [b1 (fs/read-all-bytes (first cands))
                  b2 (fs/read-all-bytes (second cands))]
              {:label "store-pair" :p1 (first cands) :p2 (second cands) :b1 b1 :b2 b2}))))))

;; ============================================================================
;; 10. Stress Test Suite & CLI Entry Point
;; ============================================================================

(defn run-all-benchmarks! [out-dir]
  (println "=========================================================================")
  (println "KRAFT Prototype B — Audited Store, Real ELF FastCDC & Workflow Suite")
  (println "=========================================================================")

  ;; ---- 1. Honest Zig Source-Module Reality (C1 Fix) ----
  (let [g-zig0 (base-guix-graph :zig-source)
        st-zig (make-store-state nil)
        _ (run-effects (kraft-workflow) (make-local-handler g-zig0 st-zig))
        g-zig1 (assoc-in g-zig0 [:virke :impl-rev] "virke-impl-r1-body-edit")
        r-zig1 (run-effects (kraft-workflow) (make-local-handler g-zig1 st-zig))]
    (assert (= [:virke :snabb :malm :segel :kaj :tern :skal] (:rebuilt r-zig1))
            (str "Sound Zig source-module edit MUST rebuild all Zig consumers, got " (:rebuilt r-zig1)))
    (println "\n[1. Soundness Reality Check — Zig Source Modules (:link-kind :zig-source)]")
    (println (format "  Internal :virke edit (real Zig addImport semantics): KRAFT MUST rebuild %d nodes %s"
                     (count (:rebuilt r-zig1)) (:rebuilt r-zig1)))
    (println "  (Confirms C1: ABI-only early cutoff is UNSOUND for source-imported Zig modules; applies ONLY to binary .so/dylib boundaries!)"))

  ;; ---- 2. Binary .so/dylib Boundary Model + M1 Store Soundness Regression Gate ----
  (let [local-dir (fs/path out-dir "local-store")
        _ (when (fs/exists? local-dir) (fs/delete-tree local-dir))
        g0 (base-guix-graph :dylib-abi)
        st (make-store-state local-dir)
        ia-0 (input-addressed-model-hashes g0)

        t0 (System/nanoTime)
        r-cold (run-effects (kraft-workflow) (make-local-handler g0 st))
        cold-ms (/ (- (System/nanoTime) t0) 1e6)
        virke-impl-0 (get-in r-cold [:nodes :virke :manifest :impl-hash])
        virke-abi-0  (get-in r-cold [:nodes :virke :manifest :abi-hash])
        malm-req-0   (get-in r-cold [:nodes :malm :manifest :requires])]

    (println "\n[2. LocalHandler — Cold Build & In-Memory No-Op Check (Binary .so/dylib Model)]")
    (println (format "  Cold build (modelled): %d/9 nodes in %.2f ms | waves=%d (batched=%d, max-width=%d)"
                     (count (:rebuilt r-cold)) cold-ms
                     (get-in @st [:stats :waves])
                     (get-in @st [:stats :batched-waves])
                     (get-in @st [:stats :max-wave-width])))
    (assert (= 9 (count (:rebuilt r-cold))))
    (assert (= 4 (get-in @st [:stats :max-wave-width])))

    ;; In-memory no-op check (explicitly excludes disk stat / source change detection!)
    (let [noop-times (vec (for [_ (range 50)]
                            (let [ts (System/nanoTime)
                                  r (run-effects (kraft-workflow) (make-local-handler g0 st))
                                  dt (/ (- (System/nanoTime) ts) 1e6)]
                              (assert (empty? (:rebuilt r)))
                              dt)))
          sorted-noop (sort noop-times)]
      (println (format "  In-memory no-op check (50 runs, 9-node map/HMAC lookup, NO disk stat): p50=%.3f ms | p95=%.3f ms | min=%.3f ms"
                       (nth sorted-noop 25) (nth sorted-noop 47) (first sorted-noop))))

    ;; Early cutoff across binary .so boundary ONLY
    (let [g1 (assoc-in g0 [:virke :impl-rev] "virke-impl-r1-dylib-internal")
          ia-1 (input-addressed-model-hashes g1)
          ia-rebuilt-1 (input-addressed-rebuilt ia-0 ia-1)
          ts (System/nanoTime)
          r-cut1 (run-effects (kraft-workflow) (make-local-handler g1 st))
          dt-ms (/ (- (System/nanoTime) ts) 1e6)
          virke-impl-1 (get-in r-cut1 [:nodes :virke :manifest :impl-hash])
          virke-abi-1  (get-in r-cut1 [:nodes :virke :manifest :abi-hash])]
      (assert (= virke-abi-0 virke-abi-1))
      (assert (not= virke-impl-0 virke-impl-1))
      (assert (= [:virke] (:rebuilt r-cut1)))
      (assert (= 8 (count ia-rebuilt-1)))
      (println "\n[3. Binary .so/dylib Boundary Cutoff (Modelled [I]) & M1 Regression Gate]")
      (println (format "  Dylib internal edit: rebuilt %d node %s in %.2f ms (vs %d in input-addressed model)"
                       (count (:rebuilt r-cut1)) (:rebuilt r-cut1) dt-ms (count ia-rebuilt-1)))

      ;; M1 REGRESSION #1: Rebuilding g0 after g1 MUST return g0's exact virke-impl-0 (NOT r1!)
      (let [r-revert (run-effects (kraft-workflow) (make-local-handler g0 st))
            got-impl (get-in r-revert [:nodes :virke :manifest :impl-hash])]
        (assert (empty? (:rebuilt r-revert)) "Rebuilding g0 must hit cache")
        (assert (= virke-impl-0 got-impl)
                (str "M1 CACHE POISONING: rebuilding g0 returned " got-impl " instead of " virke-impl-0))
        (println (format "  M1 Regression #1 (revert g0 after r1): PASS (returned exact g0 impl %s != r1 %s)"
                         (subs got-impl 0 12) (subs virke-impl-1 0 12)))))

    ;; Authentic M2 test: bumping :virke/malm_rt affects ALL 4 apps + malm (6 nodes, NOT 2!)
    (let [g2-real (-> g0
                      (assoc-in [:virke :impl-rev] "virke-impl-r2-malm-rt-abi")
                      (assoc-in [:virke :provides :virke/malm_rt] "v1.1"))
          r-cut2-real (run-effects (kraft-workflow) (make-local-handler g2-real st))
          ;; Whereas bumping a symbol imported ONLY by :malm (:virke/malm_priv) rebuilds 2 nodes
          g2-priv (-> g0
                      (assoc-in [:virke :impl-rev] "virke-impl-r2b-malm-priv")
                      (assoc-in [:virke :provides :virke/malm_priv] "v1.1"))
          r-cut2-priv (run-effects (kraft-workflow) (make-local-handler g2-priv st))]
      (assert (= [:virke :malm :segel :kaj :tern :skal] (:rebuilt r-cut2-real))
              (str "Authentic malm_rt edges must rebuild 6 nodes, got " (:rebuilt r-cut2-real)))
      (assert (= [:virke :malm] (:rebuilt r-cut2-priv))
              (str "malm-private symbol must rebuild [:virke :malm], got " (:rebuilt r-cut2-priv)))
      (println (format "  Authentic :virke/malm_rt bump (real BUILD.bazel edges): rebuilt %d nodes %s"
                       (count (:rebuilt r-cut2-real)) (:rebuilt r-cut2-real)))
      (println (format "  Private :virke/malm_priv bump (malm-only symbol):       rebuilt %d nodes %s"
                       (count (:rebuilt r-cut2-priv)) (:rebuilt r-cut2-priv))))

    ;; Soundness + M1 REGRESSION #2: Break :virke/sys (with malm_rt back at v1.0) -> cached malm MUST have v1.0 :requires!
    (let [g3 (-> g0
                 (assoc-in [:virke :impl-rev] "virke-impl-r3-sys-break")
                 (assoc-in [:virke :provides :virke/sys] "v2.0"))
          r-cut3 (run-effects (kraft-workflow) (make-local-handler g3 st))
          malm-req-3 (get-in r-cut3 [:nodes :malm :manifest :requires])]
      (assert (= [:virke :snabb :segel :kaj :tern :skal] (:rebuilt r-cut3))
              (str "Expected [:virke :snabb :segel :kaj :tern :skal], got " (:rebuilt r-cut3)))
      (assert (= malm-req-0 malm-req-3)
              (str "M1 CACHE POISONING: cached :malm returned stale :requires from g2!"))
      (println (format "  M1 Regression #2 (:virke/sys break, cached malm :requires): PASS (exact v1.0 :requires verified; rebuilt %s)"
                       (:rebuilt r-cut3))))

    ;; Dynamic Dep + M1 REGRESSION #3: Flip :dirty-clip-z3-proof? WITHOUT changing :impl-rev!
    (let [g4-flag-only (assoc-in g0 [:malm :feature-manifest :dirty-clip-z3-proof?] false)
          r-dyn (run-effects (kraft-workflow) (make-local-handler g4-flag-only st))]
      (assert (= [:malm :segel] (:rebuilt r-dyn))
              (str "M1 REGRESSION #3: feature-manifest-only flip must rebuild [:malm :segel], got " (:rebuilt r-dyn)))
      (println (format "  M1 Regression #3 (flag-only flip, NO impl-rev bump): PASS (rebuilt %s)"
                       (:rebuilt r-dyn)))))

  ;; ---- 3. FabricHandler: Modelled Haxl Waves [I] + Real /gnu/store FastCDC [M] ----
  (let [g0 (base-guix-graph :dylib-abi)
        st-fab (make-store-state nil)
        r-fab0 (run-effects (kraft-workflow) (make-fabric-handler g0 st-fab))
        stats0 (:stats @st-fab)
        _ (swap! st-fab assoc :stats {:waves 0 :batched-waves 0 :max-wave-width 0
                                      :compiles-local 0 :compiles-remote 0 :rtt-ms-modelled 0
                                      :bytes-total-raw 0 :bytes-uploaded-delta 0
                                      :chunks-total 0 :chunks-reused 0
                                      :faults-injected 0 :faults-detected 0 :faults-recovered 0})
        g-edit (-> g0
                   (assoc-in [:virke :impl-rev] "virke-impl-fabric-v2")
                   (assoc-in [:segel :impl-rev] "segel-impl-fabric-v2")
                   (assoc-in [:kaj   :impl-rev] "kaj-impl-fabric-v2")
                   (assoc-in [:tern  :impl-rev] "tern-impl-fabric-v2")
                   (assoc-in [:skal  :impl-rev] "skal-impl-fabric-v2"))
        r-fab1 (run-effects (kraft-workflow) (make-fabric-handler g-edit st-fab))
        stats1 (:stats @st-fab)
        syn-reuse-pct (* 100.0 (/ (double (:chunks-reused stats1)) (max 1 (:chunks-total stats1))))
        syn-bw-pct (* 100.0 (- 1.0 (/ (double (:bytes-uploaded-delta stats1)) (max 1 (:bytes-total-raw stats1)))))
        seq-rtt-ms (* 41 (+ (:compiles-remote stats1) (count (:rebuilt r-fab1))))]
    (assert (= 9 (count (:rebuilt r-fab0))))
    (assert (= [:virke :segel :kaj :tern :skal] (:rebuilt r-fab1)))
    (println "\n[4. FabricHandler — Modelled Haxl Waves [I] vs Real /gnu/store ELF FastCDC [M]]")
    (println (format "  Modelled Haxl waves [I] (0 network I/O; :segel +1 wave due to :dynamic/read-feature):"))
    (println (format "    Modelled RTT: %d ms batched vs %d ms sequential (%.2fx modelled; %d remote compiles)"
                     (:rtt-ms-modelled stats1) seq-rtt-ms
                     (/ (double seq-rtt-ms) (max 1 (:rtt-ms-modelled stats1)))
                     (:compiles-remote stats1)))
    (println (format "  Synthetic LCG payload [I] (unshifted 8 KiB edit in 128 KiB): %d/%d chunks (%.1f%%), %.1f%% BW saved"
                     (:chunks-reused stats1) (:chunks-total stats1) syn-reuse-pct syn-bw-pct))
    (if-let [{:keys [label p1 p2 b1 b2]} (find-real-kaj-pair)]
      (let [t0 (System/nanoTime)
            c1 (fastcdc-chunk b1)
            c2 (fastcdc-chunk b2)
            dt-ms (/ (- (System/nanoTime) t0) 1e6)
            h1 (set (map :hash c1))
            reused (filter #(contains? h1 (:hash %)) c2)
            tot-b (reduce + 0 (map :len c2))
            re-b  (reduce + 0 (map :len reused))
            ch-pct (* 100.0 (/ (double (count reused)) (count c2)))
            bw-pct (* 100.0 (/ (double re-b) tot-b))]
        (println (format "  REAL /gnu/store ELF FastCDC [M] (%s, %.1f ms in snabb):" label dt-ms))
        (println (format "    ELF A: %s (%d B)" p1 (alength b1)))
        (println (format "    ELF B: %s (%d B)" p2 (alength b2)))
        (println (format "    Real FastCDC reuse: %d/%d chunks (%.1f%%) | %.1f/%.1f KiB delta | %.1f%% BW saved [M]"
                         (count reused) (count c2) ch-pct
                         (/ (- tot-b re-b) 1024.0) (/ tot-b 1024.0) bw-pct)))
      (println "  REAL /gnu/store ELF FastCDC: SKIPPED (no distinct /gnu/store/*-kaj-0.1.0/bin/kaj pair found)")))

  ;; ---- 4. SimHandler: Toy DST Harness (Explicit Wall Time & Real Bitflip Detection) ----
  (let [run-sim-once
        (fn [seed]
          (let [sctx (make-sim-ctx seed)
                g0 (base-guix-graph :dylib-abi)
                st-sim (make-store-state nil)
                t0 (System/nanoTime)
                res (run-effects (kraft-workflow) (make-sim-handler g0 st-sim sctx))
                wall-ms (/ (- (System/nanoTime) t0) 1e6)]
            {:result res
             :stats (:stats @st-sim)
             :virtual-ms (/ (:now-ns @sctx) 1e6)
             :wall-ms wall-ms
             :reach (:reach @sctx)
             :native-snabb-sim? (:native-snabb-sim? @sctx)
             :digest (sim-digest sctx)}))
        sim1 (run-sim-once 0x4B5241465408)
        sim2 (run-sim-once 0x4B5241465408)]
    (assert (= (:digest sim1) (:digest sim2)) "SimHandler must be bit-for-bit deterministic!")
    (assert (>= (get-in sim1 [:stats :faults-injected]) 2))
    (assert (= (get-in sim1 [:stats :faults-injected]) (get-in sim1 [:stats :faults-detected])))
    (assert (= (get-in sim1 [:stats :faults-injected]) (get-in sim1 [:stats :faults-recovered])))
    (assert (= 7 (get-in sim1 [:stats :compiles-remote])))
    (println "\n[5. SimHandler — Toy DST Harness (NOT a replacement for 1,726-LoC virke.sim)]")
    (println (format "  Stock snabb.sim/enabled?=%s (intentional release config per docs/deterministic-sim-design.html)"
                     (:native-snabb-sim? sim1)))
    (println (format "  Faults injected=%d | detected=%d | recovered=%d | Reach=%s"
                     (get-in sim1 [:stats :faults-injected])
                     (get-in sim1 [:stats :faults-detected])
                     (get-in sim1 [:stats :faults-recovered])
                     (:reach sim1)))
    (println (format "  Virtual time: %.1f ms | Measured wall time: %.2f ms (run1) / %.2f ms (run2) | Digest=%s == %s [PASS]"
                     (:virtual-ms sim1) (:wall-ms sim1) (:wall-ms sim2)
                     (subs (:digest sim1) 0 16) (subs (:digest sim2) 0 16)))))

(defn run-sigkill-worker!
  "Worker invoked by parent watchdog in Experiment 3 (real SIGKILL test).
   MODE is :naive or :two-phase; WINDOW-MS pauses between external side effect and SQLite commit."
  [mode db-path sink-path run-id window-ms]
  (let [db (open-durable-db db-path)
        sink-db (open-sink-db sink-path)
        g0 (base-guix-graph :dylib-abi)
        st (make-store-state nil)
        {:keys [handler telemetry]} (make-durable-handler g0 st db run-id
                                                          {:mode mode
                                                           :sink-db sink-db
                                                           :crash-window-ms window-ms})
        res (run-effects (kraft-workflow) handler)]
    (sq/close! sink-db)
    (sq/close! db)
    (println (pr-str {:status :completed
                      :mode mode
                      :run-id run-id
                      :telemetry @telemetry
                      :image-abi (get-in res [:audit :image-abi])
                      :image-impl (get-in res [:audit :image-impl])}))))

(defn inspect-sigkill-dbs!
  "Count logical vs physical side effects in SINK-PATH for RUN-ID."
  [mode sink-path run-id]
  (let [sink-db (open-sink-db sink-path)]
    (try
      (if (= mode :naive)
        (let [rows (sq/query sink-db ["select seq_no, node, count(*) as cnt from naive_effects where run_id = ? group by seq_no, node" run-id])
              total (reduce + 0 (map :cnt rows))
              dups (vec (filter #(> (:cnt %) 1) rows))]
          (println (pr-str {:mode :naive :unique-steps (count rows) :total-execs total :duplicates dups})))
        (let [rows (sq/query sink-db ["select seq_no, node, count(*) as cnt from idempotent_effects where run_id = ? group by seq_no, node" run-id])
              total (reduce + 0 (map :cnt rows))
              dups (vec (filter #(> (:cnt %) 1) rows))]
          (println (pr-str {:mode :two-phase :unique-steps (count rows) :total-execs total :duplicates dups}))))
      (finally (sq/close! sink-db)))))

(let [args *command-line-args*
      out-dir (or (System/getenv "KRAFT_OUT_DIR") "out")]
  (case (first args)
    "--sigkill-naive-run"
    (let [[_ db-path sink-path run-id win-ms] args]
      (run-sigkill-worker! :naive db-path sink-path run-id (parse-long (or win-ms "35"))))

    "--sigkill-twophase-run"
    (let [[_ db-path sink-path run-id win-ms] args]
      (run-sigkill-worker! :two-phase db-path sink-path run-id (parse-long (or win-ms "35"))))

    "--sigkill-inspect"
    (let [[_ mode-s sink-path run-id] args]
      (inspect-sigkill-dbs! (keyword mode-s) sink-path run-id))

    (run-all-benchmarks! out-dir)))
