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
   ["(defn ^i32 main [] (block :b (let [x (break :b 1)] x)))" "error E214"]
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
   ["(defn ^i32 main [] (as i32 (floor 0.1f32)))" "1:35: error E201: 0.1 is not exactly an f32"]
   ["(defn ^i32 main [] (as i32 (floor 1.5)))" "error E202: a float here needs a type"]
   ["(defn ^i32 main [] (quot 3.0f32 2.0f32))" "error E203"]
   ["(defn ^i32 main [] (/ 3 2))" "error E203: / wants floats, found i32: use quot"]
   ["(defn ^f32 f [^i64 x] (as f32 x))\n(defn ^i32 main [] 1)" "error E203: as f32 takes integers up to 32 bits"]
   ["(defstruct P [^i32 a] {:defaults {:b 1}})\n(defn ^i32 main [] 1)" "error E221: struct P has no field :b"]
   ["(defstruct P [^i32 a] {:defaults {:a (+ 1 2)}})\n(defn ^i32 main [] 1)" "error E220: a default is a literal or (uninit A)"]
   ["(defstruct P [^i32 a] {:methods {:go nope}})\n(defn ^i32 main [] 1)" "error E301: unknown function nope"]
   ["(defstruct P [^i32 a] {:methods {:a f}})\n(defn ^i32 f [^P p] 1)\n(defn ^i32 main [] 1)" "error E226: method a has a field's name"]])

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
   "(defn ^i32 h [^(&mut i32) a ^i32 b] (set! a b))\n(defn ^i32 main [] (let-mut [x 1i32 y 2i32] (h x (+ y 1))))"])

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
