;; Lowering: the typed tree to Zig source. Zig is the backend: it brings
;; LLVM, the safety modes, C import and the toolchain this setup already
;; packages. Contracts (:requires, :ensures, :invariant) and loop bounds
;; (:max, :bound) are checked under safe_mode (Debug / ReleaseSafe) and
;; completely elided in ReleaseFast / ReleaseSmall.
(ns malm.emit
  (:require [clojure.string :as str]
            [malm.check :as c]))

(def ^:dynamic *types* {:struct-map {} :array-map {}})
(def ^:dynamic *uses* {})
(def ^:dynamic *labels* nil)

(defn zty [t]
  (cond (= t :bool) "bool"
        (c/int-type? t) (name t)
        (contains? (:struct-map *types*) t) (:z (get (:struct-map *types*) t))
        (contains? (:array-map *types*) t) (:z (get (:array-map *types*) t))
        :else (name t)))

(defn uty [t] (str "u" (subs (name t) 1)))

(def zig-op {"+" "+" "-" "-" "*" "*" "+%" "+%" "-%" "-%" "*%" "*%"
             "bit-and" "&" "bit-or" "|" "bit-xor" "^" "<" "<" "<=" "<="
             ">" ">" ">=" ">=" "=" "==" "not=" "!=" "and" "and" "or" "or"})

