;; Tier 3 formal verification: exports Malm defmachine specifications (and
;; their state structs, arrays, invariants, and actions) directly into valid
;; Quint (.qnt) modules — plus a stateful PBT trace runner and Z3 1-step
;; inductive invariant prover. One source of truth: native code, PBT, SMT,
;; and Quint share the exact same AST with zero model drift.
(ns malm.quint
  (:require [babashka.fs :as fs]
            [clojure.java.shell :as sh]
            [clojure.string :as str]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [malm.check :as c]
            [malm.interp :as interp]
            [malm.pbt :as pbt]
            [malm.smt :as smt]))

(defn unsupported
  "The error for a form Quint export does not lower (a bare case would
  throw No matching clause), which run-quint reports as its :export stage."
  [op detail]
  (ex-info (str (if (keyword? op) (name op) op) " has no Quint export" (when (seq detail) (str " (" detail ")")))
           {:malm/unsupported :quint :op op}))

(def ^:dynamic *abstract-floats*
  "When true, f32/f64 values are lowered as Q16.16 fixed-point integers (scale 65536)."
  false)

(def ^:dynamic *fn-ctx*
  "Current function context during qfn: {:ret-ty t :refs [...] :params [...] :on-err fn}."
  nil)

(def ^:dynamic *qblocks*
  "Active block continuations {label (fn [env v] ...)} for :break lowering."
  {})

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
        (and *abstract-floats* (c/float-type? t)) "int"
        (c/opt? t) (str "{ some: bool, v: " (qty prog (second t)) " }")
        (c/err-union? t) (str "{ ok: bool, v: " (qty prog (second t)) ", err: " (qty prog (nth t 2)) " }")
        (c/slice? t) (str "List[" (qty prog (second t)) "]")
        (contains? (:struct-map prog) t) (tz (:z (get (:struct-map prog) t)))
        (contains? (:array-map prog) t) (tz (:z (get (:array-map prog) t)))
        (contains? (:enum-map prog) t) (tz (:z (get (:enum-map prog) t)))
        (contains? (:union-map prog) t) (tz (:z (get (:union-map prog) t)))
        :else (qident (name t))))

