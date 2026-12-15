;; Phases 2 and 3 for the prototype's subset: name resolution and a
;; bidirectional type check, giving a typed tree that the emitter and the
;; reference interpreter both read.
;;
;; Types: :i8 :i16 :i32 :i64 :u8 :u16 :u32 :u64 :bool, and :never for recur
;; and break. An unsuffixed integer takes the type it is checked against and
;; must fit it (E201). No implicit conversion: (as T x) converts and traps when
;; the value does not fit; (trunc T x) keeps the low bits.
;; recur and break may stand only in tail position, so nothing ever follows a
;; jump and every non-tail expression has a value (E205).
;;
;; Typed nodes: {:op :lit :ty :v} {:op :local :z} {:op :let :binds [[z ty init]] :body}
;; {:op :if :c :a :b} {:op :do :stmts :ret} {:op :loop :id :binds :body}
;; {:op :recur :id :args} {:op :block :label :body} {:op :break :label :v}
;; {:op :prim :f :args} {:op :as|:trunc :e} {:op :call :fn :args}; all carry :ty.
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

(def arith #{"+" "-" "*" "+%" "-%" "*%" "quot" "rem" "bit-and" "bit-or" "bit-xor"})
(def compare-ops #{"<" "<=" ">" ">="})
(def eq-ops #{"=" "not="})
(def logic #{"and" "or"})
(def special #{"let" "if" "do" "loop" "recur" "block" "break" "as" "trunc" "not" "defn" "quote"})

(defn fail [code msg n] (throw (ex-info msg {:malm/error code :span (:span n) :from (:from n)})))

(defn parse-type [s n]
  (let [t (keyword s)]
    (if (or (int-type? t) (= t :bool)) t (fail :E206 (str "unknown type " s) n))))

(defn tname [t] (name t))

(defn zig-ident
  "A Zig identifier for Malm name s, made unique by the counter."
  [ctx s]
  (str (str/replace s #"[^A-Za-z0-9_]" "_") "_" (swap! (:counter ctx) inc)))

(defn untyped-lit? [n] (and (= :int (:k n)) (nil? (:ty n))))

(declare infer)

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
  "Pairs of a let or loop vector, each inferred in the scope of those before."
  [ctx env n]
  (let [v (second (:items n))]
    (when-not (and (= :vec (:k v)) (even? (count (:items v))))
      (fail :E207 "bindings want a vector of name, value pairs" n))
    (reduce (fn [[env binds] [s init]]
              (when-not (= :sym (:k s)) (fail :E207 "binding name must be a symbol" s))
              (let [t (some-> (:tag s) (parse-type s))
                    e (nontail ctx env init t)
                    z (zig-ident ctx (:v s))]
                [(assoc-in env [:locals (:v s)] {:z z :ty (:ty e)})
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
            id (swap! (:counter ctx) inc)
            env3 (assoc-in env2 [:tail :loop] {:id id :tys (mapv second binds)})
            b (body ctx env3 n (drop 2 (:items n)) expected)]
        {:op :loop :id id :binds binds :body b :ty (:ty b)})

      (= op "recur")
      (let [lp (get-in env [:tail :loop])]
        (when-not lp (fail :E212 "recur outside the tail of a loop" n))
        (when-not (= (count args) (count (:tys lp)))
          (fail :E209 (str "recur takes " (count (:tys lp)) " arguments") n))
        {:op :recur :id (:id lp) :args (mapv #(nontail ctx env %1 %2) args (:tys lp)) :ty :never})

      (= op "block")
      (let [lbl (first args)]
        (when-not (= :kw (:k lbl)) (fail :E213 "block wants a :label" n))
        ;; The block's type unifies every break value and the fallthrough.
        ;; With no expected type, an untyped literal broken out before the
        ;; type is known is deferred (break, below); once a typed break or
        ;; the fallthrough gives the type, the body is checked again
        ;; against it (T500: order-sensitive E202).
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

      (#{"as" "trunc"} op)
      (do (arity n 2)
          (when-not (= :sym (:k (first args))) (fail :E206 "cast wants a type" n))
          (let [t (parse-type (:v (first args)) (first args))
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

      :else
      (let [f (get-in env [:fns op])]
        (when-not f (fail :E301 (str "unknown function " op) n))
        (when-not (= (count args) (count (:params f)))
          (fail :E209 (str op " takes " (count (:params f)) " arguments") n))
        (expect n {:op :call :fn (:z f) :args (mapv #(nontail ctx env %1 %2) args (:params f)) :ty (:ret f)} expected)))))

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
           (expect n {:op :local :z (:z l) :ty (:ty l)} expected))
    :list (infer-list ctx env n expected)
    (fail :E216 (str "a " (name (:k n)) " is not an expression") n)))

(defn signature [ctx n]
  (let [[h nm params & body] (:items n)]
    (when-not (= "defn" (:v h)) (fail :E217 "top level wants defn or defmacro" n))
    (when-not (and (= :sym (:k nm)) (:tag nm)) (fail :E204 "defn wants ^ReturnType name" n))
    (when-not (= :vec (:k params)) (fail :E207 "defn wants a parameter vector" n))
    (when (empty? body) (fail :E208 "empty body" n))
    (doseq [p (:items params)]
      (when-not (and (= :sym (:k p)) (:tag p)) (fail :E204 "parameters want ^Type name" p)))
    (doseq [[_ ps] (group-by :v (:items params)) :when (> (count ps) 1)]
      (fail :E219 (str "parameter " (:v (first ps)) " named twice") (second ps)))
    {:name (:v nm) :z (str "m_" (zig-ident ctx (:v nm)))
     :ret (parse-type (:tag nm) nm)
     :params (mapv #(parse-type (:tag %) %) (:items params))
     :node n}))

(defn check-tags
  "A type tag stands only on a defn's name and parameters and on let and
  loop binding names; anywhere else it would be silently ignored (T500), so
  it is E218. ok? says whether n is at such a place."
  [n ok?]
  (when (and (:tag n) (not ok?))
    (fail :E218 (str "a type tag belongs on a defn name, parameter or binding name, not here: write (as " (:tag n) " x) to convert") n))
  (let [binds? (and (= :list (:k n)) (#{"let" "loop"} (:v (first (:items n)))))]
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
          (seq (:params m)) (fail :E304 "main takes no arguments" (nth (:items (:node m)) 2)))))

(defn check-program
  "Typed functions of the expanded top-level forms, in source order."
  [forms]
  (let [ctx {:counter (atom 0)}
        sigs (mapv #(signature ctx %) forms)
        _ (doseq [[nm ss] (group-by :name sigs)]
            (when (> (count ss) 1) (fail :E303 (str "defined twice: " nm) (:node (second ss)))))
        _ (check-main forms sigs)
        _ (doseq [{:keys [node]} sigs
                  :let [[_ nm pv & body] (:items node)]]
            (check-tags (dissoc node :items) false)
            (check-tags (dissoc pv :items) false)
            (doseq [p (:items pv)] (check-tags p true))
            (doseq [b body] (check-tags b false)))
        fns (into {} (map (juxt :name identity) sigs))
        typed (mapv (fn [{:keys [node params ret] :as sig}]
                      (let [[_ _ pv & forms] (:items node)
                            ps (mapv (fn [p t] [(zig-ident ctx (:v p)) t (:v p)]) (:items pv) params)
                            env {:fns fns
                                 :locals (into {} (map (fn [[z t s]] [s {:z z :ty t}]) ps))
                                 :tail {}}
                            b (body ctx env node forms ret)]
                        {:name (:name sig) :z (:z sig) :ret ret
                         :params (mapv (fn [[z t]] [z t]) ps) :body b}))
                    sigs)]
    {:fns typed}))
