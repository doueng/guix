;; Lowering: the typed tree to Zig source. Zig is the backend: it brings
;; LLVM, the safety modes, C import and the toolchain this setup already
;; packages, so Malm needs no IR or code generator of its own (report, part 1).
;;
;; Every expression form has two lowerings. (expr e) is a Zig expression;
;; (tail e k) is Zig statements that hand e's value to k, either return or
;; break to a label. recur and break exist only in tail position, so they
;; lower to continue and break and no statement ever follows a jump.
;; Literals go through rt() so Zig folds no Malm arithmetic at compile time:
;; a trap stays a run-time trap, as the interpreter has it.
(ns malm.emit
  (:require [clojure.string :as str]))

(defn zty [t] (if (= t :bool) "bool" (name t)))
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
    (:recur :prim :call) (:args e)
    :block [(:body e)]
    :break [(:v e)]
    (:as :trunc) [(:e e)]))

(defn discarded? [e] (#{:local :lit} (:op e)))

(defn use-counts
  "How often each local is read, leaving out statements emit drops."
  [e]
  (let [kids (if (= :do (:op e)) (conj (vec (remove discarded? (:stmts e))) (:ret e)) (children e))]
    (apply merge-with + (if (= :local (:op e)) {(:z e) 1} {}) (map use-counts kids))))

(def ^:dynamic *uses* {})
(def ^:dynamic *labels* nil)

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

(defn expr [e]
  (case (:op e)
    :lit (str "rt(" (zty (:ty e)) ", " (:v e) ")")
    :local (:z e)
    :prim (let [[a b] (map expr (:args e))]
            (case (:f e)
              "not" (str "!" a)
              "quot" (str "@divTrunc(" a ", " b ")")
              "rem" (str "mrem(" a ", " b ")")
              (str "(" a " " (zig-op (:f e)) " " b ")")))
    :as (str "@as(" (zty (:ty e)) ", @intCast(" (expr (:e e)) "))")
    :trunc (let [s (:ty (:e e)) d (:ty e)]
             (str "@as(" (zty d) ", @bitCast(@as(" (uty d) ", @truncate(@as(" (uty s) ", @bitCast(" (expr (:e e)) "))))))"))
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
    :loop (str "{ " (decls (:binds e) "var")
               ;; Zig rejects a label nothing continues to
               (when (some #(and (= :recur (:op %)) (= (:id e) (:id %))) (tree-seq (comp seq children) children e))
                 (str "lp" (:id e) ": "))
               "while (true) { " (tail (:body e) (assoc-in k [::loops (:id e)] e)) " } }")
    :recur (let [ts (map #(str "t" (:id e) "_" %) (range (count (:args e))))
                 vs (map first (:binds (get (::loops k) (:id e))))]
             (str "{ " (apply str (map (fn [t a] (str "const " t " = " (expr a) "; ")) ts (:args e)))
                  (apply str (map (fn [v t] (str v " = " t "; ")) vs ts))
                  "continue :lp" (:id e) "; }"))
    :block (tail (:body e) (assoc-in k [::remap (:label e)] k))
    :break (let [target (get-in k [::remap (:label e)])]
             (if target
               (deliver target (expr (:v e)))
               (str "break :" (:label e) " " (expr (:v e)) ";")))
    (deliver k (expr e))))

(defn emit-fn [{:keys [z ret params body]}]
  (binding [*uses* (use-counts body)]
    (str "fn " z "(" (str/join ", " (map (fn [[p t]] (str p ": " (zty t))) params)) ") " (zty ret) " {\n    "
         (apply str (keep (comp unused first) params))
         (tail body {:return true}) "\n}\n")))

(def prelude
  "const std = @import(\"std\");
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
/// Malm's rem is total apart from a zero divisor: a signed divisor of -1
/// gives 0. Zig's @rem(MIN, -1) is LLVM srem's undefined case, which
/// ReleaseSafe does not check (T500: it printed garbage or hung).
fn mrem(a: anytype, b: @TypeOf(a)) @TypeOf(a) {
    if (comptime @typeInfo(@TypeOf(a)).int.signedness == .signed) {
        if (b == -1) return 0;
    }
    return @rem(a, b);
}
fn out(v: anytype) void {
    var buf: [32]u8 = undefined;
    const s = if (@TypeOf(v) == bool)
        (if (v) \"true\\n\" else \"false\\n\")
    else
        std.fmt.bufPrint(&buf, \"{d}\\n\", .{v}) catch unreachable;
    _ = std.os.linux.write(1, s.ptr, s.len);
}
")

(defn main-fn [fns] (:z (first (filter #(= "main" (:name %)) fns))))

(defn emit-program
  "Zig source for one checked program: its main's value goes to stdout."
  [{:keys [fns]}]
  (binding [*labels* (atom 0)]
    (str prelude (apply str (map emit-fn fns))
         "pub fn main() void {\n    out(" (main-fn fns) "());\n}\n")))

(defn emit-batch
  "Zig source for many checked programs in one binary: argv[1] picks one.
  The differential test compiles once and runs each case as its own process,
  so a trap ends only its case."
  [programs]
  (binding [*labels* (atom 0)]
    (str prelude
         (apply str (map-indexed (fn [i p] (str "const c" i " = struct {\n" (apply str (map emit-fn (:fns p))) "};\n")) programs))
         "pub fn main(init: std.process.Init.Minimal) void {
    var it = init.args.iterate();
    _ = it.skip();
    const arg = it.next() orelse return;
    const i = std.fmt.parseInt(usize, arg, 10) catch return;
    switch (i) {\n"
         (apply str (map-indexed (fn [i p] (str "        " i " => out(c" i "." (main-fn (:fns p)) "()),\n")) programs))
         "        else => {},\n    }\n}\n")))
