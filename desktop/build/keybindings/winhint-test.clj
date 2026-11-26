(ns winhint-test
  (:require [clojure.test :refer [deftest is run-tests]]))
(load-file "desktop/bin/winhint")

(deftest labels-are-prefix-free
  (is (= ["a" "s" "d"] (winhint/labels 3)))
  (let [many (winhint/labels 30)]
    (is (= 30 (count (distinct many))))
    (is (every? #(= 2 (count %)) many))))

(deftest only-the-shown-workspace-and-its-fullscreen-window
  (let [monitor {:x 0 :y 0 :activeWorkspace {:id 2} :specialWorkspace {:id 0}}
        win (fn [address ws & {:as more}]
              (merge {:address address :class "c" :mapped true :hidden false :fullscreen 0
                      :workspace {:id ws} :at [0 0] :size [10 10]} more))]
    (is (= [[[:hypr "a"]] [[:hypr "b"]]]
           (map :path (winhint/visible-windows monitor [(win "a" 2) (win "b" 2) (win "c" 3)]))))
    (is (= [[[:hypr "b"]]]
           (map :path (winhint/visible-windows monitor [(win "a" 2) (win "b" 2 :fullscreen 1)]))))))

(let [{:keys [fail error]} (run-tests 'winhint-test)]
  (when (pos? (+ fail error)) (System/exit 1)))
