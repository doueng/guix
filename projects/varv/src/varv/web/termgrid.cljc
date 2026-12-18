;; How a kaj pane's cell grid reads as HTML on the phone (T571). Shared by the
;; page (term.cljs, through Scittle) and bb, which tests it as plain data.
(ns varv.web.termgrid
  "A kaj phone frame's rows (runs of {:fg :bg :attrs :text}) as segments of
  same-styled text the Term tab draws as spans: trailing blank cells dropped,
  so a short line on a 120-column pane does not run off a phone, the cursor
  cell its own segment, and only the rows down to the last written one or the
  cursor, so an idle shell is not followed by a screen of nothing.")

(def attr-bold 0x0001)
(def attr-italic 0x0002)
;; The SGTG v2 cell attributes kaj sends (virke sgtg2.zig ATTR_*). Kaj has
;; already swapped inverse cells' colors and blended faint ones into their
;; foreground, and skips the spacer cell after a wide glyph.
(def attr-wide 0x0004)
(def attr-bg-custom
  "Set when the cell's background is not the pane's default, which kaj sends
  translucent (0x8C2E1E1E) for the laptop's frosted window."
  0x0010)
(def attr-strikethrough 0x0020)
(def attr-overline 0x0040)
(def attr-underline-mask 0x0700)

(def default-fg
  "The pane's default foreground; kaj sends it as 0xFFF4D6CD."
  "rgb(205,214,244)")

(defn color
  "The CSS color of kaj's little-endian 0xAABBGGRR U32, nil when it is unset
  (zero or fully transparent)."
  [u32]
  (when (and (number? u32) (pos? u32))
    (let [r (bit-and u32 0xFF)
          g (bit-and (unsigned-bit-shift-right u32 8) 0xFF)
          b (bit-and (unsigned-bit-shift-right u32 16) 0xFF)
          a (bit-and (unsigned-bit-shift-right u32 24) 0xFF)]
      (cond (zero? a) nil
            (= a 255) (str "rgb(" r "," g "," b ")")
            :else (str "rgba(" r "," g "," b "," (/ (Math/round (* 1000.0 (/ a 255.0))) 1000.0) ")")))))

(defn glyphs
  "S as a vector of code points, one per terminal cell (two for a wide run)."
  [s]
  (let [s (str s)]
    #?(:clj (loop [i 0 out []]
              (if (< i (count s))
                (let [n (if (and (<= 0xD800 (int (.charAt ^String s (int i))) 0xDBFF) (< (inc i) (count s))) 2 1)]
                  (recur (+ i n) (conj out (subs s i (+ i n)))))
                out))
       :cljs (vec (js/Array.from s)))))

(defn- on? [attrs bit] (not (zero? (bit-and attrs bit))))

(defn run-style
  "The look of RUN as data, defaults left out: :fg and :bg as CSS, :bg only
  for a custom background, and :bold :italic :strike :overline :wide,
  :underline as kaj's style number (1 single, 2 double, 3 curly, ...)."
  [{:keys [fg bg attrs]}]
  (let [a (or attrs 0)
        f (let [c (color fg)] (when (not= c default-fg) c))
        b (when (on? a attr-bg-custom) (color bg))
        ul (unsigned-bit-shift-right (bit-and a attr-underline-mask) 8)]
    (cond-> {}
      f (assoc :fg f)
      b (assoc :bg b)
      (on? a attr-bold) (assoc :bold true)
      (on? a attr-italic) (assoc :italic true)
      (pos? ul) (assoc :underline ul)
      (on? a attr-strikethrough) (assoc :strike true)
      (on? a attr-overline) (assoc :overline true)
      (on? a attr-wide) (assoc :wide true))))

(defn- cells
  "RUNS as one cell per glyph: [glyph style width]."
  [runs]
  (into [] (mapcat (fn [run]
                     (let [st (run-style run) w (if (:wide st) 2 1)]
                       (map (fn [g] [g st w]) (glyphs (:text run))))))
        runs))

(defn- blank?
  "A cell that shows nothing: a space with no background or line through it."
  [[g st _]]
  (and (or (= g " ") (= g "")) (not (:bg st)) (not (:underline st)) (not (:strike st)) (not (:overline st))))

(defn- trim-cells [cs]
  (loop [n (count cs)]
    (if (and (pos? n) (blank? (nth cs (dec n)))) (recur (dec n)) (subvec cs 0 n))))

(defn- with-cursor
  "CS with the cell under column COL marked :cursor, padded with spaces when
  COL lies past the last cell."
  [cs col]
  (loop [i 0 at 0]
    (cond (= i (count cs))
          (into cs (concat (repeat (- col at) [" " {} 1]) [[" " {} 1 :cursor]]))
          (< col (+ at (nth (nth cs i) 2)))
          (assoc cs i (conj (nth cs i) :cursor))
          :else (recur (inc i) (+ at (nth (nth cs i) 2))))))

