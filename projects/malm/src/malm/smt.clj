;; Tier 2 formal verification: bit-exact SMT-LIB2 (QF_ABV + non-recursive
;; datatypes) encoder and Z3 runner for Malm functions.
;;
;; For each verified function f:
;;   - Assumes f's :requires and all struct-parameter :invariant predicates.
;;   - Encodes f's body symbolically (including bounded loops up to :max,
;;     struct updates, fixed arrays, and bit-exact trap conditions).
;;   - Queries Z3 for any input that triggers a runtime trap or violates
;;     :ensures. unsat = mathematically proved across all inputs; sat = concrete
;;     counterexample parsed and replayed through malm.interp.
;;   - Also solves :reach predicates to synthesize witness inputs for hybrid PBT.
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

(defn smt-sort [prog t]
  (cond (= t :bool) "Bool"
        (c/int-type? t) (str "(_ BitVec " (c/int-bits t) ")")
        (contains? (:struct-map prog) t) (:z (get (:struct-map prog) t))
        (contains? (:array-map prog) t)
        (let [ai (get (:array-map prog) t)]
          (str "(Array (_ BitVec 32) " (smt-sort prog (:elem ai)) ")"))
        :else (throw (ex-info (str "unsupported SMT type " t) {:type t}))))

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
          (= 1 (count xs)) (first xs)
          :else (str "(and " (str/join " " xs) ")"))))

(defn smt-or [xs]
  (let [xs (remove #(= "false" %) xs)]
    (cond (empty? xs) "false"
          (= 1 (count xs)) (first xs)
          :else (str "(or " (str/join " " xs) ")"))))

(defn add-trap! [st kind pc cond-expr]
  (when (and (not= pc "false") (not= cond-expr "false"))
    (swap! (:traps st) conj [kind (smt-and [pc cond-expr])])))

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
        [lo hi] (c/int-range to-t)
        lo-bv (bv-lit w lo)
        hi-bv (bv-lit w hi)]
    (str "(or (bvslt " ext " " lo-bv ") (bvsgt " ext " " hi-bv "))")))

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

