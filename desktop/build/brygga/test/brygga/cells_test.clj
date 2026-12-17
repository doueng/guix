(ns brygga.cells-test
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [brygga.cells :as c]))

(def here (str (fs/parent (fs/parent (fs/parent (fs/absolutize *file*))))))

(deftest characters-take-the-cells-a-terminal-gives-them
  (is (= [1 1 2 2 0 0 2] (map c/width [(int \a) 0x25CF 0x6F22 0x30BF 0x0301 0xFE0F 0x1F389])) "a ● 漢 タ, a mark, VS16, 🎉")
  (is (= 8 (c/cells "漢字 e\u0301 ●")) "2 + 2, a space, e and its mark 1, a space, ●"))

(deftest fit-cuts-to-the-cells-with-an-ellipsis
  (is (= "abc" (c/fit "abc" 3)))
  (is (= "ab…" (c/fit "abcd" 3)))
  (is (= "a…" (c/fit "a漢字" 3)) "a wide character that does not fit before the ellipsis goes")
  (is (= "e\u0301…" (c/fit "e\u0301xyz" 2)) "a mark stays with its character")
  (is (= "" (c/fit "abc" 0)))
  (is (= "漢 " (c/pad "漢" 3))))

(deftest drop-cells-leaves-a-space-for-half-a-wide-character
  (is (= " 字x" (c/drop-cells "漢字x" 1)))
  (is (= "字x" (c/drop-cells "漢字x" 2)))
  (is (= "x" (c/drop-cells "e\u0301x" 1))))

(def gen-text
  (gen/fmap str/join (gen/vector (gen/elements ["a" " " "●" "·" "漢" "タ" "\u0301" "🎉" "\uFE0F" "…"]) 0 40)))

(defn- ref-cps [s]
  (let [n (count s)]
    (loop [i 0 out []]
      (if (< i n)
        (let [cp (.codePointAt ^String s (int i))]
          (recur (+ i (Character/charCount cp)) (conj out [(String. (Character/toChars cp)) (c/width cp)])))
        out))))

(defn- ref-take-cells [s n]
  (loop [[[ch w] & more] (ref-cps s) used 0 acc ""]
    (if (or (nil? ch) (> (+ used w) n))
      acc
      (recur more (+ used w) (str acc ch)))))

(defn- ref-drop-cells [s n]
  (loop [[[ch w] & more :as xs] (ref-cps s) used 0]
    (cond (nil? ch) ""
          (>= used n) (if (zero? w) (recur more used) (apply str (map first xs)))
          (> (+ used w) n) (apply str " " (map first more))
          :else (recur more (+ used w)))))

(deftest property-take-cells-matches-oracle
  (let [seen (atom #{})
        r (tc/quick-check 250
                          (prop/for-all [s gen-text n (gen/choose 0 30)]
                            (let [got (c/take-cells s n)
                                  want (ref-take-cells s n)]
                              (when (zero? n) (swap! seen conj :zero))
                              (when (< (c/cells got) (c/cells s)) (swap! seen conj :truncated))
                              (when (str/includes? s "\u0301") (swap! seen conj :combining))
                              (when (str/includes? s "漢") (swap! seen conj :wide))
                              (and (= want got) (<= (c/cells got) n)))))]
    (is (:pass? r) (pr-str (select-keys r [:seed :shrunk])))
    (is (= #{:zero :truncated :combining :wide} @seen))))

(deftest property-drop-cells-matches-oracle
  (let [seen (atom #{})
        r (tc/quick-check 250
                          (prop/for-all [s gen-text n (gen/choose 0 30)]
                            (let [got (c/drop-cells s n)
                                  want (ref-drop-cells s n)]
                              (when (and (pos? n) (str/starts-with? got " ") (not (str/starts-with? s " ")))
                                (swap! seen conj :split-wide))
                              (when (empty? got) (swap! seen conj :empty-tail))
                              (and (= want got)
                                   (= (+ n (c/cells got)) (max n (c/cells s)))))))]
    (is (:pass? r) (pr-str (select-keys r [:seed :shrunk])))
    (is (= #{:split-wide :empty-tail} @seen))))

(deftest property-fit-matches-oracle
  (let [seen (atom #{})
        r (tc/quick-check 250
                          (prop/for-all [s gen-text n (gen/choose 0 30)]
                            (let [got (c/fit s n)
                                  want (cond (<= (c/cells s) n) s
                                             (pos? n) (str (ref-take-cells s (dec n)) "…")
                                             :else "")]
                              (when (= got s) (swap! seen conj :fits))
                              (when (and (not= got s) (pos? n)) (swap! seen conj :elided))
                              (when (zero? n) (swap! seen conj :zero))
                              (and (= want got) (<= (c/cells got) n)))))]
    (is (:pass? r) (pr-str (select-keys r [:seed :shrunk])))
    (is (= #{:fits :elided :zero} @seen))))

(deftest property-pad-matches-oracle
  (let [r (tc/quick-check 250
                          (prop/for-all [s gen-text n (gen/choose 0 30)]
                            (let [got (c/pad s n)
                                  f (c/fit s n)
                                  want (str f (str/join (repeat (- n (c/cells f)) " ")))]
                              (and (= want got) (= (c/cells got) n)))))]
    (is (:pass? r) (pr-str (select-keys r [:seed :shrunk])))))
