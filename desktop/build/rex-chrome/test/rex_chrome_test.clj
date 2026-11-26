(ns rex-chrome-test
  "desktop/lib/rex_chrome.clj's plan: which Chrome window a pane adopts, which
  window manager address a new window got, and what the pane shows."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [rex-chrome :as rc]))

(def w1 {:id 1 :type "normal" :incognito false :tabs [{:url "https://a/" :title "A" :active true} {:url "https://b/" :title "B"}]})
(def w2 {:id 2 :type "normal" :incognito false :tabs [{:url "https://c/" :title "C" :active true}]})
(def inc3 {:id 3 :type "normal" :incognito true :tabs [{:url "https://a/" :title "A" :active true} {:url "https://b/" :title "B"}]})

(deftest adoptable
  (testing "the window the pane had, while Chrome still runs"
    (is (= w2 (rc/adoptable [w1 w2] #{} {:window 2 :urls ["https://x/"]}))))
  (testing "else one Chrome restored with the same tabs"
    (is (= w1 (rc/adoptable [w2 w1] #{} {:window 99 :urls ["https://a/" "https://b/"]}))))
  (testing "never one another pane holds, nor an incognito or popup window"
    (is (nil? (rc/adoptable [w1] #{1} {:window 1 :urls (rc/urls-of w1)})))
    (is (nil? (rc/adoptable [inc3] #{} {:urls (rc/urls-of inc3)})))
    (is (nil? (rc/adoptable [(assoc w1 :type "popup")] #{} {:window 1}))))
  (testing "a new pane adopts nothing"
    (is (nil? (rc/adoptable [w1 w2] #{} {:urls []})))
    (is (nil? (rc/adoptable [w1 w2] #{} nil)))))

(deftest new-address
  (let [before [{:address "0xa" :title "x - Google Chrome"}]]
    (is (= "0xb" (rc/new-address before (conj before {:address "0xb" :title "New Tab - Google Chrome"}) "A")))
    (testing "several new windows: the page's title picks one, else none"
      (let [after (conj before {:address "0xb" :title "A - Google Chrome"} {:address "0xc" :title "C - Google Chrome"})]
        (is (= "0xb" (rc/new-address before after "A")))
        (is (nil? (rc/new-address before after "")))))
    (is (nil? (rc/new-address before before "A")) "none yet")))

(deftest titles
  (is (= "A" (rc/pane-title w1)))
  (is (= "Chrome" (rc/pane-title {:tabs [{:url "chrome://newtab/" :title "" :active true}]})))
  (is (= "ab" (rc/pane-title {:tabs [{:title "a\u001bb" :active true}]})) "no escape reaches the terminal")
  (is (= "\u001b]2;A\u001b\\" (rc/osc-title "A")))
  (is (str/includes? (rc/screen {:status :open :window w1}) "> https://a/"))
  (is (str/includes? (rc/screen {:status :no-chrome}) "Enter: start Chrome")))

(deftest files
  (is (= "/r/block_9.edn" (rc/claim-file "/r" "block/9")))
  (is (= "/r/block:9.edn" (rc/claim-file "/r" "block:9")))
  (is (= {:urls ["https://a/"] :state "/s.edn"} (rc/parse-args ["--state" "/s.edn" "https://a/"])))
  (is (= {:urls [] :state "/s.edn" :resume true} (rc/parse-args ["--resume" "/s.edn"]))))
