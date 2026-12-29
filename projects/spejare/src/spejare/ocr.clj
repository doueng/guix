(ns spejare.ocr
  (:require [babashka.process :as process]
            [clojure.string :as str]
            [spejare.local :as local])
  (:import [java.io ByteArrayInputStream]))

(def ^:private timeout-ms 10000)
(def min-conf 35.0)

(defn- parse-conf [s]
  (when-let [v (try (Double/parseDouble (str/trim (str s))) (catch Exception _ nil))]
    (when (and (number? v) (<= 0.0 v 100.0)) v)))

(defn read-tsv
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
  "TSV as {:size [w h] :lines [[{:text :x :y :w :h :conf} ...] ...]} in the
  picture's pixels, or nil without a page row. Rows that are no word on the
  page, have invalid confidence, or fall below min-conf are dropped."
  [tsv]
  (let [rows (for [line (str/split-lines (str tsv))
                   :let [cells (str/split line #"\t" 12)
                         ns (map parse-long (take 10 cells))]
                   :when (and (= 12 (count cells)) (every? some? ns))]
               [ns (nth cells 10) (str/trim (last cells))])
        [pw ph] (some (fn [[[level _ _ _ _ _ _ _ w h]]] (when (and (= 1 level) (pos? w) (pos? h)) [w h])) rows)]
    (when pw
      {:size [pw ph]
       :lines (->> rows
                   (keep (fn [[[level page block par line _ x y w h] conf-s text]]
                           (when-let [conf (when (= 5 level) (parse-conf conf-s))]
                             (when (and (>= conf min-conf) (seq text) (<= 0 x) (<= 0 y) (pos? w) (pos? h)
                                        (<= (+ x w) pw) (<= (+ y h) ph))
                               [[page block par line] {:text text :x x :y y :w w :h h :conf conf}]))))
                   (partition-by first)
                   (mapv #(mapv second %)))})))

(def ^:private roles
  #{"button" "link" "tab" "menu" "field" "icon" "checkbox" "text" "word" "heading" "please"})

(defn- phrase
  [prompt]
  (let [qs (local/quotes prompt)
        ws (local/words prompt)]
    (cond
      (seq qs) (when (= 1 (count qs)) (local/words (first qs)))
      (some #{"every" "all" "each"} ws) nil
      :else (->> ws (drop-while local/filler) reverse (drop-while roles) reverse))))

(defn- runs
  [phrase line]
  (->> (for [box line, w (local/words (:text box))] [w box])
       (partition (count phrase) 1)
       (filter #(= phrase (map first %)))
       (map #(map second %))))

(defn- on-screen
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
  other button. Attaches :conf as the minimum word confidence across the match."
  [{:keys [size lines]} prompt region]
  (when-let [wanted (seq (phrase prompt))]
    (let [[found & more] (mapcat #(runs wanted %) lines)]
      (when (and found (not more))
        (let [confs (keep :conf found)]
          (cond-> (assoc (on-screen found size region) :label (str/join " " (map :text (distinct found))))
            (seq confs) (assoc :conf (apply min confs))))))))
