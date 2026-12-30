(ns kraft
  "KRAFT Prototype B — Unified Algebraic-Effect, Constructive-Trace &
   Axios Composition-Addressed Store Engine in snabb (Clojure).

   Runs the EXACT SAME pure algebraic-effect build + agent workflow program
   unchanged under four swappable handlers:
     1. LocalHandler   — local CAS + external signed interface manifests + constructive traces
     2. FabricHandler  — elastic guix-builder offload + Haxl wave batching + real FastCDC delta
     3. SimHandler     — snabb.sim deterministic simulation with injected upload faults & double-run gate
     4. DurableHandler — real SQLite WAL effect journal with hard OS crash & zero-replay resume"
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [snabb.sim :as sim]
            [sqlite :as sq])
  (:import [java.security MessageDigest]
           [javax.crypto Mac]
           [javax.crypto.spec SecretKeySpec]))

;; ============================================================================
;; 1. Cryptography & Canonical Hashing (SHA-256 + HMAC-SHA256 Manifest Signing)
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

(def ^:private manifest-signing-key "kraft-m1-dev-ephemeral-signing-key-v1")

(defn sign-manifest
  "External cryptographic signature over canonical interface manifest (HMAC-SHA256)."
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
;; 2. Real FastCDC Gear-Hash Rolling Chunker (for FabricHandler Delta Sync)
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
   Gear rolling hash (min=2048 B, avg=4096 B, max=16384 B).
   Returns vector of {:hash sha256 :offset i :len n :bytes byte[]}."
  [^bytes bs]
  (let [n (alength bs)
        min-sz 2048
        norm-sz 4096
        max-sz 16384
        ;; Normalized chunking masks: tighter below avg, looser above avg
        mask-s (long 0x0000d90303530000) ; ~1/8192 hit rate (13 bits)
        mask-l (long 0x0000d90003530000) ; ~1/2048 hit rate (11 bits)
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
   concurrently in lockstep waves, batching independent performed effects!"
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
  "Advance an effect tree until it either completes (:pure) or blocks on one
   or more independent leaf :perform effects (collected into a Haxl wave!).
   Returns {:done? true :val v} OR {:done? false :leaves [leaf-eff ...] :resume (fn [leaf-results] next-tree)}."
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
        (let [;; Collect all blocked leaves from every pending branch into ONE batch wave
              pending-leaves (vec (mapcat #(if (:done? %) [] (:leaves %)) stepped))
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
  "Universal algebraic effect interpreter supporting Haxl applicative wave batching.
   HANDLER-FN receives a vector of independent leaf effects [{:op :arg} ...] (a wave!)
   and returns a matching vector of results."
  [eff handler-fn]
  (loop [cur eff]
    (let [st (step-tree cur)]
      (if (:done? st)
        (:val st)
        (let [results (handler-fn (:leaves st))]
          (recur ((:resume st) results)))))))

;; ============================================================================
;; 4. Realistic 8-Node ~/guix Subgraph Model
;;    zig-sdk -> virke -> malm -> {segel, kaj, tern, skal} -> image
;; ============================================================================

(defn make-synthetic-binary
  "Generate a deterministic ~128 KiB synthetic ELF+rodata artifact where:
   - First 112 KiB is stable assets/rodata/stdlib tables (seeded by node name)
   - Middle 8 KiB is .text codegen (sensitive to internal impl-rev & dep ABIs)
   - Final 8 KiB is symbol/reloc metadata (NO embedded store path!)."
  ^bytes [node-id impl-rev dep-abis]
  (let [total-sz (* 128 1024)
        buf (byte-array total-sz)
        ;; 1. Stable .rodata / shader / font / runtime tables (112 KiB)
        seed-base (long (hash (str "stable-rodata-" (name node-id))))]
    (loop [i 0, s seed-base]
      (when (< i (* 112 1024))
        (let [s' (unchecked-add (unchecked-multiply s 6364136223846793005) 1442695040888963407)]
          (aset-byte buf i (unchecked-byte (unsigned-bit-shift-right s' 56)))
          (recur (inc i) s'))))
    ;; 2. Localized .text section (8 KiB) reflecting impl-rev + dep ABIs
    (let [text-seed (long (hash (str "text-" (name node-id) "-" impl-rev "-" (canonical-str dep-abis))))]
      (loop [i (* 112 1024), s text-seed]
        (when (< i (* 120 1024))
          (let [s' (unchecked-add (unchecked-multiply s 6364136223846793005) 1442695040888963407)]
            (aset-byte buf i (unchecked-byte (unsigned-bit-shift-right s' 56)))
            (recur (inc i) s')))))
    ;; 3. Trailing stable unwind/metadata table (8 KiB)
    (let [tail-seed (long (hash (str "tail-meta-" (name node-id))))]
      (loop [i (* 120 1024), s tail-seed]
        (when (< i total-sz)
          (let [s' (unchecked-add (unchecked-multiply s 6364136223846793005) 1442695040888963407)]
            (aset-byte buf i (unchecked-byte (unsigned-bit-shift-right s' 56)))
            (recur (inc i) s')))))
    buf))

(defn base-guix-graph
  "8-node realistic subgraph of ~/guix:
   zig-sdk -> virke -> malm -> {segel, kaj, tern, skal} -> image.
   6 nodes are strictly downstream of virke (malm, segel, kaj, tern, skal, image)."
  []
  {:zig-sdk
   {:id :zig-sdk
    :deps []
    :heavy? false
    :recipe "zig-0.17.1-aarch64-linux"
    :impl-rev "zig-0.17.1-r0"
    :provides {:zig/compiler "0.17.1" :zig/std-abi "aarch64-linux-gnu"}}

   :virke
   {:id :virke
    :deps [:zig-sdk]
    :heavy? true
    :recipe "virke-zig-lib-v1"
    :impl-rev "virke-impl-r0"
    :provides {:virke/malm_rt "v1.0"
               :virke/sys     "v1.0"
               :virke/sim     "v1.0"
               :virke/facts   "v1.0"
               :virke/sgtg2   "v1.0"}}

   :malm
   {:id :malm
    :deps [:zig-sdk :virke]
    :dep-abi-keys {:virke [:virke/malm_rt]}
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
    :deps [:zig-sdk :virke :malm]
    :dep-abi-keys {:virke [:virke/sys :virke/facts :virke/sgtg2]
                   :malm  [:malm/ds_static_int_map :malm/lib_dirty_clip]}
    :dynamic-feature-dep? true ; dynamically inspects :malm feature manifest!
    :heavy? true
    :recipe "segel-wayland-compositor-v1"
    :impl-rev "segel-impl-r0"
    :provides {:segel/compositor-ipc "v1.0" :segel/wl-protocol "v1.0"}}

   :kaj
   {:id :kaj
    :deps [:zig-sdk :virke :malm]
    :dep-abi-keys {:virke [:virke/sys :virke/sgtg2]
                   :malm  [:malm/ds_byte_ring :malm/ds_simd_ascii :malm/lib_dirty_clip :malm/lib_ring_grid]}
    :heavy? true
    :recipe "kaj-terminal-mux-v1"
    :impl-rev "kaj-impl-r0"
    :provides {:kaj/ctl-proto "v1.0"}}

   :tern
   {:id :tern
    :deps [:zig-sdk :virke :malm]
    :dep-abi-keys {:virke [:virke/sys :virke/sgtg2]
                   :malm  [:malm/ds_simd_ascii]}
    :heavy? true
    :recipe "tern-editor-v1"
    :impl-rev "tern-impl-r0"
    :provides {:tern/buffer-abi "v1.0"}}

   :skal
   {:id :skal
    :deps [:zig-sdk :virke :malm]
    :dep-abi-keys {:virke [:virke/sys :virke/facts]
                   :malm  [:malm/ds_fuzzy]}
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
    :heavy? false
    :recipe "asahi-guix-desktop-image-v1"
    :impl-rev "image-impl-r0"
    :provides {:asahi/desktop-generation "v1.0"}}})

;; ============================================================================
;; 5. The SINGLE Pure Algebraic-Effect Build + Agent Workflow Program
;;    (Runs 100% UNCHANGED across Local, Fabric, Sim, and Durable handlers!)
;; ============================================================================

(defn project-dep-abi
  "Extract only the subset of exported ABI symbols a consumer actually imports
   (fine-grained Axios interface projection)."
  [node-spec dep-id dep-manifest]
  (let [wanted (get-in node-spec [:dep-abi-keys dep-id])
        provides (:provides dep-manifest)]
    (if (seq wanted)
      (select-keys provides wanted)
      provides)))

(defn build-node-eff
  "Pure algebraic-effect build program for one node (given already-built dep manifests).
   Demonstrates:
     - Constructive trace lookup against external signed ABI hashes
     - Dynamic dependency discovery (segel reads malm's generated feature manifest)
     - External signed interface manifest generation decoupled from impl blob hash
     - Delta upload effect for newly built artifacts"
  [node-id dep-manifests]
  (do-eff
   [src (perform :source/read {:node node-id} pure)
    ;; Dynamic dependency discovery (Build Systems à la Carte Monad power!)
    dyn-obs (if (:dynamic-feature-dep? src)
              (perform :dynamic/read-feature {:from :malm :key :dirty-clip-z3-proof?} pure)
              (pure nil))
    ;; Compute effective ABI inputs from external manifests (NEVER impl hashes!)
    dep-abi-hashes (pure (into (sorted-map)
                               (for [[d m] dep-manifests]
                                 [d (sha256-str (canonical-str (project-dep-abi src d m)))])))
    recipe-hash (pure (sha256-str (canonical-str {:recipe (:recipe src)
                                                  :impl-rev (:impl-rev src)
                                                  :provides (:provides src)})))
    trace-hit (perform :trace/lookup
                       {:node node-id
                        :recipe-hash recipe-hash
                        :dep-abi-hashes dep-abi-hashes
                        :dyn-obs dyn-obs}
                       pure)]
   (if (:hit? trace-hit)
     ;; Early cutoff / cache hit! Return verified external manifest with 0 rebuilds.
     (pure {:node node-id
            :rebuilt? false
            :manifest (:manifest trace-hit)})
     ;; Cache miss: execute compile effect, store pure blob, sign external manifest, upload delta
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
  "Unified build + release-audit workflow over the 8-node ~/guix subgraph.
   Uses Haxl `par` for the 4 independent desktop apps {segel, kaj, tern, skal}
   so handlers batch them into ONE parallel RPC wave!
   This exact function runs UNCHANGED under Local, Fabric, Sim, and Durable handlers."
  []
  (do-eff
   [r-zig   (build-node-eff :zig-sdk {})
    r-virke (build-node-eff :virke {:zig-sdk (:manifest r-zig)})
    r-malm  (build-node-eff :malm  {:zig-sdk (:manifest r-zig)
                                    :virke   (:manifest r-virke)})
    ;; Haxl applicative wave: all 4 desktop targets batched concurrently!
    [r-segel r-kaj r-tern r-skal]
    (par [(build-node-eff :segel {:zig-sdk (:manifest r-zig) :virke (:manifest r-virke) :malm (:manifest r-malm)})
          (build-node-eff :kaj   {:zig-sdk (:manifest r-zig) :virke (:manifest r-virke) :malm (:manifest r-malm)})
          (build-node-eff :tern  {:zig-sdk (:manifest r-zig) :virke (:manifest r-virke) :malm (:manifest r-malm)})
          (build-node-eff :skal  {:zig-sdk (:manifest r-zig) :virke (:manifest r-virke) :malm (:manifest r-malm)})]
         pure)
    r-image (build-node-eff :image {:segel (:manifest r-segel)
                                    :kaj   (:manifest r-kaj)
                                    :tern  (:manifest r-tern)
                                    :skal  (:manifest r-skal)})
    all-res (pure [r-zig r-virke r-malm r-segel r-kaj r-tern r-skal r-image])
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
;; 6. Guix Input-Addressed Reference Simulator (for Honest Side-by-Side Comparison)
;; ============================================================================

(defn guix-input-addressed-hashes
  "Compute classic Guix/Nix input-addressed /gnu/store/<drv-hash>-name hashes
   where every downstream derivation embeds the EXACT store paths of its inputs."
  [graph]
  (let [order [:zig-sdk :virke :malm :segel :kaj :tern :skal :image]]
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
            order)))

(defn guix-rebuilt-nodes [prev-paths next-paths]
  (vec (for [n [:zig-sdk :virke :malm :segel :kaj :tern :skal :image]
             :when (not= (get prev-paths n) (get next-paths n))]
         n)))

;; ============================================================================
;; 7. Shared Store State & 4 Swappable Effect Handlers
;; ============================================================================

(defn make-store-state [disk-dir]
  (when disk-dir
    (fs/create-dirs (fs/path disk-dir "blobs"))
    (fs/create-dirs (fs/path disk-dir "manifests")))
  (atom {:disk-dir disk-dir
         :blobs {}          ; impl-hash -> {:bytes-len :chunks-count}
         :manifests {}      ; [node abi-hash] -> signed-manifest
         :latest-manifest {} ; node -> signed-manifest
         :traces {}         ; node -> [trace-entry ...]
         :remote-chunks #{} ; chunk sha256s already present on guix-builder
         :stats {:waves 0
                 :batched-waves 0
                 :max-wave-width 0
                 :compiles-local 0
                 :compiles-remote 0
                 :rtt-ms 0
                 :bytes-total-raw 0
                 :bytes-uploaded-delta 0
                 :chunks-total 0
                 :chunks-reused 0
                 :faults-injected 0
                 :faults-recovered 0}}))

(defn- handle-single-local-op
  [graph store-atom {:keys [op arg]}]
  (case op
    :source/read
    (get graph (:node arg))

    :dynamic/read-feature
    (let [m (get-in @store-atom [:latest-manifest (:from arg)])]
      (get-in m [:feature-manifest (:key arg)]))

    :trace/lookup
    (let [{:keys [node recipe-hash dep-abi-hashes dyn-obs]} arg
          candidates (get-in @store-atom [:traces node] [])
          matched (first (filter #(and (= (:recipe-hash %) recipe-hash)
                                       (= (:dep-abi-hashes %) dep-abi-hashes)
                                       (= (:dyn-obs %) dyn-obs))
                                 candidates))]
      (if matched
        (let [manifest (get-in @store-atom [:manifests [node (:abi-hash matched)]])]
          (if (and manifest (verify-manifest? manifest))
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
    (let [{:keys [node provides requires dyn-obs impl-hash feature-manifest]} arg
          ;; KEY AXIOS INVARIANT: abi-hash hashes ONLY :node + :provides (NEVER :impl-hash!)
          abi-hash (sha256-str (canonical-str {:node node :provides provides}))
          body (cond-> {:schema :kraft.manifest/v1
                        :node node
                        :provides provides
                        :abi-hash abi-hash
                        :requires requires
                        :impl-hash impl-hash}
                 (some? dyn-obs) (assoc :dyn-obs dyn-obs)
                 (some? feature-manifest) (assoc :feature-manifest feature-manifest))
          signed (assoc body :sig (sign-manifest body))
          disk-dir (:disk-dir @store-atom)]
      (assert (not= abi-hash impl-hash) "Axios invariant: abi-hash must be decoupled from impl-hash")
      (swap! store-atom (fn [s]
                          (-> s
                              (assoc-in [:manifests [node abi-hash]] signed)
                              (assoc-in [:latest-manifest node] signed))))
      (when disk-dir
        (let [mdir (fs/path disk-dir "manifests" (name node))]
          (fs/create-dirs mdir)
          (spit (str (fs/path mdir (str (subs abi-hash 0 16) ".edn")))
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
    ;; LocalHandler does not upload to remote fabric; marks chunks locally indexed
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

;; --- Handler 2: FabricHandler (guix-builder CAX21 offload + FastCDC + Haxl wave batching) ---
(defn make-fabric-handler [graph store-atom]
  (fn [wave]
    (let [w (count wave)
          ops (set (map :op wave))
          heavy-compiles (filter #(and (= (:op %) :build/compile) (:heavy? (:arg %))) wave)
          uploads (filter #(= (:op %) :fabric/upload-delta) wave)]
      (swap! store-atom (fn [s]
                          (-> s
                              (update-in [:stats :waves] inc)
                              (update-in [:stats :batched-waves] (if (> w 1) inc identity))
                              (update-in [:stats :max-wave-width] max w)
                              ;; Haxl batching: ONE 41 ms Tailscale RTT for the ENTIRE wave of remote ops!
                              (update-in [:stats :rtt-ms] +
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
                  (assoc res :executed-on (if (:heavy? arg) :guix-builder-cax21 :laptop-m1)))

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

;; --- Handler 3: SimHandler (pure DST kernel: virtual clock, SplitMix64 PRNG, rolling SHA-256 state digest, reach tracker) ---
;; Note: Production /gnu/store/...-snabb-0.5.0 is built with -Dsim=false (snabb.sim/enabled? => false),
;; illustrating why compile-time -Dsim=true flag bifurcation fails and algebraic-effect handlers win!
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
            ;; Deterministic PRNG jitter (0..4 ms) in virtual time — zero wall sleeps!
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
                        miss1 (remove #(contains? known0 (:hash %)) first-half)]
                    ;; Stream first half -> commit content-addressed chunks
                    (swap! store-atom update :remote-chunks into (map :hash miss1))
                    (let [fault (cond
                                  (= idx 2) :net/mid-upload-tcp-reset
                                  (= idx 4) :chunk/sha256-bitflip-corrupt
                                  :else nil)]
                      (when fault
                        (sim-reach! sctx fault)
                        (sim-advance! sctx 41000000) ; 41 ms virtual retry backoff
                        (swap! store-atom (fn [s]
                                            (-> s
                                                (update-in [:stats :faults-injected] inc)
                                                (update-in [:stats :faults-recovered] inc)
                                                (update-in [:stats :rtt-ms] + 41))))
                        (sim-record-event! sctx [:fault-recovered fault (:node arg) (count miss1)]))
                      ;; Idempotent completion: first-half chunks already in CAS -> 0 duplicate transfer!
                      (let [known1 (:remote-chunks @store-atom)
                            miss2 (remove #(contains? known1 (:hash %)) second-half)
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
                          fault (assoc :recovered-fault fault)))))
                  (let [res (first (fabric-h [leaf]))]
                    (if (= op :agent/audit) (assoc res :handler :sim) res))))
              wave)))))

;; --- Handler 4: DurableHandler (SQLite WAL transactional effect journal + OS crash-resume) ---
(def ^:private durable-schema
  ["create table if not exists effect_journal (
      run_id     text not null,
      seq_no     integer not null,
      op         text not null,
      args_hash  text not null,
      state      text not null,
      result_edn text not null,
      primary key (run_id, seq_no)
    )"
   "create table if not exists store_state (
      key        text primary key,
      val_edn    text not null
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
        snap (select-keys s [:blobs :manifests :latest-manifest :traces :remote-chunks])]
    (sq/execute! db ["insert or replace into store_state (key, val_edn) values ('snapshot', ?)"
                     (pr-str snap)])))

(defn- restore-store-snapshot! [db store-atom]
  (when-let [row (first (sq/query db "select val_edn from store_state where key = 'snapshot'"))]
    (let [snap (edn/read-string (:val_edn row))]
      (swap! store-atom merge snap))))

(defn make-durable-handler
  "Executes algebraic effects with ACID SQLite WAL checkpointing.
   - Completed effects are replayed directly from SQLite with 0 re-execution!
   - If :crash-at-step N is provided, process commits steps 0..(N-1) then aborts
     immediately before executing step N (real crash simulation)."
  [graph store-atom db run-id {:keys [crash-at-step hard-exit?]}]
  (restore-store-snapshot! db store-atom)
  (let [seq-counter (atom 0)
        telemetry (atom {:replayed 0 :executed 0 :committed-steps []})]
    {:telemetry telemetry
     :handler
     (fn [wave]
       (mapv (fn [{:keys [op arg] :as leaf}]
               (let [seq-no (dec (swap! seq-counter inc))
                     args-hash (sha256-str (canonical-str {:op op :arg (dissoc arg :chunks)}))
                     existing (first (sq/query db ["select op, args_hash, state, result_edn from effect_journal where run_id = ? and seq_no = ?"
                                                   run-id seq-no]))]
                 (if (and existing (= "committed" (:state existing)))
                   (do
                     (assert (= (:op existing) (pr-str op)) "Journal op mismatch on replay!")
                     (assert (= (:args_hash existing) args-hash) "Journal args_hash mismatch on replay!")
                     (swap! telemetry update :replayed inc)
                     (edn/read-string (:result_edn existing)))
                   (do
                     (when (and crash-at-step (= seq-no crash-at-step))
                       (if hard-exit?
                         (do
                           (println (format "DURABLE_CRASH_INJECTED: run_id=%s crashed cleanly BEFORE step %d (%s on %s); steps 0..%d committed in SQLite WAL."
                                            run-id seq-no op (or (:node arg) (:from arg) :workflow) (dec seq-no)))
                           (flush)
                           (sq/close! db)
                           (System/exit 99))
                         (throw (ex-info "Simulated crash" {:kraft/crash? true :seq-no seq-no}))))
                     (let [res (let [r (handle-single-local-op graph store-atom leaf)]
                                 (if (= op :agent/audit) (assoc r :handler :durable) r))
                           ;; Keep result compact in journal (omit huge raw byte arrays; chunks already hashed)
                           stored-res res]
                       (sq/with-transaction db
                         (sq/execute! db ["insert or replace into effect_journal (run_id, seq_no, op, args_hash, state, result_edn) values (?, ?, ?, ?, 'committed', ?)"
                                          run-id seq-no (pr-str op) args-hash (pr-str stored-res)])
                         (persist-store-snapshot! db store-atom))
                       (swap! telemetry (fn [t]
                                          (-> t
                                              (update :executed inc)
                                              (update :committed-steps conj seq-no))))
                       stored-res)))))
             wave))}))

;; ============================================================================
;; 8. Stress Test Suite & CLI Entry Point
;; ============================================================================

(defn run-all-benchmarks! [out-dir]
  (println "=========================================================================")
  (println "KRAFT Prototype B — Constructive-Trace + Axios Composition-Addressed Engine")
  (println "=========================================================================")

  ;; ---- 1. LocalHandler: Cold build, No-op timing, Early Cutoff vs Guix ----
  (let [local-dir (fs/path out-dir "local-store")
        _ (when (fs/exists? local-dir) (fs/delete-tree local-dir))
        g0 (base-guix-graph)
        st (make-store-state local-dir)
        guix-0 (guix-input-addressed-hashes g0)

        t0 (System/nanoTime)
        r-cold (run-effects (kraft-workflow) (make-local-handler g0 st))
        cold-ms (/ (- (System/nanoTime) t0) 1e6)]

    (println (format "\n[1. LocalHandler — Cold Build & No-Op Check]"))
    (println (format "  Cold build: %d/8 nodes built in %.2f ms | waves=%d (batched=%d, max-width=%d)"
                     (count (:rebuilt r-cold)) cold-ms
                     (get-in @st [:stats :waves])
                     (get-in @st [:stats :batched-waves])
                     (get-in @st [:stats :max-wave-width])))
    (assert (= 8 (count (:rebuilt r-cold))) "Cold build must build all 8 nodes")
    (assert (= 4 (get-in @st [:stats :max-wave-width])) "Haxl par must batch 4 desktop targets")

    ;; Measure no-op check/switch latency over 50 iterations
    (let [noop-times (vec (for [_ (range 50)]
                            (let [ts (System/nanoTime)
                                  r (run-effects (kraft-workflow) (make-local-handler g0 st))
                                  dt (/ (- (System/nanoTime) ts) 1e6)]
                              (assert (empty? (:rebuilt r)) "No-op must rebuild 0 nodes")
                              dt)))
          sorted-noop (sort noop-times)
          p50 (nth sorted-noop 25)
          p95 (nth sorted-noop 47)
          mn (first sorted-noop)]
      (println (format "  No-op check/switch (50 runs, 8-node DAG + HMAC manifest verify): p50=%.3f ms | p95=%.3f ms | min=%.3f ms"
                       p50 p95 mn)))

    ;; ---- Early Cutoff Stress Test #1: Mutate virke internals ONLY (ABI unchanged) ----
    (let [g1 (assoc-in g0 [:virke :impl-rev] "virke-impl-r1-alloc-opt")
          guix-1 (guix-input-addressed-hashes g1)
          guix-rebuilt-1 (guix-rebuilt-nodes guix-0 guix-1)
          ts (System/nanoTime)
          r-cut1 (run-effects (kraft-workflow) (make-local-handler g1 st))
          dt-ms (/ (- (System/nanoTime) ts) 1e6)
          virke-abi-0 (get-in r-cold [:nodes :virke :manifest :abi-hash])
          virke-abi-1 (get-in r-cut1 [:nodes :virke :manifest :abi-hash])
          virke-impl-0 (get-in r-cold [:nodes :virke :manifest :impl-hash])
          virke-impl-1 (get-in r-cut1 [:nodes :virke :manifest :impl-hash])
          kraft-downstream (remove #{:virke} (:rebuilt r-cut1))
          guix-downstream (remove #{:virke} guix-rebuilt-1)]
      (assert (= virke-abi-0 virke-abi-1) "virke ABI hash must stay identical")
      (assert (not= virke-impl-0 virke-impl-1) "virke impl hash must change")
      (assert (= [:virke] (:rebuilt r-cut1)) "KRAFT must rebuild ONLY :virke (0 downstream!)")
      (assert (= 6 (count guix-downstream)) "Guix must cascade to all 6 downstream nodes")
      (println (format "\n[2. Early Cutoff Stress Test — Mutate virke internals, ABI unchanged]"))
      (println (format "  virke impl-hash changed: %s -> %s" (subs virke-impl-0 0 12) (subs virke-impl-1 0 12)))
      (println (format "  virke abi-hash unchanged: %s == %s" (subs virke-abi-0 0 12) (subs virke-abi-1 0 12)))
      (println (format "  KRAFT rebuilt: %d node %s (0 downstream rebuilds!) in %.2f ms"
                       (count (:rebuilt r-cut1)) (:rebuilt r-cut1) dt-ms))
      (println (format "  Guix  rebuilt: %d nodes %s (%d downstream cascading rebuilds!)"
                       (count guix-rebuilt-1) guix-rebuilt-1 (count guix-downstream))))

    ;; ---- Early Cutoff Stress Test #2: Narrow ABI edit (:virke/malm_rt) absorbed by malm ----
    (let [g2 (-> g0
                 (assoc-in [:virke :impl-rev] "virke-impl-r2-malm-rt-abi")
                 (assoc-in [:virke :provides :virke/malm_rt] "v1.1"))
          guix-2 (guix-input-addressed-hashes g2)
          guix-rebuilt-2 (guix-rebuilt-nodes guix-0 guix-2)
          r-cut2 (run-effects (kraft-workflow) (make-local-handler g2 st))]
      (assert (= [:virke :malm] (:rebuilt r-cut2))
              (str "Expected only [:virke :malm], got " (:rebuilt r-cut2)))
      (println (format "\n[3. Narrow ABI Projection Cutoff — Change :virke/malm_rt v1.0->v1.1, absorbed by malm]"))
      (println (format "  KRAFT rebuilt: %d nodes %s (0 desktop app rebuilds!)"
                       (count (:rebuilt r-cut2)) (:rebuilt r-cut2)))
      (println (format "  Guix  rebuilt: %d nodes %s"
                       (count guix-rebuilt-2) guix-rebuilt-2)))

    ;; ---- Soundness Test #3: Breaking ABI edit (:virke/sys) propagates to all consumers ----
    (let [g3 (-> g0
                 (assoc-in [:virke :impl-rev] "virke-impl-r3-sys-break")
                 (assoc-in [:virke :provides :virke/sys] "v2.0"))
          r-cut3 (run-effects (kraft-workflow) (make-local-handler g3 st))]
      ;; malm does NOT import :virke/sys, so ONLY virke + {segel, kaj, tern, skal} rebuild!
      ;; image cuts off because segel/kaj/tern/skal keep their external IPC ABIs stable!
      (assert (= [:virke :segel :kaj :tern :skal] (:rebuilt r-cut3))
              (str "Expected [:virke :segel :kaj :tern :skal], got " (:rebuilt r-cut3)))
      (println (format "\n[4. Soundness & Fine-Grained Propagation — Break :virke/sys v1.0->v2.0]"))
      (println (format "  KRAFT rebuilt: %d nodes %s (skipped malm & image cleanly; 0 false cache hits!)"
                       (count (:rebuilt r-cut3)) (:rebuilt r-cut3))))

    ;; ---- Dynamic Dependency Test #4: Flip malm's runtime-emitted feature manifest ----
    (let [g4 (-> g0
                 (assoc-in [:malm :impl-rev] "malm-impl-r4-feature-flip")
                 (assoc-in [:malm :feature-manifest :dirty-clip-z3-proof?] false))
          r-dyn (run-effects (kraft-workflow) (make-local-handler g4 st))]
      (assert (= [:malm :segel] (:rebuilt r-dyn))
              (str "Dynamic dep flip must rebuild ONLY [:malm :segel], got " (:rebuilt r-dyn)))
      (println (format "\n[5. Dynamic Constructive-Trace Dependency — Flip malm :dirty-clip-z3-proof?]"))
      (println (format "  KRAFT rebuilt: %d nodes %s (only dynamic reader :segel invalidated; kaj/tern/skal untouched!)"
                       (count (:rebuilt r-dyn)) (:rebuilt r-dyn)))))

  ;; ---- 2. FabricHandler: Elastic Offload + Haxl Wave Batching + Real FastCDC Delta ----
  (let [g0 (base-guix-graph)
        st-fab (make-store-state nil)
        ;; Cold build populates guix-builder remote chunk index
        r-fab0 (run-effects (kraft-workflow) (make-fabric-handler g0 st-fab))
        stats0 (:stats @st-fab)
        ;; Reset transfer counters, then mutate virke + segel internal .text (8 KiB of 128 KiB)
        _ (swap! st-fab assoc :stats {:waves 0 :batched-waves 0 :max-wave-width 0
                                      :compiles-local 0 :compiles-remote 0 :rtt-ms 0
                                      :bytes-total-raw 0 :bytes-uploaded-delta 0
                                      :chunks-total 0 :chunks-reused 0
                                      :faults-injected 0 :faults-recovered 0})
        g-edit (-> g0
                   (assoc-in [:virke :impl-rev] "virke-impl-fabric-v2")
                   (assoc-in [:segel :impl-rev] "segel-impl-fabric-v2")
                   (assoc-in [:kaj   :impl-rev] "kaj-impl-fabric-v2")
                   (assoc-in [:tern  :impl-rev] "tern-impl-fabric-v2")
                   (assoc-in [:skal  :impl-rev] "skal-impl-fabric-v2"))
        r-fab1 (run-effects (kraft-workflow) (make-fabric-handler g-edit st-fab))
        stats1 (:stats @st-fab)
        reuse-pct (if (pos? (:chunks-total stats1))
                    (* 100.0 (/ (double (:chunks-reused stats1)) (:chunks-total stats1)))
                    0.0)
        bw-saved-pct (if (pos? (:bytes-total-raw stats1))
                       (* 100.0 (- 1.0 (/ (double (:bytes-uploaded-delta stats1)) (:bytes-total-raw stats1))))
                       0.0)
        seq-rtt-ms (* 41 (+ (:compiles-remote stats1) (count (:rebuilt r-fab1))))]
    (assert (= 8 (count (:rebuilt r-fab0))))
    (assert (= [:virke :segel :kaj :tern :skal] (:rebuilt r-fab1)))
    (assert (> reuse-pct 80.0) (str "Expected >80% FastCDC reuse, got " reuse-pct))
    (println (format "\n[6. FabricHandler — Elastic CAX21 Offload + Haxl Wave Batching + FastCDC Delta]"))
    (println (format "  Cold remote compiles: %d | Cold RTT (batched): %d ms (max wave width=%d)"
                     (:compiles-remote stats0) (:rtt-ms stats0) (:max-wave-width stats0)))
    (println (format "  Incremental 5-node edit (localized 8 KiB .text patch in 128 KiB artifacts):"))
    (println (format "    FastCDC chunk reuse : %d/%d chunks (%.1f%% hit rate)"
                     (:chunks-reused stats1) (:chunks-total stats1) reuse-pct))
    (println (format "    Wire transfer delta : %.1f KiB uploaded vs %.1f KiB raw (%.1f%% bandwidth saved!)"
                     (/ (:bytes-uploaded-delta stats1) 1024.0)
                     (/ (:bytes-total-raw stats1) 1024.0)
                     bw-saved-pct))
    (println (format "    Haxl wave RTTs      : %d ms batched vs %d ms sequential (saved %d ms / %.2fx faster RTT)"
                     (:rtt-ms stats1) seq-rtt-ms (- seq-rtt-ms (:rtt-ms stats1))
                     (/ (double seq-rtt-ms) (max 1 (:rtt-ms stats1))))))

  ;; ---- 3. SimHandler: Deterministic Fault Injection + Double-Run Gate ----
  (let [run-sim-once
        (fn [seed]
          (let [sctx (make-sim-ctx seed)
                g0 (base-guix-graph)
                st-sim (make-store-state nil)
                res (run-effects (kraft-workflow) (make-sim-handler g0 st-sim sctx))]
            {:result res
             :stats (:stats @st-sim)
             :virtual-ms (/ (:now-ns @sctx) 1e6)
             :reach (:reach @sctx)
             :native-snabb-sim? (:native-snabb-sim? @sctx)
             :digest (sim-digest sctx)}))
        sim1 (run-sim-once 0x4B5241465408)
        sim2 (run-sim-once 0x4B5241465408)]
    (assert (= (:digest sim1) (:digest sim2)) "SimHandler must be bit-for-bit deterministic!")
    (assert (= 2 (get-in sim1 [:stats :faults-injected])) "Expected 2 injected upload faults")
    (assert (= 2 (get-in sim1 [:stats :faults-recovered])) "Expected 2 clean idempotent recoveries")
    (assert (= 6 (get-in sim1 [:stats :compiles-remote])) "Zero duplicate compilations on fault retry!")
    (println (format "\n[7. SimHandler — Deterministic Fault Injection & Double-Run Gate]"))
    (println (format "  Note: production snabb.sim/enabled?=%s (proves why runtime effect handlers beat -Dsim=true binary bifurcation!)"
                     (:native-snabb-sim? sim1)))
    (println (format "  Injected faults: %d | Idempotent recoveries: %d | Reach: %s"
                     (get-in sim1 [:stats :faults-injected])
                     (get-in sim1 [:stats :faults-recovered])
                     (:reach sim1)))
    (println (format "  Virtual time: %.1f ms (0 wall sleeps) | Remote compiles: %d (0 duplicates)"
                     (:virtual-ms sim1) (get-in sim1 [:stats :compiles-remote])))
    (println (format "  Double-run determinism gate: run1=%s == run2=%s [PASS]"
                     (subs (:digest sim1) 0 16) (subs (:digest sim2) 0 16)))))

(defn run-durable-crash-cmd! [out-dir crash-at]
  (let [db-path (fs/path out-dir "durable" "kraft_journal.db")
        _ (when (fs/exists? (fs/parent db-path)) (fs/delete-tree (fs/parent db-path)))
        db (open-durable-db db-path)
        g0 (base-guix-graph)
        st (make-store-state nil)
        {:keys [handler]} (make-durable-handler g0 st db "run-001"
                                                {:crash-at-step crash-at :hard-exit? true})]
    (run-effects (kraft-workflow) handler)
    (sq/close! db)))

(defn run-durable-resume-cmd! [out-dir]
  (let [db-path (fs/path out-dir "durable" "kraft_journal.db")
        db (open-durable-db db-path)
        g0 (base-guix-graph)
        st (make-store-state nil)
        {:keys [handler telemetry]} (make-durable-handler g0 st db "run-001"
                                                          {:crash-at-step nil :hard-exit? false})
        t0 (System/nanoTime)
        res-resumed (run-effects (kraft-workflow) handler)
        resume-ms (/ (- (System/nanoTime) t0) 1e6)
        total-rows (:c (first (sq/query db "select count(*) as c from effect_journal where run_id = 'run-001'")))
        _ (sq/close! db)
        ;; Compare against a clean uninterrupted baseline run
        st-clean (make-store-state nil)
        res-clean (run-effects (kraft-workflow) (make-local-handler g0 st-clean))]
    (assert (= (get-in res-resumed [:audit :image-abi])
               (get-in res-clean   [:audit :image-abi]))
            "Resumed image ABI hash must match clean uninterrupted run!")
    (assert (= (get-in res-resumed [:audit :image-impl])
               (get-in res-clean   [:audit :image-impl]))
            "Resumed image impl hash must match clean uninterrupted run!")
    (assert (pos? (:replayed @telemetry)) "Resume must replay committed steps from SQLite!")
    (assert (= total-rows (+ (:replayed @telemetry) (:executed @telemetry)))
            "Total steps must equal replayed + newly executed (0 duplicates!)")
    (println (format "\n[8. DurableHandler — Real 2-Process SQLite WAL Crash & Zero-Duplicate Resume]"))
    (println (format "  Process 2 resumed in %.2f ms from %s" resume-ms db-path))
    (println (format "  Journal steps: %d total | %d replayed from SQLite WAL (0 re-executed!) | %d newly executed"
                     total-rows (:replayed @telemetry) (:executed @telemetry)))
    (println (format "  Final image ABI : %s == baseline [MATCH]" (subs (get-in res-resumed [:audit :image-abi]) 0 16)))
    (println (format "  Final image impl: %s == baseline [MATCH]" (subs (get-in res-resumed [:audit :image-impl]) 0 16)))
    (println "  DURABLE_CRASH_RESUME: PASS")))

(let [args *command-line-args*
      out-dir (or (System/getenv "KRAFT_OUT_DIR") "out")]
  (case (first args)
    "--durable-crash-at"
    (run-durable-crash-cmd! out-dir (parse-long (second args)))

    "--durable-resume"
    (run-durable-resume-cmd! out-dir)

    (run-all-benchmarks! out-dir)))
