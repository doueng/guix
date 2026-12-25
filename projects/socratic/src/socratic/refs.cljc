(ns socratic.refs
  (:require [clojure.string :as str]))

(def ^:private ref-re #"(\d+)\.(\d+)\.(\d+)")

(defn parse-range
  "{:from ref :to ref} for a range string, or nil when it does not parse."
  [s]
  (when (and (string? s) (not (re-find #"[\r\n]" s)))
    (let [s (str/trim s)]
      (when-let [[_ a sc l rest] (re-matches #"(\d+)\.(\d+)\.(\d+)(?:[ \t]*[-–][ \t]*(.+))?" s)]
        (let [from (str a "." sc "." l)]
          (cond
            (nil? rest) {:from from :to from}
            (re-matches #"\d+" rest) {:from from :to (str a "." sc "." rest)}
            (re-matches ref-re rest) {:from from :to rest}
            :else nil))))))

(defn index
  "Lookup tables for a subject's lines: {:pos {ref i} :lines [...]}."
  [lines]
  {:lines (vec lines)
   :pos (into {} (map-indexed (fn [i l] [(:ref l) i])) lines)})

(defn passage
  "The lines of range string S in document order, stage directions included,
  or nil when either end is not a line or the range runs backwards or spans
  more than MAX lines (default 80)."
  ([idx s] (passage idx s 80))
  ([{:keys [pos lines]} s max]
   (when (and pos lines (pos? max))
     (when-let [{:keys [from to]} (parse-range s)]
       (let [i (pos from) j (pos to)]
         (when (and i j (<= i j) (< (- j i) max))
           (subvec lines i (inc j))))))))

(defn valid? [idx s] (some? (passage idx s)))

(defn normalise
  "The canonical string for a valid range: 3.2.82 or 3.2.82-96 or 3.2.82-3.3.4."
  [s]
  (when-let [{:keys [from to]} (parse-range s)]
    (if (= from to)
      from
      (let [[a1 s1] (str/split from #"\.") [a2 s2 l2] (str/split to #"\.")]
        (if (and (= a1 a2) (= s1 s2)) (str from "-" l2) (str from "-" to))))))

(def cite-re
  "How the tutor cites a passage inline: [[3.2.82-96]]."
  #"\[\[[ \t]*(\d+\.\d+\.\d+(?:[ \t]*[-–][ \t]*\d+(?:\.\d+\.\d+)?)?)[ \t]*\]\]")

(def ^:private cite-split-re
  #"\[\[[ \t]*\d+\.\d+\.\d+(?:[ \t]*[-–][ \t]*\d+(?:\.\d+\.\d+)?)?[ \t]*\]\]")

(defn split-citations
  "TEXT as [text cite text cite ... text]: the prose between citations, and
  each cited range as written."
  [text]
  (let [text (or text "")]
    (loop [out [] rest text]
      (if-let [m (re-find cite-split-re rest)]
        (let [i (str/index-of rest m)]
          (recur (conj out (subs rest 0 i) (second (re-find cite-re m))) (subs rest (+ i (count m)))))
        (conj out rest)))))

(defn citations
  [text]
  (mapv second (re-seq cite-re (or text ""))))
