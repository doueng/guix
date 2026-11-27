(ns leader-test
  (:require [clojure.test :refer [deftest is run-tests]]
            [clojure.edn :as edn]
            [clojure.string :as str]))
(load-file "desktop/bin/keyleader")
(require '[hypr.dispatch :as hypr])

(def grammar
  (keyleader/validate! (edn/read-string (slurp "desktop/configs/keybindings/leader.edn"))))

(defn term-nav-with
  "What term-nav! does in Rex block:9 for DIRECTION while PROGRAM runs there
  (a name, or the names mux/program-names gives): [:send KEY] when the
  program keeps the key, else [:nav DIRECTION]."
  [program direction]
  (let [calls (atom [])]
    (with-redefs [mux/rex-foreground-names (constantly (if (string? program) [program] program))
                  mux/rex-send-key! (fn [_ k] (swap! calls conj [:send k]))
                  keylog/log! (fn [& _] nil)
                  keyleader/nav! (fn [_ d _] (swap! calls conj [:nav d]))]
      (keyleader/term-nav! grammar [:rex "block:9"] direction))
    @calls))

;; Each terminal context on purpose: keyleader reads the environment only on
;; its command line, so a test run from a Rex pane cannot steer these.
(deftest the-pane-comes-from-the-innermost-terminal
  (is (nil? (keyleader/pane {})) "a plain shell or the desktop")
  (is (nil? (keyleader/pane {"TERM_PROGRAM" "ghostty"})) "Ghostty without a multiplexer")
  (is (= [:rex "block:9"] (keyleader/pane {"TERM_PROGRAM" "rex" "REX_BLOCK" "block:9" "REX_SESSION" "session:1"})))
  (is (nil? (keyleader/pane {"TERM_PROGRAM" "ghostty" "REX_BLOCK" "block:9"}))
      "a REX_BLOCK inherited from an outer Rex does not count once another terminal sets TERM_PROGRAM")
  (is (nil? (keyleader/pane {"TERM_PROGRAM" "rex" "REX_BLOCK" ""}))))

(defn rex-nav-with
  "The calls nav! or term-nav! (F) makes in Rex block:9, where focus moves
  when MOVED and PROGRAM runs in the foreground."
  [f moved program]
  (let [calls (atom [])]
    (with-redefs [mux/rex-focus! (fn [d] (swap! calls conj [:rex-focus d]) moved)
                  mux/rex-foreground-names (fn [b] (swap! calls conj [:rex-foreground b]) (some-> program vector))
                  mux/rex-send-key! (fn [b k] (swap! calls conj [:rex-send-key b k]))
                  keylog/log! (fn [& row] (swap! calls conj (vec row)))
                  hypr/dispatch! (fn [d] (swap! calls conj d))
                  keyleader/run! (fn [argv & _] (swap! calls conj (vec argv)) "")]
      (f [:rex "block:9"]))
    @calls))

(deftest rex-panes-navigate-through-rex
  (is (= [[:rex-focus "left"] ["action" "rex" "focus left" "Focus left pane"]]
         (rex-nav-with #(keyleader/nav! % "left") true nil)))
  (is (= [[:rex-focus "left"] ["focus" {:direction "left"}] ["action" "hyprland" "focus left" "Focus left window"]]
         (rex-nav-with #(keyleader/nav! % "left") false nil))
      "at Rex's edge focus leaves for Hyprland")
  (is (= [[:rex-foreground "block:9"] [:rex-send-key "block:9" "ctrl+h"] ["forward" "rex" "Ctrl+h" "Forwarded to neovim"]]
         (rex-nav-with #(keyleader/term-nav! grammar % "left") true "nvim"))
      "an editor in a Rex block keeps Ctrl+h")
  (is (= [[:rex-foreground "block:9"] [:rex-focus "left"] ["action" "rex" "Ctrl+h" "Focus left pane"]]
         (rex-nav-with #(keyleader/term-nav! grammar % "left") true "fish"))
      "fish keeps only Ctrl+l, so Ctrl+h moves focus in Rex"))

(deftest ghostty-and-the-desktop-navigate-through-hyprland
  (let [calls (atom [])]
    (with-redefs [keylog/log! (fn [& _] nil)
                  hypr/dispatch! (fn [d] (swap! calls conj d))
                  mux/rex-focus! (fn [& _] (throw (ex-info "asked Rex outside it" {})))]
      (keyleader/nav! nil "right"))
    (is (= [["focus" {:direction "right"}]] @calls))))

(deftest shells-keep-ctrl-l-and-editors-keep-all-four
  (is (= [[:send "ctrl+l"]] (term-nav-with "fish" "right")))
  (is (= [[:nav "left"]] (term-nav-with "fish" "left")))
  (is (= [[:send "ctrl+h"]] (term-nav-with "nvim" "left")))
  (is (= [[:nav "right"]] (term-nav-with "btop" "right"))))

(deftest cljsh-keeps-ctrl-l-by-its-argv0
  ;; Rex's process method on a live cljsh pane: name bb, argv0 cljsh.
  (is (= ["bb" "cljsh"] (mux/program-names {:name "bb" :argv0 "cljsh"})))
  (is (= ["fish"] (mux/program-names {:name "fish" :argv0 "-fish"})) "a login shell's -")
  (is (= [".emacs-31.1-real" "emacs"] (mux/program-names {:name ".emacs-31.1-real" :argv0 "/home/u/.guix-home/profile/bin/emacs"})))
  (is (= [[:send "ctrl+l"]] (term-nav-with ["bb" "cljsh"] "right")))
  (is (= [[:nav "up"]] (term-nav-with ["bb" "cljsh"] "up")) "Ctrl+k stays focus up, as in fish")
  (is (= [[:nav "right"]] (term-nav-with ["bb"] "right")) "other bb programs do not keep it"))

(deftest programs-keep-only-the-keys-they-use
  (is (= [[:nav "left"]] (term-nav-with "pi" "left")) "Pi has no Ctrl+h, so focus moves")
  (is (= [[:send "ctrl+j"]] (term-nav-with "pi" "down")))
  (is (= [[:send "ctrl+k"]] (term-nav-with "fzf" "up")) "fzf moves its selection with Ctrl+j/k")
  (is (= [[:nav "right"]] (term-nav-with "fzf" "right"))))

(deftest window-keys-mean-the-same-in-every-context
  (doseq [context [:desktop :rex :nvim :doom :idea]]
    (is (= [["h" "Focus left"] ["j" "Focus down"] ["k" "Focus up"] ["l" "Focus right"]]
           (take 4 (keyleader/menu grammar context "w")))
        (str context))))

(deftest root-menu-starts-with-the-palette
  (is (= ["SPC" "Command palette"] (first (keyleader/menu grammar :rex nil))))
  (is (= ["SPC" "Command palette"] (first (keyleader/menu grammar :desktop nil)))))

(deftest dot-picks-and-d-closes-in-one-key
  (is (not-any? #(= "d" (first %)) (keyleader/menu grammar :desktop nil))
      "Alt+W alone closes a desktop window")
  (is (not-any? #(= "d" (first %)) (keyleader/menu grammar :doom nil))
      "Doom's SPC d stays its debugger group")
  (is (not-any? #(str/includes? % "window.close") (str/split-lines (keyleader/hypr-config grammar)))
      "The desktop leader does not duplicate Alt+W")
  (is (= {["."] :session/switch ["d"] :pane/close ["a"] :agent/pick}
         (into {} (for [b (keyleader/in-context grammar :rex) :when (#{["."] ["d"] ["a"]} (:keys b))] [(:keys b) (:rex b)])))
      "in Rex, . picks a session, d closes the pane and a picks an agent"))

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

(deftest cmd-space-opens-the-launcher-and-alt-space-routes-by-class
  (let [config (keyleader/hypr-config grammar)
        lines (set (map str/trim (str/split-lines config)))]
    (is (lines "hl.bind(\"SUPER + SPACE\", keys.launcher)"))
    (is (not (str/includes? config "define_submap(\"leader")) "no desktop leader submap is left")
    (is (str/includes? config "hl.bind(\"ALT + SPACE\", keys.alt_space({"))
    (is (lines "[\"dev.engstrand.Rex\"] = \"pass\",") "the Rex client binds Alt+Space itself")
    (is (lines "[\"google-chrome\"] = \"local-chrome\","))
    (is (lines "hl.bind(mods .. \"T\", hl.dsp.submap(\"local-chrome-t\"))"))
    (is (lines "hl.bind(mods .. \"N\", keys.leave_send({ mods = \"CTRL SHIFT\", key = \"y\" }, \"Alt+Space t n\", \"New tab\"))")
        "Alt+Space t n in Chrome opens the Vomnibar in new-tab mode, as Cmd+T")
    (is (lines "hl.bind(mods .. \"SHIFT + H\", keys.leave_send({ mods = \"CTRL SHIFT\", key = \"Page_Up\" }, \"Alt+Space t H\", \"Move tab left\"))"))
    (is (lines "hl.bind(mods .. \"B\", keys.leave_send({ mods = \"CTRL SHIFT\", key = \"k\" }, \"Alt+Space b b\", \"Choose buffer, tab or window\"))")
        "Alt+Space b b searches Chrome's tabs")
    (is (lines "hl.bind(\"escape\", keys.cancel(\"local-chrome-t\", \"Alt+Space t\", \"Escape\"))"))
    (is (not-any? #(str/includes? % "window.close") lines) "Alt+W alone closes a window"))
  (let [expected (keyleader/expected-binds grammar)]
    (is (every? expected [["" 64 "space"] ["" 8 "space"] ["local-chrome-t" 0 "n"] ["local-chrome-t" 8 "n"]
                          ["local-chrome-t" 1 "h"] ["local-chrome-t" 0 "h"] ["local-chrome" 0 "catchall"]])
        "verify-hypr expects Super+Space, Alt+Space and each Chrome key, with and without Alt held")
    (is (not-any? #(str/starts-with? (first %) "leader") expected)))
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
  (is (some #{["e" "Edit scrollback"]} (keyleader/menu grammar :rex nil))))

(deftest grammar-rejects-ambiguity
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"Duplicate leader sequence"
        (keyleader/validate! {:terminal {:keeps [["^nvim$" "hjkl"]]} :groups [["w" "W"]]
                              :bindings [{:keys ["w" "h"] :label "Left" :nav "left"} {:keys ["w" "h"] :label "Right" :nav "right"}]})))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"known group"
        (keyleader/validate! {:terminal {:keeps [["^nvim$" "hjkl"]]} :groups [["w" "W"]] :bindings [{:keys ["x" "h"] :label "Left" :nav "left"}]})))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"doom-match must be one of"
        (keyleader/validate! {:terminal {:keeps [["^nvim$" "hjkl"]]} :groups [["w" "W"]]
                              :bindings [{:keys [","] :label "Switch" :doom "x" :doom-match :same}]})))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"one key that is not a group"
        (keyleader/validate! {:terminal {:keeps [["^nvim$" "hjkl"]]} :groups [["w" "W"]]
                              :bindings [{:keys ["w" "h"] :label "Left" :nav "left"}
                                         {:keys ["w"] :label "Edit" :rex :pane/scrollback}]})))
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
                            :bindings [{:keys ["t" "h"] :label "Previous" :rex :tab/previous}
                                       {:keys ["t" "H"] :label "Move left" :rex :tab/move-left :chrome "ctrl+shift+pageup"}]})
      "Alt+Space submaps bind Shift, so t h and t H are different keys")
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"KEYS from hjkl"
        (keyleader/validate! {:terminal {:keeps [["^fish$" "x"]]} :groups [["w" "W"]]
                              :bindings [{:keys ["w" "h"] :label "Left" :nav "left"}]})))
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"no context"
        (keyleader/validate! {:terminal {:keeps [["^nvim$" "hjkl"]]} :groups [["w" "W"]] :bindings [{:keys ["w" "h"] :label "x"}]}))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
