;; Stage 3: First-class Snabb <-> Malm FFI bridge emitter.
;; Emits bidirectional EDN <-> Malm struct/enum/union/array codecs with a
;; pre-interned keyword cache (zero per-call keyword hashing), `defnative`
;; trampolines + `registerAll()`, and typed Clojure `.clj` interface stubs.
(ns malm.snabb
  (:require [clojure.string :as str]
            [malm.check :as c]))

(defn- z-escape [s]
  (-> s
      (str/replace "\\" "\\\\")
      (str/replace "\"" "\\\"")))

(defn- kw-index! [kw-atom kw-name]
  (let [m @kw-atom]
    (if-let [idx (get m kw-name)]
      idx
      (let [idx (count m)]
        (swap! kw-atom assoc kw-name idx)
        idx))))

(defn- zty-in [prog t]
  (cond (c/opt? t) (str "?" (zty-in prog (second t)))
        (c/slice? t) (str "[]const " (zty-in prog (second t)))
        (= t :bool) "bool"
        (= t :void) "void"
        (= t :cstr) "[:0]const u8"
        (or (c/int-type? t) (c/float-type? t)) (name t)
        (contains? (:enum-map prog) t) (:z (get (:enum-map prog) t))
        (contains? (:union-map prog) t) (:z (get (:union-map prog) t))
        (contains? (:struct-map prog) t) (:z (get (:struct-map prog) t))
        (contains? (:array-map prog) t) (:z (get (:array-map prog) t))
        :else (name t)))

(defn- emit-decode-expr
  "Emits a Zig expression decoding snabb Value `v-expr` into Malm type `t`."
  [prog kw-atom t v-expr err-enum & [{:keys [clamp enum-err]}]]
  (cond
    (= t :bool)
    (str "(" v-expr " != .nil and " v-expr " != .false)")

    (c/float-type? t)
    (let [raw (str "(try sbReadFloat(" (name t) ", " v-expr "))")]
      (if clamp
        (let [[lo hi] clamp]
          (str "@max(@as(" (name t) ", " lo "), @min(@as(" (name t) ", " hi "), " raw "))"))
        raw))

    (c/int-type? t)
    (str "(try sbReadInt(" (name t) ", " v-expr "))")

    (contains? (:enum-map prog) t)
    (let [en (get (:enum-map prog) t)
          ez (:z en)
          err-v (or enum-err "ExpectedEnum")]
      (str "blk_en: { const _s = sbNameBytes(" v-expr "); "
           (apply str (for [v (:variants en)]
                        (str "if (std.mem.eql(u8, _s, \"" v "\")) break :blk_en " ez "." (get (:vz en) v) "; ")))
           "return " err-enum "." err-v "; }"))

    (contains? (:struct-map prog) t)
    (let [sd (get (:struct-map prog) t)
          sz (:z sd)]
      (str "blk_st: { var _st: " sz " = .{}; "
           (apply str
                  (for [[fnm fz fty] (:fields sd)]
                    (let [kidx (kw-index! kw-atom fnm)]
                      (str "{ const _fv = try sbMapGet(" v-expr ", " kidx ", \"" fnm "\"); "
                           "if (_fv != .nil) _st." fz " = " (emit-decode-expr prog kw-atom fty "_fv" err-enum) "; } "))))
           "break :blk_st _st; }"))

    (contains? (:array-map prog) t)
    (let [ar (get (:array-map prog) t)
          az (:z ar)
          et (:elem ar)]
      (str "blk_ar: { var _arr: " az " = std.mem.zeroes(" az "); "
           "const _n = @min(_arr.len, snabb.api.coll.count(" v-expr ")); "
           "var _i: usize = 0; while (_i < _n) : (_i += 1) { "
           "const _el = snabb.api.coll.nth(" v-expr ", _i) catch return " err-enum ".ApiError; "
           "_arr[_i] = " (emit-decode-expr prog kw-atom et "_el" err-enum) "; } "
           "break :blk_ar _arr; }"))

    :else (str "return " err-enum ".ApiError")))

