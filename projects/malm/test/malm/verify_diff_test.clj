;; Promise: malm verify's verdict is what the program does. A function
;; with no inputs that traps gets a counterexample whose replay is that
;; trap; one that returns v is proved to return v (main is given
;; {:ensures [(= % v)]}) AND is NOT proved when :ensures is perturbed to
;; a wrong value (reject-direction soundness check). A function with inputs
;; that Z3 finds a counterexample for traps (excluding :precondition) on it,
;; and one it proves does not trap on random inputs (malm.pbt, deterministic
;; seed, slices up to Z3's :slice-max). Z3 may answer unknown (its rlimit, or
;; a loop that may run past :unroll), bounded in rate, never the wrong
;; verdict, and never :skipped on generated encodable programs.
;; Oracle: malm.interp (differential), which the diff test holds Zig to.
;; Soak: MALM_PROPS=full snabb test.
(ns malm.verify-diff-test
  (:require [clojure.string :as str]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [malm.check :as c]
            [malm.core :as m]
            [malm.corpus :as corpus]
            [malm.gen :as g]
            [malm.interp :as interp]
            [malm.pbt :as pbt]
            [malm.props :as props]
            [malm.smt :as smt]))

(def float-menu
  "Exact f32 values at the edges of what the float operations and casts
  do; f64 gets the same, and its own extremes."
  [0.0 -0.0 1.0 -1.0 0.5 -0.5 0.75 -0.75 1.25 -1.25 1.5 -2.5 2.25 3.0 -3.0 100.75 -100.75 255.5 256.0 -129.0 8388607.5 -8388607.5])

(def float-extremes
  [16777216.0 2.14748352E9 2.147483648E9 -2.147483648E9 -2.147483904E9 4.294967296E9
   3.4028234663852886E38 -3.4028234663852886E38 1.1754943508222875E-38 1.401298464324817E-45])

(def f64-only [0.1 1.7976931348623157E308 4.9E-324 9.223372036854775807E18 -9.223372036854775808E18])

(def int-menu-32
  [[0 :i8] [-128 :i8] [127 :i8] [0 :u8] [255 :u8]
   [-32768 :i16] [32767 :i16] [65535 :u16]
   [0 :i32] [-1 :i32] [2147483647 :i32] [-2147483648 :i32] [16777217 :i32]
   [4294967295 :u32]])

(def int-menu-64
  (into int-menu-32 [[-9223372036854775808 :i64] [9223372036854775807 :i64]
                     [18446744073709551615N :u64] [4294967296 :usize]]))

(defn flit [v t] (str (double v) (name t)))

