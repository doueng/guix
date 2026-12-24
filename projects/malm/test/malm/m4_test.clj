(ns malm.m4-test
  (:require [babashka.fs :as fs]
            [clojure.java.shell :as sh]
            [clojure.string :as str]
            [malm.core :as core]
            [malm.emit :as emit]
            [malm.interp :as interp]
            [malm.smt :as smt]
            [malm.zig :as z]))

(def fails (atom 0))

(defn check! [label ok? & [detail]]
  (if ok?
    (println "  OK:" label)
    (do (swap! fails inc)
        (println "  FAIL:" label (or detail "")))))

(defn run-both [stem src]
  (let [chk (core/checked src)
        ir (interp/run chk)
        zsrc (emit/emit-program chk)
        b (z/build! zsrc stem "ReleaseSafe")
        zr (if (:bin b) (z/outcome (:bin b)) {:build-error (:error b)})]
    {:checked chk :zsrc zsrc :interp ir :zig zr}))

(defn test-strings-and-borrows []
  (let [src "
(defstruct Pair [^i32 a ^i32 b])

(defn ^i32 sum-ref [^(& Pair) p]
  (+ (. p :a) (. p :b)))

(defn ^bool str-check [^cstr s ^(slice u8) b]
  (and (= s \"hello\") (and (= b \"world\") (= (len b) 5usize))))

(defn ^i32 main []
  (let [p (Pair 17i32 25i32)]
    (if (str-check \"hello\" \"world\")
      (sum-ref p)
      0i32)))
"
        {:keys [zsrc interp zig]} (run-both "m4_str" src)]
    (check! "strings + &T interp == 42" (= {:value 42} interp) interp)
    (check! "strings + &T zig == 42" (= {:value "42"} zig) zig)
    (check! "&T emits *const" (str/includes? zsrc "*const S_") zsrc)))

(defn test-nan-and-defer []
  (let [src "
(deferror Err [:boom])

(defn ^(! i32 Err) run-defer [^(&mut i32) acc ^bool fail?]
  (defer (set! acc (+ acc 10i32)))
  (on-err (set! acc (+ acc 100i32)))
  (if fail?
    (err :boom)
    (ok 1i32)))

(defn ^i32 main []
  (let-mut [a 0i32 b 0i32]
    (let [r1 (run-defer a false)
          r2 (run-defer b true)
          x (nan f32)
          n1 (if (nan? x) 1i32 0i32)
          n2 (if (nan? 3.5f32) 1000i32 0i32)]
      (+ (+ a b) (+ n1 n2)))))
"
        {:keys [interp zig]} (run-both "m4_nan_defer" src)]
    (check! "nan + defer + on-err interp == 121" (= {:value 121} interp) interp)
    (check! "nan + defer + on-err zig == 121" (= {:value "121"} zig) zig)))

(defn test-const-array []
  (let [src "
(defconst ^usize N 64usize)
(defarray Table N i32)

(defn ^i32 main []
  (let [t (array-repeat Table 7i32)]
    (+ (aget t 0u32) (aget t 63u32))))
"
        {:keys [interp zig]} (run-both "m4_const_arr" src)]
    (check! "defconst-sized defarray interp == 14" (= {:value 14} interp) interp)
    (check! "defconst-sized defarray zig == 14" (= {:value "14"} zig) zig)))

(defn test-simd-and-z3 []
  (let [src "
(defstruct Box [^i32 x ^i32 y ^i32 w ^i32 h]
  {:invariant [(>= w 0i32) (>= h 0i32)
               (<= x 10000i32) (>= x -10000i32)
               (<= y 10000i32) (>= y -10000i32)
               (<= w 10000i32) (<= h 10000i32)]})

(defn ^Box scalar-intersect [^Box a ^Box b]
  (let [x1 (max (. a :x) (. b :x))
        y1 (max (. a :y) (. b :y))
        x2 (min (+ (. a :x) (. a :w)) (+ (. b :x) (. b :w)))
        y2 (min (+ (. a :y) (. a :h)) (+ (. b :y) (. b :h)))]
    (Box x1 y1 (max 0i32 (- x2 x1)) (max 0i32 (- y2 y1)))))

(defn ^Box simd-intersect [^Box a ^Box b]
  (let [va (simd-vec i32 (. a :x) (. a :y) (+ (. a :x) (. a :w)) (+ (. a :y) (. a :h)))
        vb (simd-vec i32 (. b :x) (. b :y) (+ (. b :x) (. b :w)) (+ (. b :y) (. b :h)))
        lo (max va vb)
        hi (min va vb)
        x1 (simd-lane lo 0u32)
        y1 (simd-lane lo 1u32)
        x2 (simd-lane hi 2u32)
        y2 (simd-lane hi 3u32)]
    (Box x1 y1 (max 0i32 (- x2 x1)) (max 0i32 (- y2 y1)))))

(defn ^bool simd-matches-scalar [^Box a ^Box b]
  {:ensures [%]}
  (= (simd-intersect a b) (scalar-intersect a b)))

(defn ^i32 main []
  (let [a (Box 10i32 20i32 100i32 50i32)
        b (Box 40i32 30i32 120i32 25i32)
        r (simd-intersect a b)
        v (simd-vec i32 1i32 2i32 3i32 4i32)
        sh (simd-shuffle v v [3 2 1 0])]
    (+ (+ (. r :w) (. r :h)) (simd-hadd sh))))
"
        {:keys [checked interp zig]} (run-both "m4_simd" src)
        res (smt/verify-fn checked "simd-matches-scalar")]
    (check! "SIMD intersect + shuffle + hadd interp == 105" (= {:value 105} interp) interp)
    (check! "SIMD intersect + shuffle + hadd zig == 105" (= {:value "105"} zig) zig)
    (check! "Z3 proves SIMD Box.intersect == scalar Box.intersect" (= :proved (:status res)) res)))

(defn test-cross-module-use []
  (let [dir (str (z/work-dir) "/m4_use")
        _ (fs/create-dirs dir)
        geom-src "
(defconst ^i32 SCALE 2i32)
(defstruct Pt [^i32 x ^i32 y])
(defn ^i32 manhattan [^Pt p]
  (* SCALE (+ (. p :x) (. p :y))))
"
        app-src "
(use \"geom.malm\" :as g)
(defn ^i32 main []
  (let [p (g/Pt 5i32 8i32)]
    (+ (g/manhattan p) g/SCALE)))
"]
    (spit (str dir "/geom.malm") geom-src)
    (spit (str dir "/app.malm") app-src)
    (spit (str dir "/geom_malm.zig") (core/zig-module geom-src "geom.malm" dir))
    (let [a-chk (core/checked app-src dir)
          _ (spit (str dir "/app.zig") (emit/emit-program a-chk))
          ir (interp/run a-chk)
          bin (str dir "/app")
          {:keys [exit err]} (apply sh/sh (z/zig-bin) "build-exe" "-OReleaseSafe" (str "-femit-bin=" bin)
                                    (concat (z/cache-flags) [(str dir "/app.zig") :dir dir]))
          run-res (when (zero? exit) (z/outcome bin))]
      (check! "cross-module use interp == 28" (= {:value 28} ir) ir)
      (check! "cross-module use zig build" (zero? exit) err)
      (check! "cross-module use zig run == 28" (= {:value "28"} run-res) run-res))))

(defn test-ffi-and-comptime []
  (let [dir (str (z/work-dir) "/m5_ffi")
        _ (fs/create-dirs dir)
        c-stub (str dir "/c_stub.zig")
        mod-zig (str dir "/ffi_mod_malm.zig")
        test-zig (str dir "/test_ffi.zig")
        mod-src "
(zig-import \"c_stub.zig\" :as c)
(defopaque CListener \"c.CListener\")
(defextern ^i32 c-add \"c.c_add\" [^i32 a ^i32 b])
(defextern-const ^i32 C-MAGIC \"c.MAGIC\")

(defstruct Host [^i32 id ^CListener listener]
  {:extern true
   :defaults {:id 0i32 :listener (zeroes CListener)}})

(defstruct GlassCfg [^f32 blur ^i32 radius ^bool enabled])

(defcomptime gen-field-count [type-sym fn-sym]
  (let [info (type-info type-sym)
        n (count (:fields info))]
    (list 'defn (with-meta fn-sym {:tag 'i32}) []
          (symbol (str n \"i32\")))))

(defcomptime gen-shader [name-sym uniforms]
  (let [fields (vec (for [[u _] uniforms]
                      (with-meta (symbol (str \"u_\" (name u))) {:tag 'i32})))
        defaults (into {} (for [[u _] uniforms]
                            [(keyword (str \"u_\" (name u))) (symbol \"-1i32\")]))
        glsl (apply str (for [[u ty] uniforms]
                          (str \"uniform \" (name ty) \" u_\" (name u) \";\\n\")))]
    (list 'do
          (list 'defconst (with-meta (symbol (str (name name-sym) \"_glsl\")) {:tag 'cstr}) glsl)
          (list 'defstruct name-sym fields {:defaults defaults}))))

(comptime (gen-field-count 'GlassCfg 'glassCfgFieldCount))
(comptime (gen-shader 'BlurProg [[:sigma :float] [:radius :int]]))

(defn ^:cc/c ^i32 cbHostId [^(ptr-mut CListener) lptr]
  (let [h (container-of Host :listener lptr)]
    (c-add (. (deref h) :id) C-MAGIC)))

(defn ^i32 checkZigExpr [^i32 x]
  (zig-expr i32 \"($0 * 2 + 1)\" x))
"]
    (spit c-stub "
pub const CListener = extern struct {
    tag: i32 = 0,
};
pub const MAGIC: i32 = 77;
pub fn c_add(a: i32, b: i32) callconv(.c) i32 {
    return a + b;
}
")
    (spit mod-zig (core/zig-module mod-src "ffi_mod.malm" dir))
    (spit test-zig "
const std = @import(\"std\");
const m = @import(\"ffi_mod_malm.zig\");
test \"ffi and phase-2 comptime\" {
    var h: m.Host = .{ .id = 23 };
    const got = m.cbHostId(&h.listener);
    try std.testing.expectEqual(@as(i32, 100), got);
    try std.testing.expectEqual(@as(i32, 3), m.glassCfgFieldCount());
    const p: m.BlurProg = .{};
    try std.testing.expectEqual(@as(i32, -1), p.u_sigma);
    try std.testing.expectEqual(@as(i32, -1), p.u_radius);
    try std.testing.expect(std.mem.indexOf(u8, m.BlurProg_glsl, \"uniform float u_sigma;\") != null);
    try std.testing.expectEqual(@as(i32, 11), m.checkZigExpr(5));
}
")
    (let [{:keys [exit out err]} (apply sh/sh (z/zig-bin) "test" "-OReleaseSafe" (concat (z/cache-flags) [test-zig :dir dir]))]
      (check! "FFI + container-of + callconv(.c) + defcomptime + type-info zig test" (zero? exit) (str out "\n" err)))))

(defn -main [& _]
  (reset! fails 0)
  (println "m4_test:")
  (test-strings-and-borrows)
  (test-nan-and-defer)
  (test-const-array)
  (test-simd-and-z3)
  (test-cross-module-use)
  (test-ffi-and-comptime)
  (zero? @fails))
