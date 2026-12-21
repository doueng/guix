;; Example tests: the checker rejects each program with the code and the
;; place a reader of the message needs, including macro provenance.
(ns malm.errors-test
  (:require [clojure.string :as str]
            [malm.core :as m]))

(def cases
  [["(defn ^u8 main [] 256)" "1:19: error E201"]
   ["(defn ^u8 main []\n  (let [x 1] x))" "2:11: error E202"]
   ["(defn ^i32 main [] (+ 1i32 1i64))" "error E203"]
   ["(defn ^i32 main [] (let [p a.b] 1))" "1:28: error E101"]
   ["(defn ^i32 main [] (do (recur) 1))" "error E212"]
   ;; T512: a break may leave an expression from inside a branch, but a
   ;; bare one there gives the expression no value
   ["(defn ^i32 main [] (block :b (let [x (break :b 1)] x)))" "error E205"]
   ["(defn ^i32 main [] (block :b (let [x (if true (break :c 1) 2i32)] x)))" "error E214: break outside block :c"]
   ["(defn ^i32 main [] (block :b (loop [^i32 i 0] {:bound (if true (break :b 1) 2i32)} (if (< i 2) (recur (+ i 1)) i))))" "error E214"]
   ["(defn ^i32 main [] (loop [i 0i32] (let [x (loop [] (recur))] x)))" "error E205"]
   ["(defn ^u8 main [] (trunc i8 1u16))" "error E203: expected u8, found i8"]
   ["(defn ^u16 main [] (trunc u16 1u8))" "error E215"]
   ["(defmacro twice [x] (list '+ x x))\n(defn ^u8 main []\n  (twice 300))" "3:3: error E201: 300 does not fit u8 (in the expansion of macro twice defined at x.malm:1:1)"]
   ["(defn ^i32 f [] 1)\n(defn ^i32 f [] 2)" "2:1: error E303"]
   ;; T500 review
   ["(defn ^i32 f [] 1)" "1:1: error E304: no main"]
   ["" "1:1: error E304: no main"]
   ["(defn ^i32 main [^i32 x] x)" "1:17: error E304: main takes no arguments"]
   ["(defmacro m [x] (undefined-fn x))\n(defn ^i32 main [] (m 1i32))" "1:1: error E109: defmacro m does not compile"]
   ["(defmacro m [1] 1)\n(defn ^i32 main [] 1i32)" "1:1: error E109"]
   ["(defmacro m [] (symbol (apply str (map char [97 46 98]))))\n(defn ^i32 main [] (let [a 1i32] (m)))" "2:34: error E101: dot inside symbol a.b"]
   ["(defmacro m [] (list 'block (keyword (apply str (map char [97 58 98]))) 1))\n(defn ^i32 main [] (m))" "2:20: error E102: bad keyword :a:b"]
   ["(defn ^i32 main [] (+ ^u8 1i32 2i32))" "1:23: error E218"]
   ["(defn ^i32 main [] (let [x 1i32] (as u8 ^i32 x)))" "error E218"]
   ["(defn ^i32 main [] (loop ^i32 [i 0i32] i))" "error E218"]
   ["(defn ^i32 main [] (let [x ^i32 1] x))" "error E218"]
   ["(defn ^i32 main [] (let [^u8 ^i32 x 1] x))" "1:26: error E106: two type tags"]
   ["(defn ^i32 f [^i32 a ^i32 a] a)\n(defn ^i32 main [] (f 1 2))" "1:22: error E219: parameter a named twice"]
   ["(defn ^i32 main [] (let [x (block :b (if true (break :b 1) 2))] x))" "1:60: error E202"]
   ["(defn ^i32 main [] (let [x (block :b (if true (break :b 1) 2i64))] x))" "error E203: expected i32, found i64"]
   ;; T503 (M1): set! writes only let-mut variables and &mut parameters
   ["(defn ^i32 main [] (let [x 1i32] (set! x 2)))" "1:40: error E223: x is not mutable"]
   ["(defn ^i32 f [^i32 a] (set! a 2))\n(defn ^i32 main [] (f 1))" "1:29: error E223: a is not mutable"]
   ["(defn ^i32 main [] (let-mut [x 1i32] (let [x 2i32] (set! x 3))))" "error E223: x is not mutable"]
   ["(defn ^i32 main [] (let-mut [x 1i32] (set! (+ x 1) 2)))" "error E223: set! writes a let-mut name"]
   ["(defn ^i32 main [] (let-mut [x 1i32] (loop [^i32 i 0] {:bound (set! x 3)} i)))" "error E224"]
   ["(defn ^void f [^(&mut i32) a] (set! a 1))\n(defn ^i32 main [] (let [x 1i32] (f x) x))" "2:37: error E225: f borrows argument 1 as &mut"]
   ["(defn ^void g [^(&mut i32) a ^(&mut i32) b] (set! a b))\n(defn ^i32 main [] (let-mut [x 1i32] (g x x) x))" "error E225"]
   ["(defn ^i32 h [^(&mut i32) a ^i32 b] (set! a b))\n(defn ^i32 main [] (let-mut [x 1i32] (h x (+ x 1))))" "error E225: h: an argument borrowed as &mut is also used"]
   ["(defn ^void f [^(&mut i64) a] (set! a 1))\n(defn ^i32 main [] (let-mut [x 1i32] (f x) x))" "error E203: expected i64, found i32"]
   ["(defn ^void f [^(&mut Nope) a] 1i32)\n(defn ^i32 main [] 1)" "error E206"]
   ["(defn ^void main [] 1i32)" "error E304: main returns a value"]
   ["(defn ^i32 main [] (uninit i32))" "error E206: uninit wants an array type"]
   ;; T503: f32 and struct :defaults / :methods
   ["(defn ^i32 main [] (as i32 (floor 1.000000059604644775390625f32)))" "1:35: error E201: 1.000000059604644775390625 lies halfway between two f32s"]
   ["(defn ^i32 main [] (as i32 (floor 3.5e38f32)))" "error E201: 3.5e38 is past the largest f32"]
   ["(defn ^i32 main [] (as i32 (sqrt 4)))" "error E202"]
   ["(defn ^i32 main [] (sqrt 4i32))" "error E203: sqrt wants a float, found i32"]
   ["(defn ^i32 main [] (as i32 (min 1.0f32 2.0f64)))" "error E203"]
   ["(defn ^i32 main [] (as i32 (floor 1.5)))" "error E202: a float here needs a type"]
   ["(defn ^i32 main [] (quot 3.0f32 2.0f32))" "error E203"]
   ["(defn ^i32 main [] (/ 3 2))" "error E203: / wants floats, found i32: use quot"]
   ;; T519: ns and :require; a dotted name only in an ns form
   ["(defn ^i32 main [] (let [a.b 1i32] a.b))" "error E101: dot inside symbol a.b"]
   ["(defmacro m [] 'x.y) (defn ^i32 main [] (m))" "error E101: dot inside symbol x.y"]
   ["(ns app.main (:require [app.nowhere :as n]))\n(defn ^i32 main [] 1i32)" "error E301: cannot find module app.nowhere"]
   ["(ns app.main (:require [app.nowhere n]))\n(defn ^i32 main [] 1i32)" "error E207: a :require wants [other.name :as alias]"]
   ["(ns app.main (:use [app.x :as n]))\n(defn ^i32 main [] 1i32)" "error E207: ns takes (:require [other.name :as alias] ...) clauses"]
   ["(ns app.main)\n(ns app.other)\n(defn ^i32 main [] 1i32)" "error E207: one ns form per file"]
   ;; T519: aget-ref borrows its array's root for the let's scope
   ["(defstruct P [^i32 a]) (defarray A 2 P) (defn ^i32 main [] (let-mut [a (array A (P 1i32) (P 2i32))] (let [p (aget-ref a 1u32)] (set! (aget a 0u32) (P 3i32)) (. p :a))))" "error E234: cannot write here: p borrows an element of it (aget-ref)"]
   ["(defstruct P [^i32 a]) (defarray A 2 P) (defn ^void f [^(&mut A) a] (set! (aget a 0u32) (P 0i32))) (defn ^i32 main [] (let-mut [a (array A (P 1i32) (P 2i32))] (let [p (aget-ref a 1u32)] (f a) (. p :a))))" "error E234: cannot write here: p borrows an element of it (aget-ref)"]
   ["(defstruct P [^i32 a]) (defarray A 2 P) (defn ^i32 main [] (let [a (array A (P 1i32) (P 2i32))] (. (aget-ref a 1u32) :a)))" "error E234: aget-ref binds a let name"]
   ["(defstruct P [^i32 a]) (defarray A 2 P) (defn ^i32 main [] (let-mut [a (array A (P 1i32) (P 2i32)) p (aget-ref a 0u32)] 0i32))" "error E234: aget-ref binds a let name, not a let-mut one"]
   ["(defstruct P [^i32 a]) (defarray A 2 P) (defn ^A mk [] (array A (P 1i32) (P 2i32))) (defn ^i32 main [] (let [p (aget-ref (mk) 1u32)] (. p :a)))" "error E234: aget-ref wants an array named by a local or its fields"]
   ;; T519: cond, guard! and syntax-quote
   ["(defn ^i32 main []\n  (cond true 1i32))" "2:3: error E112: cond wants an :else clause last"]
   ["(defn ^i32 main [] (cond true 1i32 :else 2i32 false 3i32))" "error E112: cond :else must be the last clause"]
   ["(defn ^i32 main [] (cond true))" "error E112: cond wants a test and a value"]
   ["(defn ^i32 main [] (guard! [true] 1i32))" "error E112: guard! wants a test and a value"]
   ["(defn ^i32 main [] (guard! [:some [1 2] 0i32] 1i32))" "error E112: guard! :some wants [name expr]"]
   ["(defn ^i32 main [] (guard! [true 0i32]))" "error E112: guard! wants a clause vector and a body"]
   ["(defmacro m [x] `(+ ~@x 1))\n(defn ^i32 main [] (m 1))" "error E111: macro m threw"]
   ["(defmacro m [x] ~x)\n(defn ^i32 main [] (m 1))" "1:1: error E109"]
   ["(defn ^f32 f [^i64 x] (as f32 x))\n(defn ^i32 main [] 1)" "error E203: as f32 takes integers up to 32 bits"]
   ["(defstruct P [^i32 a] {:defaults {:b 1}})\n(defn ^i32 main [] 1)" "error E221: struct P has no field :b"]
   ["(defstruct P [^i32 a] {:defaults {:a (+ 1 2)}})\n(defn ^i32 main [] 1)" "error E220: a default is a literal, (uninit A), (empty-buf T)"]
   ["(defstruct P [^i32 a] {:methods {:go nope}})\n(defn ^i32 main [] 1)" "error E301: unknown function nope"]
   ["(defstruct P [^i32 a] {:methods {:a f}})\n(defn ^i32 f [^P p] 1)\n(defn ^i32 main [] 1)" "error E226: method a has a field's name"]
   ;; T505 (M3): enums, optionals, slices, usize and constants
   ["(defenum C [:a :b])\n(defn ^i32 main [] (let [x :a] 1))" "2:28: error E202: an enum variant here needs a type"]
   ["(defenum C [:a :b])\n(defn ^i32 main [] (let [^C x :z] 1))" "2:31: error E228: enum C has no variant :z"]
   ["(defenum C [:a :b])\n(defn ^i32 main [] (let [^i32 x :a] x))" "error E203: expected i32, found :a"]
   ["(defenum C [:a :b])\n(defn ^i32 main [] (let [^C c :a] (match c :a 1)))" "2:35: error E229: match misses :b"]
   ["(defenum C [:a :b])\n(defn ^i32 main [] (let [^C c :a] (match c :a 1 :b 2 :a 3)))" "error E229: match names :a twice"]
   ["(defenum C [:a :b])\n(defn ^i32 main [] (let [^C c :a] (match c :a 1 :q 2)))" "error E228"]
   ["(defn ^i32 main [] (match 1i32 :a 1))" "error E203: match wants an enum, a union or an error union, found i32"]
   ["(defenum C [:a :a])\n(defn ^i32 main [] 1)" "1:16: error E219: variant :a named twice"]
   ["(defenum C [a])\n(defn ^i32 main [] 1)" "error E207: defenum wants"]
   ["(defn ^i32 main [] (let [x nil] 1))" "error E202: nil here needs a type"]
   ["(defn ^i32 main [] (let [^i32 x nil] x))" "error E203: expected i32, found nil"]
   ["(defn ^i32 main [] (let [^(? i32) x 1i32] 1))" "error E203: expected (? i32), found i32"]
   ["(defn ^i32 main [] (or-else 1i32 2i32))" "error E203: or-else wants an optional"]
   ["(defn ^i32 main [] (if-some [x 1i32] x 0))" "error E203: if-some wants an optional"]
   ["(defn ^i32 main [] (let [^(? (? i32)) x nil] 1))" "error E206"]
   ["(defstruct S [^(slice i32) s])\n(defn ^i32 main [] 1)" "1:15: error E227: a field cannot be a slice"]
   ["(defarray A 2 i32)\n(defn ^(slice i32) f [^A a] (subslice a 0 1))\n(defn ^i32 main [] 1)" "2:7: error E227: a return value cannot be a slice"]
   ["(defarray A 2 i32)\n(defn ^usize main [] (let [a (array-repeat A 1i32)] (len (subslice a 0 1))))" "2:68: error E227: subslice takes an array parameter or a slice, not the local a"]
   ["(defarray A 2 i32)\n(defn ^void f [^(&mut A) a] (len (subslice a 0 1)))\n(defn ^i32 main [] 1)" "error E227: subslice cannot take a"]
   ["(defarray A 2 i32)\n(defn ^bool f [^A a] (= (subslice a 0 1) (subslice a 0 1)))\n(defn ^i32 main [] 1)" "error E203: = cannot compare slices"]
   ["(defarray A 2 i32)\n(defn ^i32 f [^A a] (set! (aget (subslice a 0 1) 0) 1))\n(defn ^i32 main [] 1)" "error E223"]
   ["(defn ^usize main [] (len 1i32))" "error E203: len wants a slice, a buf or an array"]
   ["(defconst ^u8 K 256)\n(defn ^u8 main [] K)" "1:17: error E201: 256 does not fit u8"]
   ["(defconst ^u8 K (quot 4 2))\n(defn ^u8 main [] K)" "error E220: a constant expression takes + - *, not quot"]
   ;; T717: :max takes a literal or a defconst name, never a runtime value
   ["(defn ^i32 main [] (let [n 3usize] (for-range [i 0usize n] {:max n} 1i32) 1i32))" "error E220: :max wants an integer between 1 and 1000000 or a constant name"]
   ["(defconst ^u8 K (* 16 16))\n(defn ^u8 main [] K)" "error E201: 256 does not fit u8"]
   ["(defconst ^u8 K (+ 1 x))\n(defn ^u8 main [] K)" "error E302"]
   ["(defconst ^f32 K (+ 1.0 2.0))\n(defn ^u8 main [] 1)" "error E220: defconst wants a literal, or + - *"]
   ["(defconst ^u8 K 1)\n(defn ^u8 K [] 2)\n(defn ^u8 main [] K)" "error E303: defined twice: K"]
   ["(defarray Ss 2 (? S))\n(defstruct S [^Ss next])\n(defn ^i32 main [] 1)" "error E222: cyclic value type"]
   ;; T511: allocation is a capability, generics name their instances
   ["(defn ^usize main [] (if-some [b (alloc u8 4)] (len b) 0))" "1:34: error E230: alloc needs an allocator: mark the defn ^:alloc"]
   ["(defn ^:alloc ^usize f [] 0)\n(defn ^usize main [] (f))" "2:22: error E230: f allocates: mark the calling defn ^:alloc"]
   ["(defn ^void f [^(buf u8) b] (free! b))\n(defn ^i32 main [] 1)" "error E230: free! needs an allocator"]
   ["(defn ^:alloc ^i32 main [] (if-some [b (alloc i32 2)] (do (set! (aget b 0) 1) 0) 1))" "error E223: b is not mutable"]
   ["(defn ^bool f [^(buf u8) a] (= a a))\n(defn ^i32 main [] 1)" "error E203: = cannot compare (buf u8)"]
   ["(defn ^:fast ^i32 main [] 1)" "error E220: unknown flag ^:fast"]
   ["(defn ^i32 f [^:alloc ^i32 x] x)\n(defn ^i32 main [] 1)" "1:15: error E218: ^:alloc belongs on a defn name"]
   ["(defgeneric Box [T ^u8 n] {:requires [(> n 0)]} (defstruct Box [^T v]) (defn ^Box mk [^T v] (Box v)) (defn ^T get [^Box x] (. x :v)) (defn- ^T hid [^Box x] (. x :v)))\n(defn ^i32 main [] (let [^(Box i32 0) x (Box/mk 1)] 1))" "error E231: (Box i32 0) breaks Box's :requires"]
   ["(defgeneric Box [T ^u8 n] {:requires [(> n 0)]} (defstruct Box [^T v]) (defn ^Box mk [^T v] (Box v)) (defn ^T get [^Box x] (. x :v)) (defn- ^T hid [^Box x] (. x :v)))\n(defn ^i32 main [] (let [^(Box i32 300) x (Box/mk 1)] 1))" "error E201: 300 does not fit u8"]
   ["(defgeneric Box [T ^u8 n] {:requires [(> n 0)]} (defstruct Box [^T v]) (defn ^Box mk [^T v] (Box v)) (defn ^T get [^Box x] (. x :v)) (defn- ^T hid [^Box x] (. x :v)))\n(defn ^i32 main [] (let [^(Box (? i32) 1) x (Box/mk nil)] 1))" "error E206: (? i32) cannot be a type argument"]
   ["(defgeneric Box [T ^u8 n] {:requires [(> n 0)]} (defstruct Box [^T v]) (defn ^Box mk [^T v] (Box v)) (defn ^T get [^Box x] (. x :v)) (defn- ^T hid [^Box x] (. x :v)))\n(defn ^i32 f [^Box b] 1)\n(defn ^i32 main [] 1)" "error E206: Box is generic"]
   ["(defgeneric Box [T ^u8 n] {:requires [(> n 0)]} (defstruct Box [^T v]) (defn ^Box mk [^T v] (Box v)) (defn ^T get [^Box x] (. x :v)) (defn- ^T hid [^Box x] (. x :v)))\n(defn ^i32 main [] (Box/hid (Box/mk 1i32)))" "error E301: unknown function Box/hid"]
   ["(defgeneric Box [T ^u8 n] {:requires [(> n 0)]} (defstruct Box [^T v]) (defn ^Box mk [^T v] (Box v)) (defn ^T get [^Box x] (. x :v)) (defn- ^T hid [^Box x] (. x :v)))\n(defn ^i32 main [] (let [x (Box/mk 1)] 1))" "error E241: Box/mk: cannot tell T, n of Box here"]
   ["(defgeneric Box [T ^u8 n] {:requires [(> n 0)]} (defstruct Box [^T v]) (defn ^Box mk [^T v] (Box v)) (defn ^T get [^Box x] (. x :v)) (defn- ^T hid [^Box x] (. x :v)))\n(defn ^i32 main [] (let [^(Box i32 2) x (Box/mk 1)] (Box/get x 1)))" "error E209"]
   ["(defgeneric G [T] (defstruct G [^T v]) (defn ^bool same [^G a ^T x] (= (. a :v) x)))\n(defn ^i32 main [] 1)" "error E203: = cannot compare T"]
   ["(defgeneric G [T] (defn ^i32 f [] 1))\n(defn ^i32 main [] 1)" "error E207: defgeneric G wants one (defstruct G ...)"]
   ["(defgeneric G [T ^f32 x] (defstruct G [^T v]))\n(defn ^i32 main [] 1)" "error E204: a value parameter wants an integer type"]
   ["(defgeneric G [T ^u8 n] {:requires [(> (quot n 2) 0)]} (defstruct G [^T v]))\n(defn ^i32 main [] 1)" "error E220: a generic's :requires"]
   ;; T513 (M3 rest): unions, error sets and error unions, enum backing
   ["(defunion U [:a] [:b i32])\n(defn ^U f [] :b)\n(defn ^i32 main [] 1)" "2:15: error E232: :b carries a i32: write [:b value]"]
   ["(defunion U [:a] [:b i32])\n(defn ^U f [] [:a 1])\n(defn ^i32 main [] 1)" "error E232: :a carries no value"]
   ["(defunion U [:a] [:b i32])\n(defn ^U f [] [:c 1])\n(defn ^i32 main [] 1)" "error E228: union U has no variant :c"]
   ["(defunion U [:a] [:b i32])\n(defn ^U f [] [:b 1 2])\n(defn ^i32 main [] 1)" "error E209"]
   ["(defunion U [:a] [:b i32])\n(defn ^i32 main [] (let [x [:b 1i32]] 1))" "error E202: a union value here needs a type"]
   ["(defunion U [:a] [:b i32])\n(defn ^i32 f [^U u] (match u [:a x] 1 :b 2))\n(defn ^i32 main [] 1)" "error E232: :a carries no value to bind"]
   ["(defunion U [:a] [:b i32])\n(defn ^i32 f [^U u] (match u [:b x] x))\n(defn ^i32 main [] 1)" "error E229: match misses :a"]
   ["(defunion U [:a] [:b i32])\n(defn ^i32 f [^U u] (match u [:b 1] 1 :a 2))\n(defn ^i32 main [] 1)" "error E207: a match pattern is :variant or [:variant name]"]
   ["(defunion U [:a] [:a i32])\n(defn ^i32 main [] 1)" "error E219: variant :a named twice"]
   ["(defunion U [:a] [:b (slice i32)])\n(defn ^i32 main [] 1)" "error E227: a payload cannot be a slice"]
   ["(defunion U [:a] [:b U])\n(defn ^i32 main [] 1)" "error E222: cyclic value type"]
   ["(defunion U [a])\n(defn ^i32 main [] 1)" "error E207: defunion wants"]
   ["(defenum K u1 [:a])\n(defn ^i32 main [] 1)" "error E206"]
   ["(defenum K u8 [:a :b])\n(defenum J bool [:a])\n(defn ^i32 main [] 1)" "error E206: an enum's backing type is an integer type, not bool"]
   ["(defenum K i8 [:a :b :c :d :e :f :g :h :i :j :k :l :m :n :o :p :q :r :s :t :u :v :w :x :y :z :aa :ab :ac :ad :ae :af :ag :ah :ai :aj :ak :al :am :an :ao :ap :aq :ar :as :at :au :av :aw :ax :ay :az :ba :bb :bc :bd :be :bf :bg :bh :bi :bj :bk :bl :bm :bn :bo :bp :bq :br :bs :bt :bu :bv :bw :bx :by :bz :ca :cb :cc :cd :ce :cf :cg :ch :ci :cj :ck :cl :cm :cn :co :cp :cq :cr :cs :ct :cu :cv :cw :cx :cy :cz :da :db :dc :dd :de :df :dg :dh :di :dj :dk :dl :dm :dn :do :dp :dq :dr :ds :dt :du :dv :dw :dx :dy :dz :ea])\n(defn ^i32 main [] 1)" "error E201: 131 variants do not fit i8"]
   ["(defenum C [:a])\n(defn ^(! i32 C) f [] (ok 1))\n(defn ^i32 main [] 1)" "error E206: (! T E) wants a deferror for E, not C"]
   ["(deferror E [:x])\n(defn ^(! (slice i32) E) f [] (ok 1))\n(defn ^i32 main [] 1)" "error E206"]
   ["(deferror E [:x])\n(defn ^(? (! i32 E)) f [] nil)\n(defn ^i32 main [] 1)" "error E206"]
   ["(deferror E [:x])\n(defn ^i32 main [] (let [x (ok 1i32)] 1))" "error E202: ok builds an error union"]
   ["(deferror E [:x])\n(defn ^i32 main [] (err :x))" "error E203: err builds an error union: expected i32"]
   ["(deferror E [:x])\n(defn ^(! i32 E) f [] (err :y))\n(defn ^i32 main [] 1)" "error E228: enum E has no variant :y"]
   ["(deferror E [:x])\n(defn ^(! void E) f [] (ok 1))\n(defn ^i32 main [] 1)" "error E209: ok takes 0 arguments"]
   ["(deferror E [:x])\n(defn ^(! i32 E) f [] (ok 1))\n(defn ^i32 main [] (try! (f)))" "3:20: error E203: try! passes E up: the function must return (! T E)"]
   ["(deferror E [:x])\n(deferror F [:y])\n(defn ^(! i32 E) f [] (ok 1))\n(defn ^(! i32 F) g [] (ok (try! (f))))\n(defn ^i32 main [] 1)" "error E203: try! passes E up"]
   ["(deferror E [:x])\n(defn ^(! i32 E) f [] (ok 1))\n(defn ^(! i32 E) g [] {:requires [(= 1 (try! (f)))]} (ok 1))\n(defn ^i32 main [] 1)" "error E203: try! passes E up"]
   ["(deferror E [:x])\n(defn ^i32 f [] (try! 1i32))\n(defn ^i32 main [] 1)" "error E203: try! wants an error union, found i32"]
   ["(deferror E [:x])\n(defn ^(! void E) f [] (ok))\n(defn ^i32 main [] (f) 1)" "3:20: error E233: an error union is not dropped: try! it or match it"]
   ["(deferror E [:x])\n(defn ^(! i32 E) f [] (ok 1))\n(defn ^bool main [] (= (f) (f)))" "error E203: = cannot compare error unions"]
   ["(deferror E [:x])\n(defn ^(! i32 E) f [] (ok 1))\n(defn ^i32 main [] (match (f) [:ok v] v [:err e] 0 :ok 2))" "error E229: match names :ok twice"]
   ["(deferror E [:x])\n(defn ^(! void E) f [] (ok))\n(defn ^i32 main [] (match (f) [:ok v] 1 :err 0))" "error E232: :ok carries no value to bind"]
   ["(deferror E [:x])\n(defn ^E f [] :x)\n(defn ^i32 main [] (f) 1)" "3:20: error E233: an error is not dropped: match it"]
   ["(defstruct P [^i32 a] {:defaults {:a (rt)}})\n(defn ^i32 rt [] 1)\n(defn ^i32 main [] 1)" "error E220: a default is a literal"]
   ;; with T511: no error union as a type argument; a union holding a buf is not compared
   ["(defgeneric G [T] (defstruct G [^T v]))\n(deferror E [:x])\n(defn ^i32 f [^(G (! i32 E)) g] 1)\n(defn ^i32 main [] 1)" "error E206: (! i32 E) cannot be a type argument"]
   ["(defunion U [:a] [:b (buf u8)])\n(defn ^bool f [^U x] (= x x))\n(defn ^i32 main [] 1)" "error E203: = cannot compare U"]])