(defn dummy-val [prog t]
  (cond (= t :bool) "false"
        (c/int-type? t) (bv-lit (c/int-bits t) 0)
        (contains? (:struct-map prog) t)
        (let [s (get (:struct-map prog) t)]
          (str "(mk_" (:z s) " " (str/join " " (map #(dummy-val prog (nth % 2)) (:fields s))) ")"))
        (contains? (:array-map prog) t)
        (let [a (get (:array-map prog) t)]
          (str "((as const " (smt-sort prog t) ") " (dummy-val prog (:elem a)) ")"))
        :else (throw (ex-info (str "no dummy for " t) {:type t}))))

(declare enc-expr enc-call)

(defn check-struct-inv! [st prog sty sv pc]
  (when-let [sd (get (:struct-map prog) sty)]
    (when (seq (:invariant sd))
      (let [fenv (into {} (for [[_ fz _] (:fields sd)]
                            [fz (str "(" (:z sd) "_" fz " " sv ")")]))]
        (doseq [inv (:invariant sd)]
          (let [iv (enc-expr st prog fenv pc inv)]
            (add-trap! st :contract pc (str "(not " iv ")"))))))))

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
      "*" (do (let [w2 (* 2 bits)
                    ext (if sgn (str "sign_extend " bits) (str "zero_extend " bits))
                    p (define-var! st "mul" (str "(_ BitVec " w2 ")")
                                   (str "(bvmul ((_ " ext ") " a ") ((_ " ext ") " b "))"))
                    lo (str "((_ extract " (dec bits) " 0) " p ")")]
                (if sgn
                  (add-trap! st :overflow pc (str "(not (= " p " ((_ sign_extend " bits ") " lo ")))"))
                  (add-trap! st :overflow pc (str "(not (= ((_ extract " (dec w2) " " bits ") " p ") " (bv-lit bits 0) "))")))
                (define-var! st "r" (str "(_ BitVec " bits ")") lo)))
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

;; Symbolic tail/branch evaluator returning {:val smt-expr :exit-pc smt-bool :recurs [...] :breaks {...}}
(declare enc-tail)

(defn combine-exits [prog ty pairs]
  (let [pairs (remove #(= "false" (first %)) pairs)]
    (cond (empty? pairs) (dummy-val prog ty)
          (= 1 (count pairs)) (second (first pairs))
          :else (reduce (fn [acc [c v]] (str "(ite " c " " v " " acc ")"))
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
          {:val (if (= :never (:ty e)) (dummy-val prog :bool) (combine-exits prog (:ty e) exits))
           :exit-pc (smt-or (map first exits))
           :recurs other-recurs
           :breaks all-breaks}

          (>= iter mx)
          (do (add-trap! st :bound rec-pc "true")
              {:val (if (= :never (:ty e)) (dummy-val prog :bool) (combine-exits prog (:ty e) exits))
               :exit-pc (smt-or (map first exits))
               :recurs other-recurs
               :breaks all-breaks})

          :else
          (let [next-pc (define-var! st "lpc" "Bool" rec-pc)
                next-env (reduce (fn [en [idx [z ty _]]]
                                   (let [v (define-var! st "lv" (smt-sort prog ty)
                                                        (combine-exits prog ty (map (fn [r] [(:pc r) (nth (:args r) idx)]) my-recurs)))]
                                     (assoc en z v)))
                                 cur-env (map-indexed vector (:binds e)))
                next-b (when bd
                         (let [nb (enc-expr st prog next-env next-pc bd)
                               bt (:ty bd)]
                           (when (c/signed? bt)
                             (add-trap! st :bound next-pc (str "(bvslt " nb " " (bv-lit (c/int-bits bt) 0) ")")))
                           (add-trap! st :bound next-pc (bv-ge bt nb prev-b))
                           nb))]
            (recur (inc iter) next-env next-pc next-b exits all-breaks)))))))

(defn enc-tail [st prog env pc e]
  (case (:op e)
    :let (let [env2 (reduce (fn [en [z _ init]] (assoc en z (enc-expr st prog en pc init))) env (:binds e))]
           (enc-tail st prog env2 pc (:body e)))
    :do (do (doseq [s (:stmts e)] (enc-expr st prog env pc s))
            (enc-tail st prog env pc (:ret e)))
    :if (let [cv (enc-expr st prog env pc (:c e))
              pc-t (define-var! st "pct" "Bool" (smt-and [pc cv]))
              pc-f (define-var! st "pcf" "Bool" (smt-and [pc (str "(not " cv ")")]))
              ra (enc-tail st prog env pc-t (:a e))
              rb (enc-tail st prog env pc-f (:b e))
              ex (smt-or [(:exit-pc ra) (:exit-pc rb)])
              v (cond (= :never (:ty e)) (dummy-val prog :bool)
                      (= "false" (:exit-pc ra)) (:val rb)
                      (= "false" (:exit-pc rb)) (:val ra)
                      :else (define-var! st "ifv" (smt-sort prog (:ty e)) (str "(ite " cv " " (:val ra) " " (:val rb) ")")))]
          {:val v :exit-pc ex
           :recurs (into (:recurs ra) (:recurs rb))
           :breaks (merge-breaks (:breaks ra) (:breaks rb))})
    :loop (enc-loop st prog env pc e)
    :recur {:val nil :exit-pc "false"
            :recurs [{:id (:id e) :pc pc :args (mapv #(enc-expr st prog env pc %) (:args e))}]
            :breaks {}}
    :block (let [{:keys [val exit-pc recurs breaks]} (enc-tail st prog env pc (:body e))
                 lbl (:label e)
                 my-breaks (get breaks lbl [])
                 rem-breaks (dissoc breaks lbl)
                 exits (cond-> my-breaks (not= exit-pc "false") (conj [exit-pc val]))
                 tot-pc (smt-or (map first exits))]
             {:val (if (= :never (:ty e)) (dummy-val prog :bool) (combine-exits prog (:ty e) exits))
              :exit-pc tot-pc
              :recurs recurs
              :breaks rem-breaks})
    :break {:val nil :exit-pc "false" :recurs []
            :breaks {(:label e) [[pc (enc-expr st prog env pc (:v e))]]}}
    {:val (enc-expr st prog env pc e) :exit-pc pc :recurs [] :breaks {}}))

(defn enc-expr [st prog env pc e]
  (case (:op e)
    :lit (if (= :bool (:ty e)) (if (:v e) "true" "false") (bv-lit (c/int-bits (:ty e)) (:v e)))
    :local (get env (:z e))
    :as (let [av (enc-expr st prog env pc (:e e))
              ft (:ty (:e e))
              tt (:ty e)]
          (add-trap! st :cast pc (cast-oob-pred ft tt av))
          (define-var! st "as" (smt-sort prog tt) (coerce-bv ft tt av)))
    :trunc (let [av (enc-expr st prog env pc (:e e))
                 ft (:ty (:e e))
                 tt (:ty e)]
             (define-var! st "tr" (smt-sort prog tt) (coerce-bv ft tt av)))
    :struct-lit (let [args (mapv #(enc-expr st prog env pc %) (:args e))
                      sv (define-var! st "st" (:z e) (str "(mk_" (:z e) " " (str/join " " args) ")"))]
                  (check-struct-inv! st prog (:struct e) sv pc)
                  sv)
    :field (let [sv (enc-expr st prog env pc (:e e))
                 sd (get (:struct-map prog) (:struct e))]
             (define-var! st "fld" (smt-sort prog (:ty e)) (str "(" (:z sd) "_" (:fz e) " " sv ")")))
    :with (let [sv (enc-expr st prog env pc (:e e))
                nv (enc-expr st prog env pc (:v e))
                sd (get (:struct-map prog) (:struct e))
                fargs (mapv (fn [[fnm fz _]]
                              (if (= fnm (:field e)) nv (str "(" (:z sd) "_" fz " " sv ")")))
                            (:fields sd))
                out (define-var! st "ws" (:z sd) (str "(mk_" (:z sd) " " (str/join " " fargs) ")"))]
            (check-struct-inv! st prog (:struct e) out pc)
            out)
    :arr-repeat (let [vv (enc-expr st prog env pc (:v e))]
                  (define-var! st "ar" (smt-sort prog (:ty e))
                               (str "((as const " (smt-sort prog (:ty e)) ") " vv ")")))
    :aget (let [av (enc-expr st prog env pc (:arr e))
                iv (enc-expr st prog env pc (:idx e))
                it (:ty (:idx e))]
            (add-trap! st :bounds pc (idx-oob-pred it iv (:len e)))
            (define-var! st "ag" (smt-sort prog (:ty e))
                         (str "(select " av " " (coerce-bv it :u32 iv) ")")))
    :aset (let [av (enc-expr st prog env pc (:arr e))
                iv (enc-expr st prog env pc (:idx e))
                vv (enc-expr st prog env pc (:v e))
                it (:ty (:idx e))]
            (add-trap! st :bounds pc (idx-oob-pred it iv (:len e)))
            (define-var! st "as" (smt-sort prog (:ty e))
                         (str "(store " av " " (coerce-bv it :u32 iv) " " vv ")")))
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
                  "=" (str "(= " a " " b ")")
                  "not=" (str "(not (= " a " " b "))")
                  (enc-arith st f t a b pc)))))
    ;; Compound forms in expression position
    (:val (enc-tail st prog env pc e))))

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
          (add-trap! st :postcondition exit-pc (str "(not " ev ")"))))
      val)))

