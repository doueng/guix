(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.edn :as edn]
         '[clojure.java.io :as io]
         '[clojure.string :as str]
         '[clojure.test.check :as tc]
         '[clojure.test.check.generators :as gen]
         '[clojure.test.check.properties :as prop])

;; Cross-process ABI, persistence, and adversarial corruption PBT for snabb.flat
;; and snabb.facts. Runs reads in fresh child processes with a tiny GC budget
;; because the failure mode to catch is a use-after-munmap / raw-pointer SIGSEGV
;; or ABI drift across process boundaries.

(def this-file *file*)

(defn- wait-ready [daemon]
  (let [rd (io/reader (:out daemon))
        line (deref (future (.readLine rd)) 30000 ::timeout)]
    (when-not (= "factd: ready" line)
      (p/destroy daemon)
      (throw (ex-info "facts_daemon did not become ready" {:line line})))))

(defn- with-store [factd f]
  (let [root (str (fs/create-temp-dir {:prefix "snabb-flat-abi-"}))
        state-dir (str root "/state")
        run-dir (str root "/run")
        _ (fs/create-dirs state-dir)
        _ (fs/create-dirs run-dir)
        daemon (p/process [factd "serve"]
                          {:extra-env {"VIRKE_FACTS_DIR" state-dir
                                       "VIRKE_FACTS_RUNTIME_DIR" run-dir}
                           :err :string})]
    (try
      (wait-ready daemon)
      (f {:root root :dir state-dir :sock (str run-dir "/factd.sock")})
      (finally
        (p/destroy daemon)
        @daemon
        (fs/delete-tree root)))))

(defn- run-child [snabb & args]
  @(p/process (into [snabb this-file] args)
              {:extra-env {"FBB_GC_BUDGET_KB" "64"}
               :out :string
               :err :string}))

;; ── Child entrypoints ────────────────────────────────────────────────────────

(defn- verify-flat-child [flat-path want-path]
  (let [want (read-string (slurp want-path))
        v (snabb.flat/read flat-path)
        ;; Also test memfd + read-fd round-trip in the child
        mfd (snabb.flat/memfd v)
        m (snabb.flat/read-fd mfd)
        ok-before (and (= want v)
                       (= (hash want) (hash v))
                       (= (meta want) (meta v))
                       (= want m))]
    (snabb.flat/unmap! v)
    (snabb.flat/unmap! m)
    ;; Force GC churn while holding values across unmap
    (dotimes [_ 80] (vec (range 128)))
    (let [ok-after (and (= want v) (= (meta want) (meta v)) (= want m))]
      (prn {:ok (and ok-before ok-after) :before ok-before :after ok-after}))))

