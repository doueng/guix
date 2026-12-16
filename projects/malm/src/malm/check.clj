;; Phases 2 and 3: name resolution and bidirectional type check, giving a
;; typed tree that the Zig emitter, reference interpreter, SMT verifier and
;; Quint exporter all read.
;;
;; Types: :i8 :i16 :i32 :i64 :u8 :u16 :u32 :u64 :bool, user defstruct and
;; defarray types, and :never for recur and break.
;; Contracts: defn accepts {:requires [...] :ensures [...] :reach [...]};
;; defstruct accepts {:invariant [...]}; loop accepts {:max N :bound expr}.
(ns malm.check
  (:require [clojure.string :as str]
            [malm.read :as r]))

(def int-bits {:i8 8 :i16 16 :i32 32 :i64 64 :u8 8 :u16 16 :u32 32 :u64 64})
(def int-type? (set (keys int-bits)))
(def signed? #{:i8 :i16 :i32 :i64})

(defn int-range
  "[lo hi] of an integer type."
  [t]
  (let [b (int-bits t)
        p (reduce *' 1 (repeat (if (signed? t) (dec b) b) 2))]
    (if (signed? t) [(-' p) (dec' p)] [0 (dec' p)])))

(defn fits? [t v] (let [[lo hi] (int-range t)] (and (<= lo v) (<= v hi))))

(def arith #{"+" "-" "*" "+%" "-%" "*%" "quot" "rem" "bit-and" "bit-or" "bit-xor" "shl" "shr" "min" "max"})
(def compare-ops #{"<" "<=" ">" ">="})
(def eq-ops #{"=" "not="})
(def logic #{"and" "or"})
(def special #{"let" "if" "do" "loop" "recur" "block" "break" "as" "trunc" "not"
               "defn" "defstruct" "defarray" "defmachine" "quote"
               "." "with" "array-repeat" "aget" "aset" "let-mut" "set!" "uninit"})

(defn fail [code msg n] (throw (ex-info msg {:malm/error code :span (:span n) :from (:from n)})))

(defn parse-type
  ([s n] (parse-type nil s n))
  ([ctx s n]
   (let [t (keyword s)]
     (cond (or (int-type? t) (= t :bool)) t
           (and ctx (or (contains? (:structs ctx) t) (contains? (:arrays ctx) t))) t
           :else (fail :E206 (str "unknown type " s) n)))))

(defn tname [t] (name t))

(defn zig-ident
  "A Zig identifier for Malm name s, made unique by the counter."
  [ctx s]
  (str (str/replace s #"[^A-Za-z0-9_]" "_") "_" (swap! (:counter ctx) inc)))

(defn zig-field
  "A Zig field identifier for struct field name s (stable within struct)."
  [s]
  (str "f_" (str/replace s #"[^A-Za-z0-9_]" "_")))

(defn untyped-lit? [n] (and (= :int (:k n)) (nil? (:ty n))))

(defn parse-map
  "Turns a :map node into {kw-name val-node}, enforcing allowed keyword keys."
  [n allowed]
  (when-not (= :map (:k n)) (fail :E220 "expected a contract/option map" n))
  (reduce (fn [m [k v]]
            (when-not (= :kw (:k k)) (fail :E220 "map keys here must be keywords" k))
            (let [kn (:v k)]
              (when-not (allowed kn) (fail :E220 (str "unknown key :" kn) k))
              (when (contains? m kn) (fail :E220 (str "duplicate key :" kn) k))
              (assoc m kn v)))
          {} (partition 2 (:items n))))

(declare infer nontail)

(defn place
  "The place a set! writes: a let-mut name, then (. place :field) and
  (aget place i) steps. {:root z :path [step...] :ty leaf-type}, a step
  being {:field fz :struct T} or {:idx typed-expr :len n}. Index
  expressions are evaluated root first, before the value (malm.interp)."
  [ctx env n]
  (let [bad #(fail :E223 "set! writes a let-mut name, (. place :field) or (aget place i)" n)]
    (case (:k n)
      :sym (let [l (get-in env [:locals (:v n)])]
             (when-not l (fail :E302 (str "unknown name " (:v n)) n))
             (when-not (:mut l) (fail :E223 (str (:v n) " is not mutable: bind it with let-mut") n))
             (cond-> {:root (:z l) :root-ty (:ty l) :path [] :ty (:ty l)} (:ptr l) (assoc :ptr true)))
      :list (let [[h a b & more] (:items n)
                  op (when (= :sym (:k h)) (:v h))]
              (when (or (seq more) (nil? b)) (bad))
              (case op
                "." (let [p (place ctx env a)
                           st (get (:structs ctx) (:ty p))]
                       (when-not st (fail :E203 (str ". wants a struct, found " (tname (:ty p))) a))
                       (when-not (= :kw (:k b)) (fail :E221 ". wants a :field keyword" b))
                       (let [fld (get (:field-map st) (:v b))]
                         (when-not fld (fail :E221 (str "struct " (:name st) " has no field :" (:v b)) b))
                         (-> p (update :path conj {:field (:z fld) :struct (:ty p) :ty (:ty fld)}) (assoc :ty (:ty fld)))))
                "aget" (let [p (place ctx env a)
                              ai (get (:arrays ctx) (:ty p))]
                          (when-not ai (fail :E203 (str "aget wants an array, found " (tname (:ty p))) a))
                          (let [idx (nontail ctx env b (when (untyped-lit? b) :u32))]
                            (when-not (int-type? (:ty idx)) (fail :E203 (str "aget index wants an integer, found " (tname (:ty idx))) b))
                            (-> p (update :path conj {:idx idx :len (:len ai) :ty (:elem ai)}) (assoc :ty (:elem ai)))))
                (bad)))
      (bad))))

(defn nontail
  "Infers n outside tail position: no jumps, and it must have a value."
  [ctx env n expected]
  (let [e (infer ctx (dissoc env :tail) n expected)]
    (when (= :never (:ty e)) (fail :E205 "this expression never returns a value here" n))
    e))

(defn expect [n e expected]
  (when (and expected (not= :never (:ty e)) (not= expected (:ty e)))
    (fail :E203 (str "expected " (tname expected) ", found " (tname (:ty e))) n))
  e)

(defn pair
  "Two operands of one type: the one that has a type of its own goes first."
  [ctx env a b expected]
  (if (and (untyped-lit? a) (not (untyped-lit? b)) (nil? expected))
    (let [eb (nontail ctx env b nil)] [(nontail ctx env a (:ty eb)) eb])
    (let [ea (nontail ctx env a expected)] [ea (nontail ctx env b (or expected (:ty ea)))])))

(defn join
  "The type of a form whose results are es: :never only when all are."
  [n es]
  (let [ts (distinct (remove #{:never} (map :ty es)))]
    (when (> (count ts) 1) (fail :E203 (str "branches disagree: " (str/join ", " (map tname ts))) n))
    (or (first ts) :never)))

(defn bindings
  "Pairs of a let, let-mut or loop vector, each inferred in the scope of
  those before. mut? marks the names as places set! may write."
  [ctx env n & [mut?]]
  (let [v (second (:items n))]
    (when-not (and (= :vec (:k v)) (even? (count (:items v))))
      (fail :E207 "bindings want a vector of name, value pairs" n))
    (reduce (fn [[env binds] [s init]]
              (when-not (= :sym (:k s)) (fail :E207 "binding name must be a symbol" s))
              (let [t (some-> (:tag s) (as-> tg (parse-type ctx tg s)))
                    e (nontail ctx env init t)
                    z (zig-ident ctx (:v s))]
                [(assoc-in env [:locals (:v s)] (cond-> {:z z :ty (:ty e)} mut? (assoc :mut true)))
                 (conj binds [z (:ty e) e])]))
            [env []] (partition 2 (:items v)))))

(defn body
  "A do-like sequence: all but the last are statements."
  [ctx env n forms expected]
  (when (empty? forms) (fail :E208 "empty body" n))
  (let [stmts (mapv #(nontail ctx env % nil) (butlast forms))
        ret (infer ctx env (last forms) expected)]
    (if (seq stmts) {:op :do :stmts stmts :ret ret :ty (:ty ret)} ret)))

(defn arity [n k]
  (when-not (= (inc k) (count (:items n)))
    (fail :E209 (str (:v (first (:items n))) " takes " k " argument" (when (not= k 1) "s")) n)))

(defn infer-loop-opts [ctx env2 opt-node]
  (let [m (parse-map opt-node #{"max" "bound"})
        mx (when-let [mn (get m "max")]
             (when-not (and (= :int (:k mn)) (nil? (:ty mn)) (<= 1 (:v mn) 1000000))
               (fail :E220 ":max wants an integer between 1 and 1000000" mn))
             (:v mn))
        bd (when-let [bn (get m "bound")]
             (let [e (nontail ctx env2 bn nil)]
               (when-not (int-type? (:ty e))
                 (fail :E203 (str ":bound wants an integer expression, found " (tname (:ty e))) bn))
               ;; ReleaseFast drops the bound, and with it any write in it
               (when (some #(and (map? %) (#{:set :ref} (:op %))) (tree-seq coll? seq e))
                 (fail :E224 ":bound may not set! a variable: fast builds skip it" bn))
               e))]
    {:max mx :bound bd}))

(defn infer-list [ctx env n expected]
  (let [[h & args] (:items n)
        op (when (= :sym (:k h)) (:v h))]
    (cond
      (nil? op) (fail :E210 "a call needs a function name" n)
      (and (not (special op)) (get-in env [:locals op])) (fail :E211 (str op " is a value, not a function") n)

      (= op "let")
      (let [[env2 binds] (bindings ctx env n)
            b (body ctx env2 n (drop 2 (:items n)) expected)]
        {:op :let :binds binds :body b :ty (:ty b)})

      (= op "let-mut")
      (let [[env2 binds] (bindings ctx env n true)
            b (body ctx env2 n (drop 2 (:items n)) expected)]
        {:op :let-mut :binds binds :body b :ty (:ty b)})

      (= op "set!")
      (do (arity n 2)
          (let [pl (place ctx env (first args))
                v (nontail ctx env (second args) (:ty pl))]
            (expect n (assoc pl :op :set :v v :ty (:ty v)) expected)))

      (= op "do") (body ctx env n args expected)

      (= op "if")
      (do (arity n 3)
          (let [c (nontail ctx env (first args) :bool)
                [a b] (if (or expected (not (untyped-lit? (second args))))
                        (let [a (infer ctx env (second args) expected)]
                          [a (infer ctx env (nth args 2) (or expected (when (not= :never (:ty a)) (:ty a))))])
                        (let [b (infer ctx env (nth args 2) nil)]
                          [(infer ctx env (second args) (when (not= :never (:ty b)) (:ty b))) b]))]
            {:op :if :c c :a a :b b :ty (join n [a b])}))

      (= op "loop")
      (let [[env2 binds] (bindings ctx env n)
            rest-forms (drop 2 (:items n))
            [opts body-forms] (if (and (> (count rest-forms) 1) (= :map (:k (first rest-forms))))
                                [(infer-loop-opts ctx env2 (first rest-forms)) (rest rest-forms)]
                                [{} rest-forms])
            id (swap! (:counter ctx) inc)
            env3 (assoc-in env2 [:tail :loop] {:id id :tys (mapv second binds)})
            b (body ctx env3 n body-forms expected)]
        (cond-> {:op :loop :id id :binds binds :body b :ty (:ty b)}
          (:max opts) (assoc :max (:max opts))
          (:bound opts) (assoc :bound (:bound opts))))

      (= op "recur")
      (let [lp (get-in env [:tail :loop])]
        (when-not lp (fail :E212 "recur outside the tail of a loop" n))
        (when-not (= (count args) (count (:tys lp)))
          (fail :E209 (str "recur takes " (count (:tys lp)) " arguments") n))
        {:op :recur :id (:id lp) :args (mapv #(nontail ctx env %1 %2) args (:tys lp)) :ty :never})

      (= op "block")
      (let [lbl (first args)]
        (when-not (= :kw (:k lbl)) (fail :E213 "block wants a :label" n))
        (let [z (zig-ident ctx (:v lbl))
              pass (fn [exp]
                     (let [st {:z z :ty (atom exp) :hit (atom false) :deferred (atom [])}
                           env2 (assoc-in env [:tail :blocks (:v lbl)] st)
                           r (try {:b (body ctx env2 n (rest args) exp)}
                                  (catch clojure.lang.ExceptionInfo x
                                    (if (and (nil? exp) (= :E202 (:malm/error (ex-data x)))) {:error x} (throw x))))]
                       (assoc r :ty @(:ty st) :hit @(:hit st) :deferred @(:deferred st))))
              r1 (pass expected)
              known (or (:ty r1) (when-not (:error r1) (let [t (:ty (:b r1))] (when (not= :never t) t))))
              {:keys [b ty hit]}
              (cond (not (or (:error r1) (seq (:deferred r1)))) r1
                    (nil? known) (if (:error r1) (throw (:error r1))
                                     (fail :E202 "an integer here needs a type: add a suffix such as 1i32" (first (:deferred r1))))
                    :else (try (pass known)
                               (catch clojure.lang.ExceptionInfo x (throw (or (:error r1) x)))))]
          {:op :block :label z :body b :ty (join n (cond-> [b] hit (conj {:ty ty})))}))

      (= op "break")
      (let [_ (arity n 2)
            lbl (first args)
            blk (when (= :kw (:k lbl)) (get-in env [:tail :blocks (:v lbl)]))]
        (when-not blk (fail :E214 (str "break outside the tail of block " (r/print-node lbl)) n))
        (if (and (nil? @(:ty blk)) (untyped-lit? (second args)))
          (do (swap! (:deferred blk) conj (second args))
              {:op :break :label (:z blk) :v nil :ty :never})
          (let [v (nontail ctx env (second args) @(:ty blk))]
            (when-not @(:ty blk) (reset! (:ty blk) (:ty v)))
            (reset! (:hit blk) true)
            {:op :break :label (:z blk) :v v :ty :never})))

      (= op ".")
      (do (arity n 2)
          (let [e (nontail ctx env (first args) nil)
                fk (second args)
                st (get (:structs ctx) (:ty e))]
            (when-not st (fail :E203 (str ". wants a struct, found " (tname (:ty e))) (first args)))
            (when-not (= :kw (:k fk)) (fail :E221 ". wants a :field keyword" fk))
            (let [fld (get (:field-map st) (:v fk))]
              (when-not fld (fail :E221 (str "struct " (:name st) " has no field :" (:v fk)) fk))
              (expect n {:op :field :e e :struct (:ty e) :field (:v fk) :fz (:z fld) :ty (:ty fld)} expected))))

      (= op "with")
      (do (arity n 3)
          (let [e (nontail ctx env (first args) expected)
                fk (second args)
                st (get (:structs ctx) (:ty e))]
            (when-not st (fail :E203 (str "with wants a struct, found " (tname (:ty e))) (first args)))
            (when-not (= :kw (:k fk)) (fail :E221 "with wants a :field keyword" fk))
            (let [fld (get (:field-map st) (:v fk))]
              (when-not fld (fail :E221 (str "struct " (:name st) " has no field :" (:v fk)) fk))
              (let [v (nontail ctx env (nth args 2) (:ty fld))]
                (expect n {:op :with :e e :struct (:ty e) :z (:z st) :field (:v fk) :fz (:z fld) :v v :ty (:ty e)} expected)))))

      (= op "array-repeat")
      (do (arity n 2)
          (when-not (= :sym (:k (first args))) (fail :E206 "array-repeat wants an array type name" (first args)))
          (let [at (keyword (:v (first args)))
                ai (get (:arrays ctx) at)]
            (when-not ai (fail :E206 (str "unknown array type " (:v (first args))) (first args)))
            (let [v (nontail ctx env (second args) (:elem ai))]
              (expect n {:op :arr-repeat :arr at :z (:z ai) :len (:len ai) :elem (:elem ai) :v v :ty at} expected))))

      ;; (uninit A): an array whose elements are not set yet (Zig's
      ;; undefined). Reading an element before writing it is undefined
      ;; behaviour; malm.interp traps :uninit on it, Zig does not check.
      (= op "uninit")
      (do (arity n 1)
          (when-not (= :sym (:k (first args))) (fail :E206 "uninit wants an array type name" (first args)))
          (let [at (keyword (:v (first args)))
                ai (get (:arrays ctx) at)]
            (when-not ai (fail :E206 (str "uninit wants an array type, not " (:v (first args))) (first args)))
            (expect n {:op :uninit :len (:len ai) :ty at} expected)))

      (= op "aget")
      (do (arity n 2)
          (let [a (nontail ctx env (first args) nil)
                ai (get (:arrays ctx) (:ty a))]
            (when-not ai (fail :E203 (str "aget wants an array, found " (tname (:ty a))) (first args)))
            (let [idx (nontail ctx env (second args) (when (untyped-lit? (second args)) :u32))]
              (when-not (int-type? (:ty idx)) (fail :E203 (str "aget index wants an integer, found " (tname (:ty idx))) (second args)))
              (expect n {:op :aget :arr a :idx idx :len (:len ai) :ty (:elem ai)} expected))))

      (= op "aset")
      (do (arity n 3)
          (let [a (nontail ctx env (first args) expected)
                ai (get (:arrays ctx) (:ty a))]
            (when-not ai (fail :E203 (str "aset wants an array, found " (tname (:ty a))) (first args)))
            (let [idx (nontail ctx env (second args) (when (untyped-lit? (second args)) :u32))]
              (when-not (int-type? (:ty idx)) (fail :E203 (str "aset index wants an integer, found " (tname (:ty idx))) (second args)))
              (let [v (nontail ctx env (nth args 2) (:elem ai))]
                (expect n {:op :aset :arr a :idx idx :v v :len (:len ai) :ty (:ty a)} expected)))))

      (#{"as" "trunc"} op)
      (do (arity n 2)
          (when-not (= :sym (:k (first args))) (fail :E206 "cast wants a type" n))
          (let [t (parse-type ctx (:v (first args)) (first args))
                e (nontail ctx env (second args) nil)]
            (when-not (and (int-type? t) (int-type? (:ty e))) (fail :E203 "casts are between integer types" n))
            (when (and (= op "trunc") (> (int-bits t) (int-bits (:ty e))))
              (fail :E215 (str "trunc cannot widen " (tname (:ty e)) " to " (tname t) ": use as") n))
            (expect n {:op (keyword op) :e e :ty t} expected)))

      (= op "not")
      (do (arity n 1) (expect n {:op :prim :f "not" :args [(nontail ctx env (first args) :bool)] :ty :bool} expected))

      (or (arith op) (compare-ops op) (eq-ops op) (logic op))
      (do (arity n 2)
          (let [want (cond (logic op) :bool (arith op) expected)
                [a b] (pair ctx env (first args) (second args) want)
                t (:ty a)]
            (when (and (or (arith op) (compare-ops op)) (not (int-type? t)))
              (fail :E203 (str op " wants integers, found " (tname t)) n))
            (expect n {:op :prim :f op :args [a b] :ty (if (arith op) t :bool)} expected)))

      (special op) (fail :E216 (str op " is not allowed here") n)

      (get (:structs ctx) (keyword op))
      (let [st (get (:structs ctx) (keyword op))]
        (when-not (= (count args) (count (:fields st)))
          (fail :E209 (str op " takes " (count (:fields st)) " arguments") n))
        (expect n {:op :struct-lit :struct (:ty st) :z (:z st)
                   :fields (mapv first (:fields st))
                   :fzs (mapv second (:fields st))
                   :args (mapv #(nontail ctx env %1 (nth %2 2)) args (:fields st))
                   :ty (:ty st)} expected))

      :else
      (let [f (get-in env [:fns op])]
        (when-not f (fail :E301 (str "unknown function " op) n))
        (when-not (= (count args) (count (:params f)))
          (fail :E209 (str op " takes " (count (:params f)) " arguments") n))
        (let [refs (or (:refs f) #{})
              targs (mapv (fn [i a t]
                            (if (refs i)
                              (let [l (when (= :sym (:k a)) (get-in env [:locals (:v a)]))]
                                (when-not (and l (:mut l))
                                  (fail :E225 (str op " borrows argument " (inc i) " as &mut: pass a let-mut name") a))
                                (when-not (= t (:ty l))
                                  (fail :E203 (str "expected " (tname t) ", found " (tname (:ty l))) a))
                                (cond-> {:op :ref :z (:z l) :ty t} (:ptr l) (assoc :ptr true)))
                              (nontail ctx env a t)))
                          (range) args (:params f))
              roots (keep #(when (= :ref (:op %)) (:z %)) targs)
              mentions (fn [e] (set (keep #(when (map? %) (or (when (#{:local :ref} (:op %)) (:z %)) (:root %)))
                                          (tree-seq coll? seq e))))]
          ;; exclusive: a borrowed variable is not borrowed twice nor read by
          ;; another argument, so the callee sees no alias of it
          (doseq [[i a] (map-indexed vector targs)
                  :let [others (set (keep-indexed (fn [j r] (when (and (not= j i) (= :ref (:op r))) (:z r))) targs))
                        seen (if (= :ref (:op a)) #{(:z a)} (mentions a))]
                  :when (seq (filter others seen))]
            (fail :E225 (str op ": an argument borrowed as &mut is also used by another argument") (nth args i)))
          (when (not= (count roots) (count (set roots)))
            (fail :E225 (str op ": the same variable is borrowed twice") n))
          (expect n {:op :call :fn (:z f) :name op :args targs :ty (:ret f)} expected))))))

(defn infer
  "The typed node for n; checked against expected when it is given."
  [ctx env n expected]
  (case (:k n)
    :int (let [t (or (:ty n) expected)]
           (cond (nil? t) (fail :E202 "an integer here needs a type: add a suffix such as 1i32" n)
                 (not (int-type? t)) (fail :E203 (str "expected " (tname t) ", found an integer") n)
                 (not (fits? t (:v n))) (fail :E201 (str (:v n) " does not fit " (tname t)) n)
                 :else (expect n {:op :lit :v (:v n) :ty t} expected)))
    :bool (expect n {:op :lit :v (:v n) :ty :bool} expected)
    :sym (let [l (get-in env [:locals (:v n)])]
           (when-not l (fail :E302 (str "unknown name " (:v n)) n))
           (expect n (cond-> {:op :local :z (:z l) :ty (:ty l)} (:ptr l) (assoc :ptr true)) expected))
    :list (infer-list ctx env n expected)
    (fail :E216 (str "a " (name (:k n)) " is not an expression") n)))

(defn check-bool-vec [ctx env vnode label]
  (when-not (= :vec (:k vnode)) (fail :E220 (str label " wants a vector of boolean expressions") vnode))
  (mapv #(nontail ctx env % :bool) (:items vnode)))

(defn register-type-shell [ctx n]
  (let [[h nm & more] (:items n)
        op (when (= :sym (:k h)) (:v h))]
    (case op
      "defstruct"
      (do (when-not (= :sym (:k nm)) (fail :E207 "defstruct wants a name" n))
          (let [[fvec opt & extra] more]
            (when (or (nil? fvec) (not= :vec (:k fvec)) (seq extra))
              (fail :E207 "defstruct wants [fields] and optional {:invariant [...]}" n))
            (when (and opt (not= :map (:k opt)))
              (fail :E220 "defstruct options must be a map" opt))
            (doseq [f (:items fvec)]
              (when-not (and (= :sym (:k f)) (:tag f)) (fail :E204 "struct fields want ^Type name" f)))
            (doseq [[_ fs] (group-by :v (:items fvec)) :when (> (count fs) 1)]
              (fail :E219 (str "field " (:v (first fs)) " named twice") (second fs)))
            {:kind :struct :name (:v nm) :ty (keyword (:v nm)) :z (str "S_" (zig-ident ctx (:v nm)))
             :fvec fvec :opt opt :node n}))
      "defarray"
      (do (when-not (and (= 2 (count more)) (= :sym (:k nm)))
            (fail :E207 "defarray wants (defarray Name Len ElemType)" n))
          (let [[len-n elem-n] more]
            (when-not (and (= :int (:k len-n)) (nil? (:ty len-n)) (<= 1 (:v len-n) 4096))
              (fail :E207 "defarray length wants an integer between 1 and 4096" len-n))
            (when-not (= :sym (:k elem-n))
              (fail :E206 "defarray element wants a type name" elem-n))
            {:kind :array :name (:v nm) :ty (keyword (:v nm)) :z (str "A_" (zig-ident ctx (:v nm)))
             :len (:v len-n) :elem-node elem-n :node n}))
      nil)))

(defn check-type-cycles [structs arrays]
  (let [deps (fn [t]
               (cond (contains? structs t) (mapv #(nth % 2) (:fields (structs t)))
                     (contains? arrays t) [(:elem (arrays t))]
                     :else []))]
    (letfn [(visit [t path node]
              (when (contains? path t)
                (fail :E222 (str "cyclic value type " (tname t)) node))
              (doseq [d (deps t)]
                (when (or (contains? structs d) (contains? arrays d))
                  (visit d (conj path t) node))))]
      (doseq [[t st] structs] (visit t #{} (:node st)))
      (doseq [[t ar] arrays] (visit t #{} (:node ar))))))

(defn signature [ctx n]
  (let [[h nm params & body] (:items n)]
    (when-not (= "defn" (:v h)) (fail :E217 "top level wants defn, defstruct, defarray, defmachine or defmacro" n))
    (when-not (and (= :sym (:k nm)) (:tag nm)) (fail :E204 "defn wants ^ReturnType name" n))
    (when-not (= :vec (:k params)) (fail :E207 "defn wants a parameter vector" n))
    (when (empty? body) (fail :E208 "empty body" n))
    (doseq [p (:items params)]
      (when-not (and (= :sym (:k p)) (:tag p)) (fail :E204 "parameters want ^Type name" p)))
    (doseq [[_ ps] (group-by :v (:items params)) :when (> (count ps) 1)]
      (fail :E219 (str "parameter " (:v (first ps)) " named twice") (second ps)))
    (let [refs (set (keep-indexed (fn [i p] (when (re-matches #"\(&mut \S+\)" (:tag p)) i)) (:items params)))]
      {:name (:v nm) :z (str "m_" (zig-ident ctx (:v nm)))
       :ret (if (= "void" (:tag nm)) :void (parse-type ctx (:tag nm) nm))
       ;; ^(&mut T) p: the caller's let-mut variable itself, which the
       ;; function may set! (a Zig *T); its type is T
       :params (mapv (fn [i p]
                       (if (refs i)
                         (let [t (second (re-matches #"\(&mut (\S+)\)" (:tag p)))]
                           (parse-type ctx t p))
                         (parse-type ctx (:tag p) p)))
                     (range) (:items params))
       :refs refs
       :node n})))

(defn check-tags
  "A type tag stands only on a defn's name/params, defstruct fields, and
  let/loop binding names; anywhere else it is E218."
  [n ok?]
  (when (and (:tag n) (not ok?))
    (fail :E218 (str "a type tag belongs on a defn name, parameter or binding name, not here: write (as " (:tag n) " x) to convert") n))
  (let [binds? (and (= :list (:k n)) (#{"let" "let-mut" "loop"} (:v (first (:items n)))))]
    (doseq [[i c] (map-indexed vector (:items n))]
      (if (and binds? (= i 1) (= :vec (:k c)))
        (do (check-tags (dissoc c :items) false)
            (doseq [[j x] (map-indexed vector (:items c))] (check-tags x (even? j))))
        (check-tags c false)))))

(defn check-main
  "The program needs main, and main takes no arguments: E304."
  [forms sigs]
  (let [m (first (filter #(= "main" (:name %)) sigs))]
    (cond (nil? m) (fail :E304 "no main: define (defn ^T main [] ...)" (or (last forms) {:span [0 0]}))
          (= :void (:ret m)) (fail :E304 "main returns a value: not void" (second (:items (:node m))))
          (seq (:params m)) (fail :E304 "main takes no arguments" (nth (:items (:node m)) 2)))))

(defn check-machine [ctx fns structs n]
  (let [[_ nm opt & extra] (:items n)]
    (when (or (not= :sym (:k nm)) (nil? opt) (not= :map (:k opt)) (seq extra))
      (fail :E207 "defmachine wants (defmachine Name {:state ... :init ... :invariant ... :actions {...}})" n))
    (let [m (parse-map opt #{"state" "init" "invariant" "actions" "domains"})
          st-n (or (get m "state") (fail :E220 "defmachine requires :state" opt))
          init-n (or (get m "init") (fail :E220 "defmachine requires :init" opt))
          inv-n (or (get m "invariant") (fail :E220 "defmachine requires :invariant" opt))
          acts-n (or (get m "actions") (fail :E220 "defmachine requires :actions" opt))
          st-ty (parse-type ctx (:v st-n) st-n)
          _ (when-not (contains? structs st-ty) (fail :E203 "defmachine :state must be a defstruct" st-n))
          init-fn (get fns (:v init-n))
          _ (when-not (and init-fn (empty? (:params init-fn)) (= st-ty (:ret init-fn)))
              (fail :E203 (str "defmachine :init must be a 0-arg fn returning " (tname st-ty)) init-n))
          inv-nodes (if (= :vec (:k inv-n)) (:items inv-n) [inv-n])
          inv-names (mapv (fn [in]
                            (let [f (get fns (:v in))]
                              (when-not (and f (= [st-ty] (:params f)) (= :bool (:ret f)))
                                (fail :E203 (str "defmachine :invariant must take " (tname st-ty) " and return bool") in))
                              (:v in)))
                          inv-nodes)
          _ (when-not (= :map (:k acts-n)) (fail :E220 ":actions must be a map of :name fn" acts-n))
          actions (mapv (fn [[kn fn-n]]
                          (when-not (= :kw (:k kn)) (fail :E220 "action keys must be keywords" kn))
                          (let [f (get fns (:v fn-n))]
                            (when-not (and f (seq (:params f)) (= st-ty (first (:params f))) (= st-ty (:ret f)))
                              (fail :E203 (str "action " (:v fn-n) " must take " (tname st-ty) " first and return " (tname st-ty)) fn-n))
                            {:action (:v kn) :fn (:v fn-n) :param-tys (vec (rest (:params f)))}))
                        (partition 2 (:items acts-n)))
          domains (when-let [dn (get m "domains")]
                    (when-not (= :map (:k dn)) (fail :E220 ":domains must be a map of :action [[vals...] ...]" dn))
                    (into {} (for [[kn vn] (partition 2 (:items dn))]
                               (do (when-not (= :kw (:k kn)) (fail :E220 "domain keys must be keywords" kn))
                                   (when-not (= :vec (:k vn)) (fail :E220 "domain value must be a vector of value vectors" vn))
                                   [(:v kn) (mapv (fn [arg-vec]
                                                    (when-not (= :vec (:k arg-vec))
                                                      (fail :E220 "each parameter domain must be a vector of literals" arg-vec))
                                                    (mapv :v (:items arg-vec)))
                                                  (:items vn))]))))]
      {:name (:v nm) :state st-ty :init (:v init-n) :invariants inv-names :actions actions :domains (or domains {}) :node n})))

(defn check-program
  "Typed program of the expanded top-level forms, in source order."
  ([forms] (check-program forms {:require-main? true}))
  ([forms {:keys [require-main?] :or {require-main? true}}]
   (let [ctx0 {:counter (atom 0) :structs {} :arrays {}}
         ;; Pass 1: collect type shells (defstruct / defarray)
         shells (keep #(when (= :list (:k %)) (register-type-shell ctx0 %)) forms)
         _ (doseq [[nm ss] (group-by :name shells)]
             (when (> (count ss) 1) (fail :E303 (str "defined twice: " nm) (:node (second ss)))))
         ctx1 (reduce (fn [c sh]
                        (if (= :struct (:kind sh))
                          (assoc-in c [:structs (:ty sh)] sh)
                          (assoc-in c [:arrays (:ty sh)] sh)))
                      ctx0 shells)
         ;; Pass 2: resolve field and array element types
         structs (into {} (for [[t sh] (:structs ctx1)
                                :let [fields (mapv (fn [f] [(:v f) (zig-field (:v f)) (parse-type ctx1 (:tag f) f)])
                                                   (:items (:fvec sh)))
                                      fmap (into {} (map (fn [[fnm fz fty]] [fnm {:z fz :ty fty}]) fields))]]
                            [t (assoc sh :fields fields :field-map fmap)]))
         arrays (into {} (for [[t sh] (:arrays ctx1)]
                           [t (assoc sh :elem (parse-type ctx1 (:v (:elem-node sh)) (:elem-node sh)))]))
         _ (check-type-cycles structs arrays)
         ctx (assoc ctx1 :structs structs :arrays arrays)
         ;; Check tags on defstruct forms
         _ (doseq [[_ st] structs
                   :let [nd (:node st)]]
             (check-tags (dissoc nd :items) false)
             (check-tags (dissoc (:fvec st) :items) false)
             (doseq [f (:items (:fvec st))] (check-tags f true))
             (when (:opt st) (check-tags (:opt st) false)))
         machine-forms (filter #(and (= :list (:k %)) (= "defmachine" (:v (first (:items %))))) forms)
         fn-forms (remove #(and (= :list (:k %)) (#{"defstruct" "defarray" "defmachine"} (:v (first (:items %))))) forms)
         sigs (mapv #(signature ctx %) fn-forms)
         _ (doseq [[nm ss] (group-by :name sigs)]
             (when (> (count ss) 1) (fail :E303 (str "defined twice: " nm) (:node (second ss)))))
         _ (doseq [s sigs]
             (when (or (contains? structs (keyword (:name s))) (contains? arrays (keyword (:name s))))
               (fail :E303 (str "defined twice: " (:name s)) (:node s))))
         _ (when require-main? (check-main forms sigs))
         _ (doseq [{:keys [node]} sigs
                   :let [[_ _ pv & body] (:items node)]]
             (check-tags (dissoc node :items) false)
             (check-tags (dissoc pv :items) false)
             (doseq [p (:items pv)] (check-tags p true))
             (doseq [b body] (check-tags b false)))
         fns (into {} (map (juxt :name identity) sigs))
         machines (mapv #(check-machine ctx fns structs %) machine-forms)
         _ (doseq [m machine-forms] (check-tags m false))
         ;; Pass 3: check struct invariants (with fns in scope)
         structs-checked
         (into {} (for [[t st] structs]
                    [t (if-let [opt (:opt st)]
                         (let [m (parse-map opt #{"invariant"})
                               env {:fns fns
                                    :locals (into {} (map (fn [[fnm fz fty]] [fnm {:z fz :ty fty}]) (:fields st)))}
                               invs (if-let [iv (get m "invariant")] (check-bool-vec ctx env iv ":invariant") [])]
                           (assoc st :invariant invs))
                         (assoc st :invariant []))]))
         ctx (assoc ctx :structs structs-checked)
         ;; Pass 4: check function contracts and bodies
         typed (mapv (fn [{:keys [node params ret] :as sig}]
                       (let [[_ _ pv & raw-body] (:items node)
                             ps (mapv (fn [p t] [(zig-ident ctx (:v p)) t (:v p)]) (:items pv) params)
                             refs (:refs sig)
                             env {:fns fns
                                  :locals (into {} (map-indexed (fn [i [z t s]] [s (cond-> {:z z :ty t} (refs i) (assoc :mut true :ptr true))]) ps))
                                  :tail {}}
                             [cmap body-forms] (if (and (> (count raw-body) 1) (= :map (:k (first raw-body))))
                                                 [(parse-map (first raw-body) #{"requires" "ensures" "reach"}) (rest raw-body)]
                                                 [{} raw-body])
                             reqs (if-let [rv (get cmap "requires")] (check-bool-vec ctx env rv ":requires") [])
                             reaches (if-let [rv (get cmap "reach")] (check-bool-vec ctx env rv ":reach") [])
                             ret-z (zig-ident ctx "ret")
                             ens-env (assoc-in env [:locals "%"] {:z ret-z :ty ret})
                             enss (if-let [ev (get cmap "ensures")] (check-bool-vec ctx ens-env ev ":ensures") [])
                             b (body ctx env node body-forms (when-not (= :void ret) ret))]
                         {:name (:name sig) :z (:z sig) :ret ret :refs refs
                          :params (mapv (fn [[z t s]] [z t s]) ps)
                          :ret-z ret-z
                          :requires reqs :ensures enss :reach reaches
                          :body b}))
                     sigs)
         struct-order (vec (keep #(when (= :struct (:kind %)) (structs-checked (:ty %))) shells))
         array-order (vec (keep #(when (= :array (:kind %)) (arrays (:ty %))) shells))]
     {:fns typed
      :structs struct-order
      :arrays array-order
      :machines machines
      :struct-map structs-checked
      :array-map arrays})))
