(ns brygga.hints-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [brygga.cells :as cells]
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
  (let [win {:x 9 :y 434 :w 982 :h 182 :scale 1.6}
        t [{:row 8 :col 0 :text "RO" :hint "e"}]]
    (is (= 567 (:y (first (h/rects t win [130 10 12 26])))) "4 + 8 x 26 pixels, 132.5 points, down")
    (is (= 577 (:y (first (h/rects t win [130 10])))) "without the cell, 28-pixel rows drift")))

(def glyphs
  [[" " 1] ["A" 1] ["·" 1] ["─" 1] ["▀" 1] ["│" 1] ["↑" 1] ["Ω" 1]
   ["e\u0301" 1] ["A\u0308\u0301" 1] ["漢" 2] ["タ" 2] ["한" 2] ["中" 2]
   ["🎉" 2] ["😀" 2] ["✅" 2] ["⭐" 2] ["\uD840\uDC0B" 2]])

(def gen-filler
  (gen/let [pool (gen/not-empty (gen/set (gen/elements glyphs)))
            n (gen/frequency [[3 (gen/choose 0 4)] [2 (gen/choose 5 30)]])]
    (gen/vector (gen/elements (vec pool)) n)))

(def gen-token
  (gen/one-of
   [(gen/fmap (fn [n] [:url (str "https://ex" n ".org/p" n) (str "https://ex" n ".org/p" n)]) (gen/choose 0 99))
    (gen/fmap (fn [n] [:uuid (format "%08x-e89b-12d3-a456-426614174000" n)
                       (format "%08x-e89b-12d3-a456-426614174000" n)]) (gen/choose 0 999))
    (gen/fmap (fn [n] [:hex (format "3f2a%04x" n) (format "3f2a%04x" n)]) (gen/choose 0 9999))
    (gen/fmap (fn [n] [:path (str "/tmp/f" n ".txt") (str "/tmp/f" n ".txt")]) (gen/choose 0 999))
    (gen/fmap (fn [cs] (let [s (apply str cs)] [:jj s s]))
              (gen/vector (gen/elements (seq "klmnopqrstuvwxyz")) 8 12))
    (gen/fmap (fn [n] [:bracket (str "[tag" n "]") (str "tag" n)]) (gen/choose 0 99))]))

(def gen-screen
  (gen/let [rows (gen/vector (gen/vector (gen/tuple gen-filler gen-token) 1 4) 1 12)]
    (let [built (for [[r segs] (map-indexed vector rows)]
                  (loop [segs segs sb (StringBuilder.) col 0 toks []]
                    (if-let [[[seg [kind raw expected]] & more] (seq segs)]
                      (let [_ (doseq [[t] seg] (.append sb ^String t))
                            col (+ col (reduce + 0 (map second seg)))]
                        (if (seq more)
                          (do (.append sb (str " " raw " "))
                              (recur more sb (+ col 2 (cells/cells raw))
                                     (conj toks {:kind kind :raw raw :text expected :row r :col (inc col)})))
                          [(str sb) col toks]))
                      [(str sb) col toks])))]
      {:lines (mapv first built) :tokens (vec (mapcat #(nth % 2) built))
       :cols (inc (reduce max 0 (map second built)))})))

(def gen-grid
  (gen/let [scale (gen/elements [1.0 1.25 1.5 1.6 1.600000023841858 2.0])
            cw (gen/frequency [[3 (gen/elements [7 8 12 15])] [1 (gen/choose 5 30)]])
            ch (gen/frequency [[3 (gen/elements [16 22 26 32])] [1 (gen/choose 10 60)]])
            px (gen/frequency [[3 (gen/elements [0 3 4 13 17 21])] [1 (gen/choose 0 40)]])
            py (gen/frequency [[3 (gen/elements [0 3 4 13 17])] [1 (gen/choose 0 40)]])
            x (gen/choose 0 1600) y (gen/choose 0 1000)]
    {:scale scale :cw cw :ch ch :px px :py py :x x :y y}))

(deftest each-label-starts-at-its-tokens-first-cell
  (let [seen (atom #{})
        r (tc/quick-check
           300
           (prop/for-all [{:keys [lines tokens cols]} gen-screen
                          {:keys [scale cw ch px py x y]} gen-grid
                          cols-extra (gen/choose 0 40)]
             (let [cols (+ cols cols-extra) rows (count lines)
                   ts (h/targets lines cols)
                   win {:x x :y y :w (/ (+ (* 2 px) (* cols cw)) scale) :h (/ (+ (* 2 py) (* rows ch)) scale) :scale scale}
                   rs (h/rects ts win [cols rows cw ch px py] [2 2])
                   by-pos (into {} (map (fn [t r] [[(:row t) (:col t) (:text t)] r]) ts rs))]
               (doseq [t tokens] (swap! seen conj (:kind t)))
               (and (= (set (map (juxt :row :col :text) tokens))
                       (set (map (juxt :row :col :text) ts)))
                    (every? (fn [{:keys [text row col]}]
                              (let [r (get by-pos [row col text])
                                    n (max 1 (min (cells/cells text) (- cols col)))]
                                (and (some? r)
                                     (= (:x r) (Math/round (+ x (/ (double (+ px (* col cw))) scale))))
                                     (= (:y r) (Math/round (+ y (/ (double (+ py (* row ch))) scale))))
                                     (= (:w r) (max 1 (Math/round (/ (double (* n cw)) scale))))
                                     (= (:h r) (max 1 (Math/round (/ (double ch) scale))))
                                     (= (:cw r) (/ (Math/round (* 10 (/ (double cw) scale))) 10.0)))))
                            tokens)))))]
    (is (:pass? r) (pr-str (select-keys r [:seed :shrunk])))
    (is (= #{:url :uuid :hex :path :jj :bracket} @seen) (str "missing token kinds: " (pr-str @seen)))))

(deftest a-soft-wrap-is-a-full-row-of-cells-not-of-chars
  (is (= ["https://a.org/b"] (map :text (h/targets ["漢字https:" "//a.org/b"] 10))))
  (is (= ["/a.org/b"] (map :text (h/targets ["漢字https:" "//a.org/b"] 12)))
      "10 cells of a 12-cell row end there"))

(deftest web-urls-open-and-others-do-not
  (is (h/web-url? "https://x.org/a"))
  (is (not (h/web-url? "git@github.com:a/b"))))
