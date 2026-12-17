(ns rexmux.schema-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [rexmux.props :refer [trials]]
            [rexmux.schema :as s]))

(def split {:type "object"
            :properties {:session_id {:type "string"}
                         :direction {:type "string" :enum ["left" "right"]}
                         :ratio {:type "integer" :minimum 1 :maximum 99}
                         :layout {:type ["null" "object"]}}
            :required ["session_id" "direction"]
            :additionalProperties false})

(deftest valid-arguments-pass
  (is (= [] (s/errors split {:session_id "s" :direction "left" :ratio 30 :layout nil}))))

(deftest each-rule-is-enforced
  (is (= [[:direction]] (map :path (s/errors split {:session_id "s"}))))
  (is (= [[:direction]] (map :path (s/errors split {:session_id "s" :direction "up"}))))
  (is (= [[:ratio]] (map :path (s/errors split {:session_id "s" :direction "left" :ratio 0}))))
  (is (= [[:ratio]] (map :path (s/errors split {:session_id "s" :direction "left" :ratio "30"}))))
  (is (= [[:bogus]] (map :path (s/errors split {:session_id "s" :direction "left" :bogus 1}))))
  (is (seq (s/errors {:type "number" :minimum 0 :maximum 10} Double/NaN)) "NaN is rejected for number bounds"))

(deftest minibuffer-text-is-read-as-the-argument-type
  (is (= 30 (s/coerce {:type "integer"} "30")))
  (is (true? (s/coerce {:type "boolean"} "yes")))
  (is (= "left" (s/coerce {:type "string"} "left")))
  (let [huge "999999999999999999999999999999"
        huge-num (apply str (repeat 400 \9))]
    (is (= huge (s/coerce {:type "integer"} huge)) "integer overflow preserves original text")
    (is (= huge-num (s/coerce {:type "number"} huge-num)) "double overflow preserves original text")))

(deftest property-schema-errors-enforces-bounds-nan-enum-and-items
  (let [seen (atom #{})
        r (tc/quick-check
           (trials 250)
           (prop/for-all [lo (gen/choose -100 50)
                          span (gen/choose 0 100)
                          v (gen/one-of [(gen/choose -150 200)
                                         (gen/double* {:min -150.0 :max 200.0 :NaN? true :infinite? false})
                                         (gen/return Double/NaN)
                                         (gen/elements ["bad" nil true])])]
             (let [hi (+ lo span)
                   sc {:type "number" :minimum lo :maximum hi}
                   errs (s/errors sc v)
                   valid? (and (number? v) (not (Double/isNaN (double v))) (<= lo v hi))]
               (when (and (number? v) (Double/isNaN (double v))) (swap! seen conj :nan))
               (when valid? (swap! seen conj :valid))
               (when (and (number? v) (not (Double/isNaN (double v))) (not valid?)) (swap! seen conj :out-of-bounds))
               (when (not (number? v)) (swap! seen conj :wrong-type))
               (= valid? (empty? errs)))))]
    (is (:pass? r) (pr-str (select-keys r [:seed :shrunk])))
    (is (= #{:nan :valid :out-of-bounds :wrong-type} @seen))))

(deftest property-coerce-roundtrips-and-preserves-unparseable-or-overflow
  (let [seen (atom #{})
        r (tc/quick-check
           (trials 250)
           (prop/for-all [kind (gen/elements [:int :int-overflow :num :num-overflow :bool :non-match])
                          n (gen/choose -100000 100000)
                          d (gen/double* {:min -1000.0 :max 1000.0 :NaN? false :infinite? false})
                          b gen/boolean]
             (swap! seen conj kind)
             (case kind
               :int (= n (s/coerce {:type "integer"} (str " " n " ")))
               :int-overflow (let [big (str "9999999999999999999999999" (abs n))]
                               (= big (s/coerce {:type "integer"} big)))
               :num (let [txt (format "%.4f" (double d))
                          got (s/coerce {:type "number"} txt)]
                      (and (number? got) (< (abs (- got (parse-double txt))) 1e-9)))
               :num-overflow (let [big (str (apply str (repeat 350 \9)) (abs n))]
                               (= big (s/coerce {:type "number"} big)))
               :bool (= b (s/coerce {:type "boolean"} (if b "yes" "no")))
               :non-match (let [txt "not-a-number"]
                            (= txt (s/coerce {:type "integer"} txt))))))]
    (is (:pass? r) (pr-str (select-keys r [:seed :shrunk])))
    (is (= #{:int :int-overflow :num :num-overflow :bool :non-match} @seen))))
