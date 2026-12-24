;; Phases 2 and 3: name resolution and bidirectional type check, giving a
;; typed tree that the Zig emitter, reference interpreter, SMT verifier and
;; Quint exporter all read.
;;
;; Types: :i8 :i16 :i32 :i64 :u8 :u16 :u32 :u64 :usize :bool :f32 :f64,
;; user defstruct, defarray, defenum, deferror and defunion types, [:opt T]
;; for (? T), [:slice T] for (slice T), [:buf T] for (buf T),
;; [:err-union T E] for (! T E), :void, and :never for recur and break. In a
;; (defgeneric G [T ^usize n] ...), T is [:tparam "G" "T"], n's value
;; [:cparam "G" "n"], and (G u32 4) is [:inst "G" [:u32 4]].
;; Contracts: defn accepts {:requires [...] :ensures [...] :reach [...]};
;; defstruct accepts {:invariant [...]}; loop accepts {:max N :bound expr}.
(ns malm.check
  (:require [clojure.string :as str]
            [malm.expand :as x]
            [malm.read :as r]
            [babashka.fs :as fs]))

(def int-bits {:i8 8 :i16 16 :i32 32 :i64 64 :u8 8 :u16 16 :u32 32 :u64 64 :usize 64})
(def int-type? (set (keys int-bits)))
(def float-type? #{:f32 :f64})
(def float-arith #{"+" "-" "*" "/" "min" "max"})
(def float-fns
  "One-float functions: (floor x) and so on, each Zig's builtin of that name."
  #{"floor" "ceil" "round" "abs" "sqrt" "exp" "sin" "cos"})

(defn f32-round
  "The f32 nearest double d, ties to even, as a double: IEEE binary32 on a
  host with only doubles. Sums, products and quotients of two f32s computed
  in double and rounded once here are the f32 results (53 >= 2*24+2)."
  [d]
  (let [d (double d)]
    (cond (or (Double/isNaN d) (infinite? d) (zero? d)) d
          :else
          (let [a (Math/abs d)
                e (max (Math/getExponent a) -126)
                q (Math/scalb 1.0 (- e 23))
                m (/ a q)
                f (Math/floor m)
                r (- m f)
                n (cond (> r 0.5) (inc f) (< r 0.5) f (even? (long f)) f :else (inc f))
                v (* n q)
                v (if (>= v 3.4028235677973366E38) Double/POSITIVE_INFINITY v)]
            (if (neg? d) (* -1.0 v) v)))))

(defn f32-literal
  "The f32 nearest decimal text, or nil when its double lies halfway between
  two f32s: there rounding the double can differ from rounding the decimal
  (as Zig does), so such a literal must be written exactly."
  [text]
  (let [d (Double/parseDouble text)
        a (Math/abs d)]
    (if (or (zero? a) (infinite? a) (>= a 3.4028235677973366E38))
      (f32-round d)
      (let [q (Math/scalb 1.0 (- (max (Math/getExponent a) -126) 23))
            m (/ a q)]
        (when-not (= 0.5 (- m (Math/floor m)))
          (f32-round d))))))

(defn float-fits?
  "A float literal of type t can be d exactly: an f32 one must be an f32
  value, so the interpreter and Zig's decimal parse agree on it."
  [t d]
  (or (= t :f64) (= (f32-round d) (double d))))
(def signed? #{:i8 :i16 :i32 :i64})

(defn int-range
  "[lo hi] of an integer type."
  [t]
  (let [b (int-bits t)
        p (reduce *' 1 (repeat (if (signed? t) (dec b) b) 2))]
    (if (signed? t) [(-' p) (dec' p)] [0 (dec' p)])))

(defn fits? [t v] (let [[lo hi] (int-range t)] (and (<= lo v) (<= v hi))))

(def ^:dynamic *source-dir* ".")
(def ^:dynamic *load-module* nil)
(def ^:dynamic *loading-paths* #{})
(def ^:dynamic *include-dirs*
  "Extra roots (malm -I DIR) that (ns ... (:require ...)) looks in."
  [])

(def arith #{"+" "-" "*" "/" "+%" "-%" "*%" "quot" "rem" "bit-and" "bit-or" "bit-xor" "shl" "shr" "min" "max"})
(def compare-ops #{"<" "<=" ">" ">="})
(def eq-ops #{"=" "not="})
(def logic #{"and" "or"})
(def special #{"let" "if" "do" "loop" "recur" "block" "break" "as" "trunc" "not" "floor" "ceil" "round" "abs" "sqrt" "exp" "sin" "cos"
               "nan" "nan?" "defer" "on-err"
               "simd-splat" "simd-vec" "simd-lane" "simd-fma" "simd-hadd" "simd-shuffle"
               "defn" "defn-" "defstruct" "defarray" "defmachine" "defenum" "defconst" "use" "ns" "quote"
               "zig-import" "defopaque" "defextern" "defextern-const" "defcomptime" "comptime"
               "addr" "addr-mut" "deref" "ptr-cast" "container-of" "zeroes" "zig-expr"
               "." "with" "array" "array-repeat" "aget" "aget-ref" "aset" "let-mut" "set!" "uninit"
               "some" "if-some" "or-else" "match" "subslice" "len"
               "defgeneric" "empty-buf" "alloc" "free!"
               "defunion" "deferror" "ok" "err" "try!" "for-range"
               "old" "prove!" "consume!"})

(defn fail [code msg n] (throw (ex-info msg {:malm/error code :span (:span n) :from (:from n)})))

(defn opt? [t] (and (vector? t) (= :opt (first t))))
(defn slice? [t] (and (vector? t) (= :slice (first t))))
(defn buf? [t] (and (vector? t) (= :buf (first t))))
(defn vec? [t] (and (vector? t) (= :vec (first t))))
(defn ptr-type? [t] (and (vector? t) (#{:ptr :ptr-mut :c-ptr :c-ptr-mut} (first t))))
(defn tparam? [t] (and (vector? t) (= :tparam (first t))))
(defn cparam? [t] (and (vector? t) (= :cparam (first t))))
(defn inst? [t] (and (vector? t) (= :inst (first t))))

(defn gparam-z
  "The Zig name of parameter p of generic g: m_ names no struct, field or
  public defn takes, and a defn's always ends in its counter."
  [g p]
  (str "m_" (str/replace p #"[^A-Za-z0-9_]" "_") "_" (str/replace g #"[^A-Za-z0-9_]" "_")))

(defn err-union?
  "[:err-union T E]: (! T E), a T or an error of set E."
  [t]
  (and (vector? t) (= :err-union (first t))))

(defn carries-inv?
  "Whether a value of type t holds a struct with an :invariant, in itself, a
  field, an element or a payload. m has :structs, :arrays and :unions by
  type. A generic's instance carries none here: its invariant is checked
  where it is built."
  [m t]
  (letfn [(c? [t]
            (cond (or (opt? t) (err-union? t)) (c? (second t))
                  (contains? (:unions m) t) (some c? (vals (:payload (get (:unions m) t))))
                  (contains? (:structs m) t) (let [s (get (:structs m) t)]
                                               (or (seq (:invariant s)) (some #(c? (nth % 2)) (:fields s))))
                  (contains? (:arrays m) t) (c? (:elem (get (:arrays m) t)))
                  :else false))]
    (boolean (c? t))))

(defn prog-inv-maps
  "A checked program's types as carries-inv? takes them."
  [prog]
  {:structs (:struct-map prog) :arrays (:array-map prog) :unions (:union-map prog)})

(defn tname [t]
  (cond (opt? t) (str "(? " (tname (second t)) ")")
        (slice? t) (str "(slice " (tname (second t)) ")")
        (buf? t) (str "(buf " (tname (second t)) ")")
        (vec? t) (str "(vec " (second t) " " (tname (nth t 2)) ")")
        (ptr-type? t) (str "(" (name (first t)) " " (tname (second t)) ")")
        (or (tparam? t) (cparam? t)) (nth t 2)
        (inst? t) (str "(" (second t) (apply str (map #(str " " (if (integer? %) % (tname %))) (nth t 2))) ")")
        (err-union? t) (str "(! " (tname (second t)) " " (tname (nth t 2)) ")")
        (keyword? t) (if (namespace t) (str (namespace t) "/" (name t)) (name t))
        :else (str t)))

(defn subst
  "t with each generic parameter in binds replaced by its argument."
  [binds t]
  (cond (and (vector? t) (contains? binds t)) (binds t)
        (vector? t) (mapv #(subst binds %) t)
        :else t))

(defn unify
  "binds extended so that pattern p, in the parameters of generic g, is
  type a; nil when it cannot be."
  [g binds p a]
  (cond (and (or (tparam? p) (cparam? p)) (= g (second p)))
        (if (contains? binds p) (when (= (binds p) a) binds) (assoc binds p a))
        (and (vector? p) (vector? a) (= (count p) (count a)))
        (reduce (fn [b [x y]] (or (unify g b x y) (reduced nil))) binds (map vector p a))
        (= p a) binds))

(defn self-inst
  "Generic g's own instance: its struct as seen inside it."
  [gi]
  [:inst (:name gi) (mapv :var (:params gi))])

(defn const-eval
  "The value of a generic's :requires clause with value parameters vals
  ({zig-name value}): integers and booleans only, exact."
  [e vals]
  (case (:op e)
    :lit (:v e)
    :cparam (get vals (:z e))
    :prim (let [a (mapv #(const-eval % vals) (:args e))]
            (case (:f e)
              "and" (every? true? a) "or" (boolean (some true? a)) "not" (not (first a))
              "<" (apply < a) "<=" (apply <= a) ">" (apply > a) ">=" (apply >= a)
              "=" (apply = a) "not=" (apply not= a)
              "+" (apply +' a) "-" (apply -' a) "*" (apply *' a)))))

(defn struct-of
  "The struct a type is, or nil: a defstruct, or a generic's struct with
  its parameters bound to the instance's arguments."
  [ctx t]
  (cond (keyword? t) (get (:structs ctx) t)
        (inst? t) (when-let [gi (get (:generics ctx) (second t))]
                    (when-let [st (:struct gi)]
                      (let [binds (zipmap (map :var (:params gi)) (nth t 2))
                            fields (mapv (fn [[fnm fz fty]] [fnm fz (subst binds fty)]) (:fields st))]
                        (assoc st :ty t :fields fields
                               :field-map (into {} (map (fn [[fnm fz fty]] [fnm {:z fz :ty fty}]) fields))))))))

(defn opaque?
  "A value = cannot compare: a type parameter, a buf (whose elements are
  not its value), or anything holding one."
  [ctx t]
  (cond (or (tparam? t) (buf? t)) true
        (opt? t) (opaque? ctx (second t))
        (get (:arrays ctx) t) (opaque? ctx (:elem (get (:arrays ctx) t)))
        (get (:unions ctx) t) (boolean (some #(and % (opaque? ctx %)) (vals (:payload (get (:unions ctx) t)))))
        :else (boolean (some #(opaque? ctx (nth % 2)) (:fields (struct-of ctx t))))))

(defn error-set?
  "t names a deferror: an error set."
  [ctx t]
  (boolean (:error? (get (:enums ctx) t))))
(def gpu-type-aliases
  {"vec2" [:vec 2 :f32]
   "vec3" [:vec 3 :f32]
   "vec4" [:vec 4 :f32]
   "mat4" [:vec 16 :f32]
   "sampler2d" :sampler2d
   "sampler-ext" :sampler-ext})

(defn gpu-vec? [t] (and (vec? t) (float-type? (nth t 2))))

(defn parse-type-node
  "The type a tag's node names: a type name, (? T), (slice T), (buf T),
  (! T E), a generic's instance (G arg ...), or inside generic G a type
  parameter or G itself (its own instance)."
  [ctx tn n]
  (let [gs (:gscope ctx)]
    (case (:k tn)
      :sym (let [t (keyword (:v tn))
                 gp (when gs (first (filter #(= (:v tn) (:name %)) (:params gs))))]
             (cond (contains? gpu-type-aliases (:v tn)) (gpu-type-aliases (:v tn))
                   (or (int-type? t) (float-type? t) (= t :bool) (= t :cstr) (= t :anyopaque)) t
                   (and gp (= :type (:kind gp))) (:var gp)
                   (and gs (= (:v tn) (:name gs))) (self-inst gs)
                   (and ctx (or (contains? (:structs ctx) t) (contains? (:arrays ctx) t)
                                (contains? (:enums ctx) t) (contains? (:unions ctx) t)
                                (contains? (:opaques ctx) t))) t
                   (get (:generics ctx) (:v tn)) (fail :E206 (str (:v tn) " is generic: name an instance, such as (" (:v tn) " ...)") n)
                   :else (fail :E206 (str "unknown type " (:v tn)) n)))
      :list (let [[h a & more] (:items tn)
                  gi (when (= :sym (:k h)) (get (:generics ctx) (:v h)))]
              (if gi
                (do (when-not (= (count (:params gi)) (count (rest (:items tn))))
                      (fail :E206 (str (:name gi) " takes " (count (:params gi)) " arguments") n))
                    (let [args (mapv (fn [p x]
                                       (if (= :type (:kind p))
                                         (let [t (parse-type-node ctx x n)]
                                           (when (or (opt? t) (slice? t) (err-union? t))
                                             (fail :E206 (str (tname t) " cannot be a type argument: no optional, slice or error union") n))
                                           t)
                                         (let [gp (when (and gs (= :sym (:k x))) (first (filter #(= (:v x) (:name %)) (:params gs))))]
                                           (cond (and gp (= :value (:kind gp)) (= (:ty gp) (:ty p))) (:var gp)
                                                 (and (= :int (:k x)) (nil? (:ty x)))
                                                 (if (fits? (:ty p) (:v x)) (:v x)
                                                     (fail :E201 (str (:v x) " does not fit " (tname (:ty p))) n))
                                                 :else (fail :E206 (str (:name p) " of " (:name gi) " wants an integer literal") n)))))
                                     (:params gi) (rest (:items tn)))
                          pv (into {} (map (fn [p v] (when (= :value (:kind p)) [(:z p) v])) (:params gi) args))]
                      ;; an instance with every value known keeps the generic's :requires
                      (when (every? integer? (vals pv))
                        (doseq [rq (:requires gi)]
                          (when-not (const-eval rq pv)
                            (fail :E231 (str (tname [:inst (:name gi) args]) " breaks " (:name gi) "'s :requires") n))))
                      [:inst (:name gi) args]))
                (cond
                  (and (= :sym (:k h)) (= "!" (:v h)))
                  ;; (! T E): T or void, E a deferror
                  (let [[en & extra] more]
                    (when (or (nil? a) (nil? en) (seq extra))
                      (fail :E206 (str "(! T E) wants a type and an error set: " (r/print-node tn)) n))
                    (let [t (if (and (= :sym (:k a)) (= "void" (:v a))) :void (parse-type-node ctx a n))
                          e (parse-type-node ctx en n)]
                      (when (or (slice? t) (err-union? t))
                        (fail :E206 (str "(! " (tname t) " ...): an error union holds no slice or error union") n))
                      (when-not (error-set? ctx e)
                        (fail :E206 (str "(! T E) wants a deferror for E, not " (tname e)) n))
                      [:err-union t e]))
                  (and (= :sym (:k h)) (= "vec" (:v h)))
                  ;; (vec N T): fixed-width SIMD vector
                  (let [[en & extra] more]
                    (when (or (nil? a) (nil? en) (seq extra)
                              (not= :int (:k a)) (some? (:ty a)) (not (#{2 3 4 8 16 32 64} (:v a))))
                      (fail :E206 (str "(vec N T) wants N in 2..64 (or 3) and a scalar type: " (r/print-node tn)) n))
                    (let [e (parse-type-node ctx en n)]
                      (when-not (or (int-type? e) (float-type? e) (= e :bool))
                        (fail :E206 (str "(vec N T) wants an int, float or bool lane type, not " (tname e)) n))
                      [:vec (:v a) e]))
                  (and (= :sym (:k h)) (#{"ptr" "ptr-mut" "c-ptr" "c-ptr-mut"} (:v h)))
                  (do (when (or (nil? a) (seq more))
                        (fail :E206 (str "(" (:v h) " T) wants one type") n))
                      [(keyword (:v h)) (parse-type-node ctx a n)])
                  :else
                  (do (when (or (nil? a) (seq more) (not= :sym (:k h)) (not (#{"?" "slice" "buf"} (:v h))))
                        (fail :E206 (str "unknown type " (r/print-node tn)) n))
                      (let [e (parse-type-node ctx a n)]
                        (when (or (slice? e) (err-union? e) (and (opt? e) (= "?" (:v h))))
                          (fail :E206 (str "(" (:v h) " " (tname e) "): a slice or error union is inside nothing, an optional in no optional") n))
                        [({"?" :opt "slice" :slice "buf" :buf} (:v h)) e])))))
      (fail :E206 (str "unknown type " (r/print-node tn)) n))))

(defn parse-type
  ([s n] (parse-type nil s n))
  ([ctx s n]
   (parse-type-node ctx (if (str/starts-with? s "(") (first (r/read-form s 0)) {:k :sym :v s}) n)))

(defn no-slice
  "E227 when t is a slice: a slice may not outlive the call it is made in,
  so it is no return value, field, element or payload."
  [t what n]
  (when (slice? t) (fail :E227 (str what " cannot be a slice: a slice lives only in the call that made it") n))
  t)

(defn binarize
  "Reader form n with each (op a b c ...) of + - * as ((op a b) c) ...: Malm's
  arithmetic takes two operands, a constant's may take more."
  [n]
  (if (= :list (:k n))
    (let [[h & args] (map binarize (:items n))]
      (if (and (= :sym (:k h)) (#{"+" "-" "*"} (:v h)) (> (count args) 2))
        (reduce (fn [acc a] (assoc n :items [h acc a]))
                (assoc n :items [h (first args) (second args)])
                (drop 2 args))
        (assoc n :items (vec (cons h args)))))
    n))

(defn fold-const
  "The value of typed constant expression e, of + - * over integer literals
  (a defconst is its literal by now), checked against its type at each step
  as the running program would; n is the form, for errors."
  [e n]
  (case (:op e)
    :lit (if (integer? (:v e)) (:v e) (fail :E220 "a constant expression takes integers" n))
    :prim (if-let [f ({"+" +' "-" -' "*" *'} (:f e))]
            (let [v (apply f (map #(fold-const % n) (:args e)))]
              (when-not (fits? (:ty e) v) (fail :E201 (str v " does not fit " (tname (:ty e))) n))
              v)
            (fail :E220 (str "a constant expression takes + - *, not " (:f e)) n))
    (fail :E220 "a constant expression takes literals, constants and + - *" n)))

(defn zig-ident
  "A Zig identifier for Malm name s, made unique by the counter."
  [ctx s]
  (str (str/replace s #"[^A-Za-z0-9_]" "_") "_" (swap! (:counter ctx) inc)))

(defn zig-field
  "A Zig field identifier for struct field name s (stable within struct)."
  [s]
  (str "f_" (str/replace s #"[^A-Za-z0-9_]" "_")))

(def zig-reserved
  "Names a module's structs, fields and methods cannot take: Zig keywords,
  primitive types and the names every emitted file declares (emit/helpers)."
  #{"addrspace" "align" "allowzero" "and" "anyframe" "anytype" "asm" "break"
    "callconv" "catch" "comptime" "const" "continue" "defer" "else" "enum"
    "errdefer" "error" "export" "extern" "fn" "for" "if" "inline" "linksection"
    "noalias" "noinline" "nosuspend" "opaque" "or" "orelse" "packed" "pub"
    "resume" "return" "struct" "suspend" "switch" "test" "threadlocal" "try"
    "union" "unreachable" "var" "volatile" "while" "bool" "void" "type"
    "anyerror" "anyopaque" "noreturn" "comptime_int" "comptime_float" "isize"
    "usize" "true" "false" "null" "undefined" "f16" "f32" "f64" "f80" "f128"
    "std" "builtin" "safe_mode" "rt" "mneg" "mrem" "mshl" "mshr" "maget" "maset" "msget" "msub" "__alloc"})

(defn public-name
  "The Zig name a module gives Malm name s (dashes become underscores), or
  E226 when Zig code could not use it as is."
  [s n]
  (let [z (str/replace s "-" "_")]
    (when (or (not (re-matches #"[A-Za-z_][A-Za-z0-9_]*" z))
              (zig-reserved z)
              (re-matches #"[iu][0-9]+|c_.*" z)
              (re-matches #"(S|A|m|check|inv|fv)_.*" z))
      (fail :E226 (str s " cannot be a public Zig name in a module") n))
    z))

(defn nil-sym? [n] (and (= :sym (:k n)) (= "nil" (:v n))))

(defn untyped-lit?
  "A literal that takes its type from where it stands: an unsuffixed number,
  an enum or union variant :name, a union value [:variant v], or nil."
  [n]
  (or (and (#{:int :float} (:k n)) (nil? (:ty n))) (#{:kw :vec} (:k n)) (nil-sym? n)))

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
                           st (struct-of ctx (:ty p))]
                       (when-not st (fail :E203 (str ". wants a struct, found " (tname (:ty p))) a))
                       (when-not (= :kw (:k b)) (fail :E221 ". wants a :field keyword" b))
                       (let [fld (get (:field-map st) (:v b))]
                         (when-not fld (fail :E221 (str "struct " (:name st) " has no field :" (:v b)) b))
                         (-> p (update :path conj {:field (:z fld) :struct (:ty p) :ty (:ty fld)}) (assoc :ty (:ty fld)))))
                "aget" (let [p (place ctx env a)
                              ai (get (:arrays ctx) (:ty p))
                              bf (buf? (:ty p))]
                          (when-not (or ai bf) (fail :E203 (str "aget wants an array or a buf, found " (tname (:ty p))) a))
                          (let [idx (nontail ctx env b (when (untyped-lit? b) (if ai :u32 :usize)))
                                el (if ai (:elem ai) (second (:ty p)))]
                            (when-not (int-type? (:ty idx)) (fail :E203 (str "aget index wants an integer, found " (tname (:ty idx))) b))
                            ;; a buf's step has the length the buf has then
                            (-> p (update :path conj (if ai {:idx idx :len (:len ai) :ty el} {:idx idx :buf true :ty el})) (assoc :ty el))))
                (bad)))
      (bad))))

(defn frozen-check
  "Fails when the local named z is borrowed by a live aget-ref name."
  [env z n]
  (when-let [r (get-in env [:frozen z])]
    (fail :E234 (str "cannot write here: " r " borrows an element of it (aget-ref)") n)))

(defn aget-ref-init
  "When init is (aget-ref place i), its typed node and the Zig name of the
  place's root. The place is a local, or (. place :field) of one; the
  name bound is a const pointer to the element, so the root may not be
  written (set! or passed as &mut) while that name is in scope (E234)."
  [ctx env init expected mut?]
  (when (and (= :list (:k init)) (= {:k :sym :v "aget-ref"} (select-keys (first (:items init)) [:k :v])))
    (when mut? (fail :E234 "aget-ref binds a let name, not a let-mut one" init))
    (when-not (= 3 (count (:items init))) (fail :E209 "aget-ref takes 2 arguments" init))
    (let [e (nontail ctx env (update init :items #(assoc (vec %) 0 (assoc (first %) :v "aget"))) expected)
          root (loop [a (:arr e)]
                 (case (:op a)
                   :local (:z a)
                   :field (recur (:e a))
                   (fail :E234 "aget-ref wants an array named by a local or its fields" (second (:items init)))))]
      (when-not (= :aget (:op e)) (fail :E234 "aget-ref wants a fixed array (defarray)" (second (:items init))))
      [{:op :aget-ref :e e :ty (:ty e)} root])))

(defn nontail
  "Infers n outside tail position: it must have a value, and recur may not
  stand in it. A break may, inside a branch (if c (break :b v) x): it leaves
  the expression and the block at once, as Zig's labelled break does."
  [ctx env n expected]
  (let [blocks (get-in env [:tail :blocks])
        ;; a break that reaches a block through here leaves an expression
        env (if blocks
              (assoc env :tail {:blocks (update-vals blocks #(assoc % :crossed true))})
              (dissoc env :tail))
        e (infer ctx env n expected)]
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

(defn branches
  "The results of a form's alternatives, each [env node] in tail position,
  in order. Without an expected type, those that have a type of their own
  go first and give the literals theirs."
  [ctx alts expected]
  (let [order (sort-by #(if (untyped-lit? (second (nth alts %))) 1 0) (range (count alts)))]
    (loop [[i & more] order t expected out {}]
      (if (nil? i)
        (mapv out (range (count alts)))
        (let [[env x] (nth alts i)
              e (infer ctx env x t)]
          (recur more (or t (when (not= :never (:ty e)) (:ty e))) (assoc out i e)))))))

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
                    z (zig-ident ctx (:v s))]
                (if-let [[e root] (aget-ref-init ctx env init t mut?)]
                  [(-> env
                       (assoc-in [:locals (:v s)] {:z z :ty (:ty e) :cptr true})
                       (assoc-in [:frozen root] (:v s)))
                   (conj binds [z (:ty e) e])]
                  (let [e (nontail ctx env init t)]
                    [(assoc-in env [:locals (:v s)] (cond-> {:z z :ty (:ty e)} mut? (assoc :mut true)))
                     (conj binds [z (:ty e) e])]))))
            [env []] (partition 2 (:items v)))))

(defn body
  "A do-like sequence: all but the last are statements."
  [ctx env n forms expected]
  (when (empty? forms) (fail :E208 "empty body" n))
  (let [stmts (mapv #(let [s (nontail ctx env % nil)]
                       (when (err-union? (:ty s))
                         (fail :E233 "an error union is not dropped: try! it or match it" %))
                       (when (error-set? ctx (:ty s))
                         (fail :E233 "an error is not dropped: match it" %))
                       s)
                    (butlast forms))
        ret (infer ctx env (last forms) expected)]
    (if (seq stmts) {:op :do :stmts stmts :ret ret :ty (:ty ret)} ret)))

(defn arity [n k]
  (when-not (= (inc k) (count (:items n)))
    (fail :E209 (str (:v (first (:items n))) " takes " k " argument" (when (not= k 1) "s")) n)))

(defn linear-type?
  "Whether type t is or contains a {:linear true} struct."
  [ctx t]
  (cond (keyword? t) (let [st (get (:structs ctx) t)]
                       (boolean (or (:linear st)
                                    (and st (some #(linear-type? ctx (nth % 2)) (:fields st))))))
        (opt? t) (linear-type? ctx (second t))
        (err-union? t) (linear-type? ctx (second t))
        (get (:arrays ctx) t) (linear-type? ctx (:elem (get (:arrays ctx) t)))
        (get (:unions ctx) t) (boolean (some #(and % (linear-type? ctx %)) (vals (:payload (get (:unions ctx) t)))))
        :else false))

(defn loop-max
  "A loop's :max: an integer literal or a defconst name, so a table's size
  and its loops' bounds share one constant and a module built at two sizes
  (malm verify on small limits, the daemon on real ones) unrolls each to
  its own."
  [ctx mn]
  (let [k (when (= :sym (:k mn)) (get (:consts ctx) (:v mn)))
        v (cond (and (= :int (:k mn)) (nil? (:ty mn))) (:v mn)
                (and k (= :lit (:op k))) (:v k))]
    (when-not (and (integer? v) (<= 1 v 1000000))
      (fail :E220 ":max wants an integer between 1 and 1000000 or a constant name" mn))
    v))

(defn infer-loop-opts [ctx env2 opt-node]
  (let [m (parse-map opt-node #{"max" "bound" "invariant" "variant"})
        mx (when-let [mn (get m "max")] (loop-max ctx mn))
        check-measure (fn [bn lbl]
                        (let [e (nontail ctx (dissoc env2 :tail) bn nil)]
                          (when-not (int-type? (:ty e))
                            (fail :E203 (str lbl " wants an integer expression, found " (tname (:ty e))) bn))
                          ;; ReleaseFast drops the bound, and with it any write in it
                          (when (some #(and (map? %) (#{:set :ref} (:op %))) (tree-seq coll? seq e))
                            (fail :E224 (str lbl " may not set! a variable: fast builds skip it") bn))
                          e))
        bd (when-let [bn (get m "bound")] (check-measure bn ":bound"))
        vr (when-let [vn (get m "variant")] (check-measure vn ":variant"))
        invs (when-let [iv (get m "invariant")]
               (let [es (cond
                          (= :vec (:k iv)) (mapv #(assoc (nontail ctx (dissoc env2 :tail) % :bool) :clause-text (r/print-node %)) (:items iv))
                          (= :map (:k iv)) (vec (for [[k v] (partition 2 (:items iv))]
                                                  (do (when-not (= :kw (:k k)) (fail :E220 ":invariant map keys must be keywords" k))
                                                      (assoc (nontail ctx (dissoc env2 :tail) v :bool) :clause-name (:v k) :clause-text (r/print-node v)))))
                          :else (fail :E220 ":invariant wants a vector or map of boolean expressions" iv))]
                 (doseq [e es]
                   (when (some #(and (map? %) (#{:set :ref} (:op %))) (tree-seq coll? seq e))
                     (fail :E224 ":invariant may not set! a variable: fast builds skip it" iv)))
                 es))]
    {:max mx :bound bd :variant vr :invariant invs}))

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

      (= op "aget-ref") (fail :E234 "aget-ref binds a let name: (let [r (aget-ref a i)] ...)" n)

      (= op "set!")
      (do (arity n 2)
          (let [pl (place ctx env (first args))
                _ (frozen-check env (:root pl) (first args))
                v (nontail ctx env (second args) (:ty pl))]
            (expect n (assoc pl :op :set :v v :ty (:ty v)) expected)))

      (= op "do") (body ctx env n args expected)

      (= op "if")
      (if (and (:shader? env) (= 2 (count args)))
        (let [c (nontail ctx env (first args) :bool)
              a (infer ctx env (second args) nil)]
          {:op :if :c c :a a :b {:op :gpu-noop :ty :void} :ty :void})
        (do (arity n 3)
            (let [c (nontail ctx env (first args) :bool)
                  [a b] (if (or expected (not (untyped-lit? (second args))))
                          (let [a (infer ctx env (second args) expected)]
                            [a (infer ctx env (nth args 2) (or expected (when (not= :never (:ty a)) (:ty a))))])
                          (let [b (infer ctx env (nth args 2) nil)]
                            [(infer ctx env (second args) (when (not= :never (:ty b)) (:ty b))) b]))]
              {:op :if :c c :a a :b b :ty (join n [a b])})))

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
          (:bound opts) (assoc :bound (:bound opts))
          (:variant opts) (assoc :variant (:variant opts))
          (seq (:invariant opts)) (assoc :invariant (:invariant opts))))

      ;; (for-range [i start end] {:max M :invariant [...]} body...): i from start up to end,
      ;; end evaluated once; the body's value is dropped. A counted loop
      ;; needs no :bound (it ends by construction), so it costs nothing per
      ;; iteration; :max M claims end - start <= M, checked once (safe
      ;; builds, the interpreter) and what Z3 unrolls to.
      (= op "for-range")
      (let [[bv & more] args
            _ (when-not (and bv (= :vec (:k bv)) (= 3 (count (:items bv))) (= :sym (:k (first (:items bv)))))
                (fail :E207 "for-range wants [name start end] and a body" n))
            [s lo-n hi-n] (:items bv)
            t (some-> (:tag s) (as-> tg (parse-type ctx tg s)))
            [lo hi] (pair ctx (dissoc env :tail) lo-n hi-n t)
            _ (when-not (int-type? (:ty lo))
                (fail :E203 (str "for-range wants integer bounds, found " (tname (:ty lo))) lo-n))
            [opt-m forms] (if (and (> (count more) 1) (= :map (:k (first more))))
                            [(parse-map (first more) #{"max" "invariant"}) (rest more)]
                            [{} more])
            mx (when-let [mn (get opt-m "max")] (loop-max ctx mn))
            _ (when (empty? forms) (fail :E208 "for-range wants a body" n))
            z (zig-ident ctx (:v s))
            blocks (get-in env [:tail :blocks])
            env2 (cond-> (assoc-in (dissoc env :tail) [:locals (:v s)] {:z z :ty (:ty lo)})
                   blocks (assoc :tail {:blocks (update-vals blocks #(assoc % :crossed true))}))
            invs (when-let [iv (get opt-m "invariant")]
                   (let [es (cond
                              (= :vec (:k iv)) (mapv #(assoc (nontail ctx (dissoc env2 :tail) % :bool) :clause-text (r/print-node %)) (:items iv))
                              (= :map (:k iv)) (vec (for [[k v] (partition 2 (:items iv))]
                                                      (do (when-not (= :kw (:k k)) (fail :E220 ":invariant map keys must be keywords" k))
                                                          (assoc (nontail ctx (dissoc env2 :tail) v :bool) :clause-name (:v k) :clause-text (r/print-node v)))))
                              :else (fail :E220 ":invariant wants a vector or map of boolean expressions" iv))]
                     (doseq [e es]
                       (when (some #(and (map? %) (#{:set :ref} (:op %))) (tree-seq coll? seq e))
                         (fail :E224 ":invariant may not set! a variable: fast builds skip it" iv)))
                     es))
            b (body ctx env2 n forms nil)]
        (when (or (err-union? (:ty b)) (error-set? ctx (:ty b)))
          (fail :E233 "an error union is not dropped: try! it or match it" (last forms)))
        (expect n (cond-> {:op :for :id (swap! (:counter ctx) inc) :z z :lo lo :hi hi :body b :ty :void}
                    mx (assoc :max mx)
                    (seq invs) (assoc :invariant invs))
                expected))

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
        (when-not blk (fail :E214 (str "break outside block " (r/print-node lbl)) n))
        (if (and (nil? @(:ty blk)) (untyped-lit? (second args)))
          (do (swap! (:deferred blk) conj (second args))
              (cond-> {:op :break :label (:z blk) :v nil :ty :never} (:crossed blk) (assoc :escape true)))
          (let [v (nontail ctx env (second args) @(:ty blk))]
            ;; v may hold a break to this same block, which has then typed it
            (if @(:ty blk) (expect n v @(:ty blk)) (reset! (:ty blk) (:ty v)))
            (reset! (:hit blk) true)
            (cond-> {:op :break :label (:z blk) :v v :ty :never} (:crossed blk) (assoc :escape true)))))

      (= op ".")
      (do (arity n 2)
          (let [e (nontail ctx env (first args) nil)
                fk (second args)
                st (struct-of ctx (:ty e))]
            (when-not st (fail :E203 (str ". wants a struct, found " (tname (:ty e))) (first args)))
            (when-not (= :kw (:k fk)) (fail :E221 ". wants a :field keyword" fk))
            (let [fld (get (:field-map st) (:v fk))]
              (when-not fld (fail :E221 (str "struct " (:name st) " has no field :" (:v fk)) fk))
              (expect n {:op :field :e e :struct (:ty e) :field (:v fk) :fz (:z fld) :ty (:ty fld)} expected))))

      (= op "with")
      (do (arity n 3)
          (let [e (nontail ctx env (first args) expected)
                fk (second args)
                st (struct-of ctx (:ty e))]
            (when-not st (fail :E203 (str "with wants a struct, found " (tname (:ty e))) (first args)))
            (when-not (= :kw (:k fk)) (fail :E221 "with wants a :field keyword" fk))
            (let [fld (get (:field-map st) (:v fk))]
              (when-not fld (fail :E221 (str "struct " (:name st) " has no field :" (:v fk)) fk))
              (let [v (nontail ctx env (nth args 2) (:ty fld))]
                (expect n {:op :with :e e :struct (:ty e) :z (:z st) :field (:v fk) :fz (:z fld) :v v :ty (:ty e)} expected)))))

      (= op "array")
      (do (when (< (count args) 2) (fail :E209 "array wants an array type name and its elements" n))
          (when-not (= :sym (:k (first args))) (fail :E206 "array wants an array type name" (first args)))
          (let [at (keyword (:v (first args)))
                ai (get (:arrays ctx) at)
                es (rest args)]
            (when-not ai (fail :E206 (str "unknown array type " (:v (first args))) (first args)))
            (when-not (= (count es) (:len ai))
              (fail :E209 (str (:v (first args)) " wants " (:len ai) " elements, got " (count es)) n))
            (let [vs (mapv #(nontail ctx env % (:elem ai)) es)]
              (expect n {:op :arr-lit :arr at :z (:z ai) :len (:len ai) :elem (:elem ai) :args vs :ty at} expected))))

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
            (when-not (or ai (slice? (:ty a)) (buf? (:ty a)) (= :cstr (:ty a)))
              (fail :E203 (str "aget wants an array, a slice, a buf or a cstr, found " (tname (:ty a))) (first args)))
            (let [idx (nontail ctx env (second args) (when (untyped-lit? (second args)) (if ai :u32 :usize)))]
              (when-not (int-type? (:ty idx)) (fail :E203 (str "aget index wants an integer, found " (tname (:ty idx))) (second args)))
              (expect n (if ai
                          {:op :aget :arr a :idx idx :len (:len ai) :ty (:elem ai)}
                          {:op :sget :arr a :idx idx :ty (if (= :cstr (:ty a)) :u8 (second (:ty a)))})
                      expected))))

      ;; (subslice s lo hi): elements lo up to hi of s, a slice, cstr or an array
      ;; parameter.
      (= op "subslice")
      (do (arity n 3)
          (let [s (first args)
                l (when (= :sym (:k s)) (get-in env [:locals (:v s)]))
                ai (when l (get (:arrays ctx) (:ty l)))
                se (if ai
                     (do (when-not (:param l)
                           (fail :E227 (str "subslice takes an array parameter or a slice, not the local " (:v s)) s))
                         (when (:ptr l)
                           (fail :E227 (str "subslice cannot take " (:v s) ", which the function may set! (&mut)") s))
                         (cond-> {:op :local :z (:z l) :ty (:ty l)} (:cptr l) (assoc :cptr true)))
                     (nontail ctx env s nil))
                _ (when-not (or ai (slice? (:ty se)) (= :cstr (:ty se)))
                    (fail :E203 (str "subslice wants an array parameter, a slice or a cstr, found " (tname (:ty se))) s))
                [lo hi] (mapv (fn [x]
                                (let [e (nontail ctx env x (when (untyped-lit? x) :usize))]
                                  (when-not (int-type? (:ty e)) (fail :E203 (str "subslice bounds want integers, found " (tname (:ty e))) x))
                                  e))
                              (rest args))]
            (expect n {:op :subslice :s se :array? (boolean ai) :lo lo :hi hi
                       :ty [:slice (cond ai (:elem ai) (= :cstr (:ty se)) :u8 :else (second (:ty se)))]} expected)))

      (= op "len")
      (do (arity n 1)
          (let [e (nontail ctx env (first args) nil)]
            (when-not (or (slice? (:ty e)) (buf? (:ty e)) (= :cstr (:ty e)) (get (:arrays ctx) (:ty e)))
              (fail :E203 (str "len wants a slice, a buf or an array, found " (tname (:ty e))) (first args)))
            (expect n {:op :len :e e :ty :usize} expected)))

      (= op "some")
      (do (arity n 1)
          (let [v (nontail ctx env (first args) (when (opt? expected) (second expected)))]
            (when (or (opt? (:ty v)) (slice? (:ty v)))
              (fail :E203 (str "some cannot hold " (tname (:ty v))) (first args)))
            (expect n {:op :some :v v :ty [:opt (:ty v)]} expected)))

      ;; (or-else e fallback): e's value, or fallback (evaluated only then)
      ;; when e is nil
      (= op "or-else")
      (do (arity n 2)
          (let [e (nontail ctx env (first args) (when (and expected (untyped-lit? (first args))) [:opt expected]))]
            (when-not (opt? (:ty e)) (fail :E203 (str "or-else wants an optional, found " (tname (:ty e))) (first args)))
            (let [fb (nontail ctx env (second args) (second (:ty e)))]
              (expect n {:op :or-else :e e :v fb :ty (second (:ty e))} expected))))

      ;; (if-some [x e] then else): then with x bound to e's value, else when
      ;; e is nil
      (= op "if-some")
      (do (arity n 3)
          (let [bv (first args)
                [s init & more] (:items bv)]
            (when-not (and (= :vec (:k bv)) (= :sym (:k s)) init (empty? more))
              (fail :E207 "if-some wants [name optional]" bv))
            (let [e (nontail ctx env init nil)
                  _ (when-not (opt? (:ty e)) (fail :E203 (str "if-some wants an optional, found " (tname (:ty e))) init))
                  z (zig-ident ctx (:v s))
                  env2 (assoc-in env [:locals (:v s)] {:z z :ty (second (:ty e))})
                  [a b] (branches ctx [[env2 (second args)] [env (nth args 2)]] expected)]
              {:op :if-some :z z :e e :a a :b b :ty (join n [a b])})))

      ;; (match e :variant body ...): the body of e's variant; every variant
      ;; once. Over a union or an error union, [:variant x] binds the
      ;; variant's payload to x (:ok's value, :err's error), :variant
      ;; ignores it.
      (= op "match")
      (let [e (nontail ctx env (first args) nil)
            t (:ty e)
            en (get (:enums ctx) t)
            un (get (:unions ctx) t)
            ;; {variant payload-type or nil}, in declaration order
            [kind what vs payload]
            (cond en [:enum (str "enum " (:name en)) (:variants en) {}]
                  un [:union (str "union " (:name un)) (:variants un) (:payload un)]
                  (err-union? t) [:err-union (tname t) ["ok" "err"]
                                  (cond-> {"err" (nth t 2)} (not= :void (second t)) (assoc "ok" (second t)))]
                  :else (fail :E203 (str "match wants an enum, a union or an error union, found " (tname t)) (first args)))
            pairs (partition-all 2 (rest args))
            pat-kw (fn [p] (if (= :vec (:k p)) (first (:items p)) p))]
        (when (odd? (count (rest args))) (fail :E207 "match wants :variant body pairs" n))
        (doseq [[p] pairs
                :let [k (pat-kw p)]]
          (when-not (and k (= :kw (:k k)) (some #{(:v k)} vs))
            (fail :E228 (str what " has no variant " (r/print-node p)) p))
          (when (= :vec (:k p))
            (let [[_ s & more] (:items p)]
              (when-not (and s (= :sym (:k s)) (empty? more))
                (fail :E207 "a match pattern is :variant or [:variant name]" p))
              (when-not (get payload (:v k))
                (fail :E232 (str ":" (:v k) " carries no value to bind") p)))))
        (doseq [[_ ks] (group-by (comp :v pat-kw first) pairs) :when (> (count ks) 1)]
          (fail :E229 (str "match names :" (:v (pat-kw (ffirst ks))) " twice") (first (second ks))))
        (let [missing (remove (set (map (comp :v pat-kw first) pairs)) vs)]
          (when (seq missing) (fail :E229 (str "match misses :" (str/join " :" missing)) n)))
        (let [binds (into {} (for [[p] pairs :when (= :vec (:k p))
                                   :let [s (second (:items p))]]
                               [(:v (pat-kw p)) [(:v s) (zig-ident ctx (:v s))]]))
              bodies (branches ctx (mapv (fn [[p b]]
                                           (let [v (:v (pat-kw p))]
                                             [(if-let [[s z] (binds v)]
                                                (assoc-in env [:locals s] {:z z :ty (get payload v)})
                                                env)
                                              b]))
                                         pairs)
                               expected)]
          {:op :match :kind kind :e e
           :cases (mapv (fn [[p] b] [(:v (pat-kw p)) b]) pairs bodies)
           :binds (into {} (map (fn [[v [_ z]]] [v z]) binds))
           :ty (join n bodies)}))

      ;; (ok v), or (ok) in a (! void E): the success value of the error
      ;; union expected here
      (= op "ok")
      (do (when-not (err-union? expected)
            (fail (if expected :E203 :E202) (str "ok builds an error union: " (if expected (str "expected " (tname expected)) "none is expected here")) n))
          (if (= :void (second expected))
            (do (arity n 0) {:op :ok :v nil :ty expected})
            (do (arity n 1) {:op :ok :v (nontail ctx env (first args) (second expected)) :ty expected})))

      ;; (err :name): the error union expected here, failed with :name
      (= op "err")
      (do (arity n 1)
          (when-not (err-union? expected)
            (fail (if expected :E203 :E202) (str "err builds an error union: " (if expected (str "expected " (tname expected)) "none is expected here")) n))
          {:op :err :v (nontail ctx env (first args) (nth expected 2)) :ty expected})

      ;; (try! e): e's value, or return from the function with e's error; the
      ;; function returns (! T E) for e's E
      (= op "try!")
      (do (arity n 1)
          (let [e (nontail ctx env (first args) nil)
                t (:ty e)
                ret (:ret env)]
            (when-not (err-union? t) (fail :E203 (str "try! wants an error union, found " (tname t)) (first args)))
            (when-not (and (err-union? ret) (= (nth ret 2) (nth t 2)))
              (fail :E203 (str "try! passes " (tname (nth t 2)) " up: the function must return (! T " (tname (nth t 2)) ")") n))
            (expect n {:op :try :e e :ty (second t)} expected)))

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
            (when (= op "as")
              (let [s (:ty e)]
                (when-not (and (or (int-type? t) (float-type? t)) (or (int-type? s) (float-type? s)))
                  (fail :E203 "as converts between number types" n))
                ;; a 64-bit integer goes to f32 through no exact double
                (when (and (= t :f32) (int-type? s) (> (int-bits s) 32))
                  (fail :E203 (str "as f32 takes integers up to 32 bits, not " (tname s) ": go through f64") n))))
            (when (and (= op "trunc") (not (and (int-type? t) (int-type? (:ty e)))))
              (fail :E203 "trunc is between integer types" n))
            (when (and (= op "trunc") (> (int-bits t) (int-bits (:ty e))))
              (fail :E215 (str "trunc cannot widen " (tname (:ty e)) " to " (tname t) ": use as") n))
            (expect n {:op (keyword op) :e e :ty t} expected)))

      (= op "addr")
      (do (arity n 1)
          (let [e (nontail ctx env (first args) nil)]
            (expect n {:op :addr :e e :ty [:ptr (:ty e)]} expected)))

      (= op "addr-mut")
      (do (arity n 1)
          (let [pl (place ctx env (first args))]
            (expect n (assoc pl :op :addr-mut :ty [:ptr-mut (:ty pl)]) expected)))

      (= op "deref")
      (do (arity n 1)
          (let [p (nontail ctx env (first args) nil)]
            (when-not (ptr-type? (:ty p)) (fail :E203 (str "deref wants a pointer, found " (tname (:ty p))) (first args)))
            (expect n {:op :deref :e p :ty (second (:ty p))} expected)))

      (= op "ptr-cast")
      (do (arity n 2)
          (let [t (parse-type-node ctx (first args) (first args))
                p (nontail ctx env (second args) nil)]
            (expect n {:op :ptr-cast :e p :ty t} expected)))

      (= op "container-of")
      (do (arity n 3)
          (let [ot (parse-type-node ctx (first args) (first args))
                st (struct-of ctx ot)
                fk (second args)
                p (nontail ctx env (nth args 2) nil)]
            (when-not st (fail :E203 "container-of wants a struct type" (first args)))
            (when-not (= :kw (:k fk)) (fail :E221 "container-of wants a :field keyword" fk))
            (let [fld (get (:field-map st) (:v fk))]
              (when-not fld (fail :E221 (str "struct " (:name st) " has no field :" (:v fk)) fk))
              (expect n {:op :container-of :owner ot :oz (:z st) :fz (:z fld) :fty (:ty fld) :p p :ty [:ptr-mut ot]} expected))))

      (= op "zeroes")
      (do (arity n 1)
          (let [t (parse-type-node ctx (first args) (first args))]
            (expect n {:op :zeroes :ty t} expected)))

      (= op "zig-expr")
      (do (when (< (count args) 2) (fail :E209 "zig-expr wants a type, a Zig code string, and optional args" n))
          (let [t (if (and (= :sym (:k (first args))) (= "void" (:v (first args)))) :void (parse-type-node ctx (first args) (first args)))
                code-n (second args)
                _ (when-not (= :str (:k code-n)) (fail :E207 "zig-expr wants a string template" code-n))
                targs (mapv #(nontail ctx env % nil) (drop 2 args))]
            (expect n {:op :zig-expr :code (:v code-n) :args targs :ty t} expected)))

      (= op "nan")
      (do (arity n 1)
          (let [t (parse-type-node ctx (first args) (first args))]
            (when-not (float-type? t) (fail :E203 "nan wants f32 or f64" (first args)))
            (expect n {:op :nan :ty t} expected)))

      (= op "nan?")
      (do (arity n 1)
          (let [a (nontail ctx env (first args) nil)]
            (when-not (float-type? (:ty a)) (fail :E203 (str "nan? wants a float, found " (tname (:ty a))) (first args)))
            (expect n {:op :nan? :e a :ty :bool} expected)))

      (= op "defer")
      (do (when (empty? args) (fail :E208 "defer wants at least one form" n))
          (let [b (body ctx (dissoc env :tail) n args nil)]
            (expect n {:op :defer :body b :ty :void} expected)))

      (= op "on-err")
      (do (when (empty? args) (fail :E208 "on-err wants at least one form" n))
          (when-not (err-union? (:ret env)) (fail :E203 "on-err is only allowed in functions returning (! T E)" n))
          (let [b (body ctx (dissoc env :tail) n args nil)]
            (expect n {:op :on-err :body b :ty :void} expected)))

      (= op "old")
      (do (arity n 1)
          (when-not (:in-ensures env)
            (fail :E220 "old is only allowed inside :ensures" n))
          (let [a (first args)
                info (when (= :sym (:k a)) (get (:old-params env) (:v a)))]
            (when-not info
              (fail :E220 "old wants an &mut parameter name" a))
            (expect n {:op :old :z (:orig-z info) :old-z (:z info) :idx (:idx info) :ty (:ty info)} expected)))

      (= op "prove!")
      (let [[lbl pred-n] (case (count args)
                           1 [nil (first args)]
                           2 (do (when-not (= :kw (:k (first args)))
                                   (fail :E220 "prove! label must be a keyword" (first args)))
                                 [(:v (first args)) (second args)])
                           (fail :E209 "prove! takes 1 expression or a :label and 1 expression" n))
            p (nontail ctx (dissoc env :tail) pred-n :bool)]
        (when (some #(and (map? %) (#{:set :ref} (:op %))) (tree-seq coll? seq p))
          (fail :E224 "prove! may not set! a variable: fast builds skip it" pred-n))
        (expect n (cond-> {:op :prove :e p :span (:span n) :ty :void}
                    lbl (assoc :label lbl))
                expected))

      (= op "consume!")
      (do (arity n 1)
          (let [e (nontail ctx (dissoc env :tail) (first args) nil)]
            (expect n {:op :consume :e e :ty :void} expected)))

      (= op "simd-splat")
      (do (arity n 2)
          (let [vt (parse-type-node ctx (first args) (first args))]
            (when-not (vec? vt) (fail :E206 "simd-splat wants a (vec N T) type" (first args)))
            (let [v (nontail ctx env (second args) (nth vt 2))]
              (expect n {:op :simd-splat :n (second vt) :elem (nth vt 2) :v v :ty vt} expected))))

      (= op "simd-vec")
      (do (when (< (count args) 3) (fail :E209 "simd-vec wants a scalar type and 2..64 lane values" n))
          (let [et (parse-type-node ctx (first args) (first args))
                vs (rest args)
                cnt (count vs)]
            (when-not (or (int-type? et) (float-type? et) (= et :bool))
              (fail :E206 "simd-vec lane type must be int, float or bool" (first args)))
            (when-not (#{2 3 4 8 16 32 64} cnt)
              (fail :E209 (str "simd-vec lane count must be 2, 3, 4, 8, 16, 32, or 64, got " cnt) n))
            (let [es (mapv #(nontail ctx env % et) vs)]
              (expect n {:op :simd-vec :n cnt :elem et :args es :ty [:vec cnt et]} expected))))

      (= op "simd-lane")
      (do (arity n 2)
          (let [v (nontail ctx env (first args) nil)
                vt (:ty v)]
            (when-not (vec? vt) (fail :E203 (str "simd-lane wants a (vec N T), found " (tname vt)) (first args)))
            (let [idx (nontail ctx env (second args) (when (untyped-lit? (second args)) :u32))]
              (when-not (int-type? (:ty idx)) (fail :E203 "simd-lane index wants an integer" (second args)))
              (expect n {:op :simd-lane :v v :idx idx :n (second vt) :ty (nth vt 2)} expected))))

      (= op "simd-fma")
      (do (arity n 3)
          (let [a (nontail ctx env (first args) expected)
                vt (:ty a)]
            (when-not (and (vec? vt) (float-type? (nth vt 2)))
              (fail :E203 (str "simd-fma wants a float (vec N T), found " (tname vt)) (first args)))
            (let [b (nontail ctx env (second args) vt)
                  c (nontail ctx env (nth args 2) vt)]
              (expect n {:op :simd-fma :args [a b c] :ty vt} expected))))

      (= op "simd-hadd")
      (do (arity n 1)
          (let [v (nontail ctx env (first args) nil)
                vt (:ty v)]
            (when-not (and (vec? vt) (or (int-type? (nth vt 2)) (float-type? (nth vt 2))))
              (fail :E203 (str "simd-hadd wants a numeric (vec N T), found " (tname vt)) (first args)))
            (expect n {:op :simd-hadd :v v :n (second vt) :ty (nth vt 2)} expected)))

      (= op "simd-shuffle")
      (do (arity n 3)
          (let [a (nontail ctx env (first args) nil)
                vt (:ty a)
                _ (when-not (vec? vt) (fail :E203 (str "simd-shuffle wants a (vec N T), found " (tname vt)) (first args)))
                b (nontail ctx env (second args) vt)
                mv (nth args 2)
                _ (when-not (and (= :vec (:k mv)) (#{2 3 4 8 16 32 64} (count (:items mv))))
                    (fail :E207 "simd-shuffle mask wants a vector of 2..64 integer indices" mv))
                len2 (* 2 (second vt))
                mask (mapv (fn [x]
                             (when-not (and (= :int (:k x)) (nil? (:ty x)) (<= 0 (:v x)) (< (:v x) len2))
                               (fail :E201 (str "simd-shuffle index must be in 0.." (dec len2)) x))
                             (:v x))
                           (:items mv))]
            (expect n {:op :simd-shuffle :a a :b b :n (second vt) :elem (nth vt 2) :mask mask
                       :ty [:vec (count mask) (nth vt 2)]} expected)))

      ;; GPU/dual vector constructors: (vec2 ...), (vec3 ...), (vec4 ...)
      (#{"vec2" "vec3" "vec4"} op)
      (let [dim (case op "vec2" 2 "vec3" 3 "vec4" 4)
            targs (mapv #(nontail ctx env % (when (untyped-lit? %) :f32)) args)]
        (cond
          (and (= 1 (count targs)) (= :f32 (:ty (first targs))))
          (expect n {:op :simd-splat :n dim :elem :f32 :v (first targs) :ty [:vec dim :f32]} expected)
          :else
          (let [lanes (vec (mapcat (fn [a]
                                     (cond (= :f32 (:ty a)) [a]
                                           (and (vec? (:ty a)) (= :f32 (nth (:ty a) 2)))
                                           (mapv (fn [idx] {:op :simd-lane :v a :idx {:op :lit :v idx :ty :u32} :n (second (:ty a)) :ty :f32})
                                                 (range (second (:ty a))))
                                           :else (fail :E203 (str op " wants f32 or vec arguments, found " (tname (:ty a))) n)))
                                   targs))]
            (when-not (= dim (count lanes))
              (fail :E209 (str op " wants " dim " float lanes (or 1 splat), got " (count lanes)) n))
            (expect n {:op :simd-vec :n dim :elem :f32 :args lanes :ty [:vec dim :f32]} expected))))

      ;; GPU vector swizzles: (.x v), (.xy v), (.zw v), (.rgb v), etc.
      (and (str/starts-with? op ".") (> (count op) 1)
           (or (re-matches #"\.[xyzw]{1,4}" op) (re-matches #"\.[rgba]{1,4}" op)))
      (do (arity n 1)
          (let [v (nontail ctx env (first args) nil)
                vt (:ty v)
                _ (when-not (vec? vt) (fail :E203 (str op " swizzle wants a vector, found " (tname vt)) (first args)))
                vlen (second vt)
                et (nth vt 2)
                sw (subs op 1)
                idx-of {\x 0 \y 1 \z 2 \w 3 \r 0 \g 1 \b 2 \a 3}
                idxs (mapv #(idx-of %) sw)]
            (doseq [idx idxs]
              (when (>= idx vlen) (fail :E201 (str op " out of bounds for " (tname vt)) n)))
            (if (= 1 (count idxs))
              (expect n {:op :simd-lane :v v :idx {:op :lit :v (first idxs) :ty :u32} :n vlen :ty et} expected)
              (expect n {:op :simd-shuffle :a v :b v :n vlen :elem et :mask idxs :ty [:vec (count idxs) et]} expected))))

      ;; GPU/dual math intrinsics: dot, length, normalize, clamp, mix, smoothstep, sign
      (= op "dot")
      (do (arity n 2)
          (let [[a b] (pair ctx env (first args) (second args) nil)]
            (when-not (gpu-vec? (:ty a)) (fail :E203 (str "dot wants float vectors, found " (tname (:ty a))) n))
            (expect n {:op :gpu-dot :args [a b] :ty (nth (:ty a) 2)} expected)))

      (= op "length")
      (do (arity n 1)
          (let [v (nontail ctx env (first args) nil)]
            (when-not (gpu-vec? (:ty v)) (fail :E203 (str "length wants a float vector, found " (tname (:ty v))) n))
            (expect n {:op :gpu-length :v v :ty (nth (:ty v) 2)} expected)))

      (= op "normalize")
      (do (arity n 1)
          (let [v (nontail ctx env (first args) expected)]
            (when-not (gpu-vec? (:ty v)) (fail :E203 (str "normalize wants a float vector, found " (tname (:ty v))) n))
            (expect n {:op :gpu-normalize :v v :ty (:ty v)} expected)))

      (= op "sign")
      (do (arity n 1)
          (let [v (nontail ctx env (first args) expected)]
            (when-not (or (float-type? (:ty v)) (gpu-vec? (:ty v)))
              (fail :E203 (str "sign wants float or float vector, found " (tname (:ty v))) n))
            (expect n {:op :gpu-sign :v v :ty (:ty v)} expected)))

      (= op "clamp")
      (do (arity n 3)
          (let [x (nontail ctx env (first args) expected)
                t (:ty x)
                _ (when-not (or (float-type? t) (gpu-vec? t))
                    (fail :E203 (str "clamp wants float or float vector, found " (tname t)) n))
                et (if (vec? t) (nth t 2) t)
                coerce (fn [arg]
                         (let [v (nontail ctx env arg (when (untyped-lit? arg) et))]
                           (cond (= (:ty v) t) v
                                 (and (vec? t) (= (:ty v) et)) {:op :simd-splat :n (second t) :elem et :v v :ty t}
                                 :else (fail :E203 (str "clamp expects " (tname t) " or " (tname et) ", found " (tname (:ty v))) arg))))]
            (expect n {:op :gpu-clamp :args [x (coerce (second args)) (coerce (nth args 2))] :ty t} expected)))

      (= op "mix")
      (do (arity n 3)
          (let [[a b] (pair ctx env (first args) (second args) expected)
                t (:ty a)
                _ (when-not (or (float-type? t) (gpu-vec? t))
                    (fail :E203 (str "mix wants float or float vector, found " (tname t)) n))
                et (if (vec? t) (nth t 2) t)
                k0 (nontail ctx env (nth args 2) (when (untyped-lit? (nth args 2)) et))
                k (cond (= (:ty k0) t) k0
                        (and (vec? t) (= (:ty k0) et)) {:op :simd-splat :n (second t) :elem et :v k0 :ty t}
                        :else (fail :E203 (str "mix factor expects " (tname t) " or " (tname et) ", found " (tname (:ty k0))) (nth args 2)))]
            (expect n {:op :gpu-mix :args [a b k] :ty t} expected)))

      (= op "smoothstep")
      (do (arity n 3)
          (let [e0 (nontail ctx env (first args) :f32)
                e1 (nontail ctx env (second args) :f32)
                x (nontail ctx env (nth args 2) :f32)]
            (expect n {:op :gpu-smoothstep :args [e0 e1 x] :ty :f32} expected)))

      ;; Shader-only GPU ops
      (= op "tex2d")
      (do (when-not (:shader? env) (fail :E220 "tex2d is only allowed inside defshader" n))
          (arity n 2)
          (let [smp (nontail ctx env (first args) nil)
                uv (nontail ctx env (second args) [:vec 2 :f32])]
            (when-not (#{:sampler2d :sampler-ext} (:ty smp))
              (fail :E203 (str "tex2d wants sampler2d or sampler-ext, found " (tname (:ty smp))) (first args)))
            (expect n {:op :gpu-tex2d :sampler smp :uv uv :ty [:vec 4 :f32]} expected)))

      (= op "frag-coord")
      (do (when-not (:shader? env) (fail :E220 "frag-coord is only allowed inside defshader" n))
          (arity n 0)
          (expect n {:op :gpu-frag-coord :ty [:vec 4 :f32]} expected))

      (= op "discard!")
      (do (when-not (:shader? env) (fail :E220 "discard! is only allowed inside defshader" n))
          (arity n 0)
          {:op :gpu-discard :ty :never})

      (= op "return!")
      (do (when-not (:shader? env) (fail :E220 "return! is only allowed inside defshader" n))
          (arity n 0)
          {:op :gpu-return :ty :never})

      (= op "frag-color!")
      (do (when-not (:shader? env) (fail :E220 "frag-color! is only allowed inside defshader" n))
          (arity n 1)
          (let [v (nontail ctx env (first args) [:vec 4 :f32])]
            (expect n {:op :gpu-frag-color :v v :ty :void} expected)))

      (= op "gl-pos!")
      (do (when-not (:shader? env) (fail :E220 "gl-pos! is only allowed inside defshader" n))
          (arity n 1)
          (let [v (nontail ctx env (first args) [:vec 4 :f32])]
            (expect n {:op :gpu-gl-pos :v v :ty :void} expected)))

      (= op "out!")
      (do (when-not (:shader? env) (fail :E220 "out! is only allowed inside defshader" n))
          (arity n 2)
          (let [kn (first args)
                _ (when-not (= :kw (:k kn)) (fail :E220 "out! wants a :varying keyword" kn))
                onm (:v kn)
                oty (get (:shader-outs env) onm)]
            (when-not oty (fail :E221 (str "shader has no :out " onm) kn))
            (let [v (nontail ctx env (second args) oty)]
              (expect n {:op :gpu-out :name (str/replace onm "-" "_") :v v :ty :void} expected))))

      (float-fns op)
      (do (arity n 1)
          (let [a (nontail ctx env (first args) expected)]
            (when-not (or (float-type? (:ty a)) (and (= op "abs") (gpu-vec? (:ty a))))
              (fail :E203 (str op " wants a float, found " (tname (:ty a))) n))
            (expect n {:op :prim :f op :args [a] :ty (:ty a)} expected)))

      ;; Unary negation (- x) for floats and float vectors
      (and (= op "-") (= 1 (count args)))
      (let [a (nontail ctx env (first args) expected)
            t (:ty a)]
        (cond (float-type? t)
              (expect n {:op :prim :f "-" :args [{:op :lit :v 0.0 :ty t} a] :ty t} expected)
              (gpu-vec? t)
              (expect n {:op :prim :f "-" :args [{:op :simd-splat :n (second t) :elem (nth t 2) :v {:op :lit :v 0.0 :ty (nth t 2)} :ty t} a] :ty t} expected)
              :else (fail :E203 (str "unary - wants float or float vector, found " (tname t)) n)))

      (= op "not")
      (do (arity n 1) (expect n {:op :prim :f "not" :args [(nontail ctx env (first args) :bool)] :ty :bool} expected))

      (or (arith op) (compare-ops op) (eq-ops op) (logic op))
      (do (arity n 2)
          (let [want (cond (logic op) :bool (arith op) expected)
                ;; Support vec op scalar and scalar op vec broadcast on float-arith ops
                [a b] (if (and (float-arith op) (not (compare-ops op)))
                        (let [a0 (try (nontail ctx env (first args) (when (untyped-lit? (first args)) (when (float-type? want) want))) (catch clojure.lang.ExceptionInfo _ nil))
                              b0 (try (nontail ctx env (second args) (when (untyped-lit? (second args)) (when (float-type? want) want))) (catch clojure.lang.ExceptionInfo _ nil))]
                          (cond (and a0 b0 (gpu-vec? (:ty a0)) (= (:ty b0) (nth (:ty a0) 2)))
                                [a0 {:op :simd-splat :n (second (:ty a0)) :elem (:ty b0) :v b0 :ty (:ty a0)}]
                                (and a0 b0 (gpu-vec? (:ty b0)) (= (:ty a0) (nth (:ty b0) 2)))
                                [{:op :simd-splat :n (second (:ty b0)) :elem (:ty a0) :v a0 :ty (:ty b0)} b0]
                                :else (pair ctx env (first args) (second args) want)))
                        (pair ctx env (first args) (second args) want))
                t (:ty a)]
            (cond (and (slice? t) (not (and (eq-ops op) (= t [:slice :u8]))))
                  (fail :E203 (str op " cannot compare slices") n)
                  (and (eq-ops op) (opaque? ctx t))
                  (fail :E203 (str op " cannot compare " (tname t) ": it is or holds a type parameter or a buf") n)
                  (err-union? t) (fail :E203 (str op " cannot compare error unions: match them") n)
                  (vec? t)
                  (let [et (nth t 2)]
                    (cond (or (compare-ops op) (logic op))
                          (fail :E203 (str op " does not operate on vectors") n)
                          (and (arith op) (float-type? et) (not (float-arith op)))
                          (fail :E203 (str op " wants integer vectors, found " (tname t)) n)
                          (and (= op "/") (not (float-type? et)))
                          (fail :E203 (str "/ wants float vectors, found " (tname t)) n)
                          (and (arith op) (= et :bool))
                          (fail :E203 (str op " wants numeric vectors, found " (tname t)) n)
                          (and (arith op) (#{"quot" "rem" "shl" "shr"} op))
                          (fail :E203 (str op " is scalar-only, not on " (tname t)) n)))
                  (float-type? t)
                  (when (and (arith op) (not (float-arith op)))
                    (fail :E203 (str op " wants integers, found " (tname t)) n))
                  (= op "/") (fail :E203 (str "/ wants floats, found " (tname t) ": use quot") n)
                  (and (or (arith op) (compare-ops op)) (not (int-type? t)))
                  (fail :E203 (str op " wants integers, found " (tname t)) n))
            (expect n {:op :prim :f op :args [a b] :ty (if (arith op) t :bool)} expected)))

      ;; (empty-buf T): a buf of no elements; it takes no memory, so it
      ;; needs no allocator and freeing it does nothing
      (= op "empty-buf")
      (do (arity n 1)
          (expect n {:op :empty-buf :ty [:buf (parse-type-node ctx (first args) (first args))]} expected))

      ;; (alloc T n): a buf of n elements not set yet, or nil when the
      ;; allocator has no memory for them. Only an ^:alloc defn has one (E230).
      (= op "alloc")
      (do (arity n 2)
          (when-not (:alloc env) (fail :E230 "alloc needs an allocator: mark the defn ^:alloc" n))
          (let [t (parse-type-node ctx (first args) (first args))
                k (nontail ctx env (second args) :usize)]
            (expect n {:op :alloc :elem t :n k :ty [:opt [:buf t]]} expected)))

      ;; (free! b): gives b's elements back to the allocator. Reading or
      ;; freeing them again after is undefined behaviour (malm.interp traps
      ;; :freed, Zig does not check).
      (= op "free!")
      (do (arity n 1)
          (when-not (:alloc env) (fail :E230 "free! needs an allocator: mark the defn ^:alloc" n))
          (let [b (nontail ctx env (first args) nil)]
            (when-not (buf? (:ty b)) (fail :E203 (str "free! wants a buf, found " (tname (:ty b))) (first args)))
            (expect n {:op :free :e b :ty :void} expected)))

      (special op) (fail :E216 (str op " is not allowed here") n)

      (or (get (:structs ctx) (keyword op)) (= op (:name (:gscope ctx))))
      (let [st (or (get (:structs ctx) (keyword op)) (struct-of ctx (self-inst (:gscope ctx))))]
        (when-not (= (count args) (count (:fields st)))
          (fail :E209 (str op " takes " (count (:fields st)) " arguments") n))
        (expect n {:op :struct-lit :struct (:ty st) :z (:z st)
                   :fields (mapv first (:fields st))
                   :fzs (mapv second (:fields st))
                   :args (mapv #(nontail ctx env %1 (nth %2 2)) args (:fields st))
                   :ty (:ty st)} expected))

      :else
      (let [[gname fname] (when (str/includes? op "/") (str/split op #"/" 2))
            ;; Imported module fns live in env [:fns]; generic G/f lives in [:generics gname :fns fname]
            f (or (get-in env [:fns op])
                  (when gname
                    (let [gf (get-in ctx [:generics gname :fns fname])] (when-not (:private gf) gf))))]
        (when-not f (fail :E301 (str "unknown function " op) n))
        (when-not (= (count args) (count (:params f)))
          (fail :E209 (str op " takes " (count (:params f)) " arguments") n))
        (when (and (:alloc f) (not (:alloc env)))
          (fail :E230 (str op " allocates: mark the calling defn ^:alloc") n))
        (let [refs (or (:refs f) #{})
              crefs (or (:crefs f) #{})
              g (:generic f)
              gi (when g (get (:generics ctx) g))
              unbound (fn [b t] (remove #(contains? b %) (filter #(and (or (tparam? %) (cparam? %)) (= g (second %))) (tree-seq vector? seq t))))
              b0 (or (when (and g expected (not (#{:void :never} (:ret f)))) (unify g {} (:ret f) expected)) {})
              arg1 (fn [b i a t]
                     (cond
                       (refs i)
                       (let [l (when (= :sym (:k a)) (get-in env [:locals (:v a)]))]
                         (when-not (and l (:mut l))
                           (fail :E225 (str op " borrows argument " (inc i) " as &mut: pass a let-mut name") a))
                         (frozen-check env (:z l) a)
                         (let [b2 (if g (unify g b t (:ty l)) (when (= t (:ty l)) b))]
                           (when-not b2 (fail :E203 (str "expected " (tname (subst b t)) ", found " (tname (:ty l))) a))
                           [b2 (cond-> {:op :ref :z (:z l) :ty (:ty l)} (:ptr l) (assoc :ptr true))]))
                       (crefs i)
                       (let [e (if-not g
                                 (nontail ctx env a t)
                                 (let [e (nontail ctx env a (when (empty? (unbound b t)) (subst b t)))]
                                   e))
                             b2 (if g (unify g b t (:ty e)) b)]
                         (when-not b2 (fail :E203 (str "expected " (tname (subst b t)) ", found " (tname (:ty e))) a))
                         [b2 {:op :cref :e e :ty (:ty e)}])
                       :else
                       (if-not g
                         [b (nontail ctx env a t)]
                         (let [e (nontail ctx env a (when (empty? (unbound b t)) (subst b t)))
                               b2 (unify g b t (:ty e))]
                           (when-not b2 (fail :E203 (str "expected " (tname (subst b t)) ", found " (tname (:ty e))) a))
                           [b2 e]))))
              [binds pre] (reduce (fn [[b pre] [i a t]]
                                    (if (and g (not (refs i)) (not (crefs i)) (untyped-lit? a) (seq (unbound b t)))
                                      [b pre]
                                      (let [[b2 e] (arg1 b i a t)] [b2 (assoc pre i e)])))
                                  [b0 {}] (map vector (range) args (:params f)))
              _ (when g
                  (when-let [us (seq (unbound binds (mapv :var (:params gi))))]
                    (fail :E241 (str op ": cannot tell " (str/join ", " (map #(nth % 2) us)) " of " g
                                     " here: tag the binding with its type, as ^" (tname (self-inst gi)))
                          n)))
              targs (mapv (fn [i a t] (or (pre i) (nontail ctx env a (subst binds t))))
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
          (expect n (cond-> {:op :call :fn (:z f) :name op :args targs :ty (subst binds (:ret f))
                             ;; struct invariants hold at calls: an argument
                             ;; made while a let-mut variable or &mut parameter
                             ;; is in scope may hold one mid-update, so it is
                             ;; checked before the call
                             :inv-args (if (some :mut (vals (:locals env)))
                                         (set (keep-indexed (fn [i a] (when (carries-inv? ctx (:ty a)) i)) targs))
                                         #{})}
                      (:zig-fn f) (assoc :zig-fn (:zig-fn f))
                      (:alloc f) (assoc :alloc true)
                      g (assoc :owner (subst binds (self-inst gi))
                               :cbind (vec (for [p (:params gi) :when (= :value (:kind p))]
                                             [(:z p) (subst binds (:var p))]))))
                  expected))))))

(defn union-value
  "The value of union un that items [:variant] or [:variant v] name."
  [ctx env n un items expected]
  (let [[k v & more] items
        vn (when (= :kw (:k k)) (:v k))]
    (when-not (and vn (contains? (:vz un) vn))
      (fail :E228 (str "union " (:name un) " has no variant " (r/print-node (or k n))) n))
    (let [pt (get (:payload un) vn)]
      (cond (seq more) (fail :E209 (str "[:" vn " ...] takes one value") n)
            (and pt (nil? v)) (fail :E232 (str ":" vn " carries a " (tname pt) ": write [:" vn " value]") n)
            (and (nil? pt) v) (fail :E232 (str ":" vn " carries no value") n)
            pt {:op :union-val :v (nontail ctx env v pt) :vz (get (:vz un) vn) :tag vn :z (:z un) :ty expected}
            :else {:op :union-lit :vz (get (:vz un) vn) :tag vn :z (:z un) :ty expected}))))

(defn infer
  "The typed node for n; checked against expected when it is given."
  [ctx env n expected]
  (case (:k n)
    :float (let [t (or (:ty n) expected)]
             (cond (nil? t) (fail :E202 "a float here needs a type: add a suffix such as 1.5f32" n)
                   (not (float-type? t)) (fail :E203 (str "expected " (tname t) ", found a float") n)
                   :else
                   ;; the value nearest the decimal, as Zig takes 0.05 for an
                   ;; f32 (Java's parseFloat rounds once, from the text)
                   (let [v (if (= t :f32) (f32-literal (:text n)) (double (:v n)))]
                     (when (nil? v)
                       (fail :E201 (str (:text n) " lies halfway between two f32s: write the one you mean") n))
                     (when (infinite? v)
                       (fail :E201 (str (:text n) " is past the largest " (tname t)) n))
                     (expect n {:op :lit :v v :ty t} expected))))
    :int (let [t (or (:ty n) expected)]
           (cond (nil? t) (fail :E202 "an integer here needs a type: add a suffix such as 1i32" n)
                 ;; an unsuffixed integer where a float is expected is that float
                 (and (nil? (:ty n)) (float-type? t))
                 (if (float-fits? t (double (:v n)))
                   (expect n {:op :lit :v (double (:v n)) :ty t} expected)
                   (fail :E201 (str (:v n) " is not exactly an " (tname t)) n))
                 (not (int-type? t)) (fail :E203 (str "expected " (tname t) ", found an integer") n)
                 (not (fits? t (:v n))) (fail :E201 (str (:v n) " does not fit " (tname t)) n)
                 :else (expect n {:op :lit :v (:v n) :ty t} expected)))
    :bool (expect n {:op :lit :v (:v n) :ty :bool} expected)
    :str (if (= expected [:slice :u8])
           {:op :str-lit :v (:v n) :ty [:slice :u8]}
           (expect n {:op :str-lit :v (:v n) :ty :cstr} expected))
    ;; :variant is a value of the enum expected here, or a union's variant
    ;; with no payload
    :kw (let [en (get (:enums ctx) expected)
              un (get (:unions ctx) expected)]
          (cond (nil? expected) (fail :E202 (str "an enum variant here needs a type: " (r/print-node n)) n)
                un (union-value ctx env n un [n] expected)
                (nil? en) (fail :E203 (str "expected " (tname expected) ", found " (r/print-node n)) n)
                (not (contains? (:vz en) (:v n))) (fail :E228 (str "enum " (:name en) " has no variant " (r/print-node n)) n)
                :else {:op :enum-lit :v (:v n) :vz (get (:vz en) (:v n)) :z (:z en) :ty expected}))
    :sym (let [l (get-in env [:locals (:v n)])
               k (get (:consts ctx) (:v n))
               gp (when-let [gs (:gscope ctx)] (first (filter #(and (= :value (:kind %)) (= (:v n) (:name %))) (:params gs))))]
           (cond l (expect n (cond-> {:op :local :z (:z l) :ty (:ty l)}
                               (:ptr l) (assoc :ptr true)
                               (:cptr l) (assoc :cptr true)) expected)
                 ;; a generic's value parameter: its value in this instance
                 gp (expect n {:op :cparam :z (:z gp) :ty (:ty gp)} expected)
                 ;; a defconst is its value
                 k (expect n k expected)
                 (= "nil" (:v n))
                 (cond (nil? expected) (fail :E202 "nil here needs a type: an optional" n)
                       (not (opt? expected)) (fail :E203 (str "expected " (tname expected) ", found nil") n)
                       :else {:op :none :ty expected})
                 :else (fail :E302 (str "unknown name " (:v n)) n)))
    :list (infer-list ctx env n expected)
    ;; [:variant v]: a value of the union expected here
    :vec (let [un (get (:unions ctx) expected)]
           (cond (nil? expected) (fail :E202 (str "a union value here needs a type: " (r/print-node n)) n)
                 (nil? un) (fail :E203 (str "expected " (tname expected) ", found " (r/print-node n)) n)
                 :else (union-value ctx env n un (:items n) expected)))
    (fail :E216 (str "a " (name (:k n)) " is not an expression") n)))

(defn const-default?
  "e is a value a Zig struct field default can be: a literal, a variant,
  nil, (uninit A), (empty-buf T), or an array or struct of such (no struct invariant to
  check at run time)."
  [e]
  (case (:op e)
    (:lit :str-lit :nan :zeroes :enum-lit :union-lit :none :uninit :empty-buf) true
    :arr-repeat (const-default? (:v e))
    :arr-lit (every? const-default? (:args e))
    :simd-splat (const-default? (:v e))
    :simd-vec (every? const-default? (:args e))
    :struct-lit (every? const-default? (:args e))
    false))

(defn check-bool-vec [ctx env vnode label]
  (cond
    (= :vec (:k vnode))
    (mapv #(assoc (nontail ctx env % :bool) :clause-text (r/print-node %) :span (:span %)) (:items vnode))
    (= :map (:k vnode))
    (vec (for [[k v] (partition 2 (:items vnode))]
           (do (when-not (= :kw (:k k)) (fail :E220 (str label " map keys must be keywords") k))
               (assoc (nontail ctx env v :bool) :clause-name (:v k) :clause-text (r/print-node v) :span (:span v)))))
    :else
    (fail :E220 (str label " wants a vector or map of boolean expressions") vnode)))

(defn register-type-shell [ctx n]
  (let [[h nm & more] (:items n)
        op (when (= :sym (:k h)) (:v h))]
    (case op
      "defstruct"
      (do (when-not (= :sym (:k nm)) (fail :E207 "defstruct wants a name" n))
          (let [[fvec opt & extra] more]
            (when (or (nil? fvec) (not= :vec (:k fvec)) (seq extra))
              (fail :E207 "defstruct wants [fields] and optional {:invariant [...] :defaults {...} :methods {...}}" n))
            (when (and opt (not= :map (:k opt)))
              (fail :E220 "defstruct options must be a map" opt))
            (doseq [f (:items fvec)]
              (when-not (and (= :sym (:k f)) (:tag f)) (fail :E204 "struct fields want ^Type name" f)))
            (doseq [[_ fs] (group-by :v (:items fvec)) :when (> (count fs) 1)]
              (fail :E219 (str "field " (:v (first fs)) " named twice") (second fs)))
            {:kind :struct :name (:v nm) :ty (keyword (:v nm))
             ;; a module's struct is public under its own name
             :z (if (:module? ctx) (public-name (:v nm) nm) (str "S_" (zig-ident ctx (:v nm))))
             :fvec fvec :opt opt :node n}))
      ("defenum" "deferror")
      ;; (defenum Name [:a ...]), (defenum Name u8 [:a ...]) with an integer
      ;; backing type, and (deferror Name [:a ...]): an error set, an enum
      ;; to Malm that (! T Name) fails with
      (let [backing-n (when (and (= op "defenum") (= :sym (:k (first more)))) (first more))
            [vv & extra] (if backing-n (rest more) more)
            backing (when backing-n
                      (let [b (keyword (:v backing-n))]
                        (when-not (int-type? b) (fail :E206 (str "an enum's backing type is an integer type, not " (:v backing-n)) backing-n))
                        b))]
        (when-not (and (= :sym (:k nm)) vv (= :vec (:k vv)) (seq (:items vv)) (empty? extra)
                       (every? #(= :kw (:k %)) (:items vv)))
          (fail :E207 (str op " wants (" op " Name " (when (= op "defenum") "[u8] ") "[:variant ...])") n))
        (doseq [[_ ks] (group-by :v (:items vv)) :when (> (count ks) 1)]
          (fail :E219 (str "variant :" (:v (first ks)) " named twice") (second ks)))
        (when (and backing (not (fits? backing (dec (count (:items vv))))))
          (fail :E201 (str (count (:items vv)) " variants do not fit " (name backing)) backing-n))
        (let [vs (mapv :v (:items vv))]
          (cond-> {:kind :enum :name (:v nm) :ty (keyword (:v nm))
                   :z (if (:module? ctx) (public-name (:v nm) nm) (str "E_" (zig-ident ctx (:v nm))))
                   :variants vs
                   ;; a module's variants are Zig names too; a program's are quoted
                   :vz (into {} (map (fn [v k] [v (if (:module? ctx) (public-name v k) (str "@\"" v "\""))]) vs (:items vv)))
                   :node n}
            backing (assoc :backing backing)
            (= op "deferror") (assoc :error? true))))
      "defunion"
      ;; (defunion Name [:a] [:b T] ...): a tagged union, each variant with
      ;; no payload or one of type T (resolved in pass 2)
      (let [vecs more]
        (when-not (and (= :sym (:k nm)) (seq vecs)
                       (every? #(and (= :vec (:k %)) (<= 1 (count (:items %)) 2) (= :kw (:k (first (:items %))))) vecs))
          (fail :E207 "defunion wants (defunion Name [:variant] [:variant Type] ...)" n))
        (doseq [[_ ks] (group-by (comp :v first :items) vecs) :when (> (count ks) 1)]
          (fail :E219 (str "variant :" (:v (first (:items (first ks)))) " named twice") (second ks)))
        (doseq [v vecs :let [t (second (:items v))] :when t]
          (when-not (r/type-text t) (fail :E206 "a union payload wants a type" t)))
        (let [ks (mapv (comp first :items) vecs)
              vs (mapv :v ks)]
          {:kind :union :name (:v nm) :ty (keyword (:v nm))
           :z (if (:module? ctx) (public-name (:v nm) nm) (str "U_" (zig-ident ctx (:v nm))))
           :variants vs
           :vz (into {} (map (fn [v k] [v (if (:module? ctx) (public-name v k) (str "@\"" v "\""))]) vs ks))
           :payload-nodes (into {} (keep (fn [v] (when-let [t (second (:items v))] [(:v (first (:items v))) t])) vecs))
           :node n}))
      "defgeneric"
      (let [[pv & body] more]
        (when-not (and (= :sym (:k nm)) pv (= :vec (:k pv)) (seq (:items pv)) (every? #(= :sym (:k %)) (:items pv)))
          (fail :E207 "defgeneric wants (defgeneric Name [T ^usize n ...] {:requires [...]} (defstruct Name ...) defn ...)" n))
        (doseq [[_ ps] (group-by :v (:items pv)) :when (> (count ps) 1)]
          (fail :E219 (str "parameter " (:v (first ps)) " named twice") (second ps)))
        (let [g (:v nm)
              ;; T: a type; ^usize n: a value Zig knows at compile time
              params (mapv (fn [p]
                             (if-let [tg (:tag p)]
                               (let [t (keyword tg)]
                                 (when-not (int-type? t) (fail :E204 "a value parameter wants an integer type" p))
                                 {:name (:v p) :kind :value :ty t :var [:cparam g (:v p)] :z (gparam-z g (:v p))})
                               {:name (:v p) :kind :type :var [:tparam g (:v p)] :z (gparam-z g (:v p))}))
                           (:items pv))
              [opt forms] (if (= :map (:k (first body))) [(first body) (rest body)] [nil body])]
          {:kind :generic :name g
           :z (if (:module? ctx) (public-name g nm) (str "G_" (zig-ident ctx g)))
           :params params :opt opt :forms (vec forms) :node n}))
      "defarray"
      (do (when-not (and (= 2 (count more)) (= :sym (:k nm)))
            (fail :E207 "defarray wants (defarray Name Len ElemType)" n))
          (let [[len-n elem-n] more]
            (when-not (or (and (= :int (:k len-n)) (nil? (:ty len-n)) (<= 1 (:v len-n) 1048576))
                          (= :sym (:k len-n)))
              (fail :E207 "defarray length wants an integer between 1 and 1048576 or a constant name" len-n))
            (when-not (r/type-text elem-n)
              (fail :E206 "defarray element wants a type" elem-n))
            {:kind :array :name (:v nm) :ty (keyword (:v nm))
             :z (if (:module? ctx) (public-name (:v nm) nm) (str "A_" (zig-ident ctx (:v nm))))
             :len (when (= :int (:k len-n)) (:v len-n)) :len-node len-n :elem-node elem-n :node n}))
      nil)))

(defn check-type-cycles [structs arrays unions]
  (let [inner (fn inner [t] (cond (opt? t) (inner (second t)) (err-union? t) (inner (second t)) :else t))
        deps (fn [t]
               (cond (contains? structs t) (mapv #(inner (nth % 2)) (:fields (structs t)))
                     (contains? arrays t) [(inner (:elem (arrays t)))]
                     (contains? unions t) (mapv inner (vals (:payload (unions t))))
                     :else []))]
    (letfn [(visit [t path node]
              (when (contains? path t)
                (fail :E222 (str "cyclic value type " (tname t)) node))
              (doseq [d (deps t)]
                (when (or (contains? structs d) (contains? arrays d) (contains? unions d))
                  (visit d (conj path t) node))))]
      (doseq [[t st] structs] (visit t #{} (:node st)))
      (doseq [[t ar] arrays] (visit t #{} (:node ar)))
      (doseq [[t un] unions] (visit t #{} (:node un))))))

(defn signature [ctx n]
  (let [[h nm params & body] (:items n)]
    (when-not (#{"defn" "defn-"} (:v h)) (fail :E217 "top level wants defn, defn-, defstruct, defarray, defenum, defconst, defgeneric, defmachine or defmacro" n))
    (when-not (and (= :sym (:k nm)) (:tag nm)) (fail :E204 "defn wants ^ReturnType name" n))
    (when-not (= :vec (:k params)) (fail :E207 "defn wants a parameter vector" n))
    (when (empty? body) (fail :E208 "empty body" n))
    (doseq [p (:items params)]
      (when-not (and (= :sym (:k p)) (:tag p)) (fail :E204 "parameters want ^Type name" p)))
    (doseq [[_ ps] (group-by :v (:items params)) :when (> (count ps) 1)]
      (fail :E219 (str "parameter " (:v (first ps)) " named twice") (second ps)))
    (doseq [fl (:flags nm) :when (not (#{"alloc" "cc/c" "verify-pbt" "dual" "opaque" "total"} fl))]
      (fail :E220 (str "unknown flag ^:" fl ": a defn takes ^:alloc, ^:cc/c, ^:verify-pbt, ^:dual, ^:opaque or ^:total") nm))
    (when (and (some #{"total"} (:flags nm)) (some #{"alloc"} (:flags nm)))
      (fail :E235 "a ^:total function may not also be ^:alloc" nm))
    (let [refs (set (keep-indexed (fn [i p] (when (re-matches #"\(&mut .+\)" (:tag p)) i)) (:items params)))
          crefs (set (keep-indexed (fn [i p] (when (re-matches #"\(& .+\)" (:tag p)) i)) (:items params)))]
      {:name (:v nm) :z (str "m_" (zig-ident ctx (:v nm)))
       ;; ^:alloc: it takes the caller's allocator, so it may alloc and free!
       :alloc (boolean (some #{"alloc"} (:flags nm)))
       :cc-c (boolean (some #{"cc/c"} (:flags nm)))
       :verify-pbt (boolean (some #{"verify-pbt"} (:flags nm)))
       :dual (boolean (some #{"dual"} (:flags nm)))
       :opaque (boolean (some #{"opaque"} (:flags nm)))
       :total (boolean (some #{"total"} (:flags nm)))
       :private (= "defn-" (:v h))
       ;; a module's defn is public under its Zig name; defn- is not
       :pub (when (and (:module? ctx) (= "defn" (:v h))) (public-name (:v nm) nm))
       :ret (if (= "void" (:tag nm)) :void (no-slice (parse-type ctx (:tag nm) nm) "a return value" nm))
       ;; ^(&mut T) p: *T; ^(& T) p: *const T
       :params (mapv (fn [i p]
                       (cond
                         (refs i)
                         (let [t (second (re-matches #"\(&mut (.+)\)" (:tag p)))]
                           (no-slice (parse-type ctx t p) "an &mut parameter" p))
                         (crefs i)
                         (let [t (second (re-matches #"\(& (.+)\)" (:tag p)))]
                           (parse-type ctx t p))
                         :else
                         (parse-type ctx (:tag p) p)))
                     (range) (:items params))
       :refs refs
       :crefs crefs
       :node n})))

(defn check-tags
  "A type tag stands only on a defn's name/params, defstruct fields, and
  let/loop binding names; anywhere else it is E218."
  [n ok?]
  (when (:flags n)
    (fail :E218 (str "^:" (first (:flags n)) " belongs on a defn name") n))
  (when (and (:tag n) (not ok?))
    (fail :E218 (str "a type tag belongs on a defn name, parameter or binding name, not here: write (as " (:tag n) " x) to convert") n))
  (let [h (when (= :list (:k n)) (:v (first (:items n))))
        binds? (#{"let" "let-mut" "loop"} h)
        for? (= "for-range" h)]
    (doseq [[i c] (map-indexed vector (:items n))]
      (if (and (or binds? for?) (= i 1) (= :vec (:k c)))
        (do (check-tags (dissoc c :items) false)
            (doseq [[j x] (map-indexed vector (:items c))]
              (check-tags x (if for? (zero? j) (even? j)))))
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
    (let [m (parse-map opt #{"state" "init" "invariant" "actions" "domains" "abstract-floats"})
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
                              (when-not (and f (= [st-ty] (:params f)) (= :bool (:ret f)) (empty? (:refs f)))
                                (fail :E203 (str "defmachine :invariant must take " (tname st-ty) " and return bool") in))
                              (:v in)))
                          inv-nodes)
          _ (when-not (= :map (:k acts-n)) (fail :E220 ":actions must be a map of :name fn" acts-n))
          actions (mapv (fn [[kn fn-n]]
                          (when-not (= :kw (:k kn)) (fail :E220 "action keys must be keywords" kn))
                          (let [f (get fns (:v fn-n))
                                mut? (boolean (and f (contains? (:refs f) 0)))
                                other-refs (when f (disj (:refs f) 0))]
                            (when-not (and f (seq (:params f)) (= st-ty (first (:params f)))
                                           (empty? other-refs)
                                           (or mut? (= st-ty (:ret f))))
                              (fail :E203 (str "action " (:v fn-n) " must take " (tname st-ty) " (or &mut " (tname st-ty) ") first and return " (tname st-ty) " if by value") fn-n))
                            {:action (:v kn) :fn (:v fn-n) :param-tys (vec (rest (:params f)))
                             :mut? mut? :ret-ty (:ret f)}))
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
                                                  (:items vn))]))))
          abs-floats (boolean (when-let [af (get m "abstract-floats")] (:v af)))]
      {:name (:v nm) :state st-ty :init (:v init-n) :invariants inv-names :actions actions
       :domains (or domains {}) :abstract-floats abs-floats :node n})))

(defn resolve-fields
  "A struct shell's fields as [name zig-name type], each type resolved in ctx."
  [ctx sh]
  (let [module? (:module? ctx)]
    (mapv (fn [f]
            (let [fz (if module? (public-name (:v f) f) (zig-field (:v f)))]
              ;; the invariant check binds each field as a local
              ;; of its own name, which may not shadow a struct
              (when (and module? (contains? (:structs ctx) (keyword fz)))
                (fail :E226 (str (:v f) " cannot be a field: a struct has that name") f))
              [(:v f) fz (no-slice (parse-type ctx (:tag f) f) "a field" f)]))
          (:items (:fvec sh)))))

(defn check-struct-opts
  "Pass 3 for one struct: its :invariant, :defaults and :methods, with fns
  in scope. A generic's struct takes no :methods: its defns are its methods."
  [ctx fns st allowed]
  (if-let [opt (:opt st)]
    (let [m (parse-map opt allowed)
          env {:fns fns
               :locals (into {} (map (fn [[fnm fz fty]] [fnm {:z fz :ty fty}]) (:fields st)))}
          invs (if-let [iv (get m "invariant")] (check-bool-vec ctx env iv ":invariant") [])
          ;; :defaults {:field literal}: what Zig code that builds the
          ;; struct with .{ ... } gets for a field it leaves out.
          ;; Malm's own (Name a b ...) gives every field.
          defaults (when-let [dn (get m "defaults")]
                     (when-not (= :map (:k dn)) (fail :E220 ":defaults wants a map of :field value" dn))
                     (vec (for [[kn vn] (partition 2 (:items dn))]
                            (let [fld (when (= :kw (:k kn)) (get (:field-map st) (:v kn)))]
                              (when-not fld (fail :E221 (str "struct " (:name st) " has no field " (r/print-node kn)) kn))
                              (let [e (nontail ctx {:fns fns :locals {}} vn (:ty fld))]
                                (when-not (const-default? e)
                                  (fail :E220 "a default is a literal, (uninit A), (empty-buf T), or (array-repeat A d) or (S d ...) of such" vn))
                                [(:z fld) e])))))
          ;; :methods {:name fn}: Zig code calls fn as s.name(...) or
          ;; Name.name(...), as it would a method of a Zig struct
          methods (when-let [mn (get m "methods")]
                    (when-not (= :map (:k mn)) (fail :E220 ":methods wants a map of :name fn" mn))
                    (vec (for [[kn fnn] (partition 2 (:items mn))]
                           (do (when-not (= :kw (:k kn)) (fail :E220 "method names are keywords" kn))
                               (let [z (public-name (:v kn) kn)
                                     f (when (= :sym (:k fnn)) (get fns (:v fnn)))]
                                 (when (some #(or (= z (second %)) (= (:v kn) (first %))) (:fields st))
                                   (fail :E226 (str "method " (:v kn) " has a field's name") kn))
                                 (when-not f (fail :E301 (str "unknown function " (r/print-node fnn)) fnn))
                                 [z (:z f)])))))]
      (assoc st :invariant invs :defaults defaults :methods methods
             :extern (boolean (when-let [en (get m "extern")] (:v en)))
             :linear (boolean (when-let [ln (get m "linear")] (:v ln)))))
    (assoc st :invariant [])))

(defn- check-linear-body
  "Tracks consumption of {:linear true} local bindings (z -> display-name).
  Returns the map of unconsumed linear bindings still live after e, or nil if e diverges (:never).
  Fails with :E236 on double-use or drop on exit."
  [ctx node e live]
  (letfn [(consume [l z]
            (if (contains? l z)
              (dissoc l z)
              l))
          (use-expr [l expr]
            (cond
              (nil? l) nil
              (nil? expr) l
              :else
              (case (:op expr)
                :local (if (contains? l (:z expr))
                         (dissoc l (:z expr))
                         (if (contains? (:__all l) (:z expr))
                           (fail :E236 (str "linear value " (get (:__all l) (:z expr)) " used more than once") node)
                           l))
                ;; borrowing a field (. lin :f) or &/mut ref reads without consuming
                (:field :cref :ref :aget-ref :len) l
                :let (let [l1 (reduce (fn [acc [z ty init]]
                                        (let [a1 (use-expr acc init)]
                                          (if (and a1 (linear-type? ctx ty))
                                            (-> a1 (assoc z z) (assoc-in [:__all z] z))
                                            a1)))
                                      l (:binds expr))
                           l2 (use-expr l1 (:body expr))]
                       (when l2
                         (doseq [[z ty _] (:binds expr) :when (and (linear-type? ctx ty) (contains? l2 z))]
                           (fail :E236 (str "linear binding " z " was not consumed") node))
                         (apply dissoc l2 (map first (:binds expr)))))
                :let-mut (let [l1 (reduce (fn [acc [z ty init]]
                                            (let [a1 (use-expr acc init)]
                                              (if (and a1 (linear-type? ctx ty))
                                                (-> a1 (assoc z z) (assoc-in [:__all z] z))
                                                a1)))
                                          l (:binds expr))
                               l2 (use-expr l1 (:body expr))]
                           (when l2
                             (doseq [[z ty _] (:binds expr) :when (and (linear-type? ctx ty) (contains? l2 z))]
                               (fail :E236 (str "linear binding " z " was not consumed") node))
                             (apply dissoc l2 (map first (:binds expr)))))
                :do (let [l1 (reduce (fn [acc s]
                                       (when (linear-type? ctx (:ty s))
                                         (fail :E236 "linear value cannot be dropped as a statement" node))
                                       (use-expr acc s))
                                     l (:stmts expr))]
                      (use-expr l1 (:ret expr)))
                :if (let [l1 (use-expr l (:c expr))
                          la (use-expr l1 (:a expr))
                          lb (use-expr l1 (:b expr))]
                      (cond (nil? la) lb
                            (nil? lb) la
                            (not= (dissoc la :__all) (dissoc lb :__all))
                            (fail :E236 "linear values must be consumed identically on both branches of if" node)
                            :else la))
                :if-some (let [l1 (use-expr l (:e expr))
                               la (use-expr (if (and l1 (linear-type? ctx (second (:ty (:e expr)))))
                                              (-> l1 (assoc (:z expr) (:z expr)) (assoc-in [:__all (:z expr)] (:z expr)))
                                              l1)
                                            (:a expr))
                               _ (when (and la (linear-type? ctx (second (:ty (:e expr)))) (contains? la (:z expr)))
                                   (fail :E236 (str "linear binding " (:z expr) " was not consumed") node))
                               la (when la (dissoc la (:z expr)))
                               lb (use-expr l1 (:b expr))]
                           (cond (nil? la) lb
                                 (nil? lb) la
                                 (not= (dissoc la :__all) (dissoc lb :__all))
                                 (fail :E236 "linear values must be consumed identically on both branches of if-some" node)
                                 :else la))
                :match (let [l1 (use-expr l (:e expr))
                             outs (keep (fn [[k b]]
                                          (let [z (get (:binds expr) k)
                                                lin? (and z (linear-type? ctx (:ty b)))
                                                l2 (use-expr l1 b)]
                                            (when l2 (dissoc l2 z))))
                                        (:cases expr))]
                         (when (seq outs)
                           (let [f (dissoc (first outs) :__all)]
                             (when (some #(not= f (dissoc % :__all)) (rest outs))
                               (fail :E236 "linear values must be consumed identically on all match arms" node))
                             (first outs))))
                (:break :recur) nil
                :block (use-expr l (:body expr))
                :loop (let [l1 (reduce (fn [acc [_ _ init]] (use-expr acc init)) l (:binds expr))]
                        (use-expr l1 (:body expr)))
                :for (let [l1 (use-expr (use-expr l (:lo expr)) (:hi expr))]
                       (use-expr l1 (:body expr)))
                (:call :prim :struct-lit :arr-lit :simd-vec :simd-fma :zig-expr :gpu-dot :gpu-clamp :gpu-mix :gpu-smoothstep)
                (reduce use-expr l (:args expr))
                (:some :union-val :ok :err :arr-repeat :simd-splat :free :as :trunc :nan? :addr :deref :ptr-cast :simd-hadd :gpu-length :gpu-normalize :gpu-sign :prove :consume :try)
                (use-expr l (or (:v expr) (:e expr)))
                :with (use-expr (use-expr l (:e expr)) (:v expr))
                :set (use-expr (reduce use-expr l (keep :idx (:path expr))) (:v expr))
                :or-else (use-expr (use-expr l (:e expr)) (:v expr))
                (:aget :sget :simd-lane) (use-expr (use-expr l (or (:arr expr) (:v expr))) (:idx expr))
                :aset (use-expr (use-expr (use-expr l (:arr expr)) (:idx expr)) (:v expr))
                :subslice (use-expr (use-expr (use-expr l (:s expr)) (:lo expr)) (:hi expr))
                (:defer :on-err) (use-expr l (:body expr))
                :alloc (use-expr l (:n expr))
                l)))]
    (use-expr live e)))

(defn check-fn
  "Pass 4 for one defn: its contracts and body, with fns in scope."
  [ctx fns {:keys [node params ret] :as sig}]
  (let [[_ _ pv & raw-body] (:items node)
        ps (mapv (fn [p t] [(zig-ident ctx (:v p)) t (:v p)]) (:items pv) params)
        refs (or (:refs sig) #{})
        crefs (or (:crefs sig) #{})
        env {:fns fns
             :locals (into {} (map-indexed (fn [i [z t s]]
                                             [s (cond-> {:z z :ty t :param true}
                                                  (refs i) (assoc :mut true :ptr true)
                                                  (crefs i) (assoc :cptr true))])
                                           ps))
             :tail {}
             :alloc (:alloc sig)}
        [cmap body-forms] (if (and (> (count raw-body) 1) (= :map (:k (first raw-body))))
                            [(parse-map (first raw-body) #{"requires" "ensures" "reach"}) (rest raw-body)]
                            [{} raw-body])
        reqs (if-let [rv (get cmap "requires")] (check-bool-vec ctx env rv ":requires") [])
        reaches (if-let [rv (get cmap "reach")] (check-bool-vec ctx env rv ":reach") [])
        ret-z (zig-ident ctx "ret")
        old-params (into {} (for [i refs :let [[z t s] (nth ps i)]]
                              [s {:z (zig-ident ctx (str "old_" s)) :orig-z z :idx i :ty t}]))
        ens-env (-> env
                    (assoc-in [:locals "%"] {:z ret-z :ty ret})
                    (assoc :in-ensures true :old-params old-params))
        enss (if-let [ev (get cmap "ensures")] (check-bool-vec ctx ens-env ev ":ensures") [])
        old-refs (into {} (keep (fn [x]
                                  (when (and (map? x) (= :old (:op x)))
                                    [(:idx x) (:old-z x)]))
                                (tree-seq coll? seq enss)))
        ;; what try! returns from; not in :requires or :ensures
        body-env (assoc env :ret ret)
        b (body ctx body-env node body-forms (when-not (= :void ret) ret))
        ;; linear struct consumption check for linear value parameters & local bindings
        lin-init (into {:__all (into {} (for [[i [z t s]] (map-indexed vector ps)
                                              :when (and (not (refs i)) (not (crefs i)) (linear-type? ctx t))]
                                          [z s]))}
                       (for [[i [z t s]] (map-indexed vector ps)
                             :when (and (not (refs i)) (not (crefs i)) (linear-type? ctx t))]
                         [z s]))
        rem-lin (check-linear-body ctx node b lin-init)]
    (when rem-lin
      (doseq [[z nm] (dissoc rem-lin :__all)]
        (fail :E236 (str "linear parameter " nm " was not consumed") node)))
    (cond-> {:name (:name sig) :z (:z sig) :pub (:pub sig) :ret ret :refs refs :crefs crefs
             ;; struct invariants hold when the function returns: on its
             ;; &mut parameters, and on the value when the body could take
             ;; it from a let-mut variable or &mut parameter
             :inv-refs (set (filter #(carries-inv? ctx (second (nth ps %))) refs))
             :inv-ret (boolean (and (carries-inv? ctx ret)
                                    (or (seq refs) (some #(= :let-mut (:op %)) (filter map? (tree-seq coll? seq b))))))
             :params (mapv (fn [[z t s]] [z t s]) ps)
             :ret-z ret-z
             :requires reqs :ensures enss :reach reaches
             :body b}
      (seq old-refs) (assoc :old-refs old-refs)
      (:alloc sig) (assoc :alloc true)
      (:cc-c sig) (assoc :cc-c true)
      (:verify-pbt sig) (assoc :verify-pbt true)
      (:dual sig) (assoc :dual true)
      (:opaque sig) (assoc :opaque true)
      (:total sig) (assoc :total true)
      (:generic sig) (assoc :generic (:generic sig)))))

(defn tag-check-fn
  "Type tags of a defn: on its name, parameters and bindings only."
  [{:keys [node]}]
  (let [[_ _ pv & body] (:items node)]
    (check-tags (dissoc node :items) false)
    (check-tags (dissoc pv :items) false)
    (doseq [p (:items pv)] (check-tags p true))
    (doseq [b body] (check-tags b false))))

(defn generic-requires
  "A generic's :requires, typed in its scope: its value parameters,
  literals, comparisons, and, or, not, + - * only, so an instance's can be
  decided as it is named (E231)."
  [ctx gi]
  (let [m (when (:opt gi) (parse-map (:opt gi) #{"requires"}))
        rv (get m "requires")
        reqs (if rv (check-bool-vec (assoc ctx :gscope gi) {:fns {} :locals {}} rv ":requires") [])]
    (doseq [x (tree-seq coll? seq reqs)
            :when (and (map? x) (:op x))
            :when (not (or (#{:lit :cparam} (:op x))
                           (and (= :prim (:op x)) (contains? (into (into compare-ops eq-ops) #{"and" "or" "not" "+" "-" "*"}) (:f x)))))]
      (fail :E220 "a generic's :requires uses its value parameters, literals, comparisons, and, or, not and + - * only" rv))
    (assoc gi :requires reqs)))

(defn generic-struct
  "The generic's one (defstruct G ...), its field types in G's scope."
  [ctx gi]
  (let [gctx (assoc ctx :gscope gi)
        sforms (filter #(and (= :list (:k %)) (= "defstruct" (:v (first (:items %))))) (:forms gi))
        s (first sforms)]
    (when-not (and (= 1 (count sforms)) (= (:name gi) (:v (second (:items s)))))
      (fail :E207 (str "defgeneric " (:name gi) " wants one (defstruct " (:name gi) " ...)") (:node gi)))
    (doseq [f (:forms gi)
            :when (not (and (= :list (:k f)) (#{"defstruct" "defn" "defn-"} (:v (first (:items f))))))]
      (fail :E217 "a defgeneric holds its defstruct, defn and defn- only" f))
    (let [sh (register-type-shell ctx s)
          fields (resolve-fields gctx sh)]
      (check-tags (dissoc s :items) false)
      (check-tags (dissoc (:fvec sh) :items) false)
      (doseq [f (:items (:fvec sh))] (check-tags f true))
      (when (:opt sh) (check-tags (:opt sh) false))
      (assoc gi :struct (assoc sh :ty (self-inst gi) :fields fields
                               :field-map (into {} (map (fn [[fnm fz fty]] [fnm {:z fz :ty fty}]) fields)))))))

(defn generic-sigs
  "The generic's defns, typed in its scope; a defn's name is its method's."
  [ctx gi]
  (let [gctx (assoc ctx :gscope gi)
        sigs (mapv #(assoc (signature gctx %) :generic (:name gi))
                   (remove #(= "defstruct" (:v (first (:items %)))) (:forms gi)))]
    (doseq [[nm ss] (group-by :name sigs)]
      (when (> (count ss) 1) (fail :E303 (str "defined twice: " nm) (:node (second ss)))))
    (doseq [s sigs
            :when (some #(or (= (:name s) (first %)) (and (:pub s) (= (:pub s) (second %)))) (:fields (:struct gi)))]
      (fail :E226 (str "defn " (:name s) " has a field's name") (:node s)))
    (assoc gi :fns (into {} (map (juxt :name identity) sigs)))))

(defn qualify-type
  "Rewrites type keywords from an imported module into the importer's
  names: a local type goes under alias, and a type the module took from a
  third module (inner/T) goes under the importer's own alias for that file
  (rename maps inner alias to it), so two modules that require one third
  module agree on its types."
  ([alias local-types t] (qualify-type alias local-types {} t))
  ([alias local-types rename t]
   (let [q #(if (integer? %) % (qualify-type alias local-types rename %))
         re (fn [s] (if-let [[_ a n] (re-matches #"([^/]+)/(.+)" s)]
                      (if-let [b (rename a)] (str b "/" n) s)
                      s))]
     (cond (and (keyword? t) (contains? local-types t)) (keyword alias (name t))
           (and (keyword? t) (namespace t) (rename (namespace t))) (keyword (rename (namespace t)) (name t))
           (vector? t) (let [h (first t)]
                         (cond (and (= :inst h) (contains? local-types (keyword (second t))))
                               [:inst (str alias "/" (second t)) (mapv q (nth t 2))]
                               (and (= :inst h) (string? (second t)))
                               [:inst (re (second t)) (mapv q (nth t 2))]
                               :else (mapv q t)))
           :else t))))

(defn parse-use-form [n]
  (let [[_ path-n & opts] (:items n)]
    (when-not (and path-n (= :str (:k path-n)) (even? (count opts)))
      (fail :E207 "use wants (use \"file.malm\" :as alias [:zig \"file_malm.zig\"])" n))
    (let [om (reduce (fn [m [k v]]
                       (when-not (= :kw (:k k)) (fail :E220 "use options want keyword keys" k))
                       (when-not (#{"as" "zig"} (:v k)) (fail :E220 (str "unknown use option :" (:v k)) k))
                       (assoc m (:v k) v))
                     {} (partition 2 opts))
          as-n (get om "as")
          zig-n (get om "zig")]
      (when-not (and as-n (= :sym (:k as-n)))
        (fail :E207 "use requires :as alias" n))
      (when (and zig-n (not= :str (:k zig-n)))
        (fail :E207 "use :zig wants a string path" zig-n))
      {:path (:v path-n)
       :alias (:v as-n)
       :zig-alias (public-name (:v as-n) as-n)
       :zig-path (if zig-n (:v zig-n) (str/replace (:v path-n) #"\.malm$" "_malm.zig"))
       :node n})))

(defn ns-uses
  "The use entries of an (ns own.name (:require [other.name :as a] ...))
  form. A name's first segment is the project, the rest is a path: the
  file's own name says where the root is (own.input.router in src/input
  puts the root at src), and other.limits is root/limits.malm. -I DIRs
  are roots too, tried after it, each as root/limits.malm then
  root/other/limits.malm. The Zig module imports other_malm.zig by the
  path from this file's directory."
  [n]
  (let [[_ own & clauses] (:items n)
        segs #(str/split % #"\.")]
    (when-not (and own (= :sym (:k own)))
      (fail :E207 "ns wants (ns name (:require [other.name :as alias] ...))" n))
    (let [depth (dec (count (segs (:v own))))
          here (fs/normalize (fs/absolutize *source-dir*))
          root (reduce (fn [p _] (or (fs/parent p) p)) here (range (dec depth)))
          roots (cons root (map fs/absolutize *include-dirs*))]
      (vec (for [c clauses
                 :let [_ (when-not (and (= :list (:k c)) (= {:k :kw :v "require"} (select-keys (first (:items c)) [:k :v])))
                           (fail :E207 "ns takes (:require [other.name :as alias] ...) clauses" c))]
                 spec (rest (:items c))]
             (let [[nm as al & more] (:items spec)]
               (when-not (and (= :vec (:k spec)) (= :sym (:k nm)) (= {:k :kw :v "as"} (select-keys as [:k :v]))
                              (= :sym (:k al)) (empty? more))
                 (fail :E207 "a :require wants [other.name :as alias]" spec))
               (let [ss (segs (:v nm))
                     cands (for [r roots, parts [(rest ss) ss] :when (seq parts)
                                 ;; as Clojure: ui-motion is ui_motion.malm (then ui-motion.malm)
                                 f [#(str/replace % "-" "_") identity]]
                             (str (apply fs/path r (map f (concat (butlast parts) [(str (last parts) ".malm")])))))
                     hit (first (filter fs/exists? cands))
                     _ (when-not hit
                         (fail :E301 (str "cannot find module " (:v nm) " (looked for " (str/join ", " (distinct cands)) ")") nm))
                     rel (str (fs/relativize here (fs/normalize (fs/absolutize hit))))]
                 {:path rel
                  :alias (:v al)
                  :zig-alias (public-name (:v al) al)
                  :zig-path (str/replace rel #"\.malm$" "_malm.zig")
                  :node spec
                  :span (:span spec)})))))))

(defn load-uses [ctx0 use-forms]
  (if (empty? use-forms)
    [ctx0 [] {} []]
    (do
      (when-not *load-module*
        (fail :E220 "use requires a module loader (use malm.core)" (first use-forms)))
      (let [uses (mapv #(if (:path %) % (parse-use-form %)) use-forms)
            abs-of #(str (fs/normalize (fs/absolutize (fs/path %1 %2))))
            own (into {} (for [u uses] [(abs-of *source-dir* (:path u)) (:alias u)]))]
       (reduce
        (fn [[ctx imps imp-fns imp-fn-list] {:keys [path alias zig-alias zig-path node]}]
          (let [mod-chk (*load-module* *source-dir* path (:counter ctx))
                ;; the module's alias for a file this module requires too -> ours
                rename (into {} (for [i (:imports mod-chk)
                                      :let [b (own (:abs i))]
                                      :when (and (:malm-alias i) b)]
                                  [(:malm-alias i) b]))
                local-tys (set (for [m [:struct-map :array-map :enum-map :union-map]
                                     [k v] (m mod-chk) :when (not (:imported? v))]
                                 k))
                local-tys (into local-tys (map keyword (keys (:generic-map mod-chk))))
                qt #(qualify-type alias local-tys rename %)
                ours? (fn [k] (and (namespace k) (rename (namespace k))))
                new-structs (into {} (for [[t st] (:struct-map mod-chk) :when (not (:imported? st))]
                                       (let [nt (keyword alias (name t))
                                             nf (mapv (fn [[fnm fz fty]] [fnm fz (qt fty)]) (:fields st))]
                                         [nt (assoc st :ty nt :z (str zig-alias "." (:z st)) :imported? true
                                                    :fields nf
                                                    :field-map (into {} (map (fn [[fnm fz fty]] [fnm {:z fz :ty fty}]) nf)))])))
                new-arrays (into {} (for [[t ar] (:array-map mod-chk) :when (not (:imported? ar))]
                                      (let [nt (keyword alias (name t))]
                                        [nt (assoc ar :ty nt :z (str zig-alias "." (:z ar)) :elem (qt (:elem ar)) :imported? true)])))
                new-enums (into {} (for [[t en] (:enum-map mod-chk) :when (not (:imported? en))]
                                     (let [nt (keyword alias (name t))]
                                       [nt (assoc en :ty nt :z (str zig-alias "." (:z en)) :imported? true)])))
                new-unions (into {} (for [[t un] (:union-map mod-chk) :when (not (:imported? un))]
                                      (let [nt (keyword alias (name t))]
                                        [nt (assoc un :ty nt :z (str zig-alias "." (:z un)) :imported? true
                                                   :payload (into {} (for [[v pt] (:payload un)] [v (qt pt)])))])))
                new-consts (into {} (for [k (:consts mod-chk)]
                                      [(str alias "/" (:name k))
                                       (assoc k :ty (qt (:ty k)) :zig-const (str zig-alias "." (:const k)))]))
                new-fns (into {} (for [f (:fns mod-chk) :when (:pub f)]
                                   [(str alias "/" (:name f))
                                    {:name (str alias "/" (:name f))
                                     :z (:z f)
                                     :zig-fn (str zig-alias "." (:pub f))
                                     :ret (qt (:ret f))
                                     :params (mapv #(qt (second %)) (:params f))
                                     :refs (:refs f)
                                     :crefs (:crefs f)
                                     :alloc (:alloc f)
                                     :total (:total f)
                                     :opaque (:opaque f)
                                     :verify-pbt (:verify-pbt f)
                                     :imported? true}]))
                 ;; what the module took from a file we require as well comes from our own import of it
                 mark-imp (fn [m] (into {} (for [[k v] m :when (not (and (:imported? v) (ours? k)))] [k (assoc v :imported? true)])))]
             [(-> ctx
                  (update :structs merge (mark-imp (:struct-map mod-chk)) new-structs)
                  (update :arrays merge (mark-imp (:array-map mod-chk)) new-arrays)
                  (update :enums merge (mark-imp (:enum-map mod-chk)) new-enums)
                  (update :unions merge (mark-imp (:union-map mod-chk)) new-unions)
                  (update :consts merge new-consts))
              (conj imps {:alias zig-alias :zig-path zig-path :malm-path path :malm-alias alias :abs (abs-of *source-dir* path)})
              (merge imp-fns new-fns)
              (into imp-fn-list (concat (:imported-fns mod-chk) (:fns mod-chk)))]))
        [ctx0 [] {} []] uses)))))

(defn fnv1a-64
  "Deterministic 64-bit FNV-1a hash of string s, returned as a 16-char lowercase hex string."
  [^String s]
  (let [bs (.getBytes s "UTF-8")
        prime (unchecked-long 1099511628211)]
    (loop [i 0 h (unchecked-long -3750763034362895579)]
      (if (< i (alength bs))
        (let [b (bit-and (long (aget bs i)) 0xff)]
          (recur (inc i) (unchecked-multiply (bit-xor h b) prime)))
        (format "%016x" h)))))

(defn struct-extern? [st]
  (or (boolean (:extern st))
      (boolean (when-let [opt (:opt st)]
                 (let [m (parse-map opt #{"invariant" "defaults" "methods" "extern"})]
                   (when-let [en (get m "extern")] (:v en)))))))

(defn canonical-type-desc
  "Canonical recursive ABI description of type t in ctx, used for schema_hash."
  [ctx t]
  (cond
    (contains? (:structs ctx) t)
    (let [st (get (:structs ctx) t)]
      (str "(struct " (:name st) " :extern " (struct-extern? st) " ["
           (str/join " " (for [[fnm fz fty] (:fields st)]
                           (str fnm ":" fz ":" (canonical-type-desc ctx fty))))
           "])"))
    (contains? (:arrays ctx) t)
    (let [ar (get (:arrays ctx) t)]
      (str "(array " (:len ar) " " (canonical-type-desc ctx (:elem ar)) ")"))
    (contains? (:enums ctx) t)
    (let [en (get (:enums ctx) t)]
      (str "(enum " (:name en) " :backing " (if (:backing en) (name (:backing en)) "auto")
           " [" (str/join " " (:variants en)) "])"))
    (contains? (:unions ctx) t)
    (let [un (get (:unions ctx) t)]
      (str "(union " (:name un) " ["
           (str/join " " (for [v (:variants un)]
                           (if-let [pt (get (:payload un) v)]
                             (str v ":" (canonical-type-desc ctx pt))
                             v)))
           "])"))
    (opt? t) (str "(? " (canonical-type-desc ctx (second t)) ")")
    (slice? t) (str "(slice " (canonical-type-desc ctx (second t)) ")")
    (buf? t) (str "(buf " (canonical-type-desc ctx (second t)) ")")
    (vec? t) (str "(vec " (second t) " " (canonical-type-desc ctx (nth t 2)) ")")
    (err-union? t) (str "(! " (canonical-type-desc ctx (second t)) " " (canonical-type-desc ctx (nth t 2)) ")")
    (ptr-type? t) (str "(" (name (first t)) " " (canonical-type-desc ctx (second t)) ")")
    (keyword? t) (str ":" (name t))
    :else (str t)))

(defn type-schema-hash
  "64-bit FNV-1a hex schema hash of type t in ctx."
  [ctx t]
  (fnv1a-64 (canonical-type-desc ctx t)))

(defn type-manifest
  "Ordered vector of [path type-desc] entries for structs, used for human-readable ABI diffs."
  [ctx t prefix]
  (cond
    (contains? (:structs ctx) t)
    (let [st (get (:structs ctx) t)
          p (if (seq prefix) prefix (:name st))]
      (vec (mapcat (fn [[fnm fz fty]]
                     (let [fp (str p "." fz)]
                       (if (contains? (:structs ctx) fty)
                         (into [[fp (:name (get (:structs ctx) fty))]] (type-manifest ctx fty fp))
                         [[fp (canonical-type-desc ctx fty)]])))
                   (:fields st))))
    :else [[prefix (canonical-type-desc ctx t)]]))

(defn pod-check
  "Returns nil if t is C-ABI POD safe for hot-swap state, else an error message string."
  [ctx t]
  (cond
    (or (= t :bool) (int-type? t) (float-type? t)) nil
    (vec? t) (pod-check ctx (nth t 2))
    (contains? (:enums ctx) t)
    (let [en (get (:enums ctx) t)]
      (when (and (not (:error? en)) (nil? (:backing en)))
        (str "enum " (:name en) " in hot-swap state needs explicit integer backing (e.g. defenum " (:name en) " u8 [...])")))
    (contains? (:arrays ctx) t)
    (pod-check ctx (:elem (get (:arrays ctx) t)))
    (contains? (:structs ctx) t)
    (let [st (get (:structs ctx) t)]
      (if-not (struct-extern? st)
        (str "struct " (:name st) " in hot-swap state must be {:extern true}")
        (some (fn [[fnm _ fty]]
                (when-let [err (pod-check ctx fty)]
                  (str (:name st) "." fnm ": " err)))
              (:fields st))))
    :else (str "type " (tname t) " is not C-ABI POD (slices, optionals, and non-extern types are disallowed in hot-swap state structs)")))

(defn check-hotswap
  "Validates (defhotswap VTableName {:version 1 :state [S ...] :exports {:slot fn ...} :host-callbacks [...]})
  and computes deterministic ABI schema_hash."
  [ctx fns structs n]
  (let [[_ nm opt & extra] (:items n)]
    (when (or (not= :sym (:k nm)) (nil? opt) (not= :map (:k opt)) (seq extra))
      (fail :E207 "defhotswap wants (defhotswap Name {:version 1 :state [...] :exports {...}})" n))
    (let [m (parse-map opt #{"version" "state" "exports" "host-callbacks"})
          ver (if-let [vn (get m "version")]
                (do (when-not (and (= :int (:k vn)) (pos? (:v vn)))
                      (fail :E220 "defhotswap :version must be a positive integer" vn))
                    (:v vn))
                1)
          st-n (or (get m "state") (fail :E220 "defhotswap requires :state" opt))
          _ (when-not (= :vec (:k st-n)) (fail :E220 "defhotswap :state must be a vector of struct types" st-n))
          state-tys (mapv (fn [sn]
                            (let [ty (parse-type ctx (:v sn) sn)]
                              (when-not (contains? structs ty)
                                (fail :E203 (str "defhotswap :state entry " (:v sn) " must be a defstruct") sn))
                              (when-let [err (pod-check ctx ty)]
                                (fail :E220 (str "defhotswap POD violation: " err) sn))
                              ty))
                          (:items st-n))
          ex-n (or (get m "exports") (fail :E220 "defhotswap requires :exports" opt))
          _ (when-not (= :map (:k ex-n)) (fail :E220 "defhotswap :exports must be a map of :slot fn" ex-n))
          exports (mapv (fn [[kn fn-n]]
                          (when-not (= :kw (:k kn)) (fail :E220 "defhotswap export keys must be keywords" kn))
                          (let [f (get fns (:v fn-n))]
                            (when-not f (fail :E301 (str "unknown function " (:v fn-n)) fn-n))
                            (when (:alloc f)
                              (fail :E230 (str "defhotswap export " (:v fn-n) " cannot be ^:alloc (hot-swap exports must be zero-alloc)") fn-n))
                            {:slot (:v kn)
                             :slot-z (public-name (:v kn) kn)
                             :fn (:v fn-n)
                             :fn-z (:z f)
                             :params (:params f)
                             :refs (or (:refs f) #{})
                             :crefs (or (:crefs f) #{})
                             :ret (:ret f)}))
                        (partition 2 (:items ex-n)))
          cbs (when-let [cb-n (get m "host-callbacks")]
                (when-not (= :vec (:k cb-n)) (fail :E220 "defhotswap :host-callbacks must be a vector" cb-n))
                (mapv :v (:items cb-n)))
          canon (str "(hotswap " (:v nm) " :v " ver
                     " :state [" (str/join " " (map #(canonical-type-desc ctx %) state-tys)) "]"
                     " :exports ["
                     (str/join " " (for [{:keys [slot-z params refs crefs ret]} exports]
                                     (str "(" slot-z " ["
                                          (str/join " " (map-indexed (fn [i pt]
                                                                       (str (cond (refs i) "&mut:" (crefs i) "&:" :else "")
                                                                            (canonical-type-desc ctx pt)))
                                                                     params))
                                          "] -> " (canonical-type-desc ctx ret) ")")))
                     "])")
          shash (fnv1a-64 canon)
          manifest (vec (mapcat #(type-manifest ctx % "") state-tys))]
      {:name (:v nm)
       :z (public-name (:v nm) nm)
       :version ver
       :state-tys state-tys
       :exports exports
       :host-callbacks (or cbs [])
       :schema-hash shash
       :canonical canon
       :manifest manifest
       :node n})))

(defn std140-align-size
  "Returns [align size zig-field-type glsl-type] for a std140 uniform field type."
  [t n]
  (cond
    (= t :f32) [4 4 "f32" "float"]
    (= t :i32) [4 4 "i32" "int"]
    (= t :u32) [4 4 "u32" "uint"]
    (= t :bool) [4 4 "u32" "bool"]
    (= t [:vec 2 :f32]) [8 8 "[2]f32" "vec2"]
    (= t [:vec 3 :f32]) [16 12 "[3]f32" "vec3"]
    (= t [:vec 4 :f32]) [16 16 "[4]f32" "vec4"]
    (= t [:vec 16 :f32]) [16 64 "[16]f32" "mat4"]
    :else (fail :E206 (str "defuniform: unsupported std140 field type " (tname t)) n)))

(defn compute-std140
  "Computes std140 offsets, alignments, padding slots, and total size (16B aligned)."
  [fields]
  (loop [fs fields off 0 out [] pad-idx 0]
    (if-let [[fnm fz fty align sz zty gty] (first fs)]
      (let [rem-a (mod off align)
            pad (if (zero? rem-a) 0 (- align rem-a))
            off1 (+ off pad)
            out1 (if (pos? pad)
                   (conj out {:pad true :z (str "_pad" pad-idx) :bytes pad :offset off})
                   out)]
        (recur (rest fs)
               (+ off1 sz)
               (conj out1 {:name fnm :z fz :ty fty :align align :size sz :offset off1 :zty zty :gty gty})
               (if (pos? pad) (inc pad-idx) pad-idx)))
      (let [tail-rem (mod off 16)
            tail-pad (if (zero? tail-rem) 0 (- 16 tail-rem))
            final-out (if (pos? tail-pad)
                        (conj out {:pad true :z (str "_pad" pad-idx) :bytes tail-pad :offset off})
                        out)]
        {:entries final-out :size (+ off tail-pad)}))))

(defn parse-defuniform
  "Parses (defuniform Name [{:layout :std140 :binding 0}] [^vec2 u-size ...])."
  [ctx n]
  (let [[_ nm a b & extra] (:items n)
        [opt fvec] (if (= :map (:k a)) [a b] [nil a])]
    (when (or (not= :sym (:k nm)) (nil? fvec) (not= :vec (:k fvec)) (seq extra) (and opt b (not= :vec (:k b))))
      (fail :E207 "defuniform wants (defuniform Name {:layout :std140 :binding 0} [^Type field ...])" n))
    (let [m (if opt (parse-map opt #{"layout" "binding"}) {})
          layout (if-let [ln (get m "layout")] (keyword (:v ln)) :std140)
          binding-n (if-let [bn (get m "binding")] (:v bn) 0)
          raw-fields (mapv (fn [f]
                             (when-not (and (= :sym (:k f)) (:tag f))
                               (fail :E204 "defuniform fields want ^Type name" f))
                             (let [ty (parse-type ctx (:tag f) f)
                                   fz (str/replace (:v f) "-" "_")
                                   [al sz zt gt] (std140-align-size ty f)]
                               [(:v f) fz ty al sz zt gt]))
                           (:items fvec))
          {:keys [entries size]} (compute-std140 raw-fields)]
      {:name (:v nm)
       :ty (keyword (:v nm))
       :z (public-name (:v nm) nm)
       :layout layout
       :binding binding-n
       :fields (mapv (fn [[fnm fz fty _ _ _ gt]] [fnm fz fty gt]) raw-fields)
       :entries entries
       :size size
       :node n})))

(defn check-shader
  "Typechecks (defshader Name {:stage :fragment :target :gles100 ...} body...)."
  [ctx fns uniforms n]
  (let [[_ nm opt & body-forms] (:items n)]
    (when (or (not= :sym (:k nm)) (nil? opt) (not= :map (:k opt)) (empty? body-forms))
      (fail :E207 "defshader wants (defshader Name {:stage :fragment/:vertex ...} body...)" n))
    (let [m (parse-map opt #{"stage" "target" "precision" "ext-oes" "in" "out" "uniforms" "samplers" "prec-overrides"})
          stage-n (or (get m "stage") (fail :E220 "defshader requires :stage (:vertex or :fragment)" opt))
          stage (keyword (:v stage-n))
          _ (when-not (#{:vertex :fragment} stage) (fail :E220 ":stage must be :vertex or :fragment" stage-n))
          target (if-let [tn (get m "target")] (keyword (:v tn)) :gles100)
          _ (when-not (#{:gles100 :gles300} target) (fail :E220 ":target must be :gles100 or :gles300" (get m "target")))
          precision (if-let [pn (get m "precision")] (keyword (:v pn)) :highp)
          ext-oes (boolean (when-let [en (get m "ext-oes")] (:v en)))
          parse-tagged-vec (fn [vn what]
                             (if-not vn
                               []
                               (do (when-not (= :vec (:k vn)) (fail :E207 (str what " must be a vector of ^Type name") vn))
                                   (mapv (fn [x]
                                           (when-not (and (= :sym (:k x)) (:tag x))
                                             (fail :E204 (str what " entries want ^Type name") x))
                                           [(:v x) (str/replace (:v x) "-" "_") (parse-type ctx (:tag x) x)])
                                         (:items vn)))))
          ins (parse-tagged-vec (get m "in") ":in")
          outs (parse-tagged-vec (get m "out") ":out")
          samplers (parse-tagged-vec (get m "samplers") ":samplers")
          [u-block u-fields]
          (if-let [un (get m "uniforms")]
            (cond (= :sym (:k un))
                  (let [ud (get uniforms (keyword (:v un)))]
                    (when-not ud (fail :E206 (str "unknown defuniform " (:v un)) un))
                    [ud (mapv (fn [[fnm fz fty _]] [fnm fz fty]) (:fields ud))])
                  (= :vec (:k un))
                  [nil (parse-tagged-vec un ":uniforms")]
                  :else (fail :E207 ":uniforms wants a defuniform name or vector of ^Type name" un))
            [nil []])
          prec-overrides (if-let [pon (get m "prec-overrides")]
                           (do (when-not (= :map (:k pon)) (fail :E220 ":prec-overrides must be a map" pon))
                               (into {} (for [[k v] (partition 2 (:items pon))]
                                          [(str/replace (:v k) "-" "_") (keyword (:v v))])))
                           {})
          locals (into {}
                       (for [[snm sz sty] (concat ins u-fields samplers)]
                         [snm {:z sz :ty sty :param true}]))
          shader-env {:fns fns
                      :locals locals
                      :tail {}
                      :shader? true
                      :shader-outs (into {} (for [[snm _ sty] outs] [snm sty]))}
          b (body ctx shader-env n body-forms nil)]
      {:name (:v nm)
       :z (public-name (:v nm) nm)
       :stage stage
       :target target
       :precision precision
       :ext-oes ext-oes
       :in ins
       :out outs
       :uniform-block u-block
       :uniforms u-fields
       :samplers samplers
       :prec-overrides prec-overrides
       :body b
       :node n})))

(defn check-codec
  "Validates (defcodec TypeName {:decode ... :encode ... :defaults {...} :missing :nan :clamps {...} :aliases {...} :custom {...} :enum-errors {...}})."
  [ctx fns structs n]
  (let [[_ t-n opt & extra] (:items n)]
    (when (or (nil? t-n) (not= :sym (:k t-n)) (seq extra) (and opt (not= :map (:k opt))))
      (fail :E207 "defcodec wants (defcodec StructType [{...opts}])" n))
    (let [ty (parse-type ctx (:v t-n) t-n)
          st (get structs ty)
          _ (when-not st (fail :E203 (str "defcodec wants a defstruct, found " (:v t-n)) t-n))
          m (if opt (parse-map opt #{"decode" "encode" "defaults" "missing" "clamps" "aliases" "custom" "enum-errors" "error"}) {})
          base-nm (str/replace (:name st) #"[^A-Za-z0-9_]" "")
          decode-z (if-let [dn (get m "decode")] (public-name (:v dn) dn) (str "decode" base-nm))
          encode-z (if-let [en (get m "encode")] (public-name (:v en) en) (str "encode" base-nm))
          missing (when-let [mn (get m "missing")] (keyword (:v mn)))
          defaults (if-let [dn (get m "defaults")]
                     (into {} (for [[k v] (partition 2 (:items dn))]
                                [(:v k) (if (= :kw (:k v)) (keyword (:v v)) (:v v))]))
                     {})
          clamps (if-let [cn (get m "clamps")]
                   (into {} (for [[k v] (partition 2 (:items cn))]
                              [(:v k) (mapv :v (:items v))]))
                   {})
          aliases (if-let [an (get m "aliases")]
                    (into {} (for [[k v] (partition 2 (:items an))]
                               [(:v k) (:v v)]))
                    {})
          custom (if-let [cun (get m "custom")]
                   (into {} (for [[k v] (partition 2 (:items cun))]
                              (let [f (get fns (:v v))]
                                (when-not f (fail :E301 (str "defcodec :custom unknown fn " (:v v)) v))
                                [(keyword (:v k)) {:name (:v v) :zig-fn (or (:zig-fn f) (:z f))}])))
                   {})
          enum-errors (if-let [een (get m "enum-errors")]
                        (into {} (for [[k v] (partition 2 (:items een))]
                                   [(:v k) (:v v)]))
                        {})
          err-enum (if-let [ern (get m "error")] (:v ern) "CodecError")]
      {:ty ty :decode-z decode-z :encode-z encode-z :defaults defaults :missing missing
       :clamps clamps :aliases aliases :custom custom :enum-errors enum-errors :err-enum err-enum :node n})))

(defn check-native
  "Validates (defnative ns.name/fn-name target-malm-fn)."
  [ctx fns n]
  (let [[_ qsym target-n & extra] (:items n)]
    (when (or (nil? qsym) (nil? target-n) (not= :sym (:k qsym)) (not= :sym (:k target-n)) (seq extra))
      (fail :E207 "defnative wants (defnative ns.name/fn-name malm-fn)" n))
    (let [parts (str/split (:v qsym) #"/" 2)
          _ (when-not (= 2 (count parts))
              (fail :E207 "defnative first argument must be ns.name/fn-name" qsym))
          [ns-nm fn-nm] parts
          f (get fns (:v target-n))]
      (when-not f (fail :E301 (str "defnative unknown function " (:v target-n)) target-n))
      {:ns-name ns-nm
       :fn-name fn-nm
       :z (str "sb_native_" (zig-ident ctx (str ns-nm "_" fn-nm)))
       :target-name (:v target-n)
       :target-z (or (:zig-fn f) (:z f))
       :params (:params f)
       :ret (:ret f)
       :schema-hash (fnv1a-64 (str ns-nm "/" fn-nm ":" (str/join "," (map #(canonical-type-desc ctx %) (:params f))) "->" (canonical-type-desc ctx (:ret f))))
       :node n})))

(def ^:dynamic *comptime-ctx* nil)

(defn type-info
  "Phase-2 comptime reflection: returns an EDN schema map for any resolved
  defstruct, defenum, defunion, or defarray in the current compilation context,
  including deterministic 64-bit :schema-hash."
  [t]
  (let [ctx *comptime-ctx*
        tk (if (keyword? t) t (keyword (str t)))
        sh (when (or (contains? (:structs ctx) tk) (contains? (:enums ctx) tk)
                     (contains? (:unions ctx) tk) (contains? (:arrays ctx) tk))
             (type-schema-hash ctx tk))]
    (cond
      (contains? (:structs ctx) tk)
      (let [st (get (:structs ctx) tk)]
        {:kind :struct :name (:name st) :z (:z st)
         :extern (struct-extern? st)
         :schema-hash sh
         :fields (mapv (fn [[fnm fz fty]]
                         {:name (keyword fnm) :z fz :type fty})
                       (:fields st))})
      (contains? (:enums ctx) tk)
      (let [en (get (:enums ctx) tk)]
        (cond-> {:kind (if (:error? en) :error :enum) :name (:name en) :z (:z en)
                 :schema-hash sh
                 :variants (mapv keyword (:variants en))}
          (:backing en) (assoc :backing (:backing en))))
      (contains? (:unions ctx) tk)
      (let [un (get (:unions ctx) tk)]
        {:kind :union :name (:name un) :z (:z un)
         :schema-hash sh
         :variants (mapv keyword (:variants un))
         :payload (into {} (for [[v pt] (:payload un)] [(keyword v) pt]))})
      (contains? (:arrays ctx) tk)
      (let [ar (get (:arrays ctx) tk)]
        {:kind :array :name (:name ar) :z (:z ar) :len (:len ar) :elem (:elem ar) :schema-hash sh})
      :else (throw (ex-info (str "type-info: unknown type " t) {:malm/error :E206 :span [0 0]})))))

(defn schema-hash-ct
  "Comptime helper: returns 64-bit FNV-1a hex schema hash of type t."
  [t]
  (let [tk (if (keyword? t) t (keyword (str t)))]
    (type-schema-hash *comptime-ctx* tk)))

(defn parse-zig-import [n]
  (let [[_ path-n as-kw alias-n & extra] (:items n)]
    (when-not (and (= :str (:k path-n)) (= :kw (:k as-kw)) (= "as" (:v as-kw)) (= :sym (:k alias-n)) (empty? extra))
      (fail :E207 "zig-import wants (zig-import \"module\" :as alias)" n))
    {:alias (public-name (:v alias-n) alias-n) :zig-path (:v path-n) :node n}))

(defn parse-defopaque [n]
  (let [[_ nm zig-n & extra] (:items n)]
    (when-not (and (= :sym (:k nm)) (= :str (:k zig-n)) (empty? extra))
      (fail :E207 "defopaque wants (defopaque Name \"c.zig_type\")" n))
    {:name (:v nm) :ty (keyword (:v nm)) :z (:v zig-n) :node n}))

(defn parse-defextern [ctx n]
  (let [[_ nm zig-n params & extra] (:items n)]
    (when-not (and (= :sym (:k nm)) (:tag nm) (= :str (:k zig-n)) (= :vec (:k params)) (empty? extra))
      (fail :E207 "defextern wants (defextern ^Ret name \"c.fn\" [^T1 a ...])" n))
    (doseq [p (:items params)]
      (when-not (and (= :sym (:k p)) (:tag p)) (fail :E204 "defextern parameters want ^Type name" p)))
    (let [refs (set (keep-indexed (fn [i p] (when (re-matches #"\(&mut .+\)" (:tag p)) i)) (:items params)))
          crefs (set (keep-indexed (fn [i p] (when (re-matches #"\(& .+\)" (:tag p)) i)) (:items params)))]
      {:name (:v nm)
       :z (str "ext_" (zig-ident ctx (:v nm)))
       :zig-fn (:v zig-n)
       :extern? true
       :ret (if (= "void" (:tag nm)) :void (parse-type ctx (:tag nm) nm))
       :params (mapv (fn [i p]
                       (cond (refs i) (parse-type ctx (second (re-matches #"\(&mut (.+)\)" (:tag p))) p)
                             (crefs i) (parse-type ctx (second (re-matches #"\(& (.+)\)" (:tag p))) p)
                             :else (parse-type ctx (:tag p) p)))
                     (range) (:items params))
       :refs refs
       :crefs crefs
       :node n})))

(defn parse-defextern-const [ctx n]
  (let [[_ nm zig-n & extra] (:items n)]
    (when-not (and (= :sym (:k nm)) (:tag nm) (= :str (:k zig-n)) (empty? extra))
      (fail :E207 "defextern-const wants (defextern-const ^Type name \"c.CONST\")" n))
    [(:v nm) {:op :extern-const :zig-ref (:v zig-n) :ty (parse-type ctx (:tag nm) nm) :name (:v nm)}]))

(defn run-comptime-forms
  "Phase-2 comptime expansion: evaluates (defcomptime ...) and (comptime ...)
  with type-info bound to the resolved Pass-2 schemas, returning newly spliced AST forms."
  [ctx forms]
  (let [ct-defs (filter #(and (= :list (:k %)) (= "defcomptime" (:v (first (:items %))))) forms)
        ct-calls (filter #(and (= :list (:k %)) (= "comptime" (:v (first (:items %))))) forms)]
    (if (empty? ct-calls)
      []
      (binding [*comptime-ctx* ctx]
        (let [bindings (reduce
                        (fn [acc n]
                          (let [[_ nm args & body] (:items n)]
                            (when-not (and (= :sym (:k nm)) (= :vec (:k args)))
                              (fail :E109 "defcomptime wants a name and argument vector" n))
                            (conj acc (symbol (:v nm))
                                  (list* 'fn (x/node->data args) (map (comp x/compile-sq x/node->data) body)))))
                        ['type-info 'malm.check/type-info
                         'schema-hash 'malm.check/schema-hash-ct] ct-defs)]
          (vec
           (mapcat
            (fn [n]
              (let [[_ expr & extra] (:items n)]
                (when (or (nil? expr) (seq extra))
                  (fail :E207 "comptime wants one expression" n))
                (let [out (try (eval (list 'let bindings (x/compile-sq (x/node->data expr))))
                               (catch Exception e
                                 (fail :E111 (str "comptime threw: " (ex-message e)) n)))
                      node (x/data->node out (:span n) {:macro "comptime" :span (:span n)})]
                  (x/splice-do node))))
            ct-calls)))))))

(defn check-program
  "Typed program of the expanded top-level forms, in source order."
  ([forms] (check-program forms {:require-main? true}))
  ([forms {:keys [require-main? module? counter] :or {require-main? true}}]
   (let [ctx0 {:counter (or counter (atom 0)) :structs {} :arrays {} :enums {} :unions {} :consts {} :generics {} :opaques {} :module? module?}
         ns-forms (filter #(and (= :list (:k %)) (= "ns" (:v (first (:items %))))) forms)
         _ (when (next ns-forms) (fail :E207 "one ns form per file" (second ns-forms)))
         use-forms (concat (filter #(and (= :list (:k %)) (= "use" (:v (first (:items %))))) forms)
                           (mapcat ns-uses ns-forms))
         zig-imp-forms (filter #(and (= :list (:k %)) (= "zig-import" (:v (first (:items %))))) forms)
         zig-imps (mapv parse-zig-import zig-imp-forms)
         opaque-forms (filter #(and (= :list (:k %)) (= "defopaque" (:v (first (:items %))))) forms)
         opaques (into {} (map (fn [n] (let [o (parse-defopaque n)] [(:ty o) o])) opaque-forms))
         [ctx0 imports imported-fn-sigs imported-fn-defs] (load-uses (assoc ctx0 :opaques opaques) use-forms)
         imports (into imports zig-imps)
         ;; Pass 1: collect type shells (defstruct / defarray / defenum / defunion / defgeneric)
         shells (keep #(when (= :list (:k %)) (register-type-shell ctx0 %)) forms)
         _ (doseq [[nm ss] (group-by :name shells)]
             (when (> (count ss) 1) (fail :E303 (str "defined twice: " nm) (:node (second ss)))))
         ctx1 (reduce (fn [c sh]
                        (if (= :generic (:kind sh))
                          (assoc-in c [:generics (:name sh)] sh)
                          (assoc-in c [({:struct :structs :array :arrays :enum :enums :union :unions} (:kind sh)) (:ty sh)] sh)))
                      ctx0 shells)
         ;; a generic's :requires first: naming an instance checks them
         ctx1 (reduce (fn [c [g gi]] (assoc-in c [:generics g] (generic-requires c gi))) ctx1 (:generics ctx1))
         ;; Resolve defconst + defextern-const before defarray lengths
         ext-const-forms (filter #(and (= :list (:k %)) (= "defextern-const" (:v (first (:items %))))) forms)
         ext-consts (into {} (map #(parse-defextern-const ctx1 %) ext-const-forms))
         const-forms (filter #(and (= :list (:k %)) (= "defconst" (:v (first (:items %))))) forms)
         consts (reduce (fn [m n]
                          (let [[_ nm v & extra] (:items n)]
                            (when-not (and (= :sym (:k nm)) (:tag nm) v (empty? extra))
                              (fail :E207 "defconst wants (defconst ^Type name literal)" n))
                            (check-tags (dissoc n :items) false)
                            (check-tags v false)
                            (when (or (contains? m (:v nm)) (contains? (:structs ctx1) (keyword (:v nm)))
                                      (contains? (:arrays ctx1) (keyword (:v nm))) (contains? (:enums ctx1) (keyword (:v nm)))
                                      (contains? (:unions ctx1) (keyword (:v nm)))
                                      (contains? (:generics ctx1) (:v nm)))
                              (fail :E303 (str "defined twice: " (:v nm)) n))
                            (let [t (parse-type ctx1 (:tag nm) nm)
                                  e (cond (#{:int :float :bool :kw :str} (:k v))
                                          (nontail (assoc ctx1 :consts (merge (:consts ctx1) ext-consts m)) {:fns {} :locals {}} v t)
                                          (and (= :list (:k v)) (= :sym (:k (first (:items v)))) (= "nan" (:v (first (:items v)))))
                                          (nontail ctx1 {:fns {} :locals {}} v t)
                                          (and (= :list (:k v)) (int-type? t))
                                          (let [x (nontail (assoc ctx1 :consts (merge (:consts ctx1) ext-consts m)) {:fns {} :locals {}} (binarize v) t)
                                                n (fold-const x v)]
                                            (when-not (fits? t n) (fail :E201 (str n " does not fit " (tname t)) v))
                                            {:op :lit :v n :ty t})
                                          :else (fail :E220 "defconst wants a literal, or + - * of literals and constants" v))]
                              (assoc m (:v nm) (assoc e :name (:v nm) :const (if module? (public-name (:v nm) nm) (:v nm)))))))
                        {} const-forms)
         all-consts (merge (:consts ctx1) ext-consts consts)
         ctx1 (assoc ctx1 :consts all-consts)
         ;; Pass 2: resolve field and array element types (deferring structs that
         ;; reference comptime-generated types until after run-comptime-forms)
         has-comptime? (boolean (some #(and (= :list (:k %)) (= "comptime" (:v (first (:items %))))) forms))
         structs0 (into {} (for [[t sh] (:structs ctx1)]
                             (if (:imported? sh)
                               [t sh]
                               (try
                                 (let [fields (resolve-fields ctx1 sh)
                                       fmap (into {} (map (fn [[fnm fz fty]] [fnm {:z fz :ty fty}]) fields))]
                                   [t (assoc sh :fields fields :field-map fmap)])
                                 (catch clojure.lang.ExceptionInfo x
                                   (if (and has-comptime? (= :E206 (:malm/error (ex-data x))))
                                     [t (assoc sh :pending? true)]
                                     (throw x)))))))
         arrays0 (into {} (for [[t sh] (:arrays ctx1)]
                            (if (:imported? sh)
                              [t sh]
                              (let [ln (or (:len sh)
                                           (let [k (get all-consts (:v (:len-node sh)))]
                                             (when-not (and k (= :lit (:op k)) (int-type? (:ty k)) (<= 1 (:v k) 1048576))
                                               (fail :E207 (str "defarray length " (:v (:len-node sh)) " must be an integer constant in 1..1048576") (:len-node sh)))
                                             (:v k)))]
                                [t (assoc sh :len ln :elem (no-slice (parse-type ctx1 (r/type-text (:elem-node sh)) (:elem-node sh)) "an element" (:elem-node sh)))]))))
         unions0 (into {} (for [[t sh] (:unions ctx1)]
                            (if (:imported? sh)
                              [t sh]
                              [t (assoc sh :payload (into {} (for [[v tn] (:payload-nodes sh)]
                                                               [v (no-slice (parse-type ctx1 (r/type-text tn) tn) "a payload" tn)])))])))
         ctx (assoc ctx1 :structs structs0 :arrays arrays0 :unions unions0)
         ;; Phase-2 comptime evaluation: can inspect resolved types via (type-info T) and emit new defs!
         ct-generated (run-comptime-forms ctx forms)
         ;; Register any structs/enums/unions/arrays/consts emitted by (comptime ...)
         ct-shells (keep #(when (= :list (:k %)) (register-type-shell ctx %)) ct-generated)
         shells (into (vec shells) ct-shells)
         ctx (reduce (fn [c sh]
                       (case (:kind sh)
                         :enum (assoc-in c [:enums (:ty sh)] sh)
                         :array (let [ln (or (:len sh)
                                             (let [k (get (:consts c) (:v (:len-node sh)))]
                                               (when-not (and k (= :lit (:op k)) (int-type? (:ty k)) (<= 1 (:v k) 1048576))
                                                 (fail :E207 (str "defarray length " (:v (:len-node sh)) " must be an integer constant in 1..1048576") (:len-node sh)))
                                               (:v k)))]
                                  (assoc-in c [:arrays (:ty sh)]
                                            (assoc sh :len ln :elem (no-slice (parse-type c (r/type-text (:elem-node sh)) (:elem-node sh)) "an element" (:elem-node sh)))))
                         :union (assoc-in c [:unions (:ty sh)]
                                          (assoc sh :payload (into {} (for [[v tn] (:payload-nodes sh)]
                                                                        [v (no-slice (parse-type c (r/type-text tn) tn) "a payload" tn)]))))
                         :struct (let [fields (resolve-fields c sh)
                                       fmap (into {} (map (fn [[fnm fz fty]] [fnm {:z fz :ty fty}]) fields))]
                                   (assoc-in c [:structs (:ty sh)] (assoc sh :fields fields :field-map fmap)))
                         c))
                     ctx ct-shells)
         ;; Now resolve any structs deferred because they referenced comptime-generated types
         structs (into {} (for [[t sh] (:structs ctx)]
                            (if (:pending? sh)
                              (let [fields (resolve-fields ctx sh)
                                    fmap (into {} (map (fn [[fnm fz fty]] [fnm {:z fz :ty fty}]) fields))]
                                [t (-> sh (dissoc :pending?) (assoc :fields fields :field-map fmap))])
                              [t sh])))
         ctx (assoc ctx :structs structs)
         arrays (:arrays ctx)
         unions (:unions ctx)
         _ (check-type-cycles structs arrays unions)
         ct-ext-consts (into {} (map #(parse-defextern-const ctx %)
                                     (filter #(and (= :list (:k %)) (= "defextern-const" (:v (first (:items %))))) ct-generated)))
         ctx (update ctx :consts merge ct-ext-consts)
         ct-const-forms (filter #(and (= :list (:k %)) (= "defconst" (:v (first (:items %))))) ct-generated)
         consts (reduce (fn [m n]
                          (let [[_ nm v] (:items n)
                                t (parse-type ctx (:tag nm) nm)
                                e (cond (#{:int :float :bool :kw :str} (:k v))
                                        (nontail (update ctx :consts merge m) {:fns {} :locals {}} v t)
                                        (and (= :list (:k v)) (int-type? t))
                                        (let [x (nontail (update ctx :consts merge m) {:fns {} :locals {}} (binarize v) t)
                                              nv (fold-const x v)]
                                          {:op :lit :v nv :ty t})
                                        :else (nontail (update ctx :consts merge m) {:fns {} :locals {}} v t))]
                            (assoc m (:v nm) (assoc e :name (:v nm) :const (if module? (public-name (:v nm) nm) (:v nm))))))
                        consts ct-const-forms)
         const-forms (concat const-forms ct-const-forms)
         ctx (assoc ctx :consts (merge (:consts ctx) consts))
         ctx (reduce (fn [c [g gi]] (if (:imported? gi) c (assoc-in c [:generics g] (generic-struct c gi)))) ctx (:generics ctx))
         ;; Check tags on local defstruct forms
         _ (doseq [[_ st] structs :when (not (:imported? st))
                   :let [nd (:node st)]]
             (check-tags (dissoc nd :items) false)
             (check-tags (dissoc (:fvec st) :items) false)
             (doseq [f (:items (:fvec st))] (check-tags f true))
             (when (:opt st) (check-tags (:opt st) false)))
         all-forms (concat forms ct-generated)
         ext-fn-forms (filter #(and (= :list (:k %)) (= "defextern" (:v (first (:items %))))) all-forms)
         ext-fn-sigs (into {} (map (fn [n] (let [s (parse-defextern ctx n)] [(:name s) s])) ext-fn-forms))
         machine-forms (filter #(and (= :list (:k %)) (= "defmachine" (:v (first (:items %))))) all-forms)
         hotswap-forms (filter #(and (= :list (:k %)) (= "defhotswap" (:v (first (:items %))))) all-forms)
         uniform-forms (filter #(and (= :list (:k %)) (= "defuniform" (:v (first (:items %))))) all-forms)
         shader-forms (filter #(and (= :list (:k %)) (= "defshader" (:v (first (:items %))))) all-forms)
         codec-forms (filter #(and (= :list (:k %)) (= "defcodec" (:v (first (:items %))))) all-forms)
         native-forms (filter #(and (= :list (:k %)) (= "defnative" (:v (first (:items %))))) all-forms)
         shader-consts (into {}
                             (for [n shader-forms
                                   :let [nm (second (:items n))]
                                   :when (= :sym (:k nm))
                                   :let [z (public-name (:v nm) nm)]]
                               [(:v nm) {:op :extern-const :zig-ref z :ty :cstr :name (:v nm) :const z :shader-const true}]))
         ctx (update ctx :consts merge shader-consts)
         uniforms-list (mapv #(parse-defuniform ctx %) uniform-forms)
         uniforms-map (into {} (map (juxt :ty identity) uniforms-list))
         fn-forms (remove #(and (= :list (:k %))
                                (#{"defstruct" "defarray" "defenum" "deferror" "defunion" "defconst" "defmachine" "defhotswap" "defuniform" "defshader" "defcodec" "defnative" "defgeneric"
                                   "use" "ns" "zig-import" "defopaque" "defextern" "defextern-const" "defcomptime" "comptime"}
                                 (:v (first (:items %)))))
                          all-forms)
         sigs (mapv #(signature ctx %) fn-forms)
         _ (doseq [[nm ss] (group-by :name sigs)]
             (when (> (count ss) 1) (fail :E303 (str "defined twice: " nm) (:node (second ss)))))
         _ (doseq [s sigs]
             (when (or (contains? structs (keyword (:name s))) (contains? arrays (keyword (:name s)))
                       (contains? (:enums ctx) (keyword (:name s))) (contains? unions (keyword (:name s)))
                       (contains? consts (:name s))
                       (contains? (:generics ctx) (:name s)))
               (fail :E303 (str "defined twice: " (:name s)) (:node s))))
         _ (when require-main? (check-main all-forms sigs))
         ctx (reduce (fn [c [g gi]] (if (:imported? gi) c (assoc-in c [:generics g] (generic-sigs c gi)))) ctx (:generics ctx))
         ;; a module's public Zig names: structs, enums, arrays, constants, defns, generics
         _ (when module?
             (doseq [[z ds] (group-by first (concat (map (fn [s] [(:z s) (:node s)])
                                                         (remove :imported? (vals (merge structs (:enums ctx) unions arrays))))
                                                    (map (fn [gi] [(:z gi) (:node gi)]) (remove :imported? (vals (:generics ctx))))
                                                    (map (fn [[nm k]] [(:const k) nm]) consts)
                                                    (keep (fn [s] (when (:pub s) [(:pub s) (:node s)])) sigs)))
                     :when (> (count ds) 1)]
               (fail :E226 (str "two definitions are " z " in Zig") (let [x (second (second ds))] (if (map? x) x {:span [0 0]})))))
         _ (doseq [s sigs] (tag-check-fn s))
         _ (doseq [gi (remove :imported? (vals (:generics ctx))) s (vals (:fns gi))] (tag-check-fn s))
         fns (merge imported-fn-sigs ext-fn-sigs (into {} (map (juxt :name identity) sigs)))
         machines (mapv #(check-machine ctx fns structs %) machine-forms)
         _ (doseq [m machine-forms] (check-tags m false))
         ;; Pass 3: check struct invariants (with fns in scope)
         structs-checked (into {} (for [[t st] structs]
                                    [t (if (:imported? st)
                                         st
                                         (check-struct-opts ctx fns st #{"invariant" "defaults" "methods" "extern" "linear"}))]))
         ctx (assoc ctx :structs structs-checked)
         hotswaps (mapv #(check-hotswap ctx fns structs-checked %) hotswap-forms)
         _ (doseq [h hotswap-forms] (check-tags h false))
         ctx (reduce (fn [c [g gi]]
                       (if (:imported? gi)
                         c
                         (assoc-in c [:generics g :struct]
                                   (check-struct-opts (assoc c :gscope gi) (merge fns (:fns gi)) (:struct gi) #{"invariant" "defaults"}))))
                     ctx (:generics ctx))
         ;; Pass 4: check function contracts and bodies
         ;; one error per broken defn, all of them (malm check reports each)
         typed (let [rs (mapv (fn [s]
                                (try [(check-fn ctx fns s)]
                                     (catch clojure.lang.ExceptionInfo x
                                       (if (:malm/error (ex-data x))
                                         [nil (assoc (ex-data x) :message (ex-message x) :fn (:name s))]
                                         (throw x)))))
                              sigs)
                     errs (keep second rs)]
                 (when (seq errs)
                   (throw (ex-info (:message (first errs)) (assoc (first errs) :malm/errors (vec errs)))))
                 (mapv first rs))
         ;; Pass 4b: enforce ^:total effect rules (no alloc/FFI, bounded loops, no recursion, total callees)
         _ (let [by-name (into {} (map (juxt :name identity) typed))
                 sig-by-name fns
                 sig-node (into {} (map (juxt :name :node) sigs))
                 calls-of (fn [f]
                            (->> (tree-seq coll? seq (:body f))
                                 (keep #(when (and (map? %) (= :call (:op %))) (:name %)))
                                 distinct vec))
                 total-fns (filter :total typed)]
             (doseq [f total-fns
                     :let [nd (get sig-node (:name f))]]
               (doseq [x (tree-seq coll? seq (:body f)) :when (and (map? x) (:op x))]
                 (when (#{:zig-expr :deref :addr :addr-mut :ptr-cast :container-of :alloc :free} (:op x))
                   (fail :E235 (str "^:total function " (:name f) " cannot use " (name (:op x))) nd))
                 (when (and (= :loop (:op x)) (not (or (:max x) (:bound x) (:variant x))))
                   (fail :E235 (str "^:total function " (:name f) " has an unbounded loop (add :max, :bound or :variant)") nd)))
               (doseq [cname (calls-of f)
                       :let [csig (get sig-by-name cname)]]
                 (when (:alloc csig)
                   (fail :E235 (str "^:total function " (:name f) " cannot call ^:alloc function " cname) nd))
                 (when (and csig (not (:total csig)))
                   (fail :E235 (str "^:total function " (:name f) " can only call ^:total functions (" cname " is not ^:total)") nd))))
             ;; Cycle check among ^:total functions (no direct or mutual recursion)
             (letfn [(dfs [nm path]
                       (when-let [f (get by-name nm)]
                         (doseq [c (calls-of f)]
                           (when (contains? path c)
                             (fail :E235 (str "^:total function " nm " cannot recurse (cycle through " c ")") (get sig-node nm)))
                           (when (contains? by-name c)
                             (dfs c (conj path c))))))]
               (doseq [f total-fns] (dfs (:name f) #{(:name f)}))))
         shaders (mapv #(check-shader ctx fns uniforms-map %) shader-forms)
         codecs (mapv #(check-codec ctx fns structs-checked %) codec-forms)
         natives (mapv #(check-native ctx fns %) native-forms)
         generics (vec (for [sh shells :when (= :generic (:kind sh))
                             :let [gi (get (:generics ctx) (:name sh))]]
                         (assoc gi :fns (mapv #(check-fn (assoc ctx :gscope gi) (merge fns (:fns gi)) %)
                                              (sort-by #(first (:span (:node %))) (vals (:fns gi)))))))
         struct-order (vec (keep #(when (= :struct (:kind %)) (structs-checked (:ty %))) shells))
         array-order (vec (keep #(when (= :array (:kind %)) (arrays (:ty %))) shells))]
     {:fns typed
      :imported-fns imported-fn-defs
      :imports imports
      :opaques opaques
      :enums (vec (keep #(when (= :enum (:kind %)) %) shells))
      :enum-map (:enums ctx)
      :unions (vec (keep #(when (= :union (:kind %)) (unions (:ty %))) shells))
      :union-map unions
      :consts (into (mapv consts (map #(:v (second (:items %))) const-forms))
                    (vals shader-consts))
      :structs struct-order
      :arrays array-order
      :machines machines
      :hotswaps hotswaps
      :uniforms uniforms-list
      :uniform-map uniforms-map
      :shaders shaders
      :codecs codecs
      :natives natives
      :struct-map structs-checked
      :array-map arrays
      :generics generics
      :generic-map (into {} (map (juxt :name identity) generics))})))