(defn gen-float
  "A float expression of type t (:f32 or :f64), depth levels deep, covering
  +, -, *, /, min, max, floor, ceil, round, abs, sqrt, and int/float casts."
  [t depth]
  (let [imenu (if (= t :f32) int-menu-32 int-menu-64)
        leaf (gen/frequency [[4 (gen/fmap #(flit % t) (gen/elements float-menu))]
                             ;; the extremes a quarter as often: most casts of them trap
                             [1 (gen/fmap #(flit % t) (gen/elements (cond-> float-extremes (= t :f64) (into f64-only))))]
                             [2 (gen/fmap (fn [[v it]] (str "(as " (name t) " " v (name it) ")")) (gen/elements imenu))]])]
    (if (zero? depth)
      leaf
      (let [sub (gen-float t (dec depth))
            other (if (= t :f32) :f64 :f32)]
        (gen/frequency
         [[2 leaf]
          [5 (gen/let [op (gen/elements ["+" "-" "*" "/" "min" "max"]) a sub b sub] (str "(" op " " a " " b ")"))]
          [3 (gen/let [op (gen/elements ["floor" "ceil" "round" "abs" "sqrt"]) a sub] (str "(" op " " a ")"))]
          [1 (gen/fmap #(str "(as " (name t) " " % ")") (gen-float other (dec depth)))]])))))

(def gen-float-program
  "A main that casts a float expression to any Malm integer type (traps :cast
  on NaN, an infinity or a value out of range) or compares two (IEEE: NaN is
  unequal to itself, -0.0 equals 0.0)."
  (gen/let [t (gen/elements [:f32 :f64])
            depth (gen/choose 0 3)
            a (gen-float t depth)
            b (gen-float t depth)
            ;; all int types, weighted toward narrow targets where menu values overflow
            it (gen/frequency [[2 (gen/elements [:u8 :i8 :i16 :u16])]
                               [2 (gen/elements g/int-types)]])
            cmp (gen/elements ["<" "<=" ">" ">=" "=" "not="])
            uop (gen/elements ["floor" "ceil" "round" "abs" "sqrt"])
            neg gen/boolean
            shape (gen/elements [:cast :round :frac :frac :compare])]
    (case shape
      :cast (str "(defn ^" (name it) " main [] (as " (name it) " " a "))")
      :round (str "(defn ^" (name it) " main [] (as " (name it) " (" uop " (* " a " " (flit -1.0 t) "))))")
      ;; a's fraction (of either sign) scaled by 2^32 (f32) or 2^60 (f64),
      ;; exactly: its low bits, where rounding shows
      :frac (str "(defn ^i64 main [] (let [x " (if neg (str "(* " a " " (flit -1.0 t) ")") a) "] (as i64 (* (- x (floor x)) "
                 (flit (if (= t :f32) 4.294967296E9 1.152921504606846976E18) t) "))))")
      :compare (str "(defn ^i32 main [] (if (" cmp " " a " " b ") 1i32 0i32))"))))

(def mut-prelude
  "P's invariant makes a write to :a a contract check; bump takes Q as
  &mut, so its writes land in main's variable; put writes at an index its
  caller (a counterexample's replay) gives."
  (str "(defstruct P [^i32 a ^i32 b] {:invariant [(<= a 100i32)]})\n"
       "(defarray Q 3 i32)\n"
       "(defn ^void bump [^(&mut Q) q ^usize i ^i32 v] (set! (aget q i) (+ (aget q i) v)))\n"
       ;; a write at an index the counterexample gives (decoded, then replayed)
       "(defn ^i32 put [^usize i ^i32 v] {:requires [(< i 3usize)]} (let-mut [q (array-repeat Q 0i32)] (set! (aget q i) v) (+ (aget q i) 1i32)))\n"))

(def fixed-prelude-fns #{"bump" "put"})

(def gen-idx
  "An index into Q: in range, one past it (:bounds), or computed."
  (gen/frequency [[12 (gen/elements ["0usize" "1usize" "2usize"])] [1 (gen/return "3usize")]
                  [3 (gen/elements ["(as usize (bit-and x 1i32))" "(as usize (bit-and (. p :b) 1i32))" "(as usize (bit-and x 3i32))"])]]))

(defn gen-mexpr [depth]
  (let [leaf (gen/one-of [(gen/elements ["x" "(. p :a)" "(. p :b)"])
                          (gen/fmap #(str "(aget q " % ")") gen-idx)
                          (gen/frequency [[4 (gen/elements ["0i32" "1i32" "-1i32" "7i32" "100i32" "101i32"])]
                                          [1 (gen/elements ["65536i32" "2147483647i32" "-2147483648i32"])]])])]
    (if (zero? depth)
      leaf
      (gen/frequency [[3 leaf]
                      [2 (gen/let [op (gen/elements ["+" "-" "*" "+%"]) a (gen-mexpr (dec depth)) b (gen-mexpr (dec depth))]
                           (str "(" op " " a " " b ")"))]]))))

(defn gen-stmt
  "A statement on main's let-mut x, p and q: a write to a variable, a
  field or an element, a call that writes through &mut, or an if, loop or
  and around more of them."
  [depth]
  (let [e (gen-mexpr 1)
        write (gen/one-of [(gen/fmap #(str "(set! x " % ")") e)
                           (gen/fmap #(str "(set! (. p :a) " % ")") e)
                           ;; past P's invariant on a second pass of a loop
                           (gen/return "(set! (. p :a) (+ (. p :a) 51i32))")
                           (gen/fmap #(str "(set! (. p :b) " % ")") e)
                           (gen/let [i gen-idx v e] (str "(set! (aget q " i ") " v ")"))
                           (gen/let [a e b e] (str "(set! p (P " a " " b "))"))
                           ;; bump's other arguments may not read q (E225)
                           (gen/let [i gen-idx v (gen/elements ["x" "1i32" "2147483647i32" "(. p :b)"])]
                             (str "(bump q " i " " v ")"))])
        ;; every statement an i32, so ifs and loops take any of them
        write (gen/fmap #(str "(do " % " 0i32)") write)]
    (if (zero? depth)
      write
      (let [sub (gen-stmt (dec depth))
            cnd (gen/let [op (gen/elements ["<" "=" ">="]) a e b e] (str "(" op " " a " " b ")"))]
        (gen/frequency
         [[3 write]
          [4 (gen/let [c cnd a sub b sub] (str "(if " c " " a " " b ")"))]
          ;; loops past verify's unroll in the unfolded trials (3): their
          ;; paths are cut there
          [2 (gen/let [n (gen/elements [0 1 2 4 6]) s sub]
               (str "(loop [^i32 i 0i32] (if (< i " n "i32) (do " s " (recur (+ i 1))) 0i32))"))]
          [1 (gen/let [c cnd s sub] (str "(do (and " c " (do " s " true)) 0i32)"))]])))))

(def gen-mut-program
  "go writes x, p and q in 1 to 6 statements, then sums them. Its input
  n, which x starts as, is pinned by :requires: what Z3 sees of it is that
  assumption, not a literal, so its ifs and loops branch symbolically even
  with folding on."
  (gen/let [stmts (gen/vector (gen-stmt 2) 1 6)
            k (gen/elements [0 1 -1 7 100 101 2147483647 -2147483648])]
    (str mut-prelude
         "(defn ^i32 go [^i32 n] {:requires [(= n " k "i32)]} (let-mut [x n p (P 0i32 0i32) q (array-repeat Q 0i32)] "
         (str/join " " stmts)
         " (+% x (+% (. p :a) (+% (. p :b) (+% (aget q 0) (+% (aget q 1) (aget q 2))))))))")))

(def gen-soundness-program
  "Focused SMT soundness cases: non-tail let-mut with break, guarded
  assume-type-invs! on (? S)/(slice S)/union/(! S E), and float SIMD."
  (gen/one-of
   [(gen/let [v (gen/elements [0 1 7 -5 42])
              take-break? gen/boolean]
      (str "(defn ^i32 main [] (block :b (let [x (let-mut [y 1i32] (set! y (+ y 2i32)) (if "
           (if take-break? "true" "false") " (break :b " v "i32) y))] (+ x 10i32))))"))
    (gen/let [wrap (gen/elements [:opt :slice :union :err-union])]
      (case wrap
        :opt "(defstruct Imp [^i32 x] {:invariant [(> x 0i32) (< x 0i32)]})\n(defn ^i32 f [^(? Imp) o] (if-some [v o] (. v :x) (quot 1i32 0i32)))\n(defn ^i32 main [] 0i32)"
        :slice "(defstruct Imp [^i32 x] {:invariant [(> x 0i32) (< x 0i32)]})\n(defn ^i32 f [^(slice Imp) s] (if (= (len s) 0usize) (quot 1i32 0i32) 0i32))\n(defn ^i32 main [] 0i32)"
        :union "(defstruct Imp [^i32 x] {:invariant [(> x 0i32) (< x 0i32)]})\n(defunion U [:empty] [:hold Imp])\n(defn ^i32 f [^U u] (match u :empty (quot 1i32 0i32) [:hold v] (. v :x)))\n(defn ^i32 main [] 0i32)"
        :err-union "(defstruct Imp [^i32 x] {:invariant [(> x 0i32) (< x 0i32)]})\n(deferror E [:bad])\n(defn ^i32 f [^(! Imp E) r] (match r [:ok v] (. v :x) :err (quot 1i32 0i32)))\n(defn ^i32 main [] 0i32)"))
    (gen/let [a (gen/elements [1 2 3]) b (gen/elements [-1 0 2])]
      (str "(defn ^i32 main [] (as i32 (simd-hadd (+ (simd-vec f32 " a ".0f32 " b ".0f32) (simd-vec f32 1.0f32 2.0f32)))))"))]))

(def gen-trap-program
  "A small main that traps: a cast of a float past an integer type's range,
  an overflow, or an index out of bounds. A random program seldom ends in a
  given one of them with Z3 deciding it."
  (gen/one-of
   [(gen/let [[it v] (gen/elements [[:u8 256.0] [:u8 -1.0] [:i8 128.0] [:i8 -129.0] [:u16 65536.0] [:u16 -1.0]
                                    [:i16 32768.0] [:i16 -32769.0] [:i32 2.147483648E9] [:u32 4.294967296E9] [:u32 -1.0]])
              t (gen/elements [:f32 :f64])
              past (gen/elements ["0.0" "1.0" "100.75"])]
      (str "(defn ^" (name it) " main [] (as " (name it) " (" (if (neg? v) "-" "+") " " (flit v t) " " past (name t) ")))"))
    (gen/let [t (gen/elements g/int-types)
              past (gen/choose 1 100)
              up? gen/boolean]
      (let [[lo hi] (c/int-range t)
            tn (name t)]
        (str "(defn ^" tn " main [] (" (if up? "+" "-") " " (if up? hi lo) tn " " past tn "))")))
    (gen/let [i (gen/choose 0 3)
              past (gen/choose 0 3)]
      (str "(defarray A " (inc i) " i32) (defn ^i32 main [] (let [a (array-repeat A 7i32)] (aget a " (+ 1 i past) "usize)))"))]))

(defn pinned
  "go's input when :requires pins it (the write programs, whose entry is
  go: a main takes no input, E304), else nil."
  [text]
  (some-> (re-find #"go \[\^i32 n\] \{:requires \[\(= n (-?\d+)i32\)\]\}" text) second parse-long))

(defn with-ensures
  "text with main promising to return v."
  [text v]
  (if-let [[whole t] (re-find #"\(defn \^(\S+) main \[\]" text)]
    (str/replace-first text whole (str whole " {:ensures [(= % " v t ")]}"))
    (str/replace-first text #"(\{:requires \[\(= n -?\d+i32\)\])\}" (str "$1 :ensures [(= % " v "i32)]}"))))

(defn perturb-value
  "A value of the same type guaranteed unequal to v and still in range:
  even integers increment, odd integers decrement (always inside [lo, hi])."
  [v]
  (cond (boolean? v) (not v)
        (even? v) (inc' v)
        :else (dec' v)))

(defn nodes [e] (cons e (mapcat nodes (malm.emit/children e))))

(def ^:dynamic *opts*
  "verify-fn's options. Without folding, loops unroll 3 times: the
  generated programs nest loops of up to 17 iterations, which unrolled
  symbolically 40 times each did not fit in memory."
  {})

(def ^:dynamic *may-skip*
  "Whether Z3 may decline a function. The seed corpus uses every form, some
  with no Z3 model (libm's exp, generics, allocation, try!); the
  generated programs use only forms it encodes, so a skip there is a bug."
  false)

(def ^:dynamic *pbt-seed*
  "Deterministic seed forwarded to pbt/test-fn so MALM_PROP_SEED replays identically."
  nil)

(def ^:dynamic *unknown-stats*
  "Optional atom {:total n :unknown m} bounding the :unknown verdict rate."
  nil)

(defn record-verdict! [status]
  (when *unknown-stats*
    (swap! *unknown-stats* (fn [s] (cond-> (update s :total inc) (= :unknown status) (update :unknown inc))))))

(defn main-disagrees
  "nil when Z3's verdict on main matches the interpreter (and rejects a
  perturbed :ensures when proved), else why."
  [text chk]
  (let [k (pinned text)
        entry (if k "go" "main")
        check (if k m/checked-library m/checked)
        want (if k (interp/call-fn chk entry [k]) (interp/run chk))]
    (when-not (= :uninit (:trap want))
      (let [z (if (:trap want)
                (smt/verify-fn chk entry *opts*)
                (smt/verify-fn (check (with-ensures text (:value want))) entry *opts*))
            _ (record-verdict! (:status z))
            ok (case (:status z)
                 :counterexample (and (:trap want) (= want (:replay z)))
                 :proved (contains? want :value)
                 :unknown true
                 :skipped *may-skip*
                 false)]
        (props/reached! (case (:status z) :proved :main-proved :counterexample :main-counterexample :unknown :main-unknown :main-skipped))
        (when (and ok (not= :unknown (:status z)))
          (props/reached! (keyword (str "agree-" (name (or (:trap want) :value)))))
          (when-not smt/*fold*
            (props/reached! :agree-unfolded)
            (when (str/includes? text "bump") (props/reached! :agree-mut-unfolded)))
          (when (re-find #"f32|f64" text) (props/reached! :agree-float)))
        (cond
          (not ok)
          {:main want :z3 (select-keys z [:status :replay :reason])}

          ;; Reject-direction check: a proved main MUST NOT also be proved for a wrong :ensures
          (and (= :proved (:status z)) (contains? want :value) (not *may-skip*))
          (let [wrong-v (perturb-value (:value want))
                zw (smt/verify-fn (check (with-ensures text wrong-v)) entry *opts*)]
            (props/reached! :main-perturbed-refuted (= :counterexample (:status zw)))
            (when (= :proved (:status zw))
              {:main want :unsound-perturbed wrong-v :z3 (select-keys zw [:status :reason])}))

          :else nil)))))

(defn helper-disagrees
  "nil when Z3's verdict on f, which takes inputs, holds up: a
  counterexample's replay traps (never :precondition), a proof meets no trap
  in deterministic random trials up to :slice-max, and :skipped is rejected
  unless *may-skip*."
  [chk f]
  (let [z (smt/verify-fn chk (:name f) *opts*)
        gen-fn? (not (fixed-prelude-fns (:name f)))]
    (record-verdict! (:status z))
    (when (and gen-fn? (#{:proved :counterexample} (:status z)) (some #(c/slice? (second %)) (:params f)))
      (props/reached! :helper-slice-param))
    (case (:status z)
      :counterexample (let [trap (:trap (:replay z))]
                        (when gen-fn? (props/reached! :helper-counterexample))
                        (when-not (and trap (not= :precondition trap))
                          {:fn (:name f) :z3 (select-keys z [:args :replay])}))
      :proved (let [r (pbt/test-fn chk (:name f)
                                   (cond-> {:trials 20 :solve-reach? false
                                            :slice-max (:slice-max *opts* 8)}
                                     *pbt-seed* (assoc :seed *pbt-seed*)))]
                (when gen-fn? (props/reached! :helper-proved))
                (when-not (:pass? r) {:fn (:name f) :z3 :proved :pbt (:fail r)}))
      :unknown (do (props/reached! :helper-unknown) nil)
      :skipped (do (props/reached! :helper-skipped)
                   (when-not *may-skip*
                     {:fn (:name f) :z3 :skipped :reason (:reason z)})))))

(defn disagrees
  "nil when every verdict on text holds up, else what broke. Never swallows
  check errors on generated programs."
  [text]
  (let [chk-res (try {:chk ((if (pinned text) m/checked-library m/checked) text)}
                     (catch clojure.lang.ExceptionInfo x
                       (if (and *may-skip* (:malm/error (ex-data x)))
                         {:skipped true}
                         {:check-error (ex-message x) :data (ex-data x)})))]
    (cond
      (:skipped chk-res) nil
      (:check-error chk-res) chk-res
      :else
      (let [chk (:chk chk-res)
            gen-fns (remove #(fixed-prelude-fns (:name %)) (:fns chk))
            ns (mapcat (comp nodes :body) gen-fns)]
        (props/reached! :set (some #(= :set (:op %)) ns))
        (props/reached! :slice (some #(#{:sget :subslice} (:op %)) ns))
        (or (main-disagrees text chk)
            (first (keep #(when (and (seq (:params %)) (not= "go" (:name %))) (helper-disagrees chk %)) (:fns chk))))))))

(defn opts-for
  "verify-fn's options for a trial: varies :slice-max; unfolded, the diff
  test's programs unroll 3 times, and the write programs 3 (their loops of 4
  and 6 are cut) or 8 (none is)."
  [fold kind long? slice-max]
  (cond-> {:slice-max slice-max}
    (and (not fold) (= kind :mut) long?) (assoc :unroll 8)
    (and (not fold) (not (and (= kind :mut) long?))) (assoc :unroll 3)))

(defn case-disagrees [fold long? slice-max pbt-seed [kind text]]
  (binding [smt/*fold* fold
            *opts* (opts-for fold kind long? slice-max)
            *pbt-seed* pbt-seed
            ;; Z3 decides every aimed trap: counted, they would hide unknowns
            *unknown-stats* (when-not (= kind :trap) *unknown-stats*)]
    (disagrees text)))

(def prop-verdicts
  (prop/for-all [fold gen/boolean
                 long? gen/boolean
                 slice-max (gen/elements [2 4 8])
                 pbt-seed gen/large-integer
                 ;; a random program, and a small one aimed at one case
                 cases (gen/tuple
                        (gen/frequency [[3 (gen/tuple (gen/return :diff) g/gen-clean-encodable-program)]
                                        [2 (gen/tuple (gen/return :float) gen-float-program)]
                                        [4 (gen/tuple (gen/return :mut) gen-mut-program)]])
                        (gen/frequency [[3 (gen/tuple (gen/return :trap) gen-trap-program)]
                                        [1 (gen/tuple (gen/return :soundness) gen-soundness-program)]]))]
    (props/reached! (keyword (str "slice-max-" slice-max)))
    (props/reached! :soundness-case (some #(= :soundness (first %)) cases))
    (every? nil? (map #(case-disagrees fold long? slice-max pbt-seed %) cases))))

(defn explain [fold long? slice-max pbt-seed cases]
  (vec (keep (fn [[kind text :as cs]]
               (when-let [why (case-disagrees fold long? slice-max pbt-seed cs)]
                 (assoc why :kind kind :fold fold :slice-max slice-max :pbt-seed pbt-seed :program text)))
             cases)))

(def reach
  #{:main-proved :main-counterexample :main-perturbed-refuted
    :agree-value :agree-overflow :agree-cast :agree-bounds
    :agree-float :agree-unfolded :agree-mut-unfolded
    :helper-counterexample :helper-proved :set :slice
    :slice-max-2 :slice-max-4 :slice-max-8 :soundness-case})

(defn corpus-ok?
  "The seed corpus agrees first and on every run."
  []
  (if-let [why (binding [*may-skip* true *pbt-seed* 42]
                 (first (keep #(when-let [w (disagrees %)] (assoc w :program %)) corpus/programs)))]
    (do (println "FAIL Z3 verdicts on the seed corpus:" (pr-str why)) false)
    (do (println (str "ok   Z3 verdicts on the seed corpus: " (count corpus/programs) " programs")) true)))

(defn -main []
  (let [stats (atom {:total 0 :unknown 0})
        c-ok (corpus-ok?)
        p-ok (binding [*unknown-stats* stats]
               (props/check "Z3 verdicts agree with the interpreter" 55 prop-verdicts
                            :explain explain
                            :reach reach))
        {:keys [total unknown]} @stats
        rate (if (pos? total) (/ (double unknown) total) 0.0)
        rate-ok (or (zero? total) (<= rate 0.45))]
    (when (pos? total)
      (println (str (if rate-ok "ok   " "FAIL ") "Z3 unknown rate: " unknown "/" total " (" (format "%.1f" (* 100.0 rate)) "%)")))
    (and c-ok p-ok rate-ok)))
