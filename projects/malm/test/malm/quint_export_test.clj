;; Plan P2.2: malm.quint exports modern Malm (let-mut, set! on variables,
;; fields and elements, &mut calls, writes under if, if-some, match,
;; for-range and loop, enums, unions, optionals, array literals, bitwise/shift
;; ops at full bit width, truncating quot/rem with negative divisors, inner
;; let-mut under branches, and :require).
;; Promise: the exported Quint function computes what the interpreter computes.
;; Oracle: malm.interp, on programs that do not trap (Quint has no traps).
;; Fixed programs run once outside prop/for-all; reach claims track generated
;; programs only.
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

(defn make-temp-dir [prefix]
  (let [d (java.io.File. (System/getProperty "java.io.tmpdir")
                         (str prefix "-" (System/nanoTime) "-" (java.util.UUID/randomUUID)))]
    (.mkdirs d)
    (.getAbsolutePath d)))

(def fixed
  "Programs whose main reads every export feature: an enum, a union with and
  without payloads, optionals (or-else, if-some with a write), a match with
  writes, a &mut call under an if, for-range, array literals, inner let-mut,
  a loop that writes outer variables, full 32/64-bit bitops, error unions +
  try!, bounded slices, and block/break."
  ["(defenum Dir [:up :down])
(defunion Shape [:dot i32] [:line i32] [:none])
(defstruct P [^i32 x ^i32 y])
(defarray A3 3 i32)
(defn ^void bump [^(&mut P) p ^i32 d] (set! (. p :x) (+ (. p :x) d)))
(defn ^i32 f [^i32 n ^Dir dr ^(? i32) o ^Shape s]
  (let-mut [acc 0i32 p (P 1i32 2i32) arr (array A3 10i32 20i32 30i32)]
    (for-range [i 0i32 n] {:max 8} (set! acc (+ acc i)))
    (if (= dr :up)
      (let-mut [tmp 1i32] (set! tmp (+ tmp (aget arr 0u32))) (set! acc (+ acc tmp)) (bump p 0i32))
      (bump p 3i32))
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

(defn make-fixed-req
  "Builds a unique temp workspace for a program requiring two modules."
  []
  (let [d (make-temp-dir "malm-quint-req")
        put! (fn [f s] (.mkdirs (.getParentFile (java.io.File. (str d "/" f)))) (spit (str d "/" f) s))]
    (put! "limits.malm" "(ns seg.limits)\n(defenum Side [:l :r])\n(defstruct Box [^i32 x ^i32 w])\n(defn ^i32 right [^Box b] (+ (. b :x) (. b :w)))\n")
    (put! "render/clip.malm" "(ns seg.render.clip (:require [seg.limits :as lim]))\n(defn ^i32 wid [^lim/Box b ^lim/Side s] (if (= s :l) (. b :x) (- (lim/right b) (. b :x))))\n")
    ["(ns seg.input.router (:require [seg.render.clip :as clip] [seg.limits :as l]))
(defn ^i32 main [] (let-mut [b (l/Box 2i32 7i32)] (set! (. b :w) (+ (. b :w) 1i32)) (+ (clip/wid b :r) (* 100i32 (clip/wid b :l)) (l/right b))))"
     (str d "/input")]))

(defn chk
  "A program: source text, or [text dir] for one that requires modules."
  [p]
  (if (string? p) (m/checked p) (m/checked (first p) (second p))))

(defn interp-run
  "Runs p in malm.interp without swallowing host/check errors: returns
  {:value v} or {:trap kind}."
  [p]
  (interp/run (chk p)))

(defn quint-values
  "main's value in Quint for each program, from one quint REPL in a unique
  temp dir: a list of numbers, or {:error text}."
  [srcs]
  (let [dir (make-temp-dir "malm-quint-diff")
        chks (mapv chk srcs)
        mods (map-indexed (fn [i c] (q/emit-quint-fns c (str "P" i))) chks)
        mains (map-indexed (fn [i c] (str "P" i "::" (:z (first (filter #(= "main" (:name %)) (:fns c)))))) chks)
        file (str dir "/all.qnt")
        _ (spit file (str (str/join "\n" mods)
                          "module All {\n" (apply str (map-indexed (fn [i _] (str "  import P" i " as P" i "\n")) chks)) "}\n"))
        r (sh/sh "quint" "-r" (str file "::All") :in (str "[" (str/join ", " mains) "]\n") :dir dir)
        line (some #(when (str/starts-with? % ">>> [") %) (str/split-lines (:out r)))]
    (if line
      (mapv #(let [v (bigint %)] (if (<= Long/MIN_VALUE v Long/MAX_VALUE) (long v) v))
            (re-seq #"-?\d+" line))
      {:error (str (:out r) (:err r))})))

(def gen-arith-bit-program
  "Generates programs exercising 32/64-bit bit-and/bit-or/bit-xor/shl/shr,
  truncating quot/rem with negative divisors, array literals, and inner
  let-mut inside branches."
  (gen/one-of
   [;; 32-bit and 64-bit bitwise & shift operations (signed and unsigned)
    (gen/let [t (gen/elements [:i32 :u32 :i64 :u64])
              op (gen/elements ["bit-and" "bit-or" "bit-xor" "shl" "shr"])
              [a b] (if (#{"shl" "shr"} op)
                      (let [hi (if (#{:i64 :u64} t) 63 31)]
                        (gen/tuple (gen/elements (if (#{:i32 :i64} t) [-1 -2 -5 -100000 0 1 70000 1000000] [0 1 70000 1000000 2147483648]))
                                   (gen/elements [0 1 7 15 16 20 (dec hi) hi])))
                      (gen/tuple (gen/elements (if (#{:i32 :i64} t) [-1 -70000 -2147483648 0 70000 2147483647] [0 65536 70000 2147483648 4294967295]))
                                 (gen/elements (if (#{:i32 :i64} t) [-1 -131072 0 131072 2147483647] [1 65535 131072 4294967295]))))]
      (let [tn (name t)]
        (str "(defn ^" tn " main [] (" op " " a tn " " b tn "))")))
    ;; quot and rem with negative dividends and negative divisors
    (gen/let [t (gen/elements [:i32 :i64])
              op (gen/elements ["quot" "rem"])
              a (gen/elements [-100000 -7 -5 -1 0 1 5 7 100000])
              b (gen/frequency [[3 (gen/elements [-7 -3 -2 -1])] [1 (gen/elements [1 2 3 7])]])]
      (let [tn (name t)]
        (str "(defn ^" tn " main [] (" op " " a tn " " b tn "))")))
    ;; array literal + inner let-mut under if/for-range/loop
    (gen/let [v0 (gen/elements [-10 0 7 70000])
              v1 (gen/elements [-5 1 13 100000])
              v2 (gen/elements [-1 2 29 -70000])
              cnd gen/boolean
              iters (gen/choose 0 4)]
      (str "(defarray A 3 i32)\n"
           "(defn ^i32 main []\n"
           "  (let-mut [acc 0i32 a (array A " v0 "i32 " v1 "i32 " v2 "i32)]\n"
           "    (if " cnd "\n"
           "      (let-mut [tmp (aget a 0u32)] (set! tmp (+% tmp (aget a 1u32))) (set! acc (+% acc tmp)))\n"
           "      (let-mut [tmp (aget a 2u32)] (set! tmp (-% tmp 1i32)) (set! acc (+% acc tmp))))\n"
           "    (for-range [i 0i32 " iters "i32] {:max 5}\n"
           "      (let-mut [d (bit-xor i -1i32)] (set! d (+% d 1i32)) (set! acc (+% acc d))))\n"
           "    acc))"))]))

(def gen-programs
  "A batch of generated write programs (mutated state, &mut, loops) and
  bit/quot/arr-lit/inner-let-mut programs."
  (gen/let [n-mut (gen/choose 2 5)
            mut-ps (gen/vector vd/gen-mut-program n-mut)
            n-ext (gen/choose 2 5)
            ext-ps (gen/vector gen-arith-bit-program n-ext)]
    (into (vec (for [p mut-ps
                     :let [k (vd/pinned p)]]
                 ;; Quint folds a loop up to its claim; the generator's run at most 6 times
                 (str (str/replace p "(loop [^i32 i 0i32] (if" "(loop [^i32 i 0i32] {:max 8} (if")
                      "\n(defn ^i32 main [] (go " k "i32))")))
          ext-ps)))

(defn reach! [src]
  (props/reached! :set-under-if (re-find #"\(if [^\n]*\(set! " src))
  (props/reached! :loop-write (re-find #"\(loop [^\n]*\(set! " src))
  (props/reached! :mut-call (str/includes? src "(bump q"))
  (props/reached! :element-write (str/includes? src "(set! (aget q"))
  (props/reached! :field-write (str/includes? src "(set! (. p"))
  (props/reached! :bitops-wide (boolean (re-find #"\((bit-and|bit-or|bit-xor|shl|shr) " src)))
  (props/reached! :neg-div (boolean (re-find #"\((quot|rem) -?\d+i(32|64) -\d+i(32|64)\)" src)))
  (props/reached! :arr-lit (str/includes? src "(array A "))
  (props/reached! :inner-let-mut (boolean (re-find #"\(let-mut \[tmp " src))))

(defn fixed-ok?
  "Runs the fixed and :require programs once outside prop/for-all."
  []
  (let [srcs (conj (vec fixed) (make-fixed-req))
        runs (mapv interp-run srcs)
        want (mapv :value runs)
        got (quint-values srcs)]
    (if (and (every? #(contains? % :value) runs) (= want got))
      (do (println (str "ok   Quint export fixed + :require programs: " (count srcs) " programs")) true)
      (do (println "FAIL Quint export fixed programs:" {:interp runs :quint got}) false))))

(def agrees
  (prop/for-all [ps gen-programs]
    (let [runs (mapv (fn [p] [p (interp-run p)]) ps)
          ok-pairs (filterv #(contains? (second %) :value) runs)
          srcs (mapv first ok-pairs)]
      (run! reach! srcs)
      (if (empty? srcs)
        true
        (let [want (mapv (comp :value second) ok-pairs)
              got (quint-values srcs)]
          (= want got))))))

(defn explain [ps]
  (let [runs (mapv (fn [p] [p (interp-run p)]) ps)
        ok-pairs (filterv #(contains? (second %) :value) runs)
        srcs (mapv first ok-pairs)
        want (mapv (comp :value second) ok-pairs)
        got (when (seq srcs) (quint-values srcs))]
    {:interp want :quint (if (map? got) (update got :error #(subs % 0 (min 600 (count %)))) got)
     :mismatches (when (vector? got)
                   (vec (for [[s w g] (map vector srcs want got) :when (not= w g)]
                          {:want w :got g :src s})))}))

(defn -main []
  (and (fixed-ok?)
       (props/check "Quint export computes the interpreter's value (writes, &mut, loops, bitops, quot/rem, arr-lit, inner let-mut)" 10 agrees
                    :reach #{:set-under-if :loop-write :mut-call :element-write :field-write
                             :bitops-wide :neg-div :arr-lit :inner-let-mut}
                    :explain explain :max-size 30)))
