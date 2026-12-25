(ns skal.width
  (:require [skal.width-table :as table]))

(def ^:private OTHER 0)
(def ^:private EXTEND 1)
(def ^:private ZWJ 2)
(def ^:private PREPEND 3)
(def ^:private RI 4)
(def ^:private L 5)
(def ^:private V 6)
(def ^:private T 7)
(def ^:private SYLLABLE 8)
(def ^:private CONTROL 9)
(def ^:private MODIFIER 10)

(def ^:private starts table/starts)
(def ^:private values table/values)
(def ^:private blocks table/blocks)
(def ^:private last-run (dec (count starts)))

(defn- props
  [cp]
  (loop [lo (if (< cp 0x40000) (nth blocks (bit-shift-right cp 8)) 0)
         hi (if (< cp 0x3FF00) (nth blocks (inc (bit-shift-right cp 8))) last-run)]
    (if (< lo hi)
      (let [mid (quot (+ lo hi 1) 2)]
        (if (<= (nth starts mid) cp) (recur mid hi) (recur lo (dec mid))))
      (nth values lo))))

(defn- klass [v] (bit-and (bit-shift-right v 2) 15))
(defn- pict? [v] (bit-test v 6))
(defn- vs-base? [v] (bit-test v 7))
(defn- consonant? [v] (bit-test v 8))
(defn- linker? [v] (bit-test v 9))
(defn- modifiable? [v] (bit-test v 10))
(defn- lv? [cp] (zero? (rem (- cp 0xAC00) 28)))

(defn- joins?
  [pcp pv pk cp v k ri emoji incb]
  (cond (or (= pk CONTROL) (= k CONTROL)) false
        (or (= k EXTEND) (= k ZWJ)) true
        (= pk PREPEND) true
        :else (or (and (= pk L) (or (= k L) (= k V) (= k SYLLABLE)))
                  (and (or (= pk V) (and (= pk SYLLABLE) (lv? pcp))) (or (= k V) (= k T)))
                  (and (or (= pk T) (= pk SYLLABLE)) (= k T))
                  (and (= incb 2) (consonant? v))
                  (and (= pk ZWJ) (= emoji 2) (pict? v))
                  (and (= pk RI) (= k RI) (odd? ri))
                  (and (= k MODIFIER) (modifiable? pv)))))

(defn- clusters
  [f init ^String r]
  (let [n (count r)]
    (loop [i 0 acc init start 0 cw 0 pcp -1 pv 0 ri 0 emoji 0 incb 0]
      (if (>= i n)
        (if (neg? pcp) acc (unreduced (f acc start n cw)))
        (let [c (int (.charAt r i))
              d (if (and (<= 0xD800 c 0xDBFF) (< (inc i) n)) (int (.charAt r (inc i))) 0)
              pair? (<= 0xDC00 d 0xDFFF)
              cp (if pair? (+ 0x10000 (bit-shift-left (- c 0xD800) 10) (- d 0xDC00)) c)
              v (props cp)
              j (if pair? (+ i 2) (inc i))]
          (if (and (< v 4) (< pv 4))
            (let [acc (if (neg? pcp) acc (f acc start i cw))]
              (if (reduced? acc) @acc (recur j acc i v cp v 0 0 0)))
            (let [k (klass v)
                  w (bit-and v 3)
                  ri' (if (= k RI) (inc ri) 0)
                  emoji' (cond (pict? v) 1
                               (and (= k EXTEND) (= emoji 1)) 1
                               (and (= k ZWJ) (= emoji 1)) 2
                               :else 0)
                  incb' (cond (linker? v) 2
                              (and (or (= k EXTEND) (= k ZWJ)) (= incb 2)) 2
                              :else 0)]
              (if (and (>= pcp 0) (joins? pcp pv (klass pv) cp v k ri emoji incb))
                (if (and (or (= cp 0xFE0F) (= cp 0xFE0E)) (not (vs-base? pv)))
                  (recur j acc start cw pcp pv ri emoji incb)
                  (let [cw (cond (= cp 0xFE0F) 2
                                 (= cp 0xFE0E) 1
                                 (and (pos? w) (not= k MODIFIER)) 2
                                 :else cw)]
                    (recur j acc start cw cp v ri' emoji' incb')))
                (let [acc (if (neg? pcp) acc (f acc start i cw))]
                  (if (reduced? acc)
                    @acc
                    (recur j acc i w cp v ri' emoji' incb')))))))))))

(defn- add-width [acc _ _ w] (+ acc w))

(def ^:private plain #"[^ -~]")
(def ^:private pieces
  #"\u001b(?:\[[0-?]*[ -/]*[@-~]|\][^\u0007\u001b]*(?:\u0007|\u001b\\)?|[ -/]*[0-~])?|[ -~]?[^ -~\u001b]+")

(defn- escape? [^String piece] (= \u001b (.charAt piece 0)))

(defn- measure [^String s]
  (loop [ps (re-seq pieces s) total (count s)]
    (if-let [p (first ps)]
      (recur (next ps) (+ (- total (count p)) (if (escape? p) 0 (clusters add-width 0 p))))
      total)))

(def ^:private native-width (some-> (find-ns 'skal.native) (ns-resolve 'display-width) deref))
(def ^:private native-cut (some-> (find-ns 'skal.native) (ns-resolve 'cut) deref))

(def ^:private cache (object-array 64))

(defn- clj-width
  [^String s]
  (let [h (bit-and (hash s) 63)
        e (aget cache h)]
    (cond (and e (= s (nth e 0))) (nth e 1)
          (not (re-find plain s)) (count s)
          :else (let [w (measure s)]
                  (aset cache h [s w])
                  w))))

(defn- cut-at
  [^String s w]
  (let [m (re-matcher pieces s)]
    (loop [pos 0 used 0]
      (if-not (.find m)
        (min (count s) (+ pos (- w used)))
        (let [st (.start m)
              used (+ used (- st pos))]
          (cond (> used w) (- st (- used w))
                (escape? (.group m)) (recur (.end m) used)
                :else
                (let [r (clusters (fn [u a b cw] (if (> (+ u cw) w) (reduced [(+ st a)]) (+ u cw)))
                                  used (.group m))]
                  (if (vector? r) (r 0) (recur (.end m) r)))))))))

(defn- clj-cut
  [^String s w]
  (cond (<= (clj-width s) w) s
        (not (re-find plain s)) (subs s 0 (max 0 w))
        :else (subs s 0 (max 0 (cut-at s w)))))

(defn prev-boundary
  "Where the character (grapheme cluster) before index i of s starts: where
  Left and Backspace go. Clusters are decided by what comes before, so the
  text up to i decides it."
  [^String s i]
  (if (<= i 0) 0 (clusters (fn [_ a _ _] a) 0 (subs s 0 (min i (count s))))))

(defn next-boundary
  "Where the character (grapheme cluster) at index i of s ends: where Right
  goes and what Delete takes."
  [^String s i]
  (let [n (count s)]
    (if (>= i n) n (clusters (fn [acc _ b _] (if (> b i) (reduced b) acc)) n s))))

(def ^{:arglists '([s])} display-width
  "Columns s takes on a terminal."
  (or native-width clj-width))

(def ^{:arglists '([s w])} cut
  "The longest start of s that fits in w columns, whole clusters only."
  (or native-cut clj-cut))
