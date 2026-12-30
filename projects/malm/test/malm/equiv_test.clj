(ns malm.equiv-test
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.java.shell :as sh]
            [clojure.string :as str]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [malm.core :as m]
            [malm.equiv :as eq]
            [malm.interp :as interp]
            [malm.main :as main]
            [malm.props :as props]
            [malm.scratch]))

(def fails (atom []))

(defn- check! [label ok? detail]
  (when-not ok? (swap! fails conj (str "  " label ": " (pr-str detail)))))

(defn- tmp-file [name content]
  (let [f (str (System/getProperty "java.io.tmpdir") "/" name)]
    (spit f content)
    f))

(defn- run-main [& args]
  (let [o (java.io.StringWriter.)
        e (java.io.StringWriter.)
        c (binding [*out* o *err* e] (apply main/-main args))]
    [c (str o) (str e)]))

(def ^:private gen-scalar-case
  (gen/one-of
   [(gen/let [k (gen/choose 1 120)
              lo (gen/choose 10 100)
              span (gen/choose 1 40)
              op (gen/elements [:add-comm :xor-comm :range-wrap])
              samples (gen/vector (gen/choose 0 255) 8)]
      (let [hi (+ lo span)]
        {:kind :valid
         :old (case op
                :add-comm (str "(defn ^:total ^u8 f [^u8 x] (+% x " k "u8))")
                :xor-comm (str "(defn ^:total ^u8 f [^u8 x] (bit-xor x " k "u8))")
                :range-wrap (str "(defn ^:total ^u8 f [^u8 x] (if (and (>= x " lo "u8) (< x " hi "u8)) (+% x " k "u8) x))"))
         :new (case op
                :add-comm (str "(defn ^:total ^u8 f [^u8 x] (+% " k "u8 x))")
                :xor-comm (str "(defn ^:total ^u8 f [^u8 x] (bit-xor " k "u8 x))")
                :range-wrap (str "(defn ^:total ^u8 f [^u8 x] (if (< (-% x " lo "u8) " span "u8) (+% x " k "u8) x))"))
         :samples (mapv vector samples)}))

    (gen/let [lo (gen/choose 20 120)
              span (gen/choose 5 40)
              delta (gen/elements [-1 1 2])]
      (let [hi (+ lo span)]
        {:kind :value-bug
         :old (str "(defn ^:total ^u8 f [^u8 x] (if (and (>= x " lo "u8) (<= x " hi "u8)) (+% x 1u8) x))")
         :new (str "(defn ^:total ^u8 f [^u8 x] (if (and (>= x " lo "u8) (<= x " (+ hi delta) "u8)) (+% x 1u8) x))")}))

    (gen/let [k (gen/choose 1 120)]
      {:kind :trap-bug
       :old (str "(defn ^:total ^u8 f [^u8 x] (if (>= x " k "u8) (- x " k "u8) 0u8))")
       :new (str "(defn ^:total ^u8 f [^u8 x] (let [d (- x " k "u8)] (if (>= x " k "u8) d 0u8)))")})]))

(def ^:private gen-float-case
  (gen/let [ty (gen/elements ["f32" "f64"])
            bug? gen/boolean
            op (gen/elements [:add-zero :sub-neg-zero])]
    (if bug?
      {:kind :float-neg0
       :old (str "(defn ^:total ^" ty " f [^" ty " x] x)")
       :new (case op
              :add-zero (str "(defn ^:total ^" ty " f [^" ty " x] (+ x 0.0" ty "))")
              :sub-neg-zero (str "(defn ^:total ^" ty " f [^" ty " x] (- x -0.0" ty "))"))}
      {:kind :float-valid
       :old (str "(defn ^:total ^" ty " f [^" ty " x] (abs (abs x)))")
       :new (str "(defn ^:total ^" ty " f [^" ty " x] (abs x))")
       :samples [[-0.0] [0.0] [-1.5] [42.25] [Double/NaN]]})))