(defn- verify-facts-child [state-dir want-path]
  (let [want (read-string (slurp want-path))
        h (snabb.facts/open state-dir)
        eid (snabb.facts/entity-id "abi/test" "val")
        as-of-v (snabb.facts/as-of h eid :abi/payload nil)
        ent-rows (snabb.facts/entity h eid {:attr :abi/payload})
        rng-rows (snabb.facts/range h {:limit 100000})
        q-rows (snabb.facts/q h '{:find [?v] :where [[?e :abi/payload ?v]]})]
    (snabb.facts/close! h)
    ;; Force heavy allocation churn after close! to catch any uncloned arena ptrs
    (dotimes [_ 150] (vec (range 128)))
    (let [ok-as-of (and (= want as-of-v)
                        (= (hash want) (hash as-of-v))
                        (= (meta want) (meta as-of-v)))
          ok-ent (= want (:v (last ent-rows)))
          ok-rng (= want (:v (last rng-rows)))
          ok-q (some #(= want (:v %)) q-rows)]
      (prn {:ok (boolean (and ok-as-of ok-ent ok-rng ok-q))
            :as-of ok-as-of :ent ok-ent :rng ok-rng :q (boolean ok-q)}))))

(defn- verify-corrupt-flat-child [flat-path]
  (try
    (let [v (snabb.flat/read flat-path)]
      ;; If a mutation somehow produced a valid blob, walking it must not crash
      (prn {:status :decoded :str-len (count (pr-str v))}))
    (catch java.io.IOException e
      (prn {:status :io-error :msg (ex-message e)}))))

(defn- verify-corrupt-facts-child [state-dir]
  (let [h (snabb.facts/open state-dir)]
    (try
      (let [eid (snabb.facts/entity-id "abi/corrupt" "row")
            v (snabb.facts/as-of h eid :abi/blob nil)]
        (snabb.facts/close! h)
        (dotimes [_ 100] (vec (range 128)))
        (prn {:status :decoded :str-len (count (pr-str v))}))
      (catch java.io.IOException e
        (snabb.facts/close! h)
        (prn {:status :io-error :msg (ex-message e)})))))

(defn- verify-legacy-v1-child [state-dir expected-ws]
  (let [h (snabb.facts/open state-dir)]
    (try
      (let [eid (snabb.facts/entity-id "desktop/session" "main")
            ckpt (snabb.facts/as-of h eid :segel/checkpoint nil)]
        (snabb.facts/close! h)
        (dotimes [_ 150] (vec (range 128)))
        (let [ok (and (map? ckpt)
                      (= expected-ws (:active-ws ckpt))
                      (= 1 (count (:windows ckpt)))
                      (= "legacy-app" (:class (first (:windows ckpt))))
                      (= 4 (:ws (first (:windows ckpt))))
                      (= false (:floating (first (:windows ckpt)))))]
          (prn {:ok ok :ckpt ckpt})))
      (catch Throwable e
        (snabb.facts/close! h)
        (prn {:ok false :err (ex-message e)})))))

;; ── Generators & mutations ───────────────────────────────────────────────────

(def gen-leaf
  (gen/one-of [(gen/return nil)
               gen/boolean
               gen/large-integer
               (gen/fmap #(+ (bit-shift-left 1 61) %) (gen/choose 0 100000))
               (gen/elements [0.0 -0.0 1.5 -42.25 :a :segel/checkpoint 'sym 'ns/sym \z 100000000000000000000N 3/7])
               (gen/fmap #(str "s-" % "-é") (gen/choose 0 500))]))

(def gen-shape-map
  (gen/let [a gen-leaf b gen-leaf c gen-leaf]
    {:active-ws a :class b :floating c}))

(def gen-array-map
  (gen/let [a gen-leaf b gen-leaf]
    {"str-k" a 42 b}))

(def gen-hash-map-wide
  (gen/let [n (gen/elements [33 48 80])
            base (gen/choose 0 100)]
    (into {} (map (fn [i] [(keyword (str "k" (+ base i))) (+ i base)]) (range n)))))

(def gen-vector-tree
  (gen/let [n (gen/elements [35 70 130])
            base (gen/choose 0 50)]
    (vec (range base (+ base n)))))

(def gen-subvec
  (gen/let [n (gen/elements [10 40 80])
            lo (gen/choose 1 5)
            hi-off (gen/choose 1 4)]
    (let [v (vec (for [i (range n)] {:idx i :label (str "el-" i)}))]
      (subvec v lo (- n hi-off)))))

(def gen-rich-value
  (gen/one-of
   [gen-shape-map
    gen-array-map
    gen-hash-map-wide
    gen-vector-tree
    gen-subvec
    (gen/fmap set (gen/vector gen-leaf 1 12))
    (gen/fmap #(apply list %) (gen/vector gen-leaf 0 10))
    (gen/fmap #(with-meta % {:line 42 :meta-check true}) gen-shape-map)
    (gen/let [sm gen-shape-map sv gen-subvec hm gen-hash-map-wide]
      {:ckpt sm :slice sv :wide hm :nested [sv (list sm 1 2)]})]))

(defn- classify-value [v]
  (cond-> #{}
    (and (map? v) (contains? v :active-ws)) (conj :shape-map)
    (and (map? v) (contains? v "str-k")) (conj :array-map)
    (and (map? v) (> (count v) 32)) (conj :hash-map-wide)
    (and (vector? v) (> (count v) 32)) (conj :vector-tree)
    (and (vector? v) (map? (first v)) (contains? (first v) :idx)) (conj :subvec)
    (set? v) (conj :hash-set)
    (list? v) (conj :list)
    (some? (meta v)) (conj :with-meta)
    (and (map? v) (contains? v :slice)) (conj :nested-subvec)))

(defn- u64-le-bytes [n]
  (byte-array (for [i (range 8)] (unchecked-byte (bit-and (unsigned-bit-shift-right n (* 8 i)) 0xff)))))

(defn- read-u64-le [^bytes bs off]
  (reduce (fn [acc i]
            (bit-or acc (bit-shift-left (bit-and (long (aget bs (+ off i))) 0xff) (* 8 i))))
          0
          (range 8)))

(defn- mutate-blob [^bytes orig kind param]
  (let [n (alength orig)
        bs (java.util.Arrays/copyOf orig n)]
    (case kind
      :corrupt-abi-hash
      (let [pos (+ 40 (mod param 8))]
        (aset-byte bs pos (unchecked-byte (bit-xor (aget bs pos) (inc (mod param 255)))))
        bs)

      :downgrade-magic-v1
      (do (aset-byte bs 7 (byte (int \1))) bs)

      :corrupt-magic
      (do (aset-byte bs 0 (byte (int \X))) bs)

      :tag-shift
      (let [root-off (int (read-u64-le bs 64))
            pos (+ 64 root-off)]
        (when (< pos n)
          ;; Mutate root tag into non-flat / out-of-range tags (48..255)
          (aset-byte bs pos (unchecked-byte (+ 48 (mod param 208)))))
        bs)

      :tag-any-facts
      (let [root-off (int (read-u64-le bs 64))
            pos (+ 64 root-off)]
        (when (< pos n)
          ;; Mutate root tag across all 0..255 (including valid-but-wrong flat tags!)
          (aset-byte bs pos (unchecked-byte (mod param 256))))
        bs)

      :truncate
      (let [cut (mod param (max 1 (dec n)))]
        (java.util.Arrays/copyOf bs cut))

      :overflow-header
      (let [field-off (nth [8 16 24 32] (mod param 4))
            bad-val (if (even? param) -1 0x2000000000000001)
            raw (u64-le-bytes bad-val)]
        (dotimes [i 8] (aset-byte bs (+ field-off i) (aget raw i)))
        bs)

      :corrupt-reloc
      (let [data-len (int (read-u64-le bs 8))
            relocs-n (int (read-u64-le bs 16))
            relocs-at (+ 64 data-len)]
        (when (and (pos? relocs-n) (< (+ relocs-at 8) n))
          (let [r-off (+ relocs-at (* 8 (mod param relocs-n)))]
            (aset-byte bs r-off (unchecked-byte (bit-xor (aget bs r-off) 0x07)))))
        bs))))

;; ── Parent driver ────────────────────────────────────────────────────────────

(defn- run-roundtrip-pbt [snabb factd seed trials]
  (let [reached (atom #{})
        last-bad (atom nil)]
    (with-store factd
      (fn [{:keys [root dir sock]}]
        (let [eid (snabb.facts/entity-id "abi/test" "val")
              r (tc/quick-check
                 trials
                 (prop/for-all [v gen-rich-value
                                seal? gen/boolean]
                   (doseq [k (classify-value v)] (swap! reached conj k))
                   (let [flat-path (str root "/val.flat")
                         want-path (str root "/want.edn")]
                     (spit want-path (binding [*print-meta* true] (pr-str v)))
                     (snabb.flat/write flat-path v)
                     (snabb.facts/emit-sync! sock [{:e eid :a :abi/payload :v v}])
                     (when seal? (snabb.facts/seal! sock))
                     (let [r1 (run-child snabb "--verify-flat" flat-path want-path)
                           r2 (run-child snabb "--verify-facts" dir want-path)
                           p1 (when (zero? (:exit r1)) (edn/read-string (:out r1)))
                           p2 (when (zero? (:exit r2)) (edn/read-string (:out r2)))
                           ok (and (:ok p1) (:ok p2))]
                       (when-not ok
                         (reset! last-bad {:v v :flat-res r1 :facts-res r2}))
                       ok)))
                 :seed seed)
              want-reach #{:shape-map :array-map :hash-map-wide :vector-tree :subvec :hash-set :list :with-meta :nested-subvec}
              missed (remove @reached want-reach)]
          (cond
            (not (:pass? r))
            (do (println "FAIL roundtrip PBT:" (pr-str @last-bad)) false)
            (seq missed)
            (do (println "FAIL roundtrip PBT missed reach labels:" (vec missed)) false)
            :else
            (do (println "ok   cross-process flat+facts roundtrip PBT"
                         (pr-str {:trials trials :reached (sort @reached)}))
                true)))))))

(defn- run-corruption-pbt [snabb factd seed trials]
  (let [reached (atom #{})
        last-bad (atom nil)
        kinds [:corrupt-abi-hash :downgrade-magic-v1 :corrupt-magic :tag-shift :tag-any-facts :truncate :overflow-header :corrupt-reloc]
        root (str (fs/create-temp-dir {:prefix "snabb-flat-corrupt-"}))]
    (try
      (let [r (tc/quick-check
               trials
               (prop/for-all [v (gen/one-of [gen-shape-map gen-subvec gen-hash-map-wide])
                              kind (gen/elements kinds)
                              param gen/nat]
                 (let [orig-path (str root "/orig.flat")
                       mut-path (str root "/mut.flat")
                       _ (snabb.flat/write orig-path v)
                       orig-bytes (fs/read-all-bytes orig-path)
                       mut-bytes (mutate-blob orig-bytes kind param)
                       _ (fs/write-bytes mut-path mut-bytes)
                       ;; 1. Zero-copy snabb.flat/read must reject ABI/header/invalid-tag mutations cleanly
                       check-zc? (not= kind :tag-any-facts)
                       r-flat (when check-zc? (run-child snabb "--verify-corrupt-flat" mut-path))
                       p-flat (when (and check-zc? (zero? (:exit r-flat))) (edn/read-string (:out r-flat)))
                       ;; 2. virke-facts decodeToHeap must NEVER crash on ANY mutation (including 0..255 tag flips)
                       f-dir (str root "/store-" (name kind) "-" param)
                       _ (fs/create-dirs f-dir)
                       _ @(p/process [factd "inject-flat" "abi/corrupt" "row" "abi" "blob" mut-path]
                                     {:extra-env {"VIRKE_FACTS_DIR" f-dir}})
                       r-facts (run-child snabb "--verify-corrupt-facts" f-dir)
                       p-facts (when (zero? (:exit r-facts)) (edn/read-string (:out r-facts)))
                       _ (fs/delete-tree f-dir)
                       abi-strict-ok (if (contains? #{:corrupt-abi-hash :tag-shift} kind)
                                       (and (= :io-error (:status p-flat))
                                            (= :io-error (:status p-facts)))
                                       true)
                       no-crash (and (if check-zc? (and (zero? (:exit r-flat)) (some? p-flat)) true)
                                     (zero? (:exit r-facts)) (some? p-facts)
                                     abi-strict-ok)]
                   (when no-crash
                     (swap! reached conj kind)
                     (when (= :io-error (:status p-facts))
                       (swap! reached conj :facts-rejected)))
                   (when-not no-crash
                     (reset! last-bad {:kind kind :param param :flat r-flat :facts r-facts}))
                   no-crash))
               :seed seed)
            missed (remove @reached (conj (set kinds) :facts-rejected))]
        (cond
          (not (:pass? r))
          (do (println "FAIL corruption PBT:" (pr-str @last-bad)) false)
          (seq missed)
          (do (println "FAIL corruption PBT missed reach labels:" (vec missed)) false)
          :else
          (do (println "ok   adversarial flat+facts corruption PBT"
                       (pr-str {:trials trials :reached (sort @reached)}))
              true)))
      (finally
        (fs/delete-tree root)))))

(defn- run-legacy-v1-upgrade-check [snabb factd]
  (let [root (str (fs/create-temp-dir {:prefix "snabb-flat-v1-"}))
        f-dir (str root "/state")
        blob-path (str root "/legacy-v1.flat")]
    (try
      (fs/create-dirs f-dir)
      (let [w @(p/process [factd "write-legacy-v1-checkpoint" blob-path "6"] {})]
        (when-not (zero? (:exit w))
          (throw (ex-info "write-legacy-v1-checkpoint failed" w))))
      ;; Zero-copy snabb.flat/read must reject legacy FBBFLAT1 cleanly with IOException
      (let [r-zc (run-child snabb "--verify-corrupt-flat" blob-path)
            p-zc (when (zero? (:exit r-zc)) (edn/read-string (:out r-zc)))
            ;; virke-facts decodeToHeap MUST decode legacy FBBFLAT1 cleanly
            inj @(p/process [factd "inject-flat" "desktop/session" "main" "segel" "checkpoint" blob-path]
                            {:extra-env {"VIRKE_FACTS_DIR" f-dir}})
            r-v1 (run-child snabb "--verify-legacy-v1" f-dir "6")
            p-v1 (when (zero? (:exit r-v1)) (edn/read-string (:out r-v1)))
            ok (and (zero? (:exit r-zc)) (= :io-error (:status p-zc))
                    (zero? (:exit inj))
                    (zero? (:exit r-v1)) (:ok p-v1))]
        (if ok
          (do (println "ok   legacy FBBFLAT1 checkpoint decoded via virke-facts and rejected for zero-copy read")
              true)
          (do (println "FAIL legacy FBBFLAT1 check:" (pr-str {:zc r-zc :v1 r-v1}))
              false)))
      (finally
        (fs/delete-tree root)))))

(let [[mode & rest-args] *command-line-args*]
  (case mode
    "--verify-flat" (apply verify-flat-child rest-args)
    "--verify-facts" (apply verify-facts-child rest-args)
    "--verify-corrupt-flat" (apply verify-corrupt-flat-child rest-args)
    "--verify-corrupt-facts" (apply verify-corrupt-facts-child rest-args)
    "--verify-legacy-v1" (let [[d ws] rest-args] (verify-legacy-v1-child d (parse-long ws)))
    (let [[snabb factd seed trials] *command-line-args*
          seed (if seed (parse-long seed) 20261229)
          trials (if trials (parse-long trials) 30)
          ok1 (run-roundtrip-pbt snabb factd seed trials)
          ok2 (run-corruption-pbt snabb factd (+ seed 1) trials)
          ok3 (run-legacy-v1-upgrade-check snabb factd)]
      (when-not (and ok1 ok2 ok3)
        (System/exit 1)))))
