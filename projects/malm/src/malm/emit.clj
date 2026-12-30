(ns malm.emit
  (:require [clojure.string :as str]
            [malm.check :as c]
            [malm.glsl :as glsl]
            [malm.snabb :as sb]))

(def ^:dynamic *types* {:struct-map {} :array-map {} :enum-map {} :generic-map {} :union-map {} :opaques {}})
(def ^:dynamic *self*
  "Inside a generic's struct: its own instance, which Zig names @This()."
  nil)
(def ^:dynamic *uses* {})
(def ^:dynamic *labels* nil)
(def ^:dynamic *blocks*
  "Where a break to each enclosing block goes, by label: a continuation k
  ({:return true} or {:break zig-label}). A block in tail position has no
  Zig label of its own, its breaks hand their value straight to its k."
  {})
(def ^:dynamic *module?*
  "Emitting a module (emit-module): its structs are pub, and it has no main."
  false)
(def ^:dynamic *comptime*
  "True inside a generic's comptime :requires block."
  false)
(def ^:dynamic *proved-fns*
  "Set of function names unconditionally proved by Z3 (--proved-elide)."
  nil)
(def ^:dynamic *elide-checks*
  "True while emitting the body of a Z3-proved function under --proved-elide."
  false)
(def ^:dynamic *force-safe-mode*
  "When non-nil (true/false), overrides safe_mode in emitted helpers for analysis builds."
  nil)
(def ^:dynamic *runtime-safety-off*
  "When true, emits @setRuntimeSafety(false) at the start of every emitted defn (for ReleaseFast/ReleaseSmall IR capture)."
  false)
(def ^:dynamic *mut-tagged?*
  "When true, AST nodes carry bottom-up :mut? from malm.check, making mutates? O(1)."
  false)