(def ^:private gen-mut-case
  (gen/let [bug? gen/boolean
            k (gen/choose 1 30)
            ret-k (gen/choose 0 15)]
    {:kind (if bug? :mut-bug :mut-valid)
     :old (str "(defstruct S [^u32 n ^bool hit] {:defaults {:n 0u32 :hit false}})\n"
               "(defn ^:total ^u32 f [^(&mut S) s ^u32 d] "
               "(if (= d 0u32) (set! (. s :hit) false) "
               "(do (set! (. s :n) (+% (. s :n) (*% d " k "u32))) (set! (. s :hit) true))) "
               ret-k "u32)")
     :new (if bug?
            (str "(defstruct S [^u32 n ^bool hit] {:defaults {:n 0u32 :hit false}})\n"
                 "(defn ^:total ^u32 f [^(&mut S) s ^u32 d] "
                 "(set! (. s :n) (+% (. s :n) (*% d " k "u32))) "
                 "(if (not= d 0u32) (set! (. s :hit) true) (. s :hit)) "
                 ret-k "u32)")
            (str "(defstruct S [^u32 n ^bool hit] {:defaults {:n 0u32 :hit false}})\n"
                 "(defn ^:total ^u32 f [^(&mut S) s ^u32 d] "
                 "(set! (. s :n) (+% (. s :n) (*% " k "u32 d))) "
                 "(set! (. s :hit) (not= d 0u32)) "
                 ret-k "u32)"))
     :samples [[{:n_1 0 :hit_2 true} 0] [{:n_1 3 :hit_2 false} 5]]}))

(def ^:private gen-contract-case
  (gen/one-of
   [(gen/let [cap (gen/choose 100 255)
              drop-kind (gen/elements [:ensures :total :opaque])]
      {:kind :drop-contract
       :old (case drop-kind
              :ensures (str "(defn ^:total ^u8 f [^u8 x] {:ensures {:ok (<= % " cap "u8)}} (min x " cap "u8))")
              :total (str "(defn ^:total ^u8 f [^u8 x] (min x " cap "u8))")
              :opaque (str "(defn ^:total ^:opaque ^u8 f [^u8 x] {:ensures {:ok (<= % " cap "u8)}} (min x " cap "u8))"))
       :new (case drop-kind
              :ensures (str "(defn ^:total ^u8 f [^u8 x] (min x " cap "u8))")
              :total (str "(defn ^u8 f [^u8 x] (min x " cap "u8))")
              :opaque (str "(defn ^:total ^u8 f [^u8 x] {:ensures {:ok (<= % " cap "u8)}} (min x " cap "u8))"))})

    (gen/let [lo (gen/choose 0 50)]
      {:kind :strengthen-requires
       :old "(defn ^:total ^u8 f [^u8 x] x)"
       :new (str "(defn ^:total ^u8 f [^u8 x] {:requires {:gt (> x " lo "u8)}} x)")})]))

(def ^:private gen-equiv-bundle
  "Bundle one scalar, float, &mut, and contract case per trial so every :reach
   category has >99.9% hit probability within the fast gate's trial count."
  (gen/tuple gen-scalar-case gen-float-case gen-mut-case gen-contract-case))

