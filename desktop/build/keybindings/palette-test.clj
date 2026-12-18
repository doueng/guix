(ns palette-test
  (:require [clojure.test :refer [deftest is testing run-tests]]))
(load-file "desktop/bin/palette")
(require '[picker] '[mux])

(alter-var-root #'keyleader/config-path (constantly (constantly "desktop/configs/keybindings/leader.edn")))
(alter-var-root #'keyguide/config-path (constantly (constantly "desktop/configs/keybindings/bindings.edn")))
(def grammar (keyleader/load-grammar))

(deftest the-focused-program-is-one-the-palette-knows
  (let [id (fn [ps] (select-keys (palette/program-of ps) [:id :pid]))]
    (is (= {:id :jjui :pid 4} (id [{:name "bash" :pid 1} {:name "jjui" :pid 4}])))
    (is (nil? (palette/program-of [{:name "pi" :pid 9}])))))

(defn entries [ctx & [history]]
  (with-redefs [picker/history (constantly (or history []))]
    (palette/launcher-entries grammar ctx)))

(deftest the-focused-programs-commands-come-before-the-global-ones
  (let [sources (fn [ctx] (distinct (map :source (entries ctx))))]
    (is (= ["Kaj" "Desktop" "Guide" "Chrome"] (sources {:kind :kaj :program nil})))
    (is (= ["jjui" "Kaj" "Desktop" "Guide" "Chrome"] (sources {:kind :kaj :program {:id :jjui}})))
    (is (= ["Chrome" "Desktop" "Guide"] (sources {:kind :chrome})))
    (is (= "IntelliJ" (first (sources {:kind :idea}))))
    (is (= ["Desktop" "Guide" "Chrome"] (sources {:kind :desktop}))))
  (testing "a recent global choice stays below the local rows"
    (let [es (entries {:kind :chrome} ["desktop:leader:b b"])]
      (is (= "Chrome" (:source (first es))))
      (is (= "desktop:leader:b b" (:value (first (filter #(= "Desktop" (:source %)) es))))))))

(deftest each-row-shows-its-keys
  (let [chrome (entries {:kind :chrome})
        kaj (entries {:kind :kaj})]
    (is (some #(= {:label "New tab" :keys "Alt+Space t n" :value "chord:ctrl+shift+y"} (select-keys % [:label :keys :value])) chrome))
    (is (some #(= {:label "Vimium find in page" :keys "/"} (select-keys % [:label :keys])) chrome) "Vimium keys too")
    (is (some #(= {:label "New tab" :keys "Alt+Space t n" :value "kaj:tab.new"} (select-keys % [:label :keys :value])) kaj))
    (is (some #(= {:label "Move tab left" :keys "Alt+Space t H" :value "kaj:tab.move_left"} (select-keys % [:label :keys :value])) kaj))
    (is (some #(= {:label "Edit scrollback" :keys "Alt+Space e" :value "kaj:pane.edit_scrollback"} (select-keys % [:label :keys :value])) kaj))
    (is (some #(= {:label "Redraw and relayout panes" :keys "Alt+Space w r" :value "kaj:redraw"} (select-keys % [:label :keys :value])) kaj)
        "the palette runs kaj ctl redraw")
    (is (some #(= {:label "Copy visible text by hint" :keys "Alt+Space s l" :value "bin:kaj-hints"} (select-keys % [:label :keys :value])) kaj)
        "hints open segel's overlay through kaj-hints, as Cmd+Y does")
    (is (some #(= {:label "Choose buffer, tab or window" :keys "Cmd+Space b b" :shortcut "bb"}
                  (select-keys % [:label :keys :shortcut]))
              kaj)
        "old Cmd+Space sequences show their keys and are typed as shortcuts")))

(defn run-with [value ctx]
  (let [calls (atom [])]
    (with-redefs [keyleader/run! (fn [argv & _] (swap! calls conj (vec argv)) "")
                  keylog/log! (fn [& _] nil)
                  palette/type-keys! (fn [k] (swap! calls conj k))]
      (palette/run-entry! grammar ctx value))
    @calls))

(deftest choices-run-where-they-came-from
  (is (= [["kaj" "ctl" "input" "1" (mux/b64 "git status")]] (run-with "text:git status" {:kind :kaj :pane 1}))
      "shell text, or a jjui key, is typed into the Kaj pane, never run")
  (is (= [["kaj" "ctl" "tab.new"]] (run-with "kaj:tab.new" {:kind :kaj :pane 1})))
  (is (= [["kaj" "ctl" "tab.select" "3"]] (run-with "kaj:tab.select 3" {:kind :kaj :pane 1})))
  (is (= [["kaj" "ctl" "redraw"]] (run-with "kaj:redraw" {:kind :kaj :pane 1})))
  (is (= [[(str (babashka.fs/path (babashka.fs/parent (babashka.fs/real-path "desktop/bin/palette")) "kaj-hints"))]] (run-with "bin:kaj-hints" {:kind :kaj :pane 1})))
  (is (= [{:chord "ctrl+shift+y"}] (run-with "chord:ctrl+shift+y" {:kind :chrome})))
  (is (= [{:chord "esc"} {:type ":action ReformatCode"} {:chord "enter"}] (run-with "idea:ReformatCode" {})))
  (is (= [{:label "Print" :keys "Ctrl+P" :chord "ctrl+p"}]
         (run-with (str "chrome:" (first (keep-indexed #(when (= "Print" (:label %2)) %1) (palette/config :chrome)))) {}))))

(deftest chrome-commands-run-by-their-kind-and-pages-are-global
  (let [row (fn [label] (some #(when (= label (:label %)) %) (entries {:kind :chrome})))
        ext (fn [& args] (into [palette/ext-reload] args))]
    (testing "a chrome:// page opens through the ext-reload helper"
      (is (= [(ext "open" "chrome://password-manager/passwords")] (run-with (:value (row "Passwords (password manager)")) {:kind :chrome})))
      (is (= [(ext "open" "chrome://extensions")] (run-with (:value (row "Extensions")) {:kind :desktop}))))
    (testing "a chrome.* action goes to the helper too"
      (is (= [(ext "do" "pin")] (run-with (:value (row "Pin or unpin tab")) {:kind :chrome})))
      (is (= [(ext "do" "detach")] (run-with (:value (row "Move tab to a new window")) {:kind :chrome}))))
    (testing "Chrome and vimium-cljs shortcuts are sent to Chrome"
      (is (= [{:chord "shift+esc"}] (map #(select-keys % [:chord]) (run-with (:value (row "Task manager")) {:kind :chrome}))))
      (is (= [{:chord "ctrl+shift+e"}] (map #(select-keys % [:chord]) (run-with (:value (row "Vertical tabs: the tab list in the side panel")) {:kind :chrome})))))
    (testing "every chord is one roder can press"
      (doseq [e (palette/config :chrome) :when (:chord e)
              c (if (string? (:chord e)) [(:chord e)] (filter string? (:chord e)))]
        (is (seq (keyleader/chord-events c)) c)))
    (testing "a row of steps sends its chords and text in order"
      (is (= [{:chord "alt+f"} {:chord "r"}] (run-with (:value (row "Translate page")) {:kind :chrome})))))
  (testing "pages and tab actions are listed outside Chrome; keys that need Chrome focused are not"
    (let [labels (set (map :label (filter #(= "Chrome" (:source %)) (entries {:kind :desktop}))))]
      (is (labels "Passwords (password manager)"))
      (is (labels "Mute or unmute tab"))
      (is (not (labels "Task manager")))
      (is (not (labels "Link hints: follow a link")))))
  (testing "with Chrome focused each Chrome row is listed once"
    (let [chrome (filter #(= "Chrome" (:source %)) (entries {:kind :chrome}))]
      (is (= (count chrome) (count (distinct (map :value chrome))))))))

(deftest the-launcher-lists-and-runs-chrome-incognito
  (testing "a global row everywhere, with its Cmd+Space keys"
    (doseq [ctx [{:kind :desktop} {:kind :kaj} {:kind :chrome}]]
      (is (some #(= {:label "Open Chrome incognito" :keys "Cmd+Space o n" :shortcut "on" :value "desktop:leader:o n"}
                    (select-keys % [:label :keys :shortcut :value]))
                (entries ctx))
          (str (:kind ctx)))))
  (testing "choosing it starts an incognito Chrome window"
    (let [spawned (atom [])]
      (with-redefs [keyleader/spawn! (fn [argv] (swap! spawned conj argv))
                    keylog/log! (fn [& _] nil)]
        (palette/run-entry! grammar {:kind :desktop} "desktop:leader:o n"))
      (is (= [["~/.local/bin/chrome-unified" "--incognito"]] @spawned))))
  (testing "in Chrome it is also Alt+Space o n, which sends Chrome's own Ctrl+Shift+N"
    (let [row (some #(when (= "Alt+Space o n" (:keys %)) %) (entries {:kind :chrome}))]
      (is (= {:label "Open Chrome incognito" :value "chord:ctrl+shift+n"} (select-keys row [:label :value])))
      (is (= [{:chord "ctrl+shift+n"}] (run-with (:value row) {:kind :chrome}))))))

(deftest power-asks-before-it-acts
  (let [ran (atom [])
        entry (some #(when (= "Power off" (get-in % [:palette :label])) %) (keyleader/guide-entries))]
    (is entry)
    (with-redefs [keyguide/run-entry! (fn [e] (swap! ran conj (:label e)))
                  keylog/log! (fn [& _] nil)]
      (with-redefs [picker/pick! (fn [_ _] "no")]
        (keyleader/run-desktop-entry! grammar (get-in entry [:palette :value])))
      (is (= [] @ran) "Cancel runs nothing")
      (with-redefs [picker/pick! (fn [_ _] "yes")]
        (keyleader/run-desktop-entry! grammar (get-in entry [:palette :value])))
      (is (= ["Power off"] @ran)))))

(deftest chords-release-in-reverse
  (is (= ["29:1" "42:1" "20:1" "20:0" "42:0" "29:0"] (keyleader/chord-events "ctrl+shift+t")))
  (is (= ["29:1" "109:1" "109:0" "29:0"] (keyleader/chord-events "ctrl+pagedown"))))

(deftest closing-the-list-logs-a-cancel
  (let [shown (atom nil) rows (atom [])]
    (with-redefs [keyleader/load-grammar (constantly grammar)
                  keylog/log! (fn [& row] (swap! rows conj (vec row)))
                  palette/context (constantly {:kind :kaj :pane 1 :program {:id :jjui :pid 42}})
                  picker/pick! (fn [prompt entries] (reset! shown [prompt (count entries)]) nil)]
      (palette/open!))
    (is (= "Jjui" (first @shown)))
    (is (pos? (second @shown)))
    (is (= [["cancel" "palette" "Cmd+Space" "Closed the launcher"]] @rows)
        "closing the list logs a cancel")))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
