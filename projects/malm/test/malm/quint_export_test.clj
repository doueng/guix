;; Plan P2.2: malm.quint exports modern Malm (let-mut, set! on variables,
;; fields and elements, &mut calls, writes under if, if-some, match,
;; for-range and loop, enums, unions, optionals, :require). Promise: the
;; exported Quint function computes what the interpreter computes. Oracle:
;; the interpreter (a separate implementation), on programs that do not trap
;; (Quint has no traps). Inputs: verify-diff-test's write programs (writes
;; to x, a struct and an array under ifs, loops and &mut calls) and fixed
;; programs for the types the generator does not draw. Several programs go
;; to one Quint REPL as modules of one file, one quint start per trial.
(ns malm.quint-export-test
  (:require [clojure.java.shell :as sh]
            [clojure.string :as str]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [malm.core :as m]
            [malm.interp :as interp]
            [malm.props :as props]
            [malm.quint :as q]
            [malm.verify-diff-test :as vd]))

(def fixed
  "Programs whose main reads every new export: an enum, a union with and
  without payloads, optionals (or-else, if-some with a write), a match with
  writes, a &mut call under an if, for-range and a loop that writes outer
  variables, full 32/64-bit bitops, error unions + try!, bounded slices,
  and block/break."
  ["(defenum Dir [:up :down])
(defunion Shape [:dot i32] [:line i32] [:none])
(defstruct P [^i32 x ^i32 y])
(defn ^void bump [^(&mut P) p ^i32 d] (set! (. p :x) (+ (. p :x) d)))
(defn ^i32 f [^i32 n ^Dir dr ^(? i32) o ^Shape s]
  (let-mut [acc 0i32 p (P 1i32 2i32)]
    (for-range [i 0i32 n] {:max 8} (set! acc (+ acc i)))
    (if (= dr :up) (do (set! acc (+ acc 1i32)) (bump p 0i32)) (bump p 3i32))
    (if-some [v o] (set! acc (+ acc v)) (set! acc (- acc 1i32)))
    (match s [:dot r] (do (set! acc (+ acc r)) 0i32) [:line w] (do (bump p w) 0i32) :none (do (set! acc 0i32) 0i32))
    (loop [^i32 k 0i32] {:max 5} (if (< k 3i32) (do (set! acc (+ acc k)) (recur (+ k 1i32))) acc))
    (+ acc (. p :x) (or-else o 0i32))))
(defn ^i32 main [] (+ (f 3i32 :down (some 4i32) [:dot 5i32]) (* 100i32 (f 0i32 :up nil [:line 2i32])) (* 10000i32 (f 2i32 :up nil :none))))"
   ;; Stage 0: full 32/64-bit bitops (no 16-bit clamp), error unions + try!, bounded slices, block + break
   "(deferror E [:Bad :Empty])
(defarray Buf 5 i32)
(defn ^(! i32 E) check-pos [^i32 x] (if (< x 0i32) (err :Bad) (ok (+ x 10i32))))
(defn ^(! i32 E) sum-slice [^(slice i32) s]
  (let-mut [acc 0i32]
    (for-range [i 0usize (len s)] {:max 8}
      (let [v (try! (check-pos (aget s i)))]
        (set! acc (+ acc v))))
    (ok acc)))
(defn ^i32 find-first [^Buf b ^i32 target]
  (block :found
    (for-range [i 0usize 5usize] {:max 8}
      (if (= (aget b i) target) (break :found (as i32 i)) 0i32))
    -1i32))
(defn ^i32 bit64-test []
  (let [hi (shl 1u64 40u64)
        mask (bit-or hi (shl 1u64 25u64))
        cleared (bit-and mask (bit-xor 18446744073709551615u64 hi))
        back (shr cleared 25u64)]
    (as i32 back)))
(defn ^i32 sum-range [^Buf b ^usize lo ^usize hi ^i32 fallback]
  (match (sum-slice (subslice b lo hi)) [:ok v] v [:err _] fallback))
(defn ^i32 main []
  (let [b (array Buf 1i32 2i32 3i32 4i32 5i32)
        s1 (sum-range b 1usize 4usize -99i32)
        b2 (array Buf 1i32 -2i32 3i32 4i32 5i32)
        s2 (sum-range b2 0usize 3usize -7i32)
        idx (find-first b 4i32)
        b64 (bit64-test)]
    (+ s1 (* 1000i32 s2) (* 100i32 idx) (* 10i32 b64))))"])

(def req-dir
  "A program that requires two modules, one of which requires the other."
  (let [d (str (System/getProperty "java.io.tmpdir") "/malm-quint-req")
        put! (fn [f s] (.mkdirs (.getParentFile (java.io.File. (str d "/" f)))) (spit (str d "/" f) s))]
    (put! "limits.malm" "(ns seg.limits)\n(defenum Side [:l :r])\n(defstruct Box [^i32 x ^i32 w])\n(defn ^i32 right [^Box b] (+ (. b :x) (. b :w)))\n")
    (put! "render/clip.malm" "(ns seg.render.clip (:require [seg.limits :as lim]))\n(defn ^i32 wid [^lim/Box b ^lim/Side s] (if (= s :l) (. b :x) (- (lim/right b) (. b :x))))\n")
    (str d "/input")))

(defn chk
  "A program: source text, or [text dir] for one that requires modules."
  [p]
  (if (string? p) (m/checked p) (m/checked (first p) (second p))))

(def fixed-req
  ["(ns seg.input.router (:require [seg.render.clip :as clip] [seg.limits :as l]))
(defn ^i32 main [] (let-mut [b (l/Box 2i32 7i32)] (set! (. b :w) (+ (. b :w) 1i32)) (+ (clip/wid b :r) (* 100i32 (clip/wid b :l)) (l/right b))))" req-dir])

(defn interp-value [src] (try (interp/run (chk src)) (catch Exception x {:error (ex-message x)})))

(defn quint-values
  "main's value in Quint for each program, from one quint REPL: a list of
  numbers, or {:error text}."
  [srcs]
  (let [dir (str (System/getProperty "java.io.tmpdir") "/malm-quint-diff")
        _ (.mkdirs (java.io.File. dir))
        mods (map-indexed (fn [i s] (q/emit-quint-fns (chk s) (str "P" i))) srcs)
        mains (map-indexed (fn [i s] (str "P" i "::" (:z (first (filter #(= "main" (:name %)) (:fns (chk s))))))) srcs)
        file (str dir "/all.qnt")
        _ (spit file (str (str/join "\n" mods)
                          "module All {\n" (apply str (map-indexed (fn [i _] (str "  import P" i " as P" i "\n")) srcs)) "}\n"))
        r (sh/sh "quint" "-r" (str file "::All") :in (str "[" (str/join ", " mains) "]\n") :dir dir)
        line (some #(when (str/starts-with? % ">>> [") %) (str/split-lines (:out r)))]
    (if line
      (mapv parse-long (re-seq #"-?\d+" line))
      {:error (str (:out r) (:err r))})))

(def gen-programs
  "1 to 8 write programs whose go(k) becomes main, plus the fixed ones."
  (gen/let [n (gen/frequency [[1 (gen/return 1)] [3 (gen/choose 2 8)]])
            ps (gen/vector vd/gen-mut-program n)]
    (vec (for [p ps
               :let [k (vd/pinned p)]]
           ;; Quint folds a loop up to its claim; the generator's run at most 6 times
           (str (str/replace p "(loop [^i32 i 0i32] (if" "(loop [^i32 i 0i32] {:max 8} (if")
                "\n(defn ^i32 main [] (go " k "i32))")))))

(defn reach! [p]
  (let [src (if (string? p) p (first p))]
    (props/reached! :set-under-if (re-find #"\(if [^\n]*\(set! " src))
    (props/reached! :loop-write (re-find #"\(loop [^\n]*\(set! " src))
    (props/reached! :mut-call (str/includes? src "(bump q"))
    (props/reached! :element-write (str/includes? src "(set! (aget q"))
    (props/reached! :field-write (str/includes? src "(set! (. p"))))

(def agrees
  (prop/for-all [ps gen-programs]
    (let [srcs (concat fixed [fixed-req] (filter #(contains? (interp-value %) :value) ps))
          _ (run! reach! srcs)
          want (mapv #(:value (interp-value %)) srcs)
          got (quint-values srcs)]
      (or (= want got)
          (binding [*out* *err*] (prn :mismatch want (if (map? got) (update got :error #(subs % 0 (min 600 (count %)))) got)) false)))))

(defn explain [ps]
  (let [srcs (concat fixed [fixed-req] (filter #(contains? (interp-value %) :value) ps))]
    {:interp (mapv #(:value (interp-value %)) srcs) :quint (quint-values srcs)}))

(defn -main []
  (props/check "Quint export computes the interpreter's value (writes, &mut, loops, enums, unions, optionals)" 4 agrees
               :reach [:set-under-if :loop-write :mut-call :element-write :field-write]
               :explain explain :max-size 30))