(defn emit-datatypes [prog]
  (apply str
         (for [sd (:structs prog)]
           (str "(declare-datatype " (:z sd) " ((mk_" (:z sd) " "
                (str/join " " (for [[_ fz fty] (:fields sd)]
                                (str "(" (:z sd) "_" fz " " (smt-sort prog fty) ")")))
                ")))\n"))))

;; Parse Z3 get-value S-expressions back into Clojure values (ints, bools, structs, arrays)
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

(defn decode-smt-val [prog t sexp]
  (cond
    (= t :bool) (= sexp "true")
    (c/int-type? t)
    (let [bits (c/int-bits t)
          u (cond (and (string? sexp) (str/starts-with? sexp "#x"))
                  (r/digits->int (subs sexp 2) 16)
                  (and (string? sexp) (str/starts-with? sexp "#b"))
                  (r/digits->int (subs sexp 2) 2)
                  (and (vector? sexp) (= (first sexp) "_") (str/starts-with? (second sexp) "bv"))
                  (r/digits->int (subs (second sexp) 2) 10)
                  :else (throw (ex-info (str "cannot decode bv " (pr-str sexp)) {:sexp sexp})))]
      (interp/wrap t u))
    (contains? (:struct-map prog) t)
    (let [sd (get (:struct-map prog) t)
          fvals (rest sexp)]
      (into {} (map (fn [[_ fz fty] v] [fz (decode-smt-val prog fty v)]) (:fields sd) fvals)))
    (contains? (:array-map prog) t)
    (let [ai (get (:array-map prog) t)
          elem (:elem ai)
          n (:len ai)]
      (letfn [(eval-arr [sx]
                (cond (and (vector? sx) (= (first sx) "store"))
                      (let [base (eval-arr (nth sx 1))
                            idx (decode-smt-val prog :u32 (nth sx 2))
                            v (decode-smt-val prog elem (nth sx 3))]
                        (if (and (>= idx 0) (< idx n)) (assoc base idx v) base))
                      (and (vector? sx) (vector? (first sx)) (= (second (first sx)) "const"))
                      (vec (repeat n (decode-smt-val prog elem (second sx))))
                      :else (vec (repeat n (decode-smt-val prog elem sx)))))]
        (eval-arr sexp)))
    :else sexp))

