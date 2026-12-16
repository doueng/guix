;; Tier 2 formal verification: bit-exact pure QF_BV SMT-LIB2 encoder and Z3
;; runner using Scalar Replacement of Aggregates (SROA).
;;
;; Non-recursive value structs and bounded fixed arrays are lowered directly to
;; flat scalar BitVec / Bool variables — zero SMT datatype or array theories —
;; unlocking Z3's full QF_BV bit-blaster for 20-100x faster proofs.
(ns malm.smt
  (:require [clojure.java.shell :as sh]
            [clojure.string :as str]
            [malm.check :as c]
            [malm.interp :as interp]
            [malm.read :as r]))

(def ^:dynamic *z3-cmd* nil)

(defn z3-bin []
  (or *z3-cmd*
      (System/getenv "MALM_Z3")
      (let [{:keys [exit out]} (sh/sh "sh" "-c" "command -v z3")]
        (when (zero? exit) (str/trim out)))
      (let [{:keys [exit out]} (sh/sh "guix" "shell" "z3" "--" "sh" "-c" "command -v z3")]
        (when (zero? exit) (str/trim out)))
      "z3"))

(defn scalar-sort [t]
  (cond (= t :bool) "Bool"
        (c/int-type? t) (str "(_ BitVec " (c/int-bits t) ")")
        :else (throw (ex-info (str "not a scalar SMT type: " t) {:type t}))))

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

(defn new-st
  "An encoding's state. :left holds the breaks that have left an expression
  for an enclosing block, [label pc value] each, until that block ends."
  []
  {:id (atom 0) :decls (atom []) :traps (atom []) :left (atom []) :depth 0})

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

(defn add-trap! [st kind pc cond-expr]
  (when (and (not= pc "false") (not= cond-expr "false"))
    (let [pc (live st pc)]
      (swap! (:traps st) conj [kind (smt-and [pc cond-expr])]))))

(defn coerce-bv [from-t to-t expr]
  (let [fb (c/int-bits from-t)
        tb (c/int-bits to-t)]
    (cond (= fb tb) expr
          (< fb tb) (if (c/signed? from-t)
                      (str "((_ sign_extend " (- tb fb) ") " expr ")")
                      (str "((_ zero_extend " (- tb fb) ") " expr ")"))
          :else (str "((_ extract " (dec tb) " 0) " expr ")"))))

(defn cast-oob-pred [from-t to-t expr]
  (let [fb (c/int-bits from-t)
        tb (c/int-bits to-t)
        w (+ 2 (max fb tb))
        ext (if (c/signed? from-t)
              (str "((_ sign_extend " (- w fb) ") " expr ")")
              (str "((_ zero_extend " (- w fb) ") " expr ")"))
        [lo hi] (c/int-range to-t)]
    (str "(or (bvslt " ext " " (bv-lit w lo) ") (bvsgt " ext " " (bv-lit w hi) "))")))

(defn idx-oob-pred [idx-t idx-expr arr-len]
  (let [ib (c/int-bits idx-t)
        w (+ 2 (max ib 32))
        ext (if (c/signed? idx-t)
              (str "((_ sign_extend " (- w ib) ") " idx-expr ")")
              (str "((_ zero_extend " (- w ib) ") " idx-expr ")"))]
    (str "(or (bvslt " ext " " (bv-lit w 0) ") (bvsge " ext " " (bv-lit w arr-len) "))")))

(defn bv-lt [t a b] (str "(" (if (c/signed? t) "bvslt " "bvult ") a " " b ")"))
(defn bv-le [t a b] (str "(" (if (c/signed? t) "bvsle " "bvule ") a " " b ")"))
(defn bv-gt [t a b] (str "(" (if (c/signed? t) "bvsgt " "bvugt ") a " " b ")"))
(defn bv-ge [t a b] (str "(" (if (c/signed? t) "bvsge " "bvuge ") a " " b ")"))

;; SROA value helpers: structs are {fz sym-val}, arrays are [sym-val ...]
(def enum-sort
  "An enum value is its variant's index, a byte."
  "(_ BitVec 8)")

(defn enum-idx [prog t v] (.indexOf ^java.util.List (:variants (get (:enum-map prog) t)) v))
(defn union-idx [prog t v] (.indexOf ^java.util.List (:variants (get (:union-map prog) t)) v))

