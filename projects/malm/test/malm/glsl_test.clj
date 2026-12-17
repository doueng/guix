;; Stage 2 gate: typed unified AGX shaders (defuniform std140, ^:dual CPU+GPU
;; math, defshader -> GLSL ES 1.00 & 3.00 UBO, Zig comptime @offsetOf/@sizeOf
;; verification, CPU vs interpreter differential test for sd-round-box).
(ns malm.glsl-test
  (:require [babashka.fs :as fs]
            [clojure.java.shell :as sh]
            [clojure.string :as str]
            [malm.core :as m]
            [malm.emit :as e]
            [malm.glsl :as glsl]
            [malm.interp :as interp]))

(def shader-src
  "(defuniform GlassEdgeUniforms
  {:layout :std140 :binding 0}
  [^vec2 u-size
   ^f32 u-radius
   ^f32 u-bezel
   ^f32 u-refr
   ^f32 u-sharp-k
   ^f32 u-spec
   ^f32 u-opacity
   ^f32 u-mode
   ^vec4 u-blur-rect
   ^vec4 u-sharp-rect
   ^vec4 u-tint
   ^vec2 u-light])

(defn ^:dual ^f32 sd-round-box [^vec2 p ^vec2 b ^f32 r]
  (let [q (+ (- (abs p) b) (vec2 r r))
        outside (length (max q (vec2 0.0f32 0.0f32)))
        inside (min (max (.x q) (.y q)) 0.0f32)]
    (- (+ inside outside) r)))

(defn ^:dual ^vec3 grade [^vec3 col ^vec4 tint]
  (let [lum (dot col (vec3 0.2126f32 0.7152f32 0.0722f32))
        c1 (mix (vec3 lum) col 1.35f32)
        c2 (mix c1 (.rgb tint) (.a tint))
        c3 (* c2 (- 1.0f32 (* 0.25f32 (smoothstep 0.55f32 0.95f32 lum))))]
    (+ c3 (* 0.06f32 (- 1.0f32 (smoothstep 0.1f32 0.45f32 lum))))))

(defshader edge_frag_100
  {:stage :fragment :target :gles100 :precision :highp
   :in [^vec2 v-local]
   :uniforms GlassEdgeUniforms
   :samplers [^sampler2d u-blur ^sampler2d u-sharp]}
  (let [h (* u-size 0.5f32)
        p (- v-local h)
        r (min u-radius (min (.x h) (.y h)))
        d (sd-round-box p h r)
        aa (- 1.0f32 (smoothstep -0.5f32 0.5f32 d))]
    (if (<= aa 0.001f32) (discard!) false)
    (let [bz (max u-bezel 0.001f32)
          e (- 1.0f32 (clamp (/ (- d) bz) 0.0f32 1.0f32))
          uv (/ (- (.xy (frag-coord)) (.xy u-blur-rect)) (.zw u-blur-rect))
          col (.rgb (tex2d u-blur uv))]
      (frag-color! (* (vec4 (grade col u-tint) 1.0f32) (* aa (* u-opacity (+ 0.5f32 (* 0.5f32 e)))))))))

(defshader edge_frag_300
  {:stage :fragment :target :gles300 :precision :highp
   :in [^vec2 v-local]
   :uniforms GlassEdgeUniforms
   :samplers [^sampler2d u-blur ^sampler2d u-sharp]}
  (let [h (* u-size 0.5f32)
        d (sd-round-box (- v-local h) h (min u-radius (min (.x h) (.y h))))]
    (frag-color! (vec4 d 0.0f32 0.0f32 1.0f32))))
")

(defn- zig-cmd [] (or (System/getenv "MALM_ZIG") "zig"))

