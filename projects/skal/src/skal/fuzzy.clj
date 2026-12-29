(ns skal.fuzzy
  (:require [clojure.string :as str]))

(def ^:private score-match 16)
(def ^:private gap-start -3)
(def ^:private gap-extension -1)
(def ^:private bonus-boundary 8)
(def ^:private bonus-non-word 8)
(def ^:private bonus-camel (+ bonus-boundary gap-extension))
(def ^:private bonus-consecutive (- (+ gap-start gap-extension)))
(def ^:private bonus-boundary-white bonus-boundary)
(def ^:private bonus-boundary-delimiter bonus-boundary)

;; Compact integer char classes + 128-entry ASCII lookup table (zero keyword allocs per char).
(def ^:private cls-white 0)
(def ^:private cls-lower 1)
(def ^:private cls-upper 2)
(def ^:private cls-number 3)
(def ^:private cls-letter 4)
(def ^:private cls-delimiter 5)
(def ^:private cls-non-word 6)

(def ^:private ascii-class-lut
  (vec (for [i (range 128)]
         (let [c (char i)]
           (cond (Character/isWhitespace c) cls-white
                 (and (>= i 97) (<= i 122)) cls-lower
                 (and (>= i 65) (<= i 90)) cls-upper
                 (and (>= i 48) (<= i 57)) cls-number
                 (#{\/ \, \: \; \|} c) cls-delimiter
                 :else cls-non-word)))))

(defn- char-class
  [c]
  (let [code (int c)]
    (if (< code 128)
      (nth ascii-class-lut code)
      (let [ch (char c)]
        (cond (Character/isWhitespace ch) cls-white
              (Character/isLowerCase ch) cls-lower
              (Character/isUpperCase ch) cls-upper
              (Character/isDigit ch) cls-number
              (Character/isLetter ch) cls-letter
              :else cls-non-word)))))

(def ^:private bonus-lut
  ;; 7x7 flattened lookup table: prev * 7 + cls
  (vec (for [prev (range 7) cls (range 7)]
         (cond
           (and (not= cls cls-white) (= prev cls-white)) bonus-boundary-white
           (and (not= cls cls-white) (= prev cls-delimiter)) bonus-boundary-delimiter
           (and (not= cls cls-white) (= prev cls-non-word)) bonus-boundary
           (or (and (= prev cls-lower) (= cls cls-upper))
               (and (not= prev cls-number) (= cls cls-number))) bonus-camel
           (or (= cls cls-non-word) (= cls cls-delimiter)) bonus-non-word
           (= cls cls-white) bonus-boundary-white
           :else 0))))

(defn- bonus
  [prev cls]
  (nth bonus-lut (+ (* prev 7) cls)))

(defn- score-span
  [^String text ^String folded ^String pat from to]
  (let [m (count pat)]
    (loop [i from, pi 0, score 0, gap? false, run 0, first-bonus 0
           prev (if (pos? from) (char-class (.charAt text (dec from))) cls-white)
           pos (transient [])]
      (if (or (>= i to) (>= pi m))
        [score (persistent! pos)]
        (let [cls (char-class (.charAt text i))]
          (if (= (.charAt folded i) (.charAt pat pi))
            (let [b (nth bonus-lut (+ (* prev 7) cls))
                  fb (cond (zero? run) b
                           (and (>= b bonus-boundary) (> b first-bonus)) b
                           :else first-bonus)
                  b (if (zero? run) b (max b fb bonus-consecutive))]
              (recur (inc i) (inc pi) (+ score score-match (if (zero? pi) (* 2 b) b))
                     false (inc run) fb cls (conj! pos i)))
            (recur (inc i) pi (+ score (if gap? gap-extension gap-start))
                   true 0 0 cls pos)))))))

(defn- fuzzy
  [text ^String folded ^String pat]
  (let [m (count pat)]
    (if (zero? m)
      [0 []]
      (when-let [end (loop [i 0 at 0]
                       (if (= i m)
                         at
                         (let [j (.indexOf folded (int (.charAt pat i)) (int at))]
                           (when (>= j 0) (recur (inc i) (inc j))))))]
        (let [start (loop [i (dec m) at (dec end)]
                      (let [j (.lastIndexOf folded (int (.charAt pat i)) (int at))]
                        (if (zero? i) j (recur (dec i) (dec j)))))]
          (score-span text folded pat start end))))))

(defn fold
  [^String s]
  (let [a (.toCharArray s)]
    (dotimes [i (alength a)] (aset a i (Character/toLowerCase (aget a i))))
    (String. a)))

(defn- term
  [w]
  (let [fold? (= w (fold w))
        w (if fold? (fold w) w)
        [not? kind w] (if (str/starts-with? w "!") [true :exact (subs w 1)] [false :fuzzy w])
        [kind w] (if (and (not= w "$") (str/ends-with? w "$")) [:suffix (subs w 0 (dec (count w)))] [kind w])
        [kind w] (cond (str/starts-with? w "'") [(if not? :fuzzy :exact) (subs w 1)]
                       (str/starts-with? w "^") [(if (= kind :suffix) :equal :prefix) (subs w 1)]
                       :else [kind w])]
    (when (seq w) {:kind kind :not? not? :pat w :fold? fold?})))

(defn parse
  "A query's terms in sets: a line must match some term of every set.
  Words apart by spaces are sets of one; a | between words joins them in
  one set; a backslash before a space keeps it in the word."
  [q]
  (let [words (map #(str/replace % "\t" " ") (str/split (str/replace (str/trim q) "\\ " "\t") #" +"))]
    (loop [[w & more :as ws] words sets [] set [] new? false bar? false]
      (cond
        (empty? ws) (cond-> sets (seq set) (conj set))
        (and (= w "|") (seq set) (not bar?)) (recur more sets set false true)
        :else (if-let [t (term w)]
                (if new?
                  (recur more (conj sets set) [t] true false)
                  (recur more sets (conj set t) true false))
                (recur more sets set new? false))))))

(defn- exact-at
  [^String text ^String hay ^String pat]
  (loop [i (.indexOf hay pat) best nil best-bonus -1]
    (if (neg? i)
      best
      (let [b (if (zero? i) bonus-boundary-white (bonus (char-class (.charAt text (dec i))) (char-class (.charAt text i))))
            [best best-bonus] (if (> b best-bonus) [i b] [best best-bonus])]
        (if (>= b bonus-boundary) best (recur (.indexOf hay pat (int (inc i))) best best-bonus))))))

(defn- match-term
  [{:keys [kind pat fold?]} ^String text ^String lower]
  (let [^String hay (if fold? lower text)
        n (count pat)
        at (fn [i] (score-span text hay pat i (+ i n)))]
    (case kind
      :fuzzy (fuzzy text hay pat)
      :exact (some-> (exact-at text hay pat) at)
      :prefix (when (.startsWith hay ^String pat) (at 0))
      :suffix (when (.endsWith hay ^String pat) (at (- (count hay) n)))
      :equal (when (= hay pat) (at 0)))))

(defn match
  "{:score :pos} when text matches a term of every set, the first that
  does, pos the matched indices in order; nil when a set fails. lower is
  (fold text), given to save folding it again at each key."
  ([sets text] (match sets text (fold text)))
  ([sets text lower]
   (let [single? (= 1 (count sets))]
     (if single?
       (let [s (first sets)]
         (when-let [[sc p] (if (= 1 (count s))
                             (let [t (first s)
                                   m (match-term t text lower)]
                               (cond (and m (:not? t)) nil
                                     m m
                                     (:not? t) [0 []]
                                     :else nil))
                             (reduce (fn [acc t]
                                       (let [m (match-term t text lower)]
                                         (cond (and m (:not? t)) acc
                                               m (reduced m)
                                               (:not? t) [0 []]
                                               :else acc)))
                                     nil s))]
           {:score sc :pos p}))
       (loop [ss sets score 0 pos []]
         (if-let [s (first ss)]
           (when-let [[sc p] (reduce (fn [acc t]
                                       (let [m (match-term t text lower)]
                                         (cond (and m (:not? t)) acc
                                               m (reduced m)
                                               (:not? t) [0 []]
                                               :else acc)))
                                     nil s)]
             (recur (next ss) (+ score sc) (into pos p)))
           {:score score :pos (vec (distinct (sort pos)))}))))))

(defn candidates
  [lines]
  (let [seen (java.util.HashSet.)]
    (into [] (comp (filter #(.add seen %)) (map (fn [l] {:line l :lower (fold l)})))
          (rseq (vec lines)))))

(defn- ascii-str? [^String s]
  (let [n (count s)]
    (loop [i 0]
      (cond (>= i n) true
            (>= (int (.charAt s i)) 128) false
            :else (recur (inc i))))))

(def ^:private native-fuzzy-search
  (delay (resolve 'skal.native/fuzzy-search)))

(defn search
  "The candidates matching query as [{:line :score :pos}], best first and,
  at equal scores, newest first; for a blank query all of them, newest first.
  Optional LIMIT bounds results via O(N*L + M log K) native top-K selection."
  ([cands query] (search cands query 0))
  ([cands query limit]
   (if-let [nf (and (vector? cands) (ascii-str? query) @native-fuzzy-search)]
     (nf cands query limit)
     (let [terms (parse query)]
       (if (empty? terms)
         (let [src (if (pos? limit) (take limit cands) cands)]
           (mapv (fn [{:keys [line]}] {:line line :score 0 :pos []}) src))
         (let [res (->> cands
                        (keep-indexed (fn [i {:keys [line lower]}]
                                        (when-let [m (match terms line lower)]
                                          (assoc m :line line :i i))))
                        (sort-by (juxt (comp - :score) :i)))]
           (mapv #(dissoc % :i) (if (pos? limit) (take limit res) res))))))))
