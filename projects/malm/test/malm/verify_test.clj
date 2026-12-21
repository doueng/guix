;; Verification ladder gates:
;;   Tier 0/1: structs, fixed arrays, shl/shr/min/max, contracts & bounded loops
;;             agree between malm.interp, ReleaseSafe and ReleaseFast.
;;   Tier 2:   Z3 QF_BV SROA proves trap-freedom & postconditions on segel_clip
;;             and segel_router, catches counterexamples, and solves :reach.
;;   Tier 3:   defmachine exports to Quint (typecheck + run), passes Z3 1-step
;;             inductive proof, and passes stateful PBT (and catches broken invs).
(ns malm.verify-test
  (:require [malm.core :as m]
            [malm.pbt :as pbt]
            [malm.quint :as q]
            [malm.smt :as smt]
            [malm.zig :as z]))

(defn test-traps []
  (let [cases
        [["contract"      "(defstruct B [^i32 w] {:invariant [(>= w 0)]}) (defn ^i32 main [] (. (B -1) :w))" :contract]
         ["precondition"  "(defn ^i32 f [^i32 x] {:requires [(> x 0)]} x) (defn ^i32 main [] (f 0))" :precondition]
         ["postcondition" "(defn ^i32 f [^i32 x] {:ensures [(> % 10)]} x) (defn ^i32 main [] (f 5))" :postcondition]
         ["bounds"        "(defarray A 4 i32) (defn ^i32 main [] (aget (array-repeat A 0) 4))" :bounds]
         ["bound-max"     "(defn ^i32 main [] (loop [^i32 i 0] {:max 3} (if (< i 5) (recur (+ i 1)) i)))" :bound]
         ["bound-dec"     "(defn ^i32 main [] (loop [^i32 i 0] {:bound 10i32} (if (< i 2) (recur (+ i 1)) i)))" :bound]
         ["shl-oob"       "(defn ^u8 main [] (shl 1u8 8))" :overflow]]
        bad (for [[nm src want] cases
                  :let [ir (m/interpret src)
                        {:keys [bin error]} (z/build! (m/zig src) (str "vtrap-" nm) "ReleaseSafe")
                        nat (if error {:error error} (z/outcome bin))]
                  :when (or (not= {:trap want} ir) (not= {:trap want} nat))]
              (str "  " nm ": want " {:trap want} ", interp " ir ", native " nat))]
    (if (seq bad)
      (do (println "FAIL contract/bound traps:") (run! println bad) false)
      (do (println (str "ok   contract/bound traps: " (count cases) " cases")) true))))

(defn test-smt []
  (let [src "
(defn ^i8 safe-rem [^i8 a ^i8 b]
  {:requires [(not= b 0)]
   :ensures [(or (= % 0) (= (< % 0) (< a 0)))]}
  (rem a b))
(defn ^i8 buggy-quot [^i8 a ^i8 b]
  {:requires [(not= b 0)]}
  (quot a b))
(defn ^i32 narrow-target [^i32 a ^i32 b]
  {:requires [(> a 0) (< b 0)]
   :ensures [(> % 0)]
   :reach [(and (= a 123456) (= b -77777))]}
  1)
(defn ^i32 main [] (narrow-target 1 -1))
"
        chk (m/checked src)
        r-safe (smt/verify-fn chk "safe-rem")
        r-bug (smt/verify-fn chk "buggy-quot")
        r-pbt (pbt/test-fn chk "narrow-target" {:trials 40 :solve-reach? true})
        clip-chk (m/checked (slurp "examples/segel_clip.malm"))
        ;; 30 s: on a busy machine (load 7 on 8 cores) subtract-one took 6.7 s
        ;; and the default 5 s gave :unknown (T514)
        r-clip-int (smt/verify-fn clip-chk "box-intersect")
        r-clip-sub (smt/verify-fn clip-chk "subtract-one")
        r-clip-pbt (pbt/test-fn clip-chk "box-intersect" {:trials 60 :solve-reach? true})
        ok? (and (= :proved (:status r-safe))
                 (= :counterexample (:status r-bug))
                 (= {"a" -128 "b" -1} (:args r-bug))
                 (= {:trap :overflow} (:replay r-bug))
                 (:pass? r-pbt)
                 (= 1 (:reached r-pbt))
                 (seq (:smt-witnesses r-pbt))
                 (= :proved (:status r-clip-int))
                 (= :proved (:status r-clip-sub))
                 (:pass? r-clip-pbt)
                 (= 2 (:reached r-clip-pbt)))]
    (if ok?
      (do (println "ok   SMT & hybrid PBT: proved safe-rem, box-intersect, subtract-one; caught buggy-quot (-128/-1); solved :reach") true)
      (do (println "FAIL SMT & hybrid PBT:" {:safe r-safe :bug r-bug :pbt r-pbt :clip-int r-clip-int :clip-sub r-clip-sub :clip-pbt r-clip-pbt}) false))))

