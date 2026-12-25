(ns skal.stream-test
  (:require [clojure.test :refer [deftest is]]
            [clojure.string :as str]
            [skal.stream :as stream]))

(defn- gated-seq [n gate]
  (letfn [(step [i]
            (lazy-seq
             (when (< i n)
               (when (= i 1) @gate)
               (cons (str "line-" i) (step (inc i))))))]
    (step 0)))

(deftest slow-seqs-stream
  (let [out (atom [])
        gate (promise)
        r (binding [stream/*wait-ms* 15]
            (stream/print-seq! (gated-seq 4 gate) {:max-rows 20}
                               #(do (swap! out conj %) (deliver gate true))))]
    (is (= :streamed r))
    (is (= ["line-0" "line-1" "line-2" "line-3"] (mapcat str/split-lines @out)))
    (is (< 1 (count @out)) "printed in more than one piece")))

(deftest fast-seqs-print-one-screen
  (let [out (atom [])
        r (stream/print-seq! (map str (range)) {:max-rows 5} #(swap! out conj %))]
    (is (= :screen r))
    (is (= ["0" "1" "2" "3" "4" "… more (showing 5)"] (str/split-lines (first @out))))))

(deftest streamed-maps-keep-one-header
  (let [out (atom [])
        gate (promise)
        rows (map (fn [s] {:n (count s) :line s}) (gated-seq 3 gate))]
    (binding [stream/*wait-ms* 15]
      (stream/print-seq! rows {:max-rows 20}
                         #(do (swap! out conj %) (deliver gate true))))
    (let [lines (mapcat str/split-lines @out)]
      (is (= 1 (count (filter #(re-find #"line\s*$|n\s+line" %) (take 2 lines)))))
      (is (= 5 (count lines)) (pr-str lines)))))

(deftest errors-reach-the-caller
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"boom"
                        (stream/print-seq! (lazy-seq (throw (ex-info "boom" {}))) {:max-rows 5} identity))))
