;; SVETS Prototype A — Proof-Carrying Malm -> eBPF ELF64 (EM_BPF) Compiler.
;;
;; Pipeline:
;;   select_cpu.malm
;;     -> malm.core/checked-library (bidirectional type check + AST)
;;     -> malm.smt/verify-program   (Z3 SMT-LIB2 verification; fail-closed!)
;;     -> helper inlining           (DAG call expansion -> zero BPF subprog calls)
;;     -> direct eBPF bytecode gen  (RFC 9669 struct bpf_insn, DAG CFG, no loops)
;;     -> ELF64 EM_BPF writer       (.text, license, .note.svets.proof, .symtab)
;;     -> malm.interp oracle dump   (reference vectors for differential BPF VM testing)

(ns malm-bpf
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [clojure.string :as str]
            [malm.check :as c]
            [malm.core :as m]
            [malm.interp :as interp]
            [malm.smt :as smt])
  (:import (java.security MessageDigest)))

;; ---------------------------------------------------------------------------
;; eBPF ISA Constants (RFC 9669 / Linux include/uapi/linux/bpf.h)
;; ---------------------------------------------------------------------------
(def BPF_LD    0x00)
(def BPF_LDX   0x01)
(def BPF_STX   0x03)
(def BPF_ALU   0x04)
(def BPF_JMP   0x05)
(def BPF_JMP32 0x06)
(def BPF_ALU64 0x07)

(def BPF_DW    0x18)
(def BPF_IMM   0x00)
(def BPF_MEM   0x60)

(def BPF_K     0x00)
(def BPF_X     0x08)

(def BPF_ADD   0x00)
(def BPF_SUB   0x10)
(def BPF_MUL   0x20)
(def BPF_DIV   0x30)
(def BPF_OR    0x40)
(def BPF_AND   0x50)
(def BPF_LSH   0x60)
(def BPF_RSH   0x70)
(def BPF_NEG   0x80)
(def BPF_MOD   0x90)
(def BPF_XOR   0xa0)
(def BPF_MOV   0xb0)
(def BPF_ARSH  0xc0)

(def BPF_JA    0x00)
(def BPF_JEQ   0x10)
(def BPF_JGT   0x20)
(def BPF_JGE   0x30)
(def BPF_JNE   0x50)
(def BPF_JSGT  0x60)
(def BPF_JSGE  0x70)
(def BPF_EXIT  0x90)
(def BPF_JLT   0xa0)
(def BPF_JLE   0xb0)
(def BPF_JSLT  0xc0)
(def BPF_JSLE  0xd0)

;; Register roles:
;;   r0      = evaluation accumulator / return value
;;   r1..r5  = incoming args (copied to frame slots on entry), scratch during expr eval
;;   r6..r9  = callee-saved scratch (r6 = left operand temp, r7 = right operand temp)
;;   r10     = read-only stack frame pointer (locals stored at [r10 - 8*k])

(defn insn
  ([op dst src off imm] {:op op :dst dst :src src :off off :imm imm})
  ([op dst src imm]     {:op op :dst dst :src src :off 0   :imm imm}))

(defn encode-insn [{:keys [op dst src off imm]}]
  ;; struct bpf_insn (8 bytes, little-endian):
  ;;   u8 code; u8 dst_reg:4, src_reg:4; s16 off; s32 imm;
  (let [regs (bit-or (bit-and dst 0x0f) (bit-shift-left (bit-and src 0x0f) 4))
        o (bit-and off 0xffff)
        i (bit-and imm 0xffffffff)]
    [(bit-and op 0xff)
     regs
     (bit-and o 0xff)
     (bit-and (unsigned-bit-shift-right o 8) 0xff)
     (bit-and i 0xff)
     (bit-and (unsigned-bit-shift-right i 8) 0xff)
     (bit-and (unsigned-bit-shift-right i 16) 0xff)
     (bit-and (unsigned-bit-shift-right i 24) 0xff)]))

;; ---------------------------------------------------------------------------
;; Helper Inlining (pure DAG specialization, renaming locals uniquely)
;; ---------------------------------------------------------------------------
(def inline-counter (atom 0))

