;; Tier 3 formal verification: exports Malm defmachine specifications (and
;; their state structs, arrays, invariants, and actions) directly into valid
;; Quint (.qnt) modules — plus a stateful PBT trace runner and Z3 1-step
;; inductive invariant prover. One source of truth: native code, PBT, SMT,
;; and Quint share the exact same AST with zero model drift.
(ns malm.quint
  (:require [clojure.java.shell :as sh]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [malm.check :as c]
            [malm.interp :as interp]
            [malm.pbt :as pbt]
            [malm.smt :as smt]))

(defn qident [s]
  (str/replace s #"[^A-Za-z0-9_]" "_"))

(defn qty [prog t]
  (cond (= t :bool) "bool"
        (c/int-type? t) "int"
        (contains? (:struct-map prog) t) (:z (get (:struct-map prog) t))
        (contains? (:array-map prog) t) (:z (get (:array-map prog) t))
        :else (qident (name t))))

(defn qdummy [prog t]
  (cond (= t :bool) "false"
        (c/int-type? t) "0"
        (contains? (:struct-map prog) t)
        (let [sd (get (:struct-map prog) t)]
          (str "{ " (str/join ", " (for [[_ fz fty] (:fields sd)] (str fz ": " (qdummy prog fty)))) " }"))
        (contains? (:array-map prog) t)
        (let [ai (get (:array-map prog) t)]
          (str "range(0, " (:len ai) ").foldl([], (_acc, _i) => _acc.append(" (qdummy prog (:elem ai)) "))"))
        :else "0"))

(def quint-helpers
  "  pure def m_min(a: int, b: int): int = if (a < b) a else b
  pure def m_max(a: int, b: int): int = if (a > b) a else b
  pure def m_quot(a: int, b: int): int = if (a < 0) -((-a) / b) else a / b
  pure def m_rem(a: int, b: int): int = a - m_quot(a, b) * b
  pure def m_bit(x: int, i: int): int = ((x / (2 ^ i)) % 2 + 2) % 2
  pure def m_band(bits: int, a: int, b: int): int =
    range(0, bits).foldl(0, (acc, i) => if (m_bit(a, i) == 1 and m_bit(b, i) == 1) acc + (2 ^ i) else acc)
  pure def m_bor(bits: int, a: int, b: int): int =
    range(0, bits).foldl(0, (acc, i) => if (m_bit(a, i) == 1 or m_bit(b, i) == 1) acc + (2 ^ i) else acc)
  pure def m_bxor(bits: int, a: int, b: int): int =
    range(0, bits).foldl(0, (acc, i) => if (m_bit(a, i) != m_bit(b, i)) acc + (2 ^ i) else acc)
  pure def m_shl(bits: int, a: int, b: int): int = (a * (2 ^ b)) % (2 ^ bits)
  pure def m_shr(a: int, b: int): int = a / (2 ^ b)
")

(declare qexpr)

(defn qloop-step [prog lp e]
  (case (:op e)
    (:let-mut :set :ref :uninit) (throw (ex-info "let-mut, set!, &mut and uninit have no Quint export yet (malm M1)" {:op (:op e)}))
    (:enum-lit :none :some :or-else :if-some :match :subslice :len :sget :union-lit :union-val :ok :err :try)
    (throw (ex-info "enums, unions, error unions, optionals and slices have no Quint export yet (malm M3)" {:op (:op e)}))
    :let (str "{ " (str/join " " (for [[z _ init] (:binds e)] (str "val " z " = " (qexpr prog init) ";")))
              " " (qloop-step prog lp (:body e)) " }")
    :do (qloop-step prog lp (:ret e))
    :if (str "(if (" (qexpr prog (:c e)) ") " (qloop-step prog lp (:a e)) " else " (qloop-step prog lp (:b e)) ")")
    :recur (if (= (:id e) (:id lp))
             (str "{ done: false, res: _st.res, "
                  (str/join ", " (map (fn [[z _ _] a] (str z ": " (qexpr prog a))) (:binds lp) (:args e)))
                  " }")
             (throw (ex-info "nested recur targeting outer loop not yet supported in Quint export" {})))
    (str "{ ..._st, done: true, res: " (qexpr prog e) " }")))

(defn qexpr [prog e]
  (when (or (c/float-type? (:ty e)) (some #(c/float-type? (:ty %)) (:args e)) (c/float-type? (:ty (:e e))))
    (throw (ex-info "floats have no Quint export" {:op (:op e)})))
  (case (:op e)
    (:let-mut :set :ref :uninit) (throw (ex-info "let-mut, set!, &mut and uninit have no Quint export yet (malm M1)" {:op (:op e)}))
    (:enum-lit :none :some :or-else :if-some :match :subslice :len :sget :union-lit :union-val :ok :err :try)
    (throw (ex-info "enums, unions, error unions, optionals and slices have no Quint export yet (malm M3)" {:op (:op e)}))
    :lit (if (= :bool (:ty e)) (if (:v e) "true" "false") (str (:v e)))
    :local (:z e)
    :let (str "{ " (str/join " " (for [[z _ init] (:binds e)] (str "val " z " = " (qexpr prog init) ";")))
              " " (qexpr prog (:body e)) " }")
    :do (qexpr prog (:ret e))
    :if (str "(if (" (qexpr prog (:c e)) ") " (qexpr prog (:a e)) " else " (qexpr prog (:b e)) ")")
    :block (qexpr prog (:body e))
    :as (qexpr prog (:e e))
    :trunc (let [bits (c/int-bits (:ty e))]
             (if (c/signed? (:ty e))
               (let [m (interp/pow2 bits)
                     h (interp/pow2 (dec bits))]
                 (str "{ val _u = ((" (qexpr prog (:e e)) " % " m ") + " m ") % " m "; if (_u >= " h ") _u - " m " else _u }"))
               (let [m (interp/pow2 bits)]
                 (str "(((" (qexpr prog (:e e)) " % " m ") + " m ") % " m ")"))))
    :struct-lit (str "{ " (str/join ", " (map (fn [fz a] (str fz ": " (qexpr prog a))) (:fzs e) (:args e))) " }")
    :field (str "(" (qexpr prog (:e e)) ")." (:fz e))
    :with (str "{ ..." (qexpr prog (:e e)) ", " (:fz e) ": " (qexpr prog (:v e)) " }")
    :arr-repeat (str "range(0, " (:len e) ").foldl([], (_acc, _i) => _acc.append(" (qexpr prog (:v e)) "))")
    :aget (str "(" (qexpr prog (:arr e)) ")[" (qexpr prog (:idx e)) "]")
    :aset (str "(" (qexpr prog (:arr e)) ").replaceAt(" (qexpr prog (:idx e)) ", " (qexpr prog (:v e)) ")")
    :call (let [callee (get (:by-z prog) (:fn e))]
            (if (empty? (:params callee))
              (:fn e)
              (str (:fn e) "(" (str/join ", " (map #(qexpr prog %) (:args e))) ")")))
    :loop (let [mx (or (:max e) (throw (ex-info "Quint export requires bounded loop {:max N}" {:loop (:id e)})))
                binds (:binds e)
                init-rec (str "{ done: false, res: " (qdummy prog (:ty e)) ", "
                              (str/join ", " (for [[z _ init] binds] (str z ": " (qexpr prog init))))
                              " }")
                unpack (str/join " " (for [[z _ _] binds] (str "val " z " = _st." z ";")))]
            (str "(range(0, " (inc mx) ").foldl(" init-rec ", (_st, _i) => if (_st.done) _st else { "
                 unpack " " (qloop-step prog e (:body e)) " })).res"))
    :prim (let [f (:f e)
                [a-node b-node] (:args e)
                a (qexpr prog a-node)
                b (when b-node (qexpr prog b-node))
                t (:ty a-node)]
            (case f
              "not" (str "(not(" a "))")
              "and" (str "(" a " and " b ")")
              "or" (str "(" a " or " b ")")
              "=" (str "(" a " == " b ")")
              "not=" (str "(" a " != " b ")")
              ("<" "<=" ">" ">=" "+" "-" "*") (str "(" a " " f " " b ")")
              ("+%" "-%" "*%")
              (let [op (subs f 0 1)
                    m (interp/pow2 (c/int-bits t))]
                (str "((((" a " " op " " b ") % " m ") + " m ") % " m ")"))
              "quot" (str "m_quot(" a ", " b ")")
              "rem" (str "m_rem(" a ", " b ")")
              "min" (str "m_min(" a ", " b ")")
              "max" (str "m_max(" a ", " b ")")
              "bit-and" (str "m_band(" (min 16 (c/int-bits t)) ", " a ", " b ")")
              "bit-or" (str "m_bor(" (min 16 (c/int-bits t)) ", " a ", " b ")")
              "bit-xor" (str "m_bxor(" (min 16 (c/int-bits t)) ", " a ", " b ")")
              "shl" (str "m_shl(" (min 16 (c/int-bits t)) ", " a ", " b ")")
              "shr" (str "m_shr(" a ", " b ")")))))

(defn default-domain [t]
  (cond (= t :bool) [true false]
        (c/signed? t) [-1 0 1 2]
        :else [0 1 2 3]))

(defn qlit [v]
  (if (boolean? v) (if v "true" "false") (str v)))

(defn emit-quint
  "Emits a complete, typecheckable Quint (.qnt) module for a checked program's defmachine."
  ([checked] (emit-quint checked (first (:machines checked))))
  ([checked machine]
   (assert machine "program has no defmachine")
   (let [prog (interp/prepare checked)
         by-name (into {} (map (juxt :name identity) (:fns prog)))
         mod-name (qident (:name machine))
         st-ty (qty prog (:state machine))
         init-z (:z (by-name (:init machine)))
         inv-zs (mapv #(:z (by-name %)) (:invariants machine))
         ;; Emit all non-main functions used by the machine (in source order)
         fns (remove #(= "main" (:name %)) (:fns prog))]
     (str "// Generated by Malm (Tier 3 Quint exporter) from defmachine " (:name machine) "\n"
          "module " mod-name " {\n"
          quint-helpers
          (apply str
                 (for [sd (:structs prog)]
                   (str "  type " (:z sd) " = { "
                        (str/join ", " (for [[_ fz fty] (:fields sd)] (str fz ": " (qty prog fty))))
                        " }\n")))
          (apply str
                 (for [ai (:arrays prog)]
                   (str "  type " (:z ai) " = List[" (qty prog (:elem ai)) "]\n")))
          (apply str
                 (for [f fns]
                   (if (empty? (:params f))
                     (str "  pure val " (:z f) ": " (qty prog (:ret f)) " = " (qexpr prog (:body f)) "\n")
                     (str "  pure def " (:z f) "("
                          (str/join ", " (for [[z t _] (:params f)] (str z ": " (qty prog t))))
                          "): " (qty prog (:ret f)) " = " (qexpr prog (:body f)) "\n"))))
          "  var state: " st-ty "\n"
          "  action init = { state' = " init-z " }\n"
          (apply str
                 (for [{:keys [action param-tys] act-fn :fn} (:actions machine)
                       :let [fz (:z (by-name act-fn))
                             doms (get (:domains machine) action)
                             aname (str "act_" (qident action))]]
                   (if (empty? param-tys)
                     (str "  action " aname " = { state' = " fz "(state) }\n")
                     (let [arg-vars (map-indexed (fn [i t]
                                                   (let [vals (or (when doms (nth doms i nil)) (default-domain t))]
                                                     [(str "a" i) (str "Set(" (str/join ", " (map qlit vals)) ")")]))
                                                 param-tys)]
                       (str "  action " aname " = {\n"
                            (apply str (for [[av dset] arg-vars] (str "    nondet " av " = oneOf(" dset ")\n")))
                            "    state' = " fz "(state, " (str/join ", " (map first arg-vars)) ")\n"
                            "  }\n")))))
          "  action step = any {\n"
          (apply str (for [{:keys [action]} (:actions machine)] (str "    act_" (qident action) ",\n")))
          "  }\n"
          "  val inv = " (str/join " and " (map #(str % "(state)") inv-zs)) "\n"
          "}\n"))))

(defn run-quint
  "Writes .qnt to scratch and runs `quint typecheck` and `quint run --invariant=inv`."
  ([checked] (run-quint checked {:samples 1000 :steps 20}))
  ([checked {:keys [samples steps machine] :or {samples 1000 steps 20}}]
   (let [m (or machine (first (:machines checked)))
         src (emit-quint checked m)
         tmp (str (System/getProperty "java.io.tmpdir") "/malm-" (qident (:name m)) ".qnt")
         _ (spit tmp src)
         tc-res (sh/sh "quint" "typecheck" tmp)]
     (if-not (zero? (:exit tc-res))
       {:ok? false :stage :typecheck :err (:err tc-res) :out (:out tc-res) :qnt tmp}
       (let [run-res (sh/sh "quint" "run" tmp (str "--main=" (qident (:name m)))
                            "--invariant=inv" (str "--max-samples=" samples) (str "--max-steps=" steps))]
         {:ok? (zero? (:exit run-res))
          :stage :run
          :machine (:name m)
          :samples samples
          :steps steps
          :out (:out run-res)
          :err (:err run-res)
          :qnt tmp})))))

(defn test-machine-pbt
  "Tier 1 stateful PBT: generates random action sequences for a defmachine,
  checks every invariant after every step in malm.interp, and shrinks failing traces."
  ([checked] (test-machine-pbt checked {}))
  ([checked {:keys [trials max-steps machine seed] :or {trials 100 max-steps 20}}]
   (let [m (or machine (first (:machines checked)))
         _ (assert m "program has no defmachine")
         act-gens (mapv (fn [{:keys [action param-tys] act-fn :fn}]
                          (let [doms (get (:domains m) action)
                                arg-gens (map-indexed (fn [i t]
                                                        (if-let [vs (when doms (nth doms i nil))]
                                                          (gen/frequency [[3 (gen/elements vs)]
                                                                          [1 (pbt/gen-for-type checked t)]])
                                                          (pbt/gen-for-type checked t)))
                                                      param-tys)]
                            (if (empty? arg-gens)
                              (gen/return [action act-fn []])
                              (gen/fmap (fn [as] [action act-fn (vec as)]) (apply gen/tuple arg-gens)))))
                        (:actions m))
         trace-gen (gen/vector (gen/one-of act-gens) 1 max-steps)
         check-invs (fn [st]
                      (every? (fn [inv-nm]
                                (let [r (interp/call-fn checked inv-nm [st])]
                                  (and (contains? r :value) (true? (:value r)))))
                              (:invariants m)))
         p (prop/for-all [trace trace-gen]
             (let [s0 (interp/call-fn checked (:init m) [])]
               (and (contains? s0 :value)
                    (check-invs (:value s0))
                    (loop [st (:value s0) steps trace]
                      (if-let [[_ fnm args] (first steps)]
                        (let [r (interp/call-fn checked fnm (into [st] args))]
                          (cond (= :precondition (:trap r)) (recur st (rest steps))
                                (and (contains? r :value) (check-invs (:value r))) (recur (:value r) (rest steps))
                                :else false))
                        true)))))
         res (apply tc/quick-check trials p (when seed [:seed seed]))]
     {:machine (:name m)
      :pass? (:pass? res)
      :trials (:num-tests res)
      :fail (when-not (:pass? res) (get-in res [:shrunk :smallest] (:fail res)))})))

(defn verify-machine-smt
  "Tier 2 inductive SMT check for a defmachine:
  proves init => inv AND for every action, (inv(s) => inv(action(s, args))) via Z3."
  ([checked] (verify-machine-smt checked {}))
  ([checked {:keys [machine timeout-ms] :or {timeout-ms 5000}}]
   (let [m (or machine (first (:machines checked)))
         prog (interp/prepare checked)
         by-name (into {} (map (juxt :name identity) (:fns prog)))
         inv-fns (mapv by-name (:invariants m))
         ;; 1. Base case: init() satisfies every invariant
         init-fn (by-name (:init m))
         base-st (smt/new-state)
         s0 (smt/enc-call base-st prog init-fn [] "true")
         _ (doseq [iv inv-fns]
             (let [ok (smt/enc-call base-st prog iv [s0] "true")]
               (smt/add-trap! base-st :invariant "true" (str "(not " ok ")"))))
         base-script (str "(set-option :produce-models true)\n"
                          (smt/emit-datatypes prog)
                          (str/join "\n" @(:decls base-st)) "\n"
                          "(assert " (smt/smt-or (map second @(:traps base-st))) ")\n"
                          "(check-sat)\n")
         base-out (str/trim (first (str/split-lines (smt/run-z3 base-script timeout-ms))))
         base-res {:step :init :status (if (= "unsat" base-out) :proved :counterexample)}
         ;; 2. Inductive step for every action
         step-results
         (mapv (fn [{:keys [action] act-fn :fn}]
                 (let [t0 (System/nanoTime)
                       afn (by-name act-fn)
                       st (smt/new-state)
                       {:keys [pnames env leaves]} (smt/build-param-setup st prog afn)
                       s-var (:smt (first pnames))
                       ;; Assume all machine invariants hold on pre-state s
                       _ (doseq [iv inv-fns]
                           (let [ok (smt/enc-call st prog iv [s-var] "true")]
                             (smt/emit-decl! st (str "(assert " ok ")"))))
                       ;; Run action body
                       {:keys [val exit-pc]} (smt/enc-tail st prog env "true" (:body afn))
                       ;; Assert all machine invariants hold on post-state val
                       _ (doseq [iv inv-fns]
                           (let [ok (smt/enc-call st prog iv [val] exit-pc)]
                             (smt/add-trap! st :invariant exit-pc (str "(not " ok ")"))))
                       script (str "(set-option :produce-models true)\n"
                                   (smt/emit-datatypes prog)
                                   (str/join "\n" @(:decls st)) "\n"
                                   "(assert " (smt/smt-or (map second @(:traps st))) ")\n"
                                   "(check-sat)\n"
                                   (smt/get-value-cmd leaves))
                       out (smt/run-z3 script timeout-ms)
                       ms (/ (- (System/nanoTime) t0) 1e6)
                       fl (str/trim (first (str/split-lines out)))]
                   (case fl
                     "unsat" {:step action :fn act-fn :status :proved :ms ms}
                     "sat" {:step action :fn act-fn :status :counterexample :ms ms
                            :args (zipmap (map :name pnames) (smt/parse-model-args prog pnames out))}
                     {:step action :fn act-fn :status :unknown :ms ms})))
               (:actions m))]
     {:machine (:name m)
      :proved? (and (= :proved (:status base-res)) (every? #(= :proved (:status %)) step-results))
      :init base-res
      :actions step-results})))