(defn run-z3 [script timeout-ms]
  (let [cmd (z3-bin)
        {:keys [exit out err]} (sh/sh cmd (str "-T:" (max 1 (quot timeout-ms 1000))) "-in" :in script)]
    (when (and (not= exit 0) (not (str/includes? out "sat")) (not (str/includes? out "unsat")))
      (throw (ex-info (str "z3 failed: " err " / " out) {:exit exit :err err :out out})))
    out))

(defn build-param-setup [st prog f]
  (let [pnames (mapv (fn [[z t nm]]
                       (let [sv (fresh st (str "p_" nm))]
                         (emit-decl! st (str "(declare-const " sv " " (smt-sort prog t) ")"))
                         {:z z :ty t :name nm :smt sv}))
                     (:params f))
        env (into {} (map (fn [{:keys [z smt]}] [z smt]) pnames))]
    ;; Assume struct invariants on parameters
    (doseq [{:keys [ty smt]} pnames]
      (when-let [sd (get (:struct-map prog) ty)]
        (when (seq (:invariant sd))
          (let [fenv (into {} (for [[_ fz _] (:fields sd)]
                                [fz (str "(" (:z sd) "_" fz " " smt ")")]))]
            (doseq [inv (:invariant sd)]
              (let [iv (enc-expr st prog fenv "true" inv)]
                (emit-decl! st (str "(assert " iv ")"))))))))
    ;; Assume function :requires
    (doseq [req (:requires f)]
      (let [rv (enc-expr st prog env "true" req)]
        (emit-decl! st (str "(assert " rv ")"))))
    {:pnames pnames :env env}))

(defn parse-model-args [prog pnames out]
  (if (empty? pnames)
    []
    (let [lines (str/split-lines out)
          idx (.indexOf lines "sat")
          body (str/join "\n" (subvec (vec lines) (inc idx)))
          parsed (parse-smt-sexp body)
          by-name (into {} (map (fn [[k v]] [k v]) parsed))]
      (mapv (fn [{:keys [ty smt]}] (decode-smt-val prog ty (get by-name smt))) pnames))))

(defn verify-fn
  "Verifies one function in a checked program with Z3.
  Returns {:fn name :status :proved|:counterexample|:unknown|:skipped ...}."
  ([checked fn-name] (verify-fn checked fn-name {:timeout-ms 5000}))
  ([checked fn-name {:keys [timeout-ms] :or {timeout-ms 5000}}]
   (let [prog (interp/prepare checked)
         f (first (filter #(= fn-name (:name %)) (:fns prog)))
         t0 (System/nanoTime)]
     (try
       (let [st {:id (atom 0) :decls (atom []) :traps (atom []) :depth 0}
             {:keys [pnames env]} (build-param-setup st prog f)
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
                         (when (seq pnames)
                           (str "(get-value (" (str/join " " (map :smt pnames)) "))\n")))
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
  "Uses Z3 to find a concrete witness satisfying f's :requires and reach clause idx.
  Returns {:status :sat :args [...] :arg-map {...}} or {:status :unsat}."
  ([checked fn-name reach-idx] (solve-reach checked fn-name reach-idx {:timeout-ms 3000}))
  ([checked fn-name reach-idx {:keys [timeout-ms] :or {timeout-ms 3000}}]
   (let [prog (interp/prepare checked)
         f (first (filter #(= fn-name (:name %)) (:fns prog)))
         r (nth (:reach f) reach-idx)
         st {:id (atom 0) :decls (atom []) :traps (atom []) :depth 0}
         {:keys [pnames env]} (build-param-setup st prog f)
         rv (enc-expr st prog env "true" r)
         script (str "(set-option :produce-models true)\n"
                     (emit-datatypes prog)
                     (str/join "\n" @(:decls st)) "\n"
                     "(assert " rv ")\n"
                     "(check-sat)\n"
                     (when (seq pnames)
                       (str "(get-value (" (str/join " " (map :smt pnames)) "))\n")))
         out (run-z3 script timeout-ms)
         first-line (str/trim (first (str/split-lines out)))]
     (case first-line
       "sat" (let [args (parse-model-args prog pnames out)]
               {:status :sat :args args :arg-map (zipmap (map :name pnames) args)})
       "unsat" {:status :unsat}
       {:status :unknown :raw out}))))

(defn verify-program
  "Verifies every function in checked (skipping unbounded loops cleanly)."
  ([checked] (verify-program checked {}))
  ([checked opts]
   (mapv #(verify-fn checked (:name %) opts) (:fns checked))))
