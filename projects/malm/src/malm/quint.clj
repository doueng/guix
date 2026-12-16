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

(defn tz
  "A type's Quint name: its Zig name without the import alias (lim.S_Box_3
  is S_Box_3), the same in the module that declares it and in importers."
  [z]
  (qident (last (str/split z #"\."))))

(declare variant)

(defn qty [prog t]
  (cond (= t :bool) "bool"
        (= t :void) "int"
        (c/int-type? t) "int"
        (c/opt? t) (str "{ some: bool, v: " (qty prog (second t)) " }")
        (contains? (:struct-map prog) t) (tz (:z (get (:struct-map prog) t)))
        (contains? (:array-map prog) t) (tz (:z (get (:array-map prog) t)))
        (contains? (:enum-map prog) t) (tz (:z (get (:enum-map prog) t)))
        (contains? (:union-map prog) t) (tz (:z (get (:union-map prog) t)))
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
        (c/opt? t) (str "{ some: false, v: " (qdummy prog (second t)) " }")
        (contains? (:enum-map prog) t)
        (let [en (get (:enum-map prog) t)] (variant (:z en) (first (:variants en))))
        (contains? (:union-map prog) t)
        (let [un (get (:union-map prog) t)
              v (first (:variants un))
              pt (get (:payload un) v)]
          (str (variant (:z un) v) (when pt (str "(" (qdummy prog pt) ")"))))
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

(declare qexpr q)

(def ^:dynamic *env*
  "Mutable locals (let-mut, &mut parameters) -> the Quint name that holds
  their value at this point: each set! binds a fresh name (SSA)."
  {})

(def ^:dynamic *fresh* nil)

(defn fresh [base] (str (qident base) "_q" (swap! *fresh* inc)))

(defn cur [env z] (get env z z))

(defn ref-args? [e] (and (= :call (:op e)) (some #(= :ref (:op %)) (:args e))))

(defn nodes [e] (filter map? (tree-seq coll? seq e)))

(defn mutating?
  "Whether e writes a variable: a set!, or a call that takes one as &mut."
  [e]
  (boolean (some #(or (= :set (:op %)) (ref-args? %)) (nodes e))))

(defn writes
  "The variables e writes, sorted."
  [e]
  (vec (sort (distinct (concat (keep #(when (= :set (:op %)) (:root %)) (nodes e))
                               (for [n (nodes e) :when (ref-args? n), a (:args n) :when (= :ref (:op a))] (:z a)))))))

(defn opt-ty [prog t] (str "{ some: bool, v: " (qty prog (second t)) " }"))

(defn variant [z v] (str (tz z) "_" (qident v)))

(defn qrecord [fields] (str "{ " (str/join ", " (for [[k v] fields] (str k ": " v))) " }"))

(defn qval
  "e's value where nothing in it writes a variable."
  [prog env e]
  (binding [*env* env] (qexpr prog e)))

(defn qmatch
  "A match on an enum or union, each case's body through branch."
  [prog e scrut branch]
  (str "match " scrut " { "
       (str/join " " (for [[tag body] (:cases e)
                             :let [z (get (:binds e) tag)
                                   tz (:z (get (if (= :enum (:kind e)) (:enum-map prog) (:union-map prog)) (:ty (:e e))))]]
                         (str "| " (variant tz tag) (when z (str "(" z ")")) " => " (branch body))))
       " }"))

(defn join
  "A branching e (if, if-some, match) whose branches write variables:
  each branch ends in a record of its value and the written variables'
  values, and the names after it are that record's fields."
  [prog env e k]
  (let [ws (writes e)
        t (fresh "t")
        void? (= :void (:ty e))
        branch (fn [env b] (q prog env b (fn [env v] (qrecord (cons ["v" (if void? "0" v)] (for [w ws] [(qident w) (cur env w)]))))))
        news (into {} (for [w ws] [w (fresh w)]))
        tail (fn [env scrut-or-c]
               (str "{ val " t " = "
                    (case (:op e)
                      :if (str "if (" scrut-or-c ") " (branch env (:a e)) " else " (branch env (:b e)))
                      :if-some (let [o (fresh "o")]
                                 (str "{ val " o " = " scrut-or-c "; if (" o ".some) { val " (:z e) " = " o ".v; " (branch env (:a e)) " } else " (branch env (:b e)) " }"))
                      :match (qmatch prog e scrut-or-c #(branch env %)))
                    "; "
                    (apply str (for [w ws] (str "val " (news w) " = " t "." (qident w) "; ")))
                    (k (merge env news) (str t ".v"))
                    " }"))]
    (q prog env (case (:op e) :if (:c e) (:e e)) tail)))

(defn put-path
  "cur with the place along path set to v."
  [prog env cur path v]
  (if-let [[step & more] (seq path)]
    (if (:idx step)
      (let [i (qval prog env (:idx step))]
        (str "(" cur ").replaceAt(" i ", " (put-path prog env (str "(" cur ")[" i "]") more v) ")"))
      (str "{ ..." cur ", " (:field step) ": " (put-path prog env (str "(" cur ")." (:field step)) more v) " }"))
    v))

(defn q-seq
  "es in order, then k with the env after them and their values."
  [prog env es k]
  (if-let [[e & more] (seq es)]
    (q prog env e (fn [env v] (q-seq prog env more (fn [env vs] (k env (cons v vs))))))
    (k env [])))

(defn q-binds [prog env binds k]
  (if-let [[[z _ init] & more] (seq binds)]
    (q prog env init (fn [env v] (str "{ val " z " = " v "; " (q-binds prog (dissoc env z) more k) " }")))
    (k env)))

(defn q-loop
  "A bounded loop as a fold over a record of its bindings, the variables its
  body writes and whether it is done; the loop's value is res."
  [prog env e k]
  (let [mx (or (:max e) (throw (ex-info "Quint export requires bounded loop {:max N}" {:loop (:id e)})))
        ws (writes (:body e))
        st (fresh "st")
        t (fresh "t")
        rec (fn [env done res bind-vals]
              (qrecord (concat [["done" done] ["res" res]]
                               (map (fn [[z] v] [z v]) (:binds e) bind-vals)
                               (for [w ws] [(qident w) (cur env w)]))))
        tail (fn tail [env b]
               (case (:op b)
                 :recur (q-seq prog env (:args b) (fn [env vs] (rec env "false" (str st ".res") vs)))
                 :if (q prog env (:c b) (fn [env c] (str "(if (" c ") " (tail env (:a b)) " else " (tail env (:b b)) ")")))
                 :let (q-binds prog env (:binds b) #(tail % (:body b)))
                 :let-mut (q-binds prog env (:binds b) #(tail % (:body b)))
                 :do (q-seq prog env (:stmts b) (fn [env _] (tail env (:ret b))))
                 (q prog env b (fn [env v] (rec env "true" v (map (fn [[z]] z) (:binds e)))))))
        inner (into {} (for [w ws] [w (fresh w)]))
        news (into {} (for [w ws] [w (fresh w)]))]
    (q-seq prog env (map #(nth % 2) (:binds e))
           (fn [env inits]
             (str "{ val " t " = range(0, " (inc mx) ").foldl(" (rec env "false" (qdummy prog (:ty e)) inits)
                  ", (" st ", _i) => if (" st ".done) " st " else { "
                  (apply str (for [[z] (:binds e)] (str "val " z " = " st "." z "; ")))
                  (apply str (for [w ws] (str "val " (inner w) " = " st "." (qident w) "; ")))
                  (tail (merge env inner) (:body e))
                  " }); "
                  (apply str (for [w ws] (str "val " (news w) " = " t "." (qident w) "; ")))
                  (k (merge env news) (str t ".res"))
                  " }")))))

(defn q-for
  "(for-range [i lo hi] body) as a fold over range(lo, hi) of the variables
  body writes."
  [prog env e k]
  (let [ws (writes (:body e))
        acc (fresh "acc")
        t (fresh "t")
        inner (into {} (for [w ws] [w (fresh w)]))
        news (into {} (for [w ws] [w (fresh w)]))]
    (q-seq prog env [(:lo e) (:hi e)]
           (fn [env [lo hi]]
             (str "{ val " t " = range(" lo ", m_max(" lo ", " hi ")).foldl("
                  (qrecord (cons ["q_" "0"] (for [w ws] [(qident w) (cur env w)])))
                  ", (" acc ", " (:z e) ") => { "
                  (apply str (for [w ws] (str "val " (inner w) " = " acc "." (qident w) "; ")))
                  (q prog (merge env inner) (:body e)
                     (fn [env _] (qrecord (cons ["q_" "0"] (for [w ws] [(qident w) (cur env w)])))))
                  " }); "
                  (apply str (for [w ws] (str "val " (news w) " = " t "." (qident w) "; ")))
                  (k (merge env news) "0")
                  " }")))))

(defn q
  "e in continuation-passing form: k gets the env after e (which name
  holds each written variable) and e's value, and returns the rest."
  [prog env e k]
  (if-not (or (mutating? e) (= :loop (:op e)))
    (k env (qval prog env e))
    (case (:op e)
      :set (q prog env (:v e)
              (fn [env v]
                (let [nm (fresh (:root e))]
                  (str "{ val " nm " = " (put-path prog env (cur env (:root e)) (:path e) v) "; "
                       (k (assoc env (:root e) nm) v) " }"))))
      (:let :let-mut) (q-binds prog env (:binds e) #(q prog % (:body e) k))
      :do (q-seq prog env (remove #(#{:defer :on-err} (:op %)) (:stmts e)) (fn [env _] (q prog env (:ret e) k)))
      (:if :if-some :match) (join prog env e k)
      :for (q-for prog env e k)
      :loop (q-loop prog env e k)
      :call (if-not (ref-args? e) (q-seq prog env (:args e) (fn [env vs] (k env (qval prog env (assoc e :args (mapv (fn [a v] {:op :qraw :s v :ty (:ty a)}) (:args e) vs))))))
             (q-seq prog env (:args e)
                    (fn [env vs]
                      (let [t (fresh "t")
                            refs (keep-indexed (fn [i a] (when (= :ref (:op a)) [i (:z a)])) (:args e))
                            news (into {} (for [[_ z] refs] [z (fresh z)]))]
                        (str "{ val " t " = " (:fn e) "(" (str/join ", " vs) "); "
                             (apply str (for [[i z] refs] (str "val " (news z) " = " t ".r" i "; ")))
                             (k (merge env news) (str t ".res")) " }")))))
      :block (q prog env (:body e) k)
      ;; operands in order, then the node over their values
      (cond
        (and (= :prim (:op e)) (#{"and" "or"} (:f e)))
        (let [[a b] (:args e)
              lit #(hash-map :op :lit :v % :ty :bool)]
          (q prog env (if (= "and" (:f e)) {:op :if :c a :a b :b (lit false) :ty :bool} {:op :if :c a :a (lit true) :b b :ty :bool}) k))
        (vector? (:args e))
        (q-seq prog env (:args e)
               (fn [env vs] (k env (qval prog env (assoc e :args (mapv (fn [a v] {:op :qraw :s v :ty (:ty a)}) (:args e) vs))))))
        (map? (:e e))
        (q prog env (:e e) (fn [env v] (k env (qval prog env (assoc e :e {:op :qraw :s v :ty (:ty (:e e))})))))
        :else
        (throw (ex-info (str "a write inside " (name (:op e)) " has no Quint export yet") {:op (:op e)}))))))

(defn qexpr [prog e]
  (when (or (c/float-type? (:ty e)) (some #(c/float-type? (:ty %)) (:args e)) (c/float-type? (:ty (:e e))))
    (throw (ex-info "floats have no Quint export" {:op (:op e)})))
  (case (:op e)
    :set (q prog *env* e (fn [_ v] v))
    :loop (q-loop prog *env* e (fn [_ v] v))
    :ref (cur *env* (:z e))
    :qraw (:s e)
    (:uninit :zeroes) (qdummy prog (:ty e))
    (:cref :aget-ref) (qexpr prog (:e e))
    :enum-lit (variant (:z e) (:v e))
    :union-lit (variant (:z e) (:tag e))
    :union-val (str (variant (:z e) (:tag e)) "(" (qexpr prog (:v e)) ")")
    :none (qdummy prog (:ty e))
    :some (str "{ some: true, v: " (qexpr prog (:v e)) " }")
    :or-else (let [o (fresh "o")] (str "{ val " o " = " (qexpr prog (:e e)) "; if (" o ".some) " o ".v else " (qexpr prog (:v e)) " }"))
    :if-some (let [o (fresh "o")]
               (str "{ val " o " = " (qexpr prog (:e e)) "; if (" o ".some) { val " (:z e) " = " o ".v; " (qexpr prog (:a e)) " } else " (qexpr prog (:b e)) " }"))
    :match (qmatch prog e (qexpr prog (:e e)) #(qexpr prog %))
    (:subslice :len :sget :ok :err :try :break)
    (throw (ex-info "error unions, slices and break have no Quint export yet" {:op (:op e)}))
    :lit (if (= :bool (:ty e)) (if (:v e) "true" "false") (str (:v e)))
    :local (cur *env* (:z e))
    (:let :let-mut) (str "{ " (str/join " " (for [[z _ init] (:binds e)] (str "val " z " = " (qexpr prog init) ";")))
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
                (if (c/signed? t)
                  ;; back into the signed range, as Malm's wrapping ops land
                  (str "{ val _u = ((((" a " " op " " b ") % " m ") + " m ") % " m "); if (_u >= " (quot m 2) ") _u - " m " else _u }")
                  (str "((((" a " " op " " b ") % " m ") + " m ") % " m ")")))
              "quot" (str "m_quot(" a ", " b ")")
              "rem" (str "m_rem(" a ", " b ")")
              "min" (str "m_min(" a ", " b ")")
              "max" (str "m_max(" a ", " b ")")
              "bit-and" (str "m_band(" (min 16 (c/int-bits t)) ", " a ", " b ")")
              "bit-or" (str "m_bor(" (min 16 (c/int-bits t)) ", " a ", " b ")")
              "bit-xor" (str "m_bxor(" (min 16 (c/int-bits t)) ", " a ", " b ")")
              "shl" (str "m_shl(" (min 16 (c/int-bits t)) ", " a ", " b ")")
              "shr" (str "m_shr(" a ", " b ")")))))

(defn qfn
  "A pure def for f. A function with &mut parameters returns a record: res
  is its value and r<i> parameter i's value at the end."
  [prog f]
  (let [refs (sort (:refs f))
        ret (if (seq refs)
              (qrecord (cons ["res" (qty prog (:ret f))] (for [i refs] [(str "r" i) (qty prog (second (nth (:params f) i)))])))
              (qty prog (:ret f)))
        body (q prog {} (:body f)
                (fn [env v]
                  (if (seq refs)
                    (qrecord (cons ["res" (if (= :void (:ret f)) "0" v)] (for [i refs] [(str "r" i) (cur env (first (nth (:params f) i)))])))
                    v)))]
    (if (empty? (:params f))
      (str "  pure val " (:z f) ": " ret " = " body "\n")
      (str "  pure def " (:z f) "(" (str/join ", " (for [[z t _] (:params f)] (str z ": " (qty prog t)))) "): " ret " = " body "\n"))))

(defn default-domain [t]
  (cond (= t :bool) [true false]
        (c/signed? t) [-1 0 1 2]
        :else [0 1 2 3]))

(defn qlit [v]
  (if (boolean? v) (if v "true" "false") (str v)))

(defn distinct-types
  "Each type of a type map once: an imported type is there under the
  importer's key and under the module's own."
  [m]
  (vals (into (sorted-map) (for [d (vals m) :when (:z d)] [(tz (:z d)) d]))))

(defn quint-decls
  "The Quint declarations of prog's types and of fns."
  [prog fns]
  (str
           (apply str
                  (for [en (distinct-types (:enum-map prog))]
                    (str "  type " (tz (:z en)) " = " (str/join " | " (map #(variant (:z en) %) (:variants en))) "\n")))
           (apply str
                  (for [un (distinct-types (:union-map prog))]
                    (str "  type " (tz (:z un)) " = "
                         (str/join " | " (for [v (:variants un) :let [pt (get (:payload un) v)]]
                                           (str (variant (:z un) v) (when pt (str "(" (qty prog pt) ")")))))
                         "\n")))
           (apply str
                  (for [sd (distinct-types (:struct-map prog))]
                    (str "  type " (tz (:z sd)) " = { "
                         (str/join ", " (for [[_ fz fty] (:fields sd)] (str fz ": " (qty prog fty))))
                         " }\n")))
           (apply str
                  (for [ai (distinct-types (:array-map prog))]
                    (str "  type " (tz (:z ai)) " = List[" (qty prog (:elem ai)) "]\n")))
           (apply str (map #(qfn prog %) fns))))

(defn emit-quint-fns
  "A Quint module of the program's types and functions, no machine: what
  the exporter's differential test evaluates against the interpreter."
  [checked mod-name]
  (binding [*fresh* (atom 0)]
    (let [prog (interp/prepare checked)]
      (str "module " mod-name " {\n" quint-helpers
           (quint-decls prog (concat (:imported-fns prog) (:fns prog)))
           "}\n"))))

(defn emit-quint
  "Emits a complete, typecheckable Quint (.qnt) module for a checked program's defmachine."
  ([checked] (emit-quint checked (first (:machines checked))))
  ([checked machine]
   (assert machine "program has no defmachine")
   (binding [*fresh* (atom 0)]
    (let [prog (interp/prepare checked)
          by-name (into {} (map (juxt :name identity) (:fns prog)))
          mod-name (qident (:name machine))
          st-ty (qty prog (:state machine))
          init-z (:z (by-name (:init machine)))
          inv-zs (mapv #(:z (by-name %)) (:invariants machine))
          ;; Emit all non-main functions used by the machine (in source order)
          fns (concat (:imported-fns prog) (remove #(= "main" (:name %)) (:fns prog)))]
      (str "// Generated by Malm (Tier 3 Quint exporter) from defmachine " (:name machine) "\n"
           "module " mod-name " {\n"
           quint-helpers
           (quint-decls prog fns)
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
           "}\n")))))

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
