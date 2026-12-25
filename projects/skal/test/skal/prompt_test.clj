(ns skal.prompt-test
  (:require [clojure.test :refer [deftest is]]
            [skal.api :as api]
            [skal.prompt :as prompt]
            [skal.state :as st]
            [skal.width :as width]))

(deftest default-prompt-hides-exit-code
  (let [before @st/last-exit]
    (try (reset! st/last-exit 0)
         (let [ok (prompt/default-prompt)]
           (reset! st/last-exit 3)
           (is (= ok (prompt/default-prompt)))
           (is (not (re-find #"\u001b\[31m" (prompt/default-prompt)))))
         (finally (reset! st/last-exit before)))))

(deftest lambda-leads-the-default-prompt
  (let [before @st/prompt-symbol]
    (try (reset! st/prompt-symbol st/default-prompt-symbol)
         (let [p (prompt/default-prompt)]
           (is (re-find #"^λ\u00a0\u001b\[1;95m" p))
           (is (not (re-find #"🐟" p)))
           (is (re-find #"\n\u00a0  $" p)))
         (is (= 1 (width/display-width "λ")))
         (finally (reset! st/prompt-symbol before)))))

(deftest prompt-symbol-can-be-overridden
  (let [before @st/prompt-symbol]
    (try (api/set-prompt-symbol! "🐟")
         (let [p (prompt/default-prompt)]
           (is (re-find #"^🐟\u00a0\u001b\[1;95m" p))
           (is (not (re-find #"λ" p)))
           (is (re-find #"\n\u00a0  $" p))
           (is (= 3 (width/display-width (last (clojure.string/split p #"\n"))))))
         (finally (reset! st/prompt-symbol before)))))

(deftest erase-code-counts-rows
  (is (= "\r\u001b[1A" (prompt/erase-code "🐟\u00a0\u001b[1;95m~/x\u001b[0m\n\u00a0  " 80)))
  (is (= "\r" (prompt/erase-code "$ " 80)))
  (is (= "\r\u001b[2A" (prompt/erase-code "🐟\u00a0abcdefghi\n> " 10)))
  (is (= "\r\u001b[1A" (prompt/erase-code "🐟\u00a0abcdefg\n> " 10)))
  (is (= "\r\u001b[1A" (prompt/erase-code "λ\u00a0abcdefgh\n> " 10)))
  (is (= "\r\u001b[2A" (prompt/erase-code "λ\u00a0abcdefghi\n> " 10))))

(deftest take-early-only-once
  (reset! prompt/early "a\nb")
  (is (= "\r\u001b[1A" (prompt/take-early! 80)))
  (is (nil? (prompt/take-early! 80))))