(defn test-smt-m3
  "T505: Z3 encodes enums (a byte index, below the variant count) and
  optionals (a flag and a payload); a counterexample decodes back to a
  variant and a value or nil, and the interpreter replays it. A slice
  parameter (T510) is proved for lengths up to :slice-max."
  []
  (let [src "
(defenum C [:a :b :c])
(defn ^u8 pick [^(? u8) x ^C c] (match c :a (or-else x 0) :b (+ (or-else x 0) 1) :c 7))
(defn ^u8 pick-safe [^(? u8) x ^C c]
  {:ensures [(<= % 128)]}
  (match c :a (min (or-else x 0) 128) :b (if-some [v x] (quot v 2) 1) :c 7))
(defn ^C next-c [^C c] {:ensures [(not= % c)]} (match c :a :b :b :c :c :a))
(defn ^bool same [^(? u8) a] {:ensures [%]} (= a a))
(defn ^(? u8) none-past [^u8 v] {:ensures [(= (= % nil) (> v 9))]} (if (> v 9) nil (some v)))
(defn ^usize size [^(slice u8) s] (len s))
"
        chk (m/checked-library src)
        r (into {} (map (juxt :fn identity) (smt/verify-program chk)))
        ok? (and (= :counterexample (get-in r ["pick" :status]))
                 (= {"x" 255 "c" "b"} (get-in r ["pick" :args]))
                 (= {:trap :overflow} (get-in r ["pick" :replay]))
                 (every? #(= :proved (get-in r [% :status])) ["pick-safe" "next-c" "same" "none-past"])
                 (= {:status :proved :slice-max 8} (select-keys (get r "size") [:status :slice-max])))]
    (if ok?
      (do (println "ok   SMT enums and optionals: proved 4 and the slice's length, caught pick (:b, 255)") true)
      (do (println "FAIL SMT enums and optionals:" r) false))))

(defn test-smt-break
  "T512: a break out of an expression. What follows it runs only on the
  paths that did not leave, so a trap there is no counterexample when the
  break guards it (f, s), and still one when it does not (g, s3); the
  value a block gives is the break's on the paths that left (h2). u breaks
  from an expression in each of 64 unrolled iterations: as text each break's
  path condition held all the earlier ones (out of memory), now each is a
  named Bool."
  []
  (let [src "
(defn ^i8 f [^i8 x] (block :b (do (if (= x 127i8) (break :b 0i8) 0i8) (+ x 1i8))))
(defn ^i8 g [^i8 x] (block :b (do (if (= x 126i8) (break :b 0i8) 0i8) (+ x 1i8))))
(defn ^i8 h [^i8 x] {:ensures [(< % 100i8)]} (block :b (let [y (if (> x 50i8) (break :b 0i8) x)] y)))
(defn ^i8 h2 [^i8 x] {:ensures [(= % x)]} (block :b (let [y (if (> x 50i8) (break :b 0i8) x)] y)))
(defn ^i32 s [^i32 n] {:requires [(>= n 0) (<= n 8)] :ensures [(= % (quot (* n (- n 1)) 2))]}
  (block :d (loop [^i32 i 0 ^i32 acc 0] {:max 10} (let [t (if (>= i n) (break :d acc) (+ acc i))] (recur (+ i 1) t)))))
(defn ^i32 s3 [^i32 n] {:requires [(>= n 0) (<= n 8)] :ensures [(= % (quot (* n (+ n 1)) 2))]}
  (block :d (loop [^i32 i 0 ^i32 acc 0] {:max 10} (let [t (if (>= i n) (break :d acc) (+ acc i))] (recur (+ i 1) t)))))
(defn ^i32 u [^i32 n ^i32 stop] {:requires [(>= n 0) (<= n 60)]}
  (block :done (loop [^i32 i 0 ^i32 acc 0] {:max 64} (if (< i n) (recur (+ i 1) (+% acc (if (= i stop) (break :done (-% 0 acc)) i))) acc))))
"
        r (into {} (map (juxt :fn identity) (smt/verify-program (m/checked-library src))))
        ok? (and (every? #(= :proved (get-in r [% :status])) ["f" "h" "s" "u"])
                 (= {"x" 127} (get-in r ["g" :args]))
                 (= {:trap :overflow} (get-in r ["g" :replay]))
                 (= :counterexample (get-in r ["h2" :status]))
                 (= {:trap :postcondition} (get-in r ["h2" :replay]))
                 (= {:trap :postcondition} (get-in r ["s3" :replay])))]
    (if ok?
      (do (println "ok   SMT break out of an expression: proved f, h, s, u; caught g, h2, s3") true)
      (do (println "FAIL SMT break out of an expression:" r) false))))

(defn test-smt-max-const
  "T717: a loop's :max may name a defconst, so a module's loops unroll to the
  sizes its limits module gives (verify/small in roder). The claim is K, not
  a literal: n <= K proves, and n up to K + 1 breaks the claim once."
  []
  (let [src "
(defconst ^usize K 3usize)
(defn ^usize ok [^usize n] {:requires [(<= n K)] :ensures [(= % n)]}
  (let-mut [c 0usize] (for-range [i 0usize n] {:max K} (set! c (+ c 1usize))) c))
(defn ^usize over [^usize n] {:requires [(<= n 4usize)]}
  (let-mut [c 0usize] (for-range [i 0usize n] {:max K} (set! c (+ c 1usize))) c))
"
        r (into {} (map (juxt :fn identity) (smt/verify-program (m/checked-library src))))
        ok? (and (= :proved (get-in r ["ok" :status]))
                 (= {"n" 4} (get-in r ["over" :args])))]
    (if ok?
      (do (println "ok   SMT :max names a defconst: proved ok, caught over (n 4 > K)") true)
      (do (println "FAIL SMT :max names a defconst:" r) false))))

(defn test-smt-unions
  "T513: Z3 encodes a union as its tag and a payload per variant (SROA) and
  an error union as a flag, a value and an error index; counterexamples
  decode back to [variant payload] and {:ok v} / {:err e}, which the
  interpreter replays. try! is skipped, not proved."
  []
  (let [src "
(deferror Err [:Full :Gone])
(defunion D [:fwd] [:fire u32] [:vt u8])
(defn ^D dec [^u32 k] {:ensures [(not= % [:fire 0])]} (if (= k 0) :fwd (if (< k 10) [:vt (as u8 k)] [:fire k])))
(defn ^u8 bump [^D d] (match d :fwd 0 :fire 1 [:vt v] (+ v 200)))
(defn ^bool same [^D a] {:ensures [%]} (= a a))
(defn ^(! u8 Err) add [^u8 x] {:ensures [(match % [:ok v] (> v x) :err (> x 9))]} (if (> x 9) (err :Full) (ok (+ x 1))))
(defn ^u8 code [^(! u8 Err) r] (match r [:ok v] (+ v 1) [:err e] (match e :Full 100 :Gone 200)))
(defn ^(! u8 Err) twice [^u8 x] (ok (try! (add x))))
"
        chk (m/checked-library src)
        r (into {} (map (juxt :fn identity) (smt/verify-program chk)))
        ok? (and (every? #(= :proved (get-in r [% :status])) ["dec" "same" "add"])
                 (= :counterexample (get-in r ["bump" :status]))
                 (= "vt" (first (get-in r ["bump" :args "d"])))
                 (= {:trap :overflow} (get-in r ["bump" :replay]))
                 (= {"r" {:malm.interp/ok 255}} (get-in r ["code" :args]))
                 (= {:trap :overflow} (get-in r ["code" :replay]))
                 (= :skipped (get-in r ["twice" :status])))]
    (if ok?
      (do (println "ok   SMT unions and error unions: proved 3, caught bump ([:vt 56+]) and code ({:ok 255}), skipped try!") true)
      (do (println "FAIL SMT unions and error unions:" r) false))))

(def m4-src
  "
(defarray Slots 4 i32)
(defstruct Stack [^Slots items ^u32 len] {:invariant [(<= len 4)]})
(defn ^bool push [^(&mut Stack) s ^i32 v]
  (if (= (. s :len) 4) false (do (set! (aget (. s :items) (. s :len)) v) (set! (. s :len) (+ (. s :len) 1)) true)))
(defn ^bool push-late [^(&mut Stack) s ^i32 v]
  (if (= (. s :len) 5) false (do (set! (aget (. s :items) (. s :len)) v) (set! (. s :len) (+ (. s :len) 1)) true)))
(defn ^i32 sum [^(slice i8) s]
  (loop [^usize i 0 ^i32 acc 0] {:bound (- (len s) i)}
    (if (< i (len s)) (recur (+ i 1) (+ acc (as i32 (aget s i)))) acc)))
(defn ^i8 sum8 [^(slice i8) s]
  (loop [^usize i 0 ^i8 acc 0] {:bound (- (len s) i)}
    (if (< i (len s)) (recur (+ i 1) (+ acc (aget s i))) acc)))
(defn ^i32 around [^f32 x] (as i32 (floor x)))
(defn ^i32 around-safe [^f32 x] {:requires [(and (>= x -1000.0f32) (<= x 1000.0f32))]} (as i32 (floor x)))
(defn ^u32 count-up [^u32 n] (loop [^u32 i 0] (if (< i n) (recur (+ i 1)) i)))
(defn ^u32 count-short [^u32 n] {:requires [(< n 30)] :ensures [(= % n)]} (loop [^u32 i 0] (if (< i n) (recur (+ i 1)) i)))
(defn ^i32 after-loop [^i32 n] {:requires [(= n 0)] :ensures [(= % 15)]} (+ 10 (loop [^i32 i n] (if (< i 5) (recur (+ i 1)) i))))
")

(defn test-smt-m4
  "T510: Z3 encodes let-mut, set! through fields and elements, &mut (the
  caller's variable, decoded and replayed as one), slices (a length up to
  :slice-max and that many elements), f32 (QF_FP), and loops without :max
  (unrolled; unknown when one may run past :unroll). A loop cut at the
  unroll ends its path: after-loop, unrolled 3 times without folding, is
  unknown, not a counterexample made of the cut path's values."
  []
  (let [chk (m/checked-library m4-src)
        r (into {} (map (juxt :fn identity) (smt/verify-program chk)))
        st #(get-in r [% :status])
        cut (binding [smt/*fold* false] (smt/verify-fn chk "after-loop" {:unroll 3}))
        ok? (and (every? #(= :proved (st %)) ["push" "sum" "around-safe" "count-short" "after-loop"])
                 (= 8 (get-in r ["sum" :slice-max]))
                 (= {:trap :bounds} (get-in r ["push-late" :replay]))
                 (= 4 (get-in r ["push-late" :args "s" "f_len"]))
                 (= {:trap :overflow} (get-in r ["sum8" :replay]))
                 (= {:trap :cast} (get-in r ["around" :replay]))
                 (= :unknown (st "count-up"))
                 (= :unknown (:status cut)))]
    (if ok?
      (do (println "ok   SMT mutation, &mut, slices, f32, unrolled loops: proved 5, caught push-late, sum8, around; count-up and a cut loop unknown") true)
      (do (println "FAIL SMT mutation, &mut, slices, f32, unrolled loops:" (assoc r :cut cut)) false))))

(defn test-machines []
  (let [r-chk (m/checked (slurp "examples/segel_router.malm"))
        qr (q/run-quint r-chk {:samples 400 :steps 20})
        sr (q/verify-machine-smt r-chk)
        pr (q/test-machine-pbt r-chk {:trials 80 :max-steps 20})
        ;; Negative test: broken machine invariant must be caught by Z3 induction AND Quint
        bad-src "
(defstruct C [^u8 x])
(defn ^C c-init [] (C 0))
(defn ^bool c-inv [^C c] (< (. c :x) 3))
(defn ^C c-inc [^C c] (with c :x (+% (. c :x) 1)))
(defmachine BadC {:state C :init c-init :invariant c-inv :actions {:inc c-inc}})
(defn ^u8 main [] 0)
"
        b-chk (m/checked bad-src)
        b-sr (q/verify-machine-smt b-chk)
        b-qr (q/run-quint b-chk {:samples 50 :steps 10})
        ok? (and (:ok? qr) (:proved? sr) (:pass? pr)
                 (not (:proved? b-sr))
                 (not (:ok? b-qr)))]
    (if ok?
      (do (println "ok   defmachine: SegelRouter proved (Quint + Z3 induction + stateful PBT); broken invariant caught") true)
      (do (println "FAIL defmachine:" {:qr (select-keys qr [:ok? :stage :err]) :sr sr :pr pr :b-sr b-sr :b-qr (:ok? b-qr)}) false))))

(defn test-mut-machines
  "Stage 0: &mut defmachine actions (returning void/bool/union) lower to Z3
  post-state cells, Quint pure record steps (.r0), and stateful PBT via
  call-fn-with-refs; broken &mut invariants are caught by all three."
  []
  (let [good-src "
(defenum Mode u8 [:idle :active])
(defstruct MutCounter [^u32 n ^Mode mode] {:extern true :invariant [(<= n 10u32)]})
(defn ^MutCounter mc-init [] (MutCounter 0u32 :idle))
(defn ^bool mc-inv [^MutCounter s] (and (<= (. s :n) 10u32) (or (= (. s :mode) :active) (= (. s :n) 0u32))))
(defn ^bool mc-inc! [^(&mut MutCounter) s ^u32 d]
  {:requires [(<= d 3u32)]}
  (if (<= (+ (. s :n) d) 10u32)
    (do (set! (. s :n) (+ (. s :n) d))
        (if (> (. s :n) 0u32) (set! (. s :mode) :active) :idle)
        true)
    false))
(defn ^void mc-reset! [^(&mut MutCounter) s]
  (set! (. s :n) 0u32)
  (set! (. s :mode) :idle))
(defmachine MutCounterMachine
  {:state MutCounter
   :init mc-init
   :invariant [mc-inv]
   :actions {:inc mc-inc! :reset mc-reset!}
   :domains {:inc [[0 1 2 3]]}})
"
        g-chk (m/checked-library good-src)
        g-qr (q/run-quint g-chk {:samples 200 :steps 15})
        g-sr (q/verify-machine-smt g-chk)
        g-pr (q/test-machine-pbt g-chk {:trials 60 :max-steps 15})
        ;; Negative test: &mut action violates invariant
        bad-src "
(defstruct BadMut [^u8 x])
(defn ^BadMut bm-init [] (BadMut 0u8))
(defn ^bool bm-inv [^BadMut s] (< (. s :x) 3u8))
(defn ^void bm-inc! [^(&mut BadMut) s] (set! (. s :x) (+% (. s :x) 1u8)))
(defmachine BadMutMachine {:state BadMut :init bm-init :invariant bm-inv :actions {:inc bm-inc!}})
"
        b-chk (m/checked-library bad-src)
        b-qr (q/run-quint b-chk {:samples 50 :steps 10})
        b-sr (q/verify-machine-smt b-chk)
        b-pr (q/test-machine-pbt b-chk {:trials 30 :max-steps 10})
        ;; Abstract-floats Q16.16 machine
        flt-src "
(defstruct Damper [^f32 pos])
(defn ^Damper d-init [] (Damper 0.0f32))
(defn ^bool d-inv [^Damper d] (and (>= (. d :pos) 0.0f32) (<= (. d :pos) 1.0f32)))
(defn ^void d-step! [^(&mut Damper) d ^bool up]
  (let [next (if up (+ (. d :pos) 0.25f32) (- (. d :pos) 0.25f32))]
    (set! (. d :pos) (max 0.0f32 (min 1.0f32 next)))))
(defmachine DamperMachine
  {:state Damper :init d-init :invariant d-inv :abstract-floats true
   :actions {:step d-step!} :domains {:step [[true false]]}})
"
        f-chk (m/checked-library flt-src)
        f-qr (q/run-quint f-chk {:samples 100 :steps 10})
        f-sr (q/verify-machine-smt f-chk)
        f-pr (q/test-machine-pbt f-chk {:trials 40 :max-steps 10})
        ok? (and (:ok? g-qr) (:proved? g-sr) (:pass? g-pr)
                 (not (:ok? b-qr)) (not (:proved? b-sr)) (not (:pass? b-pr))
                 (:ok? f-qr) (:proved? f-sr) (:pass? f-pr))]
    (if ok?
      (do (println "ok   &mut defmachine: MutCounter + Damper (Q16.16) proved (Quint + Z3 + PBT); broken &mut inv caught") true)
      (do (println "FAIL &mut defmachine:" {:g-qr g-qr :g-sr g-sr :g-pr g-pr :b-qr (:ok? b-qr) :b-sr (:proved? b-sr) :b-pr (:pass? b-pr) :f-qr f-qr :f-sr f-sr :f-pr f-pr}) false))))

(defn -main []
  (and (test-traps) (test-smt) (test-smt-m3) (test-smt-break) (test-smt-max-const) (test-smt-unions) (test-smt-m4) (test-machines) (test-mut-machines)))
