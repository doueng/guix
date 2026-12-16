;; The plan's P1 language work (T519): each program runs in the reference
;; interpreter and as a ReleaseSafe binary, and both give the value it names.
(ns malm.p1-test
  (:require [clojure.string :as str]
            [malm.core :as core]
            [malm.emit :as emit]
            [malm.interp :as interp]
            [malm.zig :as z]))

(def fails (atom 0))

(defn check! [label ok? & [detail]]
  (if ok?
    (println "  OK:" label)
    (do (swap! fails inc)
        (println "  FAIL:" label (or detail "")))))

(defn agree!
  "Interpreter and ReleaseSafe binary both give want for src; the Zig source."
  [label stem src want]
  (let [chk (core/checked src)
        ir (interp/run chk)
        zsrc (emit/emit-program chk)
        b (z/build! zsrc stem "ReleaseSafe")
        zr (if (:bin b) (z/outcome (:bin b)) {:build-error (:error b)})]
    (check! (str label " (interp)") (= ir (if (keyword? want) {:trap want} {:value want})) ir)
    (check! (str label " (zig)") (= zr (if (keyword? want) {:trap want} {:value (str want)})) zr)
    zsrc))

(def sugar-src "
(defmacro inc! [p] `(set! ~p (+ ~p 1i32)))
(defmacro twice [& body] `(do ~@body ~@body))
(defmacro swap-in! [a b] `(let [t# ~a] (do (set! ~a ~b) (set! ~b t#))))
(defmacro def-add [nm k] `(defn ^i32 ~nm [^i32 a] (+ a ~k)))
(def-add add5 5i32)

(defn ^i32 classify [^i32 x]
  (cond (< x 0i32) -1i32
        :let [y (* x 2i32)]
        (> y 10i32) 2i32
        :some [z (if (= x 3i32) (some 7i32) nil)] z
        :else 0i32))

(defn ^i32 guarded [^(? i32) o ^i32 x]
  (guard! [(> x 0i32) -1i32
           :some [v o] -2i32
           :let [w (+ v x)]
           (and (< w 50i32) (> w 0i32) (not= w 13i32)) -3i32]
    (+ w 100i32)))

(defn ^i32 main []
  (let-mut [x 1i32 y 10i32]
    (twice (inc! x))
    (swap-in! x y)
    (+ (* 1000i32 (- x y))
       (+ (classify -5i32) (+ (classify 6i32) (+ (classify 3i32) (classify 1i32))))
       (guarded nil 1i32) (guarded (some 5i32) 0i32) (guarded (some 5i32) 2i32)
       (guarded (some 60i32) 1i32) (guarded (some 12i32) 1i32)
       (if (or false false (and true true true)) (add5 0i32) 0i32))))
")

(defn test-sugar []
  ;; 1000*(10-3) + (-1 + 2 + 7 + 0) + (-2 -1 +107 -3 -3) + 5
  (agree! "cond, guard!, variadic and/or, syntax-quote, name#" "p1_sugar" sugar-src
          (+ 7000 8 98 5)))

(defn -main [& _]
  (reset! fails 0)
  (println "p1_test:")
  (test-sugar)
  (zero? @fails))
