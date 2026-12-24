(ns varv.termgrid-test
  "The Term tab's grid-to-HTML step (T571, varv.web.termgrid): every glyph kaj
  sent for a row reaches the page once, in order and in its own look, apart
  from trailing blank cells; the cursor marks exactly the cell under its
  column; and the rows drawn stop at the last written one or the cursor.
  The oracle is a cell list built straight from the generated glyphs, not
  from the code's own splitting. `bb test` runs it; VARV_PROPS=full soaks."
  (:require [varv.props :as props]
            [varv.web.termgrid :as tg]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

(def ^:private fg-default 0xFFF4D6CD)
;; kaj's default background: translucent, for the laptop's frosted window.
(def ^:private bg-default 0x8C2E1E1E)

;; Colors: unset, kaj's defaults, a real color, transparent and half-alpha.
(def ^:private colors [0 fg-default bg-default 0xFF2E1E1E 0xFF0000FF 0xFF00FF00 0x00FF0000 0x80FF0000])

;; One code point each: blanks, ASCII, a combining accent, BMP CJK and an astral emoji.
(def ^:private glyph-menu [" " " " " " "a" "Z" "-" "\u0301" "日" "本" "😀" "🦀" "│"])

(def ^:private gen-attrs
  (gen/let [bits (gen/vector (gen/elements [0 tg/attr-bold tg/attr-italic tg/attr-wide tg/attr-strikethrough
                                            tg/attr-overline tg/attr-bg-custom]) 0 4)
            ul (gen/frequency [[4 (gen/return 0)] [1 (gen/choose 1 7)]])]
    (reduce bit-or (bit-shift-left ul 8) bits)))

(def ^:private gen-run
  "A run as the glyphs it is made of plus kaj's fields; :text is their join."
  (gen/let [gs (gen/frequency [[1 (gen/return [])]
                               [6 (gen/vector (gen/elements glyph-menu) 1 6)]
                               [1 (gen/vector (gen/return " ") 1 30)]
                               [1 (gen/vector (gen/elements glyph-menu) 30 130)]])
            fg (gen/elements colors)
            bg (gen/frequency [[5 (gen/return bg-default)] [2 (gen/elements colors)]])
            attrs (gen/frequency [[3 (gen/return 0)] [2 gen-attrs]])]
    {:glyphs gs :fg fg :bg bg :attrs attrs :text (apply str gs)}))

(def ^:private gen-row (gen/vector gen-run 0 8))

(defn- model-cells
  "[glyph style width] per glyph, straight from the generator's glyph lists."
  [runs]
  (vec (for [r runs g (:glyphs r)]
         (let [st (tg/run-style r)] [g st (if (pos? (bit-and (:attrs r) tg/attr-wide)) 2 1)]))))

(defn- shows-nothing? [[g st]]
  (and (= " " g) (every? #(not (contains? st %)) [:bg :underline :strike :overline])))

(defn- model-trim [cells]
  (vec (reverse (drop-while shows-nothing? (reverse cells)))))

(defn- seg-cells
  "The segments back as [glyph style cursor?], one per glyph."
  [segs]
  (vec (for [{:keys [text style cursor]} segs g (tg/glyphs text)] [g style (boolean cursor)])))

(defn- gen-cursor [width]
  (gen/frequency [[2 (gen/return nil)]
                  [1 (gen/return -1)]
                  [3 (gen/elements (distinct [0 (max 0 (dec width)) width (inc width)]))]
                  [3 (gen/choose 0 (+ width 4))]]))

(deftest property-row-segments-keep-every-shown-glyph-in-its-look
  (props/check
   "row segments" 400
   (prop/for-all [[runs col] (gen/let [runs gen-row
                                       col (gen-cursor (reduce + 0 (map #(nth % 2) (model-cells runs))))]
                               [runs col])]
     (let [cells (model-cells runs)
           kept (model-trim cells)
           segs (tg/row-segments runs col)
           back (seg-cells segs)
           cursor? (and (integer? col) (>= col 0))
           width (reduce + 0 (map #(nth % 2) kept))]
       (props/reached! :trimmed (< (count kept) (count cells)))
       (props/reached! :kept-colored-blank (and (seq kept) (= " " (first (peek kept)))))
       (props/reached! :cursor-past-end (and cursor? (>= col width)))
       (props/reached! :cursor-in-wide (and cursor? (some (fn [[_ st]] (:wide st)) kept) (< col width)))
       (props/reached! :custom-bg (some #(:bg (tg/run-style %)) runs))
       (and
        ;; Segments are maximal: two of one look next to each other would be one.
        (every? (fn [[a b]] (or (:cursor a) (:cursor b) (not= (:style a) (:style b)))) (partition 2 1 segs))
        (every? #(seq (:text %)) segs)
        (if-not cursor?
          (and (not-any? :cursor segs) (= (mapv (fn [[g st]] [g st false]) kept) back))
          (let [pad (max 0 (- col width))
                ;; Where the cursor lands: the kept cell under COL, or a blank past the end.
                under (loop [i 0 at 0]
                        (cond (= i (count kept)) nil
                              (< col (+ at (nth (nth kept i) 2))) i
                              :else (recur (inc i) (+ at (nth (nth kept i) 2)))))
                expected (if under
                           (vec (map-indexed (fn [i [g st]] [g st (= i under)]) kept))
                           (into (mapv (fn [[g st]] [g st false]) kept)
                                 (concat (repeat pad [" " {} false]) [[" " {} true]])))]
            (and (= 1 (count (filter :cursor segs)))
                 (= 1 (count (seg-cells (filter :cursor segs))))
                 (= expected back)))))))
   :reach #{:trimmed :kept-colored-blank :cursor-past-end :cursor-in-wide :custom-bg}))

(deftest property-shown-rows-end-at-the-last-written-row-or-the-cursor
  (props/check
   "shown rows" 300
   (prop/for-all [rows (gen/elements [1 2 24 40])
                  grid (gen/map (gen/frequency [[5 (gen/choose 0 39)] [1 (gen/elements [-1 40 41])]])
                                (gen/frequency [[1 (gen/return [{:text "   " :fg 0 :bg 0 :attrs 0}])] [2 gen-row]])
                                {:max-elements 10})
                  cy (gen/frequency [[4 (gen/choose 0 39)] [1 (gen/elements [-1 40])]])
                  vis gen/boolean]
     (let [written (for [[r runs] grid
                         :when (and (< -1 r rows) (seq (model-trim (model-cells (map #(assoc % :glyphs (or (:glyphs %) (tg/glyphs (:text %)))) runs)))))]
                     r)
           last-row (apply max -1 (cond-> written (and vis (< -1 cy rows)) (conj cy)))]
       (props/reached! :blank-rows-below (some (fn [[r _]] (and (< last-row r rows))) grid))
       (props/reached! :cursor-below-text (and vis (< -1 cy rows) (every? #(< % cy) written)))
       (props/reached! :row-out-of-range (some (fn [[r _]] (not (< -1 r rows))) grid))
       (= (range (inc last-row)) (tg/shown-rows grid rows cy vis))))
   :reach #{:blank-rows-below :cursor-below-text :row-out-of-range}))

;; ---------------------------------------------------------------------------
;; Reflow: rows a long line ran over are one line on the phone
;; ---------------------------------------------------------------------------

(def ^:private wide-glyphs #{"日" "本" "😀" "🦀"})
(defn- model-w [g] (if (wide-glyphs g) 2 1))

(defn- lay-out
  "LINES (vectors of glyphs) as a terminal of COLS columns lays them out:
  [{:text :soft?}] per row, a row's trailing spaces dropped as `kaj ctl read`
  does, :soft? when the row carries on the line above it. A wide glyph that
  does not fit the last column goes to the next row."
  [lines cols]
  (vec (mapcat (fn [glyphs]
                 (loop [gs glyphs row [] w 0 out []]
                   (let [emit (fn [] {:text (str/replace (apply str row) #" +$" "") :soft? (boolean (seq out))})]
                     (cond (empty? gs) (conj out (emit))
                           (and (seq row) (> (+ w (model-w (first gs))) cols)) (recur gs [] 0 (conj out (emit)))
                           :else (recur (rest gs) (conj row (first gs)) (+ w (model-w (first gs))) out)))))
               lines)))

(defn- as-runs
  "Row TEXT as a kaj frame row of COLS cells: a run per glyph, wide glyphs
  flagged, padded with default blanks to the pane's width."
  [text cols]
  (let [gs (tg/glyphs text)
        w (reduce + 0 (map model-w gs))]
    (into (mapv (fn [g] {:text g :fg 0 :bg 0 :attrs (if (wide-glyphs g) tg/attr-wide 0)}) gs)
          (repeat (max 0 (- cols w)) {:text " " :fg 0 :bg 0 :attrs 0}))))

(def ^:private gen-line
  (gen/let [n (gen/frequency [[1 (gen/return 0)] [4 (gen/choose 1 30)] [2 (gen/choose 31 200)]])]
    (gen/vector (gen/frequency [[8 (gen/elements ["a" "b" "-" "│"])] [3 (gen/return " ")] [2 (gen/elements (vec wide-glyphs))]]) n)))

(deftest property-logical-lines-join-only-rows-a-line-ran-over
  (props/check
   "logical lines" 300
   (prop/for-all [cols (gen/elements [2 3 10 40 80 208])
                  lines (gen/vector gen-line 0 12)]
     (let [rows (lay-out lines cols)
           idx (range (count rows))
           width #(tg/text-width (:text (nth rows %)))
           text #(:text (nth rows %))
           groups (tg/logical-lines idx #(tg/run-on (width %1) (tg/starts-wide? (text %2)) cols))
           runs #(as-runs (text %) cols)
           screen (tg/logical-lines idx #(tg/run-on (tg/row-width (runs %1)) (tg/row-starts-wide? (runs %2)) cols))
           ;; the rows kaj's soft wrap leaves full, or one short (a trimmed space or a wide glyph pushed on)
           ran-on? (fn [a] (>= (width a) (dec cols)))
           group-of (into {} (for [[gi g] (map-indexed vector groups) i g] [i gi]))
           pairs (for [i (rest idx)] [(dec i) i])]
       (props/reached! :joined (some (fn [[a b]] (and (:soft? (nth rows b)) (= (width a) cols))) pairs))
       (props/reached! :joined-three (some #(>= (count %) 3) groups))
       (props/reached! :wide-pushed (some (fn [[a b]] (and (:soft? (nth rows b)) (= (width a) (dec cols)))) pairs))
       (props/reached! :line-exactly-full (some (fn [[a b]] (and (not (:soft? (nth rows b))) (= (width a) cols))) pairs))
       (props/reached! :space-at-wrap (some (fn [[a b]] (and (:soft? (nth rows b)) (= (width a) (dec cols)) (not (tg/starts-wide? (text b))))) pairs))
       (and
        ;; every row once, in order
        (= (apply concat groups) idx)
        ;; a line kaj wrapped reads on as one line
        (every? (fn [[a b]] (or (not (:soft? (nth rows b))) (not (ran-on? a)) (= (group-of a) (group-of b)))) pairs)
        ;; a soft wrap after a row two or more short is a space run kaj trimmed: not knowable, so not asked
        ;; a new line after a row that stopped short of the pane starts its own line
        (every? (fn [[a b]] (or (:soft? (nth rows b)) (ran-on? a) (not= (group-of a) (group-of b)))) pairs)
        ;; the history's text gives back the line, spaces kaj trimmed at a wrap aside
        (every? (fn [g] (let [joined (apply str (text (first g)) (mapcat (fn [[a b]] [(tg/run-on (width a) (tg/starts-wide? (text b)) cols) (text b)]) (partition 2 1 g)))]
                          (or (not-every? #(or (= % (first g)) (:soft? (nth rows %))) g)
                              ;; only a group that is a whole line: it starts one, and the next row starts another
                              (:soft? (nth rows (first g)))
                              (some-> (get rows (inc (peek g))) :soft?)
                              (some (fn [line] (= (str/replace (str/trimr joined) #" +" " ") (str/replace (str/trimr (apply str line)) #" +" " "))) lines)
                              ;; unknowable: a space run trimmed away, or a space before a wide glyph pushed on
                              (some (fn [[a b]] (and (:soft? (nth rows b))
                                                     (or (< (width a) (dec cols))
                                                         (and (= (width a) (dec cols)) (tg/starts-wide? (text b))))))
                                    (partition 2 1 g)))))
                groups)
        ;; the screen's cells and the history's text agree on where lines run on
        (= groups screen))))
   :reach #{:joined :joined-three :wide-pushed :line-exactly-full :space-at-wrap}))

(deftest examples
  (is (= {} (tg/run-style {:fg fg-default :bg bg-default :attrs 0})) "kaj's defaults carry no style")
  (is (= {:fg "rgb(30,30,46)" :bg "rgb(205,214,244)"}
         (tg/run-style {:fg 0xFF2E1E1E :bg fg-default :attrs tg/attr-bg-custom}))
      "an inverse cell, as kaj sends it swapped, keeps both colors")
  (is (= {} (tg/run-style {:fg fg-default :bg 0xFF0000FF :attrs 0})) "a background without the custom flag is the default")
  (is (nil? (tg/color 0x00FF0000)) "a transparent color is unset")
  (is (= "rgb(255,0,0)" (tg/color 0xFF0000FF)))
  (is (= {:text-decoration-line "underline line-through" :text-decoration-style "double" :font-weight "700"}
         (tg/css {:underline 2 :strike true :bold true}))))

(deftest each-attribute-and-color-decodes-to-its-look
  ;; Written out by hand, not with run-style, so a dropped attribute shows.
  (is (= {:bold true} (tg/run-style {:fg 0xFFF4D6CD :attrs 0x0001})))
  (is (= {:italic true} (tg/run-style {:attrs 0x0002})))
  (is (= {:wide true} (tg/run-style {:attrs 0x0004})))
  (is (= {:strike true} (tg/run-style {:attrs 0x0020})))
  (is (= {:overline true} (tg/run-style {:attrs 0x0040})))
  (is (= {:underline 1} (tg/run-style {:attrs 0x0100})))
  (is (= {:underline 3} (tg/run-style {:attrs 0x0300})))
  (is (= {:fg "rgb(255,0,0)"} (tg/run-style {:fg 0xFF0000FF})))
  (testing "a background shows only when kaj marks it custom"
    (is (= {} (tg/run-style {:bg 0xFF663300})))
    (is (= {:bg "rgb(0,51,102)"} (tg/run-style {:bg 0xFF663300 :attrs 0x0010}))))
  (is (= "rgba(0,0,255,0.502)" (tg/color 0x80FF0000)))
  (is (nil? (tg/color 0x00FFFFFF)))
  (is (nil? (tg/color 0))))
