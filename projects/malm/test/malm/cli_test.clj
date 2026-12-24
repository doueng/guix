;; The malm command's argument handling: anything but the usage line's
;; shapes gets the usage message and exit 2, never a host exception (T500:
;; 'malm build f.malm --mode' threw). And the agent-facing output (T519):
;; --edn results, every broken defn in one check, expand, map.
(ns malm.cli-test
  (:require [clojure.edn :as edn]
            [clojure.java.shell :as sh]
            [clojure.string :as str]
            [malm.core :as m]
            [malm.main :as main]
            [malm.scratch]))

(def bad-args
  [[] ["run"] ["frob" "f.malm"] ["build" "f.malm" "--mode"] ["build" "f.malm" "-o"]
   ["build" "f.malm" "--opt" "x"] ["build" "f.malm" "-o" "a" "-o" "b"] ["run" "f.malm" "extra"]
   ["build" "f.malm" "--mode" "turbo"] ["emit-module" "f.malm" "-o"]
   ["emit-module" "f.malm" "extra"] ["emit-module" "f.malm" "-x" "out"]
   ["run" "f.malm" "--edn" "--edn"] ["check" "f.malm" "--with-verify"] ["map" "f.malm" "extra"]
   ["expand"] ["emit-module" "f.malm" "--rt"] ["emit-module" "f.malm" "--rt" "a" "--rt" "b"]
   ["emit-module" "f.malm" "--shared-rt"] ["emit-module" "f.malm" "--rt" "a" "--shared-rt" "b"]
   ["verify" "f.malm" "--rlimit"] ["verify" "f.malm" "--rlimit" "0"] ["verify" "f.malm" "--rlimit" "-5"]
   ["verify" "f.malm" "--rlimit" "abc"] ["check" "f.malm" "--fail-on-unknown"]
   ["verify" "f.malm" "--manifest-out"] ["verify" "f.malm" "--expect-manifest"]
   ["emit-rt" "x"] ["run" "f.malm" "--fmt"] ["run" "f.malm" "-I"]])

(defn tmp [name src]
  (let [f (str (System/getProperty "java.io.tmpdir") "/" name)] (spit f src) f))

(defn run-main
  "[exit-code stdout] of malm args, or [:threw message]."
  [& args]
  (try (let [o (java.io.StringWriter.)
             e (java.io.StringWriter.)
             c (binding [*out* o *err* e] (apply main/-main args))]
         [c (str o) (str e)])
       (catch Exception x [:threw (str x)])))

(def fails (atom []))

(defn check! [label ok? detail]
  (when-not ok? (swap! fails conj (str "  " label ": " (pr-str detail)))))

