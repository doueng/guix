;; Stage 2: Typed Malm AST -> GLSL ES 1.00 / 3.00 emitter for Apple M1 AGX.
;; Lowers defuniform (std140), ^:dual math functions, and defshader bodies
;; directly from the type-checked core AST with zero raw GLSL strings.
(ns malm.glsl
  (:require [clojure.string :as str]
            [malm.check :as c]))

(def ^:dynamic *target* :gles100)
(def ^:dynamic *fn-map* {})

(defn gident [s]
  (str/replace s #"[^A-Za-z0-9_]" "_"))

(defn gty [t]
  (cond (= t :f32) "float"
        (= t :f64) "float"
        (= t :i32) "int"
        (= t :u32) "uint"
        (= t :bool) "bool"
        (= t :void) "void"
        (= t :sampler2d) "sampler2D"
        (= t :sampler-ext) "samplerExternalOES"
        (= t [:vec 2 :f32]) "vec2"
        (= t [:vec 3 :f32]) "vec3"
        (= t [:vec 4 :f32]) "vec4"
        (= t [:vec 16 :f32]) "mat4"
        :else (throw (ex-info (str "glsl: unsupported type " (c/tname t)) {:type t}))))

(defn gfloat [v]
  (let [s (str (double v))]
    (if (or (str/includes? s ".") (str/includes? s "E") (str/includes? s "e"))
      s
      (str s ".0"))))

(def glsl-op
  {"+" "+" "-" "-" "*" "*" "/" "/"
   "<" "<" "<=" "<=" ">" ">" ">=" ">="
   "=" "==" "not=" "!=" "and" "&&" "or" "||"})

(def swiz-chars [\x \y \z \w])

(declare gexpr gstmt)

(defn gexpr [e]
  (case (:op e)
    :lit (cond (= :bool (:ty e)) (if (:v e) "true" "false")
               (c/float-type? (:ty e)) (gfloat (:v e))
               :else (str (:v e)))
    :local (gident (:z e))
    :as (let [to (:ty e) sub (gexpr (:e e))]
          (str (gty to) "(" sub ")"))
    :simd-splat (str (gty (:ty e)) "(" (gexpr (:v e)) ")")
    :simd-vec (str (gty (:ty e)) "(" (str/join ", " (map gexpr (:args e))) ")")
    :simd-lane (str "(" (gexpr (:v e)) ")." (nth swiz-chars (:v (:idx e))))
    :simd-shuffle (if (= (:a e) (:b e))
                    (str "(" (gexpr (:a e)) ")." (apply str (map #(nth swiz-chars %) (:mask e))))
                    (str (gty (:ty e)) "("
                         (str/join ", "
                                   (for [idx (:mask e)]
                                     (if (< idx (:n e))
                                       (str "(" (gexpr (:a e)) ")." (nth swiz-chars idx))
                                       (str "(" (gexpr (:b e)) ")." (nth swiz-chars (- idx (:n e)))))))
                         ")"))
    :gpu-dot (str "dot(" (gexpr (first (:args e))) ", " (gexpr (second (:args e))) ")")
    :gpu-length (str "length(" (gexpr (:v e)) ")")
    :gpu-normalize (str "normalize(" (gexpr (:v e)) ")")
    :gpu-sign (str "sign(" (gexpr (:v e)) ")")
    :gpu-clamp (str "clamp(" (str/join ", " (map gexpr (:args e))) ")")
    :gpu-mix (str "mix(" (str/join ", " (map gexpr (:args e))) ")")
    :gpu-smoothstep (str "smoothstep(" (str/join ", " (map gexpr (:args e))) ")")
    :gpu-tex2d (str (if (= *target* :gles300) "texture(" "texture2D(")
                    (gexpr (:sampler e)) ", " (gexpr (:uv e)) ")")
    :gpu-frag-coord "gl_FragCoord"
    :prim (let [f (:f e)
                [a b] (:args e)]
            (case f
              "not" (str "(!" (gexpr a) ")")
              ("abs" "floor" "ceil" "sqrt" "exp" "sin" "cos") (str f "(" (gexpr a) ")")
              "round" (str "floor(" (gexpr a) " + 0.5)")
              ("min" "max") (str f "(" (gexpr a) ", " (gexpr b) ")")
              (str "(" (gexpr a) " " (glsl-op f) " " (gexpr b) ")")))
    :if (str "(" (gexpr (:c e)) " ? " (gexpr (:a e)) " : " (gexpr (:b e)) ")")
    :call (let [callee (get *fn-map* (:fn e))
                gnm (gident (if callee (:name callee) (:fn e)))]
            (str gnm "(" (str/join ", " (map gexpr (:args e))) ")"))
    (throw (ex-info (str "glsl: unsupported expression op " (name (:op e))) {:op (:op e)}))))

(defn- indent-str [n] (apply str (repeat (* n 4) \space)))

(defn gstmt
  "Lowers a statement/tail AST node into indented GLSL statements.
  When ret-mode is :return, returns the tail value; when :void, executes for effects."
  [e ind ret-mode]
  (let [pad (indent-str ind)]
    (case (:op e)
      :let (str (apply str
                       (for [[z t init] (:binds e)]
                         (str pad (gty t) " " (gident z) " = " (gexpr init) ";\n")))
                (gstmt (:body e) ind ret-mode))
      :let-mut (str (apply str
                           (for [[z t init] (:binds e)]
                             (str pad (gty t) " " (gident z) " = " (gexpr init) ";\n")))
                    (gstmt (:body e) ind ret-mode))
      :do (str (apply str (map #(gstmt % ind :void) (:stmts e)))
               (gstmt (:ret e) ind ret-mode))
      :set (let [lhs (gident (:root e))]
             (if (empty? (:path e))
               (str pad lhs " = " (gexpr (:v e)) ";\n")
               (throw (ex-info "glsl: nested set! path not supported" {:path (:path e)}))))
      :if (if (and (= ret-mode :void) (or (= :void (:ty e)) (= :bool (:ty e)) (= :never (:ty e))))
            (let [b-noop? (or (= :gpu-noop (:op (:b e)))
                              (and (= :lit (:op (:b e))) (= :bool (:ty (:b e))) (false? (:v (:b e)))))]
              (if b-noop?
                (str pad "if (" (gexpr (:c e)) ") {\n"
                     (gstmt (:a e) (inc ind) :void)
                     pad "}\n")
                (str pad "if (" (gexpr (:c e)) ") {\n"
                     (gstmt (:a e) (inc ind) :void)
                     pad "} else {\n"
                     (gstmt (:b e) (inc ind) :void)
                     pad "}\n")))
            (if (= ret-mode :return)
              (str pad "if (" (gexpr (:c e)) ") {\n"
                   (gstmt (:a e) (inc ind) :return)
                   pad "} else {\n"
                   (gstmt (:b e) (inc ind) :return)
                   pad "}\n")
              (str pad (gexpr e) ";\n")))
      :gpu-noop ""
      :gpu-discard (str pad "discard;\n")
      :gpu-return (str pad "return;\n")
      :gpu-frag-color (str pad (if (= *target* :gles300) "frag_color" "gl_FragColor") " = " (gexpr (:v e)) ";\n")
      :gpu-gl-pos (str pad "gl_Position = " (gexpr (:v e)) ";\n")
      :gpu-out (str pad (:name e) " = " (gexpr (:v e)) ";\n")
      (cond
        (= ret-mode :return) (str pad "return " (gexpr e) ";\n")
        (and (= :lit (:op e)) (= :bool (:ty e))) ""
        (= :void (:ty e)) ""
        :else (str pad "_ = " (gexpr e) ";\n")))))

(defn- ast-nodes [e] (filter map? (tree-seq coll? seq e)))

(defn- reachable-dual-fns
  "Collects all ^:dual functions called transitively by shader body, in callee-first order."
  [all-fns root-body]
  (let [by-z (into {} (map (juxt :z identity) all-fns))
        direct-calls (fn [body] (distinct (keep #(when (= :call (:op %)) (:fn %)) (ast-nodes body))))]
    (loop [todo (vec (direct-calls root-body)) seen #{} order []]
      (if-let [z (first todo)]
        (if (seen z)
          (recur (subvec todo 1) seen order)
          (let [f (by-z z)
                _ (when-not f (throw (ex-info (str "glsl: unknown function " z) {:fn z})))
                _ (when-not (:dual f) (throw (ex-info (str "glsl: shader calls non-^:dual function " (:name f)) {:fn (:name f)})))
                sub (remove seen (direct-calls (:body f)))]
            (recur (into (subvec todo 1) sub) (conj seen z) (conj order f))))
        (vec (reverse order))))))

(defn emit-dual-fn [f]
  (str (gty (:ret f)) " " (gident (:name f)) "("
       (str/join ", " (for [[z t _] (:params f)] (str (gty t) " " (gident z))))
       ") {\n"
       (gstmt (:body f) 1 :return)
       "}\n"))

(defn emit-shader
  "Emits complete GLSL ES 1.00 or 3.00 source for a checked defshader."
  [prog sh]
  (let [all-fns (concat (:imported-fns prog) (:fns prog))
        by-z (into {} (map (juxt :z identity) all-fns))
        target (:target sh)
        gles3? (= target :gles300)
        stage (:stage sh)
        prec (name (:precision sh))
        prec-ov (:prec-overrides sh)
        duals (reachable-dual-fns all-fns (:body sh))
        has-ext-sampler? (or (:ext-oes sh) (some #(= :sampler-ext (nth % 2)) (:samplers sh)))]
    (binding [*target* target *fn-map* by-z]
      (str (if gles3? "#version 300 es\n" "#version 100\n")
           (when has-ext-sampler?
             (if gles3?
               "#extension GL_OES_EGL_image_external_essl3 : require\n"
               "#extension GL_OES_EGL_image_external : require\n"))
           "precision " prec " float;\n"
           ;; Inputs (attributes for vertex, varyings/in for fragment)
           (apply str
                  (for [[_ sz sty] (:in sh)]
                    (str (cond gles3? "in "
                               (= stage :vertex) "attribute "
                               :else "varying ")
                         (gty sty) " " sz ";\n")))
           ;; Outputs (varyings/out for vertex, frag_color out for gles300 fragment)
           (apply str
                  (for [[_ sz sty] (:out sh)]
                    (str (if gles3? "out " "varying ") (gty sty) " " sz ";\n")))
           (when (and gles3? (= stage :fragment))
             "out vec4 frag_color;\n")
           ;; Uniforms: individual uniforms in GLES 1.00, std140 UBO block in GLES 3.00 (when defuniform used)
           (if (and gles3? (:uniform-block sh))
             (let [ub (:uniform-block sh)]
               (str "layout(std140) uniform " (:z ub) " {\n"
                    (apply str
                           (for [[_ sz sty] (:uniforms sh)]
                             (str "    " (when-let [p (get prec-ov sz)] (str (name p) " ")) (gty sty) " " sz ";\n")))
                    "};\n"))
             (apply str
                    (for [[_ sz sty] (:uniforms sh)]
                      (str "uniform " (when-let [p (get prec-ov sz)] (str (name p) " ")) (gty sty) " " sz ";\n"))))
           ;; Samplers
           (apply str
                  (for [[_ sz sty] (:samplers sh)]
                    (str "uniform " (gty sty) " " sz ";\n")))
           (when (seq duals) "\n")
           (apply str (for [df duals] (str (emit-dual-fn df) "\n")))
           "void main() {\n"
           (gstmt (:body sh) 1 :void)
           "}\n"))))
