(ns spejare.ocr
  "Finds words of a picture with a local tesseract. Nothing leaves the host."
  (:require [babashka.process :as process]
            [clojure.string :as str]
            [spejare.local :as local])
  (:import [java.io ByteArrayInputStream]))

(def ^:private timeout-ms 10000)

(defn read-tsv
  "What the tesseract at BIN reads in PNG, as its TSV, or nil on any failure."
  [bin ^bytes png]
  (try
    (let [proc (process/process {:in (ByteArrayInputStream. png) :out :string :err :string}
                                bin "stdin" "stdout" "--psm" "6" "tsv")
          {:keys [exit out]} (deref proc timeout-ms nil)]
      (if exit
        (when (zero? exit) out)
        (do (process/destroy-tree proc) nil)))
    (catch Exception _ nil)))

(defn parse-tsv
  "TSV as {:size [w h] :lines [[{:text :x :y :w :h} ...] ...]} in the picture's
  pixels, or nil without a page row. Rows that are no word on the page are
  dropped."
  [tsv]
  (let [rows (for [line (str/split-lines (str tsv))
                   :let [cells (str/split line #"\t" 12)
                         ns (map parse-long (take 10 cells))]
                   :when (and (= 12 (count cells)) (every? some? ns))]
               [ns (str/trim (last cells))])
        [pw ph] (some (fn [[[level _ _ _ _ _ _ _ w h]]] (when (and (= 1 level) (pos? w) (pos? h)) [w h])) rows)]
    (when pw
      {:size [pw ph]
       :lines (->> rows
                   (keep (fn [[[level page block par line _ x y w h] text]]
                           (when (and (= 5 level) (seq text) (<= 0 x) (<= 0 y) (pos? w) (pos? h)
                                      (<= (+ x w) pw) (<= (+ y h) ph))
                             [[page block par line] {:text text :x x :y y :w w :h h}])))
                   (partition-by first)
                   (mapv #(mapv second %)))})))

(def ^:private roles
  #{"button" "link" "tab" "menu" "field" "icon" "checkbox" "text" "word" "heading" "please"})

(defn- phrase
  "The words PROMPT expects to read on the screen: the one it quotes, else all
  but what it asks to be done and the kind of thing at its end. Empty when it
  asks for several, which one match cannot answer."
  [prompt]
  (let [qs (local/quotes prompt)
        ws (local/words prompt)]
    (cond
      (seq qs) (when (= 1 (count qs)) (local/words (first qs)))
      (some #{"every" "all" "each"} ws) nil
      :else (->> ws (drop-while local/filler) reverse (drop-while roles) reverse))))

(defn- runs
  "The stretches of LINE that read PHRASE, each as its word boxes."
  [phrase line]
  (->> (for [box line, w (local/words (:text box))] [w box])
       (partition (count phrase) 1)
       (filter #(= phrase (map first %)))
       (map #(map second %))))

(defn- on-screen
  "The rect round BOXES of a picture IW x IH that shows REGION."
  [boxes [iw ih] {:keys [x y w h]}]
  (let [scale (fn [at n size] (/ (* at n) size))
        x1 (long (Math/floor (scale (apply min (map :x boxes)) w iw)))
        y1 (long (Math/floor (scale (apply min (map :y boxes)) h ih)))
        x2 (long (Math/ceil (scale (apply max (map #(+ (:x %) (:w %)) boxes)) w iw)))
        y2 (long (Math/ceil (scale (apply max (map #(+ (:y %) (:h %)) boxes)) h ih)))]
    {:x (+ x x1) :y (+ y y1) :w (- x2 x1) :h (- y2 y1)}))

(defn find-text
  "The rect on the screen of the only place in PARSED (parse-tsv) that reads
  what PROMPT names, or nil when there is none or more than one. It covers the
  matched words, not their whole line: the middle of a toolbar's line is some
  other button."
  [{:keys [size lines]} prompt region]
  (when-let [wanted (seq (phrase prompt))]
    (let [[found & more] (mapcat #(runs wanted %) lines)]
      (when (and found (not more))
        (assoc (on-screen found size region) :label (str/join " " (map :text (distinct found))))))))
