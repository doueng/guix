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
        {:keys [exit err]} (sh/sh (z/zig-bin) "test" "-OReleaseSafe" "stack_test.zig" :dir dir)
        problems (cond-> problems (not (zero? exit)) (conj (str "zig test failed:\n" err)))]
    (if (seq problems)
      (do (println "FAIL emit-module:") (run! #(println " " %) problems) false)
      (do (println "ok   emit-module: a Zig test uses its defaults and methods (ReleaseSafe)") true))))
