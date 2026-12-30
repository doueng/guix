(ns malm.module-test
  (:require [clojure.java.shell :as sh]
            [clojure.string :as str]
            [malm.core :as m]
            [malm.emit :as e]
            [malm.main :as main]
            [malm.smt :as smt]
            [malm.zig :as z]))

(def source
  "(defarray Slots 4 i32)
(defstruct Stack [^Slots items ^u32 len]
  {:defaults {:items (uninit Slots) :len 0}
   :methods {:of stack-of :push stack-push :sum stack-sum :scaled stack-scaled}})
(defn ^Stack stack-of [^i32 v]
  (let-mut [s (Stack (uninit Slots) 1)]
    (set! (aget (. s :items) 0) v)
    s))
(defn ^void stack-push [^(&mut Stack) s ^i32 v]
  (set! (aget (. s :items) (. s :len)) v)
  (set! (. s :len) (+ (. s :len) 1)))
(defn ^i32 stack-sum [^Stack s]
  (loop [^u32 k 0 ^i32 n 0]
    (if (< k (. s :len)) (recur (+ k 1) (+ n (aget (. s :items) k))) n)))
(defn ^i32 stack-scaled [^Stack s ^f32 f]
  (as i32 (floor (* (as f32 (stack-sum s)) f))))")

(def zig-test
  "const std = @import(\"std\");
const m = @import(\"stack_malm.zig\");
test \"the module's structs are Zig structs with defaults and methods\" {
    var s = m.Stack{};
    try std.testing.expectEqual(@as(u32, 0), s.len);
    s.push(3);
    s.push(4);
    try std.testing.expectEqual(@as(i32, 7), s.sum());
    try std.testing.expectEqual(@as(i32, 17), s.scaled(2.5));
    var t = m.Stack.of(-2);
    t.push(10);
    try std.testing.expectEqual(@as(i32, 8), t.sum());
    try std.testing.expectEqual(@as(u32, 2), t.len);
}
")

(def source-m3
  "(defconst ^u32 BTN_LEFT 0x110)
(defenum Map [:lrm :lmr])
(defstruct Config [^bool tap ^Map map] {:defaults {:tap true :map :lrm} :methods {:button button}})
(defn ^(? u32) button [^Config c ^u32 fingers]
  (if (and (. c :tap) (= fingers 1)) (some BTN_LEFT) nil))
(defstruct Box [^i32 x ^i32 w])
(defn ^i32 widest [^(slice (? Box)) bs]
  (loop [^usize i 0 ^i32 m 0] {:bound (- (len bs) i)}
    (if (< i (len bs))
      (recur (+ i 1) (if-some [b (aget bs i)] (max m (. b :w)) m))
      m)))
(defn- ^i32 hidden [^i32 x] x)")

(def zig-test-m3
  "const std = @import(\"std\");
const m = @import(\"cfg_malm.zig\");
test \"enums, optionals, slices, constants and public defns from Zig\" {
    const c = m.Config{};
    try std.testing.expectEqual(m.Map.lrm, c.map);
    try std.testing.expectEqual(@as(?u32, m.BTN_LEFT), c.button(1));
    try std.testing.expectEqual(@as(?u32, null), m.button(.{ .tap = false, .map = .lmr }, 1));
    const bs = [_]?m.Box{ .{ .x = 0, .w = 3 }, null, .{ .x = 1, .w = 9 } };
    try std.testing.expectEqual(@as(i32, 9), m.widest(&bs));
    try std.testing.expectEqual(@as(i32, 3), m.widest(bs[0..2]));
    try std.testing.expect(!@hasDecl(m, \"hidden\"));
}
")

(def source-m3-rest
  "(deferror TableError [:TableFull])
(defenum Kind u8 [:press :hold])
(defstruct Hit [^u8 mods ^u32 code])
(defunion Decision [:forward] [:fire u32] [:remap Hit])
(defarray Kinds 3 Kind)
(defstruct Table [^Kinds kinds ^usize len ^(? u16) leader]
  {:defaults {:kinds (array-repeat Kinds :hold) :len 0 :leader nil}
   :methods {:add add :decide decide}})
(defn ^(! void TableError) add [^(&mut Table) t ^Kind k]
  (if (>= (. t :len) 3)
    (err :TableFull)
    (do (set! (aget (. t :kinds) (. t :len)) k) (set! (. t :len) (+ (. t :len) 1)) (ok))))
(defn ^Decision decide [^Table t ^u32 code]
  (if (= code 0) :forward (match (aget (. t :kinds) 0) :press [:fire code] :hold [:remap (Hit 4 code)])))
(defn ^(! u32 TableError) add-two [^(&mut Table) t]
  (try! (add t :press)) (try! (add t :press)) (ok (as u32 (. t :len))))")

(def zig-test-m3-rest
  "const std = @import(\"std\");
const m = @import(\"rt_malm.zig\");
test \"unions, error sets, error unions and enum(u8) from Zig\" {
    try std.testing.expectEqual(u8, @typeInfo(m.Kind).@\"enum\".tag_type);
    var t = m.Table{};
    try std.testing.expectEqual(m.Kind.hold, t.kinds[2]);
    try std.testing.expectEqual(m.Decision{ .remap = .{ .mods = 4, .code = 9 } }, t.decide(9));
    try t.add(.press);
    try std.testing.expectEqual(m.Decision{ .fire = 9 }, t.decide(9));
    try std.testing.expectEqual(m.Decision.forward, t.decide(0));
    try std.testing.expectEqual(@as(u32, 3), try m.add_two(&t));
    try std.testing.expectError(error.TableFull, t.add(.hold));
    try std.testing.expectError(error.TableFull, m.add_two(&t));
    const e: m.TableError = error.TableFull;
    try std.testing.expect(e == error.TableFull);
    switch (t.decide(1)) {
        .forward, .remap => return error.TestUnexpectedResult,
        .fire => |c| try std.testing.expectEqual(@as(u32, 1), c),
    }
}
")

(defn m3-rest-problems []
  (let [mod (m/zig-module source-m3-rest "rt.malm")
        dir (z/work-dir)
        _ (spit (str dir "/rt_malm.zig") mod)
        _ (spit (str dir "/rt_test.zig") zig-test-m3-rest)
        {:keys [exit err]} (apply sh/sh (z/zig-bin) "test" "-OReleaseSafe" (concat (z/cache-flags) ["rt_test.zig" :dir dir]))]
    (cond-> []
      (not (str/includes? mod "pub const Decision = union(enum) { forward, fire: u32, remap: Hit };")) (conj "Decision is not a pub union(enum)")
      (not (str/includes? mod "pub const TableError = error { TableFull };")) (conj "TableError is not a pub error set")
      (not (zero? exit)) (conj (str "zig test (M3 rest) failed:\n" err)))))

(defn m3-problems []
  (let [mod (m/zig-module source-m3 "cfg.malm")
        dir (z/work-dir)
        _ (spit (str dir "/cfg_malm.zig") mod)
        _ (spit (str dir "/cfg_test.zig") zig-test-m3)
        {:keys [exit err]} (apply sh/sh (z/zig-bin) "test" "-OReleaseSafe" (concat (z/cache-flags) ["cfg_test.zig" :dir dir]))]
    (cond-> []
      (not (str/includes? mod "pub const Map = enum { lrm, lmr };")) (conj "Map is not a pub enum")
      (not (zero? exit)) (conj (str "zig test (M3) failed:\n" err)))))

(def source-generic
  "(defgeneric Ring [T ^usize initial ^usize max]\n  {:requires [(> initial 0) (<= initial max)]}\n  (defstruct Ring [^(buf T) items ^usize head ^usize count ^u64 dropped]\n    {:invariant [(<= count (len items)) (<= (len items) max) (or (= (len items) 0) (< head (len items)))]\n     :defaults {:items (empty-buf T) :head 0 :count 0 :dropped 0}})\n  (defn- ^:alloc ^bool grow [^(&mut Ring) self]\n    (let [^usize old (len (. self :items))]\n      (if (>= old max)\n        false\n        (if-some [fresh (alloc T (if (= old 0) initial (min (* old 2) max)))]\n          (let-mut [items fresh]\n            (loop [^usize i 0] {:bound (- (. self :count) i)}\n              (if (< i (. self :count))\n                (do (set! (aget items i) (aget (. self :items) (rem (+ (. self :head) i) old)))\n                    (recur (+ i 1)))\n                true))\n            (free! (. self :items))\n            (set! (. self :items) items)\n            (set! (. self :head) 0)\n            true)\n          false))))\n  (defn ^:alloc ^bool push [^(&mut Ring) self ^T item]\n    (if (and (= (. self :count) (len (. self :items))) (not (grow self)))\n      (do (set! (. self :dropped) (+ (. self :dropped) 1))\n          false)\n      (do (set! (aget (. self :items) (rem (+ (. self :head) (. self :count)) (len (. self :items)))) item)\n          (set! (. self :count) (+ (. self :count) 1))\n          true)))\n  (defn ^(? T) pop [^(&mut Ring) self]\n    (if (= (. self :count) 0)\n      nil\n      (let [item (aget (. self :items) (. self :head))]\n        (set! (. self :head) (rem (+ (. self :head) 1) (len (. self :items))))\n        (set! (. self :count) (- (. self :count) 1))\n        (some item))))\n  (defn ^:alloc ^void deinit [^(&mut Ring) self]\n    (free! (. self :items))\n    (set! self (Ring (empty-buf T) 0 0 0))))\n")

(def zig-test-generic
  "const std = @import(\"std\");
const m = @import(\"ring_malm.zig\");
test \"a generic is a Zig function of its parameters; ^:alloc defns take the allocator\" {
    const a = std.testing.allocator; // fails the test on a leak
    var r = m.Ring(u32, 2, 4){};
    var i: u32 = 0;
    while (i < 6) : (i += 1) _ = r.push(i, a);
    try std.testing.expectEqual(@as(u64, 2), r.dropped);
    try std.testing.expectEqual(@as(usize, 4), r.items.len);
    try std.testing.expectEqual(@as(?u32, 0), r.pop());
    try std.testing.expect(r.push(9, a));
    try std.testing.expectEqual(@as(?u32, 1), r.pop());
    r.deinit(a);
    try std.testing.expectEqual(@as(usize, 0), r.items.len);
    // out of memory: the push is refused and counted, never lost unseen
    var fa = std.testing.FailingAllocator.init(a, .{ .fail_index = 1 });
    var s = m.Ring(u8, 1, 8){};
    try std.testing.expect(s.push(1, fa.allocator()));
    try std.testing.expect(!s.push(2, fa.allocator()));
    try std.testing.expectEqual(@as(u64, 1), s.dropped);
    try std.testing.expectEqual(@as(?u8, 1), s.pop());
    s.deinit(fa.allocator());
}
")

(defn generic-problems []
  (let [mod (m/zig-module source-generic "ring.malm")
        dir (z/work-dir)
        _ (spit (str dir "/ring_malm.zig") mod)
        _ (spit (str dir "/ring_test.zig") zig-test-generic)
        {:keys [exit err]} (apply sh/sh (z/zig-bin) "test" "-OReleaseSafe" (concat (z/cache-flags) ["ring_test.zig" :dir dir]))]
    (cond-> []
      (not (str/includes? mod "pub fn Ring(comptime m_T_Ring: type, comptime m_initial_Ring: usize, comptime m_max_Ring: usize) type {"))
      (conj "Ring is not a pub Zig function of its parameters")
      (str/includes? mod "pub const grow") (conj "a defn- is public")
      (not (zero? exit)) (conj (str "zig test (generic) failed:\n" err)))))

(defn shared-rt-problems []
  (let [dir (z/work-dir)
        mods {"stack" source "cfg" source-m3 "rt" source-m3-rest "ring" source-generic}
        zs (into {} (for [[stem src] mods] [stem (m/zig-module src (str stem ".malm") "." {:rt "malm_rt.zig"})]))
        rt-out (:out (sh/sh "bin/malm" "emit-rt"))
        canonical-rt (slurp "lib/malm_rt.zig")
        _ (spit (str dir "/malm_rt.zig") rt-out)
        _ (doseq [[stem z] zs] (spit (str dir "/" stem "_malm.zig") z))
        _ (doseq [[f t] {"stack_test.zig" zig-test "cfg_test.zig" zig-test-m3 "rt_test.zig" zig-test-m3-rest "ring_test.zig" zig-test-generic}]
            (spit (str dir "/" f) t))
        _ (spit (str dir "/all_test.zig") "test {\n    _ = @import(\"stack_test.zig\");\n    _ = @import(\"cfg_test.zig\");\n    _ = @import(\"rt_test.zig\");\n    _ = @import(\"ring_test.zig\");\n}\n")
        {:keys [exit err]} (apply sh/sh (z/zig-bin) "test" "-OReleaseSafe" (concat (z/cache-flags) ["all_test.zig" :dir dir]))
        src-file (str dir "/shared_stack.malm")
        mod-file (str dir "/shared_stack_malm.zig")
        _ (spit src-file source)
        cli-exit (binding [*out* (java.io.StringWriter.) *err* (java.io.StringWriter.)]
                   (main/-main "emit-module" src-file "-o" mod-file "--shared-rt" "malm_rt"))
        shared-mod (when (zero? cli-exit) (slurp mod-file))
        _ (spit (str dir "/shared_test.zig") (str/replace zig-test "stack_malm.zig" "shared_stack_malm.zig"))
        canonical-abs (.getAbsolutePath (java.io.File. "lib/malm_rt.zig"))
        named-res (apply sh/sh (z/zig-bin) "test"
                         (concat (z/cache-flags)
                                 ["-OReleaseSafe" "--dep" "malm_rt" (str "-Mroot=" dir "/shared_test.zig")
                                  "-OReleaseSafe" (str "-Mmalm_rt=" canonical-abs)
                                  :dir dir]))]
    (cond-> []
      (not= e/rt-source canonical-rt) (conj "lib/malm_rt.zig differs from malm.emit/rt-source (run bin/malm emit-rt -o lib/malm_rt.zig)")
      (not= rt-out canonical-rt) (conj "lib/malm_rt.zig differs from bin/malm emit-rt")
      (some #(str/includes? % "fn maget(") (vals zs)) (conj "a module with --rt still carries its own helpers")
      (not (every? #(str/includes? % "const _rt = @import(\"malm_rt.zig\");") (vals zs))) (conj "a module with --rt does not import malm_rt.zig")
      (not (zero? exit)) (conj (str "zig test (shared malm_rt.zig) failed:\n" err))
      (not (zero? cli-exit)) (conj (str "malm emit-module --shared-rt exited " cli-exit))
      (or (nil? shared-mod) (not (str/includes? shared-mod "const _rt = @import(\"malm_rt\");")))
      (conj "emit-module --shared-rt malm_rt did not emit @import(\"malm_rt\")")
      (and shared-mod (str/includes? shared-mod "fn maget("))
      (conj "emit-module --shared-rt malm_rt still inlined runtime helpers")
      (not (zero? (:exit named-res)))
      (conj (str "zig test (--shared-rt malm_rt via lib/malm_rt.zig) failed:\n" (:err named-res))))))

(defn ns-require-problems []
  (let [dir (z/work-dir)
        limits "(ns segel.limits)\n(defconst ^u32 MAX 8)\n(defstruct Box [^i32 x ^i32 w])\n(defn ^i32 right [^Box b] (+ (. b :x) (. b :w)))\n"
        router "(ns segel.input.router (:require [segel.limits :as lim]))\n(defn ^i32 edge [^lim/Box b ^u32 n] (if (< n lim/MAX) (lim/right b) 0i32))\n"
        _ (doseq [d ["src/input"]] (.mkdirs (java.io.File. (str dir "/" d))))
        _ (spit (str dir "/src/limits.malm") limits)
        _ (spit (str dir "/src/input/router.malm") router)
        lz (m/zig-module limits "limits.malm" (str dir "/src"))
        rz (m/zig-module router "router.malm" (str dir "/src/input"))
        _ (spit (str dir "/src/limits_malm.zig") lz)
        _ (spit (str dir "/src/input/router_malm.zig") rz)
        _ (spit (str dir "/src/ns_test.zig")
                "const std = @import(\"std\");\nconst r = @import(\"input/router_malm.zig\");\nconst l = @import(\"limits_malm.zig\");\ntest \"a module that requires another\" {\n    const b = l.Box{ .x = 3, .w = 4 };\n    try std.testing.expectEqual(@as(i32, 7), r.edge(b, 2));\n    try std.testing.expectEqual(@as(i32, 0), r.edge(b, l.MAX));\n}\n")
        {:keys [exit err]} (apply sh/sh (z/zig-bin) "test" "-OReleaseSafe" (concat (z/cache-flags) ["src/ns_test.zig" :dir dir]))]
    (cond-> []
      (not (str/includes? rz "const lim = @import(\"../limits_malm.zig\");")) (conj "router does not import ../limits_malm.zig")
      (not (zero? exit)) (conj (str "zig test (ns :require) failed:\n" err)))))

(defn const-array-problems []
  (let [src "(defarray Lut4 4 u8)\n(defn ^:total ^u8 lookup [^u8 i] (let [t (array Lut4 10u8 20u8 30u8 40u8)] (if (< i 4u8) (aget t (as usize i)) 0u8)))\n(defn ^:total ^u8 repeated [^u8 i] (let [t (array-repeat Lut4 7u8)] (if (< i 4u8) (aget t (as usize i)) 0u8)))\n(defn ^:total ^u8 dynamic [^u8 x ^u8 i] (let [t (array Lut4 x 20u8 30u8 40u8)] (if (< i 4u8) (aget t (as usize i)) 0u8)))\n"
        dir (z/work-dir)
        zig (m/zig-module src "lut.malm")
        _ (spit (str dir "/lut_malm.zig") zig)
        _ (spit (str dir "/lut_test.zig")
                "const std = @import(\"std\");\nconst l = @import(\"lut_malm.zig\");\ntest \"constant array literal and repeat\" {\n    try std.testing.expectEqual(@as(u8, 10), l.lookup(0));\n    try std.testing.expectEqual(@as(u8, 40), l.lookup(3));\n    try std.testing.expectEqual(@as(u8, 7), l.repeated(2));\n    try std.testing.expectEqual(@as(u8, 99), l.dynamic(99, 0));\n    try std.testing.expectEqual(@as(u8, 30), l.dynamic(99, 2));\n}\n")
        {:keys [exit err]} (apply sh/sh (z/zig-bin) "test" "-OReleaseSafe" (concat (z/cache-flags) ["lut_test.zig" :dir dir]))]
    (cond-> []
      (not (str/includes? zig "Lut4{ 10, 20, 30, 40 }"))
      (conj "constant (array ...) did not emit comptime literal without rt()")
      (not (str/includes? zig "@as(Lut4, @splat(@as(u8, 7)))"))
      (conj "constant (array-repeat ...) did not emit comptime splat without rt()")
      (not (zero? exit)) (conj (str "zig test (const-array) failed:\n" err)))))

(defn -main []
  (let [mod (m/zig-module source "stack.malm")
        dir (z/work-dir)
        problems (cond-> []
                   (not (str/includes? mod "pub const Stack = struct")) (conj "Stack is not pub")
                   (not (str/includes? mod "len: u32 = 0,")) (conj "len has no plain name and default")
                   (str/includes? mod "pub fn main") (conj "a module has a main")
                   (not= #{"stack-of" "stack-push" "stack-sum" "stack-scaled"}
                         (set (map :fn (smt/verify-program (m/checked-library source)))))
                   (conj "malm verify does not see the module's functions"))
        _ (spit (str dir "/stack_malm.zig") mod)
        _ (spit (str dir "/stack_test.zig") zig-test)
        {:keys [exit err]} (apply sh/sh (z/zig-bin) "test" "-OReleaseSafe" (concat (z/cache-flags) ["stack_test.zig" :dir dir]))
        problems (into (cond-> problems (not (zero? exit)) (conj (str "zig test failed:\n" err))) (concat (m3-problems) (m3-rest-problems) (generic-problems) (shared-rt-problems) (ns-require-problems) (const-array-problems)))]
    (if (seq problems)
      (do (println "FAIL emit-module:") (run! #(println " " %) problems) false)
      (do (println "ok   emit-module: Zig tests use its defaults, methods, enums, optionals, slices, constants, public defns, unions, error unions and enum(u8), a generic with ^:alloc defns, all four sharing malm_rt.zig, and an ns :require of another module (ReleaseSafe)") true))))
