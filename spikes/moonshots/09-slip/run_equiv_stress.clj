(ns run-equiv-stress
  "Prototype A: 3-Category Universal Z3 Equivalence & Boundary Stress Test on
   real ~/guix Malm kernels (fuzzy_core.malm, segel/render/clip.malm,
   dirty_clip.malm, bench/fnv.malm, segel/render/ui_motion.malm)."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [malm-equiv :as eq]))

(def ws-root (str (babashka.fs/parent (babashka.fs/parent (babashka.fs/parent (babashka.fs/parent (babashka.fs/real-path *file*)))))))
(def spike-dir (str ws-root "/spikes/moonshots/09-slip"))
(def work-dir (str spike-dir "/work/equiv"))
(def results-dir (str spike-dir "/results"))

(def fuzzy-orig (str ws-root "/projects/malm/lib/alg/fuzzy_core.malm"))
(def clip-orig  (str ws-root "/projects/segel/src/render/clip.malm"))
(def dirty-orig (str ws-root "/projects/malm/lib/alg/dirty_clip.malm"))
(def motion-orig (str ws-root "/projects/segel/src/render/ui_motion.malm"))

(defn ascii-class-val [c]
  (cond
    (or (= c 32) (= c 9) (= c 10) (= c 13)) 0
    (and (>= c 97) (<= c 122)) 2
    (and (>= c 65) (<= c 90)) 3
    (and (>= c 48) (<= c 57)) 4
    :else 1))

(defn lut-literals [n]
  (str/join " " (map #(str (ascii-class-val %) "u8") (range n))))

(defn write-malm! [name content]
  (let [p (str work-dir "/" name ".malm")]
    (fs/create-dirs work-dir)
    (spit p content)
    p))

;; ---------------------------------------------------------------------------
;; Candidate Malm modules (generated from real ~/guix kernels)
;; ---------------------------------------------------------------------------

(defn build-candidates! []
  (fs/create-dirs work-dir)
  (fs/create-dirs results-dir)

  (let [;; --- CATEGORY 1: PLANTED SUBTLE SEMANTIC BUGS ---
        bug-lower-obo
        (write-malm! "bug_ascii_lower_off_by_one"
          "(defn ^:total ^u8 ascii-lower [^u8 c]
             (if (and (>= c 65u8) (< c 90u8))
               (+ c 32u8)
               c))")

        bug-lower-trap
        (write-malm! "bug_ascii_lower_underflow_trap"
          "(defn ^:total ^u8 ascii-lower [^u8 c]
             ;; Checked '-' instead of wrapping '-%' traps on c < 65!
             (let [d (- c 65u8)]
               (if (< d 26u8) (bit-or c 32u8) c)))")

        bug-class-cr
        (write-malm! "bug_ascii_class_missing_cr"
          "(defconst ^u8 CLS-WHITE 0u8)
           (defconst ^u8 CLS-DELIM 1u8)
           (defconst ^u8 CLS-LOWER 2u8)
           (defconst ^u8 CLS-UPPER 3u8)
           (defconst ^u8 CLS-DIGIT 4u8)
           ;; Bitmask 0x100000600 omits bit 13 (CR = 13)!
           (defconst ^u64 WS-MASK-BUG 4294968832u64)
           (defn ^:total ^u8 ascii-class [^u8 c]
             {:ensures {:valid (<= % CLS-DIGIT)}}
             (if (and (< c 64u8) (not= (bit-and (shr WS-MASK-BUG (as u64 c)) 1u64) 0u64))
               CLS-WHITE
               (if (< (-% c 97u8) 26u8)
                 CLS-LOWER
                 (if (< (-% c 65u8) 26u8)
                   CLS-UPPER
                   (if (< (-% c 48u8) 10u8)
                     CLS-DIGIT
                     CLS-DELIM)))))")

        bug-bonus-prec
        (write-malm! "bug_boundary_bonus_precedence"
          "(defconst ^u8 CLS-WHITE 0u8)
           (defconst ^u8 CLS-DELIM 1u8)
           (defconst ^u8 CLS-LOWER 2u8)
           (defconst ^u8 CLS-UPPER 3u8)
           (defconst ^u8 CLS-DIGIT 4u8)
           ;; Wrong precedence: checks digit transition before WHITE/DELIM!
           (defn ^:total ^i32 boundary-bonus [^u8 prev-cls ^u8 cur-cls]
             {:ensures {:bounded (and (>= % 0i32) (<= % 10i32))}}
             (if (and (not= prev-cls CLS-DIGIT) (= cur-cls CLS-DIGIT))
               5i32
               (if (= prev-cls CLS-WHITE)
                 10i32
                 (if (= prev-cls CLS-DELIM)
                   8i32
                   (if (and (= prev-cls CLS-LOWER) (= cur-cls CLS-UPPER))
                     6i32
                     0i32)))))")

        bug-bonus-lut
        (write-malm! "bug_boundary_bonus_unguarded_lut"
          "(defarray BonusLut25 25 i32)
           ;; Naive 5x5 LUT assumes prev-cls < 5 and cur-cls < 5, which is NOT in :requires!
           (defn ^:total ^i32 boundary-bonus [^u8 prev-cls ^u8 cur-cls]
             {:ensures {:bounded (and (>= % 0i32) (<= % 10i32))}}
             (let [tbl (array BonusLut25
                              10i32 10i32 10i32 10i32 10i32
                              8i32  8i32  8i32  8i32  8i32
                              0i32  0i32  0i32  6i32  5i32
                              0i32  0i32  0i32  0i32  5i32
                              0i32  0i32  0i32  0i32  0i32)]
               (aget tbl (+ (* (as usize prev-cls) 5usize) (as usize cur-cls)))))")

        bug-box-empty-wrap
        (write-malm! "bug_box_empty_intmin_wrap"
          "(defstruct Box [^i32 x ^i32 y ^i32 w ^i32 h]
             {:defaults {:x 0 :y 0 :w 0 :h 0}})
           ;; Subtle INT_MIN wrap bug: (-% INT_MIN 1) == INT_MAX (sign bit 0)!
           (defn ^:total ^bool box-empty [^Box b]
             (not= (bit-and (bit-or (-% (. b :w) 1i32) (-% (. b :h) 1i32)) -2147483648i32) 0i32))")

        bug-box-intersect-i32
        (write-malm! "bug_box_intersect_i32_overflow"
          "(defstruct Box [^i32 x ^i32 y ^i32 w ^i32 h]
             {:defaults {:x 0 :y 0 :w 0 :h 0}})
           ;; Wrapping i32 addition instead of i64 widening silently overflows on x+w > INT_MAX!
           (defn ^:total ^Box box-intersect [^Box a ^Box b]
             (let [x0 (max (. a :x) (. b :x))
                   y0 (max (. a :y) (. b :y))
                   x1 (min (+% (. a :x) (. a :w)) (+% (. b :x) (. b :w)))
                   y1 (min (+% (. a :y) (. a :h)) (+% (. b :y) (. b :h)))]
               (Box x0 y0 (max 0i32 (-% x1 x0)) (max 0i32 (-% y1 y0)))))")

        bug-dirty-shift
        (write-malm! "bug_dirty_row_shift_oob"
          "(defstruct DirtySlots
             [^u64 s0 ^u64 s1 ^u64 s2 ^bool all0 ^bool all1 ^bool all2]
             {:defaults {:s0 0u64 :s1 0u64 :s2 0u64 :all0 true :all1 true :all2 true}})
           ;; Missing (< row 64usize) guard triggers shift-overflow trap at row >= 64!
           (defn ^:total ^bool dirty-slot-needs-row [^DirtySlots d ^u8 slot ^usize row]
             (let [all (if (= slot 0u8) (. d :all0)
                         (if (= slot 1u8) (. d :all1) (. d :all2)))
                   mask (if (= slot 0u8) (. d :s0)
                          (if (= slot 1u8) (. d :s1) (. d :s2)))]
               (if all
                 true
                 (not= (bit-and mask (shl 1u64 (as u64 row))) 0u64))))")

        ;; --- CATEGORY 2: GENUINE BRANCHLESS / BITWISE / LUT OPTIMIZATIONS ---
        opt-lower-range-or
        (write-malm! "opt_ascii_lower_range_or"
          "(defn ^:total ^u8 ascii-lower [^u8 c]
             (if (< (-% c 65u8) 26u8)
               (bit-or c 32u8)
               c))")

        opt-lower-pure-branchless
        (write-malm! "opt_ascii_lower_pure_branchless"
          "(defn ^:total ^u8 ascii-lower [^u8 c]
             ;; Zero branches, zero if: u16 borrow of (d - 26) sits at bit 15 -> shift right 10 -> bit 5 (32)
             (let [d (as u16 (-% c 65u8))
                   mask (bit-and (shr (-% d 26u16) 10u16) 32u16)]
               (bit-or c (trunc u8 mask))))")

        opt-class-bitmask-range
        (write-malm! "opt_ascii_class_bitmask_range"
          "(defconst ^u8 CLS-WHITE 0u8)
           (defconst ^u8 CLS-DELIM 1u8)
           (defconst ^u8 CLS-LOWER 2u8)
           (defconst ^u8 CLS-UPPER 3u8)
           (defconst ^u8 CLS-DIGIT 4u8)
           ;; 1<<9 | 1<<10 | 1<<13 | 1<<32 = 4294977024 (0x100002600)
           (defconst ^u64 WS-MASK 4294977024u64)
           (defn ^:total ^u8 ascii-class [^u8 c]
             {:ensures {:valid (<= % CLS-DIGIT)}}
             (if (and (< c 64u8) (not= (bit-and (shr WS-MASK (as u64 c)) 1u64) 0u64))
               CLS-WHITE
               (if (< (-% c 97u8) 26u8)
                 CLS-LOWER
                 (if (< (-% c 65u8) 26u8)
                   CLS-UPPER
                   (if (< (-% c 48u8) 10u8)
                     CLS-DIGIT
                     CLS-DELIM)))))")

        opt-class-lut128
        (write-malm! "opt_ascii_class_lut128"
          (str "(defconst ^u8 CLS-DELIM 1u8)
                (defconst ^u8 CLS-DIGIT 4u8)
                (defarray ClsLut128 128 u8)
                (defn ^:total ^u8 ascii-class [^u8 c]
                  {:ensures {:valid (<= % CLS-DIGIT)}}
                  (let [tbl (array ClsLut128 " (lut-literals 128) ")]
                    (if (< c 128u8) (aget tbl (as usize c)) CLS-DELIM)))"))

        opt-class-lut256
        (write-malm! "opt_ascii_class_lut256"
          (str "(defconst ^u8 CLS-DIGIT 4u8)
                (defarray ClsLut256 256 u8)
                (defn ^:total ^u8 ascii-class [^u8 c]
                  {:ensures {:valid (<= % CLS-DIGIT)}}
                  (let [tbl (array ClsLut256 " (lut-literals 256) ")]
                    (aget tbl (as usize c))))"))

        opt-bonus-branchless
        (write-malm! "opt_boundary_bonus_branchless"
          "(defconst ^u8 CLS-WHITE 0u8)
           (defconst ^u8 CLS-DELIM 1u8)
           (defconst ^u8 CLS-LOWER 2u8)
           (defconst ^u8 CLS-UPPER 3u8)
           (defconst ^u8 CLS-DIGIT 4u8)
           (defn ^:total ^i32 boundary-bonus [^u8 prev-cls ^u8 cur-cls]
             {:ensures {:bounded (and (>= % 0i32) (<= % 10i32))}}
             ;; Flat branchless select network covering all 2^16 (u8, u8) inputs
             (let [b-dig (if (and (not= prev-cls CLS-DIGIT) (= cur-cls CLS-DIGIT)) 5i32 0i32)
                   b-cam (if (and (= prev-cls CLS-LOWER) (= cur-cls CLS-UPPER)) 6i32 b-dig)
                   b-del (if (= prev-cls CLS-DELIM) 8i32 b-cam)]
               (if (= prev-cls CLS-WHITE) 10i32 b-del)))")

        opt-bonus-guarded-lut
        (write-malm! "opt_boundary_bonus_guarded_lut"
          "(defarray BonusLut25 25 i32)
           (defn ^:total ^i32 boundary-bonus [^u8 prev-cls ^u8 cur-cls]
             {:ensures {:bounded (and (>= % 0i32) (<= % 10i32))}}
             (let [tbl (array BonusLut25
                              10i32 10i32 10i32 10i32 10i32
                              8i32  8i32  8i32  8i32  8i32
                              0i32  0i32  0i32  6i32  5i32
                              0i32  0i32  0i32  0i32  5i32
                              0i32  0i32  0i32  0i32  0i32)]
               (if (and (< prev-cls 5u8) (< cur-cls 5u8))
                 (aget tbl (+ (* (as usize prev-cls) 5usize) (as usize cur-cls)))
                 (if (= prev-cls 0u8)
                   10i32
                   (if (= prev-cls 1u8)
                     8i32
                     (if (and (not= prev-cls 4u8) (= cur-cls 4u8)) 5i32 0i32))))))")

        opt-box-empty-min
        (write-malm! "opt_box_empty_min"
          "(defstruct Box [^i32 x ^i32 y ^i32 w ^i32 h]
             {:defaults {:x 0 :y 0 :w 0 :h 0}})
           (defn ^:total ^bool box-empty [^Box b]
             (<= (min (. b :w) (. b :h)) 0i32))")

        opt-box-empty-i64-bit
        (write-malm! "opt_box_empty_i64_bitwise"
          "(defstruct Box [^i32 x ^i32 y ^i32 w ^i32 h]
             {:defaults {:x 0 :y 0 :w 0 :h 0}})
           ;; True branchless sign-bit OR in i64 (immune to i32 INT_MIN underflow!)
           (defn ^:total ^bool box-empty [^Box b]
             (< (bit-or (- (as i64 (. b :w)) 1i64) (- (as i64 (. b :h)) 1i64)) 0i64))")

        opt-box-intersect-clamp
        (write-malm! "opt_box_intersect_clamp"
          "(defstruct Box [^i32 x ^i32 y ^i32 w ^i32 h]
             {:defaults {:x 0 :y 0 :w 0 :h 0}})
           ;; Algebraic clamp folding over full 2^256 (Box x Box) state space
           (defn ^:total ^Box box-intersect [^Box a ^Box b]
             (let [x0 (max (. a :x) (. b :x))
                   y0 (max (. a :y) (. b :y))
                   x064 (as i64 x0)
                   y064 (as i64 y0)
                   x1 (min (+ (as i64 (. a :x)) (as i64 (. a :w)))
                           (+ (as i64 (. b :x)) (as i64 (. b :w))))
                   y1 (min (+ (as i64 (. a :y)) (as i64 (. a :h)))
                           (+ (as i64 (. b :y)) (as i64 (. b :h))))
                   w (if (> x1 x064) (as i32 (min (- x1 x064) 2147483647i64)) 0i32)
                   h (if (> y1 y064) (as i32 (min (- y1 y064) 2147483647i64)) 0i32)]
               (Box x0 y0 w h)))")

        opt-dirty-shr
        (write-malm! "opt_dirty_slot_shr"
          "(defstruct DirtySlots
             [^u64 s0 ^u64 s1 ^u64 s2 ^bool all0 ^bool all1 ^bool all2]
             {:defaults {:s0 0u64 :s1 0u64 :s2 0u64 :all0 true :all1 true :all2 true}})
           ;; Right-shift mask by row and test LSB; short-circuit row >= 64 first
           (defn ^:total ^bool dirty-slot-needs-row [^DirtySlots d ^u8 slot ^usize row]
             (if (>= row 64usize)
               true
               (let [all (if (= slot 0u8) (. d :all0)
                           (if (= slot 1u8) (. d :all1) (. d :all2)))]
                 (if all
                   true
                   (let [mask (if (= slot 0u8) (. d :s0)
                                (if (= slot 1u8) (. d :s1) (. d :s2)))]
                     (not= (bit-and (shr mask (as u64 row)) 1u64) 0u64))))))")

        ;; Bounded (non-inductive) fuzzy_core loops for slice-max=8 equivalence
        fuzzy-bounded-orig
        (write-malm! "fuzzy_bounded_orig"
          (-> (slurp fuzzy-orig)
              (str/replace #"\{:invariant[\s\S]*?:variant \(- hlen hi\)\}" "{:variant (- hlen hi)}")))

        fuzzy-bounded-opt
        (write-malm! "fuzzy_bounded_opt"
          (str "(defconst ^u8 CLS-WHITE 0u8)
                (defconst ^u8 CLS-DELIM 1u8)
                (defconst ^u8 CLS-LOWER 2u8)
                (defconst ^u8 CLS-UPPER 3u8)
                (defconst ^u8 CLS-DIGIT 4u8)
                (defconst ^u64 WS-MASK 4294977024u64)
                (defn ^:total ^u8 ascii-lower [^u8 c]
                  (let [d (as u16 (-% c 65u8))
                        mask (bit-and (shr (-% d 26u16) 10u16) 32u16)]
                    (bit-or c (trunc u8 mask))))
                (defn ^:total ^u8 ascii-class [^u8 c]
                  {:ensures {:valid (<= % CLS-DIGIT)}}
                  (if (and (< c 64u8) (not= (bit-and (shr WS-MASK (as u64 c)) 1u64) 0u64))
                    CLS-WHITE
                    (if (< (-% c 97u8) 26u8) CLS-LOWER
                      (if (< (-% c 65u8) 26u8) CLS-UPPER
                        (if (< (-% c 48u8) 10u8) CLS-DIGIT CLS-DELIM)))))
                (defn ^:total ^i32 boundary-bonus [^u8 prev-cls ^u8 cur-cls]
                  {:ensures {:bounded (and (>= % 0i32) (<= % 10i32))}}
                  (let [b-dig (if (and (not= prev-cls CLS-DIGIT) (= cur-cls CLS-DIGIT)) 5i32 0i32)
                        b-cam (if (and (= prev-cls CLS-LOWER) (= cur-cls CLS-UPPER)) 6i32 b-dig)
                        b-del (if (= prev-cls CLS-DELIM) 8i32 b-cam)]
                    (if (= prev-cls CLS-WHITE) 10i32 b-del)))
                ;; is-subseq-ci with hoisted needle char (avoids reloading/lowercasing needle[ni] on miss!)
                (defn ^:total ^bool is-subseq-ci [^(slice u8) needle ^(slice u8) hay]
                  (let [nlen (len needle) hlen (len hay)]
                    (if (= nlen 0usize) true
                      (if (> nlen hlen) false
                        (loop [^usize ni 0usize ^usize hi 0usize ^u8 nc (ascii-lower (aget needle 0usize))]
                          {:variant (- hlen hi)}
                          (if (or (= ni nlen) (= hi hlen))
                            (= ni nlen)
                            (let [hc (ascii-lower (aget hay hi))]
                              (if (= nc hc)
                                (let [ni2 (+ ni 1usize)]
                                  (if (= ni2 nlen)
                                    true
                                    (recur ni2 (+ hi 1usize) (ascii-lower (aget needle ni2)))))
                                (recur ni (+ hi 1usize) nc)))))))))
                ;; score-subseq-ci using branchless helpers
                (defn ^:total ^(? i32) score-subseq-ci [^(slice u8) needle ^(slice u8) hay]
                  (let [nlen (len needle) hlen (len hay)]
                    (if (= nlen 0usize) (some 0i32)
                      (if (> nlen hlen) nil
                        (loop [^usize ni 0usize ^usize hi 0usize ^usize prev-hi hlen ^i32 score 0i32]
                          {:variant (- hlen hi)}
                          (if (= ni nlen) (some score)
                            (if (= hi hlen) nil
                              (let [raw-h (aget hay hi)
                                    nc (ascii-lower (aget needle ni))
                                    hc (ascii-lower raw-h)]
                                (if (= nc hc)
                                  (let [cur-cls (ascii-class raw-h)
                                        prev-cls (if (= hi 0usize) CLS-WHITE (ascii-class (aget hay (- hi 1usize))))
                                        b (boundary-bonus prev-cls cur-cls)
                                        consec (if (and (< prev-hi hlen) (= hi (+ prev-hi 1usize))) 12i32 0i32)
                                        gap (if (and (< prev-hi hlen) (> hi (+ prev-hi 1usize)))
                                              (let [g (- hi (+ prev-hi 1usize))
                                                    g32 (if (> g 1000usize) 1000i32 (as i32 g))]
                                                (+ 3i32 (- g32 1i32)))
                                              0i32)
                                        next-score (-% (+% score (+ 16i32 (+ b consec))) gap)]
                                    (recur (+ ni 1usize) (+ hi 1usize) hi next-score))
                                  (recur ni (+ hi 1usize) prev-hi score))))))))))"))

        ;; --- CATEGORY 3: Z3 FAILURE BOUNDARIES ---
        ;; 3a: Unbounded FNV-1a loop (no :max / no :invariant) -> hits loop-unroll cap!
        fnv-unbounded-a
        (write-malm! "fnv_unbounded_old"
          "(defn ^u64 fnv-loop [^u64 n]
             (loop [^u64 i 0u64 ^u64 h 14695981039346656037u64]
               (if (< i n)
                 (recur (+% i 1u64) (*% (bit-xor h (bit-and i 255u64)) 1099511628211u64))
                 h)))")

        fnv-unbounded-b
        (write-malm! "fnv_unbounded_new"
          "(defn ^u64 fnv-loop [^u64 n]
             (loop [^u64 i 0u64 ^u64 h 14695981039346656037u64]
               (if (< i n)
                 (let [x (bit-xor h (bit-and i 255u64))
                       p (+% (+% (shl x 40u64) (shl x 8u64)) (*% x 179u64))]
                   (recur (+% i 1u64) p))
                 h)))")

        ;; 3b: Inductive loop havoc mismatch on real fuzzy_core.malm is-subseq-ci
        fuzzy-inductive-opt
        (write-malm! "fuzzy_inductive_opt"
          (str/replace (slurp fuzzy-orig)
                       "(if (and (>= c 65u8) (<= c 90u8))\n    (+ c 32u8)\n    c)"
                       "(if (< (-% c 65u8) 26u8) (bit-or c 32u8) c)"))

        ;; 3c: Bit-width cliff for constant-mul vs shift-add (u8, u16, u32, u64)
        ;; Tests exact width where Z3 QF_BV CDCL bit-blasting hits rlimit!
        mul-shift-8a  (write-malm! "mul_shift_u8_a"  "(defn ^:total ^u8  ms8  [^u8  x] (*% x 179u8))")
        mul-shift-8b  (write-malm! "mul_shift_u8_b"  "(defn ^:total ^u8  ms8  [^u8  x] (+% (+% (shl x 7u8) (shl x 5u8)) (+% (+% (shl x 4u8) (shl x 1u8)) x)))")
        mul-shift-16a (write-malm! "mul_shift_u16_a" "(defn ^:total ^u16 ms16 [^u16 x] (*% x 435u16))")
        mul-shift-16b (write-malm! "mul_shift_u16_b" "(defn ^:total ^u16 ms16 [^u16 x] (+% (shl x 8u16) (+% (+% (shl x 7u16) (shl x 5u16)) (+% (+% (shl x 4u16) (shl x 1u16)) x))))")
        mul-shift-32a (write-malm! "mul_shift_u32_a" "(defn ^:total ^u32 ms32 [^u32 x] (*% x 16777619u32))") ;; FNV-1a 32-bit prime: 2^24 + 2^8 + 0x93 (147 = 128+16+2+1)
        mul-shift-32b (write-malm! "mul_shift_u32_b" "(defn ^:total ^u32 ms32 [^u32 x] (+% (+% (shl x 24u32) (shl x 8u32)) (+% (+% (shl x 7u32) (shl x 4u32)) (+% (shl x 1u32) x))))")

        ;; 3c-2: FNV-1a 64-bit constant-mul vs shift-add (2^40 + 2^8 + 0xB3)
        fnv-const-mul
        (fn [k]
          (let [body-a (reduce (fn [acc idx]
                                 (str "(*% (bit-xor " acc " (bit-and (+% seed " idx "u64) 255u64)) 1099511628211u64)"))
                               "h0" (range k))
                body-b (reduce (fn [acc idx]
                                 (str "(let [x (bit-xor " acc " (bit-and (+% seed " idx "u64) 255u64))]
                                         (+% (+% (shl x 40u64) (shl x 8u64))
                                             (+% (+% (shl x 7u64) (shl x 5u64))
                                                 (+% (+% (shl x 4u64) (shl x 1u64)) x))))"))
                               "h0" (range k))]
            [(write-malm! (str "fnv_k" k "_mul")
               (str "(defn ^:total ^u64 fnv-k [^u64 h0 ^u64 seed] " body-a ")"))
             (write-malm! (str "fnv_k" k "_shiftadd")
               (str "(defn ^:total ^u64 fnv-k [^u64 h0 ^u64 seed] " body-b ")"))]))

        ;; 3d: Truly nonlinear symbolic 64x64 bitvector multiplication (variable * variable):
        ;; e.g. FNV-like mixing or polynomial hash with symbolic multiplier (a*b)*c == a*(b*c)
        ;; or symbolic 2-round FNV with variable prime vs distributed form
        nonlin-mul-a
        (write-malm! "nonlin_mul_assoc_old"
          "(defn ^:total ^u64 mix-mul [^u64 a ^u64 b ^u64 c]
             (*% (*% a b) c))")
        nonlin-mul-b
        (write-malm! "nonlin_mul_assoc_new"
          "(defn ^:total ^u64 mix-mul [^u64 a ^u64 b ^u64 c]
             (*% a (*% b c)))")

        nonlin-dist-a
        (write-malm! "nonlin_dist_old"
          "(defn ^:total ^u64 poly-hash [^u64 a ^u64 b ^u64 x ^u64 y]
             (*% (+% a b) (+% x y)))")
        nonlin-dist-b
        (write-malm! "nonlin_dist_new"
          "(defn ^:total ^u64 poly-hash [^u64 a ^u64 b ^u64 x ^u64 y]
             (+% (+% (*% a x) (*% a y)) (+% (*% b x) (*% b y))))")]

    (concat
     [;; Category 1: Planted Subtle Bugs
      {:id :cat1-lower-obo        :cat :planted-bug :expect :counterexample :old fuzzy-orig :old-fn "ascii-lower"          :new bug-lower-obo         :new-fn "ascii-lower"}
      {:id :cat1-lower-trap       :cat :planted-bug :expect :counterexample :old fuzzy-orig :old-fn "ascii-lower"          :new bug-lower-trap        :new-fn "ascii-lower"}
      {:id :cat1-class-cr         :cat :planted-bug :expect :counterexample :old fuzzy-orig :old-fn "ascii-class"          :new bug-class-cr          :new-fn "ascii-class"}
      {:id :cat1-bonus-prec       :cat :planted-bug :expect :counterexample :old fuzzy-orig :old-fn "boundary-bonus"       :new bug-bonus-prec        :new-fn "boundary-bonus"}
      {:id :cat1-bonus-lut-oob    :cat :planted-bug :expect :counterexample :old fuzzy-orig :old-fn "boundary-bonus"       :new bug-bonus-lut         :new-fn "boundary-bonus"}
      {:id :cat1-box-empty-wrap   :cat :planted-bug :expect :counterexample :old clip-orig  :old-fn "box-empty"            :new bug-box-empty-wrap    :new-fn "box-empty"}
      {:id :cat1-box-isect-i32    :cat :planted-bug :expect :counterexample :old clip-orig  :old-fn "box-intersect"        :new bug-box-intersect-i32 :new-fn "box-intersect"}
      {:id :cat1-dirty-shift-oob  :cat :planted-bug :expect :counterexample :old dirty-orig :old-fn "dirty-slot-needs-row" :new bug-dirty-shift       :new-fn "dirty-slot-needs-row"}

      ;; Category 2: Genuine Branchless / Bitwise / LUT / Algebraic Optimizations
      {:id :cat2-lower-range-or   :cat :valid-opt   :expect :proved         :old fuzzy-orig :old-fn "ascii-lower"          :new opt-lower-range-or        :new-fn "ascii-lower"}
      {:id :cat2-lower-branchless :cat :valid-opt   :expect :proved         :old fuzzy-orig :old-fn "ascii-lower"          :new opt-lower-pure-branchless :new-fn "ascii-lower"}
      {:id :cat2-class-bitmask    :cat :valid-opt   :expect :proved         :old fuzzy-orig :old-fn "ascii-class"          :new opt-class-bitmask-range   :new-fn "ascii-class"}
      {:id :cat2-class-lut128     :cat :valid-opt   :expect :proved         :old fuzzy-orig :old-fn "ascii-class"          :new opt-class-lut128          :new-fn "ascii-class"}
      {:id :cat2-class-lut256     :cat :valid-opt   :expect :proved         :old fuzzy-orig :old-fn "ascii-class"          :new opt-class-lut256          :new-fn "ascii-class"}
      {:id :cat2-bonus-branchless :cat :valid-opt   :expect :proved         :old fuzzy-orig :old-fn "boundary-bonus"       :new opt-bonus-branchless      :new-fn "boundary-bonus"}
      {:id :cat2-bonus-guard-lut  :cat :valid-opt   :expect :proved         :old fuzzy-orig :old-fn "boundary-bonus"       :new opt-bonus-guarded-lut     :new-fn "boundary-bonus"}
      {:id :cat2-box-empty-min    :cat :valid-opt   :expect :proved         :old clip-orig  :old-fn "box-empty"            :new opt-box-empty-min         :new-fn "box-empty"}
      {:id :cat2-box-empty-bit64  :cat :valid-opt   :expect :proved         :old clip-orig  :old-fn "box-empty"            :new opt-box-empty-i64-bit     :new-fn "box-empty"}
      {:id :cat2-box-isect-clamp  :cat :valid-opt   :expect :proved         :old clip-orig  :old-fn "box-intersect"        :new opt-box-intersect-clamp   :new-fn "box-intersect"}
      {:id :cat2-dirty-shr        :cat :valid-opt   :expect :proved         :old dirty-orig :old-fn "dirty-slot-needs-row" :new opt-dirty-shr             :new-fn "dirty-slot-needs-row"}
      {:id :cat2-subseq-hoist-b8  :cat :valid-opt   :expect :proved         :old fuzzy-bounded-orig :old-fn "is-subseq-ci"    :new fuzzy-bounded-opt :new-fn "is-subseq-ci"    :opts {:slice-max 8 :unroll 12}}
      {:id :cat2-score-opt-b4     :cat :valid-opt   :expect :proved         :old fuzzy-bounded-orig :old-fn "score-subseq-ci" :new fuzzy-bounded-opt :new-fn "score-subseq-ci" :opts {:slice-max 4 :unroll 8}}

      ;; Category 3: Z3 Failure Boundaries & Phase-Transition Cliffs
      {:id :cat3-fnv-unroll-cap   :cat :z3-boundary :expect :unknown        :old fnv-unbounded-a    :old-fn "fnv-loop"        :new fnv-unbounded-b     :new-fn "fnv-loop"        :opts {:unroll 8 :rlimit 5000000}}
      {:id :cat3-inductive-havoc  :cat :z3-boundary :expect :unknown        :old fuzzy-orig         :old-fn "is-subseq-ci"    :new fuzzy-inductive-opt :new-fn "is-subseq-ci"    :opts {:slice-max 8}}
      {:id :cat3-transcendental   :cat :z3-boundary :expect :skipped        :old motion-orig        :old-fn "spring"          :new motion-orig         :new-fn "spring"}
      ;; Score-subseq-ci monolithic bounded unrolling cliff (slice-max = 5, 6, 8)
      {:id :cat3-score-mono-b5    :cat :z3-boundary :expect :observe        :old fuzzy-bounded-orig :old-fn "score-subseq-ci" :new fuzzy-bounded-opt :new-fn "score-subseq-ci" :opts {:slice-max 5 :unroll 8  :rlimit 10000000}}
      {:id :cat3-score-mono-b6    :cat :z3-boundary :expect :observe        :old fuzzy-bounded-orig :old-fn "score-subseq-ci" :new fuzzy-bounded-opt :new-fn "score-subseq-ci" :opts {:slice-max 6 :unroll 10 :rlimit 10000000}}
      {:id :cat3-score-mono-b8    :cat :z3-boundary :expect :unknown        :old fuzzy-bounded-orig :old-fn "score-subseq-ci" :new fuzzy-bounded-opt :new-fn "score-subseq-ci" :opts {:slice-max 8 :unroll 12 :rlimit 20000000}}
      ;; Constant-mul vs shift-add bit-width cliff (u8 -> u16 -> u32 -> u64 FNV-1a!)
      {:id :cat3-mul-shift-u8     :cat :z3-boundary :expect :observe        :old mul-shift-8a  :old-fn "ms8"  :new mul-shift-8b  :new-fn "ms8"  :opts {:rlimit 5000000}}
      {:id :cat3-mul-shift-u16    :cat :z3-boundary :expect :observe        :old mul-shift-16a :old-fn "ms16" :new mul-shift-16b :new-fn "ms16" :opts {:rlimit 5000000}}
      {:id :cat3-mul-shift-u32    :cat :z3-boundary :expect :observe        :old mul-shift-32a :old-fn "ms32" :new mul-shift-32b :new-fn "ms32" :opts {:rlimit 5000000}}]

     ;; FNV-1a 64-bit constant-mul vs shift-add (k = 1, 2)
     (for [k [1 2]
           :let [[fa fb] (fnv-const-mul k)]]
       {:id (keyword (str "cat3-fnv64-shiftadd-k" k))
        :cat :z3-boundary
        :expect :unknown
        :old fa :old-fn "fnv-k" :new fb :new-fn "fnv-k"
        :opts {:rlimit 5000000 :timeout-ms 15000}})

     ;; Pure ring identities handled algebraically by Z3 bv_rewriter BEFORE bit-blasting
     [{:id :cat3-ring-mul64-assoc :cat :z3-boundary :expect :observe :old nonlin-mul-a  :old-fn "mix-mul"   :new nonlin-mul-b  :new-fn "mix-mul"   :opts {:rlimit 5000000}}
      {:id :cat3-ring-mul64-dist  :cat :z3-boundary :expect :observe :old nonlin-dist-a :old-fn "poly-hash" :new nonlin-dist-b :new-fn "poly-hash" :opts {:rlimit 5000000}}])))

(defn -main [& _]
  (println "================================================================================")
  (println " SLIP Prototype A: malm_equiv Universal Z3 Equivalence & Boundary Stress Test")
  (println "================================================================================")
  (let [cases (build-candidates!)
        results
        (mapv (fn [tc]
                (let [r (eq/prove-equiv-files (:old tc) (:old-fn tc)
                                              (:new tc) (:new-fn tc)
                                              (merge {:rlimit 20000000 :timeout-ms 20000} (:opts tc)))
                      rec (assoc r :id (:id tc) :cat (:cat tc) :expect (:expect tc))]
                  (printf "%-24s | %-11s | %-14s | 2^%-3d | %7.1f ms | rlimit=%-9s | %s\n"
                          (name (:id tc))
                          (name (:cat tc))
                          (str/upper-case (name (:status rec)))
                          (or (:input-bits rec) 0)
                          (double (or (:z3-ms rec) (:total-ms rec) 0.0))
                          (str (or (:rlimit-count rec) "-"))
                          (case (:status rec)
                            :proved (str (name (or (:domain rec) :universal)) " (" (:smt-lines rec) " SMT lines)")
                            :counterexample (str (name (or (:kind rec) :mismatch)) " args=" (pr-str (:args rec))
                                                 " old=" (pr-str (:old-replay rec)) " new=" (pr-str (:new-replay rec)))
                            (str (name (or (:verdict rec) (:status rec))) ": " (:reason rec))))
                  (flush)
                  rec))
              cases)
        cat1 (filter #(= :planted-bug (:cat %)) results)
        cat2 (filter #(= :valid-opt (:cat %)) results)
        cat3 (filter #(= :z3-boundary (:cat %)) results)
        cat1-caught (count (filter #(= :counterexample (:status %)) cat1))
        cat2-proved (count (filter #(= :proved (:status %)) cat2))]
    (spit (str results-dir "/equiv_stress.edn") (pr-str results))
    (println "--------------------------------------------------------------------------------")
    (printf "Category 1 (Planted Bugs):       %d/%d caught with concrete counterexamples (%.0f%%)\n"
            cat1-caught (count cat1) (* 100.0 (/ cat1-caught (max 1 (count cat1)))))
    (printf "Category 2 (Valid Opts):         %d/%d universally/bounded proved unsat (%.0f%%)\n"
            cat2-proved (count cat2) (* 100.0 (/ cat2-proved (max 1 (count cat2)))))
    (printf "Category 3 (Z3 Boundary Probes): %d probes completed\n" (count cat3))
    (println (str "Saved EDN results -> " results-dir "/equiv_stress.edn"))
    (when (or (< cat1-caught (count cat1)) (< cat2-proved (count cat2)))
      (System/exit 1))))

(when (= *file* (System/getProperty "babashka.file"))
  (apply -main *command-line-args*))
