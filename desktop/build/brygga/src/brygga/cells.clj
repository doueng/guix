(ns brygga.cells
  "How many terminal cells text takes, as brygga-render lays the chrome out
  (cp_width in csrc/brygga-render.c, the same table; cells-test checks they
  agree): 2 for wide characters (CJK, emoji), 0 for combining marks,
  variation selectors and zero-width format characters, else 1. The chrome
  is measured, cut and padded in cells, never in chars, so a label never
  draws past its place (T365)."
  (:require [clojure.string :as str]))

(def ranges
  "[first last width] of the code points not 1 cell wide, sorted."
  [[0x0300 0x036F 0] [0x0483 0x0489 0] [0x0591 0x05BD 0] [0x0610 0x061A 0]
   [0x064B 0x065F 0] [0x1100 0x115F 2] [0x1AB0 0x1AFF 0] [0x1DC0 0x1DFF 0]
   [0x200B 0x200F 0] [0x202A 0x202E 0] [0x2060 0x2064 0] [0x20D0 0x20FF 0]
   [0x231A 0x231B 2] [0x2329 0x232A 2] [0x23E9 0x23EC 2] [0x23F0 0x23F0 2]
   [0x23F3 0x23F3 2] [0x25FD 0x25FE 2] [0x2614 0x2615 2] [0x2648 0x2653 2]
   [0x267F 0x267F 2] [0x2693 0x2693 2] [0x26A1 0x26A1 2] [0x26AA 0x26AB 2]
   [0x26BD 0x26BE 2] [0x26C4 0x26C5 2] [0x26CE 0x26CE 2] [0x26D4 0x26D4 2]
   [0x26EA 0x26EA 2] [0x26F2 0x26F3 2] [0x26F5 0x26F5 2] [0x26FA 0x26FA 2]
   [0x26FD 0x26FD 2] [0x2705 0x2705 2] [0x270A 0x270B 2] [0x2728 0x2728 2]
   [0x274C 0x274C 2] [0x274E 0x274E 2] [0x2753 0x2755 2] [0x2757 0x2757 2]
   [0x2795 0x2797 2] [0x27B0 0x27B0 2] [0x27BF 0x27BF 2] [0x2B1B 0x2B1C 2]
   [0x2B50 0x2B50 2] [0x2B55 0x2B55 2] [0x2E80 0x303E 2] [0x3041 0x33FF 2]
   [0x3400 0x4DBF 2] [0x4E00 0x9FFF 2] [0xA000 0xA4CF 2] [0xA960 0xA97F 2]
   [0xAC00 0xD7A3 2] [0xF900 0xFAFF 2] [0xFE00 0xFE0F 0] [0xFE10 0xFE19 2]
   [0xFE20 0xFE2F 0] [0xFE30 0xFE6F 2] [0xFF00 0xFF60 2] [0xFFE0 0xFFE6 2]
   [0x1F004 0x1F004 2] [0x1F0CF 0x1F0CF 2] [0x1F18E 0x1F18E 2] [0x1F191 0x1F19A 2]
   [0x1F200 0x1F251 2] [0x1F300 0x1F64F 2] [0x1F680 0x1F6FF 2] [0x1F7E0 0x1F7EB 2]
   [0x1F90C 0x1F9FF 2] [0x1FA70 0x1FAFF 2] [0x20000 0x3FFFD 2] [0xE0100 0xE01EF 0]])

(defn width
  "Cells code point CP takes."
  [cp]
  (loop [lo 0 hi (dec (count ranges))]
    (if (> lo hi)
      1
      (let [mid (quot (+ lo hi) 2)
            [a b w] (nth ranges mid)]
        (cond (< cp a) (recur lo (dec mid))
              (> cp b) (recur (inc mid) hi)
              :else w)))))

(defn- code-points [s]
  (let [s (str s) n (count s)]
    (loop [i 0 out (transient [])]
      (if (< i n)
        (let [cp (.codePointAt s (int i))] (recur (+ i (Character/charCount cp)) (conj! out cp)))
        (persistent! out)))))

(defn cells "Cells S takes." [s] (reduce + 0 (map width (code-points s))))

(defn- cp-str [cp] (String. (Character/toChars cp)))

(defn take-cells
  "The longest start of S within N cells, with the marks that follow its
  last character."
  [s n]
  (loop [cps (code-points s) used 0 out (StringBuilder.)]
    (let [[cp & more] cps
          w (some-> cp width)]
      (if (or (nil? cp) (> (+ used w) n))
        (str out)
        (recur more (+ used w) (.append out (cp-str cp)))))))

(defn drop-cells
  "S without its first N cells; a wide character cut in two leaves a space
  for its second half."
  [s n]
  (loop [cps (code-points s) used 0]
    (let [[cp & more] cps]
      (cond (nil? cp) ""
            (>= used n) (if (zero? (width cp)) (recur more used) (apply str (map cp-str cps)))
            (> (+ used (width cp)) n) (apply str " " (map cp-str more))
            :else (recur more (+ used (width cp)))))))

(defn fit
  "S within N cells: whole when it fits, else cut and ending in an ellipsis."
  [s n]
  (let [s (str s)]
    (cond (<= (cells s) n) s
          (pos? n) (str (take-cells s (dec n)) "…")
          :else "")))

(defn pad
  "S fitted to N cells and filled out to them with spaces."
  [s n]
  (let [t (fit s n)] (str t (str/join (repeat (- n (cells t)) " ")))))
