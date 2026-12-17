(ns brygga.windows-test
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [brygga.place :as place]
            [brygga.keys]
            [brygga.model :as m]
            [brygga.slots :as slots]
            [brygga.windows :as w]
            [brygga.pair-live :as pair-live]))

(defn- shown [st] (into {} (for [[id s] (:slots st) :when (:block s)] [id (:block s)])))

(defn- ok-plan?
  [st want]
  (let [bs (vals (shown st))]
    (and (= (set want) (set bs)) (= (count bs) (count (distinct bs))))))

(deftest a-plan-opens-a-window-per-pane-in-order
  (let [[st acts] (slots/plan (slots/new-state) ["a" "b" "c"])]
    (is (= [[:open 1 "a"] [:open 2 "b"] [:open 3 "c"]] acts))
    (is (ok-plan? st ["a" "b" "c"]))))

(deftest a-project-switch-repoints-the-windows-it-has
  (let [[st] (slots/plan (slots/new-state) ["a" "b" "c" "d"])
        [st2 acts] (slots/plan st ["w" "x" "y" "z"])]
    (is (every? #(= :assign (first %)) acts) "no window opens or closes")
    (is (ok-plan? st2 ["w" "x" "y" "z"]))))

(deftest a-pane-that-stays-keeps-its-window
  (let [[st] (slots/plan (slots/new-state) ["a" "b"])
        [st2 acts] (slots/plan st ["b" "c"])]
    (is (= 2 (slots/slot-of st2 "b")))
    (is (= [[:assign 1 "c"]] acts))))

(deftest fewer-panes-close-the-windows-left-over
  (let [[st] (slots/plan (slots/new-state) ["a" "b" "c"])
        [st2 acts] (slots/plan st ["b"])]
    (is (= #{[:close 1] [:close 3]} (set acts)))
    (is (= {2 "b"} (shown st2)))))

(deftest a-window-left-by-an-earlier-hub-is-repointed-not-doubled
  (let [st (-> (slots/new-state) (slots/adopt 40) (slots/adopt 41))
        [st2 acts] (slots/plan st ["a" "b" "c"])]
    (is (= [[:assign 40 "a"] [:assign 41 "b"] [:open 42 "c"]] acts))
    (is (ok-plan? st2 ["a" "b" "c"]))))

(defn- interpret-slot-acts
  [before-slots acts]
  (reduce (fn [m [kind id block]]
            (when (map? m)
              (case kind
                :open (when-not (contains? m id) (assoc m id block))
                :assign (when (contains? m id) (assoc m id block))
                :close (when (contains? m id) (dissoc m id))
                nil)))
          (into {} (for [[id s] before-slots] [id (:block s)]))
          acts))

(deftest plans-keep-one-window-per-pane
  (let [block (gen/elements ["a" "b" "c" "d" "e" "f"])
        step (gen/one-of [(gen/fmap #(vector :want %) (gen/vector block 0 8))
                          (gen/fmap #(vector :closed %) (gen/choose 1 12))
                          (gen/fmap #(vector :adopt %) (gen/choose 1 12))])
        seen (atom #{})
        r (tc/quick-check 300
            (prop/for-all [steps (gen/vector step 1 25)]
              (loop [st (slots/new-state) want [] [[k x] & more] steps]
                (if-not k
                  true
                  (let [_ (swap! seen conj k)
                        _ (when (and (= k :want) (> (count x) (count (distinct x)))) (swap! seen conj :dup-want))
                        st (case k :closed (slots/gone st x) :adopt (slots/adopt st x) st)
                        want (if (= k :want) x want)
                        before-shown (shown st)
                        [st2 acts] (slots/plan st want)
                        _ (doseq [[ak] acts] (swap! seen conj ak))
                        applied (interpret-slot-acts (:slots st) acts)
                        ;; every block that stayed keeps its lowest existing slot id
                        kept-ok? (every? (fn [b]
                                           (let [prev-ids (sort (for [[id blk] before-shown :when (= blk b)] id))]
                                             (or (empty? prev-ids)
                                                 (= (first prev-ids) (slots/slot-of st2 b)))))
                                         (distinct want))]
                    (and (ok-plan? st2 want)
                         (= applied (shown st2))
                         kept-ok?
                         (recur st2 want more)))))))]
    (is (:pass? r) (pr-str (select-keys r [:seed :shrunk])))
    (is (= #{:want :closed :adopt :dup-want :open :assign :close} @seen))))

(def view
  {:session "s" :active "w2"
   :windows [{:id "w1" :tiles [{:block "a"} {:block "a2"}]}
             {:id "w2" :tiles [{:block "b"} {:block "b2"}]}
             {:id "w3" :tiles [{:block "c"}]}]})
(def wins {"a" "0xa" "a2" "0xa2" "b" "0xb" "b2" "0xb2" "c" "0xc"})

(deftest tabs-are-a-group-and-the-active-tabs-splits-tile-beside-it
  (let [pl (place/placement view wins "b2")]
    (is (= ["0xa" "0xb" "0xc"] (:group pl)) "each tab's first pane, in tab order")
    (is (= "0xb" (:active pl)))
    (is (= #{"0xb2"} (:tiled pl)))
    (is (= #{"0xa2"} (:hidden pl)) "another tab's split waits hidden")
    (is (= "0xb2" (:focus pl)))))

(deftest a-tern-pair-stacks-under-its-owner-and-closes-with-it
  (let [v (assoc view :labels {"b2" "tern-pair:11:b" "a2" "tern-pair:4:a"})
        pl (place/placement v wins "b")]
    (is (= {:window "0xb2" :rows 11} (:below pl)) "the active tab's pair, at its rows")
    (is (= #{"0xb2"} (:tiled pl)) "still tiled, so it shows with its tab")
    (is (= #{"0xa2"} (:hidden pl)) "another tab's pair hides with its tab")
    (is (= {"0xa" {:tiled ["0xa2"] :below {:window "0xa2" :rows 4}}
            "0xb" {:tiled ["0xb2"] :below {:window "0xb2" :rows 11}}
            "0xc" {:tiled []}}
           (:tab-layouts pl))
        "every tab carries its own splits and Tern pair for atomic segel switching")
    (is (nil? (:below (place/placement (assoc v :labels {"b2" "tern-pair:11:zz"}) wins "b"))) "only under its owner")
    (is (nil? (:below (place/placement view wins "b"))) "no label, no pair")
    (is (= (place/below-px 11) (long (Math/ceil (+ place/pane-pad-px (* 11 place/cell-px))))))
    (is (= #{"b" "b2"} (m/pair-blocks v "b") (m/pair-blocks v "b2")) "either closes both")
    (is (= #{"c"} (m/pair-blocks v "c")))))

(deftest a-placement-carries-the-tab-labels-and-the-closing-windows
  (let [wm {:kind :fake :log (atom []) :home 2}
        pl (place/arrange wm view wins "b" nil {:labels {"0xa" "1 x"} :hide ["0xgone"]})]
    (is (= {"0xa" "1 x"} (:labels pl)))
    (is (= ["0xgone"] (:closing pl)))
    (is (not (identical? pl (place/arrange wm view wins "b" pl {:labels {"0xa" "2 x"}})))
        "a new label is a new placement")))

(deftest a-fake-window-manager-records-the-actions
  (let [wm {:kind :fake :log (atom []) :home 2}
        placed (place/arrange wm view wins "b" nil)]
    (is (= placed (place/placement view wins "b")))
    (is (seq @(:log wm)))
    (reset! (:log wm) [])
    (place/arrange wm view wins "b" placed)
    (is (empty? @(:log wm)) "the same plan again sends nothing")))

(defn- moves [log] (filter #(= :move (first %)) log))
(defn- focuses [log] (filter #(= :focus (first %)) log))

(deftest a-restart-puts-new-windows-on-the-remembered-workspace
  (let [wm {:kind :fake :log (atom []) :workspaces (atom (zipmap (vals wins) (repeat "1"))) :focused "0xchrome"}
        placed (place/arrange wm view wins "b" nil {:remembered "2"})]
    (is (= #{"0xa" "0xb" "0xc" "0xb2"} (set (map second (moves @(:log wm)))))
        "each shown window goes to workspace 2")
    (is (every? #(= "2" (nth % 2)) (moves @(:log wm))) "all moved to workspace 2")
    (is (empty? (focuses @(:log wm))) "Chrome keeps the focus")
    (is (= "1" (:home (meta placed))) "home reads the windows' workspace as they were when asked")))

(deftest a-window-new-to-a-placed-session-joins-it-where-it-is
  (let [p1 (place/placement view (dissoc wins "b2") "b")
        wm {:kind :fake :log (atom []) :workspaces (atom (assoc (zipmap (vals wins) (repeat "3")) "0xb2" "1"))}]
    (place/arrange wm view wins "b2" p1 {:remembered "2"})
    (is (= [[:move "0xb2" "3"]] (moves @(:log wm)))
        "the session's own workspace wins over the remembered one")
    (is (seq (focuses @(:log wm))) "Rex had the focus (no :focused), so the split takes it")))

(deftest focus-moves-only-while-rex-has-it-or-when-asked
  (let [p1 (place/placement view wins "b")
        away {:kind :fake :log (atom []) :home 2 :focused "0xchrome"}
        here {:kind :fake :log (atom []) :home 2 :focused "0xb"}]
    (place/arrange away (assoc view :active "w1") wins "a" p1)
    (is (empty? (focuses @(:log away))) "a tab change elsewhere does not pull the person over")
    (place/arrange here (assoc view :active "w1") wins "a" p1)
    (is (seq (focuses @(:log here))))
    (reset! (:log away) [])
    (place/arrange away view wins "b" p1 {:raise? true})
    (is (= [[:focus "0xb"]] (focuses @(:log away))) "BRYGGA_FOCUS: one focus, even from elsewhere")))

(deftest no-focus-on-rexs-workspace-counts-as-rexs
  (is (place/focused-ours? {:kind :fake :focused nil :shown "2" :workspaces (atom {"0xa" "2"})} ["0xa"]))
  (is (not (place/focused-ours? {:kind :fake :focused nil :shown "3" :workspaces (atom {"0xa" "2"})} ["0xa"]))
      "on another workspace with nothing focused, a focus would pull the person over")
  (is (not (place/focused-ours? {:kind :fake :focused "0xchrome" :shown "2" :workspaces (atom {"0xa" "2"})} ["0xa"]))))

(deftest the-workspace-is-remembered-per-hub
  (let [dir (str (fs/create-temp-dir))]
    (with-redefs [place/memory-file (constantly (str dir "/brygga/placement.edn"))]
      (is (nil? (place/remembered "brygga")))
      (place/remember! "brygga" {:workspace "2"})
      (place/remember! "other" {:workspace "5"})
      (is (= {:workspace "2"} (place/remembered "brygga")))
      (is (= {:workspace "5"} (place/remembered "other"))))
    (fs/delete-tree dir)))

(deftest segel-arrange-reconciles-and-retries-on-ipc-error
  (let [sent (atom [])
        v-wins {"a" "0x1" "b" "0x2" "b2" "0x3" "c" "0x4"}]
    (with-redefs [place/workspaces (constantly {"0x1" "2" "0x2" "2" "0x3" "2" "0x4" "2"})
                  place/focused-window (constantly "0x2")
                  place/shown-workspace (constantly "2")
                  place/segel-ctl (fn [expr] (swap! sent conj expr) "{:ok true :home \"2\"}")]
      (let [pl (place/arrange {:kind :segel} view v-wins "b" nil {:remembered "2"})]
        (is (= (place/placement view v-wins "b") pl))
        (is (= "2" (:home (meta pl))))
        (is (false? (:retry (meta pl))))
        (is (= 1 (count @sent)))
        (is (str/includes? (first @sent) "segel.main/reconcile-rex-auto!"))))
    (let [legacy-sent (atom [])]
      (with-redefs [place/workspaces (constantly {"0x1" "2" "0x2" "2" "0x3" "2" "0x4" "2"})
                    place/focused-window (constantly "0x2")
                    place/shown-workspace (constantly "2")
                    place/segel-ctl (fn [expr]
                                      (swap! legacy-sent conj expr)
                                      (if (str/includes? expr "reconcile-rex-auto!")
                                        "{:error \"Unable to resolve symbol: reconcile-rex-auto!\"}"
                                        ":ok"))]
        (let [pl (place/arrange {:kind :segel} view v-wins "b" nil {:remembered "2"})]
          (is (= "2" (:home (meta pl))))
          (is (false? (:retry (meta pl))))
          (is (= 2 (count @legacy-sent)))
          (is (str/includes? (second @legacy-sent) "segel.main/reconcile-rex!")))))
    (with-redefs [place/workspaces (constantly {"0x1" "2"})
                  place/focused-window (constantly "0x2")
                  place/shown-workspace (constantly "2")
                  place/segel-ctl (fn [_] (throw (ex-info "socket gone" {})))]
      (let [pl (place/arrange {:kind :segel} view v-wins "b" nil {:remembered "2"})]
        (is (true? (:retry (meta pl))) "failed IPC asks the hub to retry")))))

(deftest frames-round-trip
  (let [b (w/frame-bytes \d (.getBytes "héllo" "UTF-8"))
        in (java.io.DataInputStream. (java.io.ByteArrayInputStream. b))
        [t payload] (w/read-frame in)]
    (is (= \d t))
    (is (= "héllo" (String. ^bytes payload "UTF-8")))
    (is (nil? (w/read-frame in)) "the end reads as nil"))
  (let [neg (byte-array [(byte (int \d)) (byte -1) (byte -1) (byte -1) (byte -1)])
        in (java.io.DataInputStream. (java.io.ByteArrayInputStream. neg))]
    (is (nil? (w/read-frame in)) "negative frame length returns nil safely")))

(deftest a-title-has-no-control-characters
  (is (= "\u001b]2;1 a b\u0007" (String. (w/title-bytes "1 a\u001bb") "UTF-8"))))

(deftest the-windows-mode-streams-every-pane
  (let [mm (-> (m/new-model [{:label "t" :address nil}])
               (assoc-in [:servers 0 :view] (m/view-of {:session_id "s" :active_window_id "w2"
                                                         :windows [{:window_id "w1" :layers [{:kind "tiled" :layout {:split {:before {:block_id "a"} :after {:block_id "a2"}}}}]}
                                                                   {:window_id "w2" :layers [{:kind "tiled" :layout {:block_id "b"}}]}]})))]
    (is (= ["a" "a2" "b"] (vec (m/streamed mm (m/view mm)))))
    (let [[m2 outs] (m/refresh-streams mm)]
      (is (= #{"a" "a2" "b"} (set (keys (:streams m2)))))
      (is (= 3 (count (filter #(= "data.connect" (nth % 2)) outs)))))))

(deftest a-window-is-named-after-its-tab
  (let [mm (-> (m/new-model [{:label "t" :address nil}] {:all-panes true})
               (assoc-in [:servers 0 :view] (m/view-of {:session_id "s" :active_window_id "w1" :label "main"
                                                         :windows [{:window_id "w1" :label "shell" :layers [{:kind "tiled" :layout {:block_id "a"}}]}
                                                                   {:window_id "w2" :label "pi" :layers [{:kind "tiled" :layout {:split {:before {:block_id "b"} :after {:block_id "c"}}}}]}]}))
               (assoc :agents [{:block "b" :state "blocked"}]))]
    (is (str/starts-with? (w/window-title mm "a") "1 "))
    (is (str/starts-with? (w/window-title mm "b") "! 2 ") "a blocked agent shows first")
    (is (= "pane" (w/window-title mm "c")) "a split before Rex tells its program")))

(deftest a-closed-window-closes-its-tab
  (let [vj {:session_id "s" :active_window_id "w2" :label "main" :revision 1
            :windows [{:window_id "w1" :layers [{:kind "tiled" :layout {:block_id "a"}}]}
                      {:window_id "w2" :layers [{:kind "tiled" :layout {:split {:before {:block_id "b"} :after {:block_id "b2"}}}}]}]}
        mm (-> (m/new-model [{:label "t" :address nil}] {:all-panes true})
               (assoc-in [:servers 0 :view] (m/view-of vj))
               (assoc :engine-up true :streams {"a" :open "b2" :open}))]
    (testing "nothing to lose: the tab closes, focus to its neighbour, and no window opens again"
      (let [[m2 outs] (m/window-closed mm "b")
            calls (keep #(when (= :rex (first %)) [(nth % 2) (nth % 3)]) outs)]
        (is (= [["session.focus_window" {:session_id "s" :window_id "w1"}]
                ["session.close_window" {:session_id "s" :window_id "w2"}]] calls))
        (is (= {"b" :closed "b2" :closed} (:blocks m2)))
        (is (not-any? #(= "data.connect" (nth % 2 nil)) outs))
        (is (= #{"a"} (set (keys (:streams m2)))) "the tab's other window goes too")))
    (testing "an editor in the tab: Tabs: close asks, and the window opens again meanwhile"
      (let [ed (assoc-in mm [:servers 0 :procs "b2" :fg :name] "nvim")
            [m2 outs] (m/window-closed ed "b")
            inv (some #(when (= :engine (first %)) (second %)) outs)]
        (is (= "tab/close" (:command inv)))
        (is (= "w2" (get-in inv [:ctx :window-id])))
        (is (= ["nvim"] (get-in inv [:ctx :window-live])))
        (is (empty? (:blocks m2)))
        (is (some #(and (= "data.connect" (nth % 2 nil)) (= "b" (get-in % [3 :block_id]))) outs))))))

(deftest tiny-fingers-become-a-pick-list-and-a-pick-copies
  (let [mm (m/open-hints (m/new-model [{:label "local" :address nil}] {:all-panes true}) "b1"
                         ["see https://example.com/t225 now" "and /tmp/x.txt"] 40)
        o (m/overlay mm)
        i (some #(when (= "https://example.com/t225" (:label %)) (:value %)) (:entries o))]
    (is (some? i) (pr-str (:entries o)))
    (is (every? :shortcut (:entries o)) "each row keeps its hint, typed to rank it first")
    (let [[m2 outs] (m/overlay-answer mm (:token o) i)]
      (is (nil? (:hints m2)))
      (is (some #{[:clipboard "https://example.com/t225"]} outs))
      (is (nil? (m/overlay m2))))
    (testing "a stale answer changes nothing"
      (is (= [mm []] (m/overlay-answer mm [:hints "other" []] i))))
    (testing "cancelling closes it"
      (is (nil? (:hints (first (m/overlay-answer mm (:token o) nil))))))))

(deftest a-prompt-for-text-is-free-and-its-answer-is-the-argument
  (let [mm (assoc (m/new-model [{:label "local" :address nil}] {:all-panes true})
                  :minibuffer {:mode {:kind :prompt :command "tab/rename" :index 0 :partial {}
                                      :specs [{:name "label" :required true :complete nil :doc "" :choices [] :kind "string"}]}
                               :input "" :selected 0})
        o (m/overlay mm)]
    (is (:free o))
    (is (= [] (:entries o)))
    (is (str/includes? (:prompt o) "tab/rename label"))
    (let [[m2 _] (m/overlay-answer mm (:token o) "t225-name")]
      (is (nil? (:minibuffer m2))))))

(deftest a-choice-prompt-lists-its-choices-and-takes-the-index
  (let [mm (assoc (m/new-model [{:label "local" :address nil}] {:all-panes true})
                  :minibuffer {:mode {:kind :prompt :command "x/y" :index 0 :partial {}
                                      :specs [{:name "side" :required true :complete nil :doc "" :choices ["left" "right"] :kind "string"}
                                              {:name "n" :required true :complete nil :doc "" :choices [] :kind "integer"}]}
                               :input "" :selected 0})
        o (m/overlay mm)
        [m2 _] (m/overlay-answer mm (:token o) "1")]
    (is (= ["left" "right"] (map :label (:entries o))))
    (is (not (:free o)))
    (is (= {:side "right"} (get-in m2 [:minibuffer :mode :partial])) "the second entry, then the next argument")
    (is (:free (m/overlay m2)))))

(deftest only-the-slots-own-relay-sizes-its-pane
  (let [old (Object.) new (Object.)
        app {:relays {"7" new} :sizes {"7" [97 31]}}]
    (is (w/new-size? app "7" [120 40] new))
    (is (not (w/new-size? app "7" [97 31] new)) "the same size is no news")
    (is (not (w/new-size? app "7" [33 15] old)) "the old window's size is not the pane's")
    (is (not (w/new-size? app "8" [33 15] new)) "nor is one for another slot")))

(deftest screen-lines-are-the-last-rows
  (is (= ["c" "d"] (w/screen-lines "a\nb\nc\nd\n" 2)))
  (is (= ["a"] (w/screen-lines "a" 5))))

(deftest utf8-cut-keeps-whole-characters
  (let [bs (.getBytes "aé€" "UTF-8")]
    (is (= 1 (w/utf8-cut bs 2)) "2-byte character cut in half waits")
    (is (= 3 (w/utf8-cut bs 3)))
    (is (= 3 (w/utf8-cut bs 5)) "3-byte character cut short waits")
    (is (= 6 (w/utf8-cut bs 6)))))

(deftest a-pane-windows-chord-is-the-key-the-model-matches
  (doseq [n (range 1 10) :let [ch (str "ctrl+" n)]]
    (is (= {:key (str n) :ctrl true} (w/chord-key ch)))
    (is (= ch (brygga.keys/chord (w/chord-key ch))) "named back as the keymap names it"))
  (is (= {:key "x" :ctrl true :alt true} (w/chord-key "ctrl+alt+x")))
  (is (= {:key "=" :shift true} (w/chord-key "+")))
  (is (= {:key "=" :ctrl true :shift true} (w/chord-key "ctrl++")))
  (is (= {:key "a" :ctrl true :shift true} (w/chord-key "ctrl+A")))
  (is (= "ctrl++" (brygga.keys/chord (w/chord-key "ctrl++"))))
  (is (nil? (w/chord-key "hyper+1")))
  (is (nil? (w/chord-key ""))))

(deftest pair-live-stacking
  (testing "verify:pair-live finds a Tern pair's windows and tells stacked from side by side (T415 W592)"
    (let [wf {:wins {"b:own" "0x4" "b:pair" "0xb" "b:other" "0x3"}}
          labels {"b:own" "shell" "b:pair" "tern-pair:11:b:own" "b:other" "shell"}
          owner {:address "0x4" :at [9 9] :size [1580 800]}
          below {:address "0xb" :at [9 814] :size [1580 176]}
          beside {:address "0xb" :at [881 9] :size [710 982]}]
      (is (= [{:owner owner :pair below}] (pair-live/pairs wf labels [owner below {:address "0x3" :at [0 0] :size [0 0]}])))
      (is (pair-live/stacked? owner below))
      (is (not (pair-live/stacked? (assoc owner :size [867 962]) beside)) "the side-by-side layout the old segel made")
      (is (empty? (pair-live/pairs wf labels [(assoc owner :size [0 0]) below])) "a pair in a hidden tab is not checked"))))

(deftest the-hub-places-labels-on-the-grid-brygga-panes-reports
  (is (= [12 26 17 13] (w/drawn-grid [12 26 17 13])) "cell and padding in pixels")
  (is (= [12 26 0 0] (w/drawn-grid [12 26 0 0])) "no padding is a padding")
  (is (= [12 26] (w/drawn-grid [12 26])) "an older build's cell, padding from the config")
  (is (nil? (w/drawn-grid [0 0])) "no cell yet")
  (is (nil? (w/drawn-grid nil))))

(deftest the-padding-fallback-reads-the-files-the-config-includes
  (let [d (str (fs/create-temp-dir {:prefix "brygga-ghostty-"}))]
    (try
      (spit (str d "/tokens.conf") "window-padding-x = 10\nwindow-padding-y = 8\n")
      (spit (str d "/config") "window-padding-x = 3\nconfig-file = ?tokens.conf\nconfig-file = ?missing.conf\nconfig-file = config\n")
      (is (= ["window-padding-x = 3" "window-padding-x = 10" "window-padding-y = 8"]
             (#'w/config-lines (str d "/config") #{}))
          "in place, an optional missing file skipped, a loop read once")
      (finally (fs/delete-tree d)))))
