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
   "(defn ^u8 main [] (let [x (block :b (if true (break :b 3) (if false (break :b 4) 9u8)))] x))"])
