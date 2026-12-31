(ns malm.facts
  "Per-function compiler facts ledger (--facts=facts.json):
   - Static direct & transitive effect witnesses (may_throw, may_trap, may_error,
     allocates, mutates, syscall, extern_call) with shortest call-chain proof.
   - Real Zig+LLVM codegen facts: ir_before, ir_after, code_bytes (from ELF64
     .symtab), inlined calls, not-inlined calls with exact LLVM cost/threshold
     and callee IR size reasons, and loop vectorization verdicts/reasons.
   - Optional publishing to virke.facts / factd via snabb.facts."
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.java.shell :as sh]
            [clojure.string :as str]
            [malm.check :as c]
            [malm.emit :as e]))

(def schema "malm-facts/1")
(def malm-producer-id 12)

;; ---------------------------------------------------------------------------
;; 1. Static & transitive effect witnesses
;; ---------------------------------------------------------------------------

(def ^:private trapping-int-prims
  #{"+" "-" "*" "/" "quot" "rem" "shl" "shr"})

(def ^:private syscall-re
  #"(?i)(?:std\.os\.linux|std\.posix|syscall|\bc\.(?:write|read|open|openat|close|ioctl|mmap|munmap|mprotect|socket|connect|bind|listen|accept|send|sendto|sendmsg|recv|recvfrom|recvmsg|poll|ppoll|epoll|io_uring|fork|vfork|clone|exec|wait|waitpid|kill|exit|_exit|clock_gettime|nanosleep|futex|pipe|pipe2|dup|dup2|fcntl|stat|fstat|lstat|unlink|mkdir|rename|fsync|fdatasync|pread|pwrite|lseek|getpid|getuid|sigaction|prctl|sched_))")

(defn- syscall-ref? [s]
  (boolean (and (string? s) (re-find syscall-re s))))

(defn- ast-nodes [roots]
  (mapcat #(when % (tree-seq coll? seq %)) roots))

(defn- resolve-imported-call
  "If call-name is an alias-qualified call (e.g. \"clip/sat-i32\") to a Malm
  function in imported-names via imported-aliases, return the target fn name;
  otherwise return nil."
  [call-name imported-aliases imported-names]
  (when (string? call-name)
    (if (contains? imported-names call-name)
      call-name
      (let [[a n] (str/split call-name #"/" 2)]
        (when (and n (contains? imported-aliases a) (contains? imported-names n))
          n)))))

(defn- direct-call-names
  ([f] (direct-call-names f #{} #{}))
  ([f imported-aliases imported-names]
   (->> (ast-nodes (concat [(:body f)] (:requires f) (:ensures f)))
        (keep #(when (and (map? %) (= :call (:op %)))
                 (if (:zig-fn %)
                   (resolve-imported-call (:name %) imported-aliases imported-names)
                   (:name %))))
        distinct
        sort
        vec)))

(defn- direct-effects
  "Direct effect reasons for checked function f: map of effect keyword -> first reason string."
  [f imported-aliases imported-names]
  (let [nodes (filter #(and (map? %) (:op %))
                      (ast-nodes (concat [(:body f)] (:requires f) (:ensures f))))
        add (fn [m k reason] (if (contains? m k) m (assoc m k reason)))
        m0 (cond-> {}
             (seq (:requires f))
             (add :may-trap (str ":requires precondition (" (count (:requires f)) ")"))
             (seq (:ensures f))
             (add :may-trap (str ":ensures postcondition (" (count (:ensures f)) ")"))
             (c/err-union? (:ret f))
             (add :may-error (str "returns error union " (c/tname (:ret f))))
             (:alloc f)
             (add :allocates "^:alloc function")
             (seq (:refs f))
             (add :mutates (str "&mut param "
                                (str/join ", " (for [i (sort (:refs f))]
                                                 (nth (nth (:params f) i) 2))))))]
    (reduce
     (fn [m x]
       (case (:op x)
         :prim
         (let [pop (:f x)
               ty (:ty x)]
           (if (and (trapping-int-prims pop) (c/int-type? ty))
             (add m :may-trap (str "checked " pop " (" (c/tname ty) ")"))
             m))
         :as (add m :may-trap (str "checked cast (as " (c/tname (:ty x)) ")"))
         (:aget :aset :aget-ref :sget :subslice)
         (add m :may-trap (str "bounds check (" (name (:op x)) ")"))
         :prove (add m :may-trap "prove! assertion")
         :inv-chk (add m :may-trap "struct :invariant check")
         :uninit (add m :may-trap "uninit memory hazard")
         :loop (cond-> m
                 (or (:max x) (:bound x))
                 (add :may-trap (str "loop bound check" (when (:max x) (str " (:max " (:max x) ")")))))
         :for (cond-> m
                (:max x)
                (add :may-trap (str "for-range bound check (:max " (:max x) ")")))
         :err (add m :may-error (str "err " (or (:name x) (c/tname (:ty x)))))
         :try (add m :may-error "try! error propagation")
         :alloc (add m :allocates (str "alloc (" (c/tname (:elem x)) ")"))
         :free (-> m
                   (add :allocates "free!")
                   (add :may-trap "free! lifetime hazard"))
         :set (add m :mutates "set! mutation")
         :addr-mut (add m :mutates "addr-mut mutable pointer")
         :call (if-let [target (and (not (resolve-imported-call (:name x) imported-aliases imported-names))
                                    (:zig-fn x))]
                 (cond-> (add m :extern-call (str "defextern " (:name x) " (" target ")"))
                   (syscall-ref? target)
                   (add :syscall (str "defextern " (:name x) " (" target ")")))
                 m)
         :zig-expr (let [code (str (:code x))]
                     (cond-> (add m :extern-call (str "zig-expr " (subs code 0 (min 48 (count code)))))
                       (syscall-ref? code)
                       (add :syscall (str "zig-expr " (subs code 0 (min 48 (count code)))))))
         m))
     m0
     nodes)))

(defn- bfs-witness
  "Shortest call-chain from start-fn to a function having a direct site for eff.
  Returns {:present true :direct bool :witness [fn...] :reason str} or {:present false}."
  [start-fn call-graph direct-map eff]
  (if-let [direct-reason (get-in direct-map [start-fn eff])]
    {:present true :direct true :witness [start-fn] :reason direct-reason}
    (loop [q (conj clojure.lang.PersistentQueue/EMPTY [start-fn])
           seen #{start-fn}]
      (if (empty? q)
        {:present false}
        (let [path (peek q)
              q (pop q)
              cur (peek path)
              callees (get call-graph cur [])]
          (if-let [hit (first (filter #(get-in direct-map [% eff]) callees))]
            (let [w (conj path hit)
                  r (get-in direct-map [hit eff])]
              {:present true :direct false :witness w :reason (str r " in " hit)})
            (let [nexts (remove seen callees)]
              (recur (into q (map #(conj path %) nexts))
                     (into seen nexts)))))))))

(defn- combine-may-throw
  "Union of :may-trap and :may-error, preferring direct / shorter witness chain."
  [trap err]
  (cond
    (and (:present trap) (:present err))
    (if (<= (count (:witness trap)) (count (:witness err))) trap err)
    (:present trap) trap
    (:present err) err
    :else {:present false}))

(def effect-keys [:may-throw :may-trap :may-error :allocates :mutates :syscall :extern-call])

(defn analyze-effects
  "Compute direct and transitive effect witnesses for every function in chk
  (including imported .malm definitions and generic defns).
  Returns {fn-name {:may-throw {...} :may-trap {...} :may-error {...}
                    :allocates {...} :mutates {...} :syscall {...} :extern-call {...}}}."
  [chk]
  (let [imp-fns (if (map? (:imported-fns chk)) (vals (:imported-fns chk)) (:imported-fns chk))
        gen-fns (for [g (:generics chk) f (:fns g)]
                  (assoc f :name (str (:name g) "/" (:name f))))
        all-fns (concat (:fns chk) imp-fns gen-fns)
        imported-names (set (map :name imp-fns))
        imported-aliases (set (keep #(when (:abs %) (:alias %)) (:imports chk)))
        call-graph (into {} (for [f all-fns] [(:name f) (direct-call-names f imported-aliases imported-names)]))
        direct-map (into {} (for [f all-fns] [(:name f) (direct-effects f imported-aliases imported-names)]))]
    (into {}
          (for [f all-fns
                :let [nm (:name f)
                      trap (bfs-witness nm call-graph direct-map :may-trap)
                      err (bfs-witness nm call-graph direct-map :may-error)
                      alloc (bfs-witness nm call-graph direct-map :allocates)
                      mut (bfs-witness nm call-graph direct-map :mutates)
                      sys (bfs-witness nm call-graph direct-map :syscall)
                      ext (bfs-witness nm call-graph direct-map :extern-call)]]
            [nm (array-map
                 :may-throw (combine-may-throw trap err)
                 :may-trap trap
                 :may-error err
                 :allocates alloc
                 :mutates mut
                 :syscall sys
                 :extern-call ext)]))))

;; ---------------------------------------------------------------------------
;; 2. Pure-Clojure ELF64 symbol size parser (no external nm required)
;; ---------------------------------------------------------------------------

(defn- u8 [^bytes bs i] (bit-and (aget bs i) 0xff))

(defn- u16-le [^bytes bs i]
  (bit-or (u8 bs i) (bit-shift-left (u8 bs (+ i 1)) 8)))

(defn- u32-le [^bytes bs i]
  (bit-or (u8 bs i)
          (bit-shift-left (u8 bs (+ i 1)) 8)
          (bit-shift-left (u8 bs (+ i 2)) 16)
          (bit-shift-left (u8 bs (+ i 3)) 24)))

(defn- u64-le [^bytes bs i]
  (bit-or (long (u32-le bs i))
          (bit-shift-left (long (u32-le bs (+ i 4))) 32)))

(defn- cstr [^bytes bs off]
  (let [n (alength bs)
        sb (StringBuilder.)]
    (loop [i (int off)]
      (if (or (>= i n) (zero? (u8 bs i)))
        (.toString sb)
        (do (.append sb (char (u8 bs i)))
            (recur (inc i)))))))

(defn parse-elf64-sym-sizes
  "Parse an ELF64 little-endian object's .symtab and return {symbol-name code-bytes}
  for all STT_FUNC symbols (type == 2)."
  [^bytes bs]
  (let [n (alength bs)]
    (when (and (>= n 64)
               (= 0x7f (u8 bs 0)) (= 0x45 (u8 bs 1)) (= 0x4c (u8 bs 2)) (= 0x46 (u8 bs 3))
               (= 2 (u8 bs 4)) ;; ELFCLASS64
               (= 1 (u8 bs 5))) ;; ELFDATA2LSB
      (let [shoff (u64-le bs 40)
            shentsize (u16-le bs 58)
            shnum (u16-le bs 60)
            read-sh (fn [idx]
                      (let [o (+ shoff (* idx shentsize))]
                        {:type (u32-le bs (+ o 4))
                         :offset (u64-le bs (+ o 24))
                         :size (u64-le bs (+ o 32))
                         :link (u32-le bs (+ o 40))
                         :entsize (u64-le bs (+ o 56))}))
            shs (when (and (pos? shoff) (pos? shentsize) (pos? shnum)
                           (<= (+ shoff (* shnum shentsize)) n))
                  (mapv read-sh (range shnum)))]
        (when shs
          (reduce
           (fn [acc sh]
             (if (and (= 2 (:type sh)) ;; SHT_SYMTAB
                      (pos? (:entsize sh))
                      (< (:link sh) shnum))
               (let [strtab (:offset (nth shs (:link sh)))
                     cnt (quot (:size sh) (:entsize sh))]
                 (reduce
                  (fn [m idx]
                    (let [o (+ (:offset sh) (* idx (:entsize sh)))
                          st-name (u32-le bs o)
                          st-info (u8 bs (+ o 4))
                          st-type (bit-and st-info 0x0f)
                          st-size (u64-le bs (+ o 16))]
                      (if (and (= 2 st-type) (pos? st-name))
                        (assoc m (cstr bs (+ strtab st-name)) st-size)
                        m)))
                  acc
                  (range cnt)))
               acc))
           {}
           shs))))))

;; ---------------------------------------------------------------------------
;; 3. LLVM IR instruction counter (.ll)
;; ---------------------------------------------------------------------------

(defn- unquote-llvm-sym [s]
  (if (and (>= (count s) 2) (= \" (first s)) (= \" (last s)))
    (subs s 1 (dec (count s)))
    s))

(defn parse-llvm-ir-counts
  "Count non-debug LLVM IR instructions per defined function in LLVM IR text.
  Returns {llvm-fn-name instruction-count}."
  [ll-text]
  (loop [lines (str/split-lines (or ll-text ""))
         cur nil
         cnt 0
         out {}]
    (if-let [l (first lines)]
      (cond
        (nil? cur)
        (if-let [[_ raw-name] (re-find #"^define\b.*@(\"[^\"]+\"|[^\s(]+)\(" l)]
          (recur (rest lines) (unquote-llvm-sym raw-name) 0 out)
          (recur (rest lines) nil 0 out))

        (= l "}")
        (recur (rest lines) nil 0 (assoc out cur cnt))

        :else
        (let [insn? (and (str/starts-with? l "  ")
                         (let [t (str/triml l)]
                           (and (not (str/blank? t))
                                (not (str/starts-with? t ";"))
                                (not (str/starts-with? t "#dbg_"))
                                (not (str/includes? t "@llvm.dbg.")))))]
          (recur (rest lines) cur (if insn? (inc cnt) cnt) out)))
      out)))

;; ---------------------------------------------------------------------------
;; 4. LLVM optimization remarks YAML parser
;; ---------------------------------------------------------------------------

(defn- unquote-yaml [s]
  (let [t (str/trim (or s ""))]
    (if (and (>= (count t) 2) (= \' (first t)) (= \' (last t)))
      (str/replace (subs t 1 (dec (count t))) "''" "'")
      t)))

(defn- parse-yaml-remark-block [blk]
  (let [lines (str/split-lines blk)
        hdr (str/trim (first lines))
        kind (cond
               (str/starts-with? hdr "!Passed") :passed
               (str/starts-with? hdr "!Missed") :missed
               (str/starts-with? hdr "!Analysis") :analysis
               :else nil)]
    (when kind
      (loop [ls (rest lines)
             in-args? false
             rec {:kind kind :args []}]
        (if-let [l (first ls)]
          (cond
            (or (= l "...") (str/blank? l))
            (recur (rest ls) in-args? rec)

            (and (not in-args?) (str/starts-with? l "Pass:"))
            (recur (rest ls) false (assoc rec :pass (unquote-yaml (subs l 5))))

            (and (not in-args?) (str/starts-with? l "Name:"))
            (recur (rest ls) false (assoc rec :name (unquote-yaml (subs l 5))))

            (and (not in-args?) (str/starts-with? l "Function:"))
            (recur (rest ls) false (assoc rec :function (unquote-yaml (subs l 9))))

            (and (not in-args?) (str/starts-with? l "DebugLoc:"))
            (let [line-m (re-find #"Line:\s*(\d+)" l)]
              (recur (rest ls) false (cond-> rec line-m (assoc :line (parse-long (second line-m))))))

            (str/starts-with? l "Args:")
            (recur (rest ls) true rec)

            (and in-args? (re-find #"^\s+-\s+([A-Za-z0-9_]+):(.*)$" l))
            (let [[_ k v] (re-find #"^\s+-\s+([A-Za-z0-9_]+):(.*)$" l)]
              (recur (rest ls) true (update rec :args conj [k (unquote-yaml v)])))

            :else
            (recur (rest ls) in-args? rec))
          rec)))))

(defn parse-opt-remarks
  "Parse an LLVM YAML optimization record into a vector of remark maps."
  [yaml-text]
  (if (str/blank? yaml-text)
    []
    (->> (str/split yaml-text #"(?m)^---\s*")
         (remove str/blank?)
         (keep parse-yaml-remark-block)
         vec)))

(defn- sym-matches-z?
  "True when an LLVM/ELF symbol name corresponds to Malm Zig identifier z."
  [sym z]
  (or (= sym z)
      (str/ends-with? sym (str "." z))))

(defn- resolve-sym
  "Resolve LLVM/ELF symbol sym to a Malm function name via z->name map, else nil."
  [z->name sym]
  (when (string? sym)
    (or (get z->name sym)
        (let [dot (.lastIndexOf ^String sym ".")]
          (when (>= dot 0)
            (get z->name (subs sym (inc dot))))))))

(defn- internal-helper-sym? [sym]
  (boolean
   (and (string? sym)
        (or (str/includes? sym "__malm_keep")
            (str/includes? sym "__malm_call_keep")
            (str/includes? sym "FullPanic")
            (str/includes? sym "rt__func_")
            (re-find #"(?:^|\.)(?:rt|mneg|mrem|mshl|mshr|mas|mget|msget|msubslice|mcarries|mdeep|mchk|mchkp|maset|mlength|mnormalize|msign|msmoothstep)(?:__|$)" sym)))))

(defn- arg-val [args k]
  (some (fn [[ak av]] (when (= ak k) av)) args))

(defn- render-args-message [args]
  (str/trim (apply str (map second args))))

(defn- format-not-inlined-reason
  [r callee-ir]
  (let [rname (:name r)
        args (:args r)
        cost (some-> (arg-val args "Cost") parse-long)
        threshold (some-> (arg-val args "Threshold") parse-long)
        explicit-reason (arg-val args "Reason")]
    (cond
      (= rname "TooCostly")
      (str "too costly to inline (cost=" cost " > threshold=" threshold
           (when callee-ir (str ", callee=" callee-ir " IR instructions"))
           ")")

      (= rname "NeverInline")
      (str "never inline" (when explicit-reason (str ": " explicit-reason)))

      (= rname "NoDefinition")
      "callee definition not available in module"

      explicit-reason
      explicit-reason

      :else
      (let [msg (render-args-message args)]
        (if (str/blank? msg) (or rname "not inlined") msg)))))

(defn summarize-remarks
  "Group parsed LLVM optimization remarks by Malm function name.
  z->name maps Zig identifier (e.g. m_main_10) to Malm fn name (e.g. main).
  ir-before-by-name maps Malm fn name to its pre-opt IR instruction count.
  Returns {malm-fn-name {:inlined [...] :not-inlined [...] :loops [...]}}."
  [remarks z->name ir-before-by-name]
  (let [by-fn (atom {})]
    (doseq [r remarks
            :let [caller-nm (resolve-sym z->name (:function r))]
            :when caller-nm]
      (case (:pass r)
        "inline"
        (let [raw-callee (arg-val (:args r) "Callee")
              callee-nm (or (resolve-sym z->name raw-callee)
                            (when (and raw-callee (not (internal-helper-sym? raw-callee)))
                              raw-callee))]
          (when callee-nm
            (let [cost (some-> (arg-val (:args r) "Cost") parse-long)
                  threshold (some-> (arg-val (:args r) "Threshold") parse-long)]
              (case (:kind r)
                :passed
                (swap! by-fn update-in [caller-nm :inlined-raw] (fnil conj [])
                       {:callee callee-nm :cost cost :threshold threshold})
                :missed
                (let [callee-ir (get ir-before-by-name callee-nm)
                      reason (format-not-inlined-reason r callee-ir)]
                  (swap! by-fn update-in [caller-nm :not-inlined-raw] (fnil conj [])
                         (cond-> {:callee callee-nm :reason reason}
                           (some? cost) (assoc :cost cost)
                           (some? threshold) (assoc :threshold threshold)
                           (some? callee-ir) (assoc :callee_ir callee-ir))))
                nil))))

        "loop-vectorize"
        (let [args (:args r)
              msg (render-args-message args)
              vf (some-> (arg-val args "VectorizationFactor") parse-long)
              ic (some-> (arg-val args "InterleaveCount") parse-long)
              line (:line r)]
          (case (:kind r)
            :passed
            (swap! by-fn update-in [caller-nm :loops-passed] (fnil conj [])
                   (cond-> {:status "vectorized" :reason msg}
                     vf (assoc :width vf)
                     ic (assoc :interleave ic)
                     line (assoc :line line)))
            :analysis
            (when (str/includes? (str/lower-case msg) "not vectorized")
              (swap! by-fn update-in [caller-nm :loops-analysis] (fnil conj [])
                     (cond-> {:status "not_vectorized" :reason msg :code (:name r)}
                       line (assoc :line line))))
            :missed
            (swap! by-fn update-in [caller-nm :loops-missed] (fnil conj [])
                   (cond-> {:status "not_vectorized" :reason msg :code (:name r)}
                     line (assoc :line line)))
            nil))

        nil))
    (into {}
          (for [[fn-nm {:keys [inlined-raw not-inlined-raw loops-passed loops-analysis loops-missed]}] @by-fn]
            (let [inlined (->> (group-by :callee inlined-raw)
                               (sort-by key)
                               (mapv (fn [[callee xs]]
                                       (let [x0 (first xs)]
                                         (cond-> {:callee callee :count (count xs)}
                                           (some? (:cost x0)) (assoc :cost (:cost x0))
                                           (some? (:threshold x0)) (assoc :threshold (:threshold x0)))))))
                  not-inlined (->> (group-by (juxt :callee :reason) not-inlined-raw)
                                   (sort-by first)
                                   (mapv (fn [[_ xs]]
                                           (let [x0 (first xs)]
                                             (assoc x0 :count (count xs))))))
                  ;; Deduplicate loop-vectorize: keep all :passed, all specific :analysis
                  ;; reasons, and only include generic :missed entries if no :analysis reason exists.
                  analysis-dedup (vec (distinct loops-analysis))
                  missed-extra (when (empty? analysis-dedup)
                                 (vec (distinct loops-missed)))
                  loops (vec (concat (distinct loops-passed) analysis-dedup missed-extra))]
              [fn-nm {:inlined inlined
                      :not-inlined not-inlined
                      :loops loops}])))))

;; ---------------------------------------------------------------------------
;; 5. Zig + LLVM codegen facts driver
;; ---------------------------------------------------------------------------

(defn- opt-flag-for-mode [mode]
  (case mode
    ("fast" "ReleaseFast") "-O3"
    ("safe" "ReleaseSafe") "-O3"
    ("small" "ReleaseSmall") "-Oz"
    ("debug" "Debug") "-O0"
    "-O3"))

(defn- stage-analysis-tree!
  "Write analysis Zig root (and any imported .malm/.zig modules) into stage dir.
  Returns path to the root Zig file to compile."
  [stage file chk z-src stage-imports-fn]
  (if (and stage-imports-fn (some :abs (:imports chk)))
    (stage-imports-fn stage file z-src (:imports chk))
    (let [zig-path (str stage "/analysis.zig")]
      (spit zig-path z-src)
      zig-path)))

(defn collect-codegen-facts
  "Compile chk through Zig (-ODebug -fllvm -> before.ll/before.bc) and zig cc (-O<lvl> ->
  remarks.yaml, after.ll, opt.o) in an isolated temp dir to gather exact per-function
  ir_before, ir_after, code_bytes, inlined, not_inlined, and loop vectorization facts.
  Returns {:ok true :mode mode :fns {fn-name {...}}} or {:ok false :error str}."
  [file chk & [{:keys [mode zig-cmd proved-fns stage-imports-fn]}]]
  (let [mode (or mode "fast")
        zig (or zig-cmd (System/getenv "MALM_ZIG") "zig")
        opt-flag (opt-flag-for-mode mode)
        stage (str (fs/create-temp-dir {:prefix "malm-facts-"}))]
    (try
      (let [z-src (e/emit-analysis chk {:mode mode :proved-fns proved-fns})
            root-zig (stage-analysis-tree! stage file chk z-src stage-imports-fn)
            before-ll (str stage "/before.ll")
            before-bc (str stage "/before.bc")
            after-ll (str stage "/after.ll")
            opt-o (str stage "/opt.o")
            remarks-yaml (str stage "/remarks.yaml")
            base-env (into {} (System/getenv))
            writable-dir? (fn [p] (and (not (str/blank? p)) (fs/directory? p) (fs/writable? p)))
            home-ok? (writable-dir? (get base-env "HOME"))
            gcache-ok? (or (writable-dir? (get base-env "ZIG_GLOBAL_CACHE_DIR"))
                           (and home-ok?
                                (or (writable-dir? (str (get base-env "HOME") "/.cache"))
                                    (fs/writable? (get base-env "HOME")))))
            zig-env (cond-> (assoc base-env "ZIG_LOCAL_CACHE_DIR" (str stage "/zig-local-cache"))
                      (not home-ok?) (assoc "HOME" stage
                                            "XDG_CACHE_HOME" (str stage "/xdg-cache"))
                      (not gcache-ok?) (assoc "ZIG_GLOBAL_CACHE_DIR" (str stage "/zig-global-cache")))
            r1 (sh/sh zig "build-obj" "-ODebug" "-fllvm"
                      (str "-femit-llvm-ir=" before-ll)
                      (str "-femit-llvm-bc=" before-bc)
                      "-fno-emit-bin"
                      root-zig
                      :env zig-env)]
        (if-not (zero? (:exit r1))
          {:ok false :stage :zig-build-obj :error (str/trim (str (:err r1) (:out r1)))}
          (let [r2 (sh/sh zig "cc" opt-flag "-c" before-bc
                          "-fsave-optimization-record"
                          (str "-foptimization-record-file=" remarks-yaml)
                          "-o" opt-o
                          :env zig-env)
                r3 (sh/sh zig "cc" opt-flag "-S" "-emit-llvm" before-bc "-o" after-ll
                          :env zig-env)]
            (if-not (and (zero? (:exit r2)) (zero? (:exit r3)))
              {:ok false :stage :zig-cc
               :error (str/trim (str (:err r2) "\n" (:err r3)))}
              (let [z->name (into {}
                                  (concat
                                   (for [f (:fns chk)] [(:z f) (:name f)])
                                   (for [f (if (map? (:imported-fns chk))
                                             (vals (:imported-fns chk))
                                             (:imported-fns chk))]
                                     [(:z f) (:name f)])))
                    ir-before-raw (parse-llvm-ir-counts (slurp before-ll))
                    ir-after-raw (parse-llvm-ir-counts (slurp after-ll))
                    sym-sizes-raw (or (parse-elf64-sym-sizes (fs/read-all-bytes opt-o)) {})
                    lookup-z (fn [m z]
                               (or (get m z)
                                   (some (fn [[k v]] (when (sym-matches-z? k z) v)) m)))
                    ir-before-by-name (into {}
                                            (keep (fn [f]
                                                    (when-let [n (lookup-z ir-before-raw (:z f))]
                                                      [(:name f) n]))
                                                  (:fns chk)))
                    remarks (when (fs/regular-file? remarks-yaml)
                              (parse-opt-remarks (slurp remarks-yaml)))
                    rem-by-fn (summarize-remarks remarks z->name ir-before-by-name)
                    fn-facts (into {}
                                   (for [f (:fns chk)
                                         :let [nm (:name f)
                                               z (:z f)
                                               rm (get rem-by-fn nm)]]
                                     [nm {:ir-before (or (lookup-z ir-before-raw z) 0)
                                          :ir-after (or (lookup-z ir-after-raw z) 0)
                                          :code-bytes (or (lookup-z sym-sizes-raw z) 0)
                                          :inlined (or (:inlined rm) [])
                                          :not-inlined (or (:not-inlined rm) [])
                                          :loops (or (:loops rm) [])}]))]
                {:ok true :mode mode :fns fn-facts})))))
      (catch Exception x
        {:ok false :stage :exception :error (ex-message x)})
      (finally
        (fs/delete-tree stage)))))

;; ---------------------------------------------------------------------------
;; 6. Canonical facts document & JSON serialization (malm-facts/1)
;; ---------------------------------------------------------------------------

(defn- effect->json [eff]
  (if (:present eff)
    (array-map
     "present" true
     "direct" (boolean (:direct eff))
     "witness" (vec (:witness eff))
     "reason" (:reason eff))
    (array-map "present" false)))

(defn- effects->json [effs]
  (array-map
   "may_throw" (effect->json (:may-throw effs))
   "may_trap" (effect->json (:may-trap effs))
   "may_error" (effect->json (:may-error effs))
   "allocates" (effect->json (:allocates effs))
   "mutates" (effect->json (:mutates effs))
   "syscall" (effect->json (:syscall effs))
   "extern_call" (effect->json (:extern-call effs))))

(defn build-facts
  "Build the canonical malm-facts/1 document (EDN map with snake_case JSON keys
  for direct JSON serialization as well as Clojure inspection)."
  [file chk & [{:keys [mode verify codegen]}]]
  (let [eff-map (analyze-effects chk)
        imp-fns (if (map? (:imported-fns chk)) (vals (:imported-fns chk)) (:imported-fns chk))
        imported-names (set (map :name imp-fns))
        imported-aliases (set (keep #(when (:abs %) (:alias %)) (:imports chk)))
        cg-ok? (boolean (:ok codegen))
        cg-fns (:fns codegen)]
    (array-map
     "schema" schema
     "file" file
     "mode" (or mode (:mode codegen) "static")
     "codegen" cg-ok?
     "functions"
     (vec
      (for [f (:fns chk)
            :let [nm (:name f)
                  cg (get cg-fns nm)
                  effs (get eff-map nm)
                  vst (get verify nm)
                  calls (direct-call-names f imported-aliases imported-names)]]
        (array-map
         "name" nm
         "pub" (boolean (:pub f))
         "ir_before" (when cg (:ir-before cg))
         "ir_after" (when cg (:ir-after cg))
         "code_bytes" (when cg (:code-bytes cg))
         "calls" calls
         "inlined" (vec (or (:inlined cg) []))
         "not_inlined" (vec (or (:not-inlined cg) []))
         "loops" (vec (or (:loops cg) []))
         "effects" (effects->json effs)
         "verify" (when vst (name vst))
         "proved_trap_free" (= :proved vst)))))))

(defn write-facts-json!
  "Write malm-facts/1 JSON to out-path, creating parent directories if needed."
  [out-path facts-doc]
  (when-let [p (fs/parent out-path)]
    (fs/create-dirs p))
  (spit out-path (str (json/generate-string facts-doc {:pretty true}) "\n"))
  out-path)

;; ---------------------------------------------------------------------------
;; 7. factd / virke.facts publishing via snabb.facts
;; ---------------------------------------------------------------------------

(defn- facts-fn [sym]
  (some-> (find-ns 'snabb.facts) (ns-resolve sym)))

(defn facts-datoms
  "Convert a malm-facts/1 document into a vector of virke.facts datom maps
  ready for snabb.facts/emit-sync! or ring-push!.
  eid-fn takes (ns-str key-str) -> u64 entity id."
  [facts-doc eid-fn now-ns]
  (let [file (get facts-doc "file")
        mode (get facts-doc "mode")]
    (vec
     (mapcat
      (fn [f]
        (let [nm (get f "name")
              eid (eid-fn "malm/fn" (str file "::" nm))
              effs (get f "effects")
              inlined (get f "inlined")
              not-inlined (get f "not_inlined")
              loops (get f "loops")
              v-loops (count (filter #(= "vectorized" (:status %)) loops))
              nv-loops (count (filter #(= "not_vectorized" (:status %)) loops))
              base (fn [a v] {:e eid :a a :v v :t now-ns :producer malm-producer-id})]
          (cond-> [(base :malm/file file)
                   (base :malm/fn nm)
                   (base :malm/mode mode)
                   (base :malm/may-throw (boolean (get-in effs ["may_throw" "present"])))
                   (base :malm/may-trap (boolean (get-in effs ["may_trap" "present"])))
                   (base :malm/may-error (boolean (get-in effs ["may_error" "present"])))
                   (base :malm/allocates (boolean (get-in effs ["allocates" "present"])))
                   (base :malm/mutates (boolean (get-in effs ["mutates" "present"])))
                   (base :malm/syscall (boolean (get-in effs ["syscall" "present"])))
                   (base :malm/effect-witnesses
                         (into {} (for [[k v] effs :when (get v "present")]
                                    [(keyword k) {:direct (get v "direct")
                                                  :witness (get v "witness")
                                                  :reason (get v "reason")}])))]
            (some? (get f "ir_before")) (conj (base :malm/ir-before (long (get f "ir_before"))))
            (some? (get f "ir_after")) (conj (base :malm/ir-after (long (get f "ir_after"))))
            (some? (get f "code_bytes")) (conj (base :malm/code-bytes (long (get f "code_bytes"))))
            (get facts-doc "codegen")
            (into [(base :malm/inlined-count (long (reduce + 0 (map #(or (:count %) 1) inlined))))
                   (base :malm/not-inlined-count (long (reduce + 0 (map #(or (:count %) 1) not-inlined))))
                   (base :malm/inlined (vec inlined))
                   (base :malm/not-inlined (vec not-inlined))
                   (base :malm/loops-vectorized (long v-loops))
                   (base :malm/loops-not-vectorized (long nv-loops))
                   (base :malm/loops (vec loops))])
            (some? (get f "verify"))
            (conj (base :malm/verify (get f "verify"))))))
      (get facts-doc "functions")))))

(defn equiv-datoms
  "Datoms for one `malm equiv` result map (see equiv/prove-equiv)."
  [r eid-fn now-ns old-fn new-fn]
  (let [eid (eid-fn "malm/equiv" (str (:old-file r) "::" old-fn "->" (:new-file r) "::" new-fn))
        stats (merge (select-keys r [:z3-ms :total-ms :rlimit-count]) (:stats r))]
    (vec (for [[a v] {:malm.equiv/status (:status r)
                      :malm.equiv/proof-scope (:proof-scope r)
                      :malm.equiv/unconditional? (boolean (:unconditional? r))
                      :malm.equiv/kind (:kind r)
                      :malm.equiv/z3-ms (:z3-ms stats)
                      :malm.equiv/total-ms (:total-ms stats)
                      :malm.equiv/rlimit-count (:rlimit-count stats)
                      :malm.equiv/old (str (:old-file r) "::" old-fn)
                      :malm.equiv/new (str (:new-file r) "::" new-fn)}
                 :when (some? v)]
           {:e eid :a a :v v :t now-ns :producer malm-producer-id}))))

(defn publish-equiv!
  "Publish a `malm equiv` outcome to factd; best-effort, never throws."
  [r old-fn new-fn]
  (if (or (nil? (facts-fn 'emit-sync!)) (= "1" (System/getenv "VIRKE_FACTS_DISABLE")))
    {:ok false :reason :unavailable}
    (try
      (let [ds (equiv-datoms r (facts-fn 'entity-id) (* (System/currentTimeMillis) 1000000) old-fn new-fn)]
        {:ok true :tx-seq ((facts-fn 'emit-sync!) ds) :datoms (count ds)})
      (catch Throwable t {:ok false :reason :emit-failed :error (or (ex-message t) (str t))}))))

(defn publish-facts!
  "Publish per-function compiler facts to factd via snabb.facts/emit-sync!.
  Respects VIRKE_FACTS_DISABLE=1 unless an explicit :sock is provided.
  Returns {:ok true :tx-seq N :datoms M} or {:ok false :reason ...}."
  [facts-doc & [{:keys [sock now-ns]}]]
  (cond
    (and (nil? sock) (= "1" (System/getenv "VIRKE_FACTS_DISABLE")))
    {:ok false :reason :disabled}

    (nil? (facts-fn 'emit-sync!))
    {:ok false :reason :snabb-facts-unavailable}

    :else
    (try
      (let [eid-fn (facts-fn 'entity-id)
            emit-sync! (facts-fn 'emit-sync!)
            t-ns (long (or now-ns (* (System/currentTimeMillis) 1000000)))
            datoms (facts-datoms facts-doc eid-fn t-ns)]
        (if (empty? datoms)
          {:ok true :datoms 0}
          (let [tx (if sock (emit-sync! sock datoms) (emit-sync! datoms))]
            {:ok true :tx-seq tx :datoms (count datoms)})))
      (catch Throwable t
        {:ok false :reason :emit-failed :error (or (ex-message t) (str t))}))))
