(ns brygga.hints
  (:require [brygga.cells :as cells]
            [clojure.string :as str]))

(def alphabet "asdfqwerzxcvjklmiuopghtybn")

(def patterns
  [{:re #"(?:https?://|git@|git://|ssh://|ftp://|file:///)[^\s()\"']+" :wrap true}
   {:re #"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}" :wrap true}
   {:re #"[0-9a-f]{7,128}" :wrap true}
   {:re #"(?:[.\w~$@-]+)?(?:/[.\w@-]+)+/?" :wrap true}
   {:re #"[k-z]{8,32}" :alone true}
   {:re #"\[([^\[\]\r\n]+)\]" :group true}])

(defn cell-cols [^String line]
  (let [n (count line)]
    (loop [i 0 col 0 out (transient [])]
      (if (< i n)
        (let [cp (.codePointAt line (int i)) k (Character/charCount cp)]
          (recur (+ i k) (+ col (cells/width cp)) (reduce conj! out (repeat k col))))
        (persistent! out)))))

(defn- flatten-lines [lines width]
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

(defn- found [lines width]
  (let [hs (sort-by (juxt :index (comp - :len)) (hits lines width))]
    (mapv #(select-keys % [:row :col :text])
          (reduce (fn [kept h] (if (some #(and (<= (:index %) (:index h)) (< (:index h) (+ (:index %) (:len %)))) kept) kept (conj kept h)))
                  [] hs))))

(defn- labelled [targets]
  (let [n (count targets)
        digits (loop [d 1 cap (count alphabet)] (if (< cap n) (recur (inc d) (* cap (count alphabet))) d))]
    (vec (map-indexed (fn [i t] (assoc t :hint (hint i digits))) targets))))

(defn targets [lines width]
  (labelled (found lines width)))

(defn pane-targets [screens]
  (labelled (vec (for [[block lines width] screens t (found lines width)] (assoc t :block block)))))

(defn rects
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

(defn step [targets input]
  (let [ms (filter #(str/starts-with? (:hint %) input) targets)]
    (cond (empty? ms) :none
          (and (= 1 (count ms)) (= input (:hint (first ms)))) (first ms)
          :else :more)))