(defn children [e]
  (case (:op e)
    (:lit :local) []
    :let (conj (mapv #(nth % 2) (:binds e)) (:body e))
    :if [(:c e) (:a e) (:b e)]
    :do (conj (:stmts e) (:ret e))
    :loop (conj (mapv #(nth % 2) (:binds e)) (:body e))
    (:recur :prim :call :struct-lit) (:args e)
    :block [(:body e)]
    :break [(:v e)]
    (:as :trunc :field) [(:e e)]
    :with [(:e e) (:v e)]
    :arr-repeat [(:v e)]
    :aget [(:arr e) (:idx e)]
    :aset [(:arr e) (:idx e) (:v e)]))

(defn discarded? [e] (#{:local :lit} (:op e)))

(defn use-counts
  "How often each local is read in runtime code, leaving out dropped statements."
  [e]
  (let [kids (if (= :do (:op e)) (conj (vec (remove discarded? (:stmts e))) (:ret e)) (children e))]
    (apply merge-with + (if (= :local (:op e)) {(:z e) 1} {}) (map use-counts kids))))

(defn label [] (str "blk" (swap! *labels* inc)))

(defn unused [z] (when-not (pos? (get *uses* z 0)) (str " _ = " z ";")))

(declare expr tail)

(defn decls [binds kw]
  (apply str (for [[z t init] binds]
               (str kw " " z ": " (zty t) " = " (expr init) ";"
                    (if (= kw "var") (str " _ = &" z ";") (unused z)) " "))))

(defn deliver
  "Statements that hand v to k: {:return true} or {:break label}."
  [k v]
  (if (:return k) (str "return " v ";") (str "break :" (:break k) " " v ";")))

(defn struct-has-inv? [sty]
  (boolean (seq (:invariant (get (:struct-map *types*) sty)))))

(defn expr [e]
  (case (:op e)
    :lit (str "rt(" (zty (:ty e)) ", " (:v e) ")")
    :local (:z e)
    :prim (let [[a-node b-node] (:args e)
                a (expr a-node)
                b (when b-node (expr b-node))]
            (case (:f e)
              "not" (str "!" a)
              "quot" (str "@divTrunc(" a ", " b ")")
              "rem" (str "mrem(" a ", " b ")")
              "shl" (str "mshl(" a ", " b ")")
              "shr" (str "mshr(" a ", " b ")")
              "min" (str "@min(" a ", " b ")")
              "max" (str "@max(" a ", " b ")")
              "=" (if (or (c/int-type? (:ty a-node)) (= :bool (:ty a-node)))
                    (str "(" a " == " b ")")
                    (str "std.meta.eql(" a ", " b ")"))
              "not=" (if (or (c/int-type? (:ty a-node)) (= :bool (:ty a-node)))
                       (str "(" a " != " b ")")
                       (str "(!std.meta.eql(" a ", " b "))"))
              (str "(" a " " (zig-op (:f e)) " " b ")")))
    :as (str "@as(" (zty (:ty e)) ", @intCast(" (expr (:e e)) "))")
    :trunc (let [s (:ty (:e e)) d (:ty e)]
             (str "@as(" (zty d) ", @bitCast(@as(" (uty d) ", @truncate(@as(" (uty s) ", @bitCast(" (expr (:e e)) "))))))"))
    :struct-lit (let [lit (str (:z e) "{ "
                               (str/join ", " (map (fn [fz a] (str "." fz " = " (expr a))) (:fzs e) (:args e)))
                               " }")]
                  (if (struct-has-inv? (:struct e))
                    (str "check_" (:z e) "(" lit ")")
                    lit))
    :field (str "(" (expr (:e e)) ")." (:fz e))
    :with (let [l (label)
                v (str "w_" l)
                res (if (struct-has-inv? (:struct e)) (str "check_" (:z e) "(" v ")") v)]
            (str l ": { var " v ": " (:z e) " = " (expr (:e e)) "; " v "." (:fz e) " = " (expr (:v e)) "; break :" l " " res "; }"))
    :arr-repeat (str "@as(" (:z e) ", @splat(" (expr (:v e)) "))")
    :aget (str "maget(&(" (expr (:arr e)) "), " (expr (:idx e)) ")")
    :aset (str "maset(" (expr (:arr e)) ", " (expr (:idx e)) ", " (expr (:v e)) ")")
    :call (str (:fn e) "(" (str/join ", " (map expr (:args e))) ")")
    :if (str "(if (" (expr (:c e)) ") " (expr (:a e)) " else " (expr (:b e)) ")")
    :block (let [l (:label e)] (str l ": { " (tail (:body e) {:break l}) " }"))
    (let [l (label)] (str l ": { " (tail e {:break l}) " }"))))

(defn tail [e k]
  (case (:op e)
    :let (str "{ " (decls (:binds e) "const") (tail (:body e) k) " }")
    :if (str "if (" (expr (:c e)) ") { " (tail (:a e) k) " } else { " (tail (:b e) k) " }")
    :do (str (apply str (for [s (:stmts e) :when (not (discarded? s))] (str "_ = " (expr s) "; ")))
             (tail (:ret e) k))
    :loop (let [id (:id e)
                mx (:max e)
                bd (:bound e)
                has-rec (some #(and (= :recur (:op %)) (= id (:id %))) (tree-seq (comp seq children) children e))]
            (str "{ " (decls (:binds e) "var")
                 (when mx (str "var _it" id ": u32 = 0; _ = &_it" id "; "))
                 (when bd (str "var _bd" id ": " (zty (:ty bd)) " = if (comptime safe_mode) " (expr bd) " else 0; _ = &_bd" id "; "
                               "if (comptime safe_mode) { if (mneg(_bd" id ")) @panic(\"loop bound exceeded\"); } "))
                 (when has-rec (str "lp" id ": "))
                 "while (true) { " (tail (:body e) (assoc-in k [::loops id] e)) " } }"))
    :recur (let [lp (get (::loops k) (:id e))
                 id (:id e)
                 ts (map #(str "t" id "_" %) (range (count (:args e))))
                 vs (map first (:binds lp))]
             (str "{ " (apply str (map (fn [t a] (str "const " t " = " (expr a) "; ")) ts (:args e)))
                  (apply str (map (fn [v t] (str v " = " t "; ")) vs ts))
                  (when (:max lp)
                    (str "if (comptime safe_mode) { _it" id " += 1; if (_it" id " > " (:max lp) ") @panic(\"loop bound exceeded\"); } "))
                  (when-let [bd (:bound lp)]
                    (str "if (comptime safe_mode) { const _nb" id " = " (expr bd) "; if (mneg(_nb" id ") or _nb" id " >= _bd" id ") @panic(\"loop bound exceeded\"); _bd" id " = _nb" id "; } "))
                  "continue :lp" id "; }"))
    :block (tail (:body e) (assoc-in k [::remap (:label e)] k))
    :break (let [target (get-in k [::remap (:label e)])]
             (if target
               (deliver target (expr (:v e)))
               (str "break :" (:label e) " " (expr (:v e)) ";")))
    (deliver k (expr e))))

(defn emit-type-decls [{:keys [structs arrays]}]
  (str
   (apply str
          (for [{:keys [z fields invariant]} structs]
            (str "const " z " = struct {\n"
                 (apply str (for [[_ fz fty] fields] (str "    " fz ": " (zty fty) ",\n")))
                 "};\n"
                 (when (seq invariant)
                   (let [used-f (apply merge-with + (map use-counts invariant))]
                     (str "fn check_" z "(s: " z ") " z " {\n"
                          "    if (comptime safe_mode) {\n"
                          (apply str (for [[_ fz _] fields :when (pos? (get used-f fz 0))]
                                       (str "        const " fz " = s." fz ";\n")))
                          (apply str (for [inv invariant] (str "        if (!(" (expr inv) ")) @panic(\"struct invariant failed\");\n")))
                          "    }\n"
                          "    return s;\n}\n"))))))
   (apply str
          (for [{:keys [z len elem]} arrays]
            (str "const " z " = [" len "]" (zty elem) ";\n")))))

(defn emit-fn [{:keys [z ret params ret-z requires ensures body]}]
  (binding [*uses* (use-counts body)]
    (let [req-code (when (seq requires)
                     (str "if (comptime safe_mode) {\n"
                          (apply str (for [r requires] (str "        if (!(" (expr r) ")) @panic(\"precondition failed\");\n")))
                          "    }\n    "))
          body-code (if (seq ensures)
                      (let [l (label)]
                        (str "const " ret-z ": " (zty ret) " = " l ": { " (tail body {:break l}) " };\n    "
                             "if (comptime safe_mode) {\n"
                             (apply str (for [en ensures] (str "        if (!(" (expr en) ")) @panic(\"postcondition failed\");\n")))
                             "    }\n    return " ret-z ";"))
                      (tail body {:return true}))]
      (str "fn " z "(" (str/join ", " (map (fn [[p t]] (str p ": " (zty t))) params)) ") " (zty ret) " {\n    "
           (apply str (keep (comp unused first) params))
           req-code
           body-code "\n}\n"))))

(def prelude
  "const std = @import(\"std\");
const builtin = @import(\"builtin\");
const safe_mode = builtin.mode == .debug or builtin.mode == .safe;
fn rt(comptime T: type, v: T) T {
    var x: T = v;
    _ = &x;
    return x;
}
/// A trap prints its reason and exits 70: no stack trace, so no debug-info
/// reader is compiled in (ReleaseSafe builds took 33 s with one).
pub const panic = std.debug.FullPanic(trap);
pub const std_options: std.Options = .{ .enable_segfault_handler = false, .allow_stack_tracing = false };
fn trap(msg: []const u8, _: ?usize) noreturn {
    _ = std.os.linux.write(2, \"malm trap: \".ptr, 11);
    _ = std.os.linux.write(2, msg.ptr, msg.len);
    _ = std.os.linux.write(2, \"\\n\".ptr, 1);
    std.os.linux.exit_group(70);
}
fn mneg(v: anytype) bool {
    if (comptime @typeInfo(@TypeOf(v)).int.signedness == .signed) return v < 0;
    return false;
}
/// Malm's rem is total apart from a zero divisor: a signed divisor of -1
/// gives 0. Zig's @rem(MIN, -1) is LLVM srem's undefined case, which
/// ReleaseSafe does not check (T500: it printed garbage or hung).
fn mrem(a: anytype, b: @TypeOf(a)) @TypeOf(a) {
    if (comptime @typeInfo(@TypeOf(a)).int.signedness == .signed) {
        if (b == -1) return 0;
    }
    return @rem(a, b);
}
fn mshl(a: anytype, b: @TypeOf(a)) @TypeOf(a) {
    const T = @TypeOf(a);
    const bits = @bitSizeOf(T);
    if (comptime safe_mode) {
        if (mneg(b) or b >= bits) @panic(\"integer overflow\");
    }
    return a << @as(std.math.Log2Int(T), @intCast(b));
}
fn mshr(a: anytype, b: @TypeOf(a)) @TypeOf(a) {
    const T = @TypeOf(a);
    const bits = @bitSizeOf(T);
    if (comptime safe_mode) {
        if (mneg(b) or b >= bits) @panic(\"integer overflow\");
    }
    return a >> @as(std.math.Log2Int(T), @intCast(b));
}
inline fn maget(a: anytype, idx: anytype) @typeInfo(@typeInfo(@TypeOf(a)).pointer.child).array.child {
    if (comptime safe_mode) {
        if (mneg(idx) or idx >= a.len) @panic(\"index out of bounds\");
    }
    return a[@as(usize, @intCast(idx))];
}
inline fn maset(a: anytype, idx: anytype, v: @typeInfo(@TypeOf(a)).array.child) @TypeOf(a) {
    if (comptime safe_mode) {
        if (mneg(idx) or idx >= a.len) @panic(\"index out of bounds\");
    }
    var out_a = a;
    out_a[@as(usize, @intCast(idx))] = v;
    return out_a;
}
fn out(v: anytype) void {
    var buf: [256]u8 = undefined;
    const T = @TypeOf(v);
    const s = if (T == bool)
        (if (v) \"true\\n\" else \"false\\n\")
    else if (@typeInfo(T) == .int)
        std.fmt.bufPrint(&buf, \"{d}\\n\", .{v}) catch unreachable
    else
        std.fmt.bufPrint(&buf, \"{any}\\n\", .{v}) catch unreachable;
    _ = std.os.linux.write(1, s.ptr, s.len);
}
")

(defn main-fn [fns] (:z (first (filter #(= "main" (:name %)) fns))))

(defn emit-program
  "Zig source for one checked program: its main's value goes to stdout."
  [{:keys [fns struct-map array-map] :as prog}]
  (binding [*labels* (atom 0)
            *types* {:struct-map (or struct-map {}) :array-map (or array-map {})}]
    (str prelude
         (emit-type-decls prog)
         (apply str (map emit-fn fns))
         "pub fn main() void {\n    out(" (main-fn fns) "());\n}\n")))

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
                   (binding [*types* {:struct-map (or (:struct-map p) {}) :array-map (or (:array-map p) {})}]
                     (str "const c" i " = struct {\n"
                          (emit-type-decls p)
                          (apply str (map emit-fn (:fns p)))
                          "};\n")))
                 programs))
         "pub fn main(init: std.process.Init.Minimal) void {
    var it = init.args.iterate();
    _ = it.skip();
    const arg = it.next() orelse return;
    const i = std.fmt.parseInt(usize, arg, 10) catch return;
    switch (i) {\n"
         (apply str (map-indexed (fn [i p] (str "        " i " => out(c" i "." (main-fn (:fns p)) "()),\n")) programs))
         "        else => {},\n    }\n}\n")))
