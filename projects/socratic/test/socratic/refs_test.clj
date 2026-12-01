(ns socratic.refs-test
  (:require [clojure.test :refer [deftest is testing]]
            [socratic.spec :refer [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [clojure.string :as str]
            [socratic.refs :as refs]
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

(def gen-ref (gen/fmap (fn [[a s l]] (str a "." s "." l)) (gen/tuple (gen/choose 1 5) (gen/choose 1 5) (gen/choose 1 400))))
(def gen-cite (gen/one-of [gen-ref (gen/fmap (fn [[r n]] (str r "-" n)) (gen/tuple gen-ref (gen/choose 1 400)))]))
(def gen-prose (gen/fmap #(str/replace % #"[\[\]]" "") gen/string-ascii))

(defspec splitting-around-citations-loses-nothing 200
  (prop/for-all [parts (gen/vector (gen/tuple gen-prose gen-cite) 0 5) tail gen-prose]
    (let [text (str (apply str (for [[p c] parts] (str p "[[" c "]]"))) tail)
          split (refs/split-citations text)]
      (and (= (map second parts) (take-nth 2 (rest split)))
           (= (refs/citations text) (vec (take-nth 2 (rest split))))
           (= text (apply str (map-indexed (fn [i x] (if (odd? i) (str "[[" x "]]") x)) split)))))))