(defn- emit-encode-expr
  "Emits a Zig expression encoding Malm value `v-expr` of type `t` into snabb Value."
  [prog kw-atom t v-expr err-enum]
  (cond
    (= t :bool)
    (str "snabb.api.value.Value.makeBool(" v-expr ")")

    (c/int-type? t)
    (str "snabb.api.value.Value.makeInt(@intCast(" v-expr "))")

    (c/float-type? t)
    (str "(snabb.api.value.makeDouble(@as(f64, @floatCast(" v-expr "))) catch return " err-enum ".ApiError)")

    (contains? (:enum-map prog) t)
    (let [en (get (:enum-map prog) t)]
      (str "blk_ee: { switch (" v-expr ") { "
           (apply str (for [v (:variants en)
                            :let [kidx (kw-index! kw-atom v)]]
                        (str "." (get (:vz en) v) " => break :blk_ee try sbKw(" kidx ", \"" v "\"), ")))
           "} }"))

    (contains? (:struct-map prog) t)
    (let [sd (get (:struct-map prog) t)]
      (str "blk_es: { var _mb = snabb.api.collections.MapBuilder.init(); "
           (apply str
                  (for [[fnm fz fty] (:fields sd)
                        :let [kidx (kw-index! kw-atom fnm)]]
                    (str "_mb.put(try sbKw(" kidx ", \"" fnm "\"), "
                         (emit-encode-expr prog kw-atom fty (str "(" v-expr ")." fz) err-enum)
                         ") catch return " err-enum ".ApiError; ")))
           "break :blk_es _mb.finish() catch return " err-enum ".ApiError; }"))

    (contains? (:array-map prog) t)
    (let [ar (get (:array-map prog) t)
          et (:elem ar)]
      (str "blk_ea: { var _vs: [" (:len ar) "]snabb.api.value.Value = undefined; "
           "for (0.." (:len ar) ") |_i| { _vs[_i] = "
           (emit-encode-expr prog kw-atom et (str "(" v-expr ")[_i]") err-enum) "; } "
           "break :blk_ea snabb.api.coll.vectorFrom(&_vs) catch return " err-enum ".ApiError; }"))

    :else "snabb.api.value.Value.nil"))