(defn alpha-rename [e subst]
  (case (:op e)
    :lit e
    :local (if-let [nz (get subst (:z e))] (assoc e :z nz) e)
    :as (update e :e alpha-rename subst)
    :prim (update e :args #(mapv (fn [a] (alpha-rename a subst)) %))
    :if (-> e
            (update :c alpha-rename subst)
            (update :a alpha-rename subst)
            (update :b alpha-rename subst))
    :let (let [[new-subst new-binds]
               (reduce (fn [[s bs] [z ty init]]
                         (let [init' (alpha-rename init s)
                               nz (str z "_in" (swap! inline-counter inc))]
                           [(assoc s z nz) (conj bs [nz ty init'])]))
                       [subst []]
                       (:binds e))]
           (assoc e :binds new-binds :body (alpha-rename (:body e) new-subst)))
    :call (update e :args #(mapv (fn [a] (alpha-rename a subst)) %))
    (throw (ex-info (str "alpha-rename: unsupported op " (:op e)) {:op (:op e)}))))

(defn inline-calls [fn-map e]
  (case (:op e)
    :lit e
    :local e
    :as (update e :e #(inline-calls fn-map %))
    :prim (update e :args #(mapv (fn [a] (inline-calls fn-map a)) %))
    :if (-> e
            (update :c #(inline-calls fn-map %))
            (update :a #(inline-calls fn-map %))
            (update :b #(inline-calls fn-map %)))
    :let (assoc e
                :binds (mapv (fn [[z ty init]] [z ty (inline-calls fn-map init)]) (:binds e))
                :body (inline-calls fn-map (:body e)))
    :call (let [callee (get fn-map (:fn e))
                _ (when-not callee (throw (ex-info (str "unknown callee: " (:fn e)) {:fn (:fn e)})))
                args' (mapv #(inline-calls fn-map %) (:args e))
                ;; Bind formal params via fresh :let bindings
                [subst binds]
                (reduce (fn [[s bs] [[pz pty _] arg]]
                          (let [nz (str pz "_arg" (swap! inline-counter inc))]
                            [(assoc s pz nz) (conj bs [nz pty arg])]))
                        [{} []]
                        (map vector (:params callee) args'))
                body' (inline-calls fn-map (alpha-rename (:body callee) subst))]
            {:op :let :binds binds :body body' :ty (:ty e)})
    (throw (ex-info (str "inline-calls: unsupported op " (:op e)) {:op (:op e)}))))

;; ---------------------------------------------------------------------------
;; Malm Typed AST -> eBPF Instruction Sequence (Strict Forward-Only DAG CFG)
;; ---------------------------------------------------------------------------
(defn ty-32? [ty] (#{:u32 :i32 :u16 :i16 :u8 :i8 :bool} ty))
(defn ty-signed? [ty] (#{:i64 :i32 :i16 :i8} ty))

(defn new-ctx []
  {:code (atom [])
   :slots (atom {})   ;; local z -> negative stack offset from r10
   :next-slot (atom -8)
   :temp-depth (atom 0)
   :max-stack (atom 0)})

(defn emit! [ctx i]
  (let [idx (count @(:code ctx))]
    (swap! (:code ctx) conj i)
    idx))

(defn patch-off! [ctx idx target-idx]
  (let [off (- target-idx idx 1)]
    (when (neg? off)
      (throw (ex-info "INVARIANT VIOLATION: backward jump attempted in DAG BPF emitter"
                      {:idx idx :target target-idx})))
    (swap! (:code ctx) assoc-in [idx :off] off)))

(defn alloc-slot! [ctx z]
  (let [off @(:next-slot ctx)]
    (swap! (:next-slot ctx) - 8)
    (swap! (:slots ctx) assoc z off)
    (swap! (:max-stack ctx) max (- off))
    (when (> (- off) 512)
      (throw (ex-info "BPF stack limit (512B) exceeded" {:used (- off)})))
    off))

(defn push-temp! [ctx reg]
  ;; Allocate a transient stack slot; caller MUST call pop-temp! after reloading.
  (let [off @(:next-slot ctx)]
    (swap! (:next-slot ctx) - 8)
    (swap! (:max-stack ctx) max (- off))
    (when (> (- off) 512)
      (throw (ex-info "BPF stack limit (512B) exceeded" {:used (- off)})))
    (emit! ctx (insn (bit-or BPF_STX BPF_DW BPF_MEM) 10 reg off 0))
    off))

(defn pop-temp! [ctx]
  (swap! (:next-slot ctx) + 8))

(defn load-slot! [ctx dst off]
  (emit! ctx (insn (bit-or BPF_LDX BPF_DW BPF_MEM) dst 10 off 0)))

(defn store-slot! [ctx off src]
  (emit! ctx (insn (bit-or BPF_STX BPF_DW BPF_MEM) 10 src off 0)))

(defn emit-imm! [ctx dst v ty]
  (let [v (long v)]
    (if (and (>= v -2147483648) (<= v 2147483647))
      (if (ty-32? ty)
        (emit! ctx (insn (bit-or BPF_ALU BPF_MOV BPF_K) dst 0 (int v)))
        (emit! ctx (insn (bit-or BPF_ALU64 BPF_MOV BPF_K) dst 0 (int v))))
      ;; Wide 64-bit immediate (2-slot BPF_LD | BPF_DW | BPF_IMM = 0x18)
      (let [lo (unchecked-int (bit-and v 0xffffffff))
            hi (unchecked-int (unsigned-bit-shift-right v 32))]
        (emit! ctx (insn (bit-or BPF_LD BPF_DW BPF_IMM) dst 0 0 lo))
        (emit! ctx (insn 0 0 0 0 hi))))))

(declare compile-expr!)

(defn cmp-opcode [f signed?]
  (case f
    "="    BPF_JEQ
    "not=" BPF_JNE
    "<"    (if signed? BPF_JSLT BPF_JLT)
    "<="   (if signed? BPF_JSLE BPF_JLE)
    ">"    (if signed? BPF_JSGT BPF_JGT)
    ">="   (if signed? BPF_JSGE BPF_JGE)))

(defn compile-expr!
  "Emits eBPF instructions computing expression e into register r0."
  [ctx e]
  (case (:op e)
    :lit
    (let [v (if (= :bool (:ty e)) (if (:v e) 1 0) (:v e))]
      (emit-imm! ctx 0 v (:ty e)))

    :local
    (let [off (get @(:slots ctx) (:z e))]
      (when-not off (throw (ex-info (str "unbound local: " (:z e)) {:z (:z e)})))
      (load-slot! ctx 0 off))

    :as
    (let [src-e (:e e)
          from-ty (:ty src-e)
          to-ty (:ty e)]
      (compile-expr! ctx src-e)
      (cond
        ;; Truncating to 32-bit unsigned/signed: MOV32 zero-extends to 64-bit in BPF
        (and (ty-32? to-ty) (not (ty-signed? to-ty)))
        (emit! ctx (insn (bit-or BPF_ALU BPF_MOV BPF_X) 0 0 0))

        ;; Cast to i32: keep low 32 bits sign-extended in 64-bit register for clean i32 ops
        (= to-ty :i32)
        (do (emit! ctx (insn (bit-or BPF_ALU64 BPF_LSH BPF_K) 0 0 32))
            (emit! ctx (insn (bit-or BPF_ALU64 BPF_ARSH BPF_K) 0 0 32)))

        ;; Zero-extend u32 -> u64 / i64
        (and (= from-ty :u32) (#{:u64 :i64} to-ty))
        (emit! ctx (insn (bit-or BPF_ALU BPF_MOV BPF_X) 0 0 0))

        ;; Sign-extend i32 -> i64 / u64
        (and (= from-ty :i32) (#{:u64 :i64} to-ty))
        (do (emit! ctx (insn (bit-or BPF_ALU64 BPF_LSH BPF_K) 0 0 32))
            (emit! ctx (insn (bit-or BPF_ALU64 BPF_ARSH BPF_K) 0 0 32)))

        :else nil))

    :let
    (let [saved-slot @(:next-slot ctx)
          saved-map  @(:slots ctx)]
      (doseq [[z _ty init] (:binds e)]
        (compile-expr! ctx init)
        (let [off (alloc-slot! ctx z)]
          (store-slot! ctx off 0)))
      (compile-expr! ctx (:body e))
      (reset! (:next-slot ctx) saved-slot)
      (reset! (:slots ctx) saved-map))

    :if
    (do (compile-expr! ctx (:c e))
        (let [j-else (emit! ctx (insn (bit-or BPF_JMP BPF_JEQ BPF_K) 0 0 0 0))]
          (compile-expr! ctx (:a e))
          (let [j-end (emit! ctx (insn (bit-or BPF_JMP BPF_JA BPF_K) 0 0 0 0))
                else-pc (count @(:code ctx))]
            (patch-off! ctx j-else else-pc)
            (compile-expr! ctx (:b e))
            (patch-off! ctx j-end (count @(:code ctx))))))

    :prim
    (let [f (:f e)
          args (:args e)]
      (case f
        "not"
        (do (compile-expr! ctx (first args))
            (emit! ctx (insn (bit-or BPF_ALU64 BPF_XOR BPF_K) 0 0 1)))

        "and"
        (let [[a b] args]
          (compile-expr! ctx a)
          (let [j-false (emit! ctx (insn (bit-or BPF_JMP BPF_JEQ BPF_K) 0 0 0 0))]
            (compile-expr! ctx b)
            (let [j-end (emit! ctx (insn (bit-or BPF_JMP BPF_JA BPF_K) 0 0 0 0))
                  false-pc (count @(:code ctx))]
              (patch-off! ctx j-false false-pc)
              (emit! ctx (insn (bit-or BPF_ALU64 BPF_MOV BPF_K) 0 0 0))
              (patch-off! ctx j-end (count @(:code ctx))))))

        "or"
        (let [[a b] args]
          (compile-expr! ctx a)
          (let [j-true (emit! ctx (insn (bit-or BPF_JMP BPF_JNE BPF_K) 0 0 0 0))]
            (compile-expr! ctx b)
            (let [j-end (emit! ctx (insn (bit-or BPF_JMP BPF_JA BPF_K) 0 0 0 0))
                  true-pc (count @(:code ctx))]
              (patch-off! ctx j-true true-pc)
              (emit! ctx (insn (bit-or BPF_ALU64 BPF_MOV BPF_K) 0 0 1))
              (patch-off! ctx j-end (count @(:code ctx))))))

        ("=" "not=" "<" "<=" ">" ">=")
        (let [[a b] args
              aty (:ty a)
              cls (if (ty-32? aty) BPF_JMP32 BPF_JMP)
              jop (cmp-opcode f (ty-signed? aty))]
          (compile-expr! ctx a)
          (if (and (= :lit (:op b))
                   (>= (long (:v b)) -2147483648)
                   (<= (long (:v b)) 2147483647))
            ;; Immediate comparison fast-path: zero stack spill!
            (let [j-true (emit! ctx (insn (bit-or cls jop BPF_K) 0 0 0 (int (:v b))))]
              (emit! ctx (insn (bit-or BPF_ALU64 BPF_MOV BPF_K) 0 0 0))
              (let [j-end (emit! ctx (insn (bit-or BPF_JMP BPF_JA BPF_K) 0 0 0 0))
                    true-pc (count @(:code ctx))]
                (patch-off! ctx j-true true-pc)
                (emit! ctx (insn (bit-or BPF_ALU64 BPF_MOV BPF_K) 0 0 1))
                (patch-off! ctx j-end (count @(:code ctx)))))
            (let [a-slot (push-temp! ctx 0)]
              (compile-expr! ctx b)
              (emit! ctx (insn (bit-or BPF_ALU64 BPF_MOV BPF_X) 1 0 0))
              (load-slot! ctx 0 a-slot)
              (pop-temp! ctx)
              (let [j-true (emit! ctx (insn (bit-or cls jop BPF_X) 0 1 0 0))]
                (emit! ctx (insn (bit-or BPF_ALU64 BPF_MOV BPF_K) 0 0 0))
                (let [j-end (emit! ctx (insn (bit-or BPF_JMP BPF_JA BPF_K) 0 0 0 0))
                      true-pc (count @(:code ctx))]
                  (patch-off! ctx j-true true-pc)
                  (emit! ctx (insn (bit-or BPF_ALU64 BPF_MOV BPF_K) 0 0 1))
                  (patch-off! ctx j-end (count @(:code ctx))))))))

        ;; Binary arithmetic & bitwise ops
        (let [[a b] args
              ty (:ty e)
              alu (if (ty-32? ty) BPF_ALU BPF_ALU64)
              bop (case f
                    ("+" "+%") BPF_ADD
                    ("-" "-%") BPF_SUB
                    ("*" "*%") BPF_MUL
                    ("/" "quot") BPF_DIV
                    "rem" BPF_MOD
                    "bit-and" BPF_AND
                    "bit-or"  BPF_OR
                    "bit-xor" BPF_XOR
                    "shl"     BPF_LSH
                    "shr"     (if (ty-signed? ty) BPF_ARSH BPF_RSH)
                    (throw (ex-info (str "unsupported prim: " f) {:f f})))]
          (compile-expr! ctx a)
          (if (and (= :lit (:op b))
                   (>= (long (:v b)) -2147483648)
                   (<= (long (:v b)) 2147483647))
            ;; Immediate fast path!
            (emit! ctx (insn (bit-or alu bop BPF_K) 0 0 (int (:v b))))
            (let [a-slot (push-temp! ctx 0)]
              (compile-expr! ctx b)
              (emit! ctx (insn (bit-or BPF_ALU64 BPF_MOV BPF_X) 1 0 0))
              (load-slot! ctx 0 a-slot)
              (pop-temp! ctx)
              (emit! ctx (insn (bit-or alu bop BPF_X) 0 1 0))))
          ;; If signed i32 result, sign-extend r0 so downstream 64-bit checks stay exact
          (when (= ty :i32)
            (emit! ctx (insn (bit-or BPF_ALU64 BPF_LSH BPF_K) 0 0 32))
            (emit! ctx (insn (bit-or BPF_ALU64 BPF_ARSH BPF_K) 0 0 32))))))

    (throw (ex-info (str "compile-expr!: unsupported AST op " (:op e)) {:op (:op e)}))))

(defn compile-fn [fn-map f]
  (when (> (count (:params f)) 5)
    (throw (ex-info "eBPF ABI supports at most 5 scalar arguments (r1..r5)" {:fn (:name f)})))
  (let [ctx (new-ctx)
        body' (inline-calls fn-map (:body f))]
    ;; Prologue: spill incoming r1..rN to stack frame slots
    (doseq [[idx [pz _pty _]] (map-indexed vector (:params f))]
      (let [off (alloc-slot! ctx pz)]
        (store-slot! ctx off (inc idx))))
    (compile-expr! ctx body')
    (emit! ctx (insn (bit-or BPF_JMP BPF_EXIT) 0 0 0))
    {:name (str/replace (:name f) "-" "_")
     :malm-name (:name f)
     :insns @(:code ctx)
     :bytes (vec (mapcat encode-insn @(:code ctx)))
     :stack-used @(:max-stack ctx)}))

;; ---------------------------------------------------------------------------
;; Standards-Compliant ELF64 Little-Endian EM_BPF (247) Object Writer
;; ---------------------------------------------------------------------------
(defn u16-le [v] [(bit-and v 0xff) (bit-and (unsigned-bit-shift-right v 8) 0xff)])
(defn u32-le [v]
  [(bit-and v 0xff)
   (bit-and (unsigned-bit-shift-right v 8) 0xff)
   (bit-and (unsigned-bit-shift-right v 16) 0xff)
   (bit-and (unsigned-bit-shift-right v 24) 0xff)])
(defn u64-le [v]
  (concat (u32-le (bit-and v 0xffffffff))
          (u32-le (unsigned-bit-shift-right v 32))))

(defn str-bytes [^String s]
  (concat (map #(bit-and (int %) 0xff) s) [0]))

(defn align-up [n a]
  (let [r (mod n a)] (if (zero? r) n (+ n (- a r)))))

(defn build-strtab [strings]
  (loop [xs strings buf [0] offs {}]
    (if (empty? xs)
      {:bytes buf :offs offs}
      (let [s (first xs)]
        (recur (rest xs) (into buf (str-bytes s)) (assoc offs s (count buf)))))))

(defn sha256-hex [^String s]
  (let [md (MessageDigest/getInstance "SHA-256")
        bs (.digest md (.getBytes s "UTF-8"))]
    (apply str (map #(format "%02x" (bit-and % 0xff)) bs))))

(defn detect-z3-version [z3-path]
  (try
    (let [{:keys [exit out]} (proc/sh {:continue true} z3-path "--version")]
      (if (zero? exit)
        (or (second (re-find #"version\s+([0-9][0-9A-Za-z._-]*)" out))
            (str/trim out))
        "unknown"))
    (catch Exception _ "unknown")))

(defn build-elf-note
  "Build a standards-compliant ELF64 SHT_NOTE record (Elf64_Nhdr + 4-byte aligned name & desc)."
  [^String note-name ^String desc-str note-type]
  (let [name-bytes (vec (str-bytes note-name))
        desc-bytes (vec (str-bytes desc-str))
        pad4 (fn [bs] (let [r (mod (count bs) 4)]
                        (if (zero? r) bs (into bs (repeat (- 4 r) 0)))))]
    (vec (concat (u32-le (count name-bytes))
                 (u32-le (count desc-bytes))
                 (u32-le note-type)
                 (pad4 name-bytes)
                 (pad4 desc-bytes)))))

(defn build-elf64-bpf [compiled-fns proof-note-str]
  ;; Concatenate compiled functions in .text (8-byte aligned), record symbol offsets
  (let [[text-bytes fn-syms]
        (reduce (fn [[buf syms] cf]
                  (let [off (count buf)]
                    [(into buf (:bytes cf))
                     (conj syms {:name (:name cf) :off off :size (count (:bytes cf))})]))
                [[] []]
                compiled-fns)
        license-bytes (vec (str-bytes "GPL"))
        proof-bytes   (build-elf-note "SVETS" proof-note-str 1)
        ;; Section names
        shstr (build-strtab [".text" "license" ".note.svets.proof" ".symtab" ".strtab" ".shstrtab"])
        strtab (build-strtab (map :name fn-syms))
        ;; Build .symtab: symbol 0 (STN_UNDEF) + one STB_GLOBAL STT_FUNC per compiled fn
        ;; Elf64_Sym = 24 bytes: st_name(4), st_info(1), st_other(1), st_shndx(2), st_value(8), st_size(8)
        undef-sym (repeat 24 0)
        func-syms (mapcat (fn [{:keys [name off size]}]
                            (concat (u32-le (get-in strtab [:offs name]))
                                    [(bit-or (bit-shift-left 1 4) 2)] ;; STB_GLOBAL (1) | STT_FUNC (2)
                                    [0]
                                    (u16-le 1) ;; shndx = 1 (.text)
                                    (u64-le off)
                                    (u64-le size)))
                          fn-syms)
        symtab-bytes (vec (concat undef-sym func-syms))
        strtab-bytes (vec (:bytes strtab))
        shstr-bytes  (vec (:bytes shstr))
        ;; Layout after 64-byte Elf64_Ehdr
        off-text   64
        off-lic    (align-up (+ off-text (count text-bytes)) 8)
        off-proof  (align-up (+ off-lic (count license-bytes)) 8)
        off-symtab (align-up (+ off-proof (count proof-bytes)) 8)
        off-strtab (align-up (+ off-symtab (count symtab-bytes)) 8)
        off-shstr  (align-up (+ off-strtab (count strtab-bytes)) 8)
        off-shdrs  (align-up (+ off-shstr (count shstr-bytes)) 8)
        ;; Elf64_Ehdr (64 bytes)
        ehdr (concat
              [0x7f (int \E) (int \L) (int \F)
               2 1 1 0 0 0 0 0 0 0 0 0] ;; ELFCLASS64, ELFDATA2LSB, EV_CURRENT
              (u16-le 1)       ;; ET_REL
              (u16-le 247)     ;; EM_BPF
              (u32-le 1)       ;; EV_CURRENT
              (u64-le 0)       ;; e_entry
              (u64-le 0)       ;; e_phoff
              (u64-le off-shdrs) ;; e_shoff
              (u32-le 0)       ;; e_flags
              (u16-le 64)      ;; e_ehsize
              (u16-le 0)       ;; e_phentsize
              (u16-le 0)       ;; e_phnum
              (u16-le 64)      ;; e_shentsize
              (u16-le 7)       ;; e_shnum (NULL + 6 sections)
              (u16-le 6))      ;; e_shstrndx = 6 (.shstrtab)
        mk-shdr (fn [name-str sh-type sh-flags sh-offset sh-size sh-link sh-info sh-align sh-entsize]
                  (concat
                   (u32-le (if name-str (get-in shstr [:offs name-str]) 0))
                   (u32-le sh-type)
                   (u64-le sh-flags)
                   (u64-le 0) ;; sh_addr
                   (u64-le sh-offset)
                   (u64-le sh-size)
                   (u32-le sh-link)
                   (u32-le sh-info)
                   (u64-le sh-align)
                   (u64-le sh-entsize)))
        shdrs (concat
               (mk-shdr nil                0 0 0 0 0 0 0 0)                     ;; 0: SHT_NULL
               (mk-shdr ".text"            1 6 off-text (count text-bytes) 0 0 8 0) ;; 1: SHT_PROGBITS ALLOC|EXEC
               (mk-shdr "license"          1 3 off-lic (count license-bytes) 0 0 1 0) ;; 2: SHT_PROGBITS WRITE|ALLOC
               (mk-shdr ".note.svets.proof" 7 2 off-proof (count proof-bytes) 0 0 4 0) ;; 3: SHT_NOTE ALLOC
               (mk-shdr ".symtab"          2 0 off-symtab (count symtab-bytes) 5 1 8 24) ;; 4: SHT_SYMTAB link=.strtab info=1
               (mk-shdr ".strtab"          3 0 off-strtab (count strtab-bytes) 0 0 1 0) ;; 5: SHT_STRTAB
               (mk-shdr ".shstrtab"        3 0 off-shstr (count shstr-bytes) 0 0 1 0)) ;; 6: SHT_STRTAB
        pad-to (fn [cur target] (into cur (repeat (- target (count cur)) 0)))
        file-bytes (-> (vec ehdr)
                       (pad-to off-text)   (into text-bytes)
                       (pad-to off-lic)    (into license-bytes)
                       (pad-to off-proof)  (into proof-bytes)
                       (pad-to off-symtab) (into symtab-bytes)
                       (pad-to off-strtab) (into strtab-bytes)
                       (pad-to off-shstr)  (into shstr-bytes)
                       (pad-to off-shdrs)  (into shdrs))]
    (byte-array (map unchecked-byte file-bytes))))

;; ---------------------------------------------------------------------------
;; Main Driver: Verify with Z3, Compile to eBPF ELF, Emit Malm Reference Vectors
;; ---------------------------------------------------------------------------
(defn -main [& args]
  (let [src-path (or (first args) "select_cpu.malm")
        out-elf  (or (second args) "select_cpu.bpf.o")
        out-vec  (or (nth args 2 nil) "select_cpu_oracle.tsv")
        z3-path  (or (System/getenv "MALM_Z3") "/gnu/store/z58aam052rjj9fmzxq8rrfg1lhn3v1b5-z3-4.13.0/bin/z3")
        src-text (slurp src-path)
        t0       (System/nanoTime)
        prog     (m/checked-library src-text ".")
        t1       (System/nanoTime)
        verdicts (binding [smt/*z3-cmd* z3-path]
                   (smt/verify-program prog))
        t2       (System/nanoTime)]
    (println "==============================================================================")
    (println "SVETS Prototype A: Proof-Carrying Malm -> eBPF Compiler (EM_BPF ELF64)")
    (println "==============================================================================")
    (printf "Source: %s | Typecheck: %.2f ms | Z3 Verify: %.2f ms\n"
            src-path (/ (- t1 t0) 1e6) (/ (- t2 t1) 1e6))
    (doseq [v verdicts]
      (printf "  Z3 %-22s : %-8s (%d checks, %.2f ms)\n"
              (:fn v) (name (:status v)) (or (:checks v) 0) (double (or (:ms v) 0.0))))
    ;; Fail-closed PCC gate: refuse to emit eBPF unless EVERY function is :proved!
    (when-not (every? #(= :proved (:status %)) verdicts)
      (println "FATAL: Z3 proof obligation failed; refusing to emit eBPF bytecode.")
      (System/exit 1))

    (let [fn-map   (into {} (map (juxt :z identity) (:fns prog)))
          targets  (filter #(#{"j313-select-cpu" "j313-enqueue-dsq" "j313-cpuperf-scaled"} (:name %)) (:fns prog))
          src-base (str (fs/file-name src-path))
          src-hash (subs (sha256-hex src-text) 0 16)
          z3-ver   (detect-z3-version z3-path)
          t3       (System/nanoTime)
          compiled (mapv #(compile-fn fn-map %) targets)
          proof-cert (str "SVETS-PCC-v1;scope=MALM_SOURCE_ONLY;src=" src-base
                          ";src_sha256=" src-hash
                          ";z3=" z3-ver
                          ";status=ALL_PROVED;fns="
                          (str/join "," (map #(str (:fn %) ":" (or (:checks %) 0)) verdicts)))
          elf-bytes (build-elf64-bpf compiled proof-cert)
          t4       (System/nanoTime)]
      (fs/write-bytes out-elf elf-bytes)
      (let [t5 (System/nanoTime)]
        (printf "Codegen + ELF64 emit: %.2f ms | Total end-to-end (typecheck+Z3+emit+write): %.2f ms -> %s (%d bytes)\n"
                (/ (- t4 t3) 1e6) (/ (- t5 t0) 1e6) out-elf (alength elf-bytes)))
      (doseq [cf compiled]
        (printf "  BPF func %-22s : %3d insns (%4d bytes), stack=%3d B / 512 B\n"
                (:name cf) (count (:insns cf)) (count (:bytes cf)) (:stack-used cf)))

      ;; Generate differential oracle vectors using Malm's own reference interpreter
      (let [eval-fn (fn [fname arg-vals]
                      (let [f (first (filter #(= fname (:name %)) (:fns prog)))
                            call-prog (assoc prog :fns
                                             (conj (:fns prog)
                                                   {:name "main" :z "m_main_999" :params [] :ret (:ret f)
                                                    :body {:op :call :fn (:z f) :ty (:ret f)
                                                           :args (mapv (fn [[_ ty _] v] {:op :lit :v v :ty ty})
                                                                       (:params f) arg-vals)}}))]
                        (:value (interp/run call-prog))))
            sb (StringBuilder.)]
        ;; Exhaustive cls for j313_enqueue_dsq
        (doseq [cls (range 8)]
          (.append sb (format "j313_enqueue_dsq\t%d\t%d\n" cls (eval-fn "j313-enqueue-dsq" [cls]))))
        ;; Grid for j313_cpuperf_scaled including cap < 256 and asymmetric e_cap != p_cap
        (doseq [is-p [0 1]
                cls [0 2 3 4]
                [ec pc] [[0 0] [200 200] [512 512] [1024 1024] [128 640] [640 128] [1 1024] [1024 1]]
                util [0 100 400 900 1200]]
          (.append sb (format "j313_cpuperf_scaled\t%d,%d,%d,%d,%d\t%d\n"
                              is-p cls ec pc util
                              (eval-fn "j313-cpuperf-scaled" [is-p cls ec pc util]))))
        ;; Comprehensive edge + structured sweep for j313_select_cpu
        (doseq [cls [0 1 2 3 4]
                pol [0 1 2 3 4 5 6 7]
                prev [0 2 4 7]
                [idle allowed] [[0 255] [255 255] [15 255] [240 255] [6 6] [16 240] [130 134] [0 6] [32 255] [1 255]]]
          (.append sb (format "j313_select_cpu\t%d,%d,%d,%d,%d\t%d\n"
                              cls pol prev idle allowed
                              (eval-fn "j313-select-cpu" [cls pol prev idle allowed]))))
        (spit out-vec (.toString sb))
        (println (str "Differential oracle vectors written: " out-vec " (" (count (str/split-lines (.toString sb))) " test cases)"))))))

(apply -main *command-line-args*)
