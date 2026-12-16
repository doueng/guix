;; Promise: malm verify's verdict is what the program does. A function
;; with no inputs that traps gets a counterexample whose replay is that
;; trap; one that returns v is proved to return v (main is given
;; {:ensures [(= % v)]}). A function with inputs that Z3 finds a
;; counterexample for traps on it, and one it proves does not trap on
;; random inputs (malm.pbt, slices up to Z3's :slice-max). Z3 may answer
;; unknown (a timeout, or a loop that may run past :unroll), never the
;; other verdict.
;; Oracle: malm.interp (differential), which the diff test holds Zig to.
;; Programs: the diff test's generator (let-mut and set!, loops, blocks,
;; enums, optionals, slices, helpers with array and slice parameters),
;; float expressions drawn here (f32 and f64 arithmetic, floor, ceil and
;; casts on a boundary menu: the f32 extremes, subnormals, 2^31 and 2^24
;; neighbours, signed zeros), and the seed corpus (aggregate places, &mut,
;; uninit, f32), first and on every run.
;; Excluded: a program the interpreter traps as :uninit. Z3 takes an
;; (uninit A) element as any value, as Zig does, and does not encode the
;; read before a write that malm.interp catches.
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

(def int-menu [[0 :i32] [-1 :i32] [2147483647 :i32] [-2147483648 :i32] [16777217 :i32]
               [4294967295 :u32] [65535 :u16] [-32768 :i16]])

(defn flit [v t] (str (double v) (name t)))

