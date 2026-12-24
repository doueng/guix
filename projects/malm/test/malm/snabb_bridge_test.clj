;; Stage 3 gate: declarative malm.snabb defcodec + defnative bridge,
;; pre-interned keyword cache, bidirectional EDN decode/encode codegen,
;; registerAll() emission, and typed .clj stub generation.
(ns malm.snabb-bridge-test
  (:require [clojure.string :as str]
            [malm.core :as m]
            [malm.emit :as e]
            [malm.snabb :as sb]))

(def bridge-src
  "(zig-import \"snabb\" :as snabb)
(defenum Mode u8 [:lrm :lmr])
(deferror CodecError [:InvalidMode :ExpectedNumber :ExpectedEnum :ApiError])
(defstruct Cfg [^bool tap ^Mode tap-map ^f32 sharp ^i32 count]
  {:defaults {:tap true :tap-map :lrm :sharp 0.5f32 :count 1i32}})

(defcodec Cfg
  {:decode decodeCfg
   :encode encodeCfg
   :defaults {:tap true :tap-map :lrm}
   :clamps {:sharp [0.0f32 1.0f32]}
   :enum-errors {:tap-map :InvalidMode}})

(defn ^i32 add-one [^i32 x] (+% x 1i32))
(defnative segel.native/add-one add-one)
")

(defn test-bridge-codegen []
  (let [chk (m/checked-module bridge-src)
        zig (e/emit-module chk "bridge.malm")
        stub (sb/emit-clj-stub chk)
        ok? (and (str/includes? zig "var _sb_kw_cache:")
                 (str/includes? zig "pub fn initKeywordCache() !void")
                 (str/includes? zig "pub fn decodeCfg(m: snabb.api.value.Value) CodecError!Cfg")
                 (str/includes? zig "pub fn encodeCfg(v: Cfg) CodecError!snabb.api.value.Value")
                 (str/includes? zig "@max(@as(f32, 0.0), @min(@as(f32, 1.0),")
                 (str/includes? zig "return CodecError.InvalidMode;")
                 (str/includes? zig "pub fn registerAll() !void")
                 (str/includes? zig "segel.native/add-one")
                 (str/includes? stub "(ns segel.native")
                 (str/includes? stub "(declare add-one)"))]
    (if ok?
      (do (println "ok   snabb bridge: defcodec (decode+encode+clamp+kw-cache), defnative registerAll(), .clj stub") true)
      (do (println "FAIL snabb bridge:" {:zig-len (count zig) :stub stub}) false))))

(defn -main []
  (test-bridge-codegen))