(defn qdummy [prog t]
  (cond (= t :bool) "false"
        (= t :void) "0"
        (c/int-type? t) "0"
        (and *abstract-floats* (c/float-type? t)) "0"
        (c/slice? t) "[]"
        (c/err-union? t) (str "{ ok: true, v: " (qdummy prog (second t)) ", err: " (qdummy prog (nth t 2)) " }")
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
  pure def m_abs(a: int): int = if (a < 0) -a else a
  pure def m_quot(a: int, b: int): int =
    if (a < 0 and b < 0) (-a) / (-b)
    else if (a < 0) -((-a) / b)
    else if (b < 0) -(a / (-b))
    else a / b
  pure def m_rem(a: int, b: int): int = a - m_quot(a, b) * b
  pure def m_q16_floor(x: int): int = if (x >= 0 or x % 65536 == 0) (x / 65536) * 65536 else ((x / 65536) - 1) * 65536
  pure def m_q16_ceil(x: int): int = if (x <= 0 or x % 65536 == 0) (x / 65536) * 65536 else ((x / 65536) + 1) * 65536
  pure def m_q16_round(x: int): int = if (x >= 0) ((x + 32768) / 65536) * 65536 else -(((-x + 32768) / 65536) * 65536)
  pure def m_to_u(bits: int, x: int): int = ((x % (2 ^ bits)) + (2 ^ bits)) % (2 ^ bits)
  pure def m_to_s(bits: int, u: int): int = if (u >= (2 ^ (bits - 1))) u - (2 ^ bits) else u
  pure def m_bit(x: int, i: int): int = (x / (2 ^ i)) % 2
  pure def m_band(bits: int, a: int, b: int): int = {
    val ua = m_to_u(bits, a);
    val ub = m_to_u(bits, b);
    range(0, bits).foldl(0, (acc, i) => if (m_bit(ua, i) == 1 and m_bit(ub, i) == 1) acc + (2 ^ i) else acc)
  }
  pure def m_bor(bits: int, a: int, b: int): int = {
    val ua = m_to_u(bits, a);
    val ub = m_to_u(bits, b);
    range(0, bits).foldl(0, (acc, i) => if (m_bit(ua, i) == 1 or m_bit(ub, i) == 1) acc + (2 ^ i) else acc)
  }
  pure def m_bxor(bits: int, a: int, b: int): int = {
    val ua = m_to_u(bits, a);
    val ub = m_to_u(bits, b);
    range(0, bits).foldl(0, (acc, i) => if (m_bit(ua, i) != m_bit(ub, i)) acc + (2 ^ i) else acc)
  }
  pure def m_shl(bits: int, a: int, b: int): int = (m_to_u(bits, a) * (2 ^ b)) % (2 ^ bits)
  pure def m_shr(a: int, b: int): int = a / (2 ^ b)
  pure def m_shr_u(bits: int, a: int, b: int): int = m_to_u(bits, a) / (2 ^ b)
  pure def m_shr_s(a: int, b: int): int = if (a < 0) -((-a + (2 ^ b) - 1) / (2 ^ b)) else a / (2 ^ b)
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

(defn has-control?
  "Whether e contains a :try or :break that can leave its normal continuation."
  [e]
  (boolean (some #(#{:try :break} (:op %)) (nodes e))))

(defn outer-break-labels
  "Break labels targeted inside e that are NOT defined by a :block inside e."
  [e]
  (let [ns (nodes e)
        defined (set (keep #(when (= :block (:op %)) (:label %)) ns))
        targeted (set (keep #(when (= :break (:op %)) (:label %)) ns))]
    (vec (remove defined targeted))))

(defn local-binds [e]
  (set (concat (for [n (nodes e) :when (#{:let :let-mut :loop} (:op n)), [z] (:binds n)] z)
               (keep #(when (#{:for :if-some} (:op %)) (:z %)) (nodes e)))))

(defn writes
  "The outer variables e writes (excluding bindings introduced inside e), sorted."
  [e]
  (let [bound (local-binds e)]
    (vec (sort (distinct (remove bound
                                 (concat (keep #(when (= :set (:op %)) (:root %)) (nodes e))
                                         (for [n (nodes e) :when (ref-args? n), a (:args n) :when (= :ref (:op a))] (:z a)))))))))

(defn opt-ty [prog t] (str "{ some: bool, v: " (qty prog (second t)) " }"))

(defn variant [z v] (str (tz z) "_" (qident v)))

(defn qrecord [fields] (str "{ " (str/join ", " (for [[k v] fields] (str k ": " v))) " }"))

(defn qval
  "e's value where nothing in it writes a variable."
  [prog env e]
  (binding [*env* env] (qexpr prog e)))

(defn qmatch
  "A match on an enum, union, or error union, each case's body through branch."
  [prog e scrut branch]
  (if (= :err-union (:kind e))
    (let [cs (into {} (:cases e))
          ok-b (cs "ok")
          err-b (cs "err")
          ok-z (get (:binds e) "ok")
          err-z (get (:binds e) "err")
          eu (fresh "eu")]
      (str "{ val " eu " = " scrut "; if (" eu ".ok) { "
           (when ok-z (str "val " ok-z " = " eu ".v; "))
           (branch ok-b)
           " } else { "
           (when err-z (str "val " err-z " = " eu ".err; "))
           (branch err-b)
           " } }"))
    (str "match " scrut " { "
         (str/join " " (for [[tag body] (:cases e)
                               :let [z (get (:binds e) tag)
                                     tz (:z (get (if (= :enum (:kind e)) (:enum-map prog) (:union-map prog)) (:ty (:e e))))]]
                           (str "| " (variant tz tag) (when z (str "(" z ")")) " => " (branch body))))
         " }")))

(defn join
  "A branching e (if, if-some, match) whose branches write variables:
  each branch ends in a record of its value and the written variables'
  values, and the names after it are that record's fields. When a branch
  contains :try or :break, pass k directly into each branch instead so
  early exits match the surrounding return type."
  [prog env e k]
  (if (has-control? e)
    (case (:op e)
      :if (q prog env (:c e)
             (fn [env c]
               (str "(if (" c ") " (q prog env (:a e) k) " else " (q prog env (:b e) k) ")")))
      :if-some (q prog env (:e e)
                  (fn [env ov]
                    (let [o (fresh "o")]
                      (str "{ val " o " = " ov "; if (" o ".some) { val " (:z e) " = " o ".v; "
                           (q prog env (:a e) k) " } else " (q prog env (:b e) k) " }"))))
      :match (q prog env (:e e)
                (fn [env sv] (qmatch prog e sv #(q prog env % k)))))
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
      (q prog env (case (:op e) :if (:c e) (:e e)) tail))))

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

(defn fn-early-return
  "Returns v from the enclosing qfn, wrapping &mut post-values when needed."
  [env v]
  (let [{:keys [ret-ty refs params]} *fn-ctx*]
    (if (seq refs)
      (qrecord (cons ["res" (if (= :void ret-ty) "0" v)]
                     (for [i refs] [(str "r" i) (cur env (first (nth params i)))])))
      (if (= :void ret-ty) "0" v))))

(defn infer-loop-max
  "Static upper bound for a loop: explicit :max, or inferred from :bound (- N i) / (- (len arr) i)."
  [prog e]
  (or (:max e)
      (when-let [bd (:bound e)]
        (when (and (= :prim (:op bd)) (= "-" (:f bd)))
          (let [lhs (first (:args bd))]
            (cond (= :lit (:op lhs)) (:v lhs)
                  (and (= :len (:op lhs)) (contains? (:array-map prog) (:ty (:e lhs))))
                  (:len (get (:array-map prog) (:ty (:e lhs))))))))))

(defn q-loop
  "A bounded loop as a fold over a record of its bindings, the variables its
  body writes and whether it is done; supports break to an enclosing block
  and try! early error return."
  [prog env e k]
  (let [mx (or (infer-loop-max prog e)
               (throw (ex-info "Quint export requires bounded loop {:max N}" {:malm/unsupported :quint :loop (:id e)})))
        ws (writes (:body e))
        obrks (outer-break-labels (:body e))
        _ (when (> (count obrks) 1)
            (throw (unsupported :break "multiple outer block breaks inside loop")))
        obrk (first obrks)
        brk-info (when obrk (get *qblocks* obrk))
        has-try? (boolean (some #(= :try (:op %)) (nodes (:body e))))
        err-ty (when (and has-try? (c/err-union? (:ret-ty *fn-ctx*))) (nth (:ret-ty *fn-ctx*) 2))
        st (fresh "st")
        t (fresh "t")
        rec (fn [env done res bind-vals & [{:keys [brk bval failed ferr]}]]
              (qrecord (concat [["done" done] ["res" res]]
                               (when brk-info [["brk" (or brk "false")] ["bval" (or bval (qdummy prog (:ty brk-info)))]])
                               (when err-ty [["failed" (or failed "false")] ["ferr" (or ferr (qdummy prog err-ty))]])
                               (map (fn [[z] v] [z v]) (:binds e) bind-vals)
                               (for [w ws] [(qident w) (cur env w)]))))
        cur-binds (map (fn [[z]] z) (:binds e))
        inner-blocks (cond-> *qblocks*
                       brk-info (assoc obrk {:ty (:ty brk-info)
                                             :k (fn [env bv] (rec env "true" (str st ".res") cur-binds {:brk "true" :bval bv}))}))
        inner-ctx (cond-> *fn-ctx*
                    err-ty (assoc :on-err (fn [env ev] (rec env "true" (str st ".res") cur-binds {:failed "true" :ferr ev}))))
        tail (fn tail [env b]
               (case (:op b)
                 :recur (q-seq prog env (:args b) (fn [env vs] (rec env "false" (str st ".res") vs)))
                 :if (q prog env (:c b) (fn [env c] (str "(if (" c ") " (tail env (:a b)) " else " (tail env (:b b)) ")")))
                 :let (q-binds prog env (:binds b) #(tail % (:body b)))
                 :let-mut (q-binds prog env (:binds b) #(tail % (:body b)))
                 :do (q-seq prog env (:stmts b) (fn [env _] (tail env (:ret b))))
                 :break (q prog env (:v b)
                           (fn [env bv]
                             (let [bi (get *qblocks* (:label b))]
                               (when-not bi (throw (unsupported :break (str "unknown block label " (:label b)))))
                               ((:k bi) env bv))))
                 (q prog env b (fn [env v] (rec env "true" (if (= :void (:ty e)) "0" v) cur-binds)))))
        inner (into {} (for [w ws] [w (fresh w)]))
        news (into {} (for [w ws] [w (fresh w)]))]
    (q-seq prog env (map #(nth % 2) (:binds e))
           (fn [env inits]
             (let [env' (merge env news)
                   after-norm (k env' (str t ".res"))
                   after-brk (if brk-info
                               (str "(if (" t ".brk) " ((:k brk-info) env' (str t ".bval")) " else " after-norm ")")
                               after-norm)
                   after-all (if err-ty
                               (str "(if (" t ".failed) "
                                    ((:on-err *fn-ctx*) env' (str t ".ferr"))
                                    " else " after-brk ")")
                               after-brk)]
               (str "{ val " t " = range(0, " (inc mx) ").foldl(" (rec env "false" (qdummy prog (:ty e)) inits)
                    ", (" st ", _i) => if (" st ".done) " st " else { "
                    (apply str (for [[z] (:binds e)] (str "val " z " = " st "." z "; ")))
                    (apply str (for [w ws] (str "val " (inner w) " = " st "." (qident w) "; ")))
                    (binding [*qblocks* inner-blocks *fn-ctx* inner-ctx]
                      (tail (merge env inner) (:body e)))
                    " }); "
                    (apply str (for [w ws] (str "val " (news w) " = " t "." (qident w) "; ")))
                    after-all
                    " }"))))))

(defn q-for
  "(for-range [i lo hi] body) as a fold over range(lo, hi) of the variables
  body writes; supports break to an enclosing block and try! early return."
  [prog env e k]
  (let [ws (writes (:body e))
        obrk (first (outer-break-labels (:body e)))
        brk-info (when obrk (get *qblocks* obrk))
        has-try? (boolean (some #(= :try (:op %)) (nodes (:body e))))
        err-ty (when (and has-try? (c/err-union? (:ret-ty *fn-ctx*))) (nth (:ret-ty *fn-ctx*) 2))
        acc (fresh "acc")
        t (fresh "t")
        inner (into {} (for [w ws] [w (fresh w)]))
        news (into {} (for [w ws] [w (fresh w)]))
        rec (fn [env & [{:keys [brk bval failed ferr]}]]
              (qrecord (concat [["q_" "0"]]
                               (when brk-info [["brk" (or brk "false")] ["bval" (or bval (qdummy prog (:ty brk-info)))]])
                               (when err-ty [["failed" (or failed "false")] ["ferr" (or ferr (qdummy prog err-ty))]])
                               (for [w ws] [(qident w) (cur env w)]))))
        inner-blocks (cond-> *qblocks*
                       brk-info (assoc obrk {:ty (:ty brk-info)
                                             :k (fn [env bv] (rec env {:brk "true" :bval bv}))}))
        inner-ctx (cond-> *fn-ctx*
                    err-ty (assoc :on-err (fn [env ev] (rec env {:failed "true" :ferr ev}))))
        stop-cond (cond (and brk-info err-ty) (str "(" acc ".brk or " acc ".failed)")
                        brk-info (str acc ".brk")
                        err-ty (str acc ".failed"))]
    (q-seq prog env [(:lo e) (:hi e)]
           (fn [env [lo hi]]
             (let [env' (merge env news)
                   after-norm (k env' "0")
                   after-brk (if brk-info
                               (str "(if (" t ".brk) " ((:k brk-info) env' (str t ".bval")) " else " after-norm ")")
                               after-norm)
                   after-all (if err-ty
                               (str "(if (" t ".failed) "
                                    ((:on-err *fn-ctx*) env' (str t ".ferr"))
                                    " else " after-brk ")")
                               after-brk)]
               (str "{ val " t " = range(" lo ", m_max(" lo ", " hi ")).foldl("
                    (rec env)
                    ", (" acc ", " (:z e) ") => "
                    (when stop-cond (str "if (" stop-cond ") " acc " else "))
                    "{ "
                    (apply str (for [w ws] (str "val " (inner w) " = " acc "." (qident w) "; ")))
                    (binding [*qblocks* inner-blocks *fn-ctx* inner-ctx]
                      (q prog (merge env inner) (:body e) (fn [env _] (rec env))))
                    " }); "
                    (apply str (for [w ws] (str "val " (news w) " = " t "." (qident w) "; ")))
                    after-all
                    " }"))))))

(defn q
  "e in continuation-passing form: k gets the env after e (which name
  holds each written variable) and e's value, and returns the rest."
  [prog env e k]
  (if-not (or (mutating? e) (#{:loop :for} (:op e)) (has-control? e) (= :block (:op e)))
    (k env (qval prog env e))
    (case (:op e)
      :set (q prog env (:v e)
              (fn [env v]
                (let [nm (fresh (:root e))]
                  (str "{ val " nm " = " (put-path prog env (cur env (:root e)) (:path e) v) "; "
                       (k (assoc env (:root e) nm) v) " }"))))
      (:let :let-mut) (q-binds prog env (:binds e) #(q prog % (:body e) k))
      :do (q-seq prog env (remove #(#{:defer :on-err :prove :consume} (:op %)) (:stmts e)) (fn [env _] (q prog env (:ret e) k)))
      (:if :if-some :match) (join prog env e k)
      :for (q-for prog env e k)
      :loop (q-loop prog env e k)
      :block (binding [*qblocks* (assoc *qblocks* (:label e) {:ty (:ty e) :k k})]
               (q prog env (:body e) k))
      :break (q prog env (:v e)
                (fn [env v]
                  (let [bi (get *qblocks* (:label e))]
                    (when-not bi (throw (unsupported :break (str "unknown block label " (:label e)))))
                    ((:k bi) env v))))
      :try (q prog env (:e e)
              (fn [env ev]
                (let [tr (fresh "tr")]
                  (str "{ val " tr " = " ev "; if (not(" tr ".ok)) "
                       ((:on-err *fn-ctx*) env (str tr ".err"))
                       " else " (k env (str tr ".v")) " }"))))
      :call (if-not (ref-args? e)
              (q-seq prog env (:args e)
                     (fn [env vs] (k env (qval prog env (assoc e :args (mapv (fn [a v] {:op :qraw :s v :ty (:ty a)}) (:args e) vs))))))
              (q-seq prog env (:args e)
                     (fn [env vs]
                       (let [t (fresh "t")
                             refs (keep-indexed (fn [i a] (when (= :ref (:op a)) [i (:z a)])) (:args e))
                             news (into {} (for [[_ z] refs] [z (fresh z)]))]
                         (str "{ val " t " = " (:fn e) "(" (str/join ", " vs) "); "
                              (apply str (for [[i z] refs] (str "val " (news z) " = " t ".r" i "; ")))
                              (k (merge env news) (str t ".res")) " }")))))
      :or-else (q prog env (:e e)
                  (fn [env ov]
                    (let [o (fresh "o")]
                      (str "{ val " o " = " ov "; if (" o ".some) " (k env (str o ".v")) " else " (q prog env (:v e) k) " }"))))
      (:some :union-val :err) (q prog env (:v e)
                                 (fn [env v] (k env (qval prog env (assoc e :v {:op :qraw :s v :ty (:ty (:v e))})))))
      :ok (if (:v e)
            (q prog env (:v e) (fn [env v] (k env (qval prog env (assoc e :v {:op :qraw :s v :ty (:ty (:v e))})))))
            (k env (qval prog env e)))
      :with (q-seq prog env [(:e e) (:v e)]
                   (fn [env [ev vv]]
                     (k env (qval prog env (assoc e :e {:op :qraw :s ev :ty (:ty (:e e))}
                                                    :v {:op :qraw :s vv :ty (:ty (:v e))})))))
      (:aget :sget) (q-seq prog env [(:arr e) (:idx e)]
                           (fn [env [av iv]]
                             (k env (qval prog env (assoc e :arr {:op :qraw :s av :ty (:ty (:arr e))}
                                                            :idx {:op :qraw :s iv :ty (:ty (:idx e))})))))
      :aset (q-seq prog env [(:arr e) (:idx e) (:v e)]
                   (fn [env [av iv vv]]
                     (k env (qval prog env (assoc e :arr {:op :qraw :s av :ty (:ty (:arr e))}
                                                    :idx {:op :qraw :s iv :ty (:ty (:idx e))}
                                                    :v {:op :qraw :s vv :ty (:ty (:v e))})))))
      :subslice (q-seq prog env [(:s e) (:lo e) (:hi e)]
                       (fn [env [sv lv hv]]
                         (k env (qval prog env (assoc e :s {:op :qraw :s sv :ty (:ty (:s e))}
                                                        :lo {:op :qraw :s lv :ty (:ty (:lo e))}
                                                        :hi {:op :qraw :s hv :ty (:ty (:hi e))})))))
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
        (throw (ex-info (str "a write inside " (name (:op e)) " has no Quint export yet") {:malm/unsupported :quint :op (:op e)}))))))

(defn- q-bitop [helper t a b]
  (let [bits (c/int-bits t)
        raw (str helper "(" bits ", " a ", " b ")")]
    (if (c/signed? t) (str "m_to_s(" bits ", " raw ")") raw)))

(defn qexpr [prog e]
  (when (and (not *abstract-floats*)
             (or (c/float-type? (:ty e)) (some #(c/float-type? (:ty %)) (:args e)) (c/float-type? (:ty (:e e)))))
    (throw (ex-info "floats have no Quint export (set :abstract-floats true for Q16.16)" {:malm/unsupported :quint :op (:op e)})))
  (case (:op e)
    :set (q prog *env* e (fn [_ v] v))
    :loop (q-loop prog *env* e (fn [_ v] v))
    :for (q-for prog *env* e (fn [_ v] v))
    :ref (cur *env* (:z e))
    (:prove :consume) "0"
    :qraw (:s e)
    (:uninit :zeroes) (qdummy prog (:ty e))
    (:cref :aget-ref) (qexpr prog (:e e))
    :enum-lit (variant (:z e) (:v e))
    :union-lit (variant (:z e) (:tag e))
    :union-val (str (variant (:z e) (:tag e)) "(" (qexpr prog (:v e)) ")")
    :ok (str "{ ok: true, v: " (if (:v e) (qexpr prog (:v e)) "0") ", err: " (qdummy prog (nth (:ty e) 2)) " }")
    :err (str "{ ok: false, v: " (qdummy prog (second (:ty e))) ", err: " (qexpr prog (:v e)) " }")
    :none (qdummy prog (:ty e))
    :some (str "{ some: true, v: " (qexpr prog (:v e)) " }")
    :or-else (let [o (fresh "o")] (str "{ val " o " = " (qexpr prog (:e e)) "; if (" o ".some) " o ".v else " (qexpr prog (:v e)) " }"))
    :if-some (let [o (fresh "o")]
               (str "{ val " o " = " (qexpr prog (:e e)) "; if (" o ".some) { val " (:z e) " = " o ".v; " (qexpr prog (:a e)) " } else " (qexpr prog (:b e)) " }"))
    :match (qmatch prog e (qexpr prog (:e e)) #(qexpr prog %))
    :len (str "(" (qexpr prog (:e e)) ").length()")
    :sget (str "(" (qexpr prog (:arr e)) ")[" (qexpr prog (:idx e)) "]")
    :subslice (str "(" (qexpr prog (:s e)) ").slice(" (qexpr prog (:lo e)) ", " (qexpr prog (:hi e)) ")")
    :arr-lit (str "[" (str/join ", " (map #(qexpr prog %) (:args e))) "]")
    (:try :break) (throw (unsupported (:op e) "outside a block's continuation"))
    :lit (cond (= :bool (:ty e)) (if (:v e) "true" "false")
               (c/float-type? (:ty e)) (str (Math/round (* (double (:v e)) 65536.0)))
               :else (str (:v e)))
    :local (cur *env* (:z e))
    (:let :let-mut) (str "{ " (str/join " " (for [[z _ init] (:binds e)] (str "val " z " = " (qexpr prog init) ";")))
                     " " (qexpr prog (:body e)) " }")
    :do (qexpr prog (:ret e))
    :if (str "(if (" (qexpr prog (:c e)) ") " (qexpr prog (:a e)) " else " (qexpr prog (:b e)) ")")
    :block (qexpr prog (:body e))
    :as (let [to (:ty e) from (:ty (:e e)) sub (qexpr prog (:e e))]
          (cond (and (c/float-type? to) (c/int-type? from)) (str "((" sub ") * 65536)")
                (and (c/int-type? to) (c/float-type? from)) (str "m_quot(" sub ", 65536)")
                :else sub))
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
              "abs" (str "m_abs(" a ")")
              "floor" (str "m_q16_floor(" a ")")
              "ceil" (str "m_q16_ceil(" a ")")
              "round" (str "m_q16_round(" a ")")
              ("<" "<=" ">" ">=" "+" "-") (str "(" a " " f " " b ")")
              "*" (if (c/float-type? t)
                    (str "m_quot((" a ") * (" b "), 65536)")
                    (str "(" a " * " b ")"))
              "/" (str "m_quot((" a ") * 65536, " b ")")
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
              "bit-and" (q-bitop "m_band" t a b)
              "bit-or" (q-bitop "m_bor" t a b)
              "bit-xor" (q-bitop "m_bxor" t a b)
              "shl" (q-bitop "m_shl" t a b)
              "shr" (if (c/signed? t)
                      (str "m_shr_s(" a ", " b ")")
                      (str "m_shr_u(" (c/int-bits t) ", " a ", " b ")"))
              (throw (unsupported f ""))))
    (throw (unsupported (:op e) ""))))

(defn qfn
  "A pure def for f. A function with &mut parameters returns a record: res
  is its value and r<i> parameter i's value at the end."
  [prog f]
  (let [refs (vec (sort (:refs f)))
        ret-ty (:ret f)
        ret (if (seq refs)
              (qrecord (cons ["res" (qty prog ret-ty)] (for [i refs] [(str "r" i) (qty prog (second (nth (:params f) i)))])))
              (qty prog ret-ty))
        fctx {:ret-ty ret-ty
              :refs refs
              :params (:params f)
              :on-err (fn [env err-v]
                        (fn-early-return env (str "{ ok: false, v: " (qdummy prog (second ret-ty)) ", err: " err-v " }")))}
        body (binding [*fn-ctx* fctx *qblocks* {}]
               (q prog {} (:body f) (fn [env v] (fn-early-return env v))))]
    (if (empty? (:params f))
      (str "  pure val " (:z f) ": " ret " = " body "\n")
      (str "  pure def " (:z f) "(" (str/join ", " (for [[z t _] (:params f)] (str z ": " (qty prog t)))) "): " ret " = " body "\n"))))

(defn default-domain [prog t]
  (cond (= t :bool) [true false]
        (contains? (:enum-map prog) t) (:variants (get (:enum-map prog) t))
        (c/signed? t) [-1 0 1 2]
        :else [0 1 2 3]))

(defn qlit [prog t v]
  (cond (contains? (:enum-map prog) t) (variant (:z (get (:enum-map prog) t)) v)
        (boolean? v) (if v "true" "false")
        :else (str v)))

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
  ([checked mod-name] (emit-quint-fns checked mod-name {}))
  ([checked mod-name {:keys [abstract-floats]}]
   (binding [*fresh* (atom 0) *abstract-floats* (boolean abstract-floats)]
     (let [prog (interp/prepare checked)]
       (str "module " mod-name " {\n" quint-helpers
            (quint-decls prog (concat (:imported-fns prog) (:fns prog)))
            "}\n")))))

(defn reachable-fns
  "Transitive call closure of root-zs over fns, preserving source order."
  [fns root-zs]
  (let [by-z (into {} (map (juxt :z identity) fns))
        callees (fn [f] (keep #(when (= :call (:op %)) (:fn %)) (nodes (:body f))))]
    (loop [todo (vec root-zs) seen (set root-zs)]
      (if-let [z (first todo)]
        (let [f (get by-z z)
              nexts (when f (remove seen (callees f)))]
          (recur (into (subvec todo 1) nexts) (into seen nexts)))
        (filterv #(contains? seen (:z %)) fns)))))

(defn emit-quint
  "Emits a complete, typecheckable Quint (.qnt) module for a checked program's defmachine.
  Supports both value-returning (State -> State) and in-place (&mut State -> Ret) actions."
  ([checked] (emit-quint checked (first (:machines checked))))
  ([checked machine]
   (assert machine "program has no defmachine")
   (binding [*fresh* (atom 0) *abstract-floats* (boolean (:abstract-floats machine))]
     (let [prog (interp/prepare checked)
           by-name (into {} (map (juxt :name identity) (:fns prog)))
           mod-name (qident (:name machine))
           st-ty (qty prog (:state machine))
           init-z (:z (by-name (:init machine)))
           inv-zs (mapv #(:z (by-name %)) (:invariants machine))
           act-zs (mapv #(:z (by-name (:fn %))) (:actions machine))
           all-fns (concat (:imported-fns prog) (remove #(= "main" (:name %)) (:fns prog)))
           fns (reachable-fns all-fns (concat [init-z] inv-zs act-zs))]
       (str "// Generated by Malm (Tier 3 Quint exporter) from defmachine " (:name machine) "\n"
            "module " mod-name " {\n"
            quint-helpers
            (quint-decls prog fns)
            "  var state: " st-ty "\n"
            "  action init = { state' = " init-z " }\n"
            (apply str
                   (for [{:keys [action param-tys mut?] act-fn :fn} (:actions machine)
                         :let [afn (by-name act-fn)
                               fz (:z afn)
                               doms (get (:domains machine) action)
                               aname (str "act_" (qident action))
                               r-sfx (if mut? ".r0" "")
                               arg-vars (map-indexed (fn [i t]
                                                       (let [vals (or (when doms (nth doms i nil)) (default-domain prog t))]
                                                         [(str "a" i) (str "Set(" (str/join ", " (map #(qlit prog t %) vals)) ")")]))
                                                     param-tys)
                               req-env (into {(first (first (:params afn))) "state"}
                                             (map-indexed (fn [i [z _ _]] [z (str "a" i)]) (rest (:params afn))))
                               reqs (mapv #(qval prog req-env %) (:requires afn))
                               call-expr (if (empty? param-tys)
                                           (str fz "(state)" r-sfx)
                                           (str fz "(state, " (str/join ", " (map first arg-vars)) ")" r-sfx))]]
                     (if (and (empty? param-tys) (empty? reqs))
                       (str "  action " aname " = { state' = " call-expr " }\n")
                       (str "  action " aname " = {\n"
                            (apply str (for [[av dset] arg-vars] (str "    nondet " av " = oneOf(" dset ")\n")))
                            (if (seq reqs)
                              (str "    all {\n"
                                   (apply str (for [rq reqs] (str "      " rq ",\n")))
                                   "      state' = " call-expr ",\n"
                                   "    }\n")
                              (str "    state' = " call-expr "\n"))
                            "  }\n"))))
            "  action step = any {\n"
            (apply str (for [{:keys [action]} (:actions machine)] (str "    act_" (qident action) ",\n")))
            "  }\n"
            "  val inv = " (str/join " and " (map #(str % "(state)") inv-zs)) "\n"
            "  run invPreservedTest = init.then(step).expect(inv)\n"
            "}\n")))))

(defn run-quint
  "Writes the .qnt into a fresh temp directory and runs `quint typecheck`
  and `quint run --invariant=inv` there. The directory is per call because
  Workers run malm quint at once and one fixed path let them read each
  other's spec; it stays so :qnt can be read after a failure."
  ([checked] (run-quint checked {:samples 1000 :steps 20}))
  ([checked {:keys [samples steps machine] :or {samples 1000 steps 20}}]
   (let [m (or machine (first (:machines checked)))
         src (try (emit-quint checked m)
                  (catch clojure.lang.ExceptionInfo x
                    (if (:malm/unsupported (ex-data x)) x (throw x))))]
     (if (instance? Throwable src)
       {:ok? false :stage :export :machine (:name m) :err (ex-message src) :out "" :op (:op (ex-data src))}
       (let [dir (str (fs/create-temp-dir {:prefix "malm-quint-"}))
             tmp (str dir "/" (qident (:name m)) ".qnt")
             _ (spit tmp src)
             tc-res (sh/sh "quint" "typecheck" tmp :dir dir)]
         (if-not (zero? (:exit tc-res))
           {:ok? false :stage :typecheck :err (:err tc-res) :out (:out tc-res) :qnt tmp}
           (let [run-res (sh/sh "quint" "run" tmp (str "--main=" (qident (:name m)))
                                "--invariant=inv" (str "--max-samples=" samples) (str "--max-steps=" steps) :dir dir)]
            {:ok? (zero? (:exit run-res))
             :stage :run
             :machine (:name m)
             :samples samples
             :steps steps
             :out (:out run-res)
             :err (:err run-res)
             :qnt tmp})))))))

(defn test-machine-pbt
  "Tier 1 stateful PBT: generates random action sequences for a defmachine,
  checks every invariant after every step in malm.interp (supporting both
  value-returning and &mut actions), and shrinks failing traces."
  ([checked] (test-machine-pbt checked {}))
  ([checked {:keys [trials max-steps machine seed] :or {trials 100 max-steps 20}}]
   (let [m (or machine (first (:machines checked)))
         _ (assert m "program has no defmachine")
         act-gens (mapv (fn [{:keys [action param-tys mut?] act-fn :fn}]
                          (let [doms (get (:domains m) action)
                                arg-gens (map-indexed (fn [i t]
                                                        (if-let [vs (when doms (nth doms i nil))]
                                                          (gen/frequency [[3 (gen/elements vs)]
                                                                          [1 (pbt/gen-for-type checked t)]])
                                                          (pbt/gen-for-type checked t)))
                                                      param-tys)]
                            (if (empty? arg-gens)
                              (gen/return [action act-fn mut? []])
                              (gen/fmap (fn [as] [action act-fn mut? (vec as)]) (apply gen/tuple arg-gens)))))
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
                      (if-let [[_ fnm mut? args] (first steps)]
                        (let [r (interp/call-fn-with-refs checked fnm (into [st] args))]
                          (cond (= :precondition (:trap r)) (recur st (rest steps))
                                (contains? r :value)
                                (let [next-st (if mut? (get-in r [:refs 0]) (:value r))]
                                  (if (check-invs next-st)
                                    (recur next-st (rest steps))
                                    false))
                                :else false))
                        true)))))
         res (apply tc/quick-check trials p (when seed [:seed seed]))]
     {:machine (:name m)
      :pass? (:pass? res)
      :trials (:num-tests res)
      :fail (when-not (:pass? res) (get-in res [:shrunk :smallest] (:fail res)))})))

(defn- machine-induction [checked {:keys [machine] :as opts}]
   (let [m (or machine (first (:machines checked)))
         prog (interp/prepare checked)
         by-name (into {} (map (juxt :name identity) (:fns prog)))
         inv-fns (mapv by-name (:invariants m))
         ;; 1. Base case: init() satisfies every invariant
         init-fn (by-name (:init m))
         base-st (smt/new-state opts)
         s0 (smt/enc-call base-st prog init-fn [] "true")
         _ (doseq [iv inv-fns]
             (let [ok (smt/enc-call base-st prog iv [s0] "true")]
               (smt/add-trap! base-st :invariant "true" (str "(not " ok ")"))))
         base-goal (smt/smt-and (cons (smt/smt-or (map second @(:traps base-st))) (map smt/smt-not @(:caps base-st))))
         base-out (smt/first-line (smt/run-z3 (smt/z3-script prog base-st base-goal nil) opts))
         base-res {:step :init :status (case base-out "unsat" :proved "sat" :counterexample :unknown)}
         ;; 2. Inductive step for every action
         step-results
         (mapv (fn [{:keys [action mut?] act-fn :fn}]
                 (let [t0 (System/nanoTime)
                       afn (by-name act-fn)
                       st (smt/new-state opts)
                       {:keys [pnames env leaves]} (smt/build-param-setup st prog afn)
                       s-var (:smt (first pnames))
                       ;; Assume all machine invariants hold on pre-state s
                       _ (doseq [iv inv-fns]
                           (let [ok (smt/enc-call st prog iv [s-var] "true")]
                             (smt/emit-decl! st (str "(assert " ok ")"))))
                       ;; Run action body
                       {:keys [val exit-pc]} (smt/enc-tail st prog env "true" (:body afn))
                       ;; Check struct invariants on return / &mut post-state
                       _ (smt/exit-invs! st prog afn env val exit-pc)
                       ;; Post-state: param 0's mutated cell for &mut actions, else return val
                       post-st (if (or mut? (contains? (:refs afn) 0))
                                 (smt/deref-local (get env (:z (first pnames))))
                                 val)
                       ;; Assert all machine invariants hold on post-state
                       _ (doseq [iv inv-fns]
                           (let [ok (smt/enc-call st prog iv [post-st] exit-pc)]
                             (smt/add-trap! st :invariant exit-pc (str "(not " ok ")"))))
                       goal (smt/smt-and (cons (smt/smt-or (map second @(:traps st))) (map smt/smt-not @(:caps st))))
                       out (smt/run-z3 (smt/z3-script prog st goal leaves) opts)
                       ms (/ (- (System/nanoTime) t0) 1e6)
                       fl (smt/first-line out)]
                   (case fl
                     "unsat" (let [caps @(:caps st)
                                   cap-out (when (seq caps)
                                             (smt/first-line (smt/run-z3 (smt/z3-script prog st (smt/smt-or caps) nil) opts)))]
                               (if (or (empty? caps) (= "unsat" cap-out))
                                 {:step action :fn act-fn :status :proved :ms ms}
                                 {:step action :fn act-fn :status :unknown :ms ms
                                  :reason "loop without :max may exceed :unroll"}))
                     "sat" {:step action :fn act-fn :status :counterexample :ms ms
                            :args (zipmap (map :name pnames) (smt/parse-model-args prog pnames out))}
                     {:step action :fn act-fn :status :unknown :ms ms :reason (smt/unknown-reason out opts)})))
               (:actions m))]
     {:machine (:name m)
      :proved? (and (= :proved (:status base-res)) (every? #(= :proved (:status %)) step-results))
      :init base-res
      :actions step-results}))

(defn verify-machine-smt
  "Tier 2 inductive SMT check for a defmachine:
  proves init => inv AND for every action (both value-returning and &mut),
  (inv(s) => inv(post_state) and trap-freedom) via Z3. A form Z3 does not
  encode gives :proved? false and its :reason, so malm quint reports it."
  ([checked] (verify-machine-smt checked {}))
  ([checked opts]
   (try (machine-induction checked opts)
        (catch clojure.lang.ExceptionInfo x
          {:machine (:name (or (:machine opts) (first (:machines checked))))
           :proved? false :reason (ex-message x)}))))
