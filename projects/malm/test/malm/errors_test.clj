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
   ["(defn ^i32 f [] 1)\n(defn ^i32 f [] 2)" "2:1: error E303"]])

(defn -main []
  (let [bad (for [[src want] cases
                  :let [got (try (m/checked src) "accepted"
                                 (catch clojure.lang.ExceptionInfo x
                                   (if (:malm/error (ex-data x)) (m/explain "x.malm" src x) (str "crash: " (ex-message x)))))]
                  :when (not (str/includes? got want))]
              (str "  " (pr-str src) "\n    want " want "\n    got  " got))]
    (if (seq bad)
      (do (println "FAIL error messages:") (run! println bad) false)
      (do (println (str "ok   error messages: " (count cases) " cases")) true))))
