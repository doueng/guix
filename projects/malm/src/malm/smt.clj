;; Tier 2 formal verification: bit-exact pure QF_BV SMT-LIB2 encoder and Z3
;; runner using Scalar Replacement of Aggregates (SROA).
;;
;; Non-recursive value structs and bounded fixed arrays are lowered directly to
;; flat scalar BitVec / Bool variables — zero SMT datatype or array theories —
;; unlocking Z3's full QF_BV bit-blaster for 20-100x faster proofs.
(ns malm.smt
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.java.shell :as sh]
            [clojure.string :as str]
            [malm.check :as c]
            [malm.interp :as interp]
            [malm.read :as r]))

(def ^:dynamic *z3-cmd* nil)
(def ^:dynamic *cache?* true)
(def ^:dynamic *cache-dir* nil)

(def cache-version 1)

;; Z3's rlimit counts solver steps, so a query gets the same verdict on a
;; quiet or a loaded machine (a wall-clock -T flipped proofs to unknown under
;; load). 40M steps is about 20 s on an M1; the hardest proof in
;; examples/ takes 15M.
(def default-rlimit 40000000)

;; Only a hang guard: a query that hits it is reported unknown with that
;; reason, which --fail-on-unknown still catches.
(def default-cap-ms 300000)

(defn z3-budget
  "The query budget: :rlimit from opts, else MALM_Z3_RLIMIT, else
  default-rlimit; :timeout-ms from opts, else default-cap-ms."
  [opts]
  {:rlimit (or (:rlimit opts)
               (when-let [n (some-> (System/getenv "MALM_Z3_RLIMIT") str/trim not-empty parse-long)]
                 (when (pos? n) n))
               default-rlimit)
   :timeout-ms (or (:timeout-ms opts) default-cap-ms)})

(defn z3-bin []
  (or *z3-cmd*
      (System/getenv "MALM_Z3")
      (let [{:keys [exit out]} (sh/sh "sh" "-c" "command -v z3")]
        (when (zero? exit) (str/trim out)))
      (let [{:keys [exit out]} (sh/sh "guix" "shell" "z3" "--" "sh" "-c" "command -v z3")]
        (when (zero? exit) (str/trim out)))
      "z3"))

(defn new-state
  "The encoder's state: fresh names, declarations, trap conditions, the
  breaks that have left an expression for an enclosing block ([label pc
  value store] each, until that block ends), the let-mut cells alive now,
  the path conditions under which a loop without :max would run past
  :unroll iterations, and whether floats were used."
  [& [{:keys [unroll slice-max] :or {unroll 40 slice-max 8}}]]
  {:id (atom 0) :decls (atom []) :traps (atom []) :left (atom []) :depth 0
   :cells (atom []) :caps (atom []) :fp (atom false) :slices (atom false)
   :assumptions (atom []) :inductive (atom false)
   :ranges (atom {})
   :unroll unroll :slice-max slice-max})

(defn fp-sort [t] (if (= t :f32) "(_ FloatingPoint 8 24)" "(_ FloatingPoint 11 53)"))

(defn scalar-sort [t]
  (cond (= t :bool) "Bool"
        (c/int-type? t) (str "(_ BitVec " (c/int-bits t) ")")
        (c/float-type? t) (fp-sort t)
        :else (throw (ex-info (str "not a scalar SMT type: " t) {:type t}))))

(defn scalar? [t] (or (= t :bool) (c/int-type? t) (c/float-type? t)))

(defn bv-lit [bits v]
  (let [m (interp/pow2 bits)
        u (mod v m)]
    (str "(_ bv" u " " bits ")")))

(defn bv-min-signed [bits]
  (bv-lit bits (interp/pow2 (dec bits))))

