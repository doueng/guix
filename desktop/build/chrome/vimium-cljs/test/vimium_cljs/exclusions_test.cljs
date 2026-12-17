(ns vimium-cljs.exclusions-test
  (:require [cljs.test :refer [deftest is]]
            [clojure.test.check.clojure-test :refer-macros [defspec]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop :include-macros true]
            [vimium-cljs.exclusions :as x]
            [vimium-cljs.keys :as k]))

(def rules [{:pass-keys "" :pattern "https?://go.example/*"}
            {:pass-keys "j k" :pattern "https?://docs.example/*"}
            {:pass-keys "kx" :pattern "*://docs.example/a*"}])

(deftest rules-for-urls
  (is (nil? (x/rule-for-url rules "https://other.example/")))
  (is (= {:enabled false :pass-keys ""} (x/rule-for-url rules "https://go.example/doc")))
  (is (= {:enabled false :pass-keys ""} (x/rule-for-url rules "http://go.example/")) "? is a regexp ?")
  (is (nil? (x/rule-for-url rules "https://go.example")) "anchored at the end")
  (is (= {:enabled true :pass-keys "jk"} (x/rule-for-url rules "https://docs.example/b")))
  (is (= {:enabled true :pass-keys "jkx"} (x/rule-for-url rules "https://docs.example/a1")) "pass keys merge")
  (is (= {:enabled true :pass-keys "<c-a><c-e>"}
         (x/rule-for-url [{:pattern "*://x/*" :pass-keys "<c-a><c-e>"} {:pattern "*://x/1" :pass-keys "<C-a>"}] "https://x/1"))
      "pass keys dedupe by parsed key sequence, not raw chars")
  (is (nil? (x/rule-for-url [{:pattern "(" :pass-keys ""}] "https://x/")) "a broken pattern matches nothing"))

(defspec rule-for-url-preserves-and-dedupes-parsed-key-sequences 200
  (prop/for-all [seqs (gen/vector (gen/elements ["j" "k" "<c-a>" "<C-a>" "<c-e>" "<a-c-->" "<space>"]) 1 8)
                 split-at-i (gen/choose 0 8)]
    (let [i (min split-at-i (count seqs))
          r1 {:pattern "*://x/*" :pass-keys (apply str (take i seqs))}
          r2 {:pattern "*://x/p" :pass-keys (apply str (drop i seqs))}
          res (x/rule-for-url (filter #(seq (:pass-keys %)) [r1 r2]) "https://x/p")
          want (distinct (mapcat k/parse-key-sequence seqs))]
      (and (true? (:enabled res))
           (= (vec want) (k/parse-key-sequence (:pass-keys res)))))))
