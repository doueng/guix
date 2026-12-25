(ns skal.keys-test
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.edn :as edn]
            [skal.keymap :as keymap]
            [skal.keys :as k]
            [skal.edit :as edit]
            [skal.term :as term]))

(def rex (edn/read-string (slurp "test/skal/rex_keys.edn")))

(deftest rex-bytes-decode-to-their-keys
  (doseq [[key legacy kitty] (map vector (:keys rex) (:legacy rex) (:kitty rex))]
    (testing key
      (is (contains? (k/sequences key) legacy))
      (is (contains? (k/sequences key) kitty))
      (is (= key (k/decode kitty)))
      (when-not (= key "ctrl+h") (is (= key (k/decode legacy)))))))

(deftest chord-names
  (is (= "ctrl+alt+x" (k/canonical "Alt+Ctrl+X")))
  (is (= "ctrl+x ctrl+e" (k/canonical "ctrl+x  ctrl+e")))
  (is (contains? (k/sequences "ctrl+x ctrl+e") "\u0018\u0005"))
  (is (thrown? Exception (k/parse "hyper+q"))))

(deftest default-keymap-is-valid
  (let [km (keymap/defaults)
        known? (fn [a] (or (contains? edit/actions a) (contains? keymap/glue-actions a)))]
    (doseq [tbl [:insert :normal]]
      (is (= [] (:problems (keymap/check km tbl known?))) tbl))))

(deftest user-keymap-merges-and-unbinds
  (let [m (keymap/merge-keymaps (keymap/defaults) {:editing-mode :emacs :insert {"ctrl+f" "skal-accept-suggestion-and-run" "ctrl+t" nil}})]
    (is (= :emacs (:editing-mode m)))
    (is (= "skal-accept-suggestion-and-run" (get-in m [:insert "ctrl+f"])))
    (is (not (contains? (:insert m) "ctrl+t")))
    (is (= :yank (get-in m [:insert "ctrl+y"])))))

(deftest a-chord-lead-waits-for-the-next-key
  (let [t (term/trie [["\u0018\u0005" :edit-in-editor] ["\u0001" :beginning-of-line]])]
    (is (contains? (:prefixes t) "\u0018"))
    (is (not (contains? (:bound t) "\u0018")))
    (is (contains? (:bound (term/trie [["\u0018" :nothing] ["\u0018\u0005" :edit-in-editor]])) "\u0018")
        "a lead bound on its own stays bound, and waits ambiguous-ms")))
