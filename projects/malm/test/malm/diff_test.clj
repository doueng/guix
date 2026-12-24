;; Promise: a program the checker accepts compiles under Zig, and the native
;; binary computes what the reference interpreter says the program means:
;; the same value, or the same trap (overflow, division by zero, a cast that
;; does not fit) in Zig's safe mode. In fast mode a program that does not trap
;; gives the same value. A program the checker rejects gets a Malm error,
;; never a crash.
;; Oracle: malm.interp, written from the language rules (differential).
;; One trial is a batch of programs compiled into one binary per mode, and
;; each case runs in its own process. Soak: MALM_PROPS=full snabb test.
(ns malm.diff-test
  (:require [clojure.java.shell :as sh]
            [clojure.string :as str]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [malm.check :as c]
            [malm.core :as m]
            [malm.emit :as e]
            [malm.corpus :as corpus]
            [malm.gen :as g]
            [malm.props :as props]
            [malm.zig :as z]))

(defn observe
  "Reach claims at the arithmetic boundaries where Malm's meaning and Zig's
  lowering can part (T500), at the optional and slice steps where they
  branch or trap (M3), at a break out of an expression (T512), and at
  allocation, a write to a buf, free! and a call of a generic's defn from
  outside it (T518): each marks the precondition, never the bug."
  [f t a b]
  (case f
    ("as" "trunc")
    (let [[lo hi] (c/int-range b)]
      (props/reached! :cast-from-min (and (c/signed? b) (= a lo)))
      (props/reached! :cast-from-max (= a hi)))
    "or-else" (props/reached! (if (nil? a) :or-else-fallback-runs :or-else-value))
    "if-some" (props/reached! (if (nil? a) :if-some-nil :if-some-bound))
    "subslice" (let [[lo hi] a] (props/reached! :subslice-bounds-trap (not (<= 0 lo hi b))))
    "sget" (props/reached! (if (< -1 a b) :slice-read :slice-index-trap))
    ;; a break that leaves an expression, not only a block, ran
    "break" (props/reached! :break-in-expression a)
    ;; G/f from outside G: its parameters inferred from expected types
    "call" (props/reached! :generic-call (str/includes? a "/"))
    ;; the interpreter's alloc never gives nil: the native one must not either
    "alloc" (props/reached! (if (pos? a) :alloc-nil-never :alloc-empty))
    "buf-set" (props/reached! :buf-write)
    ;; freeing no elements does nothing, as Zig's Allocator.free
    "free!" (props/reached! (if (zero? a) :free-empty :free-full))
    (let [[lo hi] (c/int-range t)
          s? (c/signed? t)
          pair? (fn [x y] (or (and (= a x) (= b y)) (and (= a y) (= b x))))]
      (props/reached! :rem-mixed-signs (and (= "rem" f) (not (zero? b)) (not (zero? (rem a b))) (not= (neg? a) (neg? b))))
      (props/reached! :rem-min-neg1 (and (= "rem" f) s? (= a lo) (= b -1)))
      (props/reached! :quot-min-neg1 (and (= "quot" f) s? (= a lo) (= b -1)))
      (props/reached! :mul-min-neg1 (and (#{"*" "*%"} f) s? (pair? lo -1)))
      (props/reached! :add-max-1 (and (#{"+" "+%"} f) (pair? hi 1)))
      (props/reached! :sub-min-1 (and (#{"-" "-%"} f) (= a lo) (= b 1)))
      (props/reached! :bit-op-extremes (and (#{"bit-and" "bit-or" "bit-xor"} f) (#{lo hi} a) (#{lo hi} b))))))

(defn classify
  "{:rejected code}, {:checked typed :expect outcome}, or {:crash msg}."
  [text]
  (try
    (let [t (m/checked text)]
      {:checked t :expect (let [r (binding [malm.interp/*observe* observe] (malm.interp/run t))]
                            (if (:trap r) r {:value (str (:value r))}))})
    (catch clojure.lang.ExceptionInfo x
      (if-let [code (:malm/error (ex-data x))]
        (try
          (let [msg (m/explain "gen.malm" text x)]
            (if (and (string? msg) (seq msg))
              {:rejected code}
              {:crash (str "empty explain for " code)}))
          (catch Throwable t {:crash (str "explain crashed: " t)}))
        {:crash (ex-message x)}))
    (catch Exception x {:crash (str x)})))

(defn nodes [e] (cons e (mapcat nodes (malm.emit/children e))))

(defn break-out-of-loop?
  "Some loop in the tree breaks to a block outside it."
  [t]
  (some (fn [f]
          (some (fn [lp] (let [inner (set (keep :label (filter #(= :block (:op %)) (nodes lp))))]
                           (some #(and (= :break (:op %)) (not (inner (:label %)))) (nodes lp))))
                (filter #(= :loop (:op %)) (nodes (:body f)))))
        (:fns t)))

(defn case-at-line
  "Index of the case whose struct holds line n of the batch source."
  [src n]
  (let [starts (keep-indexed (fn [i l] (when (str/starts-with? l "const c") i)) (str/split-lines src))]
    (dec (count (filter #(< % n) starts)))))

(defn run-batch
  "nil when every case agrees, else a map saying what broke."
  [texts]
  (let [cs (mapv classify texts)
        crash (first (filter :crash cs))
        ok (vec (keep-indexed (fn [i c] (when (:checked c) (assoc c :text (texts i)))) cs))]
    (doseq [c cs]
      (props/reached! :rejected (:rejected c))
      (when-let [x (:expect c)] (props/reached! (or (:trap x) :value)))
      (when (:checked c)
        (props/reached! :break-out-of-loop (break-out-of-loop? (:checked c)))
        (props/reached! :set (some #(= :set (:op %)) (mapcat (comp nodes :body) (:fns (:checked c)))))
        ;; a write in a later operand: the case emit/hoist exists for
        (props/reached! :set-in-later-operand
                        (some #(and (#{:prim :call :aget :aset :struct-lit} (:op %))
                                    (some malm.emit/mutates? (rest (malm.emit/children %))))
                              (mapcat (comp nodes :body) (:fns (:checked c)))))
        (props/reached! :set-in-loop
                        (some #(and (= :loop (:op %)) (some (fn [x] (= :set (:op x))) (nodes (:body %))))
                              (mapcat (comp nodes :body) (:fns (:checked c)))))
        ;; M3: a recur or break as a match arm; a slice of a slice; a slice
        ;; passed to a function
        (let [ns (mapcat (comp nodes :body) (:fns (:checked c)))]
          (props/reached! :match-in-tail (some #(and (= :match (:op %)) (some (fn [[_ b]] (#{:recur :break} (:op b))) (:cases %))) ns))
          (props/reached! :subslice-of-slice (some #(and (= :subslice (:op %)) (not (:array? %))) ns))
          (props/reached! :slice-param (some #(and (= :call (:op %)) (some (fn [x] (c/slice? (:ty x))) (:args %))) ns))
          ;; a break out of an expression through a block it does not
          ;; target: the emitter must jump past that block's Zig label
          (props/reached! :break-across-block
                          (some (fn [b] (and (= :block (:op b))
                                             (some #(and (= :break (:op %)) (:escape %) (not= (:label b) (:label %))) (nodes (:body b)))))
                                ns)))
        (props/reached! :beyond-i64 (some-> (get-in c [:expect :value]) bigint (> Long/MAX_VALUE)))))
    (if crash
      {:crash crash}
      (when (seq ok)
        (let [src (e/emit-batch (map :checked ok))]
          (or (first
               (for [[mode stem] [["ReleaseSafe" "batch-safe"] ["ReleaseFast" "batch-fast"]]
                     :let [{:keys [bin error]} (z/build! src stem mode)]
                     r [(if error
                          (let [line (some-> (re-find #"\.zig:(\d+):" error) second parse-long)
                                i (when line (case-at-line src line))]
                            {:zig-rejected (first (str/split-lines error)) :mode mode
                             :program (when (and i (>= i 0)) (:text (ok i)))})
                          (first
                           (for [[i c] (map-indexed vector ok)
                                 ;; reading an uninit element, or a freed buf's, is undefined
                                 ;; behaviour that only the interpreter sees: nothing to compare
                                 :when (not (#{:uninit :freed} (:trap (:expect c))))
                                 :when (or (= mode "ReleaseSafe") (:value (:expect c)))
                                 :let [got (z/outcome bin (str i))]
                                 :when (not= got (:expect c))]
                             {:mode mode :program (:text c) :interpreter (:expect c) :native got})))]
                     :when r]
                 r))
              nil))))))

(def batch-size 40)

(def gen-edge-programs
  "One small program at each boundary that gen-program meets too seldom for
  every run to see it: * at MIN and -1, a cast of MIN, a u64 past i64, a
  subslice and an index out of bounds, and a free! of no elements."
  (let [lit (fn [v t] (str v (name t)))
        signed (gen/elements [:i8 :i16 :i32 :i64])
        slice-main (fn [body] (str "(defarray A 3 i32)\n(defn ^i32 f [^(& A) a] " body ")\n"
                                   "(defn ^i32 main [] (f (array A 10i32 20i32 30i32)))"))]
    (gen/tuple
     (gen/let [t signed, op (gen/elements ["*" "*%"]), flip? gen/boolean]
       (let [[lo] (c/int-range t)
             [a b] (cond-> [(lit lo t) (lit -1 t)] flip? rseq)]
         (str "(defn ^" (name t) " main [] (" op " " a " " b "))")))
     (gen/let [from signed, to (gen/elements g/int-types)]
       (str "(defn ^" (name to) " main [] (as " (name to) " " (lit (first (c/int-range from)) from) "))"))
     (gen/let [k (gen/choose 0 1000)]
       (str "(defn ^u64 main [] (- 18446744073709551615u64 " k "u64))"))
     (gen/let [[lo hi] (gen/elements [[0 4] [2 1] [3 5] [3 0]])]
       (slice-main (str "(as i32 (len (subslice a " lo " " hi ")))")))
     (gen/let [lo (gen/choose 0 3), n (gen/choose 0 3), past (gen/choose 0 2)]
       (let [hi (min 3 (+ lo n))]
         (slice-main (str "(aget (subslice a " lo " " hi ") " (+ (- hi lo) past) "usize)"))))
     (gen/let [t (gen/elements g/int-types)]
       (str "(defn ^:alloc ^i32 main [] (if-some [b (alloc " (name t) " 0usize)] (do (free! b) 1i32) 2i32))")))))

(def gen-batch
  (gen/let [texts (gen/vector g/gen-program 1 batch-size)
            edges gen-edge-programs]
    (into texts edges)))

(def prop-agree
  (prop/for-all [texts gen-batch]
    (nil? (run-batch texts))))

(defn explain [texts] (run-batch texts))

(def reach
  #{:value :overflow :div-zero :cast :rejected :break-out-of-loop :beyond-i64 :rem-mixed-signs
    :rem-min-neg1 :quot-min-neg1 :mul-min-neg1 :add-max-1 :sub-min-1 :bit-op-extremes
    :cast-from-min :cast-from-max :set :set-in-later-operand :set-in-loop
    :match-in-tail :subslice-of-slice :slice-param :or-else-fallback-runs :or-else-value
    :if-some-nil :if-some-bound :subslice-bounds-trap :slice-read :slice-index-trap
    :break-in-expression :break-across-block
    :generic-call :buf-write :alloc-nil-never :free-empty})

(def gen-invalid-program
  "Systematically invalid Malm programs across 11 checker-rejection classes."
  (gen/one-of
   [(gen/let [[t v] (gen/elements [[:u8 256] [:u8 -1] [:i8 128] [:i8 -129] [:u16 65536] [:i16 32768] [:u32 4294967296]])]
      [:bad-literal-fit (str "(defn ^" (name t) " main [] " v ")")])
    (gen/let [[a b] (gen/elements [["1i32" "1i64"] ["1u8" "1i8"] ["true" "1i32"] ["1.0f32" "1.0f64"]])
              [cls form] (gen/elements [[:type-mismatch "(+ A B)"]
                                        ;; a break whose value breaks to the same block
                                        [:nested-break-mismatch "(let [x (block :b (break :b (if true (break :b A) B)))] 0i32)"]])]
      [cls (str "(defn ^i32 main [] " (str/replace form #"[AB]" {"A" a "B" b}) ")")])
    (gen/let [shape (gen/elements
                     ["(defn ^i32 main [] (let [x 1i32] (set! x 2i32)))"
                      "(defn ^i32 f [^i32 x] (set! x 2i32)) (defn ^i32 main [] (f 1i32))"
                      "(defn ^i32 main [] (let-mut [x 1i32] (let [x 2i32] (set! x 3i32))))"])]
      [:immutable-set shape])
    (gen/let [shape (gen/elements
                     ["(defn ^void g [^(&mut i32) a ^(&mut i32) b] (set! a b)) (defn ^i32 main [] (let-mut [x 1i32] (g x x) x))"
                      "(defn ^i32 h [^(&mut i32) a ^i32 b] (set! a b)) (defn ^i32 main [] (let-mut [x 1i32] (h x (+ x 1i32))))"
                      "(defn ^void f [^(&mut i32) a] (set! a 1i32)) (defn ^i32 main [] (let [x 1i32] (f x) x))"])]
      [:mut-aliasing shape])
    (gen/let [t (gen/elements [:i32 :u8 :i64])
              shape (gen/elements [:mut-slice-param :slice-return :slice-field :local-subslice])]
      [:dangling-slice
       (case shape
         :mut-slice-param (str "(defarray A 2 " (name t) ") (defn ^void f [^(&mut (slice " (name t) ")) s ^A a] (set! s (subslice a 0 1))) (defn ^i32 main [] 0)")
         :slice-return (str "(defarray A 2 " (name t) ") (defn ^(slice " (name t) ") f [^A a] (subslice a 0 1)) (defn ^i32 main [] 0)")
         :slice-field (str "(defstruct S [^(slice " (name t) ") s]) (defn ^i32 main [] 0)")
         :local-subslice (str "(defarray A 2 " (name t) ") (defn ^usize main [] (let [a (array-repeat A 0" (name t) ")] (len (subslice a 0 1))))"))])
    (gen/let [shape (gen/elements
                     ["(defenum C [:a :b :c]) (defn ^i32 main [] (let [^C x :a] (match x :a 1 :b 2)))"
                      "(defunion U [:a] [:b i32]) (defn ^i32 f [^U u] (match u [:b x] x)) (defn ^i32 main [] 0)"
                      "(deferror E [:x]) (defn ^(! i32 E) f [] (ok 1)) (defn ^i32 main [] (match (f) [:ok v] v))"])]
      [:non-exhaustive-match shape])
    (gen/let [shape (gen/elements
                     ["(defn ^usize main [] (if-some [b (alloc u8 4)] (len b) 0))"
                      "(defn ^:alloc ^usize f [] 0) (defn ^usize main [] (f))"
                      "(defn ^void f [^(buf u8) b] (free! b)) (defn ^i32 main [] 0)"])]
      [:missing-alloc shape])
    (gen/let [shape (gen/elements
                     ["(deferror E [:x]) (defn ^(! void E) f [] (ok)) (defn ^i32 main [] (f) 1)"
                      "(deferror E [:x]) (defn ^E f [] :x) (defn ^i32 main [] (f) 1)"
                      "(deferror E [:x]) (defn ^(! i32 E) f [] (ok 1)) (defn ^i32 main [] (for-range [i 0i32 2i32] (f)) 0)"])]
      [:dropped-error shape])
    (gen/let [shape (gen/elements
                     ["(defstruct S [^S next]) (defn ^i32 main [] 0)"
                      "(defstruct A [^B b]) (defstruct B [^A a]) (defn ^i32 main [] 0)"
                      "(defarray As 2 (? S)) (defstruct S [^As a]) (defn ^i32 main [] 0)"
                      "(deferror E [:x]) (defstruct S [^(! (? S) E) next]) (defn ^i32 main [] 0)"
                      "(deferror E [:x]) (defunion U [:a] [:b (! (? U) E)]) (defn ^i32 main [] 0)"])]
      [:cyclic-type shape])
    (gen/let [shape (gen/elements
                     ["(defn ^i32 main [] (for-range [i 0i32 ^i32 3] i) 0)"
                      "(defstruct P [^i32 a]) (defarray A 2 P) (defn ^i32 main [] (let-mut [a (array A (P 1i32) (P 2i32))] (let [p (aget-ref a 1u32)] (set! (aget a 0u32) (P 3i32)) (. p :a))))"])]
      [:bad-tag-or-borrow shape])]))

(def prop-checker-rejects
  (prop/for-all [[cls text] gen-invalid-program]
    (try
      (m/checked text)
      false
      (catch clojure.lang.ExceptionInfo x
        (let [code (:malm/error (ex-data x))
              msg (when code (m/explain "bad.malm" text x))]
          (props/reached! cls)
          (and (some? code) (string? msg) (seq msg))))
      (catch Throwable _ false))))

(defn explain-checker-rejects [[cls text]]
  (try
    {:class cls :text text :unexpectedly-accepted (boolean (m/checked text))}
    (catch clojure.lang.ExceptionInfo x
      {:class cls :text text :data (ex-data x) :msg (ex-message x)})
    (catch Throwable t
      {:class cls :text text :crash (str t)})))

(def gen-focused-case
  "Focused differential cases for floats, SIMD, wrapping-vs-checked, for-range
  i64 bounds, loop :bound-only params, and subslice of ^(& Arr)."
  (gen/one-of
   [;; round including -0.0 and -0.4 (returns sign-encoded int so -0.0 vs +0.0 is observed)
    (gen/let [ft (gen/elements [:f32 :f64])
              v (gen/elements ["-0.0" "0.0" "-0.4" "0.4" "-0.5" "0.5" "-1.5" "1.5" "-2.5" "2.5"])]
      (let [t (name ft)]
        [:round-neg0
         (str "(defn ^i32 main [] (let [r (round " v t ")] "
              "(if (= r 0.0" t ") (if (< (/ 1.0" t " r) 0.0" t ") -99i32 99i32) (as i32 r))))")]))
    ;; fmin-max with NaN and -0.0/+0.0
    (gen/let [ft (gen/elements [:f32 :f64])
              op (gen/elements ["min" "max"])
              [a b] (gen/elements [["(nan FT)" "0.0FT"] ["0.0FT" "(nan FT)"] ["-0.0FT" "0.0FT"] ["0.0FT" "-0.0FT"] ["-1.5FT" "2.5FT"]])]
      (let [t (name ft)
            fix #(str/replace % "FT" t)]
        [:fmin-max
         (str "(defn ^i32 main [] (let [r (" op " " (fix a) " " (fix b) ")] "
              "(if (nan? r) 77i32 (if (= r 0.0" t ") (if (< (/ 1.0" t " r) 0.0" t ") -1i32 1i32) (as i32 r)))))")]))
    ;; composite float = and not= (struct, array, optional, SIMD vec)
    (gen/let [ft (gen/elements [:f32 :f64])
              op (gen/elements ["=" "not="])
              [a b] (gen/elements [["-0.0FT" "0.0FT"] ["(nan FT)" "(nan FT)"] ["1.5FT" "1.5FT"] ["1.5FT" "-1.5FT"]])
              wrap (gen/elements [:struct :array :opt :simd])]
      (let [t (name ft)
            fix #(str/replace % "FT" t)
            fa (fix a) fb (fix b)]
        [:composite-float-eq
         (case wrap
           :struct (str "(defstruct F [^" t " x ^i32 k]) (defn ^i32 main [] (if (" op " (F " fa " 1i32) (F " fb " 1i32)) 1i32 0i32))")
           :array (str "(defarray FA 2 " t ") (defn ^i32 main [] (if (" op " (array FA " fa " 1.0" t ") (array FA " fb " 1.0" t ")) 1i32 0i32))")
           :opt (str "(defn ^i32 main [] (let [^(? " t ") x (some " fa ") ^(? " t ") y (some " fb ")] (if (" op " x y) 1i32 0i32)))")
           :simd (str "(defn ^i32 main [] (if (" op " (simd-vec " t " " fa " 1.0" t ") (simd-vec " t " " fb " 1.0" t ")) 1i32 0i32))"))]))
    ;; SIMD hadd (int and float) and simd-fma (exact dyadic values)
    (gen/let [kind (gen/elements [:hadd-i32 :hadd-f32 :hadd-f64 :fma-f32 :fma-f64])
              vs (gen/vector (gen/elements [-4 -2 -1 0 1 2 3 4]) 4)]
      (let [[a b c d] vs]
        [:simd-ops
         (case kind
           :hadd-i32 (str "(defn ^i32 main [] (simd-hadd (simd-vec i32 " a "i32 " b "i32 " c "i32 " d "i32)))")
           :hadd-f32 (str "(defn ^i32 main [] (as i32 (simd-hadd (simd-vec f32 " a ".5f32 " b ".0f32 " c ".5f32 " d ".0f32))))")
           :hadd-f64 (str "(defn ^i32 main [] (as i32 (simd-hadd (simd-vec f64 " a ".5f64 " b ".0f64 " c ".5f64 " d ".0f64))))")
           :fma-f32 (str "(defn ^i32 main [] (as i32 (simd-hadd (simd-fma (simd-vec f32 " a ".0f32 " b ".0f32) (simd-vec f32 " c ".0f32 " d ".0f32) (simd-vec f32 1.0f32 -1.0f32)))))")
           :fma-f64 (str "(defn ^i32 main [] (as i32 (simd-hadd (simd-fma (simd-vec f64 " a ".0f64 " b ".0f64) (simd-vec f64 " c ".0f64 " d ".0f64) (simd-vec f64 1.0f64 -1.0f64)))))"))]))
    ;; for-range with i64 bounds (tagged binding + huge range :max trap + extreme small range)
    (gen/let [shape (gen/elements [:huge-trap :near-min :near-max :tagged])]
      [:for-range-i64
       (case shape
         :huge-trap "(defn ^i64 main [] (let [lo (- 0i64 9223372036854775807i64)] (for-range [i lo 9223372036854775807i64] {:max 4} i) 0i64))"
         :near-min "(defn ^i64 main [] (let-mut [c 0i64] (for-range [^i64 i -9223372036854775808i64 -9223372036854775805i64] {:max 4} (set! c (+ c 1i64))) c))"
         :near-max "(defn ^i64 main [] (let-mut [c 0i64] (for-range [^i64 i 9223372036854775804i64 9223372036854775807i64] {:max 4} (set! c (+ c 1i64))) c))"
         :tagged "(defn ^i64 main [] (let-mut [s 0i64] (for-range [^i64 i -3 4] {:max 8} (set! s (+ s i))) s))")])
    ;; loop {:bound ...} referencing a param used ONLY in :bound
    (gen/let [k (gen/choose 0 6)
              n (gen/choose 0 6)]
      [:loop-bound
       (str "(defn ^i32 f [^i32 n] (loop [^i32 i 0i32] {:bound (- n i)} (if (< i " k "i32) (recur (+ i 1i32)) i))) (defn ^i32 main [] (f " n "i32))")])
    ;; subslice of ^(& Arr)
    (gen/let [lo (gen/choose 0 3)
              hi (gen/choose 0 4)
              idx (gen/choose 0 2)]
      [:subslice-cref
       (str "(defarray A 3 i32) (defn ^i32 f [^(& A) a] (let [s (subslice a " lo " " hi ")] (if (< " idx "usize (len s)) (aget s " idx "usize) (as i32 (len s))))) (defn ^i32 main [] (f (array A 10i32 20i32 30i32)))")])
    ;; wrapping vs checked arithmetic at boundaries
    (gen/let [t (gen/elements [:i8 :i16 :i32 :u8 :u16 :u32])
              [op a b] (gen/elements [["+" "hi" "1"] ["+%" "hi" "1"] ["-" "lo" "1"] ["-%" "lo" "1"] ["*" "hi" "2"] ["*%" "hi" "2"]])]
      (let [[lo hi] (c/int-range t)
            av (if (= a "hi") hi lo)
            tn (name t)]
        [:wrap-vs-check
         (str "(defn ^" tn " main [] (" op " " av tn " " b tn "))")]))]))

(defn run-focused-batch [cases]
  (let [texts (mapv second cases)
        rej (first (for [[cls text] cases
                         :let [c (classify text)]
                         :when (or (:rejected c) (:crash c))]
                     {:unexpected-reject cls :detail c :program text}))]
    (or rej (run-batch texts))))

(def prop-focused-agree
  (prop/for-all [cases (gen/vector gen-focused-case 8 24)]
    (doseq [[cls _] cases] (props/reached! cls))
    (nil? (run-focused-batch cases))))

(defn explain-focused [cases] (run-focused-batch cases))

(defn emit-module-probe-ok?
  "Verifies m/zig-module emits valid Zig for generated modules with structs,
  &Arr subslices, floats, SIMD, and loop :bound."
  []
  (let [mod-src "(defarray A 3 i32)
(defstruct F [^f64 x ^f32 y])
(defn ^i32 sub-cref [^(& A) a ^usize lo ^usize hi] (as i32 (len (subslice a lo hi))))
(defn ^i32 bounded [^i32 n] (loop [^i32 i 0i32] {:bound (- n i)} (if (< i 3i32) (recur (+ i 1i32)) i)))
(defn ^bool feq [^F a ^F b] (= a b))
(defn ^f32 fhadd [^(vec 4 f32) v] (simd-hadd v))"
        zmod (m/zig-module mod-src "probe.malm")
        dir (str (System/getProperty "java.io.tmpdir") "/malm-mod-probe-" (System/nanoTime))
        _ (.mkdirs (java.io.File. dir))
        _ (spit (str dir "/probe.zig") zmod)
        driver (str "const std = @import(\"std\");\nconst p = @import(\"probe.zig\");\n"
                    "pub fn main() void {\n"
                    "    const a: p.A = .{ 1, 2, 3 };\n"
                    "    const r = p.sub_cref(&a, 0, 2) + p.bounded(5);\n"
                    "    const ok = p.feq(.{ .x = -0.0, .y = 1.0 }, .{ .x = 0.0, .y = 1.0 });\n"
                    "    const h = p.fhadd(.{ 1.0, 2.0, 3.0, 4.0 });\n"
                    "    if (r != 5 or !ok or h != 10.0) @panic(\"mismatch\");\n"
                    "}\n")
        _ (spit (str dir "/driver.zig") driver)
        {:keys [exit err]} (sh/sh (z/zig-bin) "build-exe" (str dir "/driver.zig")
                                 (str "-femit-bin=" dir "/driver") "-OReleaseSafe")
        run-res (when (zero? exit) (sh/sh (str dir "/driver")))]
    (if (and (zero? exit) (zero? (:exit run-res)))
      (do (println "ok   emit-module differential probe: &Arr subslice, loop :bound, float =, SIMD hadd") true)
      (do (println "FAIL emit-module probe:" {:build-exit exit :err err :run run-res}) false))))

(defn corpus-ok?
  "The seed corpus (test/malm/corpus.clj), the bugs found so far, agrees
  first and on every run."
  []
  (if-let [why (run-batch corpus/programs)]
    (do (println "FAIL seed corpus:" (pr-str why)) false)
    (do (println (str "ok   seed corpus: " (count corpus/programs) " programs, safe and fast")) true)))

(defn -main []
  (and (corpus-ok?)
       (emit-module-probe-ok?)
       (props/check "checker rejects invalid programs cleanly" 300 prop-checker-rejects
                    :explain explain-checker-rejects
                    :reach #{:bad-literal-fit :type-mismatch :nested-break-mismatch :immutable-set :mut-aliasing
                             :dangling-slice :non-exhaustive-match :missing-alloc
                             :dropped-error :cyclic-type :bad-tag-or-borrow})
       (props/check "floats, SIMD, i64 for-range, loop :bound, &Arr subslice agree" 6 prop-focused-agree
                    :explain explain-focused
                    :reach #{:round-neg0 :fmin-max :composite-float-eq :simd-ops
                             :for-range-i64 :loop-bound :subslice-cref :wrap-vs-check})
       (props/check "compiled programs agree with the interpreter" 12 prop-agree
                    :explain explain
                    :reach reach)))