(defn- check-case! [{:keys [kind old new samples]}]
  (let [r (eq/prove-equiv old "f" new "f" {:rlimit 5000000})]
    (case kind
      (:valid :float-valid)
      (let [c-old (m/checked-library old ".")
            c-new (m/checked-library new ".")
            agree? (every? (fn [args]
                             (eq/vals-bit-equal?
                              (interp/call-fn-with-refs c-old "f" args)
                              (interp/call-fn-with-refs c-new "f" args)))
                           samples)]
        (props/reached! (if (= kind :float-valid) :proved-float :proved-univ) (= :proved (:status r)))
        (and (= :proved (:status r))
             (= :universal (:proof-scope r))
             (true? (:unconditional? r))
             agree?))

      :mut-valid
      (do
        (props/reached! :proved-mut (= :proved (:status r)))
        (and (= :proved (:status r))
             (= :universal (:proof-scope r))
             (true? (:unconditional? r))))

      :value-bug
      (do
        (props/reached! :ce-value (= :value-mismatch (:kind r)))
        (and (= :counterexample (:status r))
             (= :value-mismatch (:kind r))
             (false? (:unconditional? r))
             (not (eq/vals-bit-equal? (:value (:old-replay r)) (:value (:new-replay r))))))

      :trap-bug
      (do
        (props/reached! :ce-trap (= :new-trap (:kind r)))
        (and (= :counterexample (:status r))
             (= :new-trap (:kind r))
             (false? (:unconditional? r))
             (not (contains? (:old-replay r) :trap))
             (contains? (:new-replay r) :trap)))

      :float-neg0
      (do
        (props/reached! :ce-float-neg0 (= :value-mismatch (:kind r)))
        (and (= :counterexample (:status r))
             (= :value-mismatch (:kind r))
             (false? (:unconditional? r))
             (not (eq/vals-bit-equal? (:value (:old-replay r)) (:value (:new-replay r))))))

      :mut-bug
      (do
        (props/reached! :ce-mut (= :mut-state-mismatch (:kind r)))
        (and (= :counterexample (:status r))
             (= :mut-state-mismatch (:kind r))
             (false? (:unconditional? r))
             (eq/vals-bit-equal? (:value (:old-replay r)) (:value (:new-replay r)))
             (not (eq/vals-bit-equal? (:refs (:old-replay r)) (:refs (:new-replay r))))))

      :drop-contract
      (let [r-allow (eq/prove-equiv old "f" new "f" {:rlimit 5000000 :allow-contract-drop true})]
        (props/reached! :cv-drop (= :contract-violation (:status r)))
        (and (= :contract-violation (:status r))
             (= :contract-dropped (:verdict r))
             (false? (:unconditional? r))
             (= :proved (:status r-allow))
             (= :contract-dropped (:proof-scope r-allow))
             (false? (:unconditional? r-allow))))

      :strengthen-requires
      (let [r-allow (eq/prove-equiv old "f" new "f" {:rlimit 5000000 :allow-contract-drop true})]
        (props/reached! :cv-requires (= :precondition-strengthened (:verdict r)))
        (and (= :contract-violation (:status r))
             (= :precondition-strengthened (:verdict r))
             (false? (:unconditional? r))
             (= :precondition (:trap (:new-replay r)))
             (= :proved (:status r-allow))
             (= :contract-dropped (:proof-scope r-allow))
             (false? (:unconditional? r-allow)))))))