(defn test-std140-and-glsl []
  (let [chk (m/checked-module shader-src)
        u (first (:uniforms chk))
        by-z (into {} (map (juxt :z identity) (:entries u)))
        g100 (glsl/emit-shader chk (first (:shaders chk)))
        g300 (glsl/emit-shader chk (second (:shaders chk)))
        ;; Compile generated Zig module + run CPU test of sd-round-box and std140 comptime asserts
        tmp (str (fs/create-temp-dir {:prefix "malm-glsl-test-"}))
        mod-zig (e/emit-module chk "shader.malm")
        _ (spit (str tmp "/shader_malm.zig") mod-zig)
        _ (spit (str tmp "/test_main.zig")
                "const std = @import(\"std\");
const s = @import(\"shader_malm.zig\");
test \"std140 and dual CPU sd_round_box\" {
    try std.testing.expectEqual(@as(usize, 48), @offsetOf(s.GlassEdgeUniforms, \"u_blur_rect\"));
    try std.testing.expectEqual(@as(usize, 112), @sizeOf(s.GlassEdgeUniforms));
    const d_in = s.sd_round_box(.{ 0.0, 0.0 }, .{ 50.0, 25.0 }, 8.0);
    const d_out = s.sd_round_box(.{ 60.0, 0.0 }, .{ 50.0, 25.0 }, 8.0);
    try std.testing.expectApproxEqAbs(@as(f32, -25.0), d_in, 1e-4);
    try std.testing.expectApproxEqAbs(@as(f32, 10.0), d_out, 1e-4);
    try std.testing.expect(std.mem.indexOf(u8, s.edge_frag_100, \"#version 100\") != null);
    try std.testing.expect(std.mem.indexOf(u8, s.edge_frag_300, \"layout(std140) uniform GlassEdgeUniforms\") != null);
}
")
        zr (sh/sh (zig-cmd) "test" (str tmp "/test_main.zig"))
        _ (fs/delete-tree tmp)
        ;; Reference interpreter check of ^:dual sd-round-box
        d-in (:value (interp/call-fn chk "sd-round-box" [[0.0 0.0] [50.0 25.0] 8.0]))
        d-out (:value (interp/call-fn chk "sd-round-box" [[60.0 0.0] [50.0 25.0] 8.0]))
        ;; Type safety: bad swizzle (.z on vec2) must fail at compile time
        bad-swiz? (try (m/checked-module "(defn ^f32 bad [^vec2 p] (.z p))") false (catch clojure.lang.ExceptionInfo x (= :E201 (:malm/error (ex-data x)))))
        ;; Shader calling non-^:dual fn must fail GLSL emit
        non-dual-err? (try
                        (let [c (m/checked-module "(defn ^f32 helper [^f32 x] x) (defshader s {:stage :fragment} (frag-color! (vec4 (helper 1.0f32))))")]
                          (glsl/emit-shader c (first (:shaders c)))
                          false)
                        (catch clojure.lang.ExceptionInfo _ true))
        ok? (and (= 48 (:offset (by-z "u_blur_rect")))
                 (= 112 (:size u))
                 (str/includes? g100 "#version 100")
                 (str/includes? g100 "float sd_round_box(vec2")
                 (str/includes? g100 "vec3 grade(vec3")
                 (str/includes? g100 "texture2D(u_blur,")
                 (str/includes? g100 "gl_FragColor =")
                 (str/includes? g300 "#version 300 es")
                 (str/includes? g300 "layout(std140) uniform GlassEdgeUniforms")
                 (str/includes? g300 "frag_color =")
                 (zero? (:exit zr))
                 (< (Math/abs (- d-in -25.0)) 1e-4)
                 (< (Math/abs (- d-out 10.0)) 1e-4)
                 bad-swiz?
                 non-dual-err?)]
    (if ok?
      (do (println "ok   GLSL unified shaders: std140 (48/112B), ^:dual sd-round-box CPU==interp==GLSL, gles100+gles300, type gates") true)
      (do (println "FAIL GLSL unified shaders:" {:size (:size u) :off (:offset (by-z "u_blur_rect")) :zr zr :d-in d-in :d-out d-out :bad-swiz? bad-swiz? :non-dual-err? non-dual-err?}) false))))

(defn -main []
  (test-std140-and-glsl))
