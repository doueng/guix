;; The reference interpreter: what a checked Malm program means, written
;; from the language rules and not from the Zig it lowers to. The
;; differential test and SMT counterexample replayer hold every compiled
;; program to it.
;; Traps: {:trap :overflow|:div-zero|:cast|:bounds|:precondition|:postcondition|:contract|:bound|:uninit|:freed}.
;; :uninit is undefined behaviour that only the interpreter catches: a read of
;; an (uninit A) element before any write. Compiled code does not check it.
;; :freed is too: a buf's elements used, or freed again, after free!.
;; A buf is a reference, as Zig's []T: {::buf (atom elements)}, which every
;; copy shares; free! swaps in ::freed. Allocation never fails here.
(ns malm.interp
  (:require [malm.check :as c]))

(defn trap [kind] (throw (ex-info "trap" {::trap kind})))

(defn in-range [t v] (if (c/fits? t v) v (trap :overflow)))

(defn modulus [t] (reduce *' 1 (repeat (c/int-bits t) 2)))

(defn pow2 [n] (reduce *' 1 (repeat n 2)))

(defn wrap
  "v reduced to type t's range, two's complement."
  [t v]
  (let [m (modulus t)
        u (mod v m)]
    (if (and (c/signed? t) (> u (second (c/int-range t)))) (-' u m) u)))

(def two-32 4294967296)

(def wide?
  "The 64-bit unsigned types, whose products can need 128 bits."
  #{:u64 :usize})

(defn mul-wrap
  "a*b reduced to t. snabb's BigInt stops at 128 bits, and a u64 product
  can need 128 unsigned, so b is split in 32-bit halves."
  [t a b]
  (if (wide? t)
    (let [lo (mod b two-32) hi (quot b two-32)]
      (wrap t (+' (*' a lo) (*' (wrap t (*' a hi)) two-32))))
    (wrap t (*' a b))))

(defn mul-checked [t a b]
  (if (wide? t)
    (if (or (zero? a) (<= b (quot (second (c/int-range t)) a))) (*' a b) (trap :overflow))
    (in-range t (*' a b))))

(defn shift-check [t b]
  (when (or (< b 0) (>= b (c/int-bits t))) (trap :overflow)))

(defn arith [f t a b]
  (case f
    "+" (in-range t (+' a b))
    "-" (in-range t (-' a b))
    "*" (mul-checked t a b)
    "+%" (wrap t (+' a b))
    "-%" (wrap t (-' a b))
    "*%" (mul-wrap t a b)
    "quot" (if (zero? b) (trap :div-zero) (in-range t (quot a b)))
    "rem" (if (zero? b) (trap :div-zero) (rem a b))
    "bit-and" (wrap t (bit-and (mod a (modulus t)) (mod b (modulus t))))
    "bit-or" (wrap t (bit-or (mod a (modulus t)) (mod b (modulus t))))
    "bit-xor" (wrap t (bit-xor (mod a (modulus t)) (mod b (modulus t))))
    "shl" (do (shift-check t b)
              (if (wide? t)
                (mul-wrap t a (pow2 b))
                (wrap t (*' a (pow2 b)))))
    "shr" (do (shift-check t b)
              (let [d (pow2 b)]
                (if (and (c/signed? t) (neg? a))
                  (-' (quot (-' (dec' d) a) d))
                  (quot a d))))
    "min" (if (< a b) a b)
    "max" (if (> a b) a b)))

(defn- neg-zero? [x] (and (zero? x) (neg? (/ 1.0 (double x)))))

(defn fmin-max
  "IEEE minNum (better? <) or maxNum (>), as Zig's @min and @max on aarch64
  (fminnm, fmaxnm): a NaN operand gives the other, and -0.0 is below 0.0.
  Spelled out: snabb's Math/min does not order the zeros."
  [a b better?]
  (let [a (double a) b (double b)]
    (cond (Double/isNaN a) b
          (Double/isNaN b) a
          (better? a b) a
          (better? b a) b
          ;; equal: they differ only in a zero's sign
          (= (neg-zero? a) (= better? <)) a
          :else b)))

(defn float-arith
  "IEEE arithmetic in t: f64 is the host's double, f32 rounds each result."
  [f t a b]
  (let [r (case f "+" (+ a b) "-" (- a b) "*" (* a b)
                ;; the host divides doubles as IEEE does: x/0.0 is an infinity, 0.0/0.0 NaN
                "/" (/ (double a) (double b))
                ;; Zig's @min and @max are IEEE minNum and maxNum: a NaN
                ;; operand gives the other one; -0.0 is below 0.0 (as aarch64's
                ;; fminnm and Java's Math/min have it)
                "min" (fmin-max a b <)
                "max" (fmin-max a b >))]
    (if (= t :f32) (c/f32-round r) (double r))))

(defn float-fn
  "(f x) in t. floor, ceil, round, abs and sqrt are exact in a double and rounded
  once to t, so they are IEEE's. exp, sin and cos are StrictMath's (fdlibm)
  rounded to t: Zig's @exp, @sin and @cos come from its own libm and may
  differ in the last bit, so differential tests compare them to Zig, not here."
  [f t x]
  (let [x (double x)
        r (case f
            "floor" (Math/floor x) "ceil" (Math/ceil x) "abs" (Math/abs x)
            ;; halves away from zero, as Zig's @round; |x| - floor|x| is exact
            "round" (let [a (Math/abs x) f (Math/floor a) r (if (>= (- a f) 0.5) (+ f 1.0) f)]
                      (if (or (neg? x) (neg-zero? x)) (* -1.0 r) r))
            "sqrt" (Math/sqrt x) "exp" (StrictMath/exp x)
            "sin" (StrictMath/sin x) "cos" (StrictMath/cos x))]
    (if (= t :f32) (c/f32-round r) r)))

(defn val-eql
  "Structural equality with IEEE float comparison (-0.0 == 0.0, NaN != NaN)
  throughout composites (structs, arrays, optionals, unions, SIMD vectors)."
  [a b]
  (cond (and (double? a) (double? b)) (== a b)
        (and (vector? a) (vector? b)) (and (= (count a) (count b)) (every? true? (map val-eql a b)))
        (and (map? a) (map? b)) (and (= (count a) (count b))
                                     (every? (fn [[k v]] (and (contains? b k) (val-eql v (get b k)))) a))
        :else (= a b)))

(declare ev invoke-fn)

(def ^:dynamic *observe*
  "nil, or a function the tests give to see each arithmetic step, (f op type
  a b), and each optional, slice and slice index taken: (f \"or-else\" type v
  nil) and (f \"if-some\" type v nil) with the optional's value v (nil when
  none), (f \"subslice\" nil [lo hi] n) and (f \"sget\" nil i n) for a slice of
  n elements, before the bounds are checked; (f \"break\" nil escape? nil) as a
  break leaves, escape? when it leaves an expression too; (f \"alloc\" nil n
  nil) and (f \"free!\" nil n nil) for a buf of n elements, (f \"buf-set\" nil
  i n) as a write at i to a buf of n elements passes its bounds check, and
  (f \"call\" nil name nil) as a generic's defn is called."
  nil)

(def ^:dynamic *observe-reach*
  "nil, or a function (f fn-name idx hit?) observing :reach clauses."
  nil)

(defn recur-signal? [x] (and (map? x) (contains? x ::recur)))

(defn buf-val? [v] (and (map? v) (contains? v ::buf)))

(defn elems
  "The elements of a buf (its value otherwise); :freed after free!."
  [v]
  (if (buf-val? v)
    (let [x @(::buf v)] (if (= ::freed x) (trap :freed) x))
    v))

(defn cparam-val
  "A generic argument's value in env: a literal, or the enclosing
  generic's value parameter."
  [env a]
  (if (c/cparam? a) (get env (c/gparam-z (second a) (nth a 2))) a))

(defn check-struct-inv
  "val after the invariant of its struct type sty: a generic's sees its
  value parameters as the instance gives them (read in env)."
  [prog env sty val]
  (let [[st vals] (if (c/inst? sty)
                    (let [gi (get (:generic-map prog) (second sty))]
                      [(:struct gi) (into {} (for [[p a] (map vector (:params gi) (nth sty 2)) :when (= :value (:kind p))]
                                               [(:z p) (cparam-val env a)]))])
                    [(get (:struct-map prog) sty) {}])]
    (when st
      (doseq [inv (:invariant st)]
        (when-not (ev prog (merge vals val) inv) (trap :contract)))))
  val)

(defn cell?
  "A let-mut variable's slot in env: a map no struct value can be, since
  struct values key their fields by Zig field name strings."
  [v]
  (and (map? v) (contains? v ::cell)))

(defn get-through
  "The value at keys in v, reading a buf's elements where the path passes
  through one."
  [v keys]
  (reduce (fn [x k] (get (elems x) k)) v keys))

(defn put-through
  "v with x at keys: a buf on the path is written in place (it is a
  reference) and stays the same handle."
  [v [k & ks] x]
  (cond (nil? k) x
        (buf-val? v) (do (swap! (::buf v) (fn [es] (assoc es k (put-through (nth es k) ks x)))) v)
        :else (assoc v k (put-through (get v k) ks x))))

(defn check-deep-inv
  "v of type t after the invariant of every struct it holds (a field, an
  element, a payload; an element not yet written holds none), checked
  innermost first. Where invariants hold between set!s: calls and returns."
  [prog env t v]
  (let [m (c/prog-inv-maps prog)]
    (when (and (not= ::uninit v) (c/carries-inv? m t))
      (cond (c/opt? t) (when (some? v) (check-deep-inv prog env (second t) v))
            (c/err-union? t) (when (contains? v ::ok) (check-deep-inv prog env (second t) (::ok v)))
            (contains? (:unions m) t) (when-let [pt (get (:payload (get (:unions m) t)) (first v))]
                                        (check-deep-inv prog env pt (second v)))
            (contains? (:structs m) t) (do (doseq [[_ fz fty] (:fields (get (:structs m) t))]
                                             (check-deep-inv prog env fty (get v fz)))
                                           (check-struct-inv prog env t v))
            (contains? (:arrays m) t) (doseq [x v] (check-deep-inv prog env (:elem (get (:arrays m) t)) x))))
    v))

(defn set-place!
  "(set! place v): the index expressions root first, then the value, then
  the bounds of each index in order (a buf's length as it is then); the
  write. Its value is v. No struct invariant is checked here: a struct may
  break it between set!s, and it holds again at the next call or return
  (check-deep-inv)."
  [prog env e]
  (let [idxs (mapv #(when (:idx %) (ev prog env (:idx %))) (:path e))
        v (ev prog env (:v e))
        cell (::cell (get env (:root e)))
        keys (reduce (fn [ks [step i]]
                       (conj ks (if (:idx step)
                                  (let [n (if (:buf step) (count (elems (get-through @cell ks))) (:len step))]
                                    (when (or (< i 0) (>= i n)) (trap :bounds))
                                    (when (and *observe* (:buf step)) (*observe* "buf-set" nil i n))
                                    (long i))
                                  (:field step))))
                     [] (map vector (:path e) idxs))
        ;; a field of an element not yet written: the rest of it would
        ;; stay undefined, so it is the uninit trap too
        _ (doseq [k (range 1 (count keys))]
            (when (= ::uninit (get-through @cell (subvec keys 0 k))) (trap :uninit)))
        new (put-through @cell keys v)]
    (reset! (::cell (get env (:root e))) new)
    v))

(defn zero-val [prog t]
  (cond (= t :bool) false
        (c/int-type? t) 0
        (c/float-type? t) 0.0
        (c/opt? t) nil
        (c/vec? t) (vec (repeat (second t) (zero-val prog (nth t 2))))
        (contains? (:struct-map prog) t)
        (into {} (for [[_ fz fty] (:fields (get (:struct-map prog) t))] [fz (zero-val prog fty)]))
        (contains? (:array-map prog) t)
        (let [ai (get (:array-map prog) t)] (vec (repeat (:len ai) (zero-val prog (:elem ai)))))
        :else nil))

(defn ev
  "e's value in env (zig name -> value). A tail recur returns a signal map."
  [prog env e]
  (case (:op e)
    :lit (:v e)
    :zeroes (zero-val prog (:ty e))
    (:extern-const :addr :addr-mut :deref :ptr-cast :container-of :zig-expr)
    (throw (ex-info (str "FFI op " (name (:op e)) " is not supported in the interpreter") {:op (:op e)}))
    :str-lit (mapv #(bit-and (int %) 0xff) (:v e))
    :nan Double/NaN
    :nan? (Double/isNaN (double (ev prog env (:e e))))
    (:cref :aget-ref) (ev prog env (:e e))
    :simd-splat (vec (repeat (:n e) (ev prog env (:v e))))
    :simd-vec (mapv #(ev prog env %) (:args e))
    :simd-lane (let [v (ev prog env (:v e))
                     i (ev prog env (:idx e))]
                 (when (or (< i 0) (>= i (:n e))) (trap :bounds))
                 (nth v (long i)))
    :simd-fma (let [[a b c] (mapv #(ev prog env %) (:args e))
                    et (nth (:ty e) 2)]
                (mapv (fn [x y z] (float-arith "+" et (float-arith "*" et x y) z)) a b c))
    :simd-hadd (let [v (ev prog env (:v e))
                     et (:ty e)]
                 (reduce (fn [acc x] (if (c/float-type? et) (float-arith "+" et acc x) (arith "+" et acc x))) v))
    :simd-shuffle (let [a (ev prog env (:a e))
                        b (ev prog env (:b e))
                        n (:n e)]
                    (mapv #(if (< % n) (nth a %) (nth b (- % n))) (:mask e)))
    :gpu-dot (let [[a b] (mapv #(ev prog env %) (:args e))
                   et (:ty e)]
               (reduce (fn [acc x] (float-arith "+" et acc x))
                       (mapv (fn [x y] (float-arith "*" et x y)) a b)))
    :gpu-length (let [v (ev prog env (:v e))
                      et (:ty e)
                      sq (reduce (fn [acc x] (float-arith "+" et acc (float-arith "*" et x x))) 0.0 v)]
                  (float-fn "sqrt" et sq))
    :gpu-normalize (let [v (ev prog env (:v e))
                         et (nth (:ty e) 2)
                         sq (reduce (fn [acc x] (float-arith "+" et acc (float-arith "*" et x x))) 0.0 v)
                         l (float-fn "sqrt" et sq)
                         d (if (> l 0.0) l 1.0)]
                     (mapv #(float-arith "/" et % d) v))
    :gpu-sign (let [v (ev prog env (:v e))
                    sg (fn [x] (cond (> x 0.0) 1.0 (< x 0.0) -1.0 :else 0.0))]
                (if (c/vec? (:ty e)) (mapv sg v) (sg v)))
    :gpu-clamp (let [[x lo hi] (mapv #(ev prog env %) (:args e))]
                 (if (c/vec? (:ty e))
                   (let [et (nth (:ty e) 2)]
                     (mapv (fn [xv lv hv] (float-arith "max" et lv (float-arith "min" et hv xv))) x lo hi))
                   (float-arith "max" (:ty e) lo (float-arith "min" (:ty e) hi x))))
    :gpu-mix (let [[a b k] (mapv #(ev prog env %) (:args e))]
               (if (c/vec? (:ty e))
                 (let [et (nth (:ty e) 2)]
                   (mapv (fn [av bv kv] (float-arith "+" et av (float-arith "*" et (float-arith "-" et bv av) kv))) a b k))
                 (float-arith "+" (:ty e) a (float-arith "*" (:ty e) (float-arith "-" (:ty e) b a) k))))
    :gpu-smoothstep (let [[e0 e1 x] (mapv #(ev prog env %) (:args e))
                          t0 (float-arith "/" :f32 (float-arith "-" :f32 x e0) (float-arith "-" :f32 e1 e0))
                          t (float-arith "max" :f32 0.0 (float-arith "min" :f32 1.0 t0))]
                      (float-arith "*" :f32 (float-arith "*" :f32 t t)
                                   (float-arith "-" :f32 3.0 (float-arith "*" :f32 2.0 t))))
    :local (let [v (get env (:z e) ::none)] (assert (not= v ::none) (:z e)) (if (cell? v) @(::cell v) v))
    :old (let [v (get (::old env) (:z e) ::none)] (assert (not= v ::none) (:z e)) v)
    :prove (do (when-not (ev prog env (:e e)) (trap :contract)) nil)
    :consume (do (ev prog env (:e e)) nil)
    :let-mut (ev prog (reduce (fn [env [z _ init]] (assoc env z {::cell (atom (ev prog env init))})) env (:binds e)) (:body e))
    :set (set-place! prog env e)
    ;; a &mut argument: the variable's cell itself, which the callee shares
    :ref (let [c (get env (:z e))] (assert (cell? c) (:z e)) c)
    :let (ev prog (reduce (fn [env [z _ init]] (assoc env z (ev prog env init))) env (:binds e)) (:body e))
    :if (if (ev prog env (:c e)) (ev prog env (:a e)) (ev prog env (:b e)))
    :do (let [defers (atom [])
              err-defers (atom [])]
          (try
            (doseq [s (:stmts e)]
              (case (:op s)
                :defer (swap! defers conj (:body s))
                :on-err (swap! err-defers conj (:body s))
                (ev prog env s)))
            (let [r (ev prog env (:ret e))]
              (when (and (map? r) (contains? r ::err))
                (doseq [d (reverse @err-defers)] (ev prog env d)))
              r)
            (catch clojure.lang.ExceptionInfo x
              (when (::propagate (ex-data x))
                (doseq [d (reverse @err-defers)] (ev prog env d)))
              (throw x))
            (finally
              (doseq [d (reverse @defers)] (ev prog env d)))))
    :loop (let [env0 (reduce (fn [env [z _ init]] (assoc env z (ev prog env init))) env (:binds e))
                mx (:max e)
                bd (or (:bound e) (:variant e))
                invs (:invariant e)
                check-invs (fn [en] (doseq [iv invs] (when-not (ev prog en iv) (trap :contract))))
                _ (check-invs env0)
                b0 (when bd
                     (let [bv (ev prog env0 bd)]
                       (when (neg? bv) (trap :bound))
                       bv))]
            (loop [env env0 iters 0 prev-b b0]
              (let [r (ev prog env (:body e))]
                (if (and (recur-signal? r) (= (:id e) (::recur r)))
                  (let [next-iters (inc iters)
                        _ (when (and mx (> next-iters mx)) (trap :bound))
                        env' (into env (map (fn [[z] v] [z v]) (:binds e) (::args r)))
                        _ (check-invs env')
                        next-b (when bd
                                 (let [bv (ev prog env' bd)]
                                   (when (or (neg? bv) (>= bv prev-b)) (trap :bound))
                                   bv))]
                    (recur env' next-iters next-b))
                  r))))
    :recur {::recur (:id e) ::args (mapv #(ev prog env %) (:args e))}
    :for (let [lo (ev prog env (:lo e))
               hi (ev prog env (:hi e))
               invs (:invariant e)]
           (when (and (:max e) (> (-' hi lo) (:max e))) (trap :bound))
           (loop [i lo]
             (when (seq invs)
               (let [ienv (assoc env (:z e) i)]
                 (doseq [iv invs] (when-not (ev prog ienv iv) (trap :contract)))))
             (when (< i hi)
               (ev prog (assoc env (:z e) i) (:body e))
               (recur (inc' i))))
           nil)
    :block (try (ev prog env (:body e))
                (catch clojure.lang.ExceptionInfo x
                  (if (= (:label e) (::break (ex-data x))) (::v (ex-data x)) (throw x))))
    :break (let [v (ev prog env (:v e))]
             (when *observe* (*observe* "break" nil (boolean (:escape e)) nil))
             (throw (ex-info "break" {::break (:label e) ::v v})))
    :as (let [v (ev prog env (:e e))
              to (:ty e)
              from (:ty (:e e))]
          (cond
            ;; int or float to float: the nearest value, ties to even
            (c/float-type? to) (if (= to :f32) (c/f32-round (double v)) (double v))
            ;; float to int: toward zero, a trap when NaN or out of range
            (c/float-type? from)
            ;; past 2^65 no integer type holds it, and snabb's big integers
            ;; stop at 128 bits (an f64 reaches 2^1024)
            (if (or (Double/isNaN v) (infinite? v) (>= (Math/abs (double v)) 3.6893488147419103E19)) (trap :cast)
                (let [i (bigint (if (neg? v) (Math/ceil v) (Math/floor v)))]
                  (if (c/fits? to i) (if (c/fits? :i64 i) (long i) i) (trap :cast))))
            :else
            (do (when *observe* (*observe* "as" to v from))
                (if (c/fits? to v) v (trap :cast)))))
    :trunc (let [v (ev prog env (:e e))]
             (when *observe* (*observe* "trunc" (:ty e) v (:ty (:e e))))
             (wrap (:ty e) v))
    :struct-lit (let [vals (mapv #(ev prog env %) (:args e))
                      s (zipmap (:fzs e) vals)]
                  (check-struct-inv prog env (:struct e) s))
    :field (get (ev prog env (:e e)) (:fz e))
    :with (let [s (ev prog env (:e e))
                v (ev prog env (:v e))]
            (check-struct-inv prog env (:struct e) (assoc s (:fz e) v)))
    :arr-repeat (vec (repeat (:len e) (ev prog env (:v e))))
    :arr-lit (mapv #(ev prog env %) (:args e))
    :uninit (vec (repeat (:len e) ::uninit))
    ;; an enum value is its variant's name; nil is no value, and a value
    ;; is itself (no optional holds another, so nil is never ambiguous)
    :enum-lit (:v e)
    :none nil
    :some (ev prog env (:v e))
    :or-else (let [v (ev prog env (:e e))]
               (when *observe* (*observe* "or-else" (:ty e) v nil))
               (if (nil? v) (ev prog env (:v e)) v))
    :if-some (let [v (ev prog env (:e e))]
               (when *observe* (*observe* "if-some" (:ty e) v nil))
               (if (nil? v) (ev prog env (:b e)) (ev prog (assoc env (:z e) v) (:a e))))
    ;; a union value is [variant payload]; an error union {::ok v} or
    ;; {::err variant}
    :union-lit [(:tag e) nil]
    :union-val [(:tag e) (ev prog env (:v e))]
    :ok {::ok (when (:v e) (ev prog env (:v e)))}
    :err {::err (ev prog env (:v e))}
    ;; a failed try! leaves its function with the error (invoke-fn)
    :try (let [v (ev prog env (:e e))]
           (if (contains? v ::err) (throw (ex-info "try!" {::propagate v})) (::ok v)))
    :match (let [v (ev prog env (:e e))
                 [tag payload] (case (:kind e)
                                 :union v
                                 :err-union (if (contains? v ::err) ["err" (::err v)] ["ok" (::ok v)])
                                 [v nil])
                 z (get (:binds e) tag)]
             (ev prog (cond-> env z (assoc z payload)) (some (fn [[k b]] (when (= k tag) b)) (:cases e))))
    :len (count (elems (ev prog env (:e e))))
    :cparam (let [v (get env (:z e))] (assert (some? v) (:z e)) v)
    :empty-buf {::buf (atom [])}
    ;; allocation never fails in the interpreter
    :alloc (let [n (ev prog env (:n e))]
             (when *observe* (*observe* "alloc" nil n nil))
             {::buf (atom (vec (repeat n ::uninit)))})
    ;; freeing no elements does nothing, as Zig's Allocator.free
    :free (let [b (ev prog env (:e e))]
            (when *observe* (*observe* "free!" nil (count (elems b)) nil))
            (when (seq (elems b)) (reset! (::buf b) ::freed))
            nil)
    :subslice (let [s (elems (ev prog env (:s e)))
                    lo (ev prog env (:lo e))
                    hi (ev prog env (:hi e))]
                (when *observe* (*observe* "subslice" nil [lo hi] (count s)))
                (when-not (and (<= 0 lo) (<= lo hi) (<= hi (count s))) (trap :bounds))
                (subvec s (long lo) (long hi)))
    :sget (let [s (elems (ev prog env (:arr e)))
                i (ev prog env (:idx e))]
            (when *observe* (*observe* "sget" nil i (count s)))
            (when (or (< i 0) (>= i (count s))) (trap :bounds))
            (let [x (nth s (long i))] (if (= ::uninit x) (trap :uninit) x)))
    :aget (let [a (ev prog env (:arr e))
                i (ev prog env (:idx e))]
            (when (or (< i 0) (>= i (:len e))) (trap :bounds))
            (let [x (nth a (long i))] (if (= ::uninit x) (trap :uninit) x)))
    :aset (let [a (ev prog env (:arr e))
                i (ev prog env (:idx e))
                v (ev prog env (:v e))]
            (when (or (< i 0) (>= i (:len e))) (trap :bounds))
            (assoc a (long i) v))
    :call (let [f (get (:by-z prog) (:fn e))
                ;; each argument in turn, then its struct invariants when
                ;; check marked it (:inv-args)
                args (vec (map-indexed (fn [i a]
                                         (let [v (ev prog env a)]
                                           (when (contains? (:inv-args e) i)
                                             (check-deep-inv prog env (:ty a) (if (cell? v) @(::cell v) v)))
                                           v))
                                       (:args e)))]
            (when (and *observe* (:owner e)) (*observe* "call" nil (:name e) nil))
            ;; a generic's defn sees the instance's value parameters
            (invoke-fn prog f args (into {} (for [[z a] (:cbind e)] [z (cparam-val env a)]))))
    :prim (let [f (:f e)]
            (case f
              "and" (and (ev prog env (first (:args e))) (ev prog env (second (:args e))))
              "or" (or (ev prog env (first (:args e))) (ev prog env (second (:args e))))
              "not" (not (ev prog env (first (:args e))))
              ("floor" "ceil" "round" "abs" "sqrt" "exp" "sin" "cos")
              (let [v (ev prog env (first (:args e)))]
                (if (c/vec? (:ty e))
                  (let [et (nth (:ty e) 2)] (mapv #(float-fn f et %) v))
                  (float-fn f (:ty e) v)))
              (let [[a b] (mapv #(ev prog env %) (:args e))
                    t (:ty (first (:args e)))]
                (case f
                  "<" (< a b) "<=" (<= a b) ">" (> a b) ">=" (>= a b)
                  ;; IEEE: NaN is unequal to itself, -0.0 equals 0.0 (including in composites)
                  "=" (val-eql a b)
                  "not=" (not (val-eql a b))
                  (cond
                    (c/vec? (:ty e))
                    (let [et (nth (:ty e) 2)]
                      (mapv (fn [x y] (if (c/float-type? et) (float-arith f et x y) (arith f et x y))) a b))
                    (c/float-type? (:ty e))
                    (float-arith f (:ty e) a b)
                    :else
                    (do (when *observe* (*observe* f (:ty e) a b))
                        (arith f (:ty e) a b)))))))))

(defn invoke-fn [prog f args & [cvals]]
  (let [env (merge cvals (zipmap (map first (:params f)) args))
        old-vals (when (seq (:old-refs f))
                   (into {} (for [[i _] (:old-refs f)
                                  :let [z (first (nth (:params f) i))]]
                              [z @(::cell (get env z))])))]
    (doseq [req (:requires f)]
      (when-not (ev prog env req) (trap :precondition)))
    (when *observe-reach*
      (doseq [[i r] (map-indexed vector (:reach f))]
        (*observe-reach* (:name f) i (boolean (ev prog env r)))))
    (let [res (try (ev prog env (:body f))
                   (catch clojure.lang.ExceptionInfo x
                     (if-let [v (::propagate (ex-data x))] {::propagated v} (throw x))))]
      ;; a try! that failed returns its error as is: Zig's try skips the
      ;; :ensures check too
      ;; struct invariants hold again when the function returns
      ;; (malm.check :inv-ret, :inv-refs): the value before :ensures, and
      ;; the &mut parameters as it leaves them last, on every path (Zig's
      ;; defer)
      (let [out (if (and (map? res) (contains? res ::propagated))
                  (::propagated res)
                  (let [ens-env (cond-> (assoc env (:ret-z f) res)
                                  old-vals (assoc ::old old-vals))]
                    (when (:inv-ret f) (check-deep-inv prog env (:ret f) res))
                    (doseq [ens (:ensures f)]
                      (when-not (ev prog ens-env ens) (trap :postcondition)))
                    res))]
        (doseq [i (sort (:inv-refs f)) :let [[z t] (nth (:params f) i)]]
          (check-deep-inv prog env t @(::cell (get env z))))
        out))))

(defn prepare [checked]
  (assoc checked :by-z (into {} (map (juxt :z identity) (concat (:imported-fns checked) (:fns checked) (mapcat :fns (:generics checked)))))))

(defn call-fn-with-refs
  "Calls named function in checked program with args. Returns {:value v :refs {i post-val}} or {:trap k}."
  [checked fn-name args]
  (let [prog (prepare checked)
        f (first (filter #(= fn-name (:name %)) (:fns checked)))]
    (assert f (str "unknown function " fn-name))
    (let [refs (or (:refs f) #{})
          cells (into {} (for [i refs] [i (atom (nth args i))]))
          call-args (map-indexed (fn [i a] (if-let [c (cells i)] {::cell c} a)) args)]
      (try {:value (invoke-fn prog f call-args)
            :refs (into {} (for [[i c] cells] [i @c]))}
           (catch clojure.lang.ExceptionInfo x
             (if-let [k (::trap (ex-data x))] {:trap k} (throw x)))))))

(defn call-fn
  "Calls named function in checked program with args. Returns {:value v} or {:trap k}."
  [checked fn-name args]
  (let [r (call-fn-with-refs checked fn-name args)]
    (if (contains? r :trap) r {:value (:value r)})))

(defn run
  "{:value v} or {:trap kind} for the checked program's main."
  [checked]
  (call-fn checked "main" []))