(defn gen-float
  "A float expression of type t (:f32 or :f64), depth levels deep."
  [t depth]
  (let [leaf (gen/frequency [[4 (gen/fmap #(flit % t) (gen/elements float-menu))]
                             ;; the extremes a quarter as often: most casts of them trap
                             [1 (gen/fmap #(flit % t) (gen/elements (cond-> float-extremes (= t :f64) (into f64-only))))]
                             [1
                              (gen/fmap (fn [[v it]] (str "(as " (name t) " " v (name it) ")")) (gen/elements int-menu))]])]
    (if (zero? depth)
      leaf
      (let [sub (gen-float t (dec depth))
            other (if (= t :f32) :f64 :f32)]
        (gen/frequency
         [[2 leaf]
          [5 (gen/let [op (gen/elements ["+" "-" "*" "/"]) a sub b sub] (str "(" op " " a " " b ")"))]
          [2 (gen/let [op (gen/elements ["floor" "ceil"]) a sub] (str "(" op " " a ")"))]
          [1 (gen/fmap #(str "(as " (name t) " " % ")") (gen-float other (dec depth)))]])))))

(def gen-float-program
  "A main that casts a float expression to an integer (traps :cast on NaN,
  an infinity or a value out of range) or compares two (IEEE: NaN is
  unequal to itself, -0.0 equals 0.0)."
  (gen/let [t (gen/elements [:f32 :f64])
            depth (gen/choose 0 3)
            a (gen-float t depth)
            b (gen-float t depth)
            ;; narrow targets mostly: the menu's moderate values overflow them
            it (gen/elements [:u8 :i8 :u8 :i8 :i32 :i64 :u32])
            cmp (gen/elements ["<" "<=" ">" ">=" "=" "not="])
            neg gen/boolean
            shape (gen/elements [:cast :round :frac :frac :compare])]
    (case shape
      :cast (str "(defn ^" (name it) " main [] (as " (name it) " " a "))")
      ;; floor or ceil of a, of either sign
      :round (str "(defn ^" (name it) " main [] (as " (name it) " (" (if neg "floor" "ceil") " (* " a " " (flit -1.0 t) "))))")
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
  "main writes x, p and q in 1 to 6 statements, then sums them. Its input
  n, which x starts as, is pinned by :requires: what Z3 sees of it is that
  assumption, not a literal, so its ifs and loops branch symbolically even
  with folding on."
  (gen/let [stmts (gen/vector (gen-stmt 2) 1 6)
            k (gen/elements [0 1 -1 7 100 101 2147483647 -2147483648])]
    (str mut-prelude
         "(defn ^i32 go [^i32 n] {:requires [(= n " k "i32)]} (let-mut [x n p (P 0i32 0i32) q (array-repeat Q 0i32)] "
         (str/join " " stmts)
         " (+% x (+% (. p :a) (+% (. p :b) (+% (aget q 0) (+% (aget q 1) (aget q 2))))))))")))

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

(defn nodes [e] (cons e (mapcat nodes (malm.emit/children e))))

(def ^:dynamic *opts*
  "verify-fn's options. Without folding, loops unroll 3 times: the
  generated programs nest loops of up to 17 iterations, which unrolled
  symbolically 40 times each did not fit in memory."
  {})

(def ^:dynamic *may-skip*
  "Whether Z3 may decline main. The seed corpus uses every form, some
  with no Z3 model (libm's exp, generics, allocation, try!); the
  generated programs use only forms it encodes, so a skip there is a bug."
  false)

(defn main-disagrees
  "nil when Z3's verdict on main matches the interpreter, else why.
  Folding computes most of a closed program outright; without it (half
  the trials) its paths, merges and loop cuts are symbolic."
  [text chk]
  (let [k (pinned text)
        entry (if k "go" "main")
        check (if k m/checked-library m/checked)
        want (if k (interp/call-fn chk entry [k]) (interp/run chk))]
    (when-not (= :uninit (:trap want))
      (let [z (if (:trap want)
                (smt/verify-fn chk entry *opts*)
                (smt/verify-fn (check (with-ensures text (:value want))) entry *opts*))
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
        (when-not ok
          {:main want :z3 (select-keys z [:status :replay :reason])})))))

(defn helper-disagrees
  "nil when Z3's verdict on f, which takes inputs, holds up: a
  counterexample's replay traps, and a proof meets no trap in random
  trials."
  [chk f]
  (let [z (smt/verify-fn chk (:name f) *opts*)]
    (when (and (#{:proved :counterexample} (:status z)) (some #(c/slice? (second %)) (:params f)))
      (props/reached! :helper-slice-param))
    (case (:status z)
      :counterexample (do (props/reached! :helper-counterexample)
                          (when-not (:trap (:replay z))
                            {:fn (:name f) :z3 (select-keys z [:args :replay])}))
      :proved (let [r (pbt/test-fn chk (:name f) {:trials 20 :solve-reach? false})]
                (props/reached! :helper-proved)
                (when-not (:pass? r) {:fn (:name f) :z3 :proved :pbt (:fail r)}))
      (:unknown :skipped) (do (props/reached! (keyword (str "helper-" (name (:status z))))) nil))))

(defn disagrees
  "nil when every verdict on text holds up, else what broke."
  [text]
  (let [chk (try ((if (pinned text) m/checked-library m/checked) text) (catch clojure.lang.ExceptionInfo _ nil))]
    (when chk
      (let [ns (mapcat (comp nodes :body) (:fns chk))]
        (props/reached! :set (some #(= :set (:op %)) ns))
        (props/reached! :slice (some #(#{:sget :subslice} (:op %)) ns)))
      (or (main-disagrees text chk)
          (first (keep #(when (and (seq (:params %)) (not= "go" (:name %))) (helper-disagrees chk %)) (:fns chk)))))))

(defn opts-for
  "verify-fn's options for a trial: unfolded, the diff test's programs
  unroll 3 times, and the write programs 3 (their loops of 4 and 6 are
  cut) or 8 (none is)."
  [fold kind long?]
  (cond fold {}
        (and (= kind :mut) long?) {:unroll 8}
        :else {:unroll 3}))

(def prop-verdicts
  (prop/for-all [fold gen/boolean
                 long? gen/boolean
                 [kind text] (gen/frequency [[2 (gen/tuple (gen/return :diff) g/gen-encodable-program)]
                                             [2 (gen/tuple (gen/return :float) gen-float-program)]
                                             [3 (gen/tuple (gen/return :mut) gen-mut-program)]])]
    (binding [smt/*fold* fold *opts* (opts-for fold kind long?)]
      (nil? (disagrees text)))))

(defn explain [fold long? [kind text]]
  (binding [smt/*fold* fold *opts* (opts-for fold kind long?)]
    (disagrees text)))

(def reach
  #{:main-proved :main-counterexample :agree-value :agree-overflow :agree-cast :agree-bounds
    :agree-float :agree-unfolded :agree-mut-unfolded :helper-counterexample :helper-proved :set :slice})

(defn corpus-ok?
  "The seed corpus agrees first and on every run."
  []
  (if-let [why (binding [*may-skip* true]
                (first (keep #(when-let [w (disagrees %)] (assoc w :program %)) corpus/programs)))]
    (do (println "FAIL Z3 verdicts on the seed corpus:" (pr-str why)) false)
    (do (println (str "ok   Z3 verdicts on the seed corpus: " (count corpus/programs) " programs")) true)))

(defn -main []
  (and (corpus-ok?)
       (props/check "Z3 verdicts agree with the interpreter" 50 prop-verdicts
                    :explain explain
                    :reach reach)))
