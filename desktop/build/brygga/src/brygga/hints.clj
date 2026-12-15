(ns brygga.hints
  "Tiny fingers: hints over what a pane shows, as Herdr's tiny-fingers plugin
  had them (Ctrl+b f, Super+Y). URLs, UUIDs, hashes, paths, jj change IDs and
  [bookmarks] get a label from the home row; typing one copies it, a web URL
  also opens, Shift and the label pastes. A port of rexmux's hints.rs."
  (:require [brygga.cells :as cells]
            [clojure.string :as str]))

(def alphabet "asdfqwerzxcvjklmiuopghtybn")

(def patterns
  [{:re #"(?:https?://|git@|git://|ssh://|ftp://|file:///)[^\s()\"']+" :wrap true}
   {:re #"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}" :wrap true}
   {:re #"[0-9a-f]{7,128}" :wrap true}
   {:re #"(?:[.\w~$@-]+)?(?:/[.\w@-]+)+/?" :wrap true}
   ;; Jujutsu change IDs use the letters k to z, unlike commit hashes.
   {:re #"[k-z]{8,32}" :alone true}
   {:re #"\[([^\[\]\r\n]+)\]" :group true}])

(defn cell-cols
  "The cell column each char of LINE starts in. Rex's text writes a wide
  character (CJK, emoji) once though it takes two cells, and a combining mark
  as a char of its own that takes none, so a char's index is not its column
  (o9828); brygga.cells has the widths brygga-panes draws."
  [^String line]
  (let [n (count line)]
    (loop [i 0 col 0 out (transient [])]
      (if (< i n)
        (let [cp (.codePointAt line (int i)) k (Character/charCount cp)]
          (recur (+ i k) (+ col (cells/width cp)) (reduce conj! out (repeat k col))))
        (persistent! out)))))

(defn- flatten-lines
  "[text positions]: LINES with rows that fill WIDTH cells joined to the next
  (a soft wrap); positions holds each character's [row cell-column index],
  INDEX its char in the row, nil for a newline."
  [lines width]
  (loop [rows (map-indexed vector lines) sb (StringBuilder.) pos (transient [])]
    (if-let [[row line] (first rows)]
      (let [join (and (pos? row) (>= (cells/cells (nth lines (dec row))) width))]
        (when (and (pos? row) (not join)) (.append sb "\n"))
        (let [pos (if (and (pos? row) (not join)) (conj! pos nil) pos)
              pos (reduce conj! pos (map-indexed (fn [i c] [row c i]) (cell-cols line)))]
          (.append sb ^String line)
          (recur (rest rows) sb pos)))
      [(str sb) (persistent! pos)])))

(defn- alnum? [^Character c] (and c (or (Character/isLetterOrDigit c)) (< (int c) 128)))

(defn- hits [lines width]
  (let [[flat fpos] (flatten-lines lines width)]
    (for [{:keys [re wrap group alone]} patterns
          [s pos] (if wrap
                    [[flat fpos]]
                    (map-indexed (fn [row l] [l (vec (map-indexed (fn [i c] [row c i]) (cell-cols l)))]) lines))
          :let [m (re-matcher re s)]
          hit (loop [out []]
                (if (.find m)
                  (let [start (.start m) end (.end m)
                        before (when (pos? start) (.charAt ^String s (dec start)))
                        after (when (< end (count s)) (.charAt ^String s end))
                        p0 (get pos start) p1 (get pos (dec end))]
                    (recur (if (or (and alone (or (alnum? before) (alnum? after)))
                                   (nil? p0) (nil? p1) (>= start end))
                             out
                             (let [[row col i] p0]
                               (conj out {:index (+ (reduce + (map #(inc (count %)) (take row lines))) i)
                                          :len (- end start) :row row :col col
                                          :text (str/replace (if group (.group m 1) (.group m)) "\n" "")})))))
                  out))]
      hit)))

(defn hint [n digits]
  (let [a (count alphabet)]
    (loop [i (dec digits) n n s (vec (repeat digits \space))]
      (if (neg? i) (apply str s) (recur (dec i) (quot n a) (assoc s i (.charAt alphabet (mod n a))))))))

(defn- found
  "The tokens on a screen of LINES soft-wrapping at WIDTH, in screen order,
  a match inside an earlier longer one dropped: [{:row :col :text}]."
  [lines width]
  (let [hs (sort-by (juxt :index (comp - :len)) (hits lines width))]
    (mapv #(select-keys % [:row :col :text])
          (reduce (fn [kept h] (if (some #(and (<= (:index %) (:index h)) (< (:index h) (+ (:index %) (:len %)))) kept) kept (conj kept h)))
                  [] hs))))

(defn- labelled
  "TARGETS, each with its :hint, as many letters as the count needs."
  [targets]
  (let [n (count targets)
        digits (loop [d 1 cap (count alphabet)] (if (< cap n) (recur (inc d) (* cap (count alphabet))) d))]
    (vec (map-indexed (fn [i t] (assoc t :hint (hint i digits))) targets))))

(defn targets
  "Every target on a screen of LINES soft-wrapping at WIDTH, in screen order,
  a match inside an earlier longer one dropped, each with its :hint."
  [lines width]
  (labelled (found lines width)))

(defn pane-targets
  "The targets of several panes labelled as one set, so no two share a hint:
  SCREENS is [[block lines width] ...] in the order to label them, and each
  target names its pane's :block."
  [screens]
  (labelled (vec (for [[block lines width] screens t (found lines width)] (assoc t :block block)))))

(defn rects
  "Where each of TARGETS shows in its pane's window, for labels drawn over
  them (segel's :window-hints, windows mode): [{:label :x :y :w :h :cw}] in
  the window's monitor's logical pixels, :cw a cell's width, so a label can
  cover as many cells as it has letters. WIN is the window's {:x :y :w :h :scale},
  logical and relative to its monitor; GRID is [COLS ROWS CW CH PX PY], CW
  and CH the cell and PX and PY the padding in physical pixels, as
  brygga-panes reports the grid it draws (o9828). It fits as many whole font
  cells as the window holds inside the padding from the top left, leaving
  any remainder at the bottom and right, so a short pane's rows are not the
  window's height over its rows (T272). A build that reports no padding
  leaves PAD, the padding in points as [x y] (Ghostty's window-padding-x and
  -y), padded at 96 dpi; without CW and CH the cell is the rest floored by
  the grid. A target's :col is its first cell, and a label covers as many
  cells as its text takes; a target that wraps gets the rest of its first
  row."
  ([targets win grid] (rects targets win grid [2 2]))
  ([targets {:keys [x y w h scale]} [cols rows cell-w cell-h pad-px pad-py] [pad-x pad-y]]
   (let [scale (double (or scale 1))
         padx (or pad-px (Math/round (* pad-x (/ 96.0 72.0) scale)))
         pady (or pad-py (Math/round (* pad-y (/ 96.0 72.0) scale)))
         cw (or cell-w (quot (- (Math/round (* w scale)) (* 2 padx)) (max 1 cols)))
         ch (or cell-h (quot (- (Math/round (* h scale)) (* 2 pady)) (max 1 rows)))
         px #(/ (double %) scale)]
     (vec (for [{:keys [row col text hint]} targets
                :when (< row rows)
                :let [n (max 1 (min (cells/cells text) (- cols col)))]]
            {:label hint
             :x (Math/round (+ x (px (+ padx (* col cw)))))
             :y (Math/round (+ y (px (+ pady (* row ch)))))
             :w (max 1 (Math/round (px (* n cw))))
             :h (max 1 (Math/round (px ch)))
             :cw (/ (Math/round (* 10 (px cw))) 10.0)})))))

(defn web-url? [text] (boolean (re-matches #"https?://[^\s'\"()]+" text)))

(defn step
  "What typing INPUT picks among TARGETS: the target when exactly one hint
  equals it, :more while more could follow, :none when nothing matches."
  [targets input]
  (let [ms (filter #(str/starts-with? (:hint %) input) targets)]
    (cond (empty? ms) :none
          (and (= 1 (count ms)) (= input (:hint (first ms)))) (first ms)
          :else :more)))
