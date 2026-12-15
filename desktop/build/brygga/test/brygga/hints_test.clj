(ns brygga.hints-test
  "rexmux's hints.rs tests, ported."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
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

;; o9828: labels sat a cell or more off their tokens after wide or
;; combining characters, and off by the padding brygga-panes draws.
;; The model is a terminal row built from glyphs whose cells are declared
;; here, as Ghostty gives them, not computed by brygga.cells: a token's
;; first cell is the sum of the glyphs before it.

(def glyphs
  "[text cells]: what Rex's text holds for one terminal glyph, and the cells
  the window draws it in. None can join a token: no hex run, no k-z run, no
  slash, no word character before a token's leading space."
  [[" " 1] ["A" 1] ["·" 1] ["─" 1] ["▀" 1] ["│" 1] ["↑" 1] ["Ω" 1]
   ["e\u0301" 1] ["A\u0308\u0301" 1] ["漢" 2] ["タ" 2] ["한" 2] ["中" 2]
   ["🎉" 2] ["😀" 2] ["✅" 2] ["⭐" 2] ["\uD840\uDC0B" 2]])

(def gen-filler
  "A run of glyphs, swarm style: each case draws which glyphs it uses, so
  some screens are all CJK, some all marks, some plain."
  (gen/let [pool (gen/not-empty (gen/set (gen/elements glyphs)))
            n (gen/frequency [[3 (gen/choose 0 4)] [2 (gen/choose 5 30)]])]
    (gen/vector (gen/elements (vec pool)) n)))

(def gen-screen
  "Rows of filler with tokens between, each token a space either side;
  every row narrower than the grid, so none soft-wraps. Returns {:lines
  :tokens [{:text :row :col}] :cols}."
  (gen/let [rows (gen/vector (gen/vector gen-filler 1 4) 1 12)]
    (let [built (for [[r segs] (map-indexed vector rows)]
                  (loop [segs segs i 0 sb (StringBuilder.) col 0 toks []]
                    (if-let [[seg & more] (seq segs)]
                      (let [_ (doseq [[t] seg] (.append sb ^String t))
                            col (+ col (reduce + 0 (map second seg)))
                            tok (str "/tmp/r" r "t" i ".txt")]
                        (if (seq more)
                          (do (.append sb (str " " tok " "))
                              (recur more (inc i) sb (+ col 2 (count tok)) (conj toks {:text tok :row r :col (inc col)})))
                          [(str sb) col toks]))
                      [(str sb) col toks])))]
      {:lines (mapv first built) :tokens (vec (mapcat #(nth % 2) built))
       :cols (inc (reduce max 0 (map second built)))})))

(def gen-grid
  "How a window draws the grid: scale, cell and padding in pixels (Ghostty's
  2, 8 and 10 pt at the panel's scales among them), and where it sits."
  (gen/let [scale (gen/elements [1.0 1.25 1.5 1.6 1.600000023841858 2.0])
            cw (gen/frequency [[3 (gen/elements [7 8 12 15])] [1 (gen/choose 5 30)]])
            ch (gen/frequency [[3 (gen/elements [16 22 26 32])] [1 (gen/choose 10 60)]])
            px (gen/frequency [[3 (gen/elements [0 3 4 13 17 21])] [1 (gen/choose 0 40)]])
            py (gen/frequency [[3 (gen/elements [0 3 4 13 17])] [1 (gen/choose 0 40)]])
            x (gen/choose 0 1600) y (gen/choose 0 1000)]
    {:scale scale :cw cw :ch ch :px px :py py :x x :y y}))

(deftest each-label-starts-at-its-tokens-first-cell
  (let [r (tc/quick-check
           300
           (prop/for-all [{:keys [lines tokens cols]} gen-screen
                          {:keys [scale cw ch px py x y]} gen-grid
                          cols-extra (gen/choose 0 40)]
             (let [cols (+ cols cols-extra) rows (count lines)
                   ts (h/targets lines cols)
                   win {:x x :y y :w (/ (+ (* 2 px) (* cols cw)) scale) :h (/ (+ (* 2 py) (* rows ch)) scale) :scale scale}
                   ;; The config's padding is wrong on purpose: the window's own wins.
                   rs (h/rects ts win [cols rows cw ch px py] [2 2])
                   by-text (zipmap (map :text ts) rs)]
               (and (= (set (map :text tokens)) (set (map :text ts)))
                    (every? (fn [{:keys [text row col]}]
                              (let [r (by-text text)
                                    ;; The token's first cell, in the monitor's logical pixels.
                                    left (+ x (/ (+ px (* col cw)) scale))
                                    top (+ y (/ (+ py (* row ch)) scale))]
                                (and (<= (abs (- (:x r) left)) 0.5)
                                     (<= (abs (- (:y r) top)) 0.5)
                                     (<= (abs (- (:w r) (/ (* (count text) cw) scale))) 1))))
                            tokens)))))]
    (is (:pass? r) (pr-str (select-keys r [:seed :shrunk])))))

(deftest a-soft-wrap-is-a-full-row-of-cells-not-of-chars
  ;; 漢字https: is 8 chars but 10 cells: it fills a 10-cell row and the URL
  ;; goes on in the next.
  (is (= ["https://a.org/b"] (map :text (h/targets ["漢字https:" "//a.org/b"] 10))))
  (is (= ["/a.org/b"] (map :text (h/targets ["漢字https:" "//a.org/b"] 12)))
      "10 cells of a 12-cell row end there"))

(deftest web-urls-open-and-others-do-not
  (is (h/web-url? "https://x.org/a"))
  (is (not (h/web-url? "git@github.com:a/b"))))
