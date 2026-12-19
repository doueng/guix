(ns review-test
  (:require [clojure.test :refer [deftest is run-tests]]
            [babashka.process :as p]
            [clojure.string :as str]))
(load-file "desktop/bin/keyguide")
(load-file "desktop/bin/keyleader")

(alter-var-root #'keyleader/config-path (constantly (constantly "desktop/configs/keybindings/leader.edn")))
(alter-var-root #'keyguide/config-path (constantly (constantly "desktop/configs/keybindings/bindings.edn")))
(def leader-grammar (keyleader/load-grammar))

(deftest palette-skips-focus-moves
  (is (not-any? #(= "leader:w h" (:value %)) (keyleader/desktop-entries leader-grammar))
      "the leader's focus moves are left out; the guide's Ctrl+Alt chords teach them"))

(deftest grammar-rejects-invalid-actions
  (doseq [[why b] [["direction" {:keys ["w" "h"] :label "x" :nav "sideways"}]
                   ["Kaj action" {:keys ["w" "h"] :label "x" :kaj :bogus}]
                   ["desktop action" {:keys ["w" "h"] :label "x" :desktop :bogus}]
                   ["label" {:keys ["w" "h"] :label " " :nav "left"}]
                   ["unknown field" {:keys ["w" "h"] :label "x" :nvm "<cmd>x<cr>"}]
                   ["argv shape" {:keys ["w" "h"] :label "x" :desktop-command "launcher"}]
                   ["nav with another action" {:keys ["w" "h"] :label "x" :nav "left" :kaj :pane/close}]]]
    (is (thrown? clojure.lang.ExceptionInfo
                 (keyleader/validate! {:terminal {:keeps [["^nvim$" "hjkl"]]} :groups [["w" "W"]] :bindings [b]}))
        why)))

(deftest inventory-includes-the-leader-grammar
  (let [rows (->> (:out (p/shell {:out :string} "snabb" "desktop/pi/agent/skills/keybindings/scripts/inventory.bb" "."))
                  str/split-lines
                  (map #(str/split % #"\t")))
        leader-rows (filter #(str/starts-with? (first %) "leader ") rows)]
    (doseq [context ["desktop" "kaj" "idea"]]
      (is (some #(and (= (str "leader " context) (first %)) (= "SPC w h" (second %))) leader-rows) context))
    (is (some #(str/starts-with? (nth % 3) "keybindings/leader.edn:") leader-rows))))

(deftest ghostty-leaves-application-chords-alone
  (let [binds (set (re-seq #"(?m)^keybind = ([^=]+)=" (:out (p/shell {:out :string} "ghostty" "+list-keybinds"))))]
    (doseq [chord ["ctrl+enter"]]
      (is (not (contains? (set (map second binds)) chord)) (str "Ghostty consumes " chord)))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
