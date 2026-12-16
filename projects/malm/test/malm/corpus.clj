;; The seed corpus: programs that once broke malm, run through the
;; differential check (diff_test) before any random batch, in safe and fast
;; mode, so a found bug stays found. Add each new shrunk failure here.
(ns malm.corpus)

(def programs
  [;; T500: rem MIN -1 lowered to @rem, LLVM srem's undefined case; garbage
   ;; in i8, a hang in i32. Malm's rem is exact, so the value is 0.
   "(defn ^i8 main [] (rem -128i8 -1i8))"
   "(defn ^i16 main [] (rem -32768i16 -1i16))"
   "(defn ^i32 main [] (rem -2147483648i32 -1i32))"
   "(defn ^i64 main [] (rem -9223372036854775808i64 -1i64))"
   "(defn ^i64 f [^i64 a ^i64 b] (rem a b))\n(defn ^i64 main [] (f -9223372036854775808 -1))"
   "(defn ^i32 main [] (let [^i32 a -2147483648 ^i32 b -1] (rem a b)))"
   "(defn ^i8 main [] (loop [^i8 i -128i8 ^i8 acc 0i8] (if (< i -126i8) (recur (+ i 1i8) (+ acc (rem i -1i8))) acc)))"
   "(defn ^i8 main [] (rem 7i8 -1i8))"
   ;; the neighbours of that case: quot and * at MIN -1 trap, *% wraps
   "(defn ^i8 main [] (quot -128i8 -1i8))"
   "(defn ^i64 main [] (quot -9223372036854775808i64 -1i64))"
   "(defn ^i32 main [] (* -2147483648i32 -1i32))"
   "(defn ^i32 main [] (*% -2147483648i32 -1i32))"
   "(defn ^u8 main [] (rem 255u8 255u8))"
   ;; T500: a block's type unifies its breaks and fallthrough in any order
   "(defn ^i32 main [] (let [x (block :b (if true (break :b 1) 2i32))] x))"
   "(defn ^i16 main [] (let [x (block :b (if false (break :b 5i16) 2))] x))"
   "(defn ^u8 main [] (let [x (block :b (if true (break :b 3) (if false (break :b 4) 9u8)))] x))"
   ;; T503 (M1): let-mut, set!, &mut and uninit. Operands are values taken
   ;; left to right, so a later operand's write must not show through an
   ;; earlier one, which Zig may pass by reference (emit/hoist)
   "(defn ^i32 main [] (let-mut [x 1i32] (+ x (set! x 10))))"
   "(defarray A 2 i32)\n(defn ^i32 main [] (let-mut [a (array-repeat A 5i32)] (aget a (do (set! (aget a 0) 7) 0u32))))"
   "(defarray A 2 i32)\n(defn ^i32 main [] (let-mut [a (array-repeat A 5i32)] (aget (aset a 1 3) (do (set! a (array-repeat A 1i32)) 1u32))))"
   "(defn ^i32 f [^i32 a ^i32 b] (- a b))\n(defn ^i32 main [] (let-mut [x 1i32] (f x (set! x 5))))"
   "(defn ^i32 bump [^(&mut i32) a] (set! a (+ a 1)))\n(defn ^i32 main [] (let-mut [x 1i32] (+ x (bump x))))"
   ;; a value built from the variable it replaces (emit/set-place keeps a
   ;; temporary for it; Zig 0.17 is right even without one)
   "(defstruct P [^i32 a ^i32 b])\n(defn ^i32 main [] (let-mut [p (P 1 2)] (set! p (P (. p :b) (. p :a))) (- (. p :a) (. p :b))))"
   "(defstruct P [^i32 a ^i32 b])\n(defn ^P swap [^P q] (P (. q :b) (. q :a)))\n(defn ^i32 main [] (let-mut [p (P 1 2)] (set! p (swap p)) (- (. p :a) (. p :b))))"
   ;; traps: an index past the end, a struct invariant broken by a field write
   "(defarray A 2 i32)\n(defn ^i32 main [] (let-mut [a (array-repeat A 0i32) ^u32 i 0] (set! i 5) (set! (aget a i) 1) 0))"
   "(defstruct R [^i32 lo ^i32 hi] {:invariant [(<= lo hi)]})\n(defn ^i32 main [] (let-mut [r (R 0 5)] (set! (. r :lo) 9) (. r :hi)))"
   "(defstruct R [^i32 lo ^i32 hi] {:invariant [(<= lo hi)]})\n(defarray Rs 3 R)\n(defstruct H [^Rs rs ^u8 n])\n(defn ^i32 main [] (let-mut [h (H (array-repeat Rs (R 0 1)) 0)] (set! (. (aget (. h :rs) 2) :hi) 7) (set! (. h :n) 3) (+ (. (aget (. h :rs) 2) :hi) (as i32 (. h :n)))))"
   ;; a borrowed struct written through two calls deep, in a loop
   "(defstruct C [^u32 n ^i64 sum] {:invariant [(<= n 100)]})\n(defn ^void add! [^(&mut C) c ^i64 v] (set! (. c :sum) (+ (. c :sum) v)) (set! (. c :n) (+ (. c :n) 1)))\n(defn ^void add2! [^(&mut C) c ^i64 v] (add! c v) (add! c (* v 2)))\n(defn ^i64 main [] (let-mut [c (C 0 0)] (loop [^i64 i 0] {:max 50} (if (< i 30) (do (add2! c i) (recur (+ i 1))) (+ (. c :sum) (as i64 (. c :n)))))))"
   "(defstruct C [^u32 n ^i64 sum] {:invariant [(<= n 100)]})\n(defn ^void add! [^(&mut C) c ^i64 v] (set! (. c :sum) (+ (. c :sum) v)) (set! (. c :n) (+ (. c :n) 1)))\n(defn ^i64 main [] (let-mut [c (C 0 0)] (loop [^i64 i 0] {:max 200} (if (< i 150) (do (add! c i) (recur (+ i 1))) (. c :sum)))))"
   ;; uninit: written before read gives the value; a read first is undefined
   ;; behaviour the interpreter reports and the comparison skips
   "(defarray A 4 i32)\n(defn ^i32 main [] (let-mut [a (uninit A)] (set! (aget a 1) 9) (aget a 1)))"
   "(defarray A 4 i32)\n(defn ^i32 main [] (let-mut [a (uninit A)] (set! (aget a 1) 9) (aget a 2)))"
   ;; T503: f32, as segel's Box.around has it: floor/ceil, f32 rounding
   ;; (not f64's), checked conversions to and from integers
   "(defn ^i32 main [] (as i32 (floor -2.5f32)))"
   "(defn ^i32 main [] (as i32 (ceil (+ 10.25f32 5.0f32))))"
   "(defn ^i32 main [] (let [^f32 t (/ 1.0f32 3.0f32)] (as i32 (* (+ t t) 100000000.0f32))))"
   "(defn ^i64 main [] (as i64 (* (as f32 16777217i32) 1.0f32)))"
   "(defn ^i32 main [] (as i32 4294967296.0f32))"
   "(defn ^i32 main [] (if (< (floor -1.5f32) (- 0.0f32 1.5f32)) 1 0))"
   ;; T503: a let-mut struct literal with uninit fields starts undefined and
   ;; has its other fields assigned in order (emit/decls); a later field's
   ;; write lands after the earlier fields are taken
   "(defarray A 4 i32)\n(defstruct S [^A a ^u32 n])\n(defn ^i32 main [] (let-mut [s (S (uninit A) 2)] (set! (aget (. s :a) 0) 5) (+ (aget (. s :a) 0) (as i32 (. s :n)))))"
   "(defarray A 4 i32)\n(defstruct T [^i32 x ^A a ^i32 y])\n(defn ^i32 main [] (let-mut [^i32 v 1 t (T v (uninit A) (do (set! v 7) v))] (- (. t :y) (. t :x))))"
   "(defarray A 4 i32)\n(defstruct S [^A a ^u32 n])\n(defn ^i32 main [] (let-mut [s (S (uninit A) 2)] (aget (. s :a) 1)))"
   ;; a break out of a loop that wrote a variable first
   "(defn ^i32 main [] (let-mut [^i32 acc 0] (block :out (loop [^i32 i 0] {:max 20} (set! acc (+ acc i)) (if (> acc 10) (break :out acc) (recur (+ i 1)))))))"])
