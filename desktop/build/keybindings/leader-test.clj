(ns leader-test
  (:require [clojure.test :refer [deftest is run-tests]]
            [clojure.edn :as edn]))
(load-file "desktop/bin/keyleader")

(def grammar
  (keyleader/validate! (edn/read-string (slurp "desktop/configs/keybindings/leader.edn"))))

(deftest the-pane-comes-from-the-innermost-terminal
  (is (nil? (keyleader/pane {})) "a plain shell or the desktop")
  (is (nil? (keyleader/pane {"TERM_PROGRAM" "ghostty"})) "Ghostty without a multiplexer")
  (is (= [:kaj "9"] (keyleader/pane {"TERM_PROGRAM" "kaj" "KAJ_PANE" "9"})))
  (is (nil? (keyleader/pane {"TERM_PROGRAM" "ghostty" "KAJ_PANE" "9"}))
      "a KAJ_PANE inherited from an outer Kaj does not count once another terminal sets TERM_PROGRAM")
  (is (nil? (keyleader/pane {"TERM_PROGRAM" "kaj" "KAJ_PANE" ""}))))

(deftest terminal-keeper-rules-and-program-names
  (let [rules (get-in grammar [:terminal :keeps])]
    (is (= "bash" (keyleader/keeper rules "l" ["bash"])))
    (is (nil? (keyleader/keeper rules "h" ["bash"])))
    (is (= "nvim" (keyleader/keeper rules "h" ["nvim"])))
    (is (nil? (keyleader/keeper rules "l" ["btop"])))
    (is (= ["bb" "skal"] (mux/program-names {:name "bb" :argv0 "skal"})))
    (is (= ["bash"] (mux/program-names {:name "bash" :argv0 "-bash"})))
    (is (= [".nvim-real" "nvim"] (mux/program-names {:name ".nvim-real" :argv0 "/home/u/.guix-home/profile/bin/nvim"})))
    (is (= "skal" (keyleader/keeper rules "l" ["bb" "skal"])))
    (is (nil? (keyleader/keeper rules "k" ["bb" "skal"])))
    (is (nil? (keyleader/keeper rules "l" ["bb"])))
    (is (nil? (keyleader/keeper rules "h" ["pi"])))
    (is (= "pi" (keyleader/keeper rules "j" ["pi"])))
    (is (= "fzf" (keyleader/keeper rules "k" ["fzf"])))
    (is (nil? (keyleader/keeper rules "l" ["fzf"])))))

(deftest menu-and-submap-structure
  (doseq [context [:desktop :kaj :idea]]
    (is (= ["h" "j" "k" "l"] (take 4 (map first (keyleader/menu grammar context "w")))) (str context)))
  (doseq [context [:kaj :desktop]]
    (is (= "SPC" (ffirst (keyleader/menu grammar context nil)))))
  (is (= {:title "Alt+Space t" :rows (keyleader/menu grammar :chrome "t")}
         (keyleader/submap-panel grammar "local-chrome-t")))
  (is (nil? (keyleader/submap-panel grammar "reset")))
  (is (re-find #"chrome must be a chord"
               (keyleader/binding-problem {:keys ["b" "b"] :label "x" :desktop :choose-window :chrome "ctrl+f13"})))
  (is (nil? (keyleader/binding-problem {:keys ["e"] :label "x" :chrome "ctrl+shift+e"}))))

(deftest grammar-rejects-ambiguity
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Duplicate leader sequence"
        (keyleader/validate! {:terminal {:keeps [["^nvim$" "hjkl"]]} :groups [["w" "W"]]
                              :bindings [{:keys ["w" "h"] :label "Left" :nav "left"} {:keys ["w" "h"] :label "Right" :nav "right"}]})))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"known group"
        (keyleader/validate! {:terminal {:keeps [["^nvim$" "hjkl"]]} :groups [["w" "W"]] :bindings [{:keys ["x" "h"] :label "Left" :nav "left"}]})))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"doom-match must be one of"
        (keyleader/validate! {:terminal {:keeps [["^nvim$" "hjkl"]]} :groups [["w" "W"]]
                              :bindings [{:keys [","] :label "Switch" :kaj :tab/pick :doom-match :same}]})))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"one key that is not a group"
        (keyleader/validate! {:terminal {:keeps [["^nvim$" "hjkl"]]} :groups [["w" "W"]]
                              :bindings [{:keys ["w" "h"] :label "Left" :nav "left"}
                                         {:keys ["w"] :label "Edit" :kaj :pane/scrollback}]})))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"alt-space must be"
        (keyleader/validate! {:terminal {:keeps [["^nvim$" "hjkl"]]} :groups [["w" "W"]]
                              :apps [{:class "kitty" :alt-space :launcher}]
                              :bindings [{:keys ["w" "h"] :label "Left" :nav "left"}]})))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Duplicate app class"
        (keyleader/validate! {:terminal {:keeps [["^nvim$" "hjkl"]]} :groups [["w" "W"]]
                              :apps [{:class "kitty" :alt-space :pass} {:class "kitty" :alt-space ["ctrl+b"]}]
                              :bindings [{:keys ["w" "h"] :label "Left" :nav "left"}]})))
  (is (re-find #"unknown fields" (keyleader/binding-problem {:keys ["t" "n"] :label "x" :herdr :new-tab})) "Herdr is gone")
  (is (keyleader/validate! {:terminal {:keeps [["^nvim$" "hjkl"]]} :groups [["t" "Tabs"]]
                            :bindings [{:keys ["t" "h"] :label "Previous" :kaj :tab/previous}
                                       {:keys ["t" "H"] :label "Move left" :kaj :tab/move-left :chrome "ctrl+shift+pageup"}]})
      "Alt+Space submaps bind Shift, so t h and t H are different keys")
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"KEYS from hjkl"
        (keyleader/validate! {:terminal {:keeps [["^bash$" "x"]]} :groups [["w" "W"]]
                              :bindings [{:keys ["w" "h"] :label "Left" :nav "left"}]})))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no context"
        (keyleader/validate! {:terminal {:keeps [["^nvim$" "hjkl"]]} :groups [["w" "W"]] :bindings [{:keys ["w" "h"] :label "x"}]}))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
