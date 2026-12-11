(ns brygga.hints-test
  "rexmux's hints.rs tests, ported."
  (:require [clojure.test :refer [deftest is]]
            [brygga.hints :as h]))

(deftest finds-the-plugins-kinds-in-screen-order
  (let [t (h/targets ["see https://example.com/a?b=1 and /home/u/guix/Makefile"
                      "commit 3f2a9c1d change kmnoprst [main] id 123e4567-e89b-12d3-a456-426614174000"] 200)]
    (is (= ["https://example.com/a?b=1" "/home/u/guix/Makefile" "3f2a9c1d" "kmnoprst" "main"
            "123e4567-e89b-12d3-a456-426614174000"] (map :text t)))
    (is (= [0 34] ((juxt :row :col) (t 1))))
    (is (= ["a" "s"] (map :hint (take 2 t))))))

(deftest a-url-continues-across-a-soft-wrap
  (is (= "https://example.com/p" (:text (first (h/targets ["x https://exa" "mple.com/p"] 13))))))

(deftest a-change-id-inside-a-word-is-not-one
  (is (empty? (h/targets ["Xkmnoprstu"] 80))))

(deftest many-targets-get-two-letter-hints-and-typing-picks-one
  (let [t (h/targets (mapv #(str "/tmp/f" %) (range 30)) 80)]
    (is (= 30 (count t)))
    (is (every? #(= 2 (count (:hint %))) t))
    (is (= :more (h/step t "a")))
    (is (= "/tmp/f1" (:text (h/step t "as"))))
    (is (= :none (h/step t "zz")))))

(deftest labels-sit-on-the-tokens-cells-in-the-window
  ;; The laptop: a 1582x960 window at 1.6, so 2531x1536 pixels; 2 pt padding
  ;; is 4 pixels; 11x22 pixel cells make a 229x69 grid.
  (let [win {:x 9 :y 31 :w 1582 :h 960 :scale 1.6}
        t [{:row 2 :col 10 :text "/tmp/a" :hint "a"} {:row 0 :col 225 :text "https://x.org" :hint "s"}
           {:row 70 :col 0 :text "/off/screen" :hint "d"}]
        [a s & more] (h/rects t win [229 69])]
    (is (= {:label "a" :x 80 :y 61 :w 41 :h 14 :cw 6.9} a) "col 10 is 4 + 110 pixels in, row 2 is 4 + 44 down")
    (is (= 28 (:w s)) "a token cut by the right edge gets the cells left on its row")
    (is (empty? more) "a row past the grid gets no label"))
  (is (= 4 (:x (first (h/rects [{:row 0 :col 0 :text "/a" :hint "a"}] {:x 0 :y 0 :w 800 :h 600} [97 33] [3 3]))))
      "3 pt of padding at scale 1 is 4 pixels"))

(deftest two-panes-share-one-set-of-labels
  (let [t (h/pane-targets [["block:top" ["open /tmp/details.txt" "see https://x.org/a"] 80]
                           ["block:list" ["* NEW T1 /tmp/list.txt"] 80]])]
    (is (= [["block:top" "/tmp/details.txt" "a"] ["block:top" "https://x.org/a" "s"] ["block:list" "/tmp/list.txt" "d"]]
           (map (juxt :block :text :hint) t)))
    (is (= [0 5] ((juxt :row :col) (first t))) "rows and columns stay each pane's own")))

(deftest a-short-pane-uses-the-cells-brygga-panes-reports
  ;; The Inbox list under varv's details (T272): 291 pixels tall at 1.6 hold
  ;; ten 26-pixel rows with 23 left over at the bottom, not ten of 28.
  (let [win {:x 9 :y 434 :w 982 :h 182 :scale 1.6}
        t [{:row 8 :col 0 :text "RO" :hint "e"}]]
    (is (= 567 (:y (first (h/rects t win [130 10 12 26])))) "4 + 8 x 26 pixels, 132.5 points, down")
    (is (= 577 (:y (first (h/rects t win [130 10])))) "without the cell, 28-pixel rows drift")))

(deftest web-urls-open-and-others-do-not
  (is (h/web-url? "https://x.org/a"))
  (is (not (h/web-url? "git@github.com:a/b"))))
