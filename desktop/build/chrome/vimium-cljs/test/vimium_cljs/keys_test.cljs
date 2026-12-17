(ns vimium-cljs.keys-test
  (:require [cljs.test :refer [deftest is testing]]
            [clojure.string :as str]
            [clojure.test.check.clojure-test :refer-macros [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [vimium-cljs.keys :as k]))

(defn- ev [key & {:as m}] (merge {:key key} m))

(deftest key-strings
  (is (= "a" (k/key-string (ev "a"))))
  (is (= "A" (k/key-string (ev "A" :shift true))))
  (is (= "<c-o>" (k/key-string (ev "o" :ctrl true))))
  (is (= "<a-f>" (k/key-string (ev "f" :alt true))))
  (is (= "<c-A>" (k/key-string (ev "A" :ctrl true :shift true))) "shift folds into the letter")
  (is (= "<s-left>" (k/key-string (ev "ArrowLeft" :shift true))))
  (is (= "<space>" (k/key-string (ev " "))))
  (is (= "<f12>" (k/key-string (ev "F12"))))
  (is (nil? (k/key-string (ev "Shift" :shift true))) "a bare modifier is no key")
  (is (= "?" (k/key-string (ev "?" :shift true))))
  (testing "mapkey translates"
    (is (= "j" (k/key-string (ev "n") {"n" "j"} false))))
  (testing "ignoreKeyboardLayout reads the physical key"
    (is (= "f" (k/key-string (ev "u" :code "KeyF") {} true)))
    (is (= "?" (k/key-string (ev "_" :code "Slash" :shift true) {} true)))))

(deftest escapes
  (is (k/escape? (ev "Escape") "<escape>" true))
  (is (not (k/escape? (ev "Escape" :key-code 229) "<escape>" true)) "IME escape")
  (is (k/escape? (ev "[" :ctrl true) "<c-[>" true))
  (is (not (k/escape? (ev "[" :ctrl true) "<c-[>" false))))

(deftest key-sequences
  (is (= ["g" "g"] (k/parse-key-sequence "gg")))
  (is (= ["<c-o>"] (k/parse-key-sequence "<c-o>")))
  (is (= ["<c-A>" "b"] (k/parse-key-sequence "<C-A>b")))
  (is (= ["<a-c-x>"] (k/parse-key-sequence "<c-a-x>")) "modifiers sorted")
  (is (= ["<left>"] (k/parse-key-sequence "<Left>")))
  (is (= ["<space>" "x"] (k/parse-key-sequence "<Space>x")))
  (is (= ["<" "<"] (k/parse-key-sequence "<<")) "<< is two keys")
  (is (= ["<c-->"] (k/parse-key-sequence "<c-->")) "modified minus")
  (is (= ["<a-c-->"] (k/parse-key-sequence "<C-A-->")) "multi-modified minus"))

(deftest config-entries-as-text
  (is (= "map j scrollDown count=3\nmap r reload hard\nunmap J"
         (k/mappings-text [["j" "scrollDown" {"count" 3}] ["r" "reload" {:hard true}] ["J" nil]]))))

(deftest options
  (is (= {} (k/parse-options "")))
  (is (= {"hard" true} (k/parse-options "hard")))
  (is (= {"count" 3 "x" "a b"} (k/parse-options "count=3 x=\"a b\"")))
  (is (= {} (k/parse-options "count=zz")) "a non-numeric count is dropped"))

(def user-text "# Insert your preferred key mappings here.\nmap i focusInput\nmap w previousTab\nmap e nextTab\nunmap J\nunmap K\nmap h goBack\nmap l goForward\nmap p Vomnibar.activateTabSelection\nmap <c-o> visitPreviousTab\nunmap N")

(deftest user-mappings
  (let [m (k/effective-mappings user-text)
        cmd #(:command ((:entries m) %))]
    (is (= [] (:errors m)))
    (is (= "focusInput" (cmd "i")))
    (is (= "previousTab" (cmd "w")))
    (is (= "nextTab" (cmd "e")))
    (is (= "goBack" (cmd "h")))
    (is (= "goForward" (cmd "l")))
    (is (= "Vomnibar.activateTabSelection" (cmd "p")))
    (is (= "visitPreviousTab" (cmd "<c-o>")))
    (is (nil? (cmd "J")))
    (is (nil? (cmd "K")))
    (is (nil? (cmd "N")))
    (is (= "scrollDown" (cmd "j")) "defaults stay")
    (is (= "reload" (cmd "R")))
    (is (= {"hard" true} (:options ((:entries m) "R"))))))

(deftest mapping-errors
  (let [m (k/parse-mappings "map x noSuchCommand\nmap <q-x> scrollDown\nmap\nfrobnicate x\nmap gg scrollDown bogus=1\nmapkey ab c")]
    (is (= 6 (count (:errors m))))
    (is (empty? (:entries m))))
  (is (= {"n" "j"} (:mapkeys (k/parse-mappings "mapkey n j"))))
  (is (empty? (:entries (k/parse-mappings "map j scrollDown\nunmapAll"))))
  (is (= ["j"] (:order (k/parse-mappings "\" comment\nmap j \\\nscrollDown"))) "comments and continuations")
  (let [m (k/parse-mappings "map <c-z-a> scrollDown")]
    (is (= 1 (count (:errors m))) "second invalid modifier after sort is rejected")
    (is (empty? (:entries m))))
  (is (empty? (:entries (k/parse-mappings "map <c-a> scrollDown\nunmap <C-a>"))) "unmap normalizes key casing"))

(defn- run [trie keys & {:keys [pass]}]
  (reduce (fn [[st out] key]
            (let [{:keys [state result] :as r} (k/step trie st key (= key "<esc>") pass)]
              [state (conj out (if (= result :command) [(:command (:command r)) (:count r)] result))]))
          [k/initial []] keys))

(deftest state-machine
  (let [t (k/trie (k/effective-mappings user-text))]
    (is (= [["scrollDown" nil]] (second (run t ["j"]))))
    (is (= [:pending ["scrollToTop" nil]] (second (run t ["g" "g"]))))
    (is (= [:pending :pending ["scrollDown" 12]] (second (run t ["1" "2" "j"]))))
    (is (= [:pending :pending ["scrollDown" nil]] (second (run t ["3" "g" "j"]))) "a count dies when the sequence leaves its prefix")
    (is (= [:pending ["nextTab" 3]] (second (run t ["3" "e"]))))
    (is (= [:pending :reset] (second (run t ["g" "<esc>"]))))
    (is (= [:pass] (second (run t ["<esc>"]))))
    (is (= [:pass] (second (run t ["Q"]))) "unmapped keys go to the page")
    (is (= [:pass] (second (run t ["K"]))) "the user's unmap")
    (is (= [:pending :pass] (second (run t ["g" "Q"]))))
    (is (= [["visitPreviousTab" nil]] (second (run t ["<c-o>"]))))
    (is (= [:pass] (second (run t ["0"]))) "0 starts no count")
    (is (= [:pending :pending ["scrollDown" 10]] (second (run t ["1" "0" "j"])))))
  (testing "pass keys"
    (let [t (k/trie (k/effective-mappings ""))]
      (is (= [:pass] (second (run t ["j"] :pass "jk")))))
    (let [t (k/trie (k/effective-mappings ""))]
      (is (= [:pending ["nextTab" nil]] (second (run t ["g" "t"] :pass "t"))) "never inside a sequence"))
    (let [t (k/trie (k/parse-mappings "map j scrollDown\nmap <c-j> scrollUp"))]
      (is (= [["scrollDown" nil]] (second (run t ["j"] :pass "<c-j>"))) "pass-keys matches parsed keys, not substrings")
      (is (= [:pass] (second (run t ["<c-j>"] :pass "<c-j>")))))))

(deftest trie-priority
  (let [t (k/trie (k/parse-mappings "map g scrollDown\nmap gg scrollToTop"))]
    (is (= "scrollDown" (:command (get t "g"))) "an earlier single key wins over a longer sequence")))

(deftest command-keys
  (is (= ["j" "<c-e>"] (get (k/command-keys (k/effective-mappings "")) "scrollDown"))))

(def ^:private gen-mod (gen/elements ["a" "c" "m" "s" "A" "C" "M" "S"]))
(def ^:private gen-bad-mod (gen/elements ["b" "d" "q" "x" "z" "Z"]))
(def ^:private gen-key-atom (gen/elements ["a" "A" "-" "j" "left" "Left" "space" "Space" "enter"]))

(defspec parse-key-sequence-is-idempotent-and-handles-modified-minus 200
  (prop/for-all [mods (gen/vector gen-mod 1 3)
                 atom-k gen-key-atom]
    (let [raw (str "<" (str/join "-" (conj mods atom-k)) ">")
          [parsed :as ks] (k/parse-key-sequence raw)]
      (and (= 1 (count ks))
           (= ks (k/parse-key-sequence parsed))
           (or (not= atom-k "-") (str/ends-with? parsed "->"))))))

(defspec bad-modifier-rejects-invalid-modifier-in-any-position 200
  (prop/for-all [good (gen/vector gen-mod 0 2)
                 bad gen-bad-mod
                 before? gen/boolean
                 atom-k gen-key-atom]
    (let [mods (if before? (cons bad good) (conj good bad))
          raw (str "<" (str/join "-" (concat mods [atom-k])) ">")
          m (k/parse-mappings (str "map " raw " scrollDown"))]
      (and (seq (:errors m)) (empty? (:entries m))))))

(defspec unmap-normalizes-casing-and-modifier-order 200
  (prop/for-all [m1 (gen/elements ["a" "c" "m" "s"])
                 m2 (gen/elements ["a" "c" "m" "s"])
                 atom-k (gen/elements ["a" "-" "left" "space"])]
    (let [k1 (str "<" m1 "-" m2 "-" atom-k ">")
          k2 (str "<" (str/upper-case m2) "-" (str/upper-case m1) "-" (if (> (count atom-k) 1) (str/capitalize atom-k) atom-k) ">")
          m (k/parse-mappings (str "map " k1 " scrollDown\nunmap " k2))]
      (and (empty? (:errors m)) (empty? (:entries m))))))

(defspec pass-keys-match-parsed-sequences-never-substrings 200
  (prop/for-all [mod-ch (gen/elements ["a" "c" "m" "s"])
                 letter (gen/elements ["j" "k" "a" "e" "x"])]
    (let [pk (str "<" mod-ch "-" letter ">")
          t (k/trie (k/parse-mappings (str "map " letter " scrollDown\nmap " pk " scrollUp")))]
      (and (= :pass (:result (k/step t k/initial pk false pk)))
           (= :command (:result (k/step t k/initial letter false pk)))))))
