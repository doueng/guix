(ns varv.props-test
  (:require [clojure.test :refer [deftest is]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [varv.props :as props]))

(deftest audit-reach-catches-under-aimed-generator-and-passes-stratified
  (let [unaimed (prop/for-all [n (gen/choose 1 8)]
                  (props/reached! :single (= 1 n))
                  (props/reached! :multi (> n 1))
                  (pos? n))
        stratified (prop/for-all [n (gen/one-of [(gen/return 1) (gen/choose 2 8)])]
                     (props/reached! :single (= 1 n))
                     (props/reached! :multi (> n 1))
                     (pos? n))
        bad (props/audit-reach 30 unaimed #{:single :multi} :seeds 300 :start-seed 1)
        good (props/audit-reach 30 stratified #{:single :multi} :seeds 300 :start-seed 1)]
    (is (seq (get-in bad [:misses :single]))
        "uniform 1..8 across 30 trials has ~1.8% miss rate and must fail audit-reach")
    (is (empty? (:misses good))
        (str "stratified generator must hit every reach claim across 300 seeds: " (:misses good)))))

(deftest fast-budget-tops-up-before-failing-reach
  (let [calls (atom 0)
        prop (prop/for-all [_ (gen/return 0)]
               (let [k (swap! calls inc)]
                 (props/reached! :late (>= k 10))
                 true))
        res (with-redefs [props/fast? (constantly true)] ; test-hygiene: ok, exercise VARV_TEST_BUDGET=fast branch
              (props/check "fast top-up" 16 prop :reach #{:late}))]
    (is (:pass? res))
    (is (= 16 @calls))
    (is (contains? (:reached res) :late))))