(def accepted
  "Programs the T500 fixes must keep accepting: tags where they belong, and
  blocks whose type comes from a later break or the fallthrough."
  ["(defn ^i32 main [] (let [^i32 x 1 y 2i32] (+ x y)))"
   "(defn ^i32 main [] (loop [^i32 i 0 ^u8 n 1] (if (< i 3) (recur (+ i 1) n) i)))"
   "(defn ^i32 f [^i32 a ^i32 b] (- a b))\n(defn ^i32 main [] (f 1 2))"
   "(defn ^i32 main [] (let [x (block :b (if true (break :b 1) 2i32))] x))"
   "(defn ^i32 main [] (let [x (block :b (if false 2i32 (break :b 1)))] x))"
   "(defn ^i32 main [] (let [x (block :b (if true (break :b 1) (break :b 2i32)))] x))"
   "(defmacro m [] (list '+ '1i32 (symbol (apply str (map char [120])))))\n(defn ^i32 main [] (let [x 2i32] (m)))"
   "(defn ^void f [^(&mut i32) a] (set! a 1))\n(defn ^void g [^(&mut i32) b] (f b))\n(defn ^i32 main [] (let-mut [x 0i32] (g x) x))"
   "(defn ^i32 h [^(&mut i32) a ^i32 b] (set! a b))\n(defn ^i32 main [] (let-mut [x 1i32 y 2i32] (h x (+ y 1))))"
   ;; T505: a variant or nil takes its type from the other operand or branch
   "(defenum C [:a :b])\n(defn ^bool f [^C c] (= :a c))\n(defn ^i32 main [] 1)"
   "(defn ^bool f [^(? i32) x] (= nil x))\n(defn ^i32 main [] 1)"
   ;; T503 wave 1 (limits, ui_motion): rounded f32 literals and folded constants
   "(defconst ^f32 K 0.1)\n(defn ^i32 main [] (as i32 (* K 10.0f32)))"
   "(defconst ^u64 K (* 64 1024 1024))\n(defconst ^u64 J (- (+ K 1) 2))\n(defn ^u64 main [] J)"
   "(defn ^(? i32) f [^bool b] (if b nil (some 1i32)))\n(defn ^i32 main [] 1)"
   "(defenum C [:a :b])\n(defn ^C f [^C c] (match c :a :b :b (if true :a :b)))\n(defn ^i32 main [] 1)"
   "(defstruct B [^i32 x])\n(defarray Os 2 (? B))\n(defn ^i32 f [^(slice (? B)) s] (if-some [b (aget s 0)] (. b :x) 0))\n(defn ^i32 g [^Os o] (f (subslice o 0 2)))\n(defn ^i32 main [] 1)"
   ;; T511: a generic's parameters come from the expected type, then the
   ;; arguments; an instance names a type anywhere a type goes
   "(defgeneric Box [T ^u8 n] {:requires [(> n 0)]} (defstruct Box [^T v]) (defn ^Box mk [^T v] (Box v)) (defn ^T get [^Box x] (. x :v)) (defn- ^T hid [^Box x] (. x :v)))\n(defn ^i32 main [] (let [^(Box i32 2) b (Box/mk 5)] (Box/get b)))"
   "(defgeneric Box [T ^u8 n] {:requires [(> n 0)]} (defstruct Box [^T v]) (defn ^Box mk [^T v] (Box v)) (defn ^T get [^Box x] (. x :v)) (defn- ^T hid [^Box x] (. x :v)))\n(defn ^(Box i8 1) f [^i8 v] (Box/mk v))\n(defn ^i8 main [] (Box/get (f -3)))"
   "(defgeneric Box [T ^u8 n] {:requires [(> n 0)]} (defstruct Box [^T v]) (defn ^Box mk [^T v] (Box v)) (defn ^T get [^Box x] (. x :v)) (defn- ^T hid [^Box x] (. x :v)))\n(defstruct H [^(Box u8 3) b])\n(defn ^u8 main [] (Box/get (. (H (Box/mk 7)) :b)))"
   "(defgeneric Box [T ^u8 n] {:requires [(> n 0)]} (defstruct Box [^T v]) (defn ^Box mk [^T v] (Box v)) (defn ^T get [^Box x] (. x :v)) (defn- ^T hid [^Box x] (. x :v)))\n(defn ^bool f [^(&mut (Box i32 1)) b] true)\n(defn ^i32 main [] 1)"
   "(defn ^:alloc ^usize main [] (if-some [b (alloc u8 4)] (let-mut [c b] (set! (aget c 0) 1u8) (free! c) 4) 0))"
   ;; T513: a union value takes its type from the other operand or branch;
   ;; constant defaults of arrays and structs
   "(defunion U [:a] [:b i32])\n(defn ^bool f [^U u] (and (= :a u) (not= [:b 1] u)))\n(defn ^i32 main [] 1)"
   "(defunion U [:a] [:b i32])\n(defn ^U f [^bool c] (if c [:b 1] :a))\n(defn ^i32 main [] 1)"
   "(defenum K u8 [:a :b])\n(defstruct P [^K k ^i32 n])\n(defarray Ps 3 P)\n(defstruct Q [^Ps ps ^(? u16) l] {:defaults {:ps (array-repeat Ps (P :b 0)) :l nil}})\n(defn ^i32 main [] 1)"
   "(deferror E [:x :y])\n(defn ^(! void E) f [^i32 a] (if (> a 0) (ok) (err :y)))\n(defn ^(! i32 E) g [] (try! (f 1)) (ok 2))\n(defn ^i32 main [] (match (g) [:ok v] v [:err e] (match e :x 0 :y 1)))"])

(defn outcome [src]
  (try (m/checked src) "accepted"
       (catch clojure.lang.ExceptionInfo x
         (if (:malm/error (ex-data x)) (m/explain "x.malm" src x) (str "crash: " (ex-message x))))
       (catch Exception x (str "crash: " x))))

(defn -main []
  (let [bad (concat
             (for [[src want] cases
                   :let [got (outcome src)]
                   :when (not (str/includes? got want))]
               (str "  " (pr-str src) "\n    want " want "\n    got  " got))
             (for [src accepted
                   :let [got (outcome src)]
                   :when (not= got "accepted")]
               (str "  " (pr-str src) "\n    want accepted\n    got  " got)))]
    (if (seq bad)
      (do (println "FAIL error messages:") (run! println bad) false)
      (do (println (str "ok   error messages: " (count cases) " rejected, " (count accepted) " accepted")) true))))
