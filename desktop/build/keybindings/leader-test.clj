(ns leader-test
  (:require [clojure.test :refer [deftest is run-tests]]
            [clojure.edn :as edn]))
(load-file "desktop/bin/keyleader")
(require '[segel-ipc :as segel])

(def grammar
  (keyleader/validate! (edn/read-string (slurp "desktop/configs/keybindings/leader.edn"))))

(defn term-nav-with [program direction]
  (let [calls (atom [])]
    (with-redefs [mux/kaj-send! (fn [_ b] (swap! calls conj [:send b]))
                  keylog/log! (fn [& _] nil)
                  keyleader/nav! (fn [_ d _] (swap! calls conj [:nav d]))]
      (keyleader/term-nav! grammar [:kaj "9"] direction (if (string? program) [program] program)))
    @calls))

(deftest the-pane-comes-from-the-innermost-terminal
  (is (nil? (keyleader/pane {})) "a plain shell or the desktop")
  (is (nil? (keyleader/pane {"TERM_PROGRAM" "ghostty"})) "Ghostty without a multiplexer")
  (is (= [:kaj "9"] (keyleader/pane {"TERM_PROGRAM" "kaj" "KAJ_PANE" "9"})))
  (is (nil? (keyleader/pane {"TERM_PROGRAM" "ghostty" "KAJ_PANE" "9"}))
      "a KAJ_PANE inherited from an outer Kaj does not count once another terminal sets TERM_PROGRAM")
  (is (nil? (keyleader/pane {"TERM_PROGRAM" "kaj" "KAJ_PANE" ""}))))

(deftest kaj-panes-and-the-desktop-navigate-through-segel
  (let [calls (atom [])]
    (with-redefs [mux/kaj-send! (fn [p b] (swap! calls conj [:kaj-send p b]))
                  keylog/log! (fn [& row] (swap! calls conj (vec row)))
                  segel/dispatch! (fn [d] (swap! calls conj d))]
      (keyleader/nav! [:kaj "9"] "left")
      (keyleader/term-nav! grammar [:kaj "9"] "left" ["nvim"])
      (keyleader/term-nav! grammar [:kaj "9"] "left" ["bash"]))
    (is (= [["focus" {:direction "left"}] ["action" "desktop" "focus left" "Focus left window"]
            [:kaj-send "9" "\u0008"] ["forward" "kaj" "Ctrl+h" "Forwarded to neovim"]
            ["focus" {:direction "left"}] ["action" "desktop" "Ctrl+h" "Focus left window"]]
           @calls))))

(deftest ghostty-and-the-desktop-navigate-through-segel
  (let [calls (atom [])]
    (with-redefs [keylog/log! (fn [& _] nil)
                  segel/dispatch! (fn [d] (swap! calls conj d))]
      (keyleader/nav! nil "right"))
    (is (= [["focus" {:direction "right"}]] @calls))))

(deftest shells-keep-ctrl-l-and-editors-keep-all-four
  (is (= [[:send "\u000c"]] (term-nav-with "bash" "right")))
  (is (= [[:nav "left"]] (term-nav-with "bash" "left")))
  (is (= [[:send "\u0008"]] (term-nav-with "nvim" "left")))
  (is (= [[:nav "right"]] (term-nav-with "btop" "right"))))

(deftest skal-keeps-ctrl-l-by-its-argv0
  (is (= ["bb" "skal"] (mux/program-names {:name "bb" :argv0 "skal"})))
  (is (= ["bash"] (mux/program-names {:name "bash" :argv0 "-bash"})) "a login shell's -")
  (is (= [".nvim-real" "nvim"] (mux/program-names {:name ".nvim-real" :argv0 "/home/u/.guix-home/profile/bin/nvim"})))
  (is (= [[:send "\u000c"]] (term-nav-with ["bb" "skal"] "right")))
  (is (= [[:nav "up"]] (term-nav-with ["bb" "skal"] "up")) "Ctrl+k stays focus up, as in bash")
  (is (= [[:nav "right"]] (term-nav-with ["bb"] "right")) "other bb programs do not keep it"))

(deftest programs-keep-only-the-keys-they-use
  (is (= [[:nav "left"]] (term-nav-with "pi" "left")) "Pi has no Ctrl+h, so focus moves")
  (is (= [[:send "\n"]] (term-nav-with "pi" "down")))
  (is (= [[:send "\u000b"]] (term-nav-with "fzf" "up")) "fzf moves its selection with Ctrl+j/k")
  (is (= [[:nav "right"]] (term-nav-with "fzf" "right"))))

(deftest window-keys-mean-the-same-in-every-context
  (doseq [context [:desktop :kaj :idea]]
    (is (= [["h" "Focus left"] ["j" "Focus down"] ["k" "Focus up"] ["l" "Focus right"]]
           (take 4 (keyleader/menu grammar context "w")))
        (str context))))

(deftest root-menu-starts-with-the-palette
  (is (= ["SPC" "Command palette"] (first (keyleader/menu grammar :kaj nil))))
  (is (= ["SPC" "Command palette"] (first (keyleader/menu grammar :desktop nil)))))

(deftest dot-picks-and-d-closes-in-one-key
  (is (not-any? #(= "d" (first %)) (keyleader/menu grammar :desktop nil))
      "Alt+W alone closes a desktop window")
  (is (= {["."] :session/switch ["d"] :pane/close ["a"] :agent/pick}
         (into {} (for [b (keyleader/in-context grammar :kaj) :when (#{["."] ["d"] ["a"]} (:keys b))] [(:keys b) (:kaj b)])))
      "in Kaj, . picks a session, d closes the pane and a picks an agent"))

(deftest old-cmd-space-sequences-are-launcher-shortcuts
  (let [es (keyleader/desktop-entries grammar)
        by-shortcut (into {} (keep (fn [e] (when (:shortcut e) [(:shortcut e) e])) es))]
    (is (= "Choose buffer, tab or window" (:label (by-shortcut "bb"))) "Cmd+Space b b is typed bb")
    (is (= "Cmd+Space b b" (:keys (by-shortcut "bb"))) "the row still shows the old keys")
    (is (= "Last workspace" (:label (by-shortcut "tab`"))) "TAB is typed tab")
    (is (= "Find file, launch app or switch workspace" (:label (by-shortcut ".")))))
  (let [ran (atom [])]
    (with-redefs [keylog/log! (fn [& _] nil)
                  keyleader/spawn! (fn [argv] (swap! ran conj argv))]
      (keyleader/run-desktop! grammar ["."]))
    (is (= [["~/.local/bin/custom-launcher"]] @ran) "choosing the row runs what Cmd+Space . ran")))

(deftest the-which-key-panel-follows-the-leader-submap
  (is (= {:title "Alt+Space t" :rows (keyleader/menu grammar :chrome "t")} (keyleader/submap-panel grammar "local-chrome-t")))
  (is (some #{["n" "New tab"]} (:rows (keyleader/submap-panel grammar "local-chrome-t"))))
  (is (nil? (keyleader/submap-panel grammar "reset"))))

(defn desktop-run-with [keys]
  (let [calls (atom [])]
    (with-redefs [keyleader/run! (fn [argv & _] (swap! calls conj (vec argv)) "")
                  keyleader/choose-window! (fn [] (swap! calls conj :choose-window))
                  keylog/log! (fn [& _] nil)]
      (keyleader/run-desktop! grammar keys))
    @calls))

(deftest b-b-picks-a-window-from-the-launcher-and-searches-tabs-in-chrome
  (is (= [:choose-window] (desktop-run-with ["b" "b"])))
  (is (= "ctrl+shift+k" (:chrome (some #(when (= ["b" "b"] (:keys %)) %) (keyleader/in-context grammar :chrome)))))
  (is (re-find #"chrome must be a chord" (keyleader/binding-problem {:keys ["b" "b"] :label "x" :desktop :choose-window :chrome "ctrl+f13"})))
  (is (nil? (keyleader/binding-problem {:keys ["e"] :label "x" :chrome "ctrl+shift+e"})))
  (is (not-any? #(= "e" (first %)) (keyleader/menu grammar :desktop nil)) "Alt+E, not a leader key, toggles Chrome's tab list")
  (is (some #{["e" "Edit scrollback"]} (keyleader/menu grammar :kaj nil))))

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
