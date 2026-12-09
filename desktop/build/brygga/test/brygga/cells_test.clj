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

(deftest fit-never-passes-its-width
  (let [r (tc/quick-check 200
                          (prop/for-all [s gen-text n (gen/choose 0 30)]
                            (let [f (c/fit s n)]
                              (and (<= (c/cells f) n) (= (c/cells (c/pad s n)) n)
                                   (or (= f s) (str/ends-with? f "…") (= "" f))))))]
    (is (:pass? r) (pr-str (:shrunk r)))))

(deftest brygga-render-measures-with-the-same-table
  (let [src (slurp (str here "/csrc/brygga-render.c"))
        table (subs src (str/index-of src "widths[] = {") (str/index-of src "};" (str/index-of src "widths[] = {")))
        rows (for [[_ lo hi w] (re-seq #"\{0x([0-9A-F]+), 0x([0-9A-F]+), (\d)\}" table)]
               [(Long/parseLong lo 16) (Long/parseLong hi 16) (parse-long w)])]
    (is (= c/ranges rows) "cp_width's table in csrc/brygga-render.c is brygga.cells/ranges")))
