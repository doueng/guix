(ns kaj-hints-test
  (:require [clojure.test :refer [deftest is run-tests]]))
(load-file "desktop/bin/kaj-hints")

(deftest labels-are-one-length-and-distinct
  (is (= ["a" "s" "d"] (kaj-hints/labels 3)))
  (let [many (kaj-hints/labels 300)]
    (is (= 300 (count (distinct many))))
    (is (every? #(= 2 (count %)) many))))

(def monitor {:x 0 :y 0 :scale 2.0 :activeWorkspace {:id 1}})

(defn pane [tag ws & {:as more}]
  (merge {:class "dev.engstrand.KajPane" :tag tag :mapped true :hidden false
          :workspace {:id ws} :at [100 50] :size [800 600]} more))

(deftest only-kaj-panes-on-the-shown-workspace
  (is (= [{:pane 3 :x 100 :y 50}]
         (kaj-hints/visible-panes monitor [(pane "kaj-pane-3" 1)
                                           (pane "kaj-pane-4" 2)
                                           (pane "kaj-pane-5" 1 :hidden true)
                                           (pane "kaj-pane-6" 1 :size [0 0])
                                           (pane "x" 1 :class "Chrome")]))))

(deftest kajs-physical-pixels-land-on-the-logical-screen
  (let [hints {3 [{:x 40 :y 60 :w 120 :h 30 :text "https://x.io"}]
               7 [{:x 0 :y 0 :w 24 :h 30 :text "ab/c"} {:x 10 :y 10 :w 70 :h 30 :text "deadbeef42"}]}
        ts (kaj-hints/targets monitor [(pane "kaj-pane-3" 1) (pane "kaj-pane-7" 1 :at [900 50])] hints)]
    (is (= [{:x 120 :y 80 :w 60 :h 15 :cw 5.0 :text "https://x.io" :label "a"}
            {:x 900 :y 50 :w 12 :h 15 :cw 3.0 :text "ab/c" :label "s"}
            {:x 905 :y 55 :w 35 :h 15 :cw 3.5 :text "deadbeef42" :label "d"}]
           ts)
        "each pane's hints sit on its window, and labels run across panes")))

(deftest only-web-urls-open
  (is (kaj-hints/web-url? "https://example.org/a"))
  (is (not (kaj-hints/web-url? "/home/engstrand/guix"))))

(let [{:keys [fail error]} (run-tests 'kaj-hints-test)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