(defn- emit-struct-codec [prog kw-atom {:keys [ty decode-z encode-z defaults missing clamps aliases custom enum-errors err-enum]}]
  (let [sd (get (:struct-map prog) ty)
        sz (:z sd)
        ee (or err-enum "CodecError")
        ;; Track custom keys whose sub-fields are handled by a custom parser (e.g. :tint -> tint-r/g/b)
        custom-prefixes (set (map #(str (name %) "-") (keys custom)))
        skip-field? (fn [fnm] (some #(and (str/starts-with? fnm %) (not= fnm (str % "a"))) custom-prefixes))]
    (str "pub fn " decode-z "(m: snabb.api.value.Value) " ee "!" sz " {\n"
         "    var out: " sz " = .{};\n"
         (when (= missing :nan)
           (apply str (for [[_ fz fty] (:fields sd) :when (c/float-type? fty)]
                        (str "    out." fz " = std.math.nan(" (name fty) ");\n"))))
         (apply str
                (for [[fnm fz fty] (:fields sd)
                      :when (contains? defaults fnm)
                      :let [dv (get defaults fnm)]]
                  (str "    out." fz " = "
                       (cond (boolean? dv) (if dv "true" "false")
                             (keyword? dv) (str "." (get-in prog [:enum-map fty :vz (name dv)] (name dv)))
                             :else (str dv))
                       ";\n")))
         (apply str
                (for [[fnm fz fty] (:fields sd)
                      :when (not (skip-field? fnm))
                      :let [edn-key (or (get aliases fnm) fnm)
                            kidx (kw-index! kw-atom edn-key)
                            clamp (get clamps fnm)
                            e-err (get enum-errors fnm)]]
                  (str "    {\n"
                       "        const _v = try sbMapGet(m, " kidx ", \"" edn-key "\");\n"
                       "        if (_v != .nil) {\n"
                       "            out." fz " = " (emit-decode-expr prog kw-atom fty "_v" ee {:clamp clamp :enum-err e-err}) ";\n"
                       "        }\n"
                       "    }\n")))
         ;; Custom compound field decoders (e.g. :tint -> ui.color_parse_hex -> tint_r/g/b)
         (apply str
                (for [[ckey custom-fn] custom
                      :let [kname (name ckey)
                            kidx (kw-index! kw-atom kname)
                            cfn-z (:zig-fn custom-fn)]]
                  (str "    {\n"
                       "        const _cv = try sbMapGet(m, " kidx ", \"" kname "\");\n"
                       "        if (_cv.is(.string)) {\n"
                       "            const _tc = " cfn-z "(snabb.api.str.bytesOf(_cv), 1.0);\n"
                       "            out." (str/replace kname "-" "_") "_r = _tc.r;\n"
                       "            out." (str/replace kname "-" "_") "_g = _tc.g;\n"
                       "            out." (str/replace kname "-" "_") "_b = _tc.b;\n"
                       "        }\n"
                       "    }\n")))
         "    return out;\n"
         "}\n"
         "pub fn " encode-z "(v: " sz ") " ee "!snabb.api.value.Value {\n"
         "    return " (emit-encode-expr prog kw-atom ty "v" ee) ";\n"
         "}\n")))

(defn emit-bridge-zig
  "Emits the pre-interned keyword cache, runtime helpers, defcodec decoders/encoders,
  and defnative trampolines + registerAll() into a Zig module."
  [prog]
  (let [codecs (:codecs prog)
        natives (:natives prog)]
    (when (or (seq codecs) (seq natives))
      (let [kw-atom (atom {})
            err-enum (or (some :err-enum codecs) "CodecError")
            codec-zig (apply str (map #(emit-struct-codec prog kw-atom %) codecs))
            native-zig
            (apply str
                   (for [{:keys [z ns-name fn-name target-z params ret]} natives]
                     (str "fn " z "(args: []snabb.api.value.Value) snabb.api.err.Error!snabb.api.value.Value {\n"
                          "    if (args.len != " (count params) ") return snabb.api.err.throwf(.IllegalArgumentException, \"" ns-name "/" fn-name ": expected " (count params) " args\", .{});\n"
                          (apply str
                                 (map-indexed
                                  (fn [i t]
                                    (str "    const a" i ": " (zty-in prog t) " = "
                                         (cond (= t :bool) (str "(args[" i "] != .nil and args[" i "] != .false)")
                                               (c/int-type? t) (str "sbNativeInt(" (name t) ", args[" i "]) catch return snabb.api.err.throwf(.IllegalArgumentException, \"expected int\", .{})")
                                               (c/float-type? t) (str "sbNativeFloat(" (name t) ", args[" i "]) catch return snabb.api.err.throwf(.IllegalArgumentException, \"expected float\", .{})")
                                               :else (str "return snabb.api.err.throwf(.IllegalArgumentException, \"unsupported native arg\", .{})"))
                                         ";\n"))
                                  params))
                          "    const _res = " target-z "(" (str/join ", " (map #(str "a" %) (range (count params)))) ");\n"
                          (cond (= ret :void) "    return snabb.api.value.Value.nil;\n"
                                (= ret :bool) "    return snabb.api.value.Value.makeBool(_res);\n"
                                (c/int-type? ret) "    return snabb.api.value.Value.makeInt(@intCast(_res));\n"
                                (c/float-type? ret) "    return snabb.api.value.makeDouble(@as(f64, @floatCast(_res)));\n"
                                :else "    return snabb.api.value.Value.nil;\n")
                          "}\n")))
            reg-zig (when (seq natives)
                      (let [by-ns (group-by :ns-name natives)]
                        (str "pub fn registerAll() !void {\n"
                             (apply str
                                    (for [[ns-nm ns-list] by-ns]
                                      (str "    {\n"
                                           "        const _ns = try snabb.api.ns.findOrCreateNs(try snabb.api.ns.intern(null, \"" ns-nm "\"));\n"
                                           (apply str
                                                  (for [{:keys [z fn-name]} ns-list]
                                                    (str "        _ = try snabb.api.ns.defNative(_ns, \"" fn-name "\", try snabb.api.builtins.makeNative(\"" ns-nm "/" fn-name "\", " z "));\n")))
                                           "    }\n")))
                             "}\n")))
            kws (sort-by second @kw-atom)
            kw-count (max 1 (count kws))]
        (str "\n// ---- malm.snabb: pre-interned keyword cache & declarative EDN codecs ----\n"
             "var _sb_kw_cache: [" kw-count "]snabb.api.value.Value = @splat(.nil);\n"
             "pub fn initKeywordCache() !void {\n"
             (apply str (for [[kn idx] kws]
                          (str "    _sb_kw_cache[" idx "] = try snabb.api.ns.kw(\"" (z-escape kn) "\");\n")))
             "}\n"
             "inline fn sbKw(comptime idx: usize, comptime name: []const u8) " err-enum "!snabb.api.value.Value {\n"
             "    if (_sb_kw_cache[idx] == .nil) {\n"
             "        _sb_kw_cache[idx] = snabb.api.ns.kw(name) catch return " err-enum ".ApiError;\n"
             "    }\n"
             "    return _sb_kw_cache[idx];\n"
             "}\n"
             "inline fn sbMapGet(m: snabb.api.value.Value, comptime idx: usize, comptime name: []const u8) " err-enum "!snabb.api.value.Value {\n"
             "    if (m == .nil or !snabb.api.coll.isMap(m)) return snabb.api.value.Value.nil;\n"
             "    const kw = try sbKw(idx, name);\n"
             "    return snabb.api.coll.mapGet(m, kw, .nil) catch return " err-enum ".ApiError;\n"
             "}\n"
             "inline fn sbNameBytes(v: snabb.api.value.Value) []const u8 {\n"
             "    if (v.is(.string)) return snabb.api.str.bytesOf(v);\n"
             "    if (v.is(.keyword)) return snabb.api.str.bytesOf(v.as(snabb.api.value.Keyword).sym.name);\n"
             "    return \"\";\n"
             "}\n"
             "inline fn sbReadFloat(comptime F: type, v: snabb.api.value.Value) " err-enum "!F {\n"
             "    if (v.isFix()) return @as(F, @floatFromInt(v.fix()));\n"
             "    if (v.is(.double)) return @as(F, @floatCast(v.as(snabb.api.value.Double).v));\n"
             "    return " err-enum ".ExpectedNumber;\n"
             "}\n"
             "inline fn sbReadInt(comptime I: type, v: snabb.api.value.Value) " err-enum "!I {\n"
             "    if (!v.isFix()) return " err-enum ".ExpectedNumber;\n"
             "    const raw = v.fix();\n"
             "    if (raw < std.math.minInt(I) or raw > std.math.maxInt(I)) return " err-enum ".ExpectedNumber;\n"
             "    return @intCast(raw);\n"
             "}\n"
             (when (seq natives)
               (str "inline fn sbNativeInt(comptime I: type, v: snabb.api.value.Value) !I {\n"
                    "    if (!v.isFix()) return error.ExpectedInt;\n"
                    "    return @intCast(v.fix());\n"
                    "}\n"
                    "inline fn sbNativeFloat(comptime F: type, v: snabb.api.value.Value) !F {\n"
                    "    if (v.isFix()) return @as(F, @floatFromInt(v.fix()));\n"
                    "    if (v.is(.double)) return @as(F, @floatCast(v.as(snabb.api.value.Double).v));\n"
                    "    return error.ExpectedFloat;\n"
                    "}\n"))
             codec-zig
             native-zig
             reg-zig)))))

(defn emit-clj-stub
  "Emits a typed Clojure interface stub (.clj) for all defnative declarations in prog."
  [prog]
  (let [natives (:natives prog)
        by-ns (group-by :ns-name natives)]
    (str/join "\n"
              (for [[ns-nm ns-list] by-ns]
                (str ";; Auto-generated by malm emit-bridge — do not edit.\n"
                     "(ns " ns-nm "\n"
                     "  \"Verified Malm native bindings.\")\n\n"
                     (apply str
                            (for [{:keys [fn-name target-name params ret schema-hash]} ns-list]
                              (str ";; Native: " target-name " (schema 0x" schema-hash ")\n"
                                   ";; Params: [" (str/join " " (map c/tname params)) "]\n"
                                   ";; Return: " (c/tname ret) "\n"
                                   "(declare " fn-name ")\n\n"))))))))
