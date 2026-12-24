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
   ;; T503 wave 1: rounded f32 literals (0.1 is the f32 nearest it), float
   ;; min and max (a NaN operand gives the other; -0.0 is below 0.0), abs and
   ;; sqrt (exact: compared bit for bit), and exp, sin and cos coarsened to
   ;; thousandths, since Zig's libm and fdlibm may differ in the last bit
   "(defn ^i64 main [] (as i64 (* (+ 0.1f32 0.2f32) 1000000000.0f32)))"
   "(defn ^i32 main [] (let [^f32 n (/ 0.0f32 0.0f32)] (as i32 (+ (* 10.0f32 (max n 2.5f32)) (min 1.5f32 n)))))"
   "(defn ^i32 main [] (as i32 (* 1000.0f32 (+ (min -2.25f32 3.0f32) (max -2.25f32 3.0f32)))))"
   "(defn ^i32 main [] (if (< (/ 1.0f32 (min 0.0f32 (* -1.0f32 0.0f32))) 0.0f32) 1 0))"
   "(defn ^i64 main [] (as i64 (* 100000000.0f32 (sqrt 2.0f32))))"
   "(defn ^i64 main [] (as i64 (* 1000000000000.0f64 (sqrt 2.0f64))))"
   "(defn ^i32 main [] (as i32 (* 1000.0f32 (abs -3.25f32))))"
   ;; round: halves away from zero (2.5 -> 3, -2.5 -> -3), and the double
   ;; just below a half rounds down
   "(defn ^i32 main [] (+ (* 100 (as i32 (round 2.5f32))) (+ (* 10 (as i32 (round -2.5f32))) (as i32 (round 0.49999997f32)))))"
   "(defn ^i64 main [] (as i64 (round (* 1.6f32 1201.0f32))))"
   "(defn ^i64 main [] (as i64 (round -0.49999999999999994f64)))"
   "(defn ^i32 main [] (as i32 (floor (* 1000.0f32 (+ (exp 1.0f32) (+ (sin 1.0f32) (cos 1.0f32)))))))"
   "(defn ^i32 main [] (as i32 (floor (* 1000.0f64 (- (exp -0.5f64) (sin 2.0f64))))))"
   ;; T503: a let-mut struct literal with uninit fields starts undefined and
   ;; has its other fields assigned in order (emit/decls); a later field's
   ;; write lands after the earlier fields are taken
   "(defarray A 4 i32)\n(defstruct S [^A a ^u32 n])\n(defn ^i32 main [] (let-mut [s (S (uninit A) 2)] (set! (aget (. s :a) 0) 5) (+ (aget (. s :a) 0) (as i32 (. s :n)))))"
   "(defarray A 4 i32)\n(defstruct T [^i32 x ^A a ^i32 y])\n(defn ^i32 main [] (let-mut [^i32 v 1 t (T v (uninit A) (do (set! v 7) v))] (- (. t :y) (. t :x))))"
   "(defarray A 4 i32)\n(defstruct S [^A a ^u32 n])\n(defn ^i32 main [] (let-mut [s (S (uninit A) 2)] (aget (. s :a) 1)))"
   ;; a break out of a loop that wrote a variable first
   "(defn ^i32 main [] (let-mut [^i32 acc 0] (block :out (loop [^i32 i 0] {:max 20} (set! acc (+ acc i)) (if (> acc 10) (break :out acc) (recur (+ i 1)))))))"
   ;; T505 (M3): enums and match, in and out of tail position
   "(defenum C [:red :green :blue])\n(defn ^i32 f [^C c] (match c :red 1 :green 2 :blue 3))\n(defn ^i32 main [] (+ (f :green) (* 10 (f :blue))))"
   "(defenum C [:a :b])\n(defn ^i32 main [] (loop [^C c :a ^i32 n 0] {:max 5} (match c :a (recur :b (+ n 1)) :b (+ n 10))))"
   "(defenum C [:a :b])\n(defstruct P [^C c ^(? i32) v])\n(defn ^i32 main [] (if (and (= (P :a (some 1)) (P :a (some 1))) (and (not= (P :a nil) (P :b nil)) (not= (P :a nil) (P :a (some 0))))) 1 0))"
   ;; optionals: or-else runs its fallback only on nil, if-some binds
   "(defn ^u32 f [^(? u32) x] (or-else x 7))\n(defn ^u32 main [] (+ (f nil) (* 100 (f (some 5)))))"
   "(defn ^i32 main [] (let-mut [^i32 n 0] (let [^(? i32) x (some 3)] (+ (or-else x (set! n 9)) n))))"
   "(defn ^u32 main [] (loop [^(? u32) x (some 3u32) ^u32 n 0] {:max 9} (if-some [v x] (recur (if (= v 0) nil (some (- v 1))) (+ n v)) n)))"
   "(defn ^u8 main [] (let [^(? u8) x (some 255u8)] (if-some [v x] (+ v 1) 0)))"
   ;; slices of array parameters: len, aget, a slice of a slice, bounds
   "(defarray A 4 i32)\n(defn ^i32 sum [^(slice i32) s] (loop [^usize i 0 ^i32 acc 0] {:bound (- (len s) i)} (if (< i (len s)) (recur (+ i 1) (+ acc (aget s i))) acc)))\n(defn ^i32 f [^A a] (+ (sum (subslice a 1 3)) (sum (subslice (subslice a 0 4) 2 2))))\n(defn ^i32 main [] (f (aset (array-repeat A 5) 2 100)))"
   "(defarray A 4 i32)\n(defn ^i32 f [^A a] (aget (subslice a 1 3) 2))\n(defn ^i32 main [] (f (array-repeat A 5)))"
   "(defarray A 4 i32)\n(defn ^usize f [^A a ^usize lo] (len (subslice (subslice a 1 4) lo 2)))\n(defn ^usize main [] (f (array-repeat A 1) 3))"
   "(defarray A 4 i32)\n(defn ^usize f [^A a ^i32 lo] (len (subslice a lo 2)))\n(defn ^usize main [] (f (array-repeat A 1) -1))"
   "(defarray A 4 i32)\n(defn ^usize f [^A a] (len (subslice a 0 5)))\n(defn ^usize main [] (f (array-repeat A 1)))"
   "(defstruct B [^i32 x])\n(defarray Os 3 (? B))\n(defn ^i32 f [^(slice (? B)) s] (loop [^usize i 0 ^i32 n 0] {:max 4} (if (< i (len s)) (recur (+ i 1) (if-some [b (aget s i)] (+ n (. b :x)) (- n 100))) n)))\n(defn ^i32 g [^Os o] (f (subslice o 0 3)))\n(defn ^i32 main [] (g (aset (array-repeat Os nil) 1 (some (B 7)))))"
   ;; usize: 64-bit unsigned, wrapping and trapping like u64; a constant
   "(defn ^usize main [] (*% 18446744073709551615usize 3usize))"
   "(defn ^usize main [] (* 4294967296usize 4294967296usize))"
   "(defn ^u8 main [] (trunc u8 300usize))"
   "(defconst ^u32 K 0x110)\n(defconst ^bool ON true)\n(defn ^u32 main [] (if ON (+ K 1) 0))"
   ;; T511: generics, bufs and ^:alloc. Ring is segel's event queue: it
   ;; grows from 2 to 8 and counts what it drops; of a struct; a write past
   ;; its invariant; a buf is a reference (y sees x's writes); index past
   ;; the end, written and read; a read after free! (the interpreter's
   ;; :freed, not compared); a value parameter in arithmetic, two instances
   ;; of one generic, and the overflow it can cause; a generic holding
   ;; another's instance of its own type parameter
   "(defgeneric Ring [T ^usize initial ^usize max] {:requires [(> initial 0) (<= initial max)]} (defstruct Ring [^(buf T) items ^usize head ^usize count ^u64 dropped] {:invariant [(<= count (len items)) (<= (len items) max) (or (= (len items) 0) (< head (len items)))] :defaults {:items (empty-buf T) :head 0 :count 0 :dropped 0}}) (defn ^Ring empty [] (Ring (empty-buf T) 0 0 0)) (defn- ^:alloc ^bool grow [^(&mut Ring) self] (let [^usize old (len (. self :items))] (if (>= old max) false (if-some [fresh (alloc T (if (= old 0) initial (min (* old 2) max)))] (let-mut [items fresh] (loop [^usize i 0] {:bound (- (. self :count) i)} (if (< i (. self :count)) (do (set! (aget items i) (aget (. self :items) (rem (+ (. self :head) i) old))) (recur (+ i 1))) true)) (free! (. self :items)) (set! (. self :items) items) (set! (. self :head) 0) true) false)))) (defn ^:alloc ^bool push [^(&mut Ring) self ^T item] (if (and (= (. self :count) (len (. self :items))) (not (grow self))) (do (set! (. self :dropped) (+ (. self :dropped) 1)) false) (do (set! (aget (. self :items) (rem (+ (. self :head) (. self :count)) (len (. self :items)))) item) (set! (. self :count) (+ (. self :count) 1)) true))) (defn ^(? T) pop [^(&mut Ring) self] (if (= (. self :count) 0) nil (let [item (aget (. self :items) (. self :head))] (set! (. self :head) (rem (+ (. self :head) 1) (len (. self :items)))) (set! (. self :count) (- (. self :count) 1)) (some item)))) (defn ^:alloc ^void deinit [^(&mut Ring) self] (free! (. self :items)) (set! self (Ring (empty-buf T) 0 0 0)))) \n(defn ^:alloc ^u64 main [] (let-mut [^(Ring u32 2 8) r (Ring/empty)] (loop [^u32 i 0] {:max 20} (if (< i 10) (do (Ring/push r i) (recur (+ i 1))) 0u32)) (let [^u32 a (or-else (Ring/pop r) 99) ^u32 b (or-else (Ring/pop r) 99)] (Ring/push r 100) (let [^u64 d (. r :dropped)] (Ring/deinit r) (+ (* d 1000) (as u64 (+ (* a 10) b)))))))"
   "(defgeneric Ring [T ^usize initial ^usize max] {:requires [(> initial 0) (<= initial max)]} (defstruct Ring [^(buf T) items ^usize head ^usize count ^u64 dropped] {:invariant [(<= count (len items)) (<= (len items) max) (or (= (len items) 0) (< head (len items)))] :defaults {:items (empty-buf T) :head 0 :count 0 :dropped 0}}) (defn ^Ring empty [] (Ring (empty-buf T) 0 0 0)) (defn- ^:alloc ^bool grow [^(&mut Ring) self] (let [^usize old (len (. self :items))] (if (>= old max) false (if-some [fresh (alloc T (if (= old 0) initial (min (* old 2) max)))] (let-mut [items fresh] (loop [^usize i 0] {:bound (- (. self :count) i)} (if (< i (. self :count)) (do (set! (aget items i) (aget (. self :items) (rem (+ (. self :head) i) old))) (recur (+ i 1))) true)) (free! (. self :items)) (set! (. self :items) items) (set! (. self :head) 0) true) false)))) (defn ^:alloc ^bool push [^(&mut Ring) self ^T item] (if (and (= (. self :count) (len (. self :items))) (not (grow self))) (do (set! (. self :dropped) (+ (. self :dropped) 1)) false) (do (set! (aget (. self :items) (rem (+ (. self :head) (. self :count)) (len (. self :items)))) item) (set! (. self :count) (+ (. self :count) 1)) true))) (defn ^(? T) pop [^(&mut Ring) self] (if (= (. self :count) 0) nil (let [item (aget (. self :items) (. self :head))] (set! (. self :head) (rem (+ (. self :head) 1) (len (. self :items)))) (set! (. self :count) (- (. self :count) 1)) (some item)))) (defn ^:alloc ^void deinit [^(&mut Ring) self] (free! (. self :items)) (set! self (Ring (empty-buf T) 0 0 0)))) \n(defstruct Ev [^u8 k ^i32 v])\n(defn ^:alloc ^i64 main [] (let-mut [^(Ring Ev 1 4) r (Ring/empty) ^i64 acc 0] (loop [^i32 i 0] {:max 40} (if (< i 30) (do (Ring/push r (Ev (trunc u8 i) (* i 3))) (if (= (rem i 3) 0) (if-some [e (Ring/pop r)] (set! acc (+ (* acc 7) (as i64 (+ (. e :v) (as i32 (. e :k)))))) 0i64) 0i64) (recur (+ i 1))) 0i64)) (+ (* acc 100) (as i64 (. r :dropped)))))"
   "(defgeneric Ring [T ^usize initial ^usize max] {:requires [(> initial 0) (<= initial max)]} (defstruct Ring [^(buf T) items ^usize head ^usize count ^u64 dropped] {:invariant [(<= count (len items)) (<= (len items) max) (or (= (len items) 0) (< head (len items)))] :defaults {:items (empty-buf T) :head 0 :count 0 :dropped 0}}) (defn ^Ring empty [] (Ring (empty-buf T) 0 0 0)) (defn- ^:alloc ^bool grow [^(&mut Ring) self] (let [^usize old (len (. self :items))] (if (>= old max) false (if-some [fresh (alloc T (if (= old 0) initial (min (* old 2) max)))] (let-mut [items fresh] (loop [^usize i 0] {:bound (- (. self :count) i)} (if (< i (. self :count)) (do (set! (aget items i) (aget (. self :items) (rem (+ (. self :head) i) old))) (recur (+ i 1))) true)) (free! (. self :items)) (set! (. self :items) items) (set! (. self :head) 0) true) false)))) (defn ^:alloc ^bool push [^(&mut Ring) self ^T item] (if (and (= (. self :count) (len (. self :items))) (not (grow self))) (do (set! (. self :dropped) (+ (. self :dropped) 1)) false) (do (set! (aget (. self :items) (rem (+ (. self :head) (. self :count)) (len (. self :items)))) item) (set! (. self :count) (+ (. self :count) 1)) true))) (defn ^(? T) pop [^(&mut Ring) self] (if (= (. self :count) 0) nil (let [item (aget (. self :items) (. self :head))] (set! (. self :head) (rem (+ (. self :head) 1) (len (. self :items)))) (set! (. self :count) (- (. self :count) 1)) (some item)))) (defn ^:alloc ^void deinit [^(&mut Ring) self] (free! (. self :items)) (set! self (Ring (empty-buf T) 0 0 0)))) \n(defn ^:alloc ^usize main [] (let-mut [^(Ring u8 3 3) r (Ring/empty)] (Ring/push r 1) (set! (. r :count) 9) (. r :count)))"
   "(defn ^:alloc ^i32 main [] (if-some [b (alloc i32 2)] (let-mut [x b ^(buf i32) y b] (set! (aget x 0) 5) (set! (aget x 1) 6) (let [^i32 r (+ (aget y 0) (aget y 1))] (free! x) r)) 0))"
   "(defn ^:alloc ^i32 main [] (if-some [b (alloc i32 2)] (let-mut [x b] (set! (aget x 2) 5) 0) 1))"
   "(defn ^:alloc ^i32 main [] (if-some [b (alloc i32 2)] (let-mut [x b] (set! (aget x 0) 5) (set! (aget x 1) 1) (aget x (+ (len x) 1))) 1))"
   "(defn ^:alloc ^i32 main [] (if-some [b (alloc i32 2)] (let-mut [x b] (set! (aget x 0) 5) (free! x) (aget x 0)) 1))"
   "(defgeneric Acc [^u32 k] (defstruct Acc [^u32 n]) (defn ^Acc mk [] (Acc 0)) (defn ^u32 add [^Acc a ^u32 x] (+ (. a :n) (* x k))))\n(defn ^u32 main [] (let [^(Acc 3) a (Acc/mk) ^(Acc 1000) b (Acc/mk)] (+ (Acc/add a 5) (Acc/add b 2))))"
   "(defgeneric Acc [^u32 k] (defstruct Acc [^u32 n]) (defn ^Acc mk [] (Acc 0)) (defn ^u32 add [^Acc a ^u32 x] (+ (. a :n) (* x k))))\n(defn ^u32 main [] (let [^(Acc 4000000000) a (Acc/mk)] (Acc/add a 2)))"
   "(defgeneric Ring [T ^usize initial ^usize max] {:requires [(> initial 0) (<= initial max)]} (defstruct Ring [^(buf T) items ^usize head ^usize count ^u64 dropped] {:invariant [(<= count (len items)) (<= (len items) max) (or (= (len items) 0) (< head (len items)))] :defaults {:items (empty-buf T) :head 0 :count 0 :dropped 0}}) (defn ^Ring empty [] (Ring (empty-buf T) 0 0 0)) (defn- ^:alloc ^bool grow [^(&mut Ring) self] (let [^usize old (len (. self :items))] (if (>= old max) false (if-some [fresh (alloc T (if (= old 0) initial (min (* old 2) max)))] (let-mut [items fresh] (loop [^usize i 0] {:bound (- (. self :count) i)} (if (< i (. self :count)) (do (set! (aget items i) (aget (. self :items) (rem (+ (. self :head) i) old))) (recur (+ i 1))) true)) (free! (. self :items)) (set! (. self :items) items) (set! (. self :head) 0) true) false)))) (defn ^:alloc ^bool push [^(&mut Ring) self ^T item] (if (and (= (. self :count) (len (. self :items))) (not (grow self))) (do (set! (. self :dropped) (+ (. self :dropped) 1)) false) (do (set! (aget (. self :items) (rem (+ (. self :head) (. self :count)) (len (. self :items)))) item) (set! (. self :count) (+ (. self :count) 1)) true))) (defn ^(? T) pop [^(&mut Ring) self] (if (= (. self :count) 0) nil (let [item (aget (. self :items) (. self :head))] (set! (. self :head) (rem (+ (. self :head) 1) (len (. self :items)))) (set! (. self :count) (- (. self :count) 1)) (some item)))) (defn ^:alloc ^void deinit [^(&mut Ring) self] (free! (. self :items)) (set! self (Ring (empty-buf T) 0 0 0)))) \n(defgeneric Q [T] (defstruct Q [^(Ring T 2 4) r ^u32 n]) (defn ^Q mk [] (Q (Ring/empty) 0)) (defn ^:alloc ^bool put [^(&mut Q) q ^T v] (let-mut [^(Ring T 2 4) r (. q :r)] (let [^bool ok (Ring/push r v)] (set! q (Q r (+ (. q :n) 1))) ok))) (defn ^(? T) take [^(&mut Q) q] (let-mut [^(Ring T 2 4) r (. q :r)] (let [^(? T) x (Ring/pop r)] (set! (. q :r) r) x))))\n(defn ^:alloc ^i64 main [] (let-mut [^(Q i64) q (Q/mk) ^i64 s 0] (loop [^i64 i 0] {:max 9} (if (< i 6) (do (Q/put q (* i i)) (recur (+ i 1))) 0i64)) (loop [^i64 j 0] {:max 9} (if-some [v (Q/take q)] (do (set! s (+ (* s 10) v)) (recur (+ j 1))) s))))"
   ;; T512: a break out of an expression (an operand, a binding, a statement,
   ;; an if condition, a set! index, a match or if-some arm) to the innermost
   ;; or an outer block, one with a Zig label or one in tail position (none)
   "(defn ^i32 main [] (block :b (do (if false (break :b 7i32) 0i32) 3i32)))"
   "(defn ^i32 f [^i32 x] (block :b (let [y (if (> x 5) (break :b -1) (* x 2))] (+ y 1))))\n(defn ^i32 main [] (+ (f 3) (* 100 (f 9))))"
   "(defn ^i32 g [^i32 a ^i32 b] (- a b))\n(defn ^i32 main [] (+ 1 (block :b (g 10 (if true (break :b 40) 2)))))"
   "(defn ^i32 main [] (block :done (loop [^i32 i 0 ^i32 s 0] (let [t (if (> i 4) (break :done s) (+ s i))] (recur (+ i 1) t)))))"
   "(defn ^i32 main [] (block :o (+ 1 (block :i (+ 2 (if true (break :o 50) 3))))))"
   "(defn ^i32 main [] (block :b (+ 1 (block :b (+ 2 (if true (break :b 50) 3))))))"
   "(defn ^i32 main [] (block :b (if (if true (break :b 7i32) true) 1 2)))"
   "(defn ^i8 main [] (block :b (do (if true (break :b 1i8) 0i8) (+ 127i8 1i8))))"
   "(defn ^i8 main [] (block :b (do (if false (break :b 1i8) 0i8) (+ 127i8 1i8))))"
   "(defarray A 2 i32)\n(defn ^i32 main [] (let-mut [a (array-repeat A 0i32)] (block :b (do (set! (aget a (if true (break :b 9) 0u32)) 5) 1))))"
   "(defenum E [:a :b])\n(defn ^i32 f [^E e] (block :k (+ 1 (match e :a (break :k 10) :b 2))))\n(defn ^i32 main [] (+ (f :a) (* 100 (f :b))))"
   "(defn ^i32 f [^(? i32) x] (block :k (* 2 (if-some [v x] v (break :k -1)))))\n(defn ^i32 main [] (+ (f nil) (* 100 (f (some 3)))))"
   "(defn ^i32 main [] (let-mut [^i32 n 1] (+ (block :b (+ n (if (> n 0) (do (set! n 5) (break :b 100)) (set! n 2)))) n)))"
   "(defstruct P [^i32 a ^i32 b])\n(defn ^i32 main [] (block :b (. (P 1 (if true (break :b 8) 2)) :a)))"
   "(defn ^void bump [^(&mut i32) a] (block :b (do (if (> a 3) (break :b false) false) (set! a (+ a 1)) true)))\n(defn ^i32 main [] (let-mut [^i32 x 3] (bump x) (bump x) x))"
   ;; T513 (M3 rest): unions built and matched in and out of tail position,
   ;; payloads bound or ignored, compared, in arrays written through set!
   "(defunion D [:fwd] [:fire u32] [:vt u8])\n(defn ^D dec [^u32 k] (if (= k 0) :fwd (if (< k 10) [:vt (as u8 k)] [:fire k])))\n(defn ^u32 val [^D d] (match d :fwd 1 [:fire x] x [:vt v] (as u32 v)))\n(defn ^u32 main [] (+ (+ (val (dec 0)) (val (dec 7))) (* 100 (val (dec 300)))))"
   "(defunion D [:fwd] [:fire u32])\n(defn ^bool f [^D a ^D b] (= a b))\n(defn ^u32 main [] (+ (if (f [:fire 3] [:fire 3]) 1u32 0u32) (+ (if (f [:fire 3] [:fire 4]) 10u32 0u32) (+ (if (f :fwd [:fire 0]) 100u32 0u32) (if (not (f :fwd (if false :fwd [:fire 1]))) 1000u32 0u32)))))"
   "(defstruct K [^u8 mods ^u32 code ^bool down])\n(defunion D [:none] [:key K] [:id (? u16)])\n(defn ^u32 f [^D d] (+ (match d :none 0 [:key k] (+ (as u32 (. k :mods)) (if (. k :down) (. k :code) 0)) [:id i] (or-else (if-some [v i] (some (as u32 v)) nil) 7)) 1))\n(defn ^u32 main [] (+ (f [:key (K 2 40 true)]) (+ (* 100 (f [:id nil])) (* 1000 (f [:id (some 9u16)])))))"
   "(defunion D [:a] [:b u8])\n(defarray Ds 3 D)\n(defn ^u32 main [] (let-mut [ds (array-repeat Ds :a)] (set! (aget ds 1) [:b 200]) (loop [^u32 i 0 ^u32 n 0] {:max 4} (if (< i 3) (recur (+ i 1) (+ n (match (aget ds i) :a 1 [:b x] (as u32 x)))) n))))"
   "(defunion D [:a] [:b u8])\n(defn ^u8 f [^D d] (match d :a 0 [:b x] (+ x 100)))\n(defn ^u8 main [] (f [:b 200]))"
   ;; error unions: try! passes the error up and skips :ensures; ok, err,
   ;; match on :ok and :err, error sets matched as enums
   "(deferror Err [:Full :Gone])\n(defn ^(! u32 Err) add [^u32 x] (if (> x 3) (err :Full) (if (= x 0) (err :Gone) (ok (+ x 1)))))\n(defn ^(! u32 Err) twice [^u32 x] (let [y (try! (add x))] (ok (+ y (try! (add y))))))\n(defn ^u32 code [^(! u32 Err) r] (match r [:ok v] v [:err e] (match e :Full 100 :Gone 200)))\n(defn ^u32 main [] (+ (code (twice 1)) (+ (* 1000 (code (twice 3))) (* 10000 (code (twice 0))))))"
   "(deferror Err [:Full])\n(defn ^(! u32 Err) f [^u32 x] (if (> x 3) (err :Full) (ok x)))\n(defn ^(! u32 Err) g [^u32 x] {:ensures [false]} (ok (try! (f x))))\n(defn ^u32 main [] (match (g 9) :ok 1 :err 2))"
   "(deferror Err [:Full])\n(defn ^(! u32 Err) f [^u32 x] {:ensures [false]} (if (> x 3) (err :Full) (ok x)))\n(defn ^u32 main [] (match (f 1) :ok 1 :err 2))"
   "(deferror Err [:Full])\n(defunion D [:a] [:b u8])\n(defarray Ds 4 D)\n(defstruct T [^Ds ds ^usize n])\n(defn ^(! void Err) push [^(&mut T) t ^D d] (if (>= (. t :n) 4) (err :Full) (do (set! (aget (. t :ds) (. t :n)) d) (set! (. t :n) (+ (. t :n) 1)) (ok))))\n(defn ^(! void Err) push3 [^(&mut T) t] (try! (push t :a)) (try! (push t [:b 7])) (push t [:b 9]))\n(defn ^u32 main [] (let-mut [t (T (array-repeat Ds :a) 0)] (let [^u32 a (match (push3 t) :ok 1 [:err e] 2) ^u32 b (match (push3 t) :ok 10 :err 20)] (+ (+ a b) (+ (as u32 (. t :n)) (match (aget (. t :ds) 3) :a 1000 :b 2000))))))"
   "(deferror Err [:Bad])\n(defn ^(! u8 Err) f [^u8 x] (if (> x 9) (err :Bad) (ok (+ x 250))))\n(defn ^u8 main [] (match (f 8) [:ok v] v :err 0))"
   ;; an unread error or error union is discarded by address (emit/unused)
   "(deferror Err [:A])\n(defn ^(! u32 Err) g [] (err :A))\n(defn ^u32 f [^Err e ^(! u32 Err) r] (let [x (g)] 1))\n(defn ^u32 main [] (f :A (ok 2)))"
   ;; an enum backed by u8 behaves as any other
   "(defenum K u8 [:press :hold])\n(defstruct B [^K k ^u32 id])\n(defn ^u32 main [] (let [b (B :hold 4)] (+ (. b :id) (match (. b :k) :press 10 :hold 20))))"
   ;; T519 (T518's generator, seeds 1797458570846 and 1797458687752): a
   ;; generic's value parameter as a statement emitted _ = k; which Zig
   ;; rejects for a parameter also read; such a statement is dropped
   "(defgeneric G [T ^usize n ^i8 k] (defstruct G [^T v]) (defn ^G mk [^T x] (G x)) (defn ^T get [^G g] k (. g :v)) (defn ^i8 both [^G g] k k))\n(defn ^i8 main [] (let [^(G i8 2 5) g (G/mk 3i8)] (+ (G/get g) (G/both g))))"
   ;; a break whose value breaks to the same block with another type: the
   ;; checker let it through and Zig rejected it (seed 1798026298915, shrunk)
   "(defn ^i32 main [] (let [a (block :b (do (if true (break :b (if true (break :b -32768i16) (+ -2147483648i32 -32768))) -32768i16) -32768i16))] 0i32))"
   ;; verify threw "long overflow" on the range of a product with MIN (shrunk)
   "(defn ^i64 f [^i64 a] (* 0 (if (> a 0) 0 (min -9223372036854775808i64 -9223372036854775808i64))))\n(defn ^i64 main [] (f 5i64))"])
