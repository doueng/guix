;; malm emit-module (T503): the Zig module segel imports. Its structs are pub
;; with plain field names, :defaults and :methods; a Zig test that imports
;; it compiles and passes in ReleaseSafe, using each as Zig code would.
(ns malm.module-test
  (:require [clojure.java.shell :as sh]
            [clojure.string :as str]
            [malm.core :as m]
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
  "T505 (M3): what segel's touchpad and presence modules use."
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

(defn m3-problems []
  (let [mod (m/zig-module source-m3 "cfg.malm")
        dir (z/work-dir)
        _ (spit (str dir "/cfg_malm.zig") mod)
        _ (spit (str dir "/cfg_test.zig") zig-test-m3)
        {:keys [exit err]} (apply sh/sh (z/zig-bin) "test" "-OReleaseSafe" (concat (z/cache-flags) ["cfg_test.zig" :dir dir]))]
    (cond-> []
      (not (str/includes? mod "pub const Map = enum { lrm, lmr };")) (conj "Map is not a pub enum")
      (not (zero? exit)) (conj (str "zig test (M3) failed:\n" err)))))

(defn -main []
  (let [mod (m/zig-module source "stack.malm")
        dir (z/work-dir)
        problems (cond-> []
                   (not (str/includes? mod "pub const Stack = struct")) (conj "Stack is not pub")
                   (not (str/includes? mod "len: u32 = 0,")) (conj "len has no plain name and default")
                   (str/includes? mod "pub fn main") (conj "a module has a main")
                   ;; malm verify takes a module too: no E304 for its missing main
                   (not= #{"stack-of" "stack-push" "stack-sum" "stack-scaled"}
                         (set (map :fn (smt/verify-program (m/checked-library source)))))
                   (conj "malm verify does not see the module's functions"))
        _ (spit (str dir "/stack_malm.zig") mod)
        _ (spit (str dir "/stack_test.zig") zig-test)
        {:keys [exit err]} (apply sh/sh (z/zig-bin) "test" "-OReleaseSafe" (concat (z/cache-flags) ["stack_test.zig" :dir dir]))
        problems (into (cond-> problems (not (zero? exit)) (conj (str "zig test failed:\n" err))) (m3-problems))]
    (if (seq problems)
      (do (println "FAIL emit-module:") (run! #(println " " %) problems) false)
      (do (println "ok   emit-module: Zig tests use its defaults, methods, enums, optionals, slices, constants and public defns (ReleaseSafe)") true))))
