(ns socratic.refs-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [socratic.refs :as refs]
            [socratic.spec :refer [defspec reached!]]
            [socratic.subjects :as subjects]))

(def jc (delay (subjects/subject "julius-caesar")))

(deftest ranges
  (is (= {:from "3.2.82" :to "3.2.96"} (refs/parse-range "3.2.82-96")))
  (is (= {:from "3.2.82" :to "3.3.4"} (refs/parse-range "3.2.82–3.3.4")))
  (is (= {:from "1.2.135" :to "1.2.135"} (refs/parse-range " 1.2.135 ")))
  (is (nil? (refs/parse-range "Act 3")))
  (is (= "3.2.82-96" (refs/normalise "3.2.82-3.2.96"))))

(deftest passages-come-from-the-text
  (let [idx (:idx @jc)
        p (refs/passage idx "3.2.82-83")]
    (is (= ["Friends, Romans, countrymen, lend me your ears." "I come to bury Caesar, not to praise him."] (map :text p)))
    (is (= "ANTONY" (:speaker (first p))))
    (testing "a range that is not in the text, runs backwards or is too long is refused"
      (is (not (refs/valid? idx "3.2.900")))
      (is (not (refs/valid? idx "9.9.9")))
      (is (not (refs/valid? idx "3.2.96-82")))
      (is (not (refs/valid? idx "1.1.1-3.2.1"))))
    (testing "stage directions inside a range are kept"
      (is (some #(= :stage (:kind %)) (refs/passage idx "3.1.84-86"))))))

(deftest the-edition
  (let [s @jc]
    (is (= 18 (count (:units s))))
    (is (= "CC BY-NC 3.0" (get-in s [:source :licence])))
    (is (< 2600 (count (remove #(= :stage (:kind %)) (:lines s)))))
    (is (= "Et tu, Brutè?—Then fall, Caesar." (:text (first (refs/passage (:idx s) "3.1.85")))))))

(def gen-ref
  (gen/fmap (fn [[a s l]] (str a "." s "." l))
            (gen/tuple gen/nat gen/nat gen/nat)))

(def gen-sep
  (gen/let [sp1 (gen/elements ["" " " "\t"])
            dash (gen/elements ["-" "–"])
            sp2 (gen/elements ["" " "])]
    (str sp1 dash sp2)))

(def gen-cite
  (gen/one-of
   [gen-ref
    (gen/fmap (fn [[r sep n]] (str r sep n))
              (gen/tuple gen-ref gen-sep gen/nat))
    (gen/fmap (fn [[r1 sep r2]] (str r1 sep r2))
              (gen/tuple gen-ref gen-sep gen-ref))]))

(def gen-prose-piece
  (gen/frequency
   [[4 (gen/fmap #(str/replace % #"[\[\]]" "") gen/string-ascii)]
    [2 (gen/elements ["[aside]" "[stage direction]" "[[not-a-ref]]" "[[1.2]]" "[[1.2.3\n-4]]" "[]"])]
    [2 (gen/elements ["Brutè—Caesar" "“This was a man.”" "café naïve" "日本語"])]]))

(def gen-prose
  (gen/fmap #(apply str %) (gen/vector gen-prose-piece 0 3)))

(defspec citations-and-split-citations-duality-and-reconstruction 250
  {:reach #{:en-dash :cross-scene :inner-spaces :outer-spaces :non-cite-brackets :unicode :empty}}
  (prop/for-all [parts (gen/vector
                        (gen/tuple gen-prose
                                   (gen/elements ["" " "])
                                   gen-cite
                                   (gen/elements ["" " "]))
                        0 5)
                 tail gen-prose]
    (let [text (str (apply str (for [[p pl c pr] parts] (str p "[[" pl c pr "]]"))) tail)
          split (refs/split-citations text)
          cites (refs/citations text)
          expected-prose (conj (mapv first parts) tail)
          expected-cites (mapv #(nth % 2) parts)
          rebuilt (str (apply str (map (fn [p [_ pl _ pr] c] (str p "[[" pl c pr "]]"))
                                       (butlast (take-nth 2 split))
                                       parts
                                       (take-nth 2 (rest split))))
                       (last split))]
      (reached! :empty (empty? parts))
      (doseq [[p pl c pr] parts]
        (reached! :en-dash (str/includes? c "–"))
        (reached! :cross-scene (boolean (re-find #"[-–]\s*\d+\.\d+\.\d+" c)))
        (reached! :inner-spaces (boolean (re-find #"[ \t][-–]|[-–][ \t]" c)))
        (reached! :outer-spaces (or (seq pl) (seq pr)))
        (reached! :non-cite-brackets (str/includes? p "["))
        (reached! :unicode (boolean (re-find #"[^\x00-\x7F]" p))))
      (reached! :non-cite-brackets (str/includes? tail "["))
      (reached! :unicode (boolean (re-find #"[^\x00-\x7F]" tail)))
      (and (odd? (count split))
           (= expected-prose (vec (take-nth 2 split)))
           (= expected-cites (vec (take-nth 2 (rest split))))
           (= cites expected-cites)
           (= text rebuilt)
           (= [""] (refs/split-citations nil))
           (= [] (refs/citations nil))))))

(defspec parse-range-and-normalise-idempotence-and-roundtrip 250
  {:reach #{:single :same-scene :cross-scene :same-end-collapse :en-dash :padded}}
  (prop/for-all [pad-l (gen/elements ["" " " "\t"])
                 pad-r (gen/elements ["" " "])
                 raw (gen/frequency
                      [[3 gen-cite]
                       [1 (gen/let [a gen/nat s gen/nat l gen/nat sep gen-sep]
                            (str a "." s "." l sep l))]
                       [1 (gen/let [a gen/nat s gen/nat l1 gen/nat l2 gen/nat sep gen-sep]
                            (str a "." s "." l1 sep a "." s "." l2))]])]
    (let [s (str pad-l raw pad-r)
          p (refs/parse-range s)
          norm (refs/normalise s)
          p2 (refs/parse-range norm)]
      (reached! :padded (or (seq pad-l) (seq pad-r)))
      (reached! :en-dash (str/includes? raw "–"))
      (reached! :single (not (re-find #"[-–]" raw)))
      (reached! :same-end-collapse (and (boolean (re-find #"[-–]" raw)) (= (:from p) (:to p))))
      (reached! :same-scene (and (not= (:from p) (:to p))
                                 (= (take 2 (str/split (:from p) #"\."))
                                    (take 2 (str/split (:to p) #"\.")))))
      (reached! :cross-scene (not= (take 2 (str/split (:from p) #"\."))
                                   (take 2 (str/split (:to p) #"\."))))
      (and (some? p)
           (some? norm)
           (= p p2)
           (= norm (refs/normalise norm))
           (if (= (:from p) (:to p))
             (= norm (:from p))
             (let [[a1 s1] (str/split (:from p) #"\.")
                   [a2 s2 l2] (str/split (:to p) #"\.")]
               (if (and (= a1 a2) (= s1 s2))
                 (= norm (str (:from p) "-" l2))
                 (= norm (str (:from p) "-" (:to p))))))))))

(defspec passage-respects-max-cap-and-index-bounds 250
  {:reach #{:single :within-max :exact-max :over-max :backwards :nil-idx :missing-ref}}
  (prop/for-all [n-lines (gen/choose 1 40)
                 max-cap (gen/choose 1 25)
                 i (gen/choose 0 39)
                 j (gen/choose 0 39)
                 use-nil-idx? (gen/frequency [[9 (gen/return false)] [1 (gen/return true)]])
                 use-missing? (gen/frequency [[9 (gen/return false)] [1 (gen/return true)]])]
    (let [lines (mapv (fn [k] {:ref (str (inc (quot k 10)) "." (inc (mod (quot k 5) 2)) "." (inc (mod k 5)))
                               :text (str "line-" k)})
                      (range n-lines))
          idx (when-not use-nil-idx? (refs/index lines))
          ii (min i (dec n-lines))
          jj (min j (dec n-lines))
          r1 (:ref (nth lines ii))
          r2 (:ref (nth lines jj))
          range-str (cond
                      use-missing? "99.99.99"
                      (= ii jj) r1
                      :else (str r1 "-" r2))
          res (refs/passage idx range-str max-cap)
          span (inc (- jj ii))]
      (reached! :nil-idx use-nil-idx?)
      (reached! :missing-ref (and (not use-nil-idx?) use-missing?))
      (when (and (not use-nil-idx?) (not use-missing?))
        (reached! :single (= ii jj))
        (reached! :backwards (> ii jj))
        (reached! :within-max (and (< ii jj) (< span max-cap)))
        (reached! :exact-max (and (<= ii jj) (= span max-cap)))
        (reached! :over-max (and (<= ii jj) (> span max-cap))))
      (cond
        use-nil-idx?
        (and (nil? res) (false? (refs/valid? nil range-str)))

        (or use-missing? (> ii jj) (> span max-cap))
        (nil? res)

        :else
        (= res (subvec lines ii (inc jj)))))))

(defspec parse-range-rejects-malformed-and-multiline 200
  {:reach #{:non-string :newline :malformed}}
  (prop/for-all [bad (gen/one-of
                      [(gen/elements [nil 123 :1.2.3 ["1.2.3"] {}])
                       (gen/elements ["1.2.3\n-4" "1.2.3-\n4" "1.2.3\n" "\n1.2.3" "1.2.3\r-4"])
                       (gen/elements ["" "   " "Act 3" "1.2" "1.2.3.4" "-1.2.3" "1.2.3-"
                                      "1.2.3-4-5" "1.2.3--4" "1.2.a" "1.2.3-a" "1.2.3-1.2"
                                      "1.2.3 extra"])])]
    (reached! :non-string (not (string? bad)))
    (reached! :newline (and (string? bad) (boolean (re-find #"[\r\n]" bad))))
    (reached! :malformed (and (string? bad) (not (re-find #"[\r\n]" bad))))
    (and (nil? (refs/parse-range bad))
         (nil? (refs/normalise bad)))))
