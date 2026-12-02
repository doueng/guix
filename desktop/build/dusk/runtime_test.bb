#!/usr/bin/env bb
(ns dusk-tests
  (:require [clojure.test :refer [deftest is testing run-tests use-fixtures]]
            [config :as config]
            [dusk.runtime :as runtime]
            [dusk.core :as core]
            [dusk.ui :as ui]))

(use-fixtures :each
  (fn [f]
    (let [before @config/launcher]
      (try (f) (finally (reset! config/launcher before))))))

(defn open-launcher! [items]
  ((get @core/request-handlers :dmenu) {:items items :prompt ""} identity))

(defn rows [tree]
  (vec (drop 1 (get-in tree [:children 1 :children]))))

(defn serialize [tree]
  (#'runtime/serialize tree "launcher" (volatile! {})))

(deftest keyboard-selection-is-visible
  (open-launcher! (mapv #(str "item-" %) (range 12)))
  (dotimes [_ 25]
    (let [rs (rows (config/launcher-panel))
          selected (:selected @config/launcher)
          highlighted (filter #(get-in % [:props :bg]) rs)]
      (is (= 8 (count rs)))
      (is (= 1 (count highlighted)))
      (is (= (str "item-" selected) (get-in (first highlighted) [:children 0 :children 0]))))
    (config/launcher-key {:key "down"}))
  (testing "Enter chooses the highlighted item beyond the first page"
    (let [answer (atom nil)]
      (swap! config/launcher assoc :selected 10 :respond #(reset! answer %))
      (config/launcher-key {:key "enter"})
      (is (= "item-10" @answer)))))

(deftest empty-and-short-lists
  (doseq [items [[] ["one"] ["one" "two"]]]
    (open-launcher! items)
    (config/launcher-key {:key "up"})
    (is (= (count items) (count (rows (config/launcher-panel)))))))

(deftest duplicate-display-text-has-distinct-stable-identities
  (open-launcher! ["same" "other" "same"])
  (let [before (rows (serialize (config/launcher-panel)))]
    (is (= 3 (count (distinct (map :path before)))))
    (is (= 3 (count (distinct (map #(get-in % [:props :on-click]) before)))))
    (config/search-launcher! "same")
    (let [after (rows (serialize (config/launcher-panel)))]
      (is (= (mapv :path [(first before) (last before)]) (mapv :path after))))))

(deftest equal-matches-keep-their-input-order
  (is (= ["chrome-incognito" "chrome"]
         (mapv :text (#'config/ranked-items ["ghostty" "chrome-incognito" "chrome"] "ch")))))

(deftest palette-entries-return-their-value-and-match-their-keys
  (open-launcher! [{:label "Rename symbol" :keys "SPC c r" :source "Neovim" :value "map:<leader>cr"}
                   {:label "Save file" :keys "SPC f s" :source "Neovim" :value "map:<leader>fs"}])
  (let [answer (atom nil)]
    (swap! config/launcher assoc :respond #(reset! answer %))
    (config/search-launcher! "spc f")
    (is (= ["Save file"] (map #(get-in % [:children 0 :children 0]) (rows (config/launcher-panel))))
        "a query that matches only the keys finds the entry")
    (config/launcher-key {:key "enter"})
    (is (= "map:<leader>fs" @answer) "Enter returns the entry's value, not its label")))

(deftest label-matches-rank-above-key-matches
  (is (= ["spc mode" "Save file"]
         (mapv :text (#'config/ranked-items [{:label "Save file" :keys "SPC f s" :value 1} {:label "spc mode" :value 2}] "spc")))))

(deftest a-typed-shortcut-ranks-its-entry-first
  (let [items [{:label "Bookmarks" :value 1}
               {:label "Choose buffer, tab or window" :keys "Cmd+Space b b" :shortcut "bb" :value 2}
               {:label "Find references" :keys "SPC c D" :shortcut "cD" :value 3}
               {:label "Find definition" :keys "SPC c d" :shortcut "cd" :value 4}]]
    (is (= 2 (:value (first (#'config/ranked-items items "bb")))) "bb beats the label match Bookmarks")
    (is (= 2 (:value (first (#'config/ranked-items items "b b")))) "spaces between the keys are ignored")
    (is (= 3 (:value (first (#'config/ranked-items items "cD")))) "case tells c D from c d")
    (is (= 4 (:value (first (#'config/ranked-items items "cd")))))))

(deftest compact-rows-preserve-labels-keys-source-and-values
  (let [answer (atom nil)]
    ((get @core/request-handlers :palette)
     {:prompt "M-x" :source "Emacs" :entries [["save-buffer" "C-s"] ["other-command"]]}
     #(reset! answer %))
    (let [row (first (rows (config/launcher-panel)))]
      (is (= "save-buffer" (get-in row [:children 0 :children 0])))
      (is (= "C-s" (get-in row [:children 1 :children 0])))
      (is (= "Emacs" (get-in row [:children 2 :children 0]))))
    (config/launcher-key {:key "enter"})
    (is (= "save-buffer" @answer))))

(deftest navigation-and-redraw-reuse-the-current-search
  (let [rank-var (ns-resolve 'config 'ranked-items)
        rank @rank-var
        calls (atom 0)]
    (with-redefs-fn {rank-var (fn [items query] (swap! calls inc) (rank items query))}
      (fn []
        (open-launcher! ["save-buffer" "save-other" "unrelated"])
        (config/search-launcher! "save")
        (dotimes [_ 3] (config/launcher-panel) (config/launcher-key {:key "down"}))
        (config/search-launcher! "save")
        (is (= 2 @calls) "only opening and a changed query compute results")
        (config/search-launcher! "other")
        (is (= 3 @calls))
        (is (= 0 (:selected @config/launcher)))
        (is (= "save-other" (get-in (first (rows (config/launcher-panel))) [:children 0 :children 0])))))))

(deftest window-hints-list-what-is-not-on-screen
  ;; Cmd+F (T273): targets with a rect get a hint over them, the rest a row
  ;; in the list; typing narrows both, a full label answers.
  (let [answer (atom ::none)
        listed (fn [tree] (vec (filter :key (map :props (get-in (second (:children tree)) [:children])))))
        targets [{:label "aa" :x 0 :y 0 :w 100 :h 100}
                 {:label "as" :app "Rex" :title "main › 2 pi"}
                 {:label "sa" :app "Tern" :title "~/notes.org"}
                 {:label "ss" :app "bbh" :title "Router"}]]
    ((get @core/request-handlers :window-hints) {:targets targets} #(reset! answer %))
    (let [tree (config/window-hints-panel)]
      (is (= ["as" "sa" "ss"] (map :key (listed tree))) "three rows in the list")
      (is (= ["aa"] (keep #(when (= :absolute (get-in % [:props :position])) (get-in % [:props :key])) (flatten (seq (:children tree)))))
          "one hint over its window")
      (is (map? (serialize tree)) "the tree serializes"))
    (config/window-hints-key {:key "s"})
    (is (= ["sa" "ss"] (map :key (listed (config/window-hints-panel)))) "s narrows the list")
    (config/window-hints-key {:key "s"})
    (is (= "ss" @answer) "ss picks bbh's Router")
    (is (nil? (config/window-hints-panel)) "and closes")))

(deftest sibling-keys-are-validated
  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"duplicate sibling key"
        (serialize (ui/column (ui/box {:key "same"}) (ui/box {:key "same"}))))))

(deftest key-types-and-path-delimiters-do-not-collide
  (let [tree (serialize (ui/column (ui/box {:key 1}) (ui/box {:key "1"})
                                  (ui/box {:key "a/b"}) (ui/box {:key "a%2Fb"})))
        paths (map :path (:children tree))]
    (is (= 4 (count (distinct paths))))
    (is (every? #(= 1 (count (filter #{\/} %))) paths))))

(let [{:keys [fail error]} (run-tests 'dusk-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