(defn zig-str [^String s]
  (let [sb (StringBuilder.)]
    (.append sb \")
    (dotimes [i (count s)]
      (let [c (.charAt s i)]
        (case c
          \\ (.append sb "\\\\")
          \" (.append sb "\\\"")
          \newline (.append sb "\\n")
          \return (.append sb "\\r")
          \tab (.append sb "\\t")
          (if (= 0 (int c))
            (.append sb "\\x00")
            (.append sb c)))))
    (.append sb \")
    (.toString sb)))

(declare zty struct-has-inv?)

(defn const-expr?
  "True when e is a pure compile-time constant that const-expr can emit
  without rt() calls (so Zig/LLVM can hoist constant arrays to .rodata)."
  [e]
  (case (:op e)
    (:lit :uninit :none :nan :zeroes :extern-const :str-lit :empty-buf :union-lit) true
    :enum-lit (not (get-in *types* [:enum-map (:ty e) :error?]))
    (:arr-repeat :simd-splat) (const-expr? (:v e))
    (:arr-lit :simd-vec) (every? const-expr? (:args e))
    :struct-lit (and (not (struct-has-inv? (:struct e)))
                     (every? const-expr? (:args e)))
    false))

(defn const-expr
  "A struct field default: a comptime value, as Zig wants there (no rt)."
  [e]
  (case (:op e)
    :uninit "undefined"
    :none "null"
    :nan (str "std.math.nan(" (name (:ty e)) ")")
    :zeroes (str "std.mem.zeroes(" (zty (:ty e)) ")")
    :extern-const (:zig-ref e)
    :str-lit (zig-str (:v e))
    :enum-lit (str "." (:vz e))
    :empty-buf "&.{}"
    :union-lit (str "." (:vz e))
    :arr-repeat (str "@splat(" (const-expr (:v e)) ")")
    :arr-lit (str ".{ " (str/join ", " (map const-expr (:args e))) " }")
    :simd-splat (str "@splat(" (const-expr (:v e)) ")")
    :simd-vec (str ".{ " (str/join ", " (map const-expr (:args e))) " }")
    :struct-lit (str ".{ " (str/join ", " (map (fn [fz a] (str "." fz " = " (const-expr a))) (:fzs e) (:args e))) " }")
    :lit (str (:v e))))

(defn zty [t]
  (cond (c/opt? t) (str "?" (zty (second t)))
        (c/slice? t) (str "[]const " (zty (second t)))
        (c/buf? t) (str "[]" (zty (second t)))
        (c/vec? t) (str "@Vector(" (second t) ", " (zty (nth t 2)) ")")
        (c/ptr-type? t) (str ({:ptr "*const " :ptr-mut "*" :c-ptr "[*c]const " :c-ptr-mut "[*c]"} (first t))
                             (zty (second t)))
        (= t :anyopaque) "anyopaque"
        (= t :cstr) "[:0]const u8"
        (or (c/tparam? t) (c/cparam? t)) (c/gparam-z (second t) (nth t 2))
        (integer? t) (str t)
        (c/inst? t) (if (= t *self*)
                      "@This()"
                      (str (:z (get (:generic-map *types*) (second t))) "(" (str/join ", " (map zty (nth t 2))) ")"))
        (c/err-union? t) (str (zty (nth t 2)) "!" (zty (second t)))
        (= t :bool) "bool"
        (contains? (:opaques *types*) t) (:z (get (:opaques *types*) t))
        (contains? (:enum-map *types*) t) (:z (get (:enum-map *types*) t))
        (contains? (:union-map *types*) t) (:z (get (:union-map *types*) t))
        (or (c/int-type? t) (c/float-type? t)) (name t)
        (contains? (:struct-map *types*) t) (:z (get (:struct-map *types*) t))
        (contains? (:array-map *types*) t) (:z (get (:array-map *types*) t))
        :else (name t)))

(defn uty [t] (str "u" (subs (name t) 1)))

(def zig-op {"+" "+" "-" "-" "*" "*" "/" "/" "+%" "+%" "-%" "-%" "*%" "*%"
             "bit-and" "&" "bit-or" "|" "bit-xor" "^" "<" "<" "<=" "<="
             ">" ">" ">=" ">=" "=" "==" "not=" "!=" "and" "and" "or" "or"})

(defn children [e]
  (case (:op e)
    (:lit :str-lit :nan :local :ref :old :uninit :enum-lit :none :cparam :empty-buf :union-lit :extern-const :zeroes) []
    (:cref :aget-ref :nan? :addr :deref :ptr-cast :prove :consume) [(:e e)]
    :addr-mut (vec (keep :idx (:path e)))
    :container-of [(:p e)]
    :zig-expr (:args e)
    (:defer :on-err) [(:body e)]
    :simd-splat [(:v e)]
    (:simd-vec :simd-fma) (:args e)
    :simd-lane [(:v e) (:idx e)]
    :simd-hadd [(:v e)]
    :simd-shuffle [(:a e) (:b e)]
    (:gpu-length :gpu-normalize :gpu-sign) [(:v e)]
    (:gpu-dot :gpu-clamp :gpu-mix :gpu-smoothstep) (:args e)
    :alloc [(:n e)]
    :free [(:e e)]
    (:some :union-val :err) [(:v e)]
    :ok (if (:v e) [(:v e)] [])
    (:try :inv-chk) [(:e e)]
    :or-else [(:e e) (:v e)]
    :if-some [(:e e) (:a e) (:b e)]
    :match (into [(:e e)] (map second (:cases e)))
    :subslice [(:s e) (:lo e) (:hi e)]
    :len [(:e e)]
    :sget [(:arr e) (:idx e)]
    (:let :let-mut) (conj (mapv #(nth % 2) (:binds e)) (:body e))
    :set (conj (vec (keep :idx (:path e))) (:v e))
    :if [(:c e) (:a e) (:b e)]
    :do (conj (:stmts e) (:ret e))
    :loop (cond-> (conj (mapv #(nth % 2) (:binds e)) (:body e))
            (:bound e) (conj (:bound e))
            (:variant e) (conj (:variant e))
            (seq (:invariant e)) (into (:invariant e)))
    :for (cond-> [(:lo e) (:hi e) (:body e)]
           (seq (:invariant e)) (into (:invariant e)))
    (:recur :prim :call :struct-lit :arr-lit) (:args e)
    :block [(:body e)]
    :break [(:v e)]
    (:as :trunc :field) [(:e e)]
    :with [(:e e) (:v e)]
    :arr-repeat [(:v e)]
    :aget [(:arr e) (:idx e)]
    :aset [(:arr e) (:idx e) (:v e)]))

;; a statement with no effect is dropped: a local, a literal, a generic's
;; value parameter (Zig rejects _ = p; for a parameter read elsewhere)
(defn discarded? [e] (#{:local :lit :cparam} (:op e)))

(defn- use-counts-into!
  [acc e]
  (let [op (:op e)
        acc (cond
              (#{:local :ref :old} op)
              (let [k (:z e)] (assoc! acc k (inc (get acc k 0))))
              (#{:set :addr-mut} op)
              (let [k (:root e)] (assoc! acc k (inc (get acc k 0))))
              :else acc)]
    (if (= :do op)
      (let [acc (reduce (fn [a s] (if (discarded? s) a (use-counts-into! a s))) acc (:stmts e))]
        (use-counts-into! acc (:ret e)))
      (reduce use-counts-into! acc (children e)))))

(defn use-counts
  "How often each local is read in runtime code, leaving out dropped statements."
  [e]
  (persistent! (use-counts-into! (transient {}) e)))

(defn use-counts-many
  "Single-pass use-counts across a collection of expressions."
  [es]
  (persistent! (reduce use-counts-into! (transient {}) es)))

(defn label [] (str "blk" (swap! *labels* inc)))

(defn unused
  "Zig's discard of an unread local z of type t. An error or error union
  can't be discarded as a value, only by its address."
  [z t]
  (when-not (pos? (get *uses* z 0))
    (if (or (c/err-union? t) (get-in *types* [:enum-map t :error?]))
      (str " _ = &" z ";")
      (str " _ = " z ";"))))

(defn capture
  "An if-some's payload capture: _ when the body never reads it."
  [z]
  (if (pos? (get *uses* z 0)) z "_"))

(defn variant-z
  "The Zig name of variant v of the enum or union match e switches on."
  [e v]
  (let [t (:ty (:e e))]
    (or (get-in *types* [:enum-map t :vz v]) (get-in *types* [:union-map t :vz v]))))

(defn arm
  "A switch prong's head for variant v of match e: an error set's errors
  are Name.v, other variants .v; a bound payload is captured."
  [e v]
  (let [en (get-in *types* [:enum-map (:ty (:e e))])
        z (get (:binds e) v)]
    (str (if (:error? en) (:z en) "") "." (variant-z e v) " => "
         ;; Zig refuses |_| in a prong: an unread payload is not captured
         (when (and z (not= "_" (capture z))) (str "|" z "| ")))))

(defn err-cases
  "An error-union match's [ok-body err-body], and the captures of each."
  [e]
  (let [cs (into {} (:cases e))
        cap #(if-let [z (get (:binds e) %)] (capture z) "_")]
    [(cs "ok") (cs "err") (cap "ok") (cap "err")]))

(declare expr tail struct-has-inv? emit-uniforms)

(defn uninit-lit?
  "A struct literal with an (uninit A) field and no invariant to check."
  [e]
  (and (= :struct-lit (:op e))
       (some #(= :uninit (:op %)) (:args e))
       (not (struct-has-inv? (:struct e)))))

(defn decls
  "A let's (const) or let-mut's (var) bindings. A var bound to a struct
  literal with uninit fields starts undefined and has its other fields
  assigned in order: as one literal, Zig 0.17 in ReleaseSafe zeroes the
  whole struct first (a 516-byte memset per call in segel's Boxes.subtract,
  T503). The variable is not in scope in its own fields, so the order of
  their effects stays left to right."
  [binds kw]
  (apply str (for [[z t init] binds]
               (if (and (= kw "var") (uninit-lit? init))
                 (str "var " z ": " (zty t) " = undefined; _ = &" z "; "
                      (apply str (for [[fz a] (map vector (:fzs init) (:args init))
                                       :when (not= :uninit (:op a))]
                                   (str z "." fz " = " (expr a) "; "))))
                 (str kw " " z ": " (if (= :aget-ref (:op init)) (str "*const " (zty t)) (zty t)) " = " (expr init) ";"
                      (if (= kw "var") (str " _ = &" z ";") (unused z t)) " ")))))

(defn jump
  "The Zig expression (of type noreturn) that hands v to k: {:return true}
  or {:break label}."
  [k v]
  (if (:return k) (str "return " v) (str "break :" (:break k) " " v)))

(defn deliver
  "The statement that hands v to k."
  [k v]
  (str (jump k v) ";"))

(defn struct-info
  "The checked struct type t is: a defstruct, or a generic's struct."
  [t]
  (if (c/inst? t)
    (:struct (get (:generic-map *types*) (second t)))
    (get (:struct-map *types*) t)))

(defn struct-has-inv? [sty]
  (boolean (seq (:invariant (struct-info sty)))))

(defn inv-fn
  "The Zig name of struct type t's check_ (by value) or inv_ (in place)
  function: a generic's are declarations of its struct."
  [t kind]
  (if (c/inst? t)
    (str (zty t) "." kind "_self")
    (str kind "_" (zty t))))

(defn mutates?
  "e contains a set! or &mut ref: evaluating it can change a let-mut variable."
  [e]
  (if *mut-tagged?*
    (boolean (:mut? e))
    (boolean (some #(#{:set :ref} (:op %)) (tree-seq (comp seq children) children e)))))

(defn hoist-ty [o]
  (case (:op o)
    :ref (str "*" (zty (:ty o)))
    :cref (str "*const " (zty (:ty o)))
    :inv-chk (hoist-ty (:e o))
    (zty (:ty o))))

(defn hoist
  "Operands ops as Zig expressions handed to k. When an operand after the
  first writes a let-mut variable, each is first bound to a const in order:
  Zig may pass a by-value operand by reference (or take its address, as
  maget does), and the write would show through it, where Malm evaluates
  operands left to right into values."
  [ops k]
  (if (some mutates? (rest ops))
    (let [l (label)
          hs (mapv #(str "h" l "_" %) (range (count ops)))]
      (str l ": { "
           (apply str (map (fn [h o] (str "const " h ": " (hoist-ty o) " = " (expr o) "; ")) hs ops))
           "break :" l " " (k hs) "; }"))
    (k (mapv expr ops))))

(defn set-place
  "(set! place v), in the order malm.interp/set-place! gives. As a
  statement (stmt? true) it is a Zig block with no value, and a whole
  variable set from another variable is one assignment: no temporary, so
  no extra copy of a big struct. Any other value goes through a temporary
  first: Zig builds a value in its result location, and older Zigs read the
  half-written target in x = S{ .a = x.b, .b = x.a }. Zig 0.17 gets that
  case right (the corpus has it), so the temporary is defence, not a fix."
  [e & [stmt?]]
  (let [l (label)
        steps (:path e)
        is (into {} (keep-indexed (fn [j s] (when (:idx s) [j (str "i" l "_" j)])) steps))
        v (str "v" l)
        prefix (fn [n] (reduce (fn [acc j]
                                 (let [s (nth steps j)]
                                   (if (:idx s)
                                     (str acc "[@as(usize, @intCast(" (is j) "))]")
                                     (str acc "." (:field s)))))
                               (if (:ptr e) (str (:root e) ".*") (:root e)) (range n)))]
    (if (and stmt? (empty? steps) (= :local (:op (:v e))) (not= (:z (:v e)) (:root e)))
      (str (prefix 0) " = " (expr (:v e)) "; ")
     (str (if stmt? "{ " (str l ": { "))
          (apply str (for [[j s] (map-indexed vector steps) :when (:idx s)]
                       (str "const " (is j) ": " (zty (:ty (:idx s))) " = " (expr (:idx s)) "; ")))
          "const " v ": " (zty (:ty e)) " = " (expr (:v e)) "; "
          (when (and (seq is) (not *elide-checks*))
            (str "if (comptime safe_mode) { "
                 (apply str (for [[j s] (map-indexed vector steps) :when (:idx s)]
                               (str "if (mneg(" (is j) ") or " (is j) " >= " (if (:buf s) (str "(" (prefix j) ").len") (:len s)) ") @panic(\"index out of bounds\"); ")))
                 "} "))
          (prefix (count steps)) " = " v "; "
          (if stmt? "}" (str "break :" l " " v "; }"))))))

(defn addr-mut-place [e]
  (let [l (label)
        steps (:path e)
        is (into {} (keep-indexed (fn [j s] (when (:idx s) [j (str "i" l "_" j)])) steps))
        prefix (fn [n] (reduce (fn [acc j]
                                 (let [s (nth steps j)]
                                   (if (:idx s)
                                     (str acc "[@as(usize, @intCast(" (is j) "))]")
                                     (str acc "." (:field s)))))
                               (if (:ptr e) (str (:root e) ".*") (:root e)) (range n)))]
    (if (empty? is)
      (str "&" (prefix (count steps)))
      (str l ": { "
           (apply str (for [[j s] (map-indexed vector steps) :when (:idx s)]
                        (str "const " (is j) ": " (zty (:ty (:idx s))) " = " (expr (:idx s)) "; ")))
           "if (comptime safe_mode) { "
           (apply str (for [[j s] (map-indexed vector steps) :when (:idx s)]
                        (str "if (mneg(" (is j) ") or " (is j) " >= " (if (:buf s) (str "(" (prefix j) ").len") (:len s)) ") @panic(\"index out of bounds\"); ")))
           "} break :" l " &" (prefix (count steps)) "; }"))))

(defn subst-zig-expr [code args]
  (let [rendered (mapv expr args)]
    (loop [s code i (dec (count rendered))]
      (if (neg? i)
        s
        (recur (str/replace s (str "$" i) (nth rendered i)) (dec i))))))

(defn expr [e]
  (case (:op e)
    :set (set-place e)
    :lit (str "rt(" (zty (:ty e)) ", " (:v e) ")")
    :extern-const (:zig-ref e)
    :zeroes (str "std.mem.zeroes(" (zty (:ty e)) ")")
    :addr (let [sub (:e e)]
            (cond (and (= :local (:op sub)) (or (:ptr sub) (:cptr sub))) (:z sub)
                  (= :local (:op sub)) (str "&" (:z sub))
                  :else (str "&(" (expr sub) ")")))
    :addr-mut (addr-mut-place e)
    :deref (str "(" (expr (:e e)) ").*")
    :ptr-cast (str "@as(" (zty (:ty e)) ", @ptrCast(@alignCast(" (expr (:e e)) ")))")
    :container-of (str "@as(*" (:oz e) ", @fieldParentPtr(\"" (:fz e) "\", @as(*" (zty (:fty e)) ", @ptrCast(@alignCast(" (expr (:p e)) ")))))")
    :zig-expr (subst-zig-expr (:code e) (:args e))
    :str-lit (if (= [:slice :u8] (:ty e))
               (str "@as([]const u8, " (zig-str (:v e)) ")")
               (str "@as([:0]const u8, " (zig-str (:v e)) ")"))
    :nan (str "std.math.nan(" (name (:ty e)) ")")
    :nan? (str "std.math.isNan(" (expr (:e e)) ")")
    :simd-splat (str "@as(" (zty (:ty e)) ", @splat(" (expr (:v e)) "))")
    :simd-vec (str (zty (:ty e)) "{ " (str/join ", " (map expr (:args e))) " }")
    :simd-lane (if (= :lit (:op (:idx e)))
                 (str "(" (expr (:v e)) ")[" (:v (:idx e)) "]")
                 (str "maget(&(@as([" (:n e) "]" (zty (:ty e)) ", " (expr (:v e)) ")), " (expr (:idx e)) ")"))
    :simd-fma (str "@mulAdd(" (zty (:ty e)) ", " (str/join ", " (map expr (:args e))) ")")
    :simd-hadd (str "@reduce(.Add, " (expr (:v e)) ")")
    :simd-shuffle (let [n (:n e)
                        ms (map #(if (< % n) % (- -1 (- % n))) (:mask e))]
                    (str "@shuffle(" (zty (:elem e)) ", " (expr (:a e)) ", " (expr (:b e))
                         ", [" (count ms) "]i32{ " (str/join ", " ms) " })"))
    :gpu-dot (hoist (:args e) (fn [[a b]] (str "@reduce(.Add, " a " * " b ")")))
    :gpu-length (str "mlength(" (expr (:v e)) ")")
    :gpu-normalize (str "mnormalize(" (expr (:v e)) ")")
    :gpu-sign (str "msign(" (expr (:v e)) ")")
    :gpu-clamp (hoist (:args e) (fn [[x lo hi]] (str "@max(" lo ", @min(" hi ", " x "))")))
    :gpu-mix (hoist (:args e) (fn [[a b k]] (str "(" a " + (" b " - " a ") * " k ")")))
    :gpu-smoothstep (hoist (:args e) (fn [[e0 e1 x]] (str "msmoothstep(" e0 ", " e1 ", " x ")")))
    :local (if (or (:ptr e) (:cptr e)) (str (:z e) ".*") (:z e))
    :old (:old-z e)
    :prove (if *elide-checks*
             "{}"
             (str "{ if (comptime safe_mode) { if (!(" (expr (:e e)) ")) @panic(\"prove! failed\"); } }"))
    :consume (str "{ _ = " (expr (:e e)) "; }")
    :ref (if (:ptr e) (:z e) (str "&" (:z e)))
    :cref (let [sub (:e e)]
            (cond (and (= :local (:op sub)) (or (:ptr sub) (:cptr sub))) (:z sub)
                  (= :local (:op sub)) (str "&" (:z sub))
                  :else (str "&(" (expr sub) ")")))
    :prim (let [[a-node b-node] (:args e)
                f (:f e)]
            (case f
              ("and" "or") (str "(" (expr a-node) " " (zig-op f) " " (expr b-node) ")")
              "not" (str "!" (expr a-node))
              ("floor" "ceil" "round" "abs" "sqrt" "exp" "log" "sin" "cos") (str "@" f "(" (expr a-node) ")")
              (hoist [a-node b-node]
                     (fn [[a b]]
                       (case f
                         "quot" (str "@divTrunc(" a ", " b ")")
                         "rem" (str "mrem(" a ", " b ")")
                         "shl" (if *elide-checks*
                                 (str "(" a " << @as(std.math.Log2Int(@TypeOf(" a ")), @intCast(" b ")))")
                                 (str "mshl(" a ", " b ")"))
                         "shr" (if *elide-checks*
                                 (str "(" a " >> @as(std.math.Log2Int(@TypeOf(" a ")), @intCast(" b ")))")
                                 (str "mshr(" a ", " b ")"))
                         "min" (str "@min(" a ", " b ")")
                         "max" (str "@max(" a ", " b ")")
                         "=" (cond (or (c/int-type? (:ty a-node)) (c/float-type? (:ty a-node)) (= :bool (:ty a-node))
                                       (c/ptr-type? (:ty a-node)) (and (c/opt? (:ty a-node)) (c/ptr-type? (second (:ty a-node)))))
                                   (str "(" a " == " b ")")
                                   (or (= :cstr (:ty a-node)) (= [:slice :u8] (:ty a-node)))
                                   (str "std.mem.eql(u8, " a ", " b ")")
                                   (c/vec? (:ty a-node))
                                   (str "@reduce(.And, " a " == " b ")")
                                   :else (str "std.meta.eql(" a ", " b ")"))
                         "not=" (cond (or (c/int-type? (:ty a-node)) (c/float-type? (:ty a-node)) (= :bool (:ty a-node))
                                          (c/ptr-type? (:ty a-node)) (and (c/opt? (:ty a-node)) (c/ptr-type? (second (:ty a-node)))))
                                      (str "(" a " != " b ")")
                                      (or (= :cstr (:ty a-node)) (= [:slice :u8] (:ty a-node)))
                                      (str "(!std.mem.eql(u8, " a ", " b "))")
                                      (c/vec? (:ty a-node))
                                      (str "(!@reduce(.And, " a " == " b "))")
                                      :else (str "(!std.meta.eql(" a ", " b "))"))
                         (str "(" a " " (zig-op f) " " b ")"))))))
    :as (let [to (:ty e) from (:ty (:e e))
              conv (cond (and (c/float-type? to) (c/float-type? from)) "@floatCast"
                         (c/float-type? to) "@floatFromInt"
                         (c/float-type? from) "@intFromFloat"
                         :else "@intCast")]
          (str "@as(" (zty to) ", " conv "(" (expr (:e e)) "))"))
    :trunc (let [s (:ty (:e e)) d (:ty e)]
             (str "@as(" (zty d) ", @bitCast(@as(" (uty d) ", @truncate(@as(" (uty s) ", @bitCast(" (expr (:e e)) "))))))"))
    :struct-lit (hoist (:args e)
                       (fn [as]
                         (let [lit (str (zty (:ty e)) "{ "
                                        (str/join ", " (map (fn [fz a] (str "." fz " = " a)) (:fzs e) as))
                                        " }")]
                           (if (struct-has-inv? (:struct e))
                             (str (inv-fn (:struct e) "check") "(" lit ")")
                             lit))))
    :field (str "(" (expr (:e e)) ")." (:fz e))
    :with (let [l (label)
                v (str "w_" l)
                res (if (struct-has-inv? (:struct e)) (str (inv-fn (:struct e) "check") "(" v ")") v)]
            (str l ": { var " v ": " (zty (:ty e)) " = " (expr (:e e)) "; " v "." (:fz e) " = " (expr (:v e)) "; break :" l " " res "; }"))
    :uninit (str "@as(" (zty (:ty e)) ", undefined)")
    :arr-repeat (if (const-expr? (:v e))
                  (str "@as(" (:z e) ", @splat(@as(" (zty (:ty (:v e))) ", " (const-expr (:v e)) ")))")
                  (str "@as(" (:z e) ", @splat(" (expr (:v e)) "))"))
    :arr-lit (if (every? const-expr? (:args e))
               (str (:z e) "{ " (str/join ", " (map const-expr (:args e))) " }")
               (hoist (:args e) (fn [as] (str (:z e) "{ " (str/join ", " as) " }"))))
    :aget (hoist [(:arr e) (:idx e)] (fn [[a i]]
                                       (if *elide-checks*
                                         (str "(&(" a "))[@as(usize, @intCast(" i "))]")
                                         (str "maget(&(" a "), " i ")"))))
    :sget (hoist [(:arr e) (:idx e)] (fn [[a i]]
                                       (if *elide-checks*
                                         (str "(" a ")[@as(usize, @intCast(" i "))]")
                                         (str "msget(" a ", " i ")"))))
    :aget-ref (let [g (:e e)] (hoist [(:idx g)] (fn [[i]]
                                                  (if *elide-checks*
                                                    (str "&(&(" (expr (:arr g)) "))[@as(usize, @intCast(" i "))]")
                                                    (str "magetp(&(" (expr (:arr g)) "), " i ")")))))
    ;; an array parameter is sliced in place (&a): it lives for the whole
    ;; call, where a copy in a hoisted const would not
    :subslice (let [el (zty (second (:ty e)))]
                (if (:array? e)
                  (hoist [(:lo e) (:hi e)] (fn [[lo hi]]
                                             (if *elide-checks*
                                               (str "(&" (expr (:s e)) ")[@as(usize, @intCast(" lo "))..@as(usize, @intCast(" hi "))]")
                                               (str "msub(" el ", &" (expr (:s e)) ", " lo ", " hi ")"))))
                  (hoist [(:s e) (:lo e) (:hi e)] (fn [[s lo hi]]
                                                    (if *elide-checks*
                                                      (str "(" s ")[@as(usize, @intCast(" lo "))..@as(usize, @intCast(" hi "))]")
                                                      (str "msub(" el ", " s ", " lo ", " hi ")"))))))
    :len (str "@as(usize, (" (expr (:e e)) ").len)")
    :enum-lit (str (:z e) "." (:vz e))
    :none (str "@as(" (zty (:ty e)) ", null)")
    :some (str "@as(" (zty (:ty e)) ", " (expr (:v e)) ")")
    :or-else (str "((" (expr (:e e)) ") orelse (" (expr (:v e)) "))")
    :if-some (str "(if (" (expr (:e e)) ") |" (capture (:z e)) "| " (expr (:a e)) " else " (expr (:b e)) ")")
    :match (if (= :err-union (:kind e))
             (let [[a b ca cb] (err-cases e)]
               (str "(if (" (expr (:e e)) ") |" ca "| " (expr a) " else |" cb "| " (expr b) ")"))
             (str "(switch (" (expr (:e e)) ") { "
                  (str/join ", " (for [[v b] (:cases e)] (str (arm e v) (expr b))))
                  " })"))
    :union-lit (str "@as(" (:z e) ", ." (:vz e) ")")
    :union-val (str (:z e) "{ ." (:vz e) " = " (expr (:v e)) " }")
    :ok (str "@as(" (zty (:ty e)) ", " (if (:v e) (expr (:v e)) "{}") ")")
    :err (str "@as(" (zty (:ty e)) ", " (expr (:v e)) ")")
    :try (str "(try " (expr (:e e)) ")")
    :aset (hoist [(:arr e) (:idx e) (:v e)] (fn [[a i v]] (str "maset(" a ", " i ", " v ")")))
    :inv-chk (str (if (#{:ref :cref} (:op (:e e))) "mchkp(" "mchk(") (expr (:e e)) ")")
    :call (hoist (vec (map-indexed (fn [i a] (if (contains? (:inv-args e) i) {:op :inv-chk :e a :ty (:ty a)} a)) (:args e)))
                 (fn [as] (str (when-let [o (:owner e)] (str (zty o) ".")) (or (:zig-fn e) (:fn e))
                                         "(" (str/join ", " (cond-> (vec as) (:alloc e) (conj "__alloc"))) ")")))
    :cparam (if *comptime* (:z e) (str "rt(" (zty (:ty e)) ", " (:z e) ")"))
    :empty-buf (str "@as(" (zty (:ty e)) ", &.{})")
    :alloc (str "(__alloc.alloc(" (zty (:elem e)) ", " (expr (:n e)) ") catch null)")
    :free (str "__alloc.free(" (expr (:e e)) ")")
    :if (str "(if (" (expr (:c e)) ") " (expr (:a e)) " else " (expr (:b e)) ")")
    :block (let [l (:label e)]
             (binding [*blocks* (assoc *blocks* l {:break l})]
               (str l ": { " (tail (:body e) {:break l}) " }")))
    :break (jump (get *blocks* (:label e)) (expr (:v e)))
    ;; a branch that always jumps away gives its block no value: Zig wants
    ;; no label then, and the block is noreturn
    (if (= :never (:ty e))
      (str "{ " (tail e {}) " }")
      (let [l (label)] (str l ": { " (tail e {:break l}) " }")))))

(defn for-stmt
  "A for-range as a Zig statement: i counts up from lo to hi (evaluated once,
  after lo), with no check per iteration. Its :max is one check before the
  loop, in safe builds."
  [e]
  (let [id (:id e)
        z (:z e)
        t (zty (:ty (:lo e)))
        hz (str "_hi" id)
        b (:body e)
        l (label)]
    (str "{ var " z ": " t " = " (expr (:lo e)) "; const " hz ": " t " = " (expr (:hi e)) "; "
         (when (and (:max e) (not *elide-checks*))
           (str "if (comptime safe_mode) { if (" hz " > " z " and @as(i128, " hz ") - @as(i128, " z ") > " (:max e) ") @panic(\"loop bound exceeded\"); } "))
         "while (" z " < " hz ") : (" z " += 1) { "
         (when (and (seq (:invariant e)) (not *elide-checks*))
           (str "if (comptime safe_mode) { "
                (apply str (for [iv (:invariant e)] (str "if (!(" (expr iv) ")) @panic(\"loop invariant failed\"); ")))
                "} "))
         (if (= :never (:ty b))
           (str "{ " (tail b {}) " }")
           (str "_ = " l ": { " (tail b {:break l}) " };"))
         " } }")))

(defn tail [e k]
  (case (:op e)
    :for (str (for-stmt e) " " (deliver k "{}"))
    :if-some (str "if (" (expr (:e e)) ") |" (capture (:z e)) "| { " (tail (:a e) k) " } else { " (tail (:b e) k) " }")
    :match (if (= :err-union (:kind e))
             (let [[a b ca cb] (err-cases e)]
               (str "if (" (expr (:e e)) ") |" ca "| { " (tail a k) " } else |" cb "| { " (tail b k) " }"))
             (str "switch (" (expr (:e e)) ") { "
                  (apply str (for [[v b] (:cases e)] (str (arm e v) "{ " (tail b k) " }, ")))
                  "}"))
    :let (str "{ " (decls (:binds e) "const") (tail (:body e) k) " }")
    :let-mut (str "{ " (decls (:binds e) "var") (tail (:body e) k) " }")
    :if (str "if (" (expr (:c e)) ") { " (tail (:a e) k) " } else { " (tail (:b e) k) " }")
    :do (str (apply str (for [s (:stmts e) :when (not (discarded? s))]
                          (case (:op s)
                            :set (str (set-place s true) " ")
                            :for (str (for-stmt s) " ")
                            :prove (if *elide-checks*
                                     ""
                                     (str "if (comptime safe_mode) { if (!(" (expr (:e s)) ")) @panic(\"prove! failed\"); } "))
                            :consume (str "_ = " (expr (:e s)) "; ")
                            :defer (let [l (label)] (str "defer { _ = " l ": { " (tail (:body s) {:break l}) " }; } "))
                            :on-err (let [l (label)] (str "errdefer { _ = " l ": { " (tail (:body s) {:break l}) " }; } "))
                            (str "_ = " (expr s) "; "))))
             (tail (:ret e) k))
    :loop (let [id (:id e)
                mx (when-not *elide-checks* (:max e))
                bd (when-not *elide-checks* (or (:bound e) (:variant e)))
                invs (when-not *elide-checks* (:invariant e))
                has-rec (some #(and (= :recur (:op %)) (= id (:id %))) (tree-seq (comp seq children) children e))]
            (str "{ " (decls (:binds e) "var")
                 (when mx (str "var _it" id ": u32 = 0; _ = &_it" id "; "))
                 (when (seq invs)
                   (str "if (comptime safe_mode) { "
                        (apply str (for [iv invs] (str "if (!(" (expr iv) ")) @panic(\"loop invariant failed\"); ")))
                        "} "))
                 (when bd (str "var _bd" id ": " (zty (:ty bd)) " = if (comptime safe_mode) " (expr bd) " else 0; _ = &_bd" id "; "
                               "if (comptime safe_mode) { if (mneg(_bd" id ")) @panic(\"loop bound exceeded\"); } "))
                 (when has-rec (str "lp" id ": "))
                 "while (true) { " (tail (:body e) (assoc-in k [::loops id] e)) " } }"))
    :recur (let [lp (get (::loops k) (:id e))
                 id (:id e)
                 ts (map #(str "t" id "_" %) (range (count (:args e))))
                 vs (map first (:binds lp))
                 bd (when-not *elide-checks* (or (:bound lp) (:variant lp)))
                 invs (when-not *elide-checks* (:invariant lp))]
             (str "{ " (apply str (map (fn [t a] (str "const " t " = " (expr a) "; ")) ts (:args e)))
                  (apply str (map (fn [v t] (str v " = " t "; ")) vs ts))
                  (when (and (:max lp) (not *elide-checks*))
                    (str "if (comptime safe_mode) { _it" id " += 1; if (_it" id " > " (:max lp) ") @panic(\"loop bound exceeded\"); } "))
                  (when (seq invs)
                    (str "if (comptime safe_mode) { "
                         (apply str (for [iv invs] (str "if (!(" (expr iv) ")) @panic(\"loop invariant failed\"); ")))
                         "} "))
                  (when bd
                    (str "if (comptime safe_mode) { const _nb" id " = " (expr bd) "; if (mneg(_nb" id ") or _nb" id " >= _bd" id ") @panic(\"loop bound exceeded\"); _bd" id " = _nb" id "; } "))
                  "continue :lp" id "; }"))
    :block (binding [*blocks* (assoc *blocks* (:label e) k)]
             (tail (:body e) k))
    :break (deliver (get *blocks* (:label e)) (expr (:v e)))
    (deliver k (expr e))))

(defn inv-fns
  "A struct's check_ and inv_ functions, named for nm, of Zig type zt."
  [nm zt fields invariant]
  (let [used-f (use-counts-many invariant)]
    (binding [*uses* used-f]
      (str "fn check_" nm "(inv_s: " zt ") " zt " {\n"
           "    inv_" nm "(&inv_s);\n"
           "    return inv_s;\n}\n"
           "inline fn inv_" nm "(inv_s: *const " zt ") void {\n"
           "    if (comptime safe_mode) {\n"
           (apply str (for [[_ fz _] fields :when (pos? (get used-f fz 0))]
                        (str "        const " fz " = inv_s." fz ";\n")))
           (apply str (for [inv invariant] (str "        if (!(" (expr inv) ")) @panic(\"struct invariant failed\");\n")))
           "    }\n"
           (when-not (some #(pos? (get used-f (second %) 0)) fields) "    _ = inv_s;\n")
           "}\n"))))

(defn emit-type-decls [{:keys [structs arrays enums unions consts]}]
  (str
   (apply str
          (for [{:keys [z variants vz backing error?]} enums]
            (str (when *module?* "pub ") "const " z " = "
                 (cond error? "error" backing (str "enum(" (name backing) ")") :else "enum")
                 " { " (str/join ", " (map vz variants)) " };\n")))
   (apply str
          (for [{:keys [z variants vz payload]} unions]
            (str (when *module?* "pub ") "const " z " = union(enum) { "
                 (str/join ", " (map #(str (vz %) (when-let [t (payload %)] (str ": " (zty t)))) variants))
                 " };\n")))
   (when *module?*
     (apply str (for [k consts :when (not (:shader-const k))] (str "pub const " (:const k) ": " (zty (:ty k)) " = " (const-expr k) ";\n"))))
   (apply str
          (for [{:keys [z fields invariant defaults methods extern]} structs
                :let [dflt (into {} defaults)]]
            (str (when *module?* "pub ") "const " z " = " (if extern "extern struct" "struct") " {\n"
                 (apply str (for [[_ fz fty] fields]
                              (str "    " fz ": " (zty fty) (when-let [d (dflt fz)] (str " = " (const-expr d))) ",\n")))
                 (apply str (for [[mz fz] methods] (str "\n    pub const " mz " = " fz ";\n")))
                 (when (seq invariant) (str "    pub const malm_inv = inv_" z ";\n"))
                 "};\n"
                 (when (seq invariant) (inv-fns z z fields invariant)))))
   (apply str
          (for [{:keys [z len elem]} arrays]
            (str (when *module?* "pub ") "const " z " = [" len "]" (zty elem) ";\n")))))

(defn uses-alloc?
  "e allocates, frees or calls an ^:alloc defn: it reads __alloc."
  [e]
  (boolean (some #(or (#{:alloc :free} (:op %)) (and (= :call (:op %)) (:alloc %)))
                 (tree-seq (comp seq children) children e))))

(defn emit-fn [{:keys [name z ret params ret-z requires ensures body refs crefs old-refs alloc cc-c inv-refs inv-ret]}]
  (let [elide? (boolean (and *proved-fns* (contains? *proved-fns* name)))]
    (binding [*uses* (let [acc (reduce use-counts-into! (transient {}) (concat [body] requires (when-not elide? ensures)))]
                       (persistent!
                         (if elide?
                           acc
                           (reduce (fn [a i]
                                     (let [k (first (nth params i))]
                                       (assoc! a k (inc (get a k 0)))))
                                   acc inv-refs))))]
      (let [req-code (when (seq requires)
                       (str "if (comptime safe_mode) {\n"
                            (apply str (for [r requires] (str "        if (!(" (expr r) ")) @panic(\"precondition failed\");\n")))
                            "    }\n    "))
            old-code (when (and (seq old-refs) (not elide?))
                       (apply str (for [[i oz] (sort-by key old-refs)
                                        :let [[pz ty] (nth params i)]]
                                    (str "const " oz ": " (zty ty) " = if (comptime safe_mode) " pz ".* else undefined; _ = &" oz ";\n    "))))
            inv-code (when (and (seq inv-refs) (not elide?))
                       (str "defer { if (comptime safe_mode) { "
                            (apply str (for [i (sort inv-refs)] (str "mdeep(" (first (nth params i)) "); ")))
                            "} }\n    "))
            body-code (binding [*elide-checks* elide?]
                        (if (and (not elide?) (or (seq ensures) inv-ret))
                          (let [l (label)]
                            (if (= :void ret)
                              (str "_ = " l ": { " (tail body {:break l}) " };\n    "
                                   "if (comptime safe_mode) {\n"
                                   (apply str (for [en ensures] (str "        if (!(" (expr en) ")) @panic(\"postcondition failed\");\n")))
                                   "    }")
                              (str "const " ret-z ": " (zty ret) " = " l ": { " (tail body {:break l}) " };\n    "
                                   "if (comptime safe_mode) {\n"
                                   (when inv-ret (str "        mdeep(&" ret-z ");\n"))
                                   (apply str (for [en ensures] (str "        if (!(" (expr en) ")) @panic(\"postcondition failed\");\n")))
                                   "    }\n    return " ret-z ";")))
                          (if elide?
                            (if (= :void ret)
                              (let [l (label)] (str "{ @setRuntimeSafety(false); _ = " l ": { " (tail body {:break l}) " }; }"))
                              (str "{ @setRuntimeSafety(false); " (tail body {:return true}) " }"))
                            (if (= :void ret)
                              (let [l (label)] (str "_ = " l ": { " (tail body {:break l}) " };"))
                              (tail body {:return true})))))]
        (str (when elide? "// malm: Z3-proved check elision\n")
             "fn " z "(" (str/join ", " (cond-> (vec (map-indexed (fn [i [p t]]
                                                                    (str p ": "
                                                                         (cond (contains? refs i) "*"
                                                                               (contains? crefs i) "*const "
                                                                               :else "")
                                                                         (zty t))) params))
                                          alloc (conj "__alloc: std.mem.Allocator")))
             ") " (when cc-c "callconv(.c) ") (zty ret) " {\n    "
             (when (and *runtime-safety-off* (not elide?)) "@setRuntimeSafety(false);\n    ")
             (apply str (keep (fn [[p t]] (unused p t)) params))
             (when (and alloc (not (some uses-alloc? (concat [body] requires ensures)))) "_ = __alloc; ")
             req-code
             old-code
             inv-code
             body-code "\n}\n")))))

(defn emit-generic
  "A generic as a Zig function of its parameters that returns its struct:
  fields, the struct's invariant functions, and its defns as declarations
  (pub const name = fn in a module). :requires is a compile-time check, for
  Zig callers; Malm checks its own instances as it names them (E231)."
  [{:keys [name z params requires struct fns] :as gi}]
  (binding [*self* (c/self-inst gi)]
    (let [{:keys [fields invariant defaults]} struct
          dflt (into {} defaults)
          inner (str (apply str (for [[_ fz fty] fields]
                                  (str "        " fz ": " (zty fty) (when-let [d (dflt fz)] (str " = " (const-expr d))) ",\n")))
                     (apply str (for [f fns :when (:pub f)] (str "        pub const " (:pub f) " = " (:z f) ";\n")))
                     (when (seq invariant) (inv-fns "self" "@This()" fields invariant))
                     (apply str (map emit-fn fns)))
          req (when (seq requires)
                (binding [*comptime* true]
                  (str "    comptime {\n"
                       (apply str (for [r requires]
                                    (str "        if (!(" (expr r) ")) @compileError(\"" name ": these arguments break its :requires\");\n")))
                       "    }\n")))
          used? (fn [p] (re-find (re-pattern (str "\\b" (:z p) "\\b")) (str inner req)))]
      (str (when *module?* "pub ") "fn " z "("
           (str/join ", " (for [p params] (str "comptime " (:z p) ": " (if (= :type (:kind p)) "type" (zty (:ty p))))))
           ") type {\n"
           (apply str (for [p params :when (not (used? p))] (str "    _ = " (:z p) ";\n")))
           req
           "    return struct {\n" inner "    };\n}\n"))))

(defn types-of
  "The type tables emit reads (*types*) of a checked program."
  [p]
  {:struct-map (or (:struct-map p) {}) :array-map (or (:array-map p) {})
   :enum-map (or (:enum-map p) {}) :union-map (or (:union-map p) {})
   :generic-map (or (:generic-map p) {}) :opaques (or (:opaques p) {})})

(defn call-main
  "The call of a program's main: an ^:alloc main gets the page allocator."
  [prefix fns]
  (let [m (first (filter #(= "main" (:name %)) fns))]
    (str prefix (:z m) "(" (when (:alloc m) "std.heap.page_allocator") ")")))

(def helpers
  "The runtime helpers every emitted file carries: a program or a module."
  "const std = @import(\"std\");
const builtin = @import(\"builtin\");
const safe_mode = builtin.mode == .debug or builtin.mode == .safe;
fn rt(comptime m__T: type, m__v: m__T) m__T {
    var m__x: m__T = m__v;
    _ = &m__x;
    return m__x;
}
fn mneg(m__v: anytype) bool {
    if (comptime @typeInfo(@TypeOf(m__v)).int.signedness == .signed) return m__v < 0;
    return false;
}
/// Malm's rem is total apart from a zero divisor: a signed divisor of -1
/// gives 0. Zig's @rem(MIN, -1) is LLVM srem's undefined case, which
/// ReleaseSafe does not check: the result is garbage or a hang.
fn mrem(m__a: anytype, m__b: @TypeOf(m__a)) @TypeOf(m__a) {
    if (comptime @typeInfo(@TypeOf(m__a)).int.signedness == .signed) {
        if (m__b == -1) return 0;
    }
    return @rem(m__a, m__b);
}
fn mshl(m__a: anytype, m__b: @TypeOf(m__a)) @TypeOf(m__a) {
    const m__T = @TypeOf(m__a);
    const m__bits = @bitSizeOf(m__T);
    if (comptime safe_mode) {
        if (mneg(m__b) or m__b >= m__bits) @panic(\"integer overflow\");
    }
    return m__a << @as(std.math.Log2Int(m__T), @intCast(m__b));
}
fn mshr(m__a: anytype, m__b: @TypeOf(m__a)) @TypeOf(m__a) {
    const m__T = @TypeOf(m__a);
    const m__bits = @bitSizeOf(m__T);
    if (comptime safe_mode) {
        if (mneg(m__b) or m__b >= m__bits) @panic(\"integer overflow\");
    }
    return m__a >> @as(std.math.Log2Int(m__T), @intCast(m__b));
}
inline fn maget(m__a: anytype, m__idx: anytype) @typeInfo(@typeInfo(@TypeOf(m__a)).pointer.child).array.child {
    if (comptime safe_mode) {
        if (mneg(m__idx) or m__idx >= m__a.len) @panic(\"index out of bounds\");
    }
    return m__a[@as(usize, @intCast(m__idx))];
}
/// A pointer to an array's element at idx (aget-ref), index checked as maget.
inline fn magetp(m__a: anytype, m__idx: anytype) *const @typeInfo(@typeInfo(@TypeOf(m__a)).pointer.child).array.child {
    if (comptime safe_mode) {
        if (mneg(m__idx) or m__idx >= m__a.len) @panic(\"index out of bounds\");
    }
    return &m__a[@as(usize, @intCast(m__idx))];
}
/// A slice's element at idx: Malm's index check, under safe_mode only.
inline fn msget(m__s: anytype, m__idx: anytype) @typeInfo(@TypeOf(m__s)).pointer.child {
    if (comptime safe_mode) {
        if (mneg(m__idx) or m__idx >= m__s.len) @panic(\"index out of bounds\");
    }
    return m__s[@as(usize, @intCast(m__idx))];
}
/// Elements lo up to hi of s: lo <= hi <= s.len, checked under safe_mode.
inline fn msub(comptime m__T: type, m__s: []const m__T, m__lo: anytype, m__hi: anytype) []const m__T {
    if (comptime safe_mode) {
        if (mneg(m__lo) or mneg(m__hi) or m__lo > m__hi or m__hi > m__s.len) @panic(\"index out of bounds\");
    }
    return m__s[@as(usize, @intCast(m__lo))..@as(usize, @intCast(m__hi))];
}
/// Struct invariants of everything *p holds, innermost first: what malm
/// checks at calls and returns (malm.interp/check-deep-inv). A struct with
/// an :invariant declares it as malm_inv.
fn mcarries(comptime m__T: type) bool {
    switch (@typeInfo(m__T)) {
        .@\"struct\" => |m__s| {
            if (@hasDecl(m__T, \"malm_inv\")) return true;
            inline for (m__s.field_types) |m__ft| if (comptime mcarries(m__ft)) return true;
            return false;
        },
        .@\"union\" => |m__u| {
            inline for (m__u.field_types) |m__ft| if (comptime mcarries(m__ft)) return true;
            return false;
        },
        .array => |m__a| return mcarries(m__a.child),
        .optional => |m__o| return mcarries(m__o.child),
        .error_union => |m__e| return mcarries(m__e.payload),
        else => return false,
    }
}
fn mdeep(m__p: anytype) void {
    const m__T = @TypeOf(m__p.*);
    if (comptime !mcarries(m__T)) return;
    switch (@typeInfo(m__T)) {
        .@\"struct\" => |m__s| {
            inline for (m__s.field_names) |m__fname| mdeep(&@field(m__p.*, m__fname));
            if (comptime @hasDecl(m__T, \"malm_inv\")) m__T.malm_inv(m__p);
        },
        .@\"union\" => switch (m__p.*) {
            inline else => |*m__x| mdeep(m__x),
        },
        .array => for (m__p) |*m__x| mdeep(m__x),
        .optional => if (m__p.*) |*m__x| mdeep(m__x),
        .error_union => if (m__p.*) |*m__x| mdeep(m__x) else |_| {},
        else => {},
    }
}
fn mchk(m__v: anytype) @TypeOf(m__v) {
    if (comptime safe_mode) mdeep(&m__v);
    return m__v;
}
fn mchkp(m__p: anytype) @TypeOf(m__p) {
    if (comptime safe_mode) mdeep(m__p);
    return m__p;
}
inline fn maset(m__a: anytype, m__idx: anytype, m__v: @typeInfo(@TypeOf(m__a)).array.child) @TypeOf(m__a) {
    if (comptime safe_mode) {
        if (mneg(m__idx) or m__idx >= m__a.len) @panic(\"index out of bounds\");
    }
    var m__out_a = m__a;
    m__out_a[@as(usize, @intCast(m__idx))] = m__v;
    return m__out_a;
}
inline fn mlength(m__v: anytype) @typeInfo(@TypeOf(m__v)).vector.child {
    return @sqrt(@reduce(.Add, m__v * m__v));
}
inline fn mnormalize(m__v: anytype) @TypeOf(m__v) {
    const m__l = mlength(m__v);
    const m__T = @TypeOf(m__v);
    return m__v / @as(m__T, @splat(if (m__l > 0.0) m__l else 1.0));
}
inline fn msign(m__x: anytype) @TypeOf(m__x) {
    const m__T = @TypeOf(m__x);
    if (comptime @typeInfo(m__T) == .vector) {
        const m__info = @typeInfo(m__T).vector;
        var m__out: m__T = @splat(0.0);
        inline for (0..m__info.len) |m__i| {
            m__out[m__i] = if (m__x[m__i] > 0.0) 1.0 else if (m__x[m__i] < 0.0) -1.0 else 0.0;
        }
        return m__out;
    }
    return if (m__x > 0.0) 1.0 else if (m__x < 0.0) -1.0 else 0.0;
}
inline fn msmoothstep(m__e0: f32, m__e1: f32, m__x: f32) f32 {
    const m__t = @max(@as(f32, 0.0), @min(@as(f32, 1.0), (m__x - m__e0) / (m__e1 - m__e0)));
    return m__t * m__t * (3.0 - 2.0 * m__t);
}
")

(def root-decls
  "What only a program (the root file of a binary) declares: its panic
  handler and output."
  "/// A trap prints its reason and exits 70: no stack trace, so no debug-info
/// reader is compiled in (ReleaseSafe builds took 33 s with one).
pub const panic = std.debug.FullPanic(trap);
pub const std_options: std.Options = .{ .enable_segfault_handler = false, .allow_stack_tracing = false };
fn trap(m__msg: []const u8, _: ?usize) noreturn {
    _ = std.os.linux.write(2, \"malm trap: \".ptr, 11);
    _ = std.os.linux.write(2, m__msg.ptr, m__msg.len);
    _ = std.os.linux.write(2, \"\\n\".ptr, 1);
    std.os.linux.exit_group(70);
}
fn out(m__v: anytype) void {
    var m__buf: [256]u8 = undefined;
    const m__T = @TypeOf(m__v);
    const m__s = if (m__T == bool)
        (if (m__v) \"true\\n\" else \"false\\n\")
    else if (@typeInfo(m__T) == .int)
        std.fmt.bufPrint(&m__buf, \"{d}\\n\", .{m__v}) catch unreachable
    else
        std.fmt.bufPrint(&m__buf, \"{any}\\n\", .{m__v}) catch unreachable;
    _ = std.os.linux.write(1, m__s.ptr, m__s.len);
}
")

(def prelude (str helpers root-decls))

(defn main-fn [fns] (:z (first (filter #(= "main" (:name %)) fns))))

(defn emit-imports [{:keys [imports]}]
  (apply str (for [{:keys [alias zig-path]} imports]
               (str "const " alias " = @import(\"" zig-path "\");\n"))))

(defn helpers-for-mode
  "Runtime helpers, optionally overriding safe_mode when *force-safe-mode* is set."
  []
  (if (some? *force-safe-mode*)
    (str/replace helpers
                 "const safe_mode = builtin.mode == .debug or builtin.mode == .safe;"
                 (str "const safe_mode = " (if *force-safe-mode* "true" "false") ";"))
    helpers))

(defn emit-program
  "Zig source for one checked program: its main's value goes to stdout."
  [{:keys [fns generics] :as prog}]
  (binding [*labels* (atom 0)
            *mut-tagged?* (boolean (:mut-tagged? prog))
            *types* (types-of prog)]
    (str (helpers-for-mode)
         root-decls
         (emit-imports prog)
         (emit-type-decls prog)
         (emit-uniforms prog)
         (apply str (map emit-generic generics))
         (apply str (map emit-fn fns))
         "pub fn main() void {\n    out(" (call-main "" fns) ");\n}\n")))

(defn emit-analysis
  "Zig source for compiler-facts analysis of any checked program or module:
  keeps every defn alive via C-ABI opaque-pointer wrappers using @call(.never_inline, ...)
  so Zig Sema and LLVM emit IR, remarks, and machine code for every defn without
  preventing internal inlining between Malm functions."
  [{:keys [fns generics] :as prog} & [{:keys [mode proved-fns]}]]
  (let [fast? (boolean (#{"fast" "small" "ReleaseFast" "ReleaseSmall"} mode))]
    (binding [*labels* (atom 0)
              *module?* false
              *mut-tagged?* (boolean (:mut-tagged? prog))
              *force-safe-mode* (not fast?)
              *runtime-safety-off* fast?
              *proved-fns* (when (seq proved-fns) (set proved-fns))
              *types* (types-of prog)]
      (str (helpers-for-mode)
           (emit-imports prog)
           (emit-type-decls prog)
           (emit-uniforms prog)
           (apply str (map emit-generic generics))
           (apply str (map emit-fn fns))
           "\nfn __malm_call_keep(comptime m__f: anytype, m__in: *const anyopaque, m__out: *anyopaque) void {\n"
           "    const M__Args = std.meta.ArgsTuple(@TypeOf(m__f));\n"
           "    const m__args: M__Args = if (@sizeOf(M__Args) == 0) .{} else @as(*const M__Args, @ptrCast(@alignCast(m__in))).*;\n"
           "    const m__res = @call(.never_inline, m__f, m__args);\n"
           "    if (@sizeOf(@TypeOf(m__res)) != 0) {\n"
           "        const m__dst: *@TypeOf(m__res) = @ptrCast(@alignCast(m__out));\n"
           "        m__dst.* = m__res;\n"
           "    }\n"
           "}\n"
           (apply str
                  (map-indexed
                   (fn [i f]
                     (str "export fn __malm_keep_" i "(m__a: *const anyopaque, m__b: *anyopaque) void { __malm_call_keep(" (:z f) ", m__a, m__b); }\n"))
                   fns))))))

(def rt-names
  "The helpers' top-level names but std and builtin, which each file imports."
  (->> (re-seq #"(?m)^(?:inline )?(?:fn|const) ([A-Za-z_][A-Za-z0-9_]*)" helpers)
       (map second)
       (remove #{"std" "builtin"})
       vec))

(def rt-source
  "malm_rt.zig (malm emit-rt): the helpers once, public, for modules emitted
  with --rt to import instead of each carrying its own copy."
  (str "//! Generated by malm emit-rt: the runtime helpers malm modules share. Do not edit.\n"
       (str/replace helpers #"(?m)^((?:inline )?(?:fn|const) )([A-Za-z_][A-Za-z0-9_]*)"
                    (fn [[_ kw nm]] (if (#{"std" "builtin"} nm) (str kw nm) (str "pub " kw nm))))))

(defn rt-import
  "A module's helpers taken from the shared runtime at rt-path."
  [rt-path]
  (str "const std = @import(\"std\");\nconst builtin = @import(\"builtin\");\nconst _rt = @import(\"" rt-path "\");\n"
       (apply str (for [n rt-names] (str "const " n " = _rt." n ";\n")))))

(defn- hs-c-sig [{:keys [params refs crefs ret]}]
  (let [p-parts (vec (mapcat (fn [i t]
                               (cond (refs i) [[(str "a" i) (str "*" (zty t)) (str "a" i)]]
                                     (crefs i) [[(str "a" i) (str "*const " (zty t)) (str "a" i)]]
                                     (c/slice? t) [[(str "a" i "_ptr") (str "[*]const " (zty (second t))) nil]
                                                   [(str "a" i "_len") "usize" (str "a" i "_ptr[0..a" i "_len]")]]
                                     :else [[(str "a" i) (zty t) (str "a" i)]]))
                             (range) params))
        opt? (c/opt? ret)
        c-params (cond-> (mapv (fn [[nm zt _]] [nm zt]) p-parts)
                   opt? (conj ["_out" (str "*" (zty (second ret)))]))
        call-args (vec (keep (fn [[_ _ ex]] ex) p-parts))
        c-ret (if opt? "bool" (zty ret))]
    {:c-params c-params :c-ret c-ret :call-args call-args :opt-ret? opt?}))

(defn emit-hotswaps
  "Emits MalmModuleHeader, extern C-ABI vtable structs, schema_hash constants,
  callconv(.c) wrapper functions, static default vtables, and comptime POD checks."
  [prog]
  (let [hss (:hotswaps prog)]
    (when (seq hss)
      (str "pub const MalmModuleHeader = extern struct {\n"
           "    magic: u32 = 0x4D4C4D31,\n"
           "    abi_version: u32 = 1,\n"
           "    schema_hash: u64,\n"
           "    vtable_size: u32,\n"
           "    module_name: [*:0]const u8,\n"
           "    build_seq: u64,\n"
           "    vtable_ptr: *const anyopaque,\n"
           "};\n"
           (apply str
                  (for [{:keys [z version state-tys exports schema-hash]} hss]
                    (let [sigs (mapv (fn [ex] (assoc ex :csig (hs-c-sig ex))) exports)]
                      (str "pub const " z "_abi_version: u32 = " version ";\n"
                           "pub const " z "_schema_hash: u64 = 0x" schema-hash ";\n"
                           "pub const " z " = extern struct {\n"
                           (apply str
                                  (for [{:keys [slot-z csig]} sigs]
                                    (str "    " slot-z ": *const fn ("
                                         (str/join ", " (map second (:c-params csig)))
                                         ") callconv(.c) " (:c-ret csig) ",\n")))
                           "};\n"
                           (apply str
                                  (for [{:keys [slot-z fn-z csig]} sigs]
                                    (let [pstr (str/join ", " (for [[nm zt] (:c-params csig)] (str nm ": " zt)))
                                          call (str fn-z "(" (str/join ", " (:call-args csig)) ")")]
                                      (str "fn hs_wrap_" z "_" slot-z "(" pstr ") callconv(.c) " (:c-ret csig) " {\n"
                                           (if (:opt-ret? csig)
                                             (str "    if (" call ") |v| { _out.* = v; return true; } else return false;\n")
                                             (if (= "void" (:c-ret csig))
                                               (str "    " call ";\n")
                                               (str "    return " call ";\n")))
                                           "}\n"))))
                           "pub const " z "_default: " z " = .{\n"
                           (apply str
                                  (for [{:keys [slot-z]} sigs]
                                    (str "    ." slot-z " = &hs_wrap_" z "_" slot-z ",\n")))
                           "};\n"
                           "comptime {\n"
                           (apply str
                                  (for [st state-tys]
                                    (str "    if (@typeInfo(" (zty st) ").@\"struct\".layout != .@\"extern\") @compileError(\"hotswap state must be extern struct\");\n"
                                         "    _ = @sizeOf(" (zty st) ");\n")))
                           "}\n"))))))))

(defn emit-uniforms [prog]
  (apply str
         (for [{:keys [z entries size]} (:uniforms prog)]
           (str (when *module?* "pub ") "const " z " = extern struct {\n"
                (apply str
                       (for [en entries]
                         (if (:pad en)
                           (str "    " (:z en) ": [" (quot (:bytes en) 4) "]f32 = @splat(0.0),\n")
                           (str "    " (:z en) ": " (:zty en) " align(" (:align en) "),\n"))))
                "};\n"
                "comptime {\n"
                (apply str
                       (for [en entries :when (not (:pad en))]
                         (str "    if (@offsetOf(" z ", \"" (:z en) "\") != " (:offset en) ") @compileError(\"std140 offset mismatch on " z "." (:z en) "\");\n")))
                "    if (@sizeOf(" z ") != " size ") @compileError(\"std140 size mismatch on " z "\");\n"
                "}\n"))))

(defn emit-shaders [prog]
  (apply str
         (for [sh (:shaders prog)]
           (let [src (glsl/emit-shader prog sh)]
             (str (when *module?* "pub ") "const " (:z sh) ": [:0]const u8 = " (zig-str src) ";\n")))))

(defn emit-module
  "Zig source for a module (malm emit-module): the helpers, its structs as
  pub declarations with their fields' own names, defaults and methods, and
  its functions, reached through the methods. No main, panic handler or
  output: the program that imports it has its own. Its checks follow that
  program's build mode (safe_mode). With :rt, the helpers come from that
  shared runtime file (malm emit-rt) instead of a copy. With :proved-fns,
  Z3-proved functions elide internal checks even in ReleaseSafe."
  [{:keys [fns generics] :as prog} source & [{:keys [rt proved-fns]}]]
  (binding [*labels* (atom 0)
            *module?* true
            *mut-tagged?* (boolean (:mut-tagged? prog))
            *proved-fns* (when (seq proved-fns) (set proved-fns))
            *types* (types-of prog)]
    (str "//! Generated by malm emit-module from " source ". Do not edit: change the .malm.\n"
         (if rt (rt-import rt) helpers)
         (emit-imports prog)
         (emit-type-decls prog)
         (emit-uniforms prog)
         (apply str (map emit-generic generics))
         (apply str (map emit-fn fns))
         (apply str (for [f fns :when (:pub f)] (str "pub const " (:pub f) " = " (:z f) ";\n")))
         (emit-shaders prog)
         (sb/emit-bridge-zig prog)
         (emit-hotswaps prog))))

(defn emit-dylib
  "Standalone Zig shared-library root for live native hot-swap (.so via zig build-lib -dynamic).
  Exports malm_hotswap_entry_v1() and malm_hotswap_set_trap_v1() with a custom panic hook
  that unwinds into the host's HotGuard rollback handler instead of aborting."
  [prog source & [{:keys [rt build-seq module-name]}]]
  (let [hs (first (:hotswaps prog))
        _ (assert hs "emit-dylib requires a defhotswap declaration in the module")
        mname (or module-name (:name hs))
        bseq (or build-seq 1)]
    (str (emit-module prog source (when rt {:rt rt}))
         "\nvar g_malm_trap_cb: ?*const fn ([*]const u8, usize) callconv(.c) noreturn = null;\n"
         "pub export fn malm_hotswap_set_trap_v1(cb: ?*const fn ([*]const u8, usize) callconv(.c) noreturn) callconv(.c) void {\n"
         "    g_malm_trap_cb = cb;\n"
         "}\n"
         "pub const panic = std.debug.FullPanic(malmHostPanic);\n"
         "pub const std_options: std.Options = .{ .enable_segfault_handler = false, .allow_stack_tracing = false };\n"
         "fn malmHostPanic(msg: []const u8, _: ?usize) noreturn {\n"
         "    if (g_malm_trap_cb) |cb| cb(msg.ptr, msg.len);\n"
         "    @trap();\n"
         "}\n"
         "const _hs_header: MalmModuleHeader = .{\n"
         "    .magic = 0x4D4C4D31,\n"
         "    .abi_version = " (:version hs) ",\n"
         "    .schema_hash = " (:z hs) "_schema_hash,\n"
         "    .vtable_size = @sizeOf(" (:z hs) "),\n"
         "    .module_name = " (zig-str mname) ",\n"
         "    .build_seq = " bseq ",\n"
         "    .vtable_ptr = @ptrCast(&" (:z hs) "_default),\n"
         "};\n"
         "pub export fn malm_hotswap_entry_v1() callconv(.c) *const MalmModuleHeader {\n"
         "    return &_hs_header;\n"
         "}\n")))

(defn emit-batch
  "Zig source for many checked programs in one binary: argv[1] picks one.
  The differential test compiles once and runs each case as its own process,
  so a trap ends only its case."
  [programs]
  (binding [*labels* (atom 0)]
    (str prelude
         (apply str
                (map-indexed
                 (fn [i p]
                   (binding [*types* (types-of p)
                             *mut-tagged?* (boolean (:mut-tagged? p))]
                     (str "const c" i " = struct {\n"
                          (emit-type-decls p)
                          (apply str (map emit-generic (:generics p)))
                          (apply str (map emit-fn (:fns p)))
                          "};\n")))
                 programs))
         "pub fn main(init: std.process.Init.Minimal) void {
    var it = init.args.iterate();
    _ = it.skip();
    const arg = it.next() orelse return;
    const i = std.fmt.parseInt(usize, arg, 10) catch return;
    switch (i) {\n"
         (apply str (map-indexed (fn [i p] (str "        " i " => out(" (call-main (str "c" i ".") (:fns p)) "),\n")) programs))
         "        else => {},\n    }\n}\n")))