(defn test-pbt-equiv-invariants []
  (props/check
   "equiv differential & contract invariants"
   22
   (prop/for-all [bundle gen-equiv-bundle]
     (every? check-case! bundle))
   :reach #{:proved-univ :proved-float :proved-mut :ce-value :ce-trap :ce-float-neg0 :ce-mut :cv-drop :cv-requires}))

(defn test-planted-bugs-and-scopes []
  (let [fuzzy-src (slurp "lib/alg/fuzzy_core.malm")
        dirty-src (slurp "lib/alg/dirty_clip.malm")
        clip-src  (slurp "examples/segel_clip.malm")

        ;; Overflow & off-by-one bugs against real lib/alg/ and examples/ kernels
        r-obo (eq/prove-equiv fuzzy-src "ascii-lower"
                              "(defn ^:total ^u8 ascii-lower [^u8 c] (if (and (>= c 65u8) (< c 90u8)) (+ c 32u8) c))"
                              "ascii-lower")
        r-uf  (eq/prove-equiv fuzzy-src "ascii-lower"
                              "(defn ^:total ^u8 ascii-lower [^u8 c] (let [d (- c 65u8)] (if (< d 26u8) (bit-or c 32u8) c)))"
                              "ascii-lower")
        r-sh  (eq/prove-equiv dirty-src "dirty-slot-needs-row"
                              "(defstruct DirtySlots [^u64 s0 ^u64 s1 ^u64 s2 ^bool all0 ^bool all1 ^bool all2]
                                 {:defaults {:s0 0u64 :s1 0u64 :s2 0u64 :all0 true :all1 true :all2 true}})
                               (defn ^:total ^bool dirty-slot-needs-row [^DirtySlots d ^u8 slot ^usize row]
                                 (let [all (if (= slot 0u8) (. d :all0) (if (= slot 1u8) (. d :all1) (. d :all2)))
                                       mask (if (= slot 0u8) (. d :s0) (if (= slot 1u8) (. d :s1) (. d :s2)))]
                                   (if all true (not= (bit-and mask (shl 1u64 (as u64 row))) 0u64))))"
                              "dirty-slot-needs-row")
        r-box-ovf
        (eq/prove-equiv clip-src "box-intersect"
                        "(defstruct Box [^i32 x ^i32 y ^i32 w ^i32 h] {:defaults {:x 0 :y 0 :w 0 :h 0}})
                         (defn ^:total ^Box box-intersect [^Box a ^Box b]
                           {:ensures {:non-neg (and (>= (. % :w) 0) (>= (. % :h) 0))
                                      :within-a (if (> (. % :w) 0) (>= (. % :x) (. a :x)) true)}}
                           (let [x0 (max (. a :x) (. b :x))
                                 y0 (max (. a :y) (. b :y))
                                 x1 (min (+% (. a :x) (. a :w)) (+% (. b :x) (. b :w)))
                                 y1 (min (+% (. a :y) (. a :h)) (+% (. b :y) (. b :h)))]
                             (Box x0 y0 (max 0i32 (-% x1 x0)) (max 0i32 (-% y1 y0)))))"
                        "box-intersect" {:allow-contract-drop true})

        ;; Float -0.0 caught and NaN == NaN proved universal
        r-neg0 (eq/prove-equiv "(defn ^:total ^f32 f [^f32 x] x)" "f"
                               "(defn ^:total ^f32 f [^f32 x] (+ x 0.0f32))" "f")
        r-nan  (eq/prove-equiv "(defn ^:total ^f32 f [^f32 x] (abs (abs x)))" "f"
                               "(defn ^:total ^f32 f [^f32 x] (abs x))" "f")

        ;; &mut divergence + valid refactor across different struct declaration orders (different fz suffixes)
        mut-old "(defconst ^u32 PAD 1u32)
                 (defstruct Dummy [^i32 z])
                 (defstruct Counter [^u32 n ^bool hit] {:defaults {:n 0u32 :hit false}})
                 (defn ^:total ^u32 bump [^(&mut Counter) c ^u32 d]
                   (if (= d 0u32)
                     (set! (. c :hit) false)
                     (do (set! (. c :n) (+% (. c :n) d))
                         (set! (. c :hit) true)))
                   0u32)"
        mut-bug "(defstruct Counter [^u32 n ^bool hit] {:defaults {:n 0u32 :hit false}})
                 (defn ^:total ^u32 bump [^(&mut Counter) c ^u32 d]
                   (set! (. c :n) (+% (. c :n) d))
                   (if (not= d 0u32) (set! (. c :hit) true) (. c :hit))
                   0u32)"
        mut-opt "(defstruct Counter [^u32 n ^bool hit] {:defaults {:n 0u32 :hit false}})
                 (defn ^:total ^u32 bump [^(&mut Counter) c ^u32 d]
                   (set! (. c :n) (+% (. c :n) d))
                   (set! (. c :hit) (not= d 0u32))
                   0u32)"
        r-mut-bug (eq/prove-equiv mut-old "bump" mut-bug "bump")
        r-mut-opt (eq/prove-equiv mut-old "bump" mut-opt "bump")

        ;; Contract drop (^:opaque, ^:total, :ensures) + semantically equivalent :requires
        opaque-old "(defstruct Box [^i32 x ^i32 y ^i32 w ^i32 h])
                    (defn ^:total ^:opaque ^bool box-empty [^Box b]
                      {:ensures {:def (= % (or (<= (. b :w) 0) (<= (. b :h) 0)))}}
                      (or (<= (. b :w) 0) (<= (. b :h) 0)))"
        opaque-drop "(defstruct Box [^i32 x ^i32 y ^i32 w ^i32 h])
                     (defn ^bool box-empty [^Box b]
                       (<= (min (. b :w) (. b :h)) 0i32))"
        r-cdrop (eq/prove-equiv opaque-old "box-empty" opaque-drop "box-empty")
        r-req-eq (eq/prove-equiv "(defn ^:total ^u8 f [^u8 x] {:requires [(>= x 1u8)]} (- x 1u8))" "f"
                                 "(defn ^:total ^u8 f [^u8 x] {:requires [(> x 0u8)]} (- x 1u8))" "f")

        ;; :strict vs :refine on trapping old-fn
        trap-a "(defn ^u8 inc1 [^u8 x] (+ x 1u8))"
        trap-b "(defn ^u8 inc1 [^u8 x] (+ 1u8 x))"
        r-refine (eq/prove-equiv trap-a "inc1" trap-b "inc1" {:mode :refine})
        r-strict (eq/prove-equiv trap-a "inc1" trap-b "inc1" {:mode :strict})

        ;; Opaque callee assumption honesty (:assumed, NEVER :universal), including
        ;; opaque calls inside :requires and parameter struct :invariant, plus
        ;; traps inside old :requires under --mode strict.
        caller-src "(defstruct Box [^i32 w ^i32 h])
                    (defn ^:total ^:opaque ^bool box-empty [^Box b]
                      {:ensures {:def (= % (or (<= (. b :w) 0) (<= (. b :h) 0)))}}
                      (or (<= (. b :w) 0) (<= (. b :h) 0)))
                    (defn ^:total ^bool non-empty [^Box b] (not (box-empty b)))"
        r-assumed (eq/prove-equiv caller-src "non-empty" caller-src "non-empty")

        r-req-opaque
        (eq/prove-equiv
         "(defn ^:total ^:opaque ^bool is-ok [^u8 x] {:ensures [(= % false)]} (> x 0u8))
          (defn ^:total ^u8 f [^u8 x] {:requires [(is-ok x)]} x)"
         "f"
         "(defn ^:total ^u8 f [^u8 x] 99u8)"
         "f")

        r-inv-opaque
        (eq/prove-equiv
         "(defn ^:total ^:opaque ^bool valid-x [^i32 x] {:ensures [(= % false)]} (> x 0i32))
          (defstruct S [^i32 x] {:invariant [(valid-x x)]})
          (defn ^:total ^i32 f [^S s] (. s :x))"
         "f"
         "(defn ^:total ^:opaque ^bool valid-x [^i32 x] {:ensures [(= % false)]} (> x 0i32))
          (defstruct S [^i32 x] {:invariant [(valid-x x)]})
          (defn ^:total ^i32 f [^S s] 0i32)"
         "f")

        r-req-strict-trap
        (eq/prove-equiv
         "(defn ^u8 f [^u8 x] {:requires [(> (+ x 1u8) 0u8)]} x)" "f"
         "(defn ^u8 f [^u8 x] x)" "f"
         {:mode :strict})

        ;; Bounded-slice blindspot honesty (:bounded-slice-4, :unconditional? false)
        slice-old "(defn ^:total ^bool has-zero [^(slice u8) xs]
                     (let [n (len xs)]
                       (loop [^usize i 0usize] {:variant (- n i)}
                         (if (= i n) false
                           (if (= (aget xs i) 0u8) true (recur (+ i 1usize)))))))"
        slice-blindspot "(defn ^:total ^bool has-zero [^(slice u8) xs]
                           (let [n (len xs)]
                             (if (> n 100usize) false
                               (loop [^usize i 0usize] {:variant (- n i)}
                                 (if (= i n) false
                                   (if (= (aget xs i) 0u8) true (recur (+ i 1usize))))))))"
        r-slice (eq/prove-equiv slice-old "has-zero" slice-blindspot "has-zero" {:slice-max 4 :unroll 6})

        ;; Unbounded loop without :max/:invariant -> :unknown :loop-cap-exceeded
        unb-a "(defn ^u64 sum-n [^u64 n] (loop [^u64 i 0u64 ^u64 s 0u64] (if (< i n) (recur (+% i 1u64) (+% s i)) s)))"
        r-unb (eq/prove-equiv unb-a "sum-n" unb-a "sum-n" {:unroll 4 :rlimit 2000000})

        ;; Valid refactors on real lib/alg/ kernels
        r-valid-lower
        (eq/prove-equiv fuzzy-src "ascii-lower"
                        "(defn ^:total ^u8 ascii-lower [^u8 c]
                           (let [d (as u16 (-% c 65u8))
                                 mask (bit-and (shr (-% d 26u16) 10u16) 32u16)]
                             (bit-or c (trunc u8 mask))))"
                        "ascii-lower")
        r-valid-dirty
        (eq/prove-equiv dirty-src "dirty-slot-needs-row"
                        "(defstruct DirtySlots [^u64 s0 ^u64 s1 ^u64 s2 ^bool all0 ^bool all1 ^bool all2]
                           {:defaults {:s0 0u64 :s1 0u64 :s2 0u64 :all0 true :all1 true :all2 true}})
                         (defn ^:total ^bool dirty-slot-needs-row [^DirtySlots d ^u8 slot ^usize row]
                           (if (>= row 64usize)
                             true
                             (let [all (if (= slot 0u8) (. d :all0) (if (= slot 1u8) (. d :all1) (. d :all2)))]
                               (if all
                                 true
                                 (let [mask (if (= slot 0u8) (. d :s0) (if (= slot 1u8) (. d :s1) (. d :s2)))]
                                   (not= (bit-and (shr mask (as u64 row)) 1u64) 0u64))))))"
                        "dirty-slot-needs-row")]

    (check! "ascii-lower off-by-one caught at c=90"
            (and (= :counterexample (:status r-obo)) (= {"c" 90} (:args r-obo))) r-obo)
    (check! "ascii-lower underflow trap caught"
            (and (= :counterexample (:status r-uf)) (= :new-trap (:kind r-uf)) (= :overflow (:trap (:new-replay r-uf)))) r-uf)
    (check! "dirty-slot-needs-row shift OOB caught"
            (and (= :counterexample (:status r-sh)) (= :new-trap (:kind r-sh))) r-sh)
    (check! "box-intersect i32 overflow caught"
            (= :counterexample (:status r-box-ovf)) r-box-ovf)
    (check! "float -0.0 caught as value-mismatch"
            (and (= :counterexample (:status r-neg0))
                 (= :value-mismatch (:kind r-neg0))
                 (= (Double/doubleToRawLongBits -0.0) (Double/doubleToRawLongBits (double (get (:args r-neg0) "x")))))
            r-neg0)
    (check! "float NaN-preserving abs refactor proved :universal"
            (and (= :proved (:status r-nan)) (= :universal (:proof-scope r-nan)) (true? (:unconditional? r-nan)))
            r-nan)
    (check! "&mut divergence caught across mismatched struct fz order"
            (and (= :counterexample (:status r-mut-bug)) (= :mut-state-mismatch (:kind r-mut-bug))) r-mut-bug)
    (check! "&mut valid refactor proved :universal across mismatched struct fz order"
            (and (= :proved (:status r-mut-opt)) (= :universal (:proof-scope r-mut-opt)) (true? (:unconditional? r-mut-opt)))
            r-mut-opt)
    (check! "dropped ^:opaque/^:total/:ensures rejected with :contract-violation"
            (and (= :contract-violation (:status r-cdrop))
                 (= #{:opaque-flag-dropped :total-flag-dropped :ensures-dropped} (set (map :kind (:drops r-cdrop)))))
            r-cdrop)
    (check! "semantically equivalent :requires proves :universal"
            (and (= :proved (:status r-req-eq)) (= :universal (:proof-scope r-req-eq)) (true? (:unconditional? r-req-eq)))
            r-req-eq)
    (check! ":refine allows old-fn trap; :strict catches :old-trap"
            (and (= :proved (:status r-refine)) (= :universal (:proof-scope r-refine))
                 (= :counterexample (:status r-strict)) (= :old-trap (:kind r-strict)) (= {"x" 255} (:args r-strict)))
            [r-refine r-strict])
    (check! "opaque callee classifies as :assumed and NOT :universal"
            (and (= :proved (:status r-assumed)) (= :assumed (:proof-scope r-assumed))
                 (false? (:unconditional? r-assumed)) (seq (:assumptions r-assumed)))
            r-assumed)
    (check! "opaque call inside :requires classifies as :assumed and NOT :universal"
            (and (= :proved (:status r-req-opaque)) (= :assumed (:proof-scope r-req-opaque))
                 (false? (:unconditional? r-req-opaque)) (seq (:assumptions r-req-opaque)))
            r-req-opaque)
    (check! "opaque call inside parameter struct :invariant classifies as :assumed and NOT :universal"
            (and (= :proved (:status r-inv-opaque)) (= :assumed (:proof-scope r-inv-opaque))
                 (false? (:unconditional? r-inv-opaque)) (seq (:assumptions r-inv-opaque)))
            r-inv-opaque)
    (check! "trap inside old :requires caught in :strict mode"
            (and (= :counterexample (:status r-req-strict-trap))
                 (= :old-trap (:kind r-req-strict-trap))
                 (= {"x" 255} (:args r-req-strict-trap)))
            r-req-strict-trap)
    (check! "bounded-slice blindspot never claims :universal"
            (and (= :proved (:status r-slice)) (= :bounded-slice-4 (:proof-scope r-slice))
                 (false? (:unconditional? r-slice)))
            r-slice)
    (check! "unbounded loop without :max/:invariant returns :unknown :loop-cap-exceeded"
            (and (= :unknown (:status r-unb)) (= :loop-cap-exceeded (:verdict r-unb))
                 (false? (:unconditional? r-unb)))
            r-unb)
    (check! "valid branchless ascii-lower refactor proved :universal"
            (and (= :proved (:status r-valid-lower)) (= :universal (:proof-scope r-valid-lower))
                 (true? (:unconditional? r-valid-lower)))
            r-valid-lower)
    (check! "valid dirty-slot-needs-row shr refactor proved :universal"
            (and (= :proved (:status r-valid-dirty)) (= :universal (:proof-scope r-valid-dirty))
                 (true? (:unconditional? r-valid-dirty)))
            r-valid-dirty)))