(defn row-segments
  "RUNS of one row as [{:text :style} ...], adjacent cells of one style
  joined, trailing blank cells dropped and, when CURSOR-COL is a column, the
  cell under it a segment of its own with :cursor true."
  [runs cursor-col]
  (let [cs (trim-cells (cells runs))
        cs (if (and (integer? cursor-col) (>= cursor-col 0)) (with-cursor cs cursor-col) cs)]
    (reduce (fn [segs [g st _ cur]]
              (let [prev (peek segs)]
                (if (and prev (not cur) (not (:cursor prev)) (= st (:style prev)))
                  (conj (pop segs) (update prev :text str g))
                  (conj segs (cond-> {:text g :style st} cur (assoc :cursor true))))))
            [] cs)))

(defn row-width
  "How many cells of the pane RUNS fill, trailing blank cells left out."
  [runs]
  (reduce + 0 (map #(nth % 2) (trim-cells (cells runs)))))

(defn- wide-cp?
  "Whether code point CP takes two terminal cells (East Asian wide or full
  width, and emoji), as kaj lays it out."
  [cp]
  (or (<= 0x1100 cp 0x115F) (<= 0x2E80 cp 0x303E) (<= 0x3041 cp 0x33FF)
      (<= 0x3400 cp 0x4DBF) (<= 0x4E00 cp 0x9FFF) (<= 0xA000 cp 0xA4CF)
      (<= 0xAC00 cp 0xD7A3) (<= 0xF900 cp 0xFAFF) (<= 0xFE30 cp 0xFE4F)
      (<= 0xFF00 cp 0xFF60) (<= 0xFFE0 cp 0xFFE6) (<= 0x1F300 cp 0x1F64F)
      (<= 0x1F900 cp 0x1F9FF) (<= 0x20000 cp 0x3FFFD)))

(defn text-width
  "How many cells the plain text S takes on a terminal."
  [s]
  (reduce + 0 (map (fn [g] (if (wide-cp? #?(:clj (.codePointAt ^String g 0) :cljs (.codePointAt g 0))) 2 1))
                   (glyphs s))))

(defn run-on
  "How a pane row WIDTH cells wide (trailing blanks left out) carries on into
  the next row, on a pane of COLS columns: \"\" when it fills the pane, \" \"
  when it stops one short, as a line kaj wrapped at a space does once that
  space is trimmed, unless the next row starts with a wide glyph
  (NEXT-WIDE?) that did not fit the last column; nil when it is a line's end.
  A line exactly that long reads as run on: kaj does not say which it was."
  [width next-wide? cols]
  (cond (>= width cols) ""
        (and (pos? width) (= width (dec cols))) (if next-wide? "" " ")
        :else nil))

(defn starts-wide?
  "Whether the plain text S begins with a glyph two cells wide."
  [s]
  (boolean (when-let [g (first (glyphs s))] (wide-cp? #?(:clj (.codePointAt ^String g 0) :cljs (.codePointAt g 0))))))

(defn row-starts-wide?
  "Whether the pane row RUNS begins with a wide glyph."
  [runs]
  (boolean (some-> (first (cells runs)) second :wide)))

(defn logical-lines
  "ITEMS (pane rows, oldest first) as groups that are one line each: an item
  joins the one before it when (JOINT before item), `run-on` of the two, is
  not nil, as a shell's long line runs over rows, so the phone wraps the
  joined line at its own width rather than breaking it again where kaj's pane
  ended. Returns a vector of vectors of ITEMS in order."
  [items joint]
  (reduce (fn [groups item]
            (let [prev (peek groups)]
              (if (and prev (some? (joint (peek prev) item)))
                (conj (pop groups) (conj prev item))
                (conj groups [item]))))
          [] items))

(defn shown-rows
  "The row indexes worth drawing of GRID (row -> runs) on a pane of ROWS
  rows: from the top down to the last one that shows something, or to the
  cursor's row CURSOR-Y when the cursor shows."
  [grid rows cursor-y cursor-vis?]
  (let [written (keep (fn [[r runs]] (when (and (integer? r) (< -1 r rows) (seq (row-segments runs nil))) r)) grid)
        last-row (apply max -1 (cond-> written
                                 (and cursor-vis? (integer? cursor-y) (< -1 cursor-y rows)) (conj cursor-y)))]
    (range (inc last-row))))

(defn css
  "STYLE (from `run-style`) as a Replicant :style map."
  [{:keys [fg bg bold italic underline strike overline]}]
  (let [lines (cond-> [] underline (conj "underline") strike (conj "line-through") overline (conj "overline"))]
    (cond-> {}
      fg (assoc :color fg)
      bg (assoc :background-color bg)
      bold (assoc :font-weight "700")
      italic (assoc :font-style "italic")
      (seq lines) (assoc :text-decoration-line (apply str (interpose " " lines)))
      (= 2 underline) (assoc :text-decoration-style "double")
      (= 3 underline) (assoc :text-decoration-style "wavy")
      (= 4 underline) (assoc :text-decoration-style "dotted")
      (= 5 underline) (assoc :text-decoration-style "dashed"))))
