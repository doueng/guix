(ns varv.web.termgrid
  "A kaj phone frame's rows (runs of {:fg :bg :attrs :text}) as segments of
  same-styled text the Term tab draws as spans: trailing blank cells dropped,
  so a short line on a 120-column pane does not run off a phone, the cursor
  cell its own segment, and only the rows down to the last written one or the
  cursor, so an idle shell is not followed by a screen of nothing."
  (:require [clojure.string :as str]))

(def attr-bold 0x0001)
(def attr-italic 0x0002)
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
  [runs]
  (into [] (mapcat (fn [run]
                     (let [st (run-style run) w (if (:wide st) 2 1)]
                       (map (fn [g] [g st w]) (glyphs (:text run))))))
        runs))

(defn- blank?
  [[g st _]]
  (and (or (= g " ") (= g "")) (not (:bg st)) (not (:underline st)) (not (:strike st)) (not (:overline st))))

(defn- trim-cells [cs]
  (loop [n (count cs)]
    (if (and (pos? n) (blank? (nth cs (dec n)))) (recur (dec n)) (subvec cs 0 n))))

(defn- with-cursor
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

;; ---------------------------------------------------------------------------
;; App-aware command dock and exponentially-decayed command frequency
;; ---------------------------------------------------------------------------

(def app-kinds
  {0 :unknown 1 :skal 2 :agy 3 :claude 4 :pi 5 :tern
   6 :jjui 7 :varv 8 :nvim 9 :shell 10 :build})

(defn app-kind [code] (get app-kinds code :unknown))

(defn app-badge [kind] (if (= kind :unknown) "term" (name kind)))

(def pinned-slots 4)
(def learned-slots 3)
(def freq-tau-s (* 14.0 86400.0))

(defn- cmd-send [text] {:label text :kind :send :bytes (str text "\r")})
(defn- cmd-fill [text] {:label text :kind :fill :text (str text " ")})
(defn- cmd-keys
  ([label] {:label label :kind :send :bytes label})
  ([label bytes] {:label label :kind :send :bytes bytes}))
(defn- cmd-local [label op] {:label label :kind :local :op op})
(defn- cmd-leader [label]
  (let [parts (str/split label #" ")
        bytes (apply str (map #(if (= % "SPC") " " %) parts))]
    (cmd-keys label bytes)))

(defn command-title [{:keys [label kind]}]
  (if (= kind :fill) (str label "…") label))

(defn primary-commands [kind]
  (case kind
    :agy [(cmd-fill "/plan") (cmd-fill "/grill-me") (cmd-fill "/goal") (cmd-send "/compact")
          (cmd-fill "/boost") (cmd-fill "/swarm") (cmd-send "/artifact") (cmd-fill "/learn")]
    :claude [(cmd-send "/compact") (cmd-send "/clear") (cmd-send "/diff") (cmd-send "/rewind")
             (cmd-fill "/plan") (cmd-send "/model") (cmd-send "/cost") (cmd-send "/review")]
    :pi [(cmd-send "/ultrareview") (cmd-send "/compact") (cmd-fill "/skill:obs") (cmd-fill "/skill:kaj")
         (cmd-send "/skill:jj-tidy") (cmd-send "/skill:retro")]
    :tern [(cmd-leader "SPC SPC") (cmd-leader "SPC /") (cmd-leader "SPC ,") (cmd-leader "SPC g g")
           (cmd-leader "SPC e") (cmd-send ":w") (cmd-send ":q") (cmd-keys "Esc" "\u001b")]
    :jjui (mapv #(cmd-keys (str %)) "dsrbneup")
    :varv (mapv cmd-send ["status" "threads" "queue" "usage" "pause" "resume"])
    :nvim [(cmd-keys "Esc" "\u001b") (cmd-send ":w") (cmd-send ":q") (cmd-send ":wq")
           {:label "/" :kind :fill :text "/"} (cmd-keys "gg") (cmd-keys "G") (cmd-keys "u")]
    :build [(cmd-keys "Ctrl+C" "\u0003") (cmd-local "Scroll ↑" :scroll-up)
            (cmd-local "Copy err" :copy-errors) (cmd-local "New tab" :new-tab)]
    [(cmd-send "make check") (cmd-send "make status") (cmd-send "make doctor") (cmd-send "make reload")
     (cmd-send "jj st") (cmd-fill "obs") (cmd-fill "brain search")]))

(defn secondary-commands [kind]
  (case kind
    :agy [(cmd-fill "/schedule") (cmd-fill "/browser") (cmd-fill "/teamwork")
          (cmd-keys "Esc" "\u001b") (cmd-keys "Ctrl+C" "\u0003") (cmd-send "yes") (cmd-send "proceed")]
    :claude [(cmd-send "/resume") (cmd-send "/context") (cmd-send "/mcp")
             (cmd-send "/doctor") (cmd-keys "Shift+Tab" "\u001b[Z")]
    :pi [(cmd-fill "/skill:explain") (cmd-fill "/skill:agentic-pbt")
         (cmd-fill "/skill:test-eval") (cmd-fill "/skill:librarian")]
    :tern [(cmd-keys "u") (cmd-keys "Ctrl+R" "\u0012") (cmd-keys "s") (cmd-leader "SPC h k")]
    :jjui (mapv #(cmd-keys (str %)) "cDa/")
    :varv [(cmd-send ":help") (cmd-keys "Ctrl+D" "\u0004")]
    :nvim [(cmd-keys "Ctrl+R" "\u0012") (cmd-keys "zz") (cmd-send ":noh")]
    :build []
    [(cmd-send "make ci") (cmd-send "make ci-status") (cmd-send "make home")
     (cmd-send "varv inbox") (cmd-send "ps | top 5 :mem")]))

(def ^:private secret-words ["password" "passwd" "token" "secret" "api_key" "apikey" "bearer"])

(defn learnable
  "Return the command key to record for LINE in KIND, or nil when it should not
  be stored (empty, multiline, too long, or potentially containing a secret)."
  [line kind]
  (when (string? line)
    (let [s (str/trim line)]
      (when (and (pos? (count s)) (<= (count s) 60) (not (re-find #"[\r\n]" s)))
        (case kind
          (:agy :claude :pi)
          (when (and (str/starts-with? s "/") (> (count s) 1))
            (first (str/split s #"\s+")))
          (:skal :shell :varv)
          (let [lo (str/lower-case s)]
            (when-not (or (str/includes? s "=")
                          (some #(str/includes? lo %) secret-words))
              s))
          nil)))))

(defn decay-score [{:keys [score last]} now-s]
  (* (double (or score 0.0))
     (Math/exp (/ (- (max 0.0 (- (double now-s) (double (or last now-s))))) freq-tau-s))))

(defn record-use
  "Record one use of CMD in KIND at NOW-S (epoch seconds), preserving monotonicity
  even if the clock steps backwards."
  [uses kind cmd now-s]
  (let [k (name kind)
        old (get-in uses [k cmd])
        prev-score (if old (decay-score old now-s) 0.0)
        entry {:score (+ prev-score 1.0)
               :last (max (double now-s) (double (or (:last old) now-s)))}]
    (assoc-in uses [k cmd] entry)))

(defn top-uses [uses kind limit now-s]
  (->> (get uses (name kind))
       (map (fn [[cmd u]] [cmd (decay-score u now-s)]))
       (sort-by (fn [[cmd sc]] [(- sc) cmd]))
       (take limit)
       (mapv first)))

(defn dock-commands
  "Pinned primary commands first, then up to `learned-slots` learned habits, then
  the remaining primary commands, with no duplicate labels."
  [kind uses now-s]
  (let [base (primary-commands kind)
        fixed (vec (take pinned-slots base))
        fixed-labels (set (map :label fixed))
        known (into {} (map (juxt :label identity)) (concat (secondary-commands kind) base))
        learned (->> (top-uses uses kind (+ learned-slots pinned-slots) now-s)
                     (remove fixed-labels)
                     (take learned-slots)
                     (mapv #(get known % (cmd-send %))))
        learned-labels (set (map :label learned))
        rest-cmds (into [] (remove #(learned-labels (:label %))) (drop pinned-slots base))]
    (vec (concat fixed learned rest-cmds))))

;; ---------------------------------------------------------------------------
;; Predictive local echo (non-authoritative overlay on the cursor row)
;; ---------------------------------------------------------------------------

(def echo-grace-ms 250)

(defn predict-init [] {:entries [] :paused-until-gen 0})

(defn- predictable-cp? [cp]
  (or (= cp 0x7F) (<= 0x20 cp 0x7E) (<= 0xC0 cp 0x17F)))

(defn predict-typed
  "Queue locally typed TEXT at GEN and NOW-MS when PREDICT-ECHO-OK? is true."
  [st text gen now-ms predict-echo-ok?]
  (if-not (and predict-echo-ok? (string? text) (pos? (count text)))
    st
    (let [new-entries (mapv (fn [g]
                              (let [cp #?(:clj (.codePointAt ^String g 0) :cljs (.codePointAt g 0))]
                                {:glyph (when (predictable-cp? cp) g)
                                 :cp cp
                                 :gen gen
                                 :sent-at now-ms}))
                            (glyphs text))]
      (update st :entries into new-entries))))

(defn- row-plain-chars [runs]
  (mapv first (cells runs)))

(defn- echo-arrived? [entries row-runs cursor-x cols]
  (let [chars (reduce (fn [acc {:keys [glyph cp]}]
                        (cond (nil? glyph) (reduced nil)
                              (= cp 0x7F) (if (seq acc) (pop acc) (reduced nil))
                              :else (conj acc glyph)))
                      [] entries)]
    (if (nil? chars)
      true
      (let [start (- cursor-x (count chars))]
        (if (or (< start 0) (> cursor-x cols))
          true
          (let [row-cs (row-plain-chars row-runs)]
            (every? (fn [i] (= (get row-cs (+ start i)) (nth chars i)))
                    (range (count chars)))))))))

(defn predict-settle
  "Reconcile queued predictions against a frame at GEN with CURSOR-X/Y/COLS and
  NOW-MS. Drops confirmed echoed prefixes, pauses on un-echoed prompts after
  `echo-grace-ms`, and resets immediately when `predict-echo-ok?` is false."
  [st {:keys [gen cursor-x cursor-y cols grid predict-echo-ok?]} now-ms]
  (cond
    (not predict-echo-ok?) (predict-init)
    (empty? (:entries st)) st
    :else
    (let [entries (:entries st)
          row-runs (get grid cursor-y)
          ;; Entries sent before this frame's gen may now be echoed
          older (vec (take-while #(< (:gen %) gen) entries))
          newer (vec (drop (count older) entries))]
      (cond
        ;; If older entries already appear on screen, drop them
        (and (seq older) (echo-arrived? older row-runs cursor-x cols))
        (assoc st :entries newer)

        ;; If the oldest entry timed out without echoing, pause until next frame
        (>= (- now-ms (:sent-at (first entries))) echo-grace-ms)
        {:entries [] :paused-until-gen (inc (long gen))}

        :else st))))

(defn predict-overlay
  "Return {:row y :cells [{:x :glyph} ...] :cursor-x cx} or nil when the
  authoritative grid alone should be drawn."
  [st {:keys [gen cursor-x cursor-y cols rows predict-echo-ok?]}]
  (when (and predict-echo-ok?
             (seq (:entries st))
             (<= (:paused-until-gen st 0) (long (or gen 0)))
             (integer? cursor-y) (<= 0 cursor-y (dec rows))
             (integer? cursor-x) (>= cursor-x 0))
    (loop [es (:entries st) cx cursor-x out []]
      (if-let [{:keys [glyph cp]} (first es)]
        (cond
          (nil? glyph)
          (when (seq out) {:row cursor-y :cells out :cursor-x cx})

          (= cp 0x7F)
          (if (seq out)
            (recur (rest es) (dec cx) (pop out))
            nil)

          (< cx (dec cols))
          (recur (rest es) (inc cx) (conj out {:x cx :glyph glyph}))

          :else
          (when (seq out) {:row cursor-y :cells out :cursor-x cx}))
        (when (seq out) {:row cursor-y :cells out :cursor-x cx})))))

(defn row-segments-with-overlay
  "Like `row-segments`, overlaying locally predicted characters on the cursor
  row (marked {:predicted true}) and advancing the cursor segment to overlay's
  :cursor-x."
  [runs cursor-col overlay]
  (if-not (and overlay (seq (:cells overlay)))
    (row-segments runs cursor-col)
    (let [base (trim-cells (cells runs))
          ;; Expand base with blanks up to max predicted column / cursor
          max-x (apply max (or cursor-col 0) (:cursor-x overlay) (map :x (:cells overlay)))
          by-col (loop [cs base at 0 acc {}]
                   (if-let [[g st w] (first cs)]
                     (recur (rest cs) (+ at w) (assoc acc at [g st w false]))
                     acc))
          patched (reduce (fn [m {:keys [x glyph]}]
                            (assoc m x [glyph {} 1 true]))
                          by-col (:cells overlay))
          cur-x (:cursor-x overlay)
          expanded (loop [x 0 out []]
                     (if (> x max-x)
                       out
                       (if-let [[g st w pred?] (get patched x)]
                         (recur (+ x w) (conj out [g st w (= x cur-x) pred?]))
                         (recur (inc x) (conj out [" " {} 1 (= x cur-x) false])))))]
      (reduce (fn [segs [g st _ cur? pred?]]
                (let [prev (peek segs)]
                  (if (and prev (not cur?) (not (:cursor prev))
                           (= pred? (boolean (:predicted prev)))
                           (= st (:style prev)))
                    (conj (pop segs) (update prev :text str g))
                    (conj segs (cond-> {:text g :style st}
                                 cur? (assoc :cursor true)
                                 pred? (assoc :predicted true))))))
              [] expanded))))