(defn test-cli-boundary []
  (let [old-f (tmp-file "equiv-old.malm"
                        "(defn ^:total ^u8 f [^u8 x] {:ensures {:ok (<= % 255u8)}} (if (and (>= x 65u8) (<= x 90u8)) (+ x 32u8) x))")
        good-f (tmp-file "equiv-good.malm"
                         "(defn ^:total ^u8 f [^u8 x] {:ensures {:ok (<= % 255u8)}} (if (< (-% x 65u8) 26u8) (bit-or x 32u8) x))")
        bug-f (tmp-file "equiv-bug.malm"
                        "(defn ^:total ^u8 f [^u8 x] {:ensures {:ok (<= % 255u8)}} (if (and (>= x 65u8) (< x 90u8)) (+ x 32u8) x))")
        drop-f (tmp-file "equiv-drop.malm"
                         "(defn ^:total ^u8 f [^u8 x] (if (< (-% x 65u8) 26u8) (bit-or x 32u8) x))")
        smt-out (str (System/getProperty "java.io.tmpdir") "/equiv-dump.smt2")

        [c-ok o-ok] (run-main "equiv" old-f "f" good-f "f" "--edn")
        d-ok (edn/read-string o-ok)
        [c-ce o-ce] (run-main "equiv" old-f "f" bug-f "f" "--edn")
        d-ce (edn/read-string o-ce)
        [c-cv o-cv] (run-main "equiv" old-f "f" drop-f "f" "--edn")
        d-cv (edn/read-string o-cv)
        [c-allow o-allow] (run-main "equiv" old-f "f" drop-f "f" "--allow-contract-drop" "--edn")
        d-allow (edn/read-string o-allow)
        [c-dump-bare o-dump-bare] (run-main "equiv" old-f "f" good-f "f" "--dump-smt" "--edn")
        d-dump-bare (edn/read-string o-dump-bare)
        [c-dump-file o-dump-file] (run-main "equiv" old-f "f" good-f "f" "--dump-smt" smt-out "--rlimit" "5000000" "--mode" "strict")
        [c-miss _ e-miss] (run-main "equiv" "/nonexistent/old.malm" "f" good-f "f")
        sub (sh/sh (.getAbsolutePath (java.io.File. "bin/malm")) "equiv" old-f "f" good-f "f" "--edn")]

    (check! "CLI proved -> exit 0, :universal, :unconditional? true"
            (and (= 0 c-ok) (= :proved (:status d-ok)) (= :universal (:proof-scope d-ok)) (true? (:unconditional? d-ok)))
            [c-ok d-ok])
    (check! "CLI counterexample -> exit 1"
            (and (= 1 c-ce) (= :counterexample (:status d-ce)) (= {"x" 90} (:args d-ce)))
            [c-ce d-ce])
    (check! "CLI contract-violation -> exit 3"
            (and (= 3 c-cv) (= :contract-violation (:status d-cv)))
            [c-cv d-cv])
    (check! "CLI --allow-contract-drop -> exit 0, :contract-dropped, not unconditional"
            (and (= 0 c-allow) (= :proved (:status d-allow)) (= :contract-dropped (:proof-scope d-allow))
                 (false? (:unconditional? d-allow)))
            [c-allow d-allow])
    (check! "CLI bare --dump-smt includes SMT-LIB2 script"
            (and (= 0 c-dump-bare) (string? (:smt d-dump-bare)) (str/includes? (:smt d-dump-bare) "(check-sat)"))
            [c-dump-bare (keys d-dump-bare)])
    (check! "CLI --dump-smt PATH writes SMT-LIB2 script and honors --mode strict --rlimit"
            (and (= 0 c-dump-file) (str/includes? o-dump-file "PROVED-UNIV")
                 (fs/regular-file? smt-out) (str/includes? (slurp smt-out) "(check-sat)"))
            [c-dump-file o-dump-file])
    (check! "CLI missing file -> exit 2 with error message"
            (and (= 2 c-miss) (str/includes? e-miss "file not found"))
            [c-miss e-miss])
    (check! "bin/malm equiv subprocess end-to-end"
            (and (= 0 (:exit sub)) (= :proved (:status (edn/read-string (:out sub)))))
            sub)))

(defn -main []
  (reset! fails [])
  (let [pbt-ok? (test-pbt-equiv-invariants)]
    (test-planted-bugs-and-scopes)
    (test-cli-boundary)
    (if (and pbt-ok? (empty? @fails))
      (do (println "ok   equiv: PBT differential invariants, planted bugs, contract/scope safety, CLI boundary")
          true)
      (do (println "FAIL equiv:")
          (run! println @fails)
          false))))