(def broken
  ;; two broken defns, a good one between, and a macro error
  "(defmacro twice [x] `(+ ~x ~x))
(defn ^i32 f [] (+ 1i32 true))
(defn ^i32 g [] 3i32)
(defn ^i32 h [] (twice false))
(defn ^i32 main [] (nope 1))")

(def program
  "(defmacro inc! [p] `(set! ~p (+ ~p 1i32)))
(defstruct P [^i32 a ^i32 b] {:invariant [(< a b)]})
(defarray A 2 P)
(defn ^i32 sum-a [^(& A) ps] (let-mut [s 0i32] (for-range [i 0u32 2u32] (let [p (aget-ref ps i)] (set! s (+ s (. p :a))))) s))
(defn ^void bump [^(&mut P) p] (set! (. p :b) (+ (. p :b) 1i32)))
(defn ^:alloc ^i32 main [] (let-mut [x 1i32 p (P 1i32 2i32)] (inc! x) (bump p) (cond (> x 1i32) (+ x (sum-a (array A p p))) :else 0i32)))")

(defn test-agent-output []
  (let [bf (tmp "malm-cli-broken.malm" broken)
        pf (tmp "malm-cli-program.malm" program)
        [c out err] (run-main "check" bf)
        [ce oute] (run-main "check" bf "--edn")
        es (:errors (edn/read-string oute))]
    ;; every broken defn, in source order, text and data alike
    (check! "check reports each broken defn" (and (= 1 c) (= 3 (count (str/split-lines err))) (= "" out)) [c out err])
    (check! "check --edn: one map, the same errors as data"
            (and (= 1 ce) (= ["f" "h" "main"] (map :fn es)) (= [:E203 :E203 :E301] (map :code es))
                 (= [2 4 5] (map :line es)) (= "twice" (:macro (:from (second es))))
                 (every? #(= bf (:file %)) es))
            oute)
    (let [[c o] (run-main "run" pf "--edn")]
      (check! "run --edn" (and (= 0 c) (= {:file pf :value "4"} (edn/read-string o))) [c o]))
    (let [[c o] (run-main "check" pf "--edn")]
      (check! "check --edn ok" (and (= 0 c) (= {:file pf :ok true} (edn/read-string o))) [c o]))
    ;; expand prints core forms that check and run as the source does
    (let [[c o] (run-main "expand" pf)
          [ce oe] (run-main "expand" pf "--edn")]
      (check! "expand: no macros or sugar left, same value"
              (and (= 0 c) (not (re-find #"defmacro|inc!|\(cond " o))
                   (= {:value 4} (m/interpret o))
                   (= (str/split-lines o) (:forms (edn/read-string oe))))
              [c o]))
    ;; map: the ledger
    (let [[c o] (run-main "map" pf)
          l (edn/read-string o)
          fns (into {} (map (juxt :name identity) (:fns l)))]
      (check! "map: types, signatures, effects, calls"
              (and (= 0 c)
                   (= [{:name "P" :fields [["a" "i32"] ["b" "i32"]] :invariant 1}] (:structs l))
                   (= [{:name "A" :len 2 :elem "P"}] (:arrays l))
                   (= [["ps" "A" :ref]] (:params (fns "sum-a")))
                   (= #{:mut-params} (:effects (fns "bump")))
                   (= #{:alloc} (:effects (fns "main")))
                   (= ["bump" "sum-a"] (:calls (fns "main")))
                   (not (contains? (fns "main") :verify))
                   (= o (second (run-main "map" pf))))
              o))
    ;; -I adds a root for (ns ... (:require ...)), after the file's own
    (let [d (str (System/getProperty "java.io.tmpdir") "/malm-cli-ns")
          _ (.mkdirs (java.io.File. (str d "/app")))
          _ (.mkdirs (java.io.File. (str d "/lib/util")))
          _ (spit (str d "/lib/util/extra.malm") "(ns util.extra)\n(defn ^i32 twice [^i32 v] (* 2i32 v))\n")
          f (str d "/app/main.malm")
          _ (spit f "(ns app.main (:require [util.extra :as ex]))\n(defn ^i32 main [] (ex/twice 21i32))\n")
          [c1 _ e1] (run-main "run" f)
          [c2 o2] (run-main "run" f "-I" (str d "/lib"))
          [c3 o3] (run-main "map" f "-I" (str d "/lib"))]
      (check! "-I: a :require found under an extra root"
              (and (= 1 c1) (str/includes? e1 "E301: cannot find module util.extra")
                   (= [0 "42\n"] [c2 o2])
                   (= 0 c3) (= [{:alias "ex" :path "../lib/util/extra.malm"}] (:uses (edn/read-string o3))))
              [c1 e1 c2 o2 o3]))
    ;; two modules that require one third agree on its types (the review's
    ;; case: clip takes a lim/Box, router builds an l/Box and passes it), in
    ;; run, verify and build; and an error inside a module points into it
    (let [d (str (System/getProperty "java.io.tmpdir") "/malm-cli-shared")
          put! (fn [f s] (.mkdirs (.getParentFile (java.io.File. (str d "/" f)))) (spit (str d "/" f) s) (str d "/" f))
          _ (put! "src/limits.malm" "(ns seg.limits)\n(defstruct Box [^i32 x ^i32 w])\n(defn ^i32 right [^Box b] (+ (. b :x) (. b :w)))\n")
          _ (put! "src/render/clip.malm" "(ns seg.render.clip (:require [seg.limits :as lim]))\n(defn ^i32 wid [^lim/Box b] (- (lim/right b) (. b :x)))\n(defn ^lim/Box mk [^i32 w] (lim/Box 1i32 w))\n(defn ^i32 v [^i32 x] x)\n")
          _ (put! "src/render/ui_motion.malm" "(ns seg.render.ui-motion)\n(defn ^i32 speed [] 3i32)\n")
          f (put! "src/input/router.malm" "(ns seg.input.router (:require [seg.render.clip :as clip] [seg.limits :as l] [seg.render.ui-motion :as um]))\n(defn ^i32 main [] (let [b (l/Box 2i32 7i32) c (clip/mk 4i32)] (+ (clip/wid b) (clip/v (l/right c)) (um/speed))))\n")
          _ (put! "src/bad.malm" "(ns seg.bad)\n(defn ^i32 f [] 1i32)\n(defenum E)\n")
          fb (put! "src/input/usebad.malm" "(ns seg.input.usebad (:require [seg.bad :as b]))\n(defn ^i32 main [] (b/f))\n")
          bin (str d "/router")
          _ (.delete (java.io.File. bin))
          zig? (main/zig-fmt "")
          r1 (run-main "run" f)
          r2 (run-main "verify" f)
          r3 (when zig? (run-main "build" f "-o" bin))
          r4 (when zig? (:out (sh/sh bin)))
          [c5 _ e5] (run-main "check" fb)
          ;; a bare file name, run from the file's own directory
          r6 (sh/sh (.getAbsolutePath (java.io.File. "bin/malm")) "run" "router.malm" :dir (str d "/src/input"))]
      (check! "shared module: run, verify and build agree on one type"
              (and (= [0 "15\n"] (take 2 r1))
                   (= 0 (first r2)) (str/includes? (second r2) "PROVED  main")
                   (or (not zig?) (and (= 0 (first r3)) (= "15\n" r4)))
                   (= [0 "15\n"] [(:exit r6) (:out r6)]))
              [r1 r2 r3 r4 r6])
      (check! "an error inside a required module points into it"
              (and (= 1 c5) (re-find #"(^|/)bad\.malm:3:1: error E207" e5))
              e5))
    ;; --fmt only lays out: the same Zig once whitespace is dropped
    (let [[c plain] (run-main "emit" pf)
          [cf fmt err] (run-main "emit" pf "--fmt")
          squash #(str/replace % #"\s+" "")]
      (check! "emit --fmt: one statement per line, the same code"
              (if (main/zig-fmt "")
                (and (= 0 c cf) (= (squash plain) (squash fmt))
                     (> (count (str/split-lines fmt)) (count (str/split-lines plain)))
                     (every? #(< (count %) 200) (str/split-lines fmt)))
                (and (= 1 cf) (str/includes? err "E400")))
              [cf err]))
    (let [[c o] (run-main "map" pf "--with-verify")
          st (into {} (map (juxt :name :verify) (:fns (edn/read-string o))))]
      (check! "map --with-verify adds each defn's Z3 status"
              (and (= 0 c) (= #{"sum-a" "bump" "main"} (set (keys st))) (every? keyword? (vals st)))
              o))))

(defn -main []
  (reset! fails [])
  (let [f (tmp "malm-cli-test.malm" "(defn ^i32 main [] 1i32)")
        bad (for [args bad-args
                  :let [args (mapv #(if (= % "f.malm") f %) args)
                        [code out] (apply run-main args)]
                  :when (not (and (= 2 code) (str/starts-with? out "usage:")))]
              (str "  malm " (str/join " " args) " gave " code " " (pr-str out)))]
    (swap! fails into bad)
    (test-agent-output)
    (if (seq @fails)
      (do (println "FAIL cli:") (run! println @fails) false)
      (do (println (str "ok   cli: " (count bad-args) " bad argument lists, --edn, multi-error check, expand, map")) true))))
