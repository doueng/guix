;; The plan's P1 language work (T519): each program runs in the reference
;; interpreter and as a ReleaseSafe binary, and both give the value it names.
(ns malm.p1-test
  (:require [clojure.string :as str]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [malm.core :as core]
            [malm.emit :as emit]
            [malm.interp :as interp]
            [malm.props :as props]
            [malm.smt :as smt]
            [malm.zig :as z]))

(def fails (atom 0))

(defn check! [label ok? & [detail]]
  (if ok?
    (println "  OK:" label)
    (do (swap! fails inc)
        (println "  FAIL:" label (or detail "")))))

(defn agree!
  "Interpreter and ReleaseSafe binary both give want for src; the Zig source."
  [label stem src want]
  (let [chk (core/checked src)
        ir (interp/run chk)
        zsrc (emit/emit-program chk)
        b (z/build! zsrc stem "ReleaseSafe")
        zr (if (:bin b) (z/outcome (:bin b)) {:build-error (:error b)})]
    (check! (str label " (interp)") (= ir (if (keyword? want) {:trap want} {:value want})) ir)
    (check! (str label " (zig)") (= zr (if (keyword? want) {:trap want} {:value (str want)})) zr)
    zsrc))

(def sugar-src "
(defmacro inc! [p] `(set! ~p (+ ~p 1i32)))
(defmacro twice [& body] `(do ~@body ~@body))
(defmacro swap-in! [a b] `(let [t# ~a] (do (set! ~a ~b) (set! ~b t#))))
(defmacro def-add [nm k] `(defn ^i32 ~nm [^i32 a] (+ a ~k)))
(def-add add5 5i32)

(defn ^i32 classify [^i32 x]
  (cond (< x 0i32) -1i32
        :let [y (* x 2i32)]
        (> y 10i32) 2i32
        :some [z (if (= x 3i32) (some 7i32) nil)] z
        :else 0i32))

(defn ^i32 guarded [^(? i32) o ^i32 x]
  (guard! [(> x 0i32) -1i32
           :some [v o] -2i32
           :let [w (+ v x)]
           (and (< w 50i32) (> w 0i32) (not= w 13i32)) -3i32]
    (+ w 100i32)))

(defn ^i32 main []
  (let-mut [x 1i32 y 10i32]
    (twice (inc! x))
    (swap-in! x y)
    (+ (* 1000i32 (- x y))
       (+ (classify -5i32) (+ (classify 6i32) (+ (classify 3i32) (classify 1i32))))
       (guarded nil 1i32) (guarded (some 5i32) 0i32) (guarded (some 5i32) 2i32)
       (guarded (some 60i32) 1i32) (guarded (some 12i32) 1i32)
       (if (or false false (and true true true)) (add5 0i32) 0i32))))
")

(defn test-sugar []
  ;; 1000*(10-3) + (-1 + 2 + 7 + 0) + (-2 -1 +107 -3 -3) + 5
  (agree! "cond, guard!, variadic and/or, syntax-quote, name#" "p1_sugar" sugar-src
          (+ 7000 8 98 5)))

(def for-src "(defarray A 8 i32)\n(defn ^i32 sum [^A a ^u32 n]\n  (let-mut [s 0i32]\n    (for-range [i 0u32 n] {:max 8}\n      (set! s (+ s (aget a i))))\n    s))\n(defn ^i32 firstneg [^A a]\n  (block :found\n    (for-range [i 0u32 8u32]\n      (if (< (aget a i) 0i32) (break :found (as i32 i)) 0i32))\n    -1i32))\n(defn ^void fill [^(&mut A) a ^i32 v]\n  (for-range [i 2u32 5u32] (set! (aget a i) v)))\n(defn ^i32 main []\n  (let-mut [a (array A 1i32 2i32 3i32 -4i32 5i32 6i32 7i32 8i32)]\n    (let [s (sum a 8u32) f (firstneg a)]\n      (fill a 10i32)\n      (for-range [j 5i32 2i32] (set! (aget a 0u32) 99i32))\n      (+ (* 100i32 s) (+ (* 10i32 f) (aget a 3u32))))))")

(defn test-for-range []
  ;; sum 28, first negative at 3, a[3] filled with 10; 5..2 runs no times
  (let [z (agree! "for-range: sum, break out, &mut fill, empty range" "p1_for" for-src 2840)]
    (check! "for-range is a plain counted while, no per-iteration bound"
            (and (str/includes? z " += 1) { ") (not (str/includes? z "_bd"))) z))
  (agree! "for-range :max traps past its claim" "p1_for_max"
          "(defn ^i32 main [] (let-mut [s 0i32] (for-range [i 0i32 10i32] {:max 4} (set! s (+ s i))) s))"
          :bound))

(def mut-vars '[a b c])

(def gen-lit (gen/fmap #(symbol (str % "i32")) (gen/elements [0 1 2 -1 7 2147483647 -2147483648])))

(def gen-operand (gen/one-of [gen-lit (gen/elements mut-vars)]))

(def gen-val
  ;; wrapping, trapping (overflow, division by zero, shift OOB), bitwise, min/max and plain values
  (gen/one-of [gen-operand
               (gen/let [op (gen/elements ['+% '-% '*% '+ '- 'quot 'rem 'bit-and 'bit-or 'bit-xor 'shl 'shr 'min 'max])
                         x gen-operand
                         y gen-operand]
                 (list op x y))]))

(def gen-cond
  (gen/one-of [(gen/elements [true false])
               (gen/let [op (gen/elements ['< '= 'not=]) x gen-operand y gen-operand] (list op x y))]))

(def gen-set (gen/let [x (gen/elements mut-vars) v gen-val] (list 'set! x v)))

(def gen-stmt
  ;; a write on a path that may not run: under an if, or in a for-range with
  ;; varied lo/hi (literals or mutable locals) against varied :max claims
  (gen/one-of [gen-set
               (gen/let [c gen-cond t gen-set e gen-set] (list 'if c t e))
               (gen/let [lo (gen/frequency [[3 (gen/fmap #(symbol (str % "i32")) (gen/choose -2 2))]
                                            [2 (gen/elements mut-vars)]])
                         hi (gen/frequency [[3 (gen/fmap #(symbol (str % "i32")) (gen/choose -1 5))]
                                            [3 (gen/elements mut-vars)]])
                         mx (gen/elements [1 2 4 6])
                         s gen-set]
                 (list 'for-range ['i lo hi] {:max mx} s))]))

(def gen-mut-program
  ;; main mutates three locals along branches and loops, then returns them
  ;; all, so a write that lands on the wrong path changes the value
  (gen/let [inits (gen/vector gen-lit 3) stmts (gen/vector gen-stmt 1 6)]
    (str "(defn ^i32 main [] "
         (pr-str (list 'let-mut (vec (interleave mut-vars inits))
                       (reduce (fn [acc s] (list 'do s acc)) '(bit-xor a (bit-xor b c)) (reverse stmts))))
         ")")))

(defn pin
  "src with main promising to return v: an :ensures the verifier must prove
  or refute, so a verdict covers main's value as well as its traps."
  [src v]
  (let [[hdr t] (re-find #"\(defn \^(\S+) main \[\]" src)]
    (str/replace-first src hdr (str hdr " {:ensures [(= % " v t ")]}"))))

(defn verdict [src]
  (smt/verify-fn (core/checked src) "main" {:timeout-ms 10000}))

(defn check-z3-mut [fold src]
  (binding [smt/*fold* fold]
    (let [r (interp/run (core/checked src))
          sym-for? (boolean (re-find #"for-range \[i ([abc]|-?\d+i32) [abc]\]|for-range \[i [abc] " src))
          has-if? (boolean (re-find #"\(if " src))]
      (if-let [[_ v] (find r :value)]
        (let [right (verdict (pin src v))
              wrong (verdict (pin src (if (even? v) (inc' v) (dec' v))))]
          (when (= [:proved :counterexample] [(:status right) (:status wrong)])
            (props/reached! :value-branch-write has-if?)
            (props/reached! :value-symbolic-for sym-for?)
            (when-not fold
              (props/reached! :unfolded-branch-write has-if?)
              (props/reached! :unfolded-symbolic-for sym-for?)))
          (when-not (and (= :proved (:status right)) (= :counterexample (:status wrong)))
            {:fold fold :interp r :right right :wrong wrong :src src}))
        (let [res (verdict src)]
          (props/reached! :caught-past-max (and sym-for? (= {:trap :bound} r) (= :counterexample (:status res)) (= r (:replay res))))
          (when-not (and (= :counterexample (:status res)) (= r (:replay res)))
            {:fold fold :interp r :z3 res :src src}))))))

(def z3-agrees
  ;; The promise of malm verify (as malm.verify-diff-test, T510) on writes on
  ;; a path that may not run, under an if or in a for-range iteration past its
  ;; end, with smt/*fold* varied so symbolic branch store merges (enc-if*) are
  ;; exercised too. Pinned to the value that run returns Z3 must prove it,
  ;; pinned to any other (its low bit flipped) refute it; a trapping run must
  ;; be refuted with matching :replay.
  (prop/for-all [fold gen/boolean
                 src gen-mut-program]
    (nil? (check-z3-mut fold src))))

(defn explain-z3-agrees [fold src]
  (check-z3-mut fold src))

(defn test-z3-agrees []
  (let [ok (props/check "Z3 verdict on main agrees with the interpreter (writes under if and for-range)" 80 z3-agrees
                        :explain explain-z3-agrees
                        :reach #{:value-branch-write :value-symbolic-for :unfolded-branch-write :unfolded-symbolic-for :caught-past-max})]
    (when-not ok (swap! fails inc))))

(def inv-base "(defstruct R [^u32 consumed ^u32 forwarded] {:invariant [(= (bit-and consumed forwarded) 0u32)]})
(defarray Rs 2 R)
(defn ^void mark [^(&mut R) r ^u32 bit]
  (set! (. r :consumed) (bit-or (. r :consumed) bit))
  (set! (. r :forwarded) (bit-and (. r :forwarded) (bit-xor bit 4294967295u32))))
(defn ^void half [^(&mut R) r ^u32 bit]
  (set! (. r :consumed) (bit-or (. r :consumed) bit)))
(defn ^u32 peek [^R r] (. r :consumed))
(defn ^R swapped [^R r]
  (let-mut [s r]
    (set! (. s :consumed) (. r :forwarded))
    (set! (. s :forwarded) (. r :consumed))
    s))
(defn ^Rs both [] (let-mut [a (array Rs (R 0u32 2u32) (R 1u32 0u32))] (set! (. (aget a 1u32) :forwarded) 1u32) a))
")

(defn test-invariant-timing []
  ;; a multi-field invariant may break between set!s: mark writes both
  ;; fields and the invariant holds when it returns (it trapped after the
  ;; first write before T519)
  (agree! "invariant holds across a two-field update" "p1_inv_ok"
          (str inv-base "(defn ^u32 main [] (let-mut [r (R 0u32 2u32)] (mark r 2u32) (+ (peek (swapped r)) (. r :consumed))))")
          2)
  ;; it holds again on return from a function that takes it &mut
  (agree! "invariant checked when a &mut function returns" "p1_inv_ref"
          (str inv-base "(defn ^u32 main [] (let-mut [r (R 0u32 2u32)] (half r 2u32) (. r :consumed)))")
          :contract)
  ;; a let-mut value mid-update is checked when it is passed on
  (agree! "invariant checked on an argument from a let-mut" "p1_inv_arg"
          (str inv-base "(defn ^u32 main [] (let-mut [r (R 0u32 2u32)] (set! (. r :consumed) 2u32) (peek r)))")
          :contract)
  ;; and on a returned value, inside an array
  (agree! "invariant checked on a returned array element" "p1_inv_ret"
          (str inv-base "(defn ^u32 main [] (. (aget (both) 0u32) :consumed))")
          :contract)
  (let [r (into {} (map (juxt :fn :status) (smt/verify-program (core/checked (str inv-base "(defn ^u32 main [] 0u32)")))))]
    (check! "Z3 proves the two-field update, refutes the half one, the swap and the array"
            (= r {"mark" :proved "half" :counterexample "peek" :proved "swapped" :proved "both" :counterexample "main" :proved})
            r)))

(def aref-src "(defstruct P [^i32 a ^i32 b]) (defarray A 3 P) (defstruct R [^A ps ^i32 n])\n(defn ^i32 sum-a [^(& R) r] (let-mut [s 0i32] (for-range [i 0u32 3u32] (let [p (aget-ref (. r :ps) i)] (set! s (+ s (. p :a))))) s))\n(defn ^void bump [^(&mut R) r] (set! (. r :n) (let [p (aget-ref (. r :ps) 1u32)] (. p :b))))\n(defn ^i32 main [] (let-mut [r (R (array A (P 1i32 10i32) (P 2i32 20i32) (P 3i32 30i32)) 0i32)] (bump r) (let [q (aget-ref (. r :ps) 2u32) u (aget-ref (. r :ps) 0u32)] (+ (sum-a r) (. q :b) (. u :a) (. r :n)))))")

(defn test-aget-ref []
  ;; sum 1+2+3, q.b 30, u.a 1, n set to 20 by bump
  (let [z (agree! "aget-ref reads elements in place, through & and &mut" "p1_aref" aref-src 57)]
    (check! "aget-ref is a const pointer into the array, not a copy"
            (and (re-find #": \*const S_P_1 = magetp\(&\(\(r_\d+\)\.f_ps\), " z)
                 (re-find #"magetp\(&\(\(r_\d+\.\*\)\.f_ps\), " z)) z))
  (agree! "aget-ref checks its index" "p1_aref_oob"
          (str/replace aref-src "(aget-ref (. r :ps) 2u32)" "(aget-ref (. r :ps) (+ 2u32 (as u32 (. r :n))))")
          :bounds)
  (let [r (into {} (map (juxt :fn :status) (smt/verify-program (core/checked aref-src))))]
    (check! "Z3 reads through aget-ref: bump and main proved, sum-a overflows"
            (= r {"sum-a" :counterexample "bump" :proved "main" :proved}) r)))

(defn -main [& _]
  (reset! fails 0)
  (println "p1_test:")
  (test-sugar)
  (test-for-range)
  (test-z3-agrees)
  (test-invariant-timing)
  (test-aget-ref)
  (zero? @fails))