(defn dummy-val [prog t]
  (cond (= t :bool) "false"
        (c/int-type? t) (bv-lit (c/int-bits t) 0)
        (contains? (:enum-map prog) t) (bv-lit 8 0)
        ;; an optional is a flag and a payload, which means nothing when the
        ;; flag is false
        (c/opt? t) {::some "false" ::v (dummy-val prog (second t))}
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

(defn smt-ite [st prog t c a b]
  (cond (= c "true") a
        (= c "false") b
        (= a b) a
        (or (= t :bool) (c/int-type? t))
        (define-var! st "ite" (scalar-sort t) (str "(ite " c " " a " " b ")"))
        (contains? (:enum-map prog) t)
        (define-var! st "ite" enum-sort (str "(ite " c " " a " " b ")"))
        (c/opt? t)
        {::some (smt-ite st prog :bool c (::some a) (::some b))
         ::v (smt-ite st prog (second t) c (::v a) (::v b))}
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
  (cond (or (= t :bool) (c/int-type? t) (contains? (:enum-map prog) t)) (str "(= " a " " b ")")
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
        :else (throw (ex-info (str "eq unsupported for " t) {:type t}))))

(declare enc-expr enc-tail enc-call)

(defn check-struct-inv! [st prog sty sv pc]
  (when-let [sd (get (:struct-map prog) sty)]
    (doseq [inv (:invariant sd)]
      (let [iv (enc-expr st prog sv pc inv)]
        (add-trap! st :contract pc (str "(not " iv ")"))))))

(defn enc-arith [st f t a b pc]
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
      "*" (let [w2 (* 2 bits)
                ext (if sgn (str "sign_extend " bits) (str "zero_extend " bits))
                p (define-var! st "mul" (str "(_ BitVec " w2 ")")
                               (str "(bvmul ((_ " ext ") " a ") ((_ " ext ") " b "))"))
                lo (str "((_ extract " (dec bits) " 0) " p ")")]
            (if sgn
              (add-trap! st :overflow pc (str "(not (= " p " ((_ sign_extend " bits ") " lo ")))"))
              (add-trap! st :overflow pc (str "(not (= ((_ extract " (dec w2) " " bits ") " p ") " (bv-lit bits 0) "))")))
            (define-var! st "r" (str "(_ BitVec " bits ")") lo))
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

(defn enc-loop [st prog env pc e]
  (let [mx (or (:max e) (throw (ex-info "SMT verification requires bounded loop {:max N}" {:loop (:id e)})))
        bd (:bound e)
        env0 (reduce (fn [en [z _ init]] (assoc en z (enc-expr st prog en pc init))) env (:binds e))
        b0 (when bd
             (let [bv (enc-expr st prog env0 pc bd)
                   bt (:ty bd)]
               (when (c/signed? bt)
                 (add-trap! st :bound pc (str "(bvslt " bv " " (bv-lit (c/int-bits bt) 0) ")")))
               bv))]
    (loop [iter 0 cur-env env0 cur-pc pc prev-b b0 exits [] all-breaks {}]
      (let [{:keys [val exit-pc recurs breaks]} (enc-tail st prog cur-env cur-pc (:body e))
            exits (if (not= exit-pc "false") (conj exits [exit-pc val]) exits)
            all-breaks (merge-breaks all-breaks breaks)
            my-recurs (filter #(= (:id e) (:id %)) recurs)
            other-recurs (remove #(= (:id e) (:id %)) recurs)
            rec-pc (smt-or (map :pc my-recurs))]
        (cond
          (= rec-pc "false")
          {:val (if (= :never (:ty e)) (dummy-val prog :bool) (combine-exits st prog (:ty e) exits))
           :exit-pc (smt-or (map first exits))
           :recurs other-recurs
           :breaks all-breaks}

          (>= iter mx)
          (do (add-trap! st :bound rec-pc "true")
              {:val (if (= :never (:ty e)) (dummy-val prog :bool) (combine-exits st prog (:ty e) exits))
               :exit-pc (smt-or (map first exits))
               :recurs other-recurs
               :breaks all-breaks})

          :else
          (let [next-pc (define-var! st "lpc" "Bool" rec-pc)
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
            (recur (inc iter) next-env next-pc next-b exits all-breaks)))))))

(defn enc-if
  "Two tail branches under condition cv: fa and fb take their path
  condition and give enc-tail's result."
  [st prog pc cv ty fa fb]
  (let [pc-t (define-var! st "pct" "Bool" (smt-and [pc cv]))
        pc-f (define-var! st "pcf" "Bool" (smt-and [pc (str "(not " cv ")")]))
        ra (fa pc-t)
        rb (fb pc-f)
        ex (smt-or [(:exit-pc ra) (:exit-pc rb)])
        v (cond (= :never ty) (dummy-val prog :bool)
                (= "false" (:exit-pc ra)) (:val rb)
                (= "false" (:exit-pc rb)) (:val ra)
                :else (smt-ite st prog ty cv (:val ra) (:val rb)))]
    {:val v :exit-pc ex
     :recurs (into (:recurs ra) (:recurs rb))
     :breaks (merge-breaks (:breaks ra) (:breaks rb))}))

(defn unsupported-mutation [e]
  (throw (ex-info "let-mut, set!, &mut and uninit are not encoded for Z3 yet (malm M1): not proved" {:op (:op e)})))

(defn enc-tail [st prog env pc e]
  (case (:op e)
    (:let-mut :set :ref) (unsupported-mutation e)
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
                   :err-union [(fn [k] (if (= k "ok") (::ok v) (str "(not " (::ok v) ")")))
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
              :recurs [{:id (:id e) :pc (live st pc) :args args}]
              :breaks {}})
    ;; breaks to this block from inside an expression come back here
    :block (let [n0 (count @(:left st))
                 {:keys [val exit-pc recurs breaks]} (enc-tail st prog env pc (:body e))
                 lbl (:label e)
                 [before since] (split-at n0 @(:left st))
                 _ (reset! (:left st) (into (vec before) (remove #(= lbl (first %)) since)))
                 my-breaks (into (get breaks lbl []) (keep (fn [[l p v]] (when (= l lbl) [p v])) since))
                 rem-breaks (dissoc breaks lbl)
                 exits (cond-> my-breaks (not= exit-pc "false") (conj [exit-pc val]))
                 tot-pc (smt-or (map first exits))]
             {:val (if (= :never (:ty e)) (dummy-val prog :bool) (combine-exits st prog (:ty e) exits))
              :exit-pc tot-pc
              :recurs recurs
              :breaks rem-breaks})
    :break (let [v (enc-expr st prog env pc (:v e))]
             {:val nil :exit-pc "false" :recurs []
              :breaks {(:label e) [[(live st pc) v]]}})
    (let [v (enc-expr st prog env pc e)]
      {:val v :exit-pc (live st pc) :recurs [] :breaks {}})))

(defn enc-expr [st prog env pc e]
  (when (or (c/float-type? (:ty e))
            (some #(c/float-type? (:ty %)) (:args e))
            (c/float-type? (:ty (:e e))))
    (throw (ex-info "floats are not encoded for Z3 (QF_BV only): not proved" {:op (:op e)})))
  (case (:op e)
    (:let-mut :set :ref :uninit) (unsupported-mutation e)
    (:subslice :len :sget)
    (throw (ex-info "slices are not encoded for Z3 yet (malm M3): not proved" {:op (:op e)}))
    :cref (enc-expr st prog env pc (:e e))
    :simd-splat (vec (repeat (:n e) (enc-expr st prog env pc (:v e))))
    :simd-vec (mapv #(enc-expr st prog env pc %) (:args e))
    :simd-lane (let [vv (enc-expr st prog env pc (:v e))
                     in (:idx e)
                     iv (enc-expr st prog env pc in)
                     it (:ty in)
                     n (:n e)]
                 (add-trap! st :bounds pc (idx-oob-pred it iv n))
                 (if (and (= :lit (:op in)) (<= 0 (:v in)) (< (:v in) n))
                   (nth vv (:v in))
                   (let [bits (c/int-bits it)]
                     (reduce (fn [acc k]
                               (smt-ite st prog (:ty e) (str "(= " iv " " (bv-lit bits k) ")") (nth vv k) acc))
                             (nth vv (dec n))
                             (range (- n 2) -1 -1)))))
    :simd-hadd (let [vv (enc-expr st prog env pc (:v e))
                     et (:ty e)]
                 (reduce (fn [acc x] (enc-arith st "+" et acc x pc)) vv))
    :simd-shuffle (let [a (enc-expr st prog env pc (:a e))
                        b (enc-expr st prog env pc (:b e))
                        n (:n e)]
                    (mapv #(if (< % n) (nth a %) (nth b (- % n))) (:mask e)))
    (:str-lit :nan :nan? :defer :on-err :simd-fma :extern-const :addr :addr-mut :deref :ptr-cast :container-of :zeroes :zig-expr)
    (throw (ex-info (str (name (:op e)) " is not encoded for Z3: not proved") {:op (:op e)}))
    :enum-lit (bv-lit 8 (enum-idx prog (:ty e) (:v e)))
    :union-lit (assoc (dummy-val prog (:ty e)) ::tag (bv-lit 8 (union-idx prog (:ty e) (:tag e))))
    :union-val (-> (dummy-val prog (:ty e))
                   (assoc ::tag (bv-lit 8 (union-idx prog (:ty e) (:tag e))))
                   (assoc-in [::p (:tag e)] (enc-expr st prog env pc (:v e))))
    :ok (assoc (dummy-val prog (:ty e)) ::ok "true" ::v (when (:v e) (enc-expr st prog env pc (:v e))))
    :err (assoc (dummy-val prog (:ty e)) ::ok "false" ::e (enc-expr st prog env pc (:v e)))
    :try (throw (ex-info "try! is not encoded for Z3 yet: not proved" {:op :try}))
    :none (dummy-val prog (:ty e))
    :some {::some "true" ::v (enc-expr st prog env pc (:v e))}
    ;; the fallback runs, and can trap, only when e is nil
    :or-else (let [ov (enc-expr st prog env pc (:e e))
                   fb (enc-expr st prog env (smt-and [pc (str "(not " (::some ov) ")")]) (:v e))]
               (smt-ite st prog (:ty e) (::some ov) (::v ov) fb))
    :lit (if (= :bool (:ty e)) (if (:v e) "true" "false") (bv-lit (c/int-bits (:ty e)) (:v e)))
    :local (get env (:z e))
    :as (let [av (enc-expr st prog env pc (:e e))
              ft (:ty (:e e))
              tt (:ty e)]
          (add-trap! st :cast pc (cast-oob-pred ft tt av))
          (define-var! st "as" (scalar-sort tt) (coerce-bv ft tt av)))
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
    :arr-lit (mapv #(enc-expr st prog env pc %) (:args e))
    :aget (let [av (enc-expr st prog env pc (:arr e))
                in (:idx e)
                iv (enc-expr st prog env pc in)
                it (:ty in)
                n (:len e)]
            (add-trap! st :bounds pc (idx-oob-pred it iv n))
            (if (and (= :lit (:op in)) (<= 0 (:v in)) (< (:v in) n))
              (nth av (:v in))
              (let [bits (c/int-bits it)]
                (reduce (fn [acc k]
                          (smt-ite st prog (:ty e) (str "(= " iv " " (bv-lit bits k) ")") (nth av k) acc))
                        (nth av (dec n))
                        (range (- n 2) -1 -1)))))
    :aset (let [av (enc-expr st prog env pc (:arr e))
                in (:idx e)
                iv (enc-expr st prog env pc in)
                vv (enc-expr st prog env pc (:v e))
                it (:ty in)
                n (:len e)
                elem (:elem (get (:array-map prog) (:ty e)))]
            (add-trap! st :bounds pc (idx-oob-pred it iv n))
            (if (and (= :lit (:op in)) (<= 0 (:v in)) (< (:v in) n))
              (assoc av (:v in) vv)
              (let [bits (c/int-bits it)]
                (mapv (fn [k old]
                        (smt-ite st prog elem (str "(= " iv " " (bv-lit bits k) ")") vv old))
                      (range n) av))))
    :call (let [callee (get (:by-z prog) (:fn e))
                args (mapv #(enc-expr st prog env pc %) (:args e))]
            (enc-call st prog callee args pc))
    :prim (let [f (:f e)
                [a-node b-node] (:args e)]
            (case f
              "not" (str "(not " (enc-expr st prog env pc a-node) ")")
              "and" (let [a (enc-expr st prog env pc a-node)
                          b (enc-expr st prog env (smt-and [pc a]) b-node)]
                      (define-var! st "and" "Bool" (str "(and " a " " b ")")))
              "or" (let [a (enc-expr st prog env pc a-node)
                         b (enc-expr st prog env (smt-and [pc (str "(not " a ")")]) b-node)]
                     (define-var! st "or" "Bool" (str "(or " a " " b ")")))
              (let [a (enc-expr st prog env pc a-node)
                    b (enc-expr st prog env pc b-node)
                    t (:ty a-node)]
                (case f
                  "<" (bv-lt t a b)
                  "<=" (bv-le t a b)
                  ">" (bv-gt t a b)
                  ">=" (bv-ge t a b)
                  "=" (smt-eq prog t a b)
                  "not=" (str "(not " (smt-eq prog t a b) ")")
                  (if (c/vec? t)
                    (mapv #(enc-arith st f (nth t 2) %1 %2 pc) a b)
                    (enc-arith st f t a b pc))))))
    ;; a form with a tail inside an expression: a break in it to a block
    ;; outside leaves the expression too
    (let [r (enc-tail st prog env pc e)]
      (swap! (:left st) into (for [[l ps] (:breaks r) [p v] ps] [l p v]))
      (:val r))))

(defn enc-call [st prog callee args pc]
  (when (> (:depth st) 12)
    (throw (ex-info (str "SMT recursion depth exceeded in " (:name callee)) {:fn (:name callee)})))
  (let [cenv (zipmap (map first (:params callee)) args)]
    (doseq [req (:requires callee)]
      (let [rv (enc-expr st prog cenv pc req)]
        (add-trap! st :precondition pc (str "(not " rv ")"))))
    (let [st' (update st :depth inc)
          {:keys [val exit-pc]} (enc-tail st' prog cenv pc (:body callee))
          ens-env (assoc cenv (:ret-z callee) val)]
      (doseq [ens (:ensures callee)]
        (let [ev (enc-expr st' prog ens-env exit-pc ens)]
          (add-trap! st' :postcondition exit-pc (str "(not " ev ")"))))
      val)))

(defn emit-datatypes [_prog]
  "(set-logic QF_BV)\n")

(defn declare-param-val [st prog prefix t leaves]
  (cond
    (or (= t :bool) (c/int-type? t))
    (let [sv (fresh st prefix)]
      (emit-decl! st (str "(declare-const " sv " " (scalar-sort t) ")"))
      (swap! leaves conj [sv t])
      sv)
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

(defn assume-type-invs! [st prog ty sym-val]
  (cond
    (c/opt? ty) (assume-type-invs! st prog (second ty) (::v sym-val))
    (contains? (:union-map prog) ty)
    (doseq [[v pt] (:payload (get (:union-map prog) ty))]
      (assume-type-invs! st prog pt (get (::p sym-val) v)))
    (and (c/err-union? ty) (not= :void (second ty))) (assume-type-invs! st prog (second ty) (::v sym-val))
    (contains? (:struct-map prog) ty)
    (let [sd (get (:struct-map prog) ty)]
      (doseq [inv (:invariant sd)]
        (let [iv (enc-expr st prog sym-val "true" inv)]
          (emit-decl! st (str "(assert " iv ")"))))
      (doseq [[_ fz fty] (:fields sd)]
        (assume-type-invs! st prog fty (get sym-val fz))))
    (contains? (:array-map prog) ty)
    (let [elem (:elem (get (:array-map prog) ty))]
      (doseq [el sym-val]
        (assume-type-invs! st prog elem el)))))

(defn build-param-setup [st prog f]
  (let [leaves (atom [])
        pnames (mapv (fn [[z t nm]]
                       (let [sv (declare-param-val st prog (str "p_" nm) t leaves)]
                         {:z z :ty t :name nm :smt sv}))
                     (:params f))
        env (into {} (map (fn [{:keys [z smt]}] [z smt]) pnames))]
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
      (interp/wrap t u))))

(defn materialize-sym [prog t sym-val by-name]
  (cond
    (or (= t :bool) (c/int-type? t)) (decode-scalar t (get by-name sym-val))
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
    (contains? (:struct-map prog) t)
    (let [sd (get (:struct-map prog) t)]
      (into {} (for [[_ fz fty] (:fields sd)]
                 [fz (materialize-sym prog fty (get sym-val fz) by-name)])))
    (c/vec? t)
    (mapv #(materialize-sym prog (nth t 2) % by-name) sym-val)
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

(defn run-z3 [script timeout-ms]
  (let [cmd (z3-bin)
        {:keys [exit out err]} (sh/sh cmd (str "-T:" (max 1 (quot timeout-ms 1000))) "-in" :in script)]
    (when (and (not= exit 0) (not (str/includes? out "sat")) (not (str/includes? out "unsat")))
      (throw (ex-info (str "z3 failed: " err " / " out) {:exit exit :err err :out out})))
    out))

(defn verify-fn
  "Verifies one function in a checked program with Z3 (pure QF_BV SROA).
  Returns {:fn name :status :proved|:counterexample|:unknown|:skipped ...}."
  ([checked fn-name] (verify-fn checked fn-name {:timeout-ms 5000}))
  ([checked fn-name {:keys [timeout-ms] :or {timeout-ms 5000}}]
   (let [prog (interp/prepare checked)
         f (first (filter #(= fn-name (:name %)) (:fns prog)))
         t0 (System/nanoTime)]
     (try
       (let [st (new-st)
             {:keys [pnames env leaves]} (build-param-setup st prog f)
             {:keys [val exit-pc]} (enc-tail st prog env "true" (:body f))
             ens-env (assoc env (:ret-z f) val)
             _ (doseq [ens (:ensures f)]
                 (let [ev (enc-expr st prog ens-env exit-pc ens)]
                   (add-trap! st :postcondition exit-pc (str "(not " ev ")"))))
             fail-cond (smt-or (map second @(:traps st)))
             script (str "(set-option :produce-models true)\n"
                         (emit-datatypes prog)
                         (str/join "\n" @(:decls st)) "\n"
                         "(assert " fail-cond ")\n"
                         "(check-sat)\n"
                         (get-value-cmd leaves))
             out (run-z3 script timeout-ms)
             ms (/ (- (System/nanoTime) t0) 1e6)
             first-line (str/trim (first (str/split-lines out)))]
         (case first-line
           "unsat" {:fn fn-name :status :proved :ms ms :checks (count @(:traps st))}
           "sat" (let [args (parse-model-args prog pnames out)
                       replay (interp/call-fn checked fn-name args)]
                   {:fn fn-name :status :counterexample :ms ms
                    :args (zipmap (map :name pnames) args)
                    :arg-vec args
                    :replay replay})
           {:fn fn-name :status :unknown :ms ms :raw out}))
       (catch clojure.lang.ExceptionInfo x
         {:fn fn-name :status :skipped :reason (ex-message x)})))))

(defn solve-reach
  "Uses Z3 to find a concrete witness satisfying f's :requires and reach clause idx."
  ([checked fn-name reach-idx] (solve-reach checked fn-name reach-idx {:timeout-ms 3000}))
  ([checked fn-name reach-idx {:keys [timeout-ms] :or {timeout-ms 3000}}]
   (let [prog (interp/prepare checked)
         f (first (filter #(= fn-name (:name %)) (:fns prog)))
         r (nth (:reach f) reach-idx)
         st (new-st)
         {:keys [pnames env leaves]} (build-param-setup st prog f)
         rv (enc-expr st prog env "true" r)
         script (str "(set-option :produce-models true)\n"
                     (emit-datatypes prog)
                     (str/join "\n" @(:decls st)) "\n"
                     "(assert " rv ")\n"
                     "(check-sat)\n"
                     (get-value-cmd leaves))
         out (run-z3 script timeout-ms)
         first-line (str/trim (first (str/split-lines out)))]
     (case first-line
       "sat" (let [args (parse-model-args prog pnames out)]
               {:status :sat :args args :arg-map (zipmap (map :name pnames) args)})
       "unsat" {:status :unsat}
       {:status :unknown :raw out}))))

(defn verify-program
  ([checked] (verify-program checked {}))
  ([checked opts]
   (mapv #(verify-fn checked (:name %) opts) (:fns checked))))
