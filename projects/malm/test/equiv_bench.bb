#!/usr/bin/env snabb
(ns equiv-bench
  "Repeatable measurement harness for `malm equiv`:
   1. Planted-bug, valid-refactor, and scope-honesty suite (bug-catch rate,
      false-positive rate, and misclassified :universal count).
   2. Real-library coverage and CI latency sweep across all functions in
      projects/malm/lib/ (separating pure scalar/struct/array functions from
      slice-parameterized functions), reporting scope counts plus p50/p95
      wall-clock ms and Z3 rlimit.

   Usage:
     snabb projects/malm/test/equiv_bench.bb [--rlimit N] [--edn] [--out PATH]"
  (:require [babashka.classpath :as cp]
            [babashka.fs :as fs]
            [clojure.string :as str]))

(def malm-root
  (if (fs/directory? "lib")
    (str (fs/absolutize "."))
    (str (fs/parent (fs/parent (fs/real-path *file*))))))

(cp/add-classpath (str malm-root "/src"))

(require '[malm.check :as c]
         '[malm.core :as m]
         '[malm.equiv :as eq])

(defn- percentile [xs p]
  (let [s (vec (sort xs))
        n (count s)]
    (if (zero? n)
      nil
      (let [idx (min (dec n) (max 0 (long (Math/floor (* p (dec n))))))]
        (nth s idx)))))

(defn- summarize-nums [xs]
  (let [vs (vec (remove nil? xs))]
    (if (empty? vs)
      {:count 0}
      {:count (count vs)
       :min (apply min vs)
       :p50 (percentile vs 0.50)
       :p95 (percentile vs 0.95)
       :max (apply max vs)
       :sum (reduce + 0.0 vs)})))

(defn- ascii-class-val [c]
  (cond
    (or (= c 32) (= c 9) (= c 10) (= c 13)) 0
    (and (>= c 97) (<= c 122)) 2
    (and (>= c 65) (<= c 90)) 3
    (and (>= c 48) (<= c 57)) 4
    :else 1))

(defn- lut-literals [n]
  (str/join " " (map #(str (ascii-class-val %) "u8") (range n))))

(def ^:private clip-box-empty-ensures
  "{:ensures {:def (= % (or (<= (. b :w) 0) (<= (. b :h) 0)))}}")

(def ^:private clip-box-intersect-ensures
  "{:ensures {:non-neg (and (>= (. % :w) 0) (>= (. % :h) 0))
             :empty-when-a-empty (if (or (<= (. a :w) 0) (<= (. a :h) 0)) (or (= (. % :w) 0) (= (. % :h) 0)) true)
             :empty-when-b-empty (if (or (<= (. b :w) 0) (<= (. b :h) 0)) (or (= (. % :w) 0) (= (. % :h) 0)) true)
             :within-a-x (if (and (> (. % :w) 0) (> (. % :h) 0))
                           (and (>= (. % :x) (. a :x))
                                (<= (+ (as i64 (. % :x)) (as i64 (. % :w)))
                                    (+ (as i64 (. a :x)) (as i64 (. a :w)))))
                           true)
             :within-a-y (if (and (> (. % :w) 0) (> (. % :h) 0))
                           (and (>= (. % :y) (. a :y))
                                (<= (+ (as i64 (. % :y)) (as i64 (. % :h)))
                                    (+ (as i64 (. a :y)) (as i64 (. a :h)))))
                           true)}}")

(def ^:private clip-base-src
  (str "(defstruct Box [^i32 x ^i32 y ^i32 w ^i32 h]
          {:defaults {:x 0 :y 0 :w 0 :h 0}})
        (defn ^:total ^:opaque ^bool box-empty [^Box b]
          " clip-box-empty-ensures "
          (or (<= (. b :w) 0) (<= (. b :h) 0)))
        (defn ^:total ^:opaque ^Box box-intersect [^Box a ^Box b]
          " clip-box-intersect-ensures "
          (let [x0 (max (. a :x) (. b :x))
                y0 (max (. a :y) (. b :y))
                x1 (min (+ (as i64 (. a :x)) (as i64 (. a :w)))
                        (+ (as i64 (. b :x)) (as i64 (. b :w))))
                y1 (min (+ (as i64 (. a :y)) (as i64 (. a :h)))
                        (+ (as i64 (. b :y)) (as i64 (. b :h))))
                w64 (max 0i64 (- x1 (as i64 x0)))
                h64 (max 0i64 (- y1 (as i64 y0)))
                w (if (> w64 2147483647i64) 2147483647i32 (as i32 w64))
                h (if (> h64 2147483647i64) 2147483647i32 (as i32 h64))]
            (Box x0 y0 w h)))
        (defn ^:total ^bool box-contains [^Box a ^Box b]
          (or (box-empty b)
              (and (<= (. a :x) (. b :x))
                   (<= (. a :y) (. b :y))
                   (>= (+ (as i64 (. a :x)) (as i64 (. a :w)))
                       (+ (as i64 (. b :x)) (as i64 (. b :w))))
                   (>= (+ (as i64 (. a :y)) (as i64 (. a :h)))
                       (+ (as i64 (. b :y)) (as i64 (. b :h)))))))"))

(def ^:private fuzzy-base-src
  "(defconst ^u8 CLS-WHITE 0u8)
   (defconst ^u8 CLS-DELIM 1u8)
   (defconst ^u8 CLS-LOWER 2u8)
   (defconst ^u8 CLS-UPPER 3u8)
   (defconst ^u8 CLS-DIGIT 4u8)
   (defn ^:total ^u8 ascii-lower [^u8 c]
     (if (and (>= c 65u8) (<= c 90u8)) (+ c 32u8) c))
   (defn ^:total ^u8 ascii-class [^u8 c]
     {:ensures {:valid (<= % CLS-DIGIT)}}
     (if (or (= c 32u8) (= c 9u8) (= c 10u8) (= c 13u8))
       CLS-WHITE
       (if (and (>= c 97u8) (<= c 122u8))
         CLS-LOWER
         (if (and (>= c 65u8) (<= c 90u8))
           CLS-UPPER
           (if (and (>= c 48u8) (<= c 57u8))
             CLS-DIGIT
             CLS-DELIM)))))
   (defn ^:total ^i32 boundary-bonus [^u8 prev-cls ^u8 cur-cls]
     {:ensures {:bounded (and (>= % 0i32) (<= % 10i32))}}
     (if (= prev-cls CLS-WHITE)
       10i32
       (if (= prev-cls CLS-DELIM)
         8i32
         (if (and (= prev-cls CLS-LOWER) (= cur-cls CLS-UPPER))
           6i32
           (if (and (not= prev-cls CLS-DIGIT) (= cur-cls CLS-DIGIT))
             5i32
             0i32)))))")

(def ^:private fuzzy-bounded-src
  (str fuzzy-base-src "
   (defn ^:total ^bool is-subseq-ci [^(slice u8) needle ^(slice u8) hay]
     (let [nlen (len needle) hlen (len hay)]
       (if (= nlen 0usize) true
         (if (> nlen hlen) false
           (loop [^usize ni 0usize ^usize hi 0usize] {:variant (- hlen hi)}
             (if (or (= ni nlen) (= hi hlen))
               (= ni nlen)
               (if (= (ascii-lower (aget needle ni)) (ascii-lower (aget hay hi)))
                 (recur (+ ni 1usize) (+ hi 1usize))
                 (recur ni (+ hi 1usize)))))))))
   (defn ^:total ^(? i32) score-subseq-ci [^(slice u8) needle ^(slice u8) hay]
     (let [nlen (len needle) hlen (len hay)]
       (if (= nlen 0usize) (some 0i32)
         (if (> nlen hlen) nil
           (loop [^usize ni 0usize ^usize hi 0usize ^usize prev-hi hlen ^i32 score 0i32]
             {:variant (- hlen hi)}
             (if (= ni nlen) (some score)
               (if (= hi hlen) nil
                 (let [raw-h (aget hay hi)]
                   (if (= (ascii-lower (aget needle ni)) (ascii-lower raw-h))
                     (let [cur-cls (ascii-class raw-h)
                           prev-cls (if (= hi 0usize) CLS-WHITE (ascii-class (aget hay (- hi 1usize))))
                           b (boundary-bonus prev-cls cur-cls)
                           consec (if (and (< prev-hi hlen) (= hi (+ prev-hi 1usize))) 12i32 0i32)
                           gap (if (and (< prev-hi hlen) (> hi (+ prev-hi 1usize)))
                                 (let [g (- hi (+ prev-hi 1usize))
                                       g32 (if (> g 1000usize) 1000i32 (as i32 g))]
                                   (+ 3i32 (* (- g32 1i32) 1i32)))
                                 0i32)
                           next-score (-% (+% score (+ 16i32 (+ b consec))) gap)]
                       (recur (+ ni 1usize) (+ hi 1usize) hi next-score))
                     (recur ni (+ hi 1usize) prev-hi score))))))))))"))

(defn- build-suite []
  (let [dirty-src (slurp (str malm-root "/lib/alg/dirty_clip.malm"))
        mut-old "(defstruct Counter [^u32 n ^bool hit] {:defaults {:n 0u32 :hit false}})
                 (defn ^:total ^u32 bump [^(&mut Counter) c ^u32 d]
                   (if (= d 0u32)
                     (set! (. c :hit) false)
                     (do (set! (. c :n) (+% (. c :n) d))
                         (set! (. c :hit) true)))
                   0u32)"]
    [;; Planted bugs, contract violations, float -0.0, &mut divergence, :strict trap
     {:id :bug-lower-obo :cat :planted-bug :expect :counterexample
      :old fuzzy-base-src :old-fn "ascii-lower"
      :new "(defn ^:total ^u8 ascii-lower [^u8 c] (if (and (>= c 65u8) (< c 90u8)) (+ c 32u8) c))"
      :new-fn "ascii-lower"}
     {:id :bug-lower-underflow :cat :planted-bug :expect :counterexample
      :old fuzzy-base-src :old-fn "ascii-lower"
      :new "(defn ^:total ^u8 ascii-lower [^u8 c] (let [d (- c 65u8)] (if (< d 26u8) (bit-or c 32u8) c)))"
      :new-fn "ascii-lower"}
     {:id :bug-class-cr :cat :planted-bug :expect :counterexample
      :old fuzzy-base-src :old-fn "ascii-class"
      :new "(defconst ^u8 CLS-WHITE 0u8) (defconst ^u8 CLS-DELIM 1u8) (defconst ^u8 CLS-LOWER 2u8) (defconst ^u8 CLS-UPPER 3u8) (defconst ^u8 CLS-DIGIT 4u8)
            (defconst ^u64 WS-MASK-BUG 4294968832u64)
            (defn ^:total ^u8 ascii-class [^u8 c]
              {:ensures {:valid (<= % CLS-DIGIT)}}
              (if (and (< c 64u8) (not= (bit-and (shr WS-MASK-BUG (as u64 c)) 1u64) 0u64))
                CLS-WHITE
                (if (< (-% c 97u8) 26u8) CLS-LOWER
                  (if (< (-% c 65u8) 26u8) CLS-UPPER
                    (if (< (-% c 48u8) 10u8) CLS-DIGIT CLS-DELIM)))))"
      :new-fn "ascii-class"}
     {:id :bug-bonus-prec :cat :planted-bug :expect :counterexample
      :old fuzzy-base-src :old-fn "boundary-bonus"
      :new "(defconst ^u8 CLS-WHITE 0u8) (defconst ^u8 CLS-DELIM 1u8) (defconst ^u8 CLS-LOWER 2u8) (defconst ^u8 CLS-UPPER 3u8) (defconst ^u8 CLS-DIGIT 4u8)
            (defn ^:total ^i32 boundary-bonus [^u8 prev-cls ^u8 cur-cls]
              {:ensures {:bounded (and (>= % 0i32) (<= % 10i32))}}
              (if (and (not= prev-cls CLS-DIGIT) (= cur-cls CLS-DIGIT)) 5i32
                (if (= prev-cls CLS-WHITE) 10i32
                  (if (= prev-cls CLS-DELIM) 8i32
                    (if (and (= prev-cls CLS-LOWER) (= cur-cls CLS-UPPER)) 6i32 0i32)))))"
      :new-fn "boundary-bonus"}
     {:id :bug-bonus-lut-oob :cat :planted-bug :expect :counterexample
      :old fuzzy-base-src :old-fn "boundary-bonus"
      :new "(defarray BonusLut25 25 i32)
            (defn ^:total ^i32 boundary-bonus [^u8 prev-cls ^u8 cur-cls]
              {:ensures {:bounded (and (>= % 0i32) (<= % 10i32))}}
              (let [tbl (array BonusLut25
                               10i32 10i32 10i32 10i32 10i32
                               8i32  8i32  8i32  8i32  8i32
                               0i32  0i32  0i32  6i32  5i32
                               0i32  0i32  0i32  0i32  5i32
                               0i32  0i32  0i32  0i32  0i32)]
                (aget tbl (+ (* (as usize prev-cls) 5usize) (as usize cur-cls)))))"
      :new-fn "boundary-bonus"}
     {:id :bug-box-empty-wrap :cat :planted-bug :expect :counterexample
      :old clip-base-src :old-fn "box-empty"
      :new (str "(defstruct Box [^i32 x ^i32 y ^i32 w ^i32 h] {:defaults {:x 0 :y 0 :w 0 :h 0}})
                 (defn ^:total ^:opaque ^bool box-empty [^Box b] " clip-box-empty-ensures "
                   (not= (bit-and (bit-or (-% (. b :w) 1i32) (-% (. b :h) 1i32)) -2147483648i32) 0i32))")
      :new-fn "box-empty"}
     {:id :bug-box-isect-i32 :cat :planted-bug :expect :counterexample
      :old clip-base-src :old-fn "box-intersect"
      :new (str "(defstruct Box [^i32 x ^i32 y ^i32 w ^i32 h] {:defaults {:x 0 :y 0 :w 0 :h 0}})
                 (defn ^:total ^:opaque ^Box box-intersect [^Box a ^Box b] " clip-box-intersect-ensures "
                   (let [x0 (max (. a :x) (. b :x)) y0 (max (. a :y) (. b :y))
                         x1 (min (+% (. a :x) (. a :w)) (+% (. b :x) (. b :w)))
                         y1 (min (+% (. a :y) (. a :h)) (+% (. b :y) (. b :h)))]
                     (Box x0 y0 (max 0i32 (-% x1 x0)) (max 0i32 (-% y1 y0)))))")
      :new-fn "box-intersect"}
     {:id :bug-dirty-shift-oob :cat :planted-bug :expect :counterexample
      :old dirty-src :old-fn "dirty-slot-needs-row"
      :new "(defstruct DirtySlots [^u64 s0 ^u64 s1 ^u64 s2 ^bool all0 ^bool all1 ^bool all2]
              {:defaults {:s0 0u64 :s1 0u64 :s2 0u64 :all0 true :all1 true :all2 true}})
            (defn ^:total ^bool dirty-slot-needs-row [^DirtySlots d ^u8 slot ^usize row]
              (let [all (if (= slot 0u8) (. d :all0) (if (= slot 1u8) (. d :all1) (. d :all2)))
                    mask (if (= slot 0u8) (. d :s0) (if (= slot 1u8) (. d :s1) (. d :s2)))]
                (if all true (not= (bit-and mask (shl 1u64 (as u64 row))) 0u64))))"
      :new-fn "dirty-slot-needs-row"}
     {:id :bug-contract-drop :cat :planted-bug :expect :contract-violation
      :old clip-base-src :old-fn "box-empty"
      :new "(defstruct Box [^i32 x ^i32 y ^i32 w ^i32 h] {:defaults {:x 0 :y 0 :w 0 :h 0}})
            (defn ^:total ^bool box-empty [^Box b] (<= (min (. b :w) (. b :h)) 0i32))"
      :new-fn "box-empty"}
     {:id :bug-req-strengthen :cat :planted-bug :expect :contract-violation
      :old fuzzy-base-src :old-fn "ascii-lower"
      :new "(defn ^:total ^u8 ascii-lower [^u8 c] {:requires {:non-zero (> c 0u8)}}
              (if (< (-% c 65u8) 26u8) (bit-or c 32u8) c))"
      :new-fn "ascii-lower"}
     {:id :bug-float-neg-zero :cat :planted-bug :expect :counterexample
      :old "(defn ^:total ^f32 f-id [^f32 x] x)" :old-fn "f-id"
      :new "(defn ^:total ^f32 f-id [^f32 x] (+ x 0.0f32))" :new-fn "f-id"}
     {:id :bug-mut-state :cat :planted-bug :expect :counterexample
      :old mut-old :old-fn "bump"
      :new "(defstruct Counter [^u32 n ^bool hit] {:defaults {:n 0u32 :hit false}})
            (defn ^:total ^u32 bump [^(&mut Counter) c ^u32 d]
              (set! (. c :n) (+% (. c :n) d))
              (if (not= d 0u32) (set! (. c :hit) true) (. c :hit))
              0u32)"
      :new-fn "bump"}
     {:id :bug-strict-old-trap :cat :planted-bug :expect :counterexample
      :old "(defn ^u8 checked-inc [^u8 x] (+ x 1u8))" :old-fn "checked-inc"
      :new "(defn ^u8 checked-inc [^u8 x] (+ 1u8 x))" :new-fn "checked-inc"
      :opts {:mode :strict}}

     ;; Valid refactors with strict scope assertions
     {:id :opt-lower-range-or :cat :valid-opt :expect :proved :expect-scope :universal
      :old fuzzy-base-src :old-fn "ascii-lower"
      :new "(defn ^:total ^u8 ascii-lower [^u8 c] (if (< (-% c 65u8) 26u8) (bit-or c 32u8) c))"
      :new-fn "ascii-lower"}
     {:id :opt-lower-branchless :cat :valid-opt :expect :proved :expect-scope :universal
      :old fuzzy-base-src :old-fn "ascii-lower"
      :new "(defn ^:total ^u8 ascii-lower [^u8 c]
              (let [d (as u16 (-% c 65u8))
                    mask (bit-and (shr (-% d 26u16) 10u16) 32u16)]
                (bit-or c (trunc u8 mask))))"
      :new-fn "ascii-lower"}
     {:id :opt-class-bitmask :cat :valid-opt :expect :proved :expect-scope :universal
      :old fuzzy-base-src :old-fn "ascii-class"
      :new "(defconst ^u8 CLS-WHITE 0u8) (defconst ^u8 CLS-DELIM 1u8) (defconst ^u8 CLS-LOWER 2u8) (defconst ^u8 CLS-UPPER 3u8) (defconst ^u8 CLS-DIGIT 4u8)
            (defconst ^u64 WS-MASK 4294977024u64)
            (defn ^:total ^u8 ascii-class [^u8 c]
              {:ensures {:valid (<= % CLS-DIGIT)}}
              (if (and (< c 64u8) (not= (bit-and (shr WS-MASK (as u64 c)) 1u64) 0u64))
                CLS-WHITE
                (if (< (-% c 97u8) 26u8) CLS-LOWER
                  (if (< (-% c 65u8) 26u8) CLS-UPPER
                    (if (< (-% c 48u8) 10u8) CLS-DIGIT CLS-DELIM)))))"
      :new-fn "ascii-class"}
     {:id :opt-class-lut256 :cat :valid-opt :expect :proved :expect-scope :universal
      :old fuzzy-base-src :old-fn "ascii-class"
      :new (str "(defconst ^u8 CLS-DIGIT 4u8) (defarray ClsLut256 256 u8)
                 (defn ^:total ^u8 ascii-class [^u8 c]
                   {:ensures {:valid (<= % CLS-DIGIT)}}
                   (let [tbl (array ClsLut256 " (lut-literals 256) ")]
                     (aget tbl (as usize c))))")
      :new-fn "ascii-class"}
     {:id :opt-bonus-branchless :cat :valid-opt :expect :proved :expect-scope :universal
      :old fuzzy-base-src :old-fn "boundary-bonus"
      :new "(defconst ^u8 CLS-WHITE 0u8) (defconst ^u8 CLS-DELIM 1u8) (defconst ^u8 CLS-LOWER 2u8) (defconst ^u8 CLS-UPPER 3u8) (defconst ^u8 CLS-DIGIT 4u8)
            (defn ^:total ^i32 boundary-bonus [^u8 prev-cls ^u8 cur-cls]
              {:ensures {:bounded (and (>= % 0i32) (<= % 10i32))}}
              (let [b-dig (if (and (not= prev-cls CLS-DIGIT) (= cur-cls CLS-DIGIT)) 5i32 0i32)
                    b-cam (if (and (= prev-cls CLS-LOWER) (= cur-cls CLS-UPPER)) 6i32 b-dig)
                    b-del (if (= prev-cls CLS-DELIM) 8i32 b-cam)]
                (if (= prev-cls CLS-WHITE) 10i32 b-del)))"
      :new-fn "boundary-bonus"}
     {:id :opt-box-empty-min :cat :valid-opt :expect :proved :expect-scope :universal
      :old clip-base-src :old-fn "box-empty"
      :new (str "(defstruct Box [^i32 x ^i32 y ^i32 w ^i32 h] {:defaults {:x 0 :y 0 :w 0 :h 0}})
                 (defn ^:total ^:opaque ^bool box-empty [^Box b] " clip-box-empty-ensures "
                   (<= (min (. b :w) (. b :h)) 0i32))")
      :new-fn "box-empty"}
     {:id :opt-box-isect-clamp :cat :valid-opt :expect :proved :expect-scope :universal
      :old clip-base-src :old-fn "box-intersect"
      :new (str "(defstruct Box [^i32 x ^i32 y ^i32 w ^i32 h] {:defaults {:x 0 :y 0 :w 0 :h 0}})
                 (defn ^:total ^:opaque ^Box box-intersect [^Box a ^Box b] " clip-box-intersect-ensures "
                   (let [x0 (max (. a :x) (. b :x)) y0 (max (. a :y) (. b :y))
                         x064 (as i64 x0) y064 (as i64 y0)
                         x1 (min (+ (as i64 (. a :x)) (as i64 (. a :w))) (+ (as i64 (. b :x)) (as i64 (. b :w))))
                         y1 (min (+ (as i64 (. a :y)) (as i64 (. a :h))) (+ (as i64 (. b :y)) (as i64 (. b :h))))
                         w (if (> x1 x064) (as i32 (min (- x1 x064) 2147483647i64)) 0i32)
                         h (if (> y1 y064) (as i32 (min (- y1 y064) 2147483647i64)) 0i32)]
                     (Box x0 y0 w h)))")
      :new-fn "box-intersect"}
     {:id :opt-dirty-shr :cat :valid-opt :expect :proved :expect-scope :universal
      :old dirty-src :old-fn "dirty-slot-needs-row"
      :new "(defstruct DirtySlots [^u64 s0 ^u64 s1 ^u64 s2 ^bool all0 ^bool all1 ^bool all2]
              {:defaults {:s0 0u64 :s1 0u64 :s2 0u64 :all0 true :all1 true :all2 true}})
            (defn ^:total ^bool dirty-slot-needs-row [^DirtySlots d ^u8 slot ^usize row]
              (if (>= row 64usize) true
                (let [all (if (= slot 0u8) (. d :all0) (if (= slot 1u8) (. d :all1) (. d :all2)))]
                  (if all true
                    (let [mask (if (= slot 0u8) (. d :s0) (if (= slot 1u8) (. d :s1) (. d :s2)))]
                      (not= (bit-and (shr mask (as u64 row)) 1u64) 0u64))))))"
      :new-fn "dirty-slot-needs-row"}
     {:id :opt-float-nan-abs :cat :valid-opt :expect :proved :expect-scope :universal
      :old "(defn ^:total ^f32 f-abs [^f32 x] (abs (abs x)))" :old-fn "f-abs"
      :new "(defn ^:total ^f32 f-abs [^f32 x] (abs x))" :new-fn "f-abs"}
     {:id :opt-mut-branchless :cat :valid-opt :expect :proved :expect-scope :universal
      :old mut-old :old-fn "bump"
      :new "(defstruct Counter [^u32 n ^bool hit] {:defaults {:n 0u32 :hit false}})
            (defn ^:total ^u32 bump [^(&mut Counter) c ^u32 d]
              (set! (. c :n) (+% (. c :n) d))
              (set! (. c :hit) (not= d 0u32))
              0u32)"
      :new-fn "bump"}
     {:id :opt-opaque-assumed :cat :valid-opt :expect :proved :expect-scope :assumed
      :old clip-base-src :old-fn "box-contains"
      :new clip-base-src :new-fn "box-contains"}

     ;; Scope-honesty probes (bounded-slice blindspots and unroll cap)
     {:id :scope-blind-clamp999 :cat :scope-probe :expect :proved :expect-scope :bounded-slice-4
      :old fuzzy-bounded-src :old-fn "score-subseq-ci"
      :new (str/replace fuzzy-bounded-src "1000i32" "999i32") :new-fn "score-subseq-ci"
      :opts {:slice-max 4 :unroll 8}}
     {:id :scope-blind-len4096 :cat :scope-probe :expect :proved :expect-scope :bounded-slice-8
      :old fuzzy-bounded-src :old-fn "is-subseq-ci"
      :new (str/replace fuzzy-bounded-src "(if (> nlen hlen) false" "(if (or (> nlen hlen) (> hlen 4096usize)) false")
      :new-fn "is-subseq-ci"
      :opts {:slice-max 8 :unroll 12}}
     {:id :scope-unroll-cap :cat :scope-probe :expect :unknown
      :old "(defn ^u64 fnv-loop [^u64 n] (loop [^u64 i 0u64 ^u64 h 14695981039346656037u64] (if (< i n) (recur (+% i 1u64) (*% (bit-xor h (bit-and i 255u64)) 1099511628211u64)) h)))"
      :old-fn "fnv-loop"
      :new "(defn ^u64 fnv-loop [^u64 n] (loop [^u64 i 0u64 ^u64 h 14695981039346656037u64] (if (< i n) (recur (+% i 1u64) (*% (bit-xor h (bit-and i 255u64)) 1099511628211u64)) h)))"
      :new-fn "fnv-loop"
      :opts {:unroll 6 :rlimit 5000000}}]))

(defn- has-slice-param? [f]
  (boolean (some (fn [[_ ty _]] (c/slice? ty)) (:params f))))

(defn- sweep-malm-lib [rlimit]
  (let [lib-dir (str malm-root "/lib")
        files (->> (file-seq (fs/file lib-dir))
                   (filter #(and (fs/regular-file? %) (str/ends-with? (str %) ".malm")))
                   (map str)
                   sort
                   vec)]
    (vec
     (for [f files
           :let [rel (str (fs/relativize malm-root f))
                 src (slurp f)
                 dir (str (fs/parent f))
                 chk (m/checked-library src dir)]
           defn-ast (:fns chk)
           :let [fn-name (:name defn-ast)
                 slice? (has-slice-param? defn-ast)
                 mut? (boolean (seq (:refs defn-ast)))
                 res (eq/prove-equiv src fn-name src fn-name
                                     {:old-dir dir :new-dir dir :rlimit rlimit :timeout-ms 20000})]]
       (merge (select-keys res [:status :verdict :proof-scope :unconditional? :input-bits
                                :smt-lines :z3-ms :total-ms :rlimit-count :reason :assumptions])
              {:file rel
               :fn fn-name
               :slice-param? slice?
               :mut-param? mut?
               :pure-scalar? (not slice?)})))))

(defn- scope-bucket [r]
  (cond
    (not= :proved (:status r)) (:status r)
    (= :universal (:proof-scope r)) :universal
    (= :assumed (:proof-scope r)) :assumed
    (str/starts-with? (name (or (:proof-scope r) :unknown)) "bounded-") :bounded
    :else (:proof-scope r)))

(defn- summarize-lib [rows]
  (let [by-bucket (frequencies (map scope-bucket rows))]
    {:total (count rows)
     :universal (get by-bucket :universal 0)
     :bounded (get by-bucket :bounded 0)
     :assumed (get by-bucket :assumed 0)
     :unknown (get by-bucket :unknown 0)
     :skipped (get by-bucket :skipped 0)
     :counterexample (get by-bucket :counterexample 0)
     :total-ms (summarize-nums (map :total-ms rows))
     :z3-ms (summarize-nums (map :z3-ms rows))
     :rlimit-count (summarize-nums (map :rlimit-count rows))}))

(defn- parse-cli [args]
  (loop [xs args opts {:rlimit 20000000 :edn false :out nil}]
    (if-let [x (first xs)]
      (case x
        "--rlimit" (recur (nnext xs) (assoc opts :rlimit (parse-long (second xs))))
        "--edn" (recur (rest xs) (assoc opts :edn true))
        "--out" (recur (nnext xs) (assoc opts :out (second xs)))
        (throw (ex-info (str "unknown option: " x) {:arg x})))
      opts)))

(defn -main [& args]
  (let [{:keys [rlimit edn out]} (parse-cli args)
        suite-cases (build-suite)
        suite-results
        (mapv (fn [tc]
                (let [r (eq/prove-equiv (:old tc) (:old-fn tc) (:new tc) (:new-fn tc)
                                        (merge {:rlimit rlimit :timeout-ms 20000} (:opts tc)))]
                  (assoc (select-keys r [:status :verdict :proof-scope :unconditional? :kind
                                         :input-bits :smt-lines :z3-ms :total-ms :rlimit-count
                                         :reason :args :assumptions])
                         :id (:id tc)
                         :cat (:cat tc)
                         :expect (:expect tc)
                         :expect-scope (:expect-scope tc))))
              suite-cases)
        bugs (filter #(= :planted-bug (:cat %)) suite-results)
        bugs-caught (count (filter #(= (:expect %) (:status %)) bugs))
        valids (filter #(= :valid-opt (:cat %)) suite-results)
        false-positives (count (remove #(= :proved (:status %)) valids))
        misclassified-univ
        (count (filter (fn [r]
                         (let [want-univ? (= :universal (:expect-scope r))
                               got-univ? (or (= :universal (:proof-scope r)) (true? (:unconditional? r)))]
                           (and (not want-univ?) got-univ?)))
                       suite-results))
        scope-mismatches
        (vec (for [r suite-results
                   :when (or (not= (:expect r) (:status r))
                             (and (:expect-scope r) (not= (:expect-scope r) (:proof-scope r))))]
               {:id (:id r) :expect (:expect r) :got (:status r)
                :expect-scope (:expect-scope r) :got-scope (:proof-scope r)}))

        lib-rows (sweep-malm-lib rlimit)
        scalar-rows (vec (filter :pure-scalar? lib-rows))
        slice-rows (vec (remove :pure-scalar? lib-rows))

        report {:rlimit rlimit
                :suite {:total (count suite-results)
                        :planted-bugs-total (count bugs)
                        :planted-bugs-caught bugs-caught
                        :bug-catch-pct (if (pos? (count bugs)) (* 100.0 (/ bugs-caught (count bugs))) 100.0)
                        :valid-opts-total (count valids)
                        :false-positives false-positives
                        :misclassified-universal misclassified-univ
                        :mismatches scope-mismatches
                        :total-ms (summarize-nums (map :total-ms suite-results))
                        :z3-ms (summarize-nums (map :z3-ms suite-results))
                        :rlimit-count (summarize-nums (map :rlimit-count suite-results))
                        :results suite-results}
                :lib-sweep {:all (summarize-lib lib-rows)
                            :pure-scalar (summarize-lib scalar-rows)
                            :slice-taking (summarize-lib slice-rows)
                            :functions lib-rows}}]
    (when out
      (fs/create-dirs (or (fs/parent out) "."))
      (spit out (pr-str report)))
    (if edn
      (prn report)
      (do
        (println "=== malm equiv Measurement Harness ===")
        (printf "Planted-bug catch rate:    %d/%d (%.1f%%), false positives: %d, misclassified :universal: %d\n"
                bugs-caught (count bugs) (get-in report [:suite :bug-catch-pct]) false-positives misclassified-univ)
        (printf "Suite latency (n=%d):     p50=%.1f ms  p95=%.1f ms  max=%.1f ms  (z3 p50=%.1f ms, rlimit p50=%s p95=%s)\n"
                (count suite-results)
                (double (or (get-in report [:suite :total-ms :p50]) 0.0))
                (double (or (get-in report [:suite :total-ms :p95]) 0.0))
                (double (or (get-in report [:suite :total-ms :max]) 0.0))
                (double (or (get-in report [:suite :z3-ms :p50]) 0.0))
                (str (get-in report [:suite :rlimit-count :p50]))
                (str (get-in report [:suite :rlimit-count :p95])))
        (println)
        (let [ps (get-in report [:lib-sweep :pure-scalar])
              al (get-in report [:lib-sweep :all])]
          (printf "projects/malm/lib/ pure scalar (n=%d): universal=%d bounded=%d assumed=%d unknown=%d skipped=%d | p50=%.1f ms p95=%.1f ms | rlimit p50=%s p95=%s\n"
                  (:total ps) (:universal ps) (:bounded ps) (:assumed ps) (:unknown ps) (:skipped ps)
                  (double (or (get-in ps [:total-ms :p50]) 0.0))
                  (double (or (get-in ps [:total-ms :p95]) 0.0))
                  (str (get-in ps [:rlimit-count :p50]))
                  (str (get-in ps [:rlimit-count :p95])))
          (printf "projects/malm/lib/ all defns   (n=%d): universal=%d bounded=%d assumed=%d unknown=%d skipped=%d | p50=%.1f ms p95=%.1f ms | rlimit p50=%s p95=%s\n"
                  (:total al) (:universal al) (:bounded al) (:assumed al) (:unknown al) (:skipped al)
                  (double (or (get-in al [:total-ms :p50]) 0.0))
                  (double (or (get-in al [:total-ms :p95]) 0.0))
                  (str (get-in al [:rlimit-count :p50]))
                  (str (get-in al [:rlimit-count :p95]))))
        (println)
        (doseq [r lib-rows]
          (printf "  %-28s %-26s %-10s %-18s %6.1f ms  rlimit=%s\n"
                  (:file r) (:fn r) (if (:pure-scalar? r) "scalar" "slice")
                  (name (or (:proof-scope r) (:status r)))
                  (double (or (:total-ms r) 0.0))
                  (str (or (:rlimit-count r) "-"))))))
    (when (or (not= bugs-caught (count bugs)) (pos? false-positives) (pos? misclassified-univ) (seq scope-mismatches))
      (binding [*out* *err*]
        (println "BENCH GATE FAILED:" (pr-str scope-mismatches)))
      (System/exit 1))))

(when (= *file* (System/getProperty "babashka.file"))
  (apply -main *command-line-args*))