(defn bv-neg-one [bits]
  (bv-lit bits (dec' (interp/pow2 bits))))

(defn fresh [st prefix]
  (str prefix "_" (swap! (:id st) inc)))

(defn emit-decl! [st s]
  (swap! (:decls st) conj s))

(defn define-var! [st prefix sort expr]
  (let [v (fresh st prefix)]
    (emit-decl! st (str "(declare-const " v " " sort ")"))
    (emit-decl! st (str "(assert (= " v " " expr "))"))
    v))

(defn define-bool
  "A Bool var for e, or e itself when it is true or false."
  [st prefix e]
  (if (#{"true" "false"} e) e (define-var! st prefix "Bool" e)))

(defn smt-and [xs]
  (let [xs (remove #(= "true" %) xs)]
    (cond (empty? xs) "true"
          (some #(= "false" %) xs) "false"
          (= 1 (count xs)) (first xs)
          :else (str "(and " (str/join " " xs) ")"))))

(defn smt-or [xs]
  (let [xs (remove #(= "false" %) xs)]
    (cond (empty? xs) "false"
          (some #(= "true" %) xs) "true"
          (= 1 (count xs)) (first xs)
          :else (str "(or " (str/join " " xs) ")"))))

(defn live
  "pc less the paths that have left by a break from inside an expression:
  what follows such an expression runs only on the rest."
  [st pc]
  (let [gone (map second @(:left st))]
    (if (or (empty? gone) (= "false" pc))
      pc
      ;; a named Bool: the next break's pc holds this one, and as text
      ;; each would hold all the earlier ones
      (define-var! st "live" "Bool" (smt-and [pc (str "(not " (smt-or gone) ")")])))))

(defn add-trap!
  ([st kind pc cond-expr] (add-trap! st kind pc cond-expr nil))
  ([st kind pc cond-expr meta]
   (when (and (not= pc "false") (not= cond-expr "false"))
     (let [p (live st pc)]
       (when (not= p "false")
         (swap! (:traps st) conj [kind (smt-and [p cond-expr]) meta]))))))

(declare coerce-bv* cast-oob-pred* idx-oob-pred* enc-arith* enc-arith** enc-if*)

;; Constant folding: an operation on literals is done here, so a loop's
;; counter stays a literal, indices into arrays pick their element, and
;; conditions known false end paths (a loop stops unrolling where no path
;; recurs).
(def ^:dynamic *fold*
  "Fold literals and use ranges. The tests also verify with it off, so
  that closed programs, which folding computes outright, go through the
  symbolic paths, merges and loop cuts too."
  true)

(defn lit-val
  "The value of a bit-vector literal of int type t, else nil."
  [t s]
  (when-let [[_ u bits] (and *fold* (string? s) (re-matches #"\(_ bv(\d+) (\d+)\)" s))]
    (when (= (parse-long bits) (c/int-bits t))
      (let [v (interp/wrap t (r/digits->int u 10))]
        (if (c/fits? :i64 v) (long v) v)))))

(defn bool-lit [b] (if b "true" "false"))

;; Ranges: what the encoder knows of an int var's value, [lo hi]. A widened
;; value keeps its narrower type's range, and sums and products of ranged
;; values that cannot overflow get no overflow check (Z3 found 41 64-bit
;; products of 32-bit values too hard to prove safe).
(defn range-of [st t x]
  (if-let [v (lit-val t x)]
    [v v]
    (if-not *fold* (c/int-range t)
    ;; keyed by signedness too: trunc and as between u64 and i64 keep the
    ;; same bits, which mean other numbers
     (or (get @(:ranges st) [x (c/signed? t)]) (c/int-range t)))))

(defn note-range! [st t x r]
  (when (and (string? x) (not= r (c/int-range t)))
    (swap! (:ranges st) assoc [x (c/signed? t)] r))
  x)

(defn within? [[lo hi] [tlo thi]] (and (<= tlo lo) (<= hi thi)))

(defn range-cmp
  "a f b for a comparison f, true or false when the ranges decide it."
  [st f t a b]
  (when (c/int-type? t)
   (let [[alo ahi] (range-of st t a) [blo bhi] (range-of st t b)]
    (case f
      "<" (cond (< ahi blo) "true" (>= alo bhi) "false")
      "<=" (cond (<= ahi blo) "true" (> alo bhi) "false")
      ">" (cond (> alo bhi) "true" (<= ahi blo) "false")
      ">=" (cond (>= alo bhi) "true" (< ahi blo) "false")))))

(defn narrow-range!
  "Notes that x (of int type t) is known to lie in [lo hi] too."
  [st t x [lo hi]]
  (let [[a b] (range-of st t x)]
    (note-range! st t x [(max a lo) (min b hi)])))

(defn arith-range
  "The range of a f b over ranges ra and rb, for + - * and min max."
  [f [alo ahi] [blo bhi]]
  (case f
    "+" [(+' alo blo) (+' ahi bhi)]
    "-" [(-' alo bhi) (-' ahi blo)]
    ;; the host's big integers stop at 128 bits (malm.interp/mul-wrap)
    "*" (when (every? #(< -9223372036854775807 % 9223372036854775807) [alo ahi blo bhi])
          (let [ps [(*' alo blo) (*' alo bhi) (*' ahi blo) (*' ahi bhi)]] [(apply min ps) (apply max ps)]))
    "min" [(min alo blo) (min ahi bhi)]
    "max" [(max alo blo) (max ahi bhi)]
    nil))

(defn smt-not [x]
  (case x "true" "false" "false" "true" (str "(not " x ")")))

(defn coerce-bv [from-t to-t expr]
  (if-let [v (lit-val from-t expr)]
    (bv-lit (c/int-bits to-t) v)
    (coerce-bv* from-t to-t expr)))

(defn coerce-bv* [from-t to-t expr]
  (let [fb (c/int-bits from-t)
        tb (c/int-bits to-t)]
    (cond (= fb tb) expr
          (< fb tb) (if (c/signed? from-t)
                      (str "((_ sign_extend " (- tb fb) ") " expr ")")
                      (str "((_ zero_extend " (- tb fb) ") " expr ")"))
          :else (str "((_ extract " (dec tb) " 0) " expr ")"))))

(defn cast-oob-pred [from-t to-t expr]
  (if-let [v (lit-val from-t expr)]
    (bool-lit (not (c/fits? to-t v)))
    (cast-oob-pred* from-t to-t expr)))

(defn cast-oob-pred* [from-t to-t expr]
  (let [fb (c/int-bits from-t)
        tb (c/int-bits to-t)
        w (+ 2 (max fb tb))
        ext (if (c/signed? from-t)
              (str "((_ sign_extend " (- w fb) ") " expr ")")
              (str "((_ zero_extend " (- w fb) ") " expr ")"))
        [lo hi] (c/int-range to-t)]
    (str "(or (bvslt " ext " " (bv-lit w lo) ") (bvsgt " ext " " (bv-lit w hi) "))")))

(defn idx-oob-pred [idx-t idx-expr arr-len]
  (if-let [v (lit-val idx-t idx-expr)]
    (bool-lit (or (neg? v) (>= v arr-len)))
    (idx-oob-pred* idx-t idx-expr arr-len)))

(defn idx-oob-pred* [idx-t idx-expr arr-len]
  (let [ib (c/int-bits idx-t)
        w (+ 2 (max ib 32))
        ext (if (c/signed? idx-t)
              (str "((_ sign_extend " (- w ib) ") " idx-expr ")")
              (str "((_ zero_extend " (- w ib) ") " idx-expr ")"))]
    (str "(or (bvslt " ext " " (bv-lit w 0) ") (bvsge " ext " " (bv-lit w arr-len) "))")))

(defn bv-cmp [f sop uop t a b]
  (let [x (lit-val t a) y (lit-val t b)]
    (if (and x y)
      (bool-lit (f x y))
      (str "(" (if (c/signed? t) sop uop) " " a " " b ")"))))

(defn bv-lt [t a b] (bv-cmp < "bvslt" "bvult" t a b))
(defn bv-le [t a b] (bv-cmp <= "bvsle" "bvule" t a b))
(defn bv-gt [t a b] (bv-cmp > "bvsgt" "bvugt" t a b))
(defn bv-ge [t a b] (bv-cmp >= "bvsge" "bvuge" t a b))

;; SROA value helpers: structs are {fz sym-val}, arrays are [sym-val ...],
;; an optional is {::some flag ::v payload}, a slice {::len usize ::elems
;; [sym-val ...]} whose elements past ::len mean nothing, a float an SMT-LIB
;; FloatingPoint term.
(def enum-sort
  "An enum value is its variant's index, a byte."
  "(_ BitVec 8)")

(defn enum-idx [prog t v] (.indexOf ^java.util.List (:variants (get (:enum-map prog) t)) v))
(defn union-idx [prog t v] (.indexOf ^java.util.List (:variants (get (:union-map prog) t)) v))

(defn fp-const
  "The float d of type t, exactly: its IEEE bits reinterpreted."
  [t d]
  (if (= t :f32)
    (str "((_ to_fp 8 24) " (bv-lit 32 (Float/floatToRawIntBits (float d))) ")")
    (str "((_ to_fp 11 53) " (bv-lit 64 (Double/doubleToRawLongBits (double d))) ")")))

(defn dummy-val [prog t]
  (cond (= t :bool) "false"
        (c/int-type? t) (bv-lit (c/int-bits t) 0)
        (c/float-type? t) (fp-const t 0.0)
        (#{:void :never} t) nil
        (contains? (:enum-map prog) t) (bv-lit 8 0)
        ;; an optional is a flag and a payload, which means nothing when the
        ;; flag is false
        (c/opt? t) {::some "false" ::v (dummy-val prog (second t))}
        (c/slice? t) {::len (bv-lit 64 0) ::elems []}
        ;; a union is its tag and a payload per variant that has one (SROA);
        ;; an error union a flag, its value and its error's index
        (contains? (:union-map prog) t)
        {::tag (bv-lit 8 0)
         ::p (into {} (for [[v pt] (:payload (get (:union-map prog) t))] [v (dummy-val prog pt)]))}
        (c/err-union? t)
        {::ok "true" ::v (when (not= :void (second t)) (dummy-val prog (second t))) ::e (bv-lit 8 0)}
        (contains? (:struct-map prog) t)
        (let [sd (get (:struct-map prog) t)]
          (into {} (for [[_ fz fty] (:fields sd)] [fz (dummy-val prog fty)])))
        (c/vec? t) (vec (repeat (second t) (dummy-val prog (nth t 2))))
        (contains? (:array-map prog) t)
        (let [ai (get (:array-map prog) t)]
          (vec (repeat (:len ai) (dummy-val prog (:elem ai)))))
        :else (throw (ex-info (str "no dummy for " t) {:type t}))))

(defn pad-elems
  "A slice's elements padded to n with values that mean nothing."
  [prog t es n]
  (into es (repeat (- n (count es)) (dummy-val prog t))))

(defn smt-ite [st prog t c a b]
  (cond (= c "true") a
        (= c "false") b
        (= a b) a
        (#{:void :never} t) a
        (scalar? t)
        (do (when (c/float-type? t) (reset! (:fp st) true))
            (let [v (define-var! st "ite" (scalar-sort t) (str "(ite " c " " a " " b ")"))]
              (if (c/int-type? t)
                (let [[alo ahi] (range-of st t a) [blo bhi] (range-of st t b)]
                  (note-range! st t v [(min alo blo) (max ahi bhi)]))
                v)))
        (contains? (:enum-map prog) t)
        (define-var! st "ite" enum-sort (str "(ite " c " " a " " b ")"))
        (c/opt? t)
        {::some (smt-ite st prog :bool c (::some a) (::some b))
         ::v (smt-ite st prog (second t) c (::v a) (::v b))}
        (c/slice? t)
        (let [n (max (count (::elems a)) (count (::elems b)))
              et (second t)]
          {::len (smt-ite st prog :usize c (::len a) (::len b))
           ::elems (mapv #(smt-ite st prog et c %1 %2)
                         (pad-elems prog et (::elems a) n) (pad-elems prog et (::elems b) n))})
        (contains? (:union-map prog) t)
        {::tag (define-var! st "ite" enum-sort (str "(ite " c " " (::tag a) " " (::tag b) ")"))
         ::p (into {} (for [[v pt] (:payload (get (:union-map prog) t))]
                        [v (smt-ite st prog pt c (get (::p a) v) (get (::p b) v))]))}
        (c/err-union? t)
        {::ok (smt-ite st prog :bool c (::ok a) (::ok b))
         ::v (when (not= :void (second t)) (smt-ite st prog (second t) c (::v a) (::v b)))
         ::e (define-var! st "ite" enum-sort (str "(ite " c " " (::e a) " " (::e b) ")"))}
        (contains? (:struct-map prog) t)
        (let [sd (get (:struct-map prog) t)]
          (into {} (for [[_ fz fty] (:fields sd)]
                     [fz (smt-ite st prog fty c (get a fz) (get b fz))])))
        (c/vec? t) (mapv #(smt-ite st prog (nth t 2) c %1 %2) a b)
        (contains? (:array-map prog) t)
        (let [elem (:elem (get (:array-map prog) t))]
          (mapv #(smt-ite st prog elem c %1 %2) a b))
        :else (throw (ex-info (str "ite unsupported for " t) {:type t}))))

(defn smt-eq [prog t a b]
  (cond (and (string? a) (= a b) (not (c/float-type? t))) "true"
        (and (c/int-type? t) (lit-val t a) (lit-val t b)) "false"
        (and (#{"true" "false"} a) (#{"true" "false"} b)) "false"
        (or (= t :bool) (c/int-type? t) (contains? (:enum-map prog) t)) (str "(= " a " " b ")")
        ;; IEEE: NaN is unequal to itself, -0.0 equals 0.0 (malm.interp)
        (c/float-type? t) (str "(fp.eq " a " " b ")")
        (c/opt? t)
        (smt-or [(smt-and [(str "(not " (::some a) ")") (str "(not " (::some b) ")")])
                 (smt-and [(::some a) (::some b) (smt-eq prog (second t) (::v a) (::v b))])])
        ;; equal tags, and equal payloads where the tag has one
        (contains? (:union-map prog) t)
        (let [un (get (:union-map prog) t)]
          (smt-and (cons (str "(= " (::tag a) " " (::tag b) ")")
                         (for [[v pt] (:payload un)]
                           (str "(=> (= " (::tag a) " " (bv-lit 8 (union-idx prog t v)) ") "
                                (smt-eq prog pt (get (::p a) v) (get (::p b) v)) ")")))))
        (contains? (:struct-map prog) t)
        (let [sd (get (:struct-map prog) t)]
          (smt-and (for [[_ fz fty] (:fields sd)] (smt-eq prog fty (get a fz) (get b fz)))))
        (c/vec? t) (smt-and (map #(smt-eq prog (nth t 2) %1 %2) a b))
        (contains? (:array-map prog) t)
        (let [elem (:elem (get (:array-map prog) t))]
          (smt-and (map #(smt-eq prog elem %1 %2) a b)))
        :else (throw (ex-info (str "eq unsupported for " (c/tname t)) {:type t}))))

;; The store: a let-mut variable is a cell {::cell (atom sym-val) ::ty T}
;; in env, as in malm.interp, and a &mut argument is the caller's cell
;; itself. Encoding runs every path in turn, so where paths join (if,
;; match, and/or, or-else, block, loop) each path's snapshot of the live
;; cells is taken and the cells are set to their values merged under the
;; paths' conditions: SSA over the places set! writes.
(defn cell? [v] (and (map? v) (contains? v ::cell)))

(defn new-cell! [st t v]
  (let [cl {::cell (atom v) ::ty t}]
    (swap! (:cells st) conj cl)
    cl))

(defn drop-cells! [st cls]
  (let [gone (set (map ::cell cls))]
    (swap! (:cells st) (fn [cs] (filterv #(not (gone (::cell %))) cs)))))

(defn snap [st]
  (into {} (map (fn [cl] [(::cell cl) @(::cell cl)])) @(:cells st)))

(defn restore! [_st s]
  (doseq [[a v] s] (reset! a v)))

(declare combine-exits)

(defn join-store!
  "Sets each live cell to its value merged over exits [[pc snapshot]]."
  [st prog exits]
  (let [exits (remove #(= "false" (first %)) exits)]
    (when (seq exits)
      (doseq [cl @(:cells st)
              :let [a (::cell cl)]]
        (reset! a (combine-exits st prog (::ty cl) (map (fn [[pc s]] [pc (get s a @a)]) exits)))))))

(defn deref-local [v] (if (cell? v) @(::cell v) v))

;; Indices against a length known only symbolically: both widened to w bits.
(defn widen [w t x]
  (let [b (c/int-bits t)]
    (if (= w b) x
        (str "((_ " (if (c/signed? t) "sign_extend " "zero_extend ") (- w b) ") " x ")"))))

(def wide-bits 66)

(defn select-elem
  "Element iv (of int type it) of es, an ite chain; the last one when iv
  is out of range, where a :bounds trap already stands."
  [st prog et it iv es]
  (let [n (count es)
        bits (c/int-bits it)
        ks (filter #(c/fits? it %) (range (dec n)))
        k (lit-val it iv)]
    (cond (zero? n) (dummy-val prog et)
          k (nth es (if (< -1 k n) k (dec n)))
          :else (reduce (fn [acc k]
                          (smt-ite st prog et (str "(= " iv " " (bv-lit bits k) ")") (nth es k) acc))
                        (nth es (dec n))
                        (reverse ks)))))

(declare enc-expr enc-tail enc-call)

(defn check-struct-inv! [st prog sty sv pc]
  (when-let [sd (get (:struct-map prog) sty)]
    (doseq [inv (:invariant sd)]
      (let [iv (enc-expr st prog sv pc inv)]
        (add-trap! st :contract pc (str "(not " iv ")"))))))

(defn check-deep-inv!
  "Traps (:contract, on pc) unless v of type t keeps the invariant of every
  struct it holds, as malm.interp/check-deep-inv: payloads on their flag or
  tag."
  [st prog t v pc]
  (when (c/carries-inv? (c/prog-inv-maps prog) t)
    (cond
      (c/opt? t) (check-deep-inv! st prog (second t) (::v v) (smt-and [pc (::some v)]))
      (c/err-union? t) (check-deep-inv! st prog (second t) (::v v) (smt-and [pc (::ok v)]))
      (contains? (:union-map prog) t)
      (doseq [[var pt] (:payload (get (:union-map prog) t)) :when pt]
        (check-deep-inv! st prog pt (get (::p v) var)
                         (smt-and [pc (str "(= " (::tag v) " " (bv-lit 8 (union-idx prog t var)) ")")])))
      (contains? (:struct-map prog) t)
      (do (doseq [[_ fz fty] (:fields (get (:struct-map prog) t))]
            (check-deep-inv! st prog fty (get v fz) pc))
          (check-struct-inv! st prog t v pc))
      (contains? (:array-map prog) t)
      (doseq [x v] (check-deep-inv! st prog (:elem (get (:array-map prog) t)) x pc)))))

(defn exit-invs!
  "The struct invariants f keeps on return (malm.check :inv-ret,
  :inv-refs): its value and its &mut parameters as it leaves them."
  [st prog f env val exit-pc]
  (when (:inv-ret f) (check-deep-inv! st prog (:ret f) val exit-pc))
  (doseq [i (:inv-refs f) :let [[z t] (nth (:params f) i)]]
    (check-deep-inv! st prog t (deref-local (get env z)) exit-pc)))

(defn enc-arith [st f t a b pc]
  (let [x (lit-val t a) y (lit-val t b)]
    (if (and x y)
      (try (bv-lit (c/int-bits t) (interp/arith f t x y))
           (catch clojure.lang.ExceptionInfo ex
             (add-trap! st (::interp/trap (ex-data ex)) pc "true")
             (bv-lit (c/int-bits t) 0)))
      (enc-arith* st f t a b pc))))

(defn enc-arith* [st f t a b pc]
  (let [r (arith-range f (range-of st t a) (range-of st t b))]
    (if (and r (within? r (c/int-range t)))
      (note-range! st t (define-var! st "r" (scalar-sort t)
                          (case f
                            "+" (str "(bvadd " a " " b ")")
                            "-" (str "(bvsub " a " " b ")")
                            "*" (str "(bvmul " a " " b ")")
                            ("min" "max") (str "(ite " ((if (= f "min") bv-lt bv-gt) t a b) " " a " " b ")")))
                   r)
      (enc-arith** st f t a b pc))))

(defn enc-arith** [st f t a b pc]
  (let [bits (c/int-bits t)
        sgn (c/signed? t)]
    (case f
      "+" (do (if sgn
                (let [s (define-var! st "add" (str "(_ BitVec " (inc bits) ")")
                                     (str "(bvadd ((_ sign_extend 1) " a ") ((_ sign_extend 1) " b "))"))]
                  (add-trap! st :overflow pc (str "(not (= ((_ extract " bits " " bits ") " s ") ((_ extract " (dec bits) " " (dec bits) ") " s ")))")))
                (let [s (define-var! st "add" (str "(_ BitVec " (inc bits) ")")
                                     (str "(bvadd ((_ zero_extend 1) " a ") ((_ zero_extend 1) " b "))"))]
                  (add-trap! st :overflow pc (str "(= ((_ extract " bits " " bits ") " s ") #b1)"))))
              (define-var! st "r" (str "(_ BitVec " bits ")") (str "(bvadd " a " " b ")")))
      "-" (do (if sgn
                (let [s (define-var! st "sub" (str "(_ BitVec " (inc bits) ")")
                                     (str "(bvsub ((_ sign_extend 1) " a ") ((_ sign_extend 1) " b "))"))]
                  (add-trap! st :overflow pc (str "(not (= ((_ extract " bits " " bits ") " s ") ((_ extract " (dec bits) " " (dec bits) ") " s ")))")))
                (add-trap! st :overflow pc (str "(bvult " a " " b ")")))
              (define-var! st "r" (str "(_ BitVec " bits ")") (str "(bvsub " a " " b ")")))
      ;; Z3's no-overflow predicates: a double-width product per multiply
      ;; made a loop of them too big to bit-blast (clip's boxes-area)
      "*" (do (add-trap! st :overflow pc (str "(" (if sgn "bvsmulo " "bvumulo ") a " " b ")"))
              (define-var! st "r" (str "(_ BitVec " bits ")") (str "(bvmul " a " " b ")")))
      "+%" (define-var! st "r" (str "(_ BitVec " bits ")") (str "(bvadd " a " " b ")"))
      "-%" (define-var! st "r" (str "(_ BitVec " bits ")") (str "(bvsub " a " " b ")"))
      "*%" (define-var! st "r" (str "(_ BitVec " bits ")") (str "(bvmul " a " " b ")"))
      "quot" (do (add-trap! st :div-zero pc (str "(= " b " " (bv-lit bits 0) ")"))
                 (when sgn
                   (add-trap! st :overflow pc (str "(and (= " a " " (bv-min-signed bits) ") (= " b " " (bv-neg-one bits) "))")))
                 (define-var! st "r" (str "(_ BitVec " bits ")")
                              (str "(" (if sgn "bvsdiv " "bvudiv ") a " " b ")")))
      "rem" (do (add-trap! st :div-zero pc (str "(= " b " " (bv-lit bits 0) ")"))
                (define-var! st "r" (str "(_ BitVec " bits ")")
                             (if sgn
                               (str "(ite (= " b " " (bv-neg-one bits) ") " (bv-lit bits 0) " (bvsrem " a " " b "))")
                               (str "(bvurem " a " " b ")"))))
      "bit-and" (define-var! st "r" (str "(_ BitVec " bits ")") (str "(bvand " a " " b ")"))
      "bit-or" (define-var! st "r" (str "(_ BitVec " bits ")") (str "(bvor " a " " b ")"))
      "bit-xor" (define-var! st "r" (str "(_ BitVec " bits ")") (str "(bvxor " a " " b ")"))
      "shl" (do (add-trap! st :overflow pc
                           (if sgn
                             (str "(or (bvslt " b " " (bv-lit bits 0) ") (bvsge " b " " (bv-lit bits bits) "))")
                             (str "(bvuge " b " " (bv-lit bits bits) ")")))
                (define-var! st "r" (str "(_ BitVec " bits ")") (str "(bvshl " a " " b ")")))
      "shr" (do (add-trap! st :overflow pc
                           (if sgn
                             (str "(or (bvslt " b " " (bv-lit bits 0) ") (bvsge " b " " (bv-lit bits bits) "))")
                             (str "(bvuge " b " " (bv-lit bits bits) ")")))
                (define-var! st "r" (str "(_ BitVec " bits ")")
                             (str "(" (if sgn "bvashr " "bvlshr ") a " " b ")")))
      "min" (define-var! st "r" (str "(_ BitVec " bits ")") (str "(ite " (bv-lt t a b) " " a " " b ")"))
      "max" (define-var! st "r" (str "(_ BitVec " bits ")") (str "(ite " (bv-gt t a b) " " a " " b ")")))))

(defn combine-exits [st prog ty pairs]
  (let [pairs (remove #(= "false" (first %)) pairs)]
    (cond (empty? pairs) (dummy-val prog ty)
          (= 1 (count pairs)) (second (first pairs))
          :else (reduce (fn [acc [c v]] (smt-ite st prog ty c v acc))
                        (second (last pairs))
                        (reverse (butlast pairs))))))

(defn merge-breaks [b1 b2]
  (merge-with into b1 b2))

(defn exit-result
  "A form's result from its exits [[pc val store]]: the value and the
  store merged over them."
  [st prog ty exits recurs breaks]
  (join-store! st prog (map (fn [[pc _ s]] [pc s]) exits))
  {:val (if (= :never ty) (dummy-val prog :bool) (combine-exits st prog ty (map (fn [[pc v]] [pc v]) exits)))
   :exit-pc (smt-or (map first exits))
   :recurs recurs
   :breaks breaks})

(declare enc-expr enc-tail enc-call fresh-val assume-type-invs!)

(defn- mutated-roots
  "Set of cell root names written by :set or passed as :ref inside e."
  [e]
  (into #{}
        (keep (fn [x]
                (when (map? x)
                  (case (:op x)
                    :set (:root x)
                    :ref (:z x)
                    nil))))
        (tree-seq coll? seq e)))

(defn- enc-expr-no-traps
  "Encodes e for an assumed invariant/variant premise without adding trap obligations
  (those traps are checked separately in the base case and inductive step)."
  [st prog env pc e]
  (enc-expr (assoc st :traps (atom [])) prog env pc e))

(defn enc-loop-inductive
  "Inductive 1-step verification of a loop with :invariant (and optional :variant/:bound).
  1. Checks base case on entry bindings.
  2. Havocs loop bindings and any mutable cells written in the body, assumes the
     invariants + struct invariants + non-negative variant, runs the body once.
  3. Checks invariant preservation and strict variant decrease on every recur.
  4. Returns the symbolic exit state (where invariant AND exit condition hold)."
  [st prog env pc e]
  (reset! (:inductive st) true)
  (let [invs (:invariant e)
        bd (or (:variant e) (:bound e))
        env0 (reduce (fn [en [z _ init]] (assoc en z (enc-expr st prog en pc init))) env (:binds e))]
    ;; 1. Base case (short-circuit pc across invariant conjunctions)
    (loop [[iv & more] invs cur-pc pc]
      (when iv
        (let [v (enc-expr st prog env0 cur-pc iv)]
          (add-trap! st :invariant cur-pc (str "(not " v ")") {:clause-name (:clause-name iv) :phase :base})
          (recur more (smt-and [cur-pc v])))))
    (when bd
      (let [b0 (enc-expr st prog env0 pc bd)
            bt (:ty bd)]
        (when (c/signed? bt)
          (add-trap! st :bound pc (str "(bvslt " b0 " " (bv-lit (c/int-bits bt) 0) ")") {:phase :base}))))
    ;; 2. Inductive step (havoc loop bindings + mutated cells)
    (let [muts (mutated-roots (:body e))
          havoc-env (reduce (fn [en [z ty _]]
                              (let [fv (fresh-val st prog ty)]
                                (assume-type-invs! st prog ty fv pc)
                                (assoc en z fv)))
                            env (:binds e))
          _ (doseq [cl @(:cells st)
                    :let [rz (some (fn [[k v]] (when (and (cell? v) (= (::cell v) (::cell cl))) k)) env)]
                    :when (and rz (contains? muts rz))]
              (let [fv (fresh-val st prog (::ty cl))]
                (assume-type-invs! st prog (::ty cl) fv pc)
                (reset! (::cell cl) fv)))
          inv-conds (mapv #(enc-expr-no-traps st prog havoc-env pc %) invs)
          b-pre (when bd (enc-expr-no-traps st prog havoc-env pc bd))
          b-nonneg (when (and bd (c/signed? (:ty bd)))
                     (str "(bvsge " b-pre " " (bv-lit (c/int-bits (:ty bd)) 0) ")"))
          inv-ok (define-bool st "linv" (smt-and (cond-> inv-conds b-nonneg (conj b-nonneg))))
          step-pc (define-bool st "lstep" (smt-and [pc inv-ok]))
          {:keys [val exit-pc recurs breaks]} (enc-tail st prog havoc-env step-pc (:body e))
          exits (if (not= exit-pc "false") [[exit-pc val (snap st)]] [])
          my-recurs (filter #(= (:id e) (:id %)) recurs)
          other-recurs (remove #(= (:id e) (:id %)) recurs)]
      ;; 3. Check preservation + variant decrease on each recur
      (doseq [r my-recurs]
        (restore! st (:store r))
        (let [rec-env (reduce (fn [en [idx [z _ _]]] (assoc en z (nth (:args r) idx)))
                              havoc-env (map-indexed vector (:binds e)))]
          (loop [[iv & more] invs cur-pc (:pc r)]
            (when iv
              (let [v (enc-expr st prog rec-env cur-pc iv)]
                (add-trap! st :invariant cur-pc (str "(not " v ")") {:clause-name (:clause-name iv) :phase :step})
                (recur more (smt-and [cur-pc v])))))
          (when bd
            (let [b-next (enc-expr st prog rec-env (:pc r) bd)
                  bt (:ty bd)]
              (when (c/signed? bt)
                (add-trap! st :bound (:pc r) (str "(bvslt " b-next " " (bv-lit (c/int-bits bt) 0) ")") {:phase :step}))
              (add-trap! st :bound (:pc r) (bv-ge bt b-next b-pre) {:phase :step})))))
      ;; 4. Post-loop exit state: for statement-position loops inside :do,
      ;;    assert inv-ok on the fresh havoc state under pc (sound because
      ;;    base case + inductive step above verify inv holds at every exit).
      (when (seq exits)
        (emit-decl! st (if (= pc "true")
                         (str "(assert " inv-ok ")")
                         (str "(assert (=> " pc " " inv-ok "))"))))
      (exit-result st prog (:ty e) exits other-recurs breaks))))

(defn enc-loop
  "When :invariant is given, proves the loop inductively in 1 step (arbitrary trip counts).
  Otherwise unrolls: up to :max recurs (one more traps :bound) or, without
  :max, up to the state's :unroll; a path that would recur past those is
  recorded in :caps, which verify-fn asks Z3 about after the traps."
  [st prog env pc e]
  (if (seq (:invariant e))
    (enc-loop-inductive st prog env pc e)
    (let [mx (or (:max e) (:unroll st))
          bd (or (:bound e) (:variant e))
          env0 (reduce (fn [en [z _ init]] (assoc en z (enc-expr st prog en pc init))) env (:binds e))
          b0 (when bd
               (let [bv (enc-expr st prog env0 pc bd)
                     bt (:ty bd)]
                 (when (c/signed? bt)
                   (add-trap! st :bound pc (str "(bvslt " bv " " (bv-lit (c/int-bits bt) 0) ")")))
                 bv))]
      (loop [iter 0 cur-env env0 cur-pc pc prev-b b0 exits [] all-breaks {}]
        (let [{:keys [val exit-pc recurs breaks]} (enc-tail st prog cur-env cur-pc (:body e))
              exits (if (not= exit-pc "false") (conj exits [exit-pc val (snap st)]) exits)
              all-breaks (merge-breaks all-breaks breaks)
              my-recurs (filter #(= (:id e) (:id %)) recurs)
              other-recurs (remove #(= (:id e) (:id %)) recurs)
              rec-pc (smt-or (map :pc my-recurs))]
          (cond
            (= rec-pc "false")
            (exit-result st prog (:ty e) exits other-recurs all-breaks)

            (>= iter mx)
            (do (if (:max e)
                  (add-trap! st :bound rec-pc "true")
                  (swap! (:caps st) conj rec-pc))
                (exit-result st prog (:ty e) exits other-recurs all-breaks))

            :else
            (let [next-pc (define-bool st "lpc" rec-pc)
                  _ (join-store! st prog (map (juxt :pc :store) my-recurs))
                  next-env (reduce (fn [en [idx [z ty _]]]
                                     (assoc en z (combine-exits st prog ty (map (fn [r] [(:pc r) (nth (:args r) idx)]) my-recurs))))
                                   cur-env (map-indexed vector (:binds e)))
                  next-b (when bd
                           (let [nb (enc-expr st prog next-env next-pc bd)
                                 bt (:ty bd)]
                             (when (c/signed? bt)
                               (add-trap! st :bound next-pc (str "(bvslt " nb " " (bv-lit (c/int-bits bt) 0) ")")))
                             (add-trap! st :bound next-pc (bv-ge bt nb prev-b))
                             nb))]
              (recur (inc iter) next-env next-pc next-b exits all-breaks))))))))

(defn enc-if
  "Two tail branches under condition cv: fa and fb take their path
  condition and give enc-tail's result. Each starts from the store as it
  is now; after it the store is the two merged."
  [st prog pc cv ty fa fb]
  (case cv
    "true" (fa pc)
    "false" (fb pc)
    (enc-if* st prog pc cv ty fa fb)))

(defn enc-if* [st prog pc cv ty fa fb]
  (let [pc-t (define-bool st "pct" (smt-and [pc cv]))
        pc-f (define-bool st "pcf" (smt-and [pc (smt-not cv)]))
        s0 (snap st)
        ra (fa pc-t)
        sa (snap st)
        _ (restore! st s0)
        rb (fb pc-f)
        ex (smt-or [(:exit-pc ra) (:exit-pc rb)])
        v (cond (= :never ty) (dummy-val prog :bool)
                (= "false" (:exit-pc ra)) (:val rb)
                (= "false" (:exit-pc rb)) (:val ra)
                :else (smt-ite st prog ty cv (:val ra) (:val rb)))]
    (cond (= "false" (:exit-pc rb)) (restore! st sa)
          (= "false" (:exit-pc ra)) nil
          :else (join-store! st prog [[cv sa] ["true" (snap st)]]))
    {:val v :exit-pc ex
     :recurs (into (:recurs ra) (:recurs rb))
     :breaks (merge-breaks (:breaks ra) (:breaks rb))}))

(defn enc-branch
  "x evaluated only when c holds (and's and or's second operand, or-else's
  fallback): f gives its value under that path condition; the store after
  is merged."
  [st prog pc c f]
  (let [s0 (snap st)
        v (f (smt-and [pc c]))]
    (join-store! st prog [[c (snap st)] ["true" s0]])
    v))

(defn fresh-val
  "A fresh symbolic value of type t (for (uninit A), inductive havoc, or opaque calls)."
  [st prog t]
  (cond (scalar? t) (let [v (fresh st "undef")]
                      (when (c/float-type? t) (reset! (:fp st) true))
                      (emit-decl! st (str "(declare-const " v " " (scalar-sort t) ")"))
                      v)
        (contains? (:enum-map prog) t)
        (let [v (fresh st "undef")
              cnt (count (:variants (get (:enum-map prog) t)))]
          (emit-decl! st (str "(declare-const " v " " enum-sort ")"))
          (emit-decl! st (str "(assert (bvult " v " " (bv-lit 8 cnt) "))"))
          v)
        (c/opt? t) {::some (fresh-val st prog :bool) ::v (fresh-val st prog (second t))}
        (contains? (:union-map prog) t)
        (let [un (get (:union-map prog) t)
              tv (fresh st "utag")]
          (emit-decl! st (str "(declare-const " tv " " enum-sort ")"))
          (emit-decl! st (str "(assert (bvult " tv " " (bv-lit 8 (count (:variants un))) "))"))
          {::tag tv
           ::p (into {} (for [[v pt] (:payload un)] [v (fresh-val st prog pt)]))})
        (c/err-union? t)
        {::ok (fresh-val st prog :bool)
         ::v (when (not= :void (second t)) (fresh-val st prog (second t)))
         ::e (fresh-val st prog (nth t 2))}
        (c/vec? t)
        (vec (repeatedly (second t) #(fresh-val st prog (nth t 2))))
        (contains? (:struct-map prog) t)
        (into {} (for [[_ fz fty] (:fields (get (:struct-map prog) t))] [fz (fresh-val st prog fty)]))
        (contains? (:array-map prog) t)
        (let [ai (get (:array-map prog) t)]
          (vec (repeatedly (:len ai) #(fresh-val st prog (:elem ai)))))
        :else (throw (ex-info (str "no value for " (c/tname t)) {:type t}))))

(defn lit-idx
  "The index a step's value iv is when a literal in range, else nil."
  [step iv]
  (when-let [k (lit-val (:ty (:idx step)) iv)]
    (when (< -1 k (:len step)) k)))

(defn put-path
  "old with the place under path (steps, their index values ivs) set to v."
  [st prog old path ivs v]
  (if (empty? path)
    v
    (let [[step & more] path
          [iv & ivs'] ivs]
      (if (:field step)
        (assoc old (:field step) (put-path st prog (get old (:field step)) more ivs' v))
        (let [k (lit-idx step iv)
              it (:ty (:idx step))
              bits (c/int-bits it)]
          (if k
            (assoc old k (put-path st prog (nth old k) more ivs' v))
            (vec (map-indexed (fn [j el]
                                (if (c/fits? it j)
                                  (smt-ite st prog (:ty step) (str "(= " iv " " (bv-lit bits j) ")")
                                           (put-path st prog el more ivs' v) el)
                                  el))
                              old))))))))

(defn enc-set
  "(set! place v), in malm.interp's order: the index expressions root
  first, then the value, then each index's bounds; the write. No struct
  invariant until the next call or return (malm.check :inv-args)."
  [st prog env pc e]
  (let [path (:path e)
        ivs (mapv #(when (:idx %) (enc-expr st prog env pc (:idx %))) path)
        v (enc-expr st prog env pc (:v e))
        cl (get env (:root e))
        _ (assert (cell? cl) (:root e))
        _ (doseq [[step iv] (map vector path ivs) :when (:idx step)]
            (add-trap! st :bounds pc (idx-oob-pred (:ty (:idx step)) iv (:len step))))
        new (put-path st prog @(::cell cl) path ivs v)]
    (reset! (::cell cl) new)
    v))

(defn enc-for
  "A for-range: when :invariant is given, proves inductively in 1 step for arbitrary bounds;
  otherwise unrolls up to :max iterations, or end - start when both are literals."
  [st prog env pc e]
  (let [lo (enc-expr st prog env pc (:lo e))
        hi (enc-expr st prog env pc (:hi e))
        t (:ty (:lo e))
        bits (c/int-bits t)
        w (+ 2 bits)
        ext #(widen w t %)
        lits? (and (= :lit (:op (:lo e))) (= :lit (:op (:hi e))))]
    (when (and (:max e) (not lits?))
      (add-trap! st :bound pc (str "(bvsgt (bvsub " (ext hi) " " (ext lo) ") " (bv-lit w (:max e)) ")")))
    (when (and (:max e) lits? (> (max 0 (-' (:v (:hi e)) (:v (:lo e)))) (:max e)))
      (add-trap! st :bound pc "true"))
    (if (seq (:invariant e))
      (do
        (reset! (:inductive st) true)
        (let [invs (:invariant e)
              muts (mutated-roots (:body e))
              ;; Base case at i = lo
              base-env (assoc env (:z e) lo)
              _ (doseq [iv invs]
                  (add-trap! st :invariant pc (str "(not " (enc-expr st prog base-env pc iv) ")")
                             {:clause-name (:clause-name iv) :phase :base}))
              ;; Inductive step at arbitrary i with lo <= i < hi
              iv-sym (fresh-val st prog t)
              _ (doseq [cl @(:cells st)
                        :let [rz (some (fn [[k v]] (when (and (cell? v) (= (::cell v) (::cell cl))) k)) env)]
                        :when (and rz (contains? muts rz))]
                  (let [fv (fresh-val st prog (::ty cl))]
                    (assume-type-invs! st prog (::ty cl) fv pc)
                    (reset! (::cell cl) fv)))
              step-env (assoc env (:z e) iv-sym)
              in-range (smt-and [(bv-le t lo iv-sym) (bv-lt t iv-sym hi)])
              inv-conds (mapv #(enc-expr-no-traps st prog step-env pc %) invs)
              step-pc (define-bool st "fstep" (smt-and (into [pc in-range] inv-conds)))
              _ (enc-expr st prog step-env step-pc (:body e))
              next-i (define-var! st "fnext" (scalar-sort t) (str "(bvadd " iv-sym " " (bv-lit bits 1) ")"))
              next-env (assoc env (:z e) next-i)]
          (doseq [iv invs]
            (add-trap! st :invariant step-pc (str "(not " (enc-expr st prog next-env step-pc iv) ")")
                       {:clause-name (:clause-name iv) :phase :step}))
          ;; Post-loop state: havoc mutated cells with invariant holding at i = max(lo, hi)
          (let [end-i (define-var! st "fend" (scalar-sort t) (str "(ite " (bv-lt t lo hi) " " hi " " lo ")"))]
            (doseq [cl @(:cells st)
                    :let [rz (some (fn [[k v]] (when (and (cell? v) (= (::cell v) (::cell cl))) k)) env)]
                    :when (and rz (contains? muts rz))]
              (let [fv (fresh-val st prog (::ty cl))]
                (assume-type-invs! st prog (::ty cl) fv pc)
                (reset! (::cell cl) fv)))
            (let [end-env (assoc env (:z e) end-i)]
              (doseq [iv invs]
                (let [v (enc-expr-no-traps st prog end-env pc iv)]
                  (emit-decl! st (if (= pc "true") (str "(assert " v ")") (str "(assert (=> " pc " " v "))")))))))
          nil))
      (let [n (cond lits? (max 0 (-' (:v (:hi e)) (:v (:lo e))))
                    (:max e) (:max e)
                    :else (throw (ex-info "for-range needs {:max N} (or {:invariant [...]} or literal bounds) for Z3: not proved" {})))]
        (when (and lits? (nil? (:max e)) (> n (max (:unroll st) 256)))
          (throw (ex-info (str "for-range span " n " is too large to unroll without {:max N}: not proved") {:span n})))
        (dotimes [k (min n (or (:max e) n))]
          (if lits?
            (enc-expr st prog (assoc env (:z e) (bv-lit bits (+' (:v (:lo e)) k))) (live st pc) (:body e))
            (let [cv (define-bool st "fit" (str "(bvslt (bvadd " (ext lo) " " (bv-lit w k) ") " (ext hi) ")"))
                  pc-k (define-bool st "fpc" (smt-and [(live st pc) cv]))
                  i (define-var! st "fi" (scalar-sort t) (str "(bvadd " lo " " (bv-lit bits k) ")"))
                  s0 (snap st)]
              (enc-expr st prog (assoc env (:z e) i) pc-k (:body e))
              (join-store! st prog [[cv (snap st)] ["true" s0]]))))
        nil))))

(defn as-slice
  "A slice's value, or an array's as a slice of all of it."
  [prog t v]
  (if (c/slice? t) v {::len (bv-lit 64 (:len (get (:array-map prog) t))) ::elems v}))

(defn slice-oob
  "i (of int type it) is not below the slice's length."
  [it iv len]
  (let [w wide-bits
        x (widen w it iv)]
    (str "(or (bvslt " x " " (bv-lit w 0) ") (bvsge " x " " (widen w :usize len) "))")))

(defn enc-subslice
  "(subslice s lo hi): :bounds unless 0 <= lo <= hi <= len; element j is
  s's element lo + j."
  [st prog env pc e]
  (let [sv (as-slice prog (:ty (:s e)) (enc-expr st prog env pc (:s e)))
        lo (enc-expr st prog env pc (:lo e))
        hi (enc-expr st prog env pc (:hi e))
        lt (:ty (:lo e)) ht (:ty (:hi e))
        w wide-bits
        wlo (widen w lt lo) whi (widen w ht hi)
        et (second (:ty e))
        es (::elems sv)
        n (count es)]
    (add-trap! st :bounds pc (str "(or (bvslt " wlo " " (bv-lit w 0) ") (bvsgt " wlo " " whi ") (bvsgt " whi " " (widen w :usize (::len sv)) "))"))
    {::len (narrow-range! st :usize (define-var! st "slen" (scalar-sort :usize) (str "((_ extract 63 0) (bvsub " whi " " wlo "))"))
                          [0 (second (range-of st :usize (::len sv)))])
     ::elems (vec (for [j (range n) :when (pos? n)]
                    (reduce (fn [acc k]
                              (smt-ite st prog et (str "(= " wlo " " (bv-lit w (- k j)) ")") (nth es k) acc))
                            (nth es (dec n))
                            (range (- n 2) (dec j) -1))))}))

(defn enc-tail [st prog env pc e]
  (case (:op e)
    :let-mut (let [[env2 cls] (reduce (fn [[en cls] [z t init]]
                                        (let [cl (new-cell! st t (enc-expr st prog en pc init))]
                                          [(assoc en z cl) (conj cls cl)]))
                                      [env []] (:binds e))
                   r (enc-tail st prog env2 pc (:body e))]
               (drop-cells! st cls)
               r)
    :let (let [env2 (reduce (fn [en [z _ init]] (assoc en z (enc-expr st prog en pc init))) env (:binds e))]
           (enc-tail st prog env2 pc (:body e)))
    :do (do (doseq [s (:stmts e)] (enc-expr st prog env pc s))
            (enc-tail st prog env pc (:ret e)))
    :if (enc-if st prog pc (enc-expr st prog env pc (:c e)) (:ty e)
                #(enc-tail st prog env % (:a e))
                #(enc-tail st prog env % (:b e)))
    :if-some (let [ov (enc-expr st prog env pc (:e e))]
               (enc-if st prog pc (::some ov) (:ty e)
                       #(enc-tail st prog (assoc env (:z e) (::v ov)) % (:a e))
                       #(enc-tail st prog env % (:b e))))
    ;; a match is a chain of ifs on the variant, the last case the else;
    ;; a bound payload is the variant's own (union) or the value or error
    :match (let [v (enc-expr st prog env pc (:e e))
                 et (:ty (:e e))
                 [tag-of payload-of]
                 (case (:kind e)
                   :union [(fn [k] (str "(= " (::tag v) " " (bv-lit 8 (union-idx prog et k)) ")"))
                           (fn [k] (get (::p v) k))]
                   :err-union [(fn [k] (if (= k "ok") (::ok v) (smt-not (::ok v))))
                               (fn [k] (if (= k "ok") (::v v) (::e v)))]
                   [(fn [k] (str "(= " v " " (bv-lit 8 (enum-idx prog et k)) ")")) (constantly nil)])
                 env-of (fn [k] (if-let [z (get (:binds e) k)] (assoc env z (payload-of k)) env))]
             ((fn chain [pc cases]
                (let [[[k b] & more] cases]
                  (if (empty? more)
                    (enc-tail st prog (env-of k) pc b)
                    (enc-if st prog pc (tag-of k) (:ty e)
                            #(enc-tail st prog (env-of k) % b)
                            #(chain % more)))))
              pc (:cases e)))
    :loop (enc-loop st prog env pc e)
    :recur (let [args (mapv #(enc-expr st prog env pc %) (:args e))]
             {:val nil :exit-pc "false"
              :recurs [{:id (:id e) :pc (live st pc) :args args :store (snap st)}]
              :breaks {}})
    ;; breaks to this block from inside an expression come back here
    :block (let [n0 (count @(:left st))
                 {:keys [val exit-pc recurs breaks]} (enc-tail st prog env pc (:body e))
                 lbl (:label e)
                 [before since] (split-at n0 @(:left st))
                 _ (reset! (:left st) (into (vec before) (remove #(= lbl (first %)) since)))
                 my-breaks (into (get breaks lbl []) (keep (fn [[l p v s]] (when (= l lbl) [p v s])) since))
                 exits (cond-> my-breaks (not= exit-pc "false") (conj [exit-pc val (snap st)]))]
             (exit-result st prog (:ty e) exits recurs (dissoc breaks lbl)))
    :break (let [v (enc-expr st prog env pc (:v e))]
             {:val nil :exit-pc "false" :recurs []
              :breaks {(:label e) [[(live st pc) v (snap st)]]}})
    (let [v (enc-expr st prog env pc e)]
      {:val v :exit-pc (live st pc) :recurs [] :breaks {}})))

(defn enc-float-arith [st f t a b]
  (reset! (:fp st) true)
  (define-var! st "fr" (scalar-sort t)
    (case f
      ;; IEEE minNum and maxNum as malm.interp has them: a NaN operand gives
      ;; the other, and -0.0 is below 0.0 (SMT-LIB's fp.min leaves it open)
      ("min" "max")
      (let [[lt pick-a-on-tie] (if (= f "min") ["fp.lt" (str "(fp.isNegative " a ")")] ["fp.gt" (str "(not (fp.isNegative " a "))")])]
        (str "(ite (fp.isNaN " a ") " b " (ite (fp.isNaN " b ") " a
             " (ite (" lt " " a " " b ") " a " (ite (" lt " " b " " a ") " b
             " (ite " pick-a-on-tie " " a " " b ")))))"))
      (str "(" (case f "+" "fp.add" "-" "fp.sub" "*" "fp.mul" "/" "fp.div") " RNE " a " " b ")"))))

(defn enc-as
  "(as T x): integers as before; float to integer toward zero, :cast when
  NaN, infinite or out of T's range; integer or float to float the nearest
  value, ties to even."
  [st prog env pc e]
  (let [av (enc-expr st prog env pc (:e e))
        ft (:ty (:e e))
        tt (:ty e)]
    (cond
      (c/float-type? tt)
      (do (reset! (:fp st) true)
          (define-var! st "as" (scalar-sort tt)
            (let [[eb sb] (if (= tt :f32) [8 24] [11 53])]
              (cond (c/float-type? ft) (str "((_ to_fp " eb " " sb ") RNE " av ")")
                    (c/signed? ft) (str "((_ to_fp " eb " " sb ") RNE " av ")")
                    :else (str "((_ to_fp_unsigned " eb " " sb ") RNE " av ")")))))
      (c/float-type? ft)
      (let [[lo hi] (c/int-range tt)
            tz (define-var! st "tz" (scalar-sort ft) (str "(fp.roundToIntegral RTZ " av ")"))]
        (reset! (:fp st) true)
        ;; lo and hi + 1 are 0 or powers of two, exact in any float type
        (add-trap! st :cast pc (str "(or (fp.isNaN " av ") (fp.isInfinite " av ") (fp.lt " tz " " (fp-const ft (double lo))
                                    ") (fp.geq " tz " " (fp-const ft (double (inc' hi))) "))"))
        (define-var! st "as" (scalar-sort tt)
          (str "((_ " (if (c/signed? tt) "fp.to_sbv " "fp.to_ubv ") (c/int-bits tt) ") RTZ " av ")")))
      :else
      (let [r (range-of st ft av)]
        (if (within? r (c/int-range tt))
          (let [v (coerce-bv ft tt av)]
            (if (lit-val tt v) v (note-range! st tt (define-var! st "as" (scalar-sort tt) v) r)))
          (do (add-trap! st :cast pc (cast-oob-pred ft tt av))
              (define-var! st "as" (scalar-sort tt) (coerce-bv ft tt av))))))))

(defn enc-expr [st prog env pc e]
  (case (:op e)
    :set (enc-set st prog env pc e)
    :for (enc-for st prog env pc e)
    ;; a &mut argument: the variable's cell, which the callee shares
    :ref (let [cl (get env (:z e))] (assert (cell? cl) (:z e)) cl)
    :uninit (fresh-val st prog (:ty e))
    :len (::len (as-slice prog (:ty (:e e)) (enc-expr st prog env pc (:e e))))
    (:cref :aget-ref) (enc-expr st prog env pc (:e e))
    :simd-splat (vec (repeat (:n e) (enc-expr st prog env pc (:v e))))
    :simd-vec (mapv #(enc-expr st prog env pc %) (:args e))
    :simd-lane (let [vv (enc-expr st prog env pc (:v e))
                     in (:idx e)
                     iv (enc-expr st prog env pc in)]
                 (add-trap! st :bounds pc (idx-oob-pred (:ty in) iv (:n e)))
                 (select-elem st prog (:ty e) (:ty in) iv vv))
    :simd-hadd (let [vv (enc-expr st prog env pc (:v e))
                     et (:ty e)]
                 (reduce (fn [acc x]
                           (if (c/float-type? et)
                             (enc-float-arith st "+" et acc x)
                             (enc-arith st "+" et acc x pc)))
                         vv))
    :simd-shuffle (let [a (enc-expr st prog env pc (:a e))
                        b (enc-expr st prog env pc (:b e))
                        n (:n e)]
                    (mapv #(if (< % n) (nth a %) (nth b (- % n))) (:mask e)))
    (:str-lit :nan :nan? :defer :on-err :simd-fma :extern-const :addr :addr-mut :deref :ptr-cast :container-of :zeroes :zig-expr)
    (throw (ex-info (str (name (:op e)) " is not encoded for Z3: not proved") {:op (:op e)}))
    :union-lit (assoc (dummy-val prog (:ty e)) ::tag (bv-lit 8 (union-idx prog (:ty e) (:tag e))))
    :union-val (-> (dummy-val prog (:ty e))
                   (assoc ::tag (bv-lit 8 (union-idx prog (:ty e) (:tag e))))
                   (assoc-in [::p (:tag e)] (enc-expr st prog env pc (:v e))))
    :ok (assoc (dummy-val prog (:ty e)) ::ok "true" ::v (when (:v e) (enc-expr st prog env pc (:v e))))
    :err (assoc (dummy-val prog (:ty e)) ::ok "false" ::e (enc-expr st prog env pc (:v e)))
    :try (throw (ex-info "try! is not encoded for Z3 yet: not proved" {:op :try}))
    :arr-lit (mapv #(enc-expr st prog env pc %) (:args e))
    :subslice (enc-subslice st prog env pc e)
    :sget (let [sv (enc-expr st prog env pc (:arr e))
                in (:idx e)
                iv (enc-expr st prog env pc in)]
            (add-trap! st :bounds pc (slice-oob (:ty in) iv (::len sv)))
            (select-elem st prog (:ty e) (:ty in) iv (::elems sv)))
    :enum-lit (bv-lit 8 (enum-idx prog (:ty e) (:v e)))
    :none (dummy-val prog (:ty e))
    :some {::some "true" ::v (enc-expr st prog env pc (:v e))}
    ;; the fallback runs, and can trap, only when e is nil
    :or-else (let [ov (enc-expr st prog env pc (:e e))
                   fb (enc-branch st prog pc (str "(not " (::some ov) ")") #(enc-expr st prog env % (:v e)))]
               (smt-ite st prog (:ty e) (::some ov) (::v ov) fb))
    :lit (cond (= :bool (:ty e)) (if (:v e) "true" "false")
               (c/float-type? (:ty e)) (do (reset! (:fp st) true) (fp-const (:ty e) (:v e)))
               :else (bv-lit (c/int-bits (:ty e)) (:v e)))
    :local (deref-local (get env (:z e)))
    :old (get (::old env) (:z e))
    :prove (let [pv (enc-expr st prog env pc (:e e))]
             (add-trap! st :prove pc (str "(not " pv ")") {:label (:label e) :span (:span e)})
             nil)
    :consume (do (enc-expr st prog env pc (:e e)) nil)
    :as (enc-as st prog env pc e)
    :trunc (let [av (enc-expr st prog env pc (:e e))
                 ft (:ty (:e e))
                 tt (:ty e)]
             (define-var! st "tr" (scalar-sort tt) (coerce-bv ft tt av)))
    :struct-lit (let [vals (mapv #(enc-expr st prog env pc %) (:args e))
                      sv (zipmap (:fzs e) vals)]
                  (check-struct-inv! st prog (:struct e) sv pc)
                  sv)
    :field (get (enc-expr st prog env pc (:e e)) (:fz e))
    :with (let [sv (enc-expr st prog env pc (:e e))
                nv (enc-expr st prog env pc (:v e))
                out (assoc sv (:fz e) nv)]
            (check-struct-inv! st prog (:struct e) out pc)
            out)
    :arr-repeat (vec (repeat (:len e) (enc-expr st prog env pc (:v e))))
    :aget (let [av (enc-expr st prog env pc (:arr e))
                in (:idx e)
                iv (enc-expr st prog env pc in)
                n (:len e)]
            (add-trap! st :bounds pc (idx-oob-pred (:ty in) iv n))
            (select-elem st prog (:ty e) (:ty in) iv av))
    :aset (let [av (enc-expr st prog env pc (:arr e))
                in (:idx e)
                iv (enc-expr st prog env pc in)
                vv (enc-expr st prog env pc (:v e))
                it (:ty in)
                n (:len e)
                elem (:elem (get (:array-map prog) (:ty e)))]
            (add-trap! st :bounds pc (idx-oob-pred it iv n))
            (if-let [k (when-let [k (lit-val it iv)] (when (< -1 k n) k))]
              (assoc av k vv)
              (let [bits (c/int-bits it)]
                (mapv (fn [k old]
                        (if (c/fits? it k)
                          (smt-ite st prog elem (str "(= " iv " " (bv-lit bits k) ")") vv old)
                          old))
                      (range n) av))))
    :call (let [callee (get (:by-z prog) (:fn e))
                args (mapv (fn [i a]
                             (let [v (enc-expr st prog env pc a)]
                               (when (contains? (:inv-args e) i)
                                 (check-deep-inv! st prog (:ty a) (deref-local v) pc))
                               v))
                           (range) (:args e))]
            (enc-call st prog callee args pc))
    :prim (let [f (:f e)
                [a-node b-node] (:args e)]
            (case f
              "not" (smt-not (enc-expr st prog env pc a-node))
              "and" (let [a (enc-expr st prog env pc a-node)
                          b (enc-branch st prog pc a #(enc-expr st prog env % b-node))]
                      (define-bool st "and" (smt-and [a b])))
              "or" (let [a (enc-expr st prog env pc a-node)
                         b (enc-branch st prog pc (str "(not " a ")") #(enc-expr st prog env % b-node))]
                     (define-bool st "or" (smt-or [a b])))
              ;; exact in IEEE, as malm.interp has them: round halves away
              ;; from zero (Zig's @round); sqrt rounds once to t
              ("floor" "ceil" "round" "abs" "sqrt")
              (let [a (enc-expr st prog env pc a-node)]
                (reset! (:fp st) true)
                (define-var! st "fr" (scalar-sort (:ty e))
                  (case f
                    "abs" (str "(fp.abs " a ")")
                    "sqrt" (str "(fp.sqrt RNE " a ")")
                    (str "(fp.roundToIntegral " ({"floor" "RTN " "ceil" "RTP " "round" "RNA "} f) a ")"))))
              ("exp" "sin" "cos")
              (throw (ex-info (str f " is not encoded for Z3 (libm, not IEEE): not proved") {:op :prim :f f}))
              (let [a (enc-expr st prog env pc a-node)
                    b (enc-expr st prog env pc b-node)
                    t (:ty a-node)]
                (if (c/float-type? t)
                  (case f
                    "<" (str "(fp.lt " a " " b ")")
                    "<=" (str "(fp.leq " a " " b ")")
                    ">" (str "(fp.gt " a " " b ")")
                    ">=" (str "(fp.geq " a " " b ")")
                    "=" (smt-eq prog t a b)
                    "not=" (smt-not (smt-eq prog t a b))
                    (enc-float-arith st f t a b))
                  (case f
                    "<" (or (range-cmp st f t a b) (bv-lt t a b))
                    "<=" (or (range-cmp st f t a b) (bv-le t a b))
                    ">" (or (range-cmp st f t a b) (bv-gt t a b))
                    ">=" (or (range-cmp st f t a b) (bv-ge t a b))
                    "=" (smt-eq prog t a b)
                    "not=" (smt-not (smt-eq prog t a b))
                    (if (c/vec? t)
                      (let [et (nth t 2)]
                        (mapv (fn [x y]
                                (if (c/float-type? et)
                                  (enc-float-arith st f et x y)
                                  (enc-arith st f et x y pc)))
                              a b))
                      (enc-arith st f t a b pc)))))))
    ;; a form with a tail inside an expression: a break in it to a block
    ;; outside leaves the expression too, with the store it has there
    (:let :let-mut :do :if :if-some :match :loop :recur :block :break)
    (let [r (enc-tail st prog env pc e)]
      (swap! (:left st) into (for [[l ps] (:breaks r) [p v s] ps] [l p v s]))
      (if (and (nil? (:val r)) (not (#{:void :never} (:ty e))))
        (dummy-val prog (:ty e))
        (:val r)))
    (throw (ex-info (str (name (:op e)) " is not encoded for Z3: not proved") {:op (:op e)}))))

(defn enc-call-opaque
  "Modular contract-summary call (Rattle/AnTT style): checks callee :requires,
  havocs &mut cells + creates a fresh return value, and assumes callee :ensures
  + struct invariants under pc. Records the dependency in (:assumptions st)."
  [st prog callee args pc]
  (let [cenv (zipmap (map first (:params callee)) args)
        old-map (into {} (for [i (:refs callee)
                               :let [z (first (nth (:params callee) i))]]
                           [z (deref-local (get cenv z))]))]
    (swap! (:assumptions st) conj {:kind :opaque-call
                                   :fn (:name callee)
                                   :mode (cond (:verify-pbt callee) :pbt
                                               (:opaque callee) :opaque
                                               :else :contract)})
    (doseq [req (:requires callee)]
      (let [rv (enc-expr st prog cenv pc req)]
        (add-trap! st :precondition pc (str "(not " rv ")") {:callee (:name callee) :clause-name (:clause-name req)})))
    (let [guard (live st pc)]
      ;; Havoc any &mut cells passed to callee and assume their struct invariants
      (doseq [i (:refs callee)
              :let [[z ty] (nth (:params callee) i)
                    cl (get cenv z)
                    fv (fresh-val st prog ty)]]
        (reset! (::cell cl) fv)
        (assume-type-invs! st prog ty fv guard))
      (let [ret-ty (:ret callee)
            val (when (not= :void ret-ty)
                  (let [rv (fresh-val st prog ret-ty)]
                    (assume-type-invs! st prog ret-ty rv guard)
                    rv))
            ens-env (assoc cenv (:ret-z callee) val ::old old-map)]
        (doseq [ens (:ensures callee)]
          (let [ev (enc-expr st prog ens-env guard ens)]
            (emit-decl! st (if (= guard "true")
                             (str "(assert " ev ")")
                             (str "(assert (=> " guard " " ev "))")))))
        val))))

(defn enc-call
  "When callee is ^:opaque or ^:verify-pbt, uses modular contract abstraction;
  otherwise inlines callee's body on args."
  [st prog callee args pc]
  (if (or (:opaque callee) (:verify-pbt callee))
    (enc-call-opaque st prog callee args pc)
    (do
      (when (> (:depth st) 12)
        (throw (ex-info (str "SMT recursion depth exceeded in " (:name callee)) {:fn (:name callee)})))
      (let [cenv (zipmap (map first (:params callee)) args)
            old-map (into {} (for [i (:refs callee)
                                   :let [z (first (nth (:params callee) i))]]
                               [z (deref-local (get cenv z))]))]
        (doseq [req (:requires callee)]
          (let [rv (enc-expr st prog cenv pc req)]
            (add-trap! st :precondition pc (str "(not " rv ")") {:callee (:name callee) :clause-name (:clause-name req)})))
        (let [st' (update st :depth inc)
              {:keys [val exit-pc]} (enc-tail st' prog cenv pc (:body callee))
              ens-env (assoc cenv (:ret-z callee) val ::old old-map)]
          (doseq [ens (:ensures callee)]
            (let [ev (enc-expr st' prog ens-env exit-pc ens)]
              (add-trap! st' :postcondition exit-pc (str "(not " ev ")") {:callee (:name callee) :clause-name (:clause-name ens)})))
          (exit-invs! st' prog callee cenv val exit-pc)
          val)))))

(defn emit-datatypes
  "The script's logic: bit vectors, and floats once st has used them."
  [_prog & [st]]
  (if (and st @(:fp st)) "(set-logic QF_FPBV)\n" "(set-logic QF_BV)\n"))

(defn declare-param-val [st prog prefix t leaves]
  (cond
    (scalar? t)
    (let [sv (fresh st prefix)]
      (when (c/float-type? t) (reset! (:fp st) true))
      (emit-decl! st (str "(declare-const " sv " " (scalar-sort t) ")"))
      (swap! leaves conj [sv t])
      sv)
    ;; a slice parameter: a length up to :slice-max and that many elements,
    ;; so what is proved holds for slices that long
    (c/slice? t)
    (let [n (declare-param-val st prog (str prefix "_len") :usize leaves)]
      (reset! (:slices st) true)
      (emit-decl! st (str "(assert (bvule " n " " (bv-lit 64 (:slice-max st)) "))"))
      (narrow-range! st :usize n [0 (:slice-max st)])
      {::len n
       ::elems (mapv #(declare-param-val st prog (str prefix "_" %) (second t) leaves) (range (:slice-max st)))})
    (contains? (:enum-map prog) t)
    (let [sv (fresh st prefix)]
      (emit-decl! st (str "(declare-const " sv " " enum-sort ")"))
      (emit-decl! st (str "(assert (bvult " sv " " (bv-lit 8 (count (:variants (get (:enum-map prog) t)))) "))"))
      (swap! leaves conj [sv t])
      sv)
    (c/opt? t)
    {::some (declare-param-val st prog (str prefix "_some") :bool leaves)
     ::v (declare-param-val st prog (str prefix "_v") (second t) leaves)}
    (contains? (:union-map prog) t)
    (let [un (get (:union-map prog) t)
          sv (fresh st (str prefix "_tag"))]
      (emit-decl! st (str "(declare-const " sv " " enum-sort ")"))
      (emit-decl! st (str "(assert (bvult " sv " " (bv-lit 8 (count (:variants un))) "))"))
      (swap! leaves conj [sv :u8])
      {::tag sv
       ::p (into {} (for [[v pt] (:payload un)]
                      [v (declare-param-val st prog (str prefix "_" (str/replace v #"[^A-Za-z0-9_]" "_")) pt leaves)]))})
    (c/err-union? t)
    {::ok (declare-param-val st prog (str prefix "_ok") :bool leaves)
     ::v (when (not= :void (second t)) (declare-param-val st prog (str prefix "_v") (second t) leaves))
     ::e (declare-param-val st prog (str prefix "_e") (nth t 2) leaves)}
    (contains? (:struct-map prog) t)
    (let [sd (get (:struct-map prog) t)]
      (into {} (for [[fnm fz fty] (:fields sd)]
                 [fz (declare-param-val st prog (str prefix "_" fnm) fty leaves)])))
    (c/vec? t)
    (mapv #(declare-param-val st prog (str prefix "_l" %) (nth t 2) leaves) (range (second t)))
    (contains? (:array-map prog) t)
    (let [ai (get (:array-map prog) t)]
      (mapv #(declare-param-val st prog (str prefix "_" %) (:elem ai) leaves) (range (:len ai))))
    :else (throw (ex-info (str "unsupported param type " (c/tname t)) {:type t}))))

(defn note-inv-range!
  "An invariant comparing a field with a literal bounds that field's range."
  [st sd sym-val inv]
  (when (and (= :prim (:op inv)) (#{"<" "<=" ">" ">="} (:f inv)))
    (let [[a b] (:args inv)
          [loc lit f] (cond (and (= :local (:op a)) (= :lit (:op b))) [a b (:f inv)]
                            (and (= :lit (:op a)) (= :local (:op b)))
                            [b a ({"<" ">" "<=" ">=" ">" "<" ">=" "<="} (:f inv))])
          t (:ty loc)]
      (when (and loc (c/int-type? t) (string? (get sym-val (:z loc))))
        (let [v (:v lit)
              [lo hi] (c/int-range t)]
          (narrow-range! st t (get sym-val (:z loc))
                         (case f "<" [lo (dec' v)] "<=" [lo v] ">" [(inc' v) hi] ">=" [v hi])))))))

(defn assume-type-invs!
  ([st prog ty sym-val] (assume-type-invs! st prog ty sym-val "true"))
  ([st prog ty sym-val guard]
   (cond
     (c/opt? ty)
     (assume-type-invs! st prog (second ty) (::v sym-val) (smt-and [guard (::some sym-val)]))
     (c/slice? ty)
     (doseq [[i el] (map-indexed vector (::elems sym-val))]
       (assume-type-invs! st prog (second ty) el (smt-and [guard (str "(bvult " (bv-lit 64 i) " " (::len sym-val) ")")])))
     (contains? (:union-map prog) ty)
     (doseq [[v pt] (:payload (get (:union-map prog) ty)) :when pt]
       (assume-type-invs! st prog pt (get (::p sym-val) v)
                          (smt-and [guard (str "(= " (::tag sym-val) " " (bv-lit 8 (union-idx prog ty v)) ")")])))
     (and (c/err-union? ty) (not= :void (second ty)))
     (assume-type-invs! st prog (second ty) (::v sym-val) (smt-and [guard (::ok sym-val)]))
     (contains? (:struct-map prog) ty)
     (let [sd (get (:struct-map prog) ty)]
       (doseq [inv (:invariant sd)]
         (let [iv (enc-expr st prog sym-val guard inv)]
           (emit-decl! st (if (= guard "true")
                            (str "(assert " iv ")")
                            (str "(assert (=> " guard " " iv "))")))
           (when (= guard "true") (note-inv-range! st sd sym-val inv))))
       (doseq [[_ fz fty] (:fields sd)]
         (assume-type-invs! st prog fty (get sym-val fz) guard)))
     (contains? (:array-map prog) ty)
     (let [elem (:elem (get (:array-map prog) ty))]
       (doseq [el sym-val]
         (assume-type-invs! st prog elem el guard))))))

(defn build-param-setup [st prog f]
  (let [leaves (atom [])
        pnames (mapv (fn [[z t nm]]
                       (let [sv (declare-param-val st prog (str "p_" nm) t leaves)]
                         {:z z :ty t :name nm :smt sv}))
                     (:params f))
        refs (or (:refs f) #{})
        ;; a &mut parameter is a cell the body writes
        env (into {} (map-indexed (fn [i {:keys [z ty smt]}] [z (if (refs i) (new-cell! st ty smt) smt)]) pnames))]
    (doseq [{:keys [ty smt]} pnames]
      (assume-type-invs! st prog ty smt))
    (doseq [req (:requires f)]
      (let [rv (enc-expr st prog env "true" req)]
        (emit-decl! st (str "(assert " rv ")"))))
    {:pnames pnames :env env :leaves @leaves}))

(defn parse-smt-sexp [s]
  (let [tokens (re-seq #"\(|\)|#x[0-9a-fA-F]+|#b[01]+|[^\s\(\)]+" s)]
    (letfn [(rd [ts]
              (let [t (first ts)]
                (cond (= t "(")
                      (loop [r (rest ts) acc []]
                        (if (= ")" (first r))
                          [acc (rest r)]
                          (let [[v r2] (rd r)] (recur r2 (conj acc v)))))
                      :else [t (rest ts)])))]
      (first (rd tokens)))))

(defn decode-scalar [t sexp]
  (if (= t :bool)
    (= sexp "true")
    (let [u (cond (and (string? sexp) (str/starts-with? sexp "#x"))
                  (r/digits->int (subs sexp 2) 16)
                  (and (string? sexp) (str/starts-with? sexp "#b"))
                  (r/digits->int (subs sexp 2) 2)
                  (and (vector? sexp) (= (first sexp) "_") (str/starts-with? (second sexp) "bv"))
                  (r/digits->int (subs (second sexp) 2) 10)
                  :else (throw (ex-info (str "cannot decode bv " (pr-str sexp)) {:sexp sexp})))]
      ;; a long when it fits: malm.interp indexes vectors with it (set!)
      (let [v (interp/wrap t u)] (if (c/fits? :i64 v) (long v) v)))))

(defn decode-bits [s]
  (cond (str/starts-with? s "#x") (r/digits->int (subs s 2) 16)
        (str/starts-with? s "#b") (r/digits->int (subs s 2) 2)
        :else (throw (ex-info (str "cannot decode bits " s) {:s s}))))

(defn decode-float
  "A float of type t from Z3's model: (fp sign exponent significand) or
  (_ +zero|-zero|+oo|-oo|NaN e s). A double, as malm.interp keeps floats."
  [t sexp]
  (let [[eb sb] (if (= t :f32) [8 24] [11 53])
        [h a b2 c] sexp]
    (cond
      (= h "fp")
      (let [bits (+' (*' (decode-bits a) (interp/pow2 (+ eb (dec sb))))
                     (*' (decode-bits b2) (interp/pow2 (dec sb)))
                     (decode-bits c))]
        (if (= t :f32)
          (double (Float/intBitsToFloat (unchecked-int (long bits))))
          (Double/longBitsToDouble (.longValue (biginteger bits)))))
      (= h "_")
      (case a
        "+zero" 0.0 "-zero" -0.0
        "+oo" Double/POSITIVE_INFINITY "-oo" Double/NEGATIVE_INFINITY
        "NaN" Double/NaN)
      :else (throw (ex-info (str "cannot decode float " (pr-str sexp)) {:sexp sexp})))))

(defn materialize-sym [prog t sym-val by-name]
  (cond
    (or (= t :bool) (c/int-type? t)) (decode-scalar t (get by-name sym-val))
    (c/float-type? t) (decode-float t (get by-name sym-val))
    (c/slice? t) (let [n (decode-scalar :usize (get by-name (::len sym-val)))]
                   (mapv #(materialize-sym prog (second t) % by-name) (take n (::elems sym-val))))
    (contains? (:enum-map prog) t) (nth (:variants (get (:enum-map prog) t)) (decode-scalar :u8 (get by-name sym-val)))
    (c/opt? t) (when (materialize-sym prog :bool (::some sym-val) by-name)
                 (materialize-sym prog (second t) (::v sym-val) by-name))
    ;; as malm.interp has them: [variant payload], {::ok v} or {::err e}
    (contains? (:union-map prog) t)
    (let [un (get (:union-map prog) t)
          v (nth (:variants un) (decode-scalar :u8 (get by-name (::tag sym-val))))]
      [v (when-let [pt (get (:payload un) v)] (materialize-sym prog pt (get (::p sym-val) v) by-name))])
    (c/err-union? t)
    (if (materialize-sym prog :bool (::ok sym-val) by-name)
      {:malm.interp/ok (when (not= :void (second t)) (materialize-sym prog (second t) (::v sym-val) by-name))}
      {:malm.interp/err (materialize-sym prog (nth t 2) (::e sym-val) by-name)})
    (c/vec? t)
    (mapv #(materialize-sym prog (nth t 2) % by-name) sym-val)
    (contains? (:struct-map prog) t)
    (let [sd (get (:struct-map prog) t)]
      (into {} (for [[_ fz fty] (:fields sd)]
                 [fz (materialize-sym prog fty (get sym-val fz) by-name)])))
    (contains? (:array-map prog) t)
    (let [elem (:elem (get (:array-map prog) t))]
      (mapv #(materialize-sym prog elem % by-name) sym-val))
    :else sym-val))

(defn parse-model-args [prog pnames out]
  (if (empty? pnames)
    []
    (let [lines (str/split-lines out)
          idx (.indexOf lines "sat")
          body (str/join "\n" (subvec (vec lines) (inc idx)))
          parsed (parse-smt-sexp body)
          by-name (into {} (map (fn [[k v]] [k v]) parsed))]
      (mapv (fn [{:keys [ty smt]}] (materialize-sym prog ty smt by-name)) pnames))))

(defn get-value-cmd [leaves]
  (when (seq leaves)
    (str "(get-value (" (str/join " " (map first leaves)) "))\n")))

(defn run-z3
  "Z3's output for script under budget (see z3-budget)."
  [script budget]
  (let [{:keys [rlimit timeout-ms]} (z3-budget budget)
        {:keys [exit out err]} (sh/sh (z3-bin) (str "rlimit=" rlimit) (str "-T:" (max 1 (quot timeout-ms 1000))) "-in" :in script)]
    ;; get-value after unknown or timeout errors and exits non-zero, but the
    ;; first line still holds the answer
    (when (and (not= exit 0) (not (#{"sat" "unsat" "unknown" "timeout"} (some-> (first (str/split-lines out)) str/trim))))
      (throw (ex-info (str "z3 failed: " err " / " out) {:exit exit :err err :out out})))
    out))

(defn z3-script [prog st goal leaves]
  (str "(set-option :produce-models true)\n"
       (emit-datatypes prog st)
       (str/join "\n" @(:decls st)) "\n"
       "(assert " goal ")\n"
       "(check-sat)\n"
       (get-value-cmd leaves)))

(defn first-line [out] (str/trim (first (str/split-lines out))))

(defn unknown-reason
  "Why Z3 answered neither sat nor unsat: \"unknown\" under an rlimit is
  the step budget (the same on every run), \"timeout\" the wall-clock cap."
  [out opts]
  (let [{:keys [rlimit timeout-ms]} (z3-budget opts)]
    (case (first-line out)
      "unknown" (str "Z3 rlimit " rlimit " exhausted (raise --rlimit or MALM_Z3_RLIMIT)")
      "timeout" (str "Z3 hit the " (quot timeout-ms 1000) " s wall-clock safety cap before rlimit " rlimit)
      (first-line out))))

(defn verify-once
  "One Z3 attempt at f with opts' :unroll."
  [checked prog f opts]
  (let [fn-name (:name f)
        st (new-state opts)
        {:keys [pnames env leaves]} (build-param-setup st prog f)
        old-map (into {} (for [i (:refs f)
                               :let [z (first (nth (:params f) i))]]
                           [z (deref-local (get env z))]))
        {:keys [val exit-pc]} (enc-tail st prog env "true" (:body f))
        ens-env (assoc env (:ret-z f) val ::old old-map)
        _ (doseq [ens (:ensures f)]
            (let [ev (enc-expr st prog ens-env exit-pc ens)]
              (add-trap! st :postcondition exit-pc (str "(not " ev ")") {:clause-name (:clause-name ens)})))
        _ (exit-invs! st prog f env val exit-pc)
        ;; a path cut at :unroll goes on with values that mean nothing, so
        ;; a trap counts only where no loop was cut: under the inputs Z3
        ;; finds, the encoding is then exact (each cut is on a real path or
        ;; follows one), and the replay agrees
        traps @(:traps st)
        goal (smt-and (cons (smt-or (map second traps)) (map smt-not @(:caps st))))
        assumptions (vec (distinct @(:assumptions st)))
        out (run-z3 (z3-script prog st goal leaves) opts)]
    (case (first-line out)
      "unsat" (let [caps @(:caps st)
                    cap-out (when (seq caps) (first-line (run-z3 (z3-script prog st (smt-or caps) nil) opts)))]
                (if (or (empty? caps) (= "unsat" cap-out))
                  (cond-> {:fn fn-name :status :proved :checks (count traps)}
                    @(:slices st) (assoc :slice-max (:slice-max st))
                    (seq assumptions) (assoc :assumptions assumptions)
                    @(:inductive st) (assoc :inductive true))
                  {:fn fn-name :status :unknown :capped true
                   :reason (str "no trap in " (:unroll st) " iterations of each loop without :max, but one may run longer")}))
      "sat" (let [args (parse-model-args prog pnames out)
                  replay (try (interp/call-fn checked fn-name args)
                              (catch Exception _ {:trap :unreplayable}))]
              (if (and (not (contains? replay :trap))
                       (or @(:inductive st) (seq assumptions)))
                {:fn fn-name :status :unknown
                 :reason (str "invariant or opaque contract too weak (concrete replay returned " (pr-str (:value replay)) ")")}
                {:fn fn-name :status :counterexample
                 :args (zipmap (map :name pnames) args)
                 :arg-vec args
                 :replay replay}))
      {:fn fn-name :status :unknown :raw out :reason (unknown-reason out opts)})))

(defn- sha256-hex [^String s]
  (let [md (java.security.MessageDigest/getInstance "SHA-256")
        bs (.digest md (.getBytes s "UTF-8"))]
    (apply str (map #(format "%02x" (bit-and 0xff %)) bs))))

(defn- cache-dir []
  (or *cache-dir* (System/getenv "MALM_CACHE_DIR")))

(defn- fn-cache-key [prog f opts]
  (let [callees (loop [todo [(:z f)] seen #{} acc []]
                  (if-let [z (first todo)]
                    (if (seen z)
                      (recur (rest todo) seen acc)
                      (if-let [cf (get (:by-z prog) z)]
                        (let [opaque-summary? (and (not= z (:z f)) (or (:opaque cf) (:verify-pbt cf)))
                              entry (if opaque-summary?
                                      (select-keys cf [:name :z :params :ret :refs :requires :ensures :opaque :verify-pbt])
                                      (select-keys cf [:name :z :params :ret :refs :requires :ensures :body :inv-refs :inv-ret]))
                              next-zs (if opaque-summary?
                                        []
                                        (keep #(when (and (map? %) (= :call (:op %))) (:fn %))
                                              (tree-seq coll? seq (:body cf))))]
                          (recur (into (rest todo) next-zs) (conj seen z) (conj acc entry)))
                        (recur (rest todo) (conj seen z) acc)))
                    acc))]
    (sha256-hex (pr-str {:v cache-version
                         :opts (assoc (select-keys opts [:unroll :slice-max]) :rlimit (:rlimit (z3-budget opts)))
                         :structs (:struct-map prog)
                         :arrays (:array-map prog)
                         :enums (:enum-map prog)
                         :unions (:union-map prog)
                         :callees callees}))))

(defn- cache-read [key]
  (when (and *cache?* (cache-dir))
    (let [p (str (cache-dir) "/" key ".edn")]
      (when (fs/regular-file? p)
        (try (assoc (edn/read-string (slurp p)) :cached true)
             (catch Exception _ nil))))))

(defn- cache-write! [key res]
  (when (and *cache?* (cache-dir) (= :proved (:status res)))
    (try
      (fs/create-dirs (cache-dir))
      (spit (str (cache-dir) "/" key ".edn") (pr-str (dissoc res :ms :cached)))
      (catch Exception _ nil))))

(defn verify-fn
  "Verifies one function in a checked program with Z3 (QF_BV SROA, QF_FPBV
  once floats appear). opts: :rlimit (Z3 steps per query, see z3-budget),
  :timeout-ms (the wall-clock safety cap), :slice-max (a
  slice parameter has at most that many elements, default 8) and :unroll
  (a loop without :max is unrolled that many times, default 40). Loops are
  unrolled twice first, which finds shallow counterexamples in a formula a
  fraction of the size; only when a loop could run longer is the full
  :unroll tried. When no trap is reachable a second query asks whether
  such a loop could run past :unroll: then :unknown, never :proved. A
  :proved result over slice parameters carries :slice-max, the length it
  holds up to.
  Returns {:fn name :status :proved|:counterexample|:unknown|:skipped ...}."
  ([checked fn-name] (verify-fn checked fn-name {}))
  ([checked fn-name opts]
   (let [prog (interp/prepare checked)
         f (first (filter #(= fn-name (:name %)) (:fns prog)))
         full (:unroll opts 40)
         t0 (System/nanoTime)
         ckey (when (and *cache?* (cache-dir)) (fn-cache-key prog f opts))]
     (if-let [hit (when ckey (cache-read ckey))]
       (assoc hit :ms (/ (- (System/nanoTime) t0) 1e6))
       (let [res (try
                   (loop [[u & more] (distinct [(min 2 full) full])]
                     (let [r (verify-once checked prog f (assoc opts :unroll u))]
                       (if (and (:capped r) (seq more))
                         (recur more)
                         (assoc (dissoc r :capped) :ms (/ (- (System/nanoTime) t0) 1e6)))))
                   (catch clojure.lang.ExceptionInfo x
                     {:fn fn-name :status :skipped :reason (ex-message x)}))]
         (when ckey (cache-write! ckey res))
         res)))))

(defn contracts
  "What each function and struct of a checked program promises: {name {kind
  #{clause}}}, kind :requires, :ensures or :invariant (a struct's, or those of
  a function's loops) and a clause its label and source text. One without
  clauses is left out."
  [checked]
  (let [clauses (fn [m kind es]
                  (cond-> m
                    (seq es) (assoc kind (into (sorted-set)
                                               (map #(str (when-let [l (:clause-name %)] (str ":" l " ")) (:clause-text %)))
                                               es))))
        of-fn #(-> (sorted-map)
                   (clauses :requires (:requires %))
                   (clauses :ensures (:ensures %))
                   (clauses :invariant (mapcat :invariant (filter map? (tree-seq coll? seq (:body %))))))]
    (into (sorted-map)
          (remove (comp empty? val))
          (concat (for [s (:structs checked)] [(:name s) (clauses (sorted-map) :invariant (:invariant s))])
                  (for [f (:fns checked)] [(:name f) (of-fn f)])
                  (for [g (:generics checked) f (:fns g)] [(str (:name g) "/" (:name f)) (of-fn f)])))))

(defn verdict-manifest
  "Rattle-style trust/assumptions accounting for a set of verification results.
  Computes :proved-unconditional (functions safe for --proved-elide: proved with
  no :slice-max caveat and whose transitive opaque callees are also proved).
  :contracts says what was proved: a verdict alone outlives its :ensures."
  [checked results]
  (let [by-fn (into {} (map (juxt :fn identity) results))
        imported-set (set (map :name (:imported-fns checked)))
        total-set (set (keep #(when (:total %) (:name %)) (:fns checked)))
        callee-status (fn [nm]
                        (or (:status (get by-fn nm))
                            (when (imported-set nm) :imported)))
        opaque-ok? (fn [r]
                     (every? (fn [a]
                               (or (not= :opaque-call (:kind a))
                                   (and (not= :pbt (:mode a))
                                        (= :proved (callee-status (:fn a))))))
                             (:assumptions r)))
        uncond (into (sorted-set)
                     (keep (fn [r]
                             (when (and (= :proved (:status r))
                                        (nil? (:slice-max r))
                                        (opaque-ok? r))
                               (:fn r))))
                     results)
        assumptions (vec
                     (mapcat (fn [r]
                               (cond-> []
                                 (:slice-max r)
                                 (conj {:fn (:fn r) :kind :slice-max :limit (:slice-max r)})
                                 (seq (:assumptions r))
                                 (into (map #(assoc % :caller (:fn r) :callee-status (callee-status (:fn %)))
                                            (:assumptions r)))
                                 (= :skipped (:status r))
                                 (conj {:fn (:fn r) :kind :skipped :reason (:reason r)})
                                 (= :unknown (:status r))
                                 (conj {:fn (:fn r) :kind :unknown :reason (:reason r)})))
                             results))]
    {:counts {:proved (count (filter #(= :proved (:status %)) results))
              :failed (count (filter #(= :counterexample (:status %)) results))
              :unknown (count (filter #(= :unknown (:status %)) results))
              :skipped (count (filter #(= :skipped (:status %)) results))
              :total-flagged (count total-set)
              :proved-unconditional (count uncond)}
     :proved-unconditional uncond
     :assumptions assumptions
     :contracts (contracts checked)}))

(defn solve-reach
  "Uses Z3 to find a concrete witness satisfying f's :requires and reach clause idx."
  ([checked fn-name reach-idx] (solve-reach checked fn-name reach-idx {}))
  ([checked fn-name reach-idx opts]
   (let [prog (interp/prepare checked)
         f (first (filter #(= fn-name (:name %)) (:fns prog)))
         r (nth (:reach f) reach-idx)
         st (new-state opts)
         {:keys [pnames env leaves]} (build-param-setup st prog f)
         rv (enc-expr st prog env "true" r)
         ;; a witness only aims PBT, so a smaller budget than a proof's
         out (run-z3 (z3-script prog st rv leaves) (merge {:rlimit 5000000} opts))]
     (case (first-line out)
       "sat" (let [args (parse-model-args prog pnames out)]
               {:status :sat :args args :arg-map (zipmap (map :name pnames) args)})
       "unsat" {:status :unsat}
       {:status :unknown :raw out}))))

(defn verify-program
  ([checked] (verify-program checked {}))
  ([checked opts]
   (let [only (:only opts)
         fns (if only
               (filter #(or (= (:name %) only) (str/starts-with? (:name %) only)) (:fns checked))
               (:fns checked))]
     (mapv #(verify-fn checked (:name %) opts) fns))))
