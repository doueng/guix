(ns rexg.windows-test
  "The windows mode's pure parts: which window shows which pane (rexg.slots),
  where Hyprland puts them (rexg.hypr), the relay's frames and the model's
  :all-panes streams."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [rexg.hypr :as hypr]
            [rexg.keys]
            [rexg.model :as m]
            [rexg.slots :as slots]
            [rexg.windows :as w]))

;; ---- slots ----

(defn- shown [st] (into {} (for [[id s] (:slots st) :when (:block s)] [id (:block s)])))

(defn- ok-plan?
  "After a plan every wanted pane has one slot, no slot two panes, and no
  slot a pane not wanted."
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

(deftest plans-keep-one-window-per-pane
  (let [block (gen/elements ["a" "b" "c" "d" "e" "f"])
        step (gen/one-of [(gen/fmap #(vector :want %) (gen/vector-distinct block {:max-elements 6}))
                          (gen/fmap #(vector :closed %) (gen/choose 1 12))
                          (gen/fmap #(vector :adopt %) (gen/choose 1 12))])
        r (tc/quick-check 300
            (prop/for-all [steps (gen/vector step 1 25)]
              (loop [st (slots/new-state) want [] [[k x] & more] steps]
                (if-not k
                  true
                  (let [st (case k :closed (slots/gone st x) :adopt (slots/adopt st x) st)
                        want (if (= k :want) x want)
                        [st2] (slots/plan st want)]
                    (and (ok-plan? st2 want) (recur st2 want more)))))))]
    (is (:pass? r) (pr-str (:shrunk r)))))

;; ---- Hyprland ----

(def view
  {:session "s" :active "w2"
   :windows [{:id "w1" :tiles [{:block "a"} {:block "a2"}]}
             {:id "w2" :tiles [{:block "b"} {:block "b2"}]}
             {:id "w3" :tiles [{:block "c"}]}]})
(def wins {"a" "0xa" "a2" "0xa2" "b" "0xb" "b2" "0xb2" "c" "0xc"})

(deftest tabs-are-a-group-and-the-active-tabs-splits-tile-beside-it
  (let [pl (hypr/placement view wins "b2")]
    (is (= ["0xa" "0xb" "0xc"] (:group pl)) "each tab's first pane, in tab order")
    (is (= "0xb" (:active pl)))
    (is (= #{"0xb2"} (:tiled pl)))
    (is (= #{"0xa2"} (:hidden pl)) "another tab's split waits hidden")
    (is (= "0xb2" (:focus pl)))))

(deftest switching-tabs-swaps-the-splits-and-focuses
  (let [p1 (hypr/placement view wins "b")
        p2 (hypr/placement (assoc view :active "w1") wins "a")
        ss (hypr/steps p1 p2 3)]
    (is (some #{["window.move" {:workspace hypr/hidden :follow false :window "address:0xb2"}]} ss))
    (is (some #{["window.move" {:workspace "3" :follow false :window "address:0xa2"}]} ss))
    (is (= ["focus" {:window "address:0xa"}] (last ss)))
    (is (= 1 (count (filter #(= "focus" (first %)) ss))) "the shown tab is the focused pane: one focus")))

(deftest the-first-placement-builds-the-group
  (let [ss (hypr/steps nil (hypr/placement view wins "b") 1)
        joins (filter #(= :join (first %)) ss)]
    (is (= [[:join "0xa" nil] [:join "0xb" "0xa"] [:join "0xc" "0xa"]] joins)
        "the first tab's window founds the group; join! puts the rest in it")))

(deftest nothing-changes-nothing-is-sent
  (let [pl (hypr/placement view wins "b")]
    (is (empty? (hypr/steps pl pl 1)))))

(deftest dispatchers-are-lua-hyprctl-takes
  (is (= "hl.dsp.window.move({ follow = false, window = \"address:0x1\", workspace = \"special:rexg\" })"
         (hypr/lua ["window.move" {:workspace "special:rexg" :follow false :window "address:0x1"}])))
  (is (= "hl.dsp.group.toggle({ window = \"address:0x1\" })" (hypr/lua ["group.toggle" {:window "address:0x1"}]))))

(deftest a-fake-window-manager-records-the-steps
  (let [wm {:kind :fake :log (atom []) :home 2}
        placed (hypr/arrange wm view wins "b" nil)]
    (is (= placed (hypr/placement view wins "b")))
    (is (seq @(:log wm)))
    (reset! (:log wm) [])
    (hypr/arrange wm view wins "b" placed)
    (is (empty? @(:log wm)) "the same plan again sends nothing")))

;; ---- where the windows come back (W377) ----

(defn- moves [log] (filter #(and (= "window.move" (first %)) (not= hypr/hidden (get-in % [1 :workspace]))) log))
(defn- focuses [log] (filter #(= "focus" (first %)) log))

(deftest a-restart-puts-new-windows-on-the-remembered-workspace
  ;; The hub starts again: every window is new and mapped on workspace 1,
  ;; where the person is; Rex was on 2.
  (let [wm {:kind :fake :log (atom []) :workspaces (atom (zipmap (vals wins) (repeat "1"))) :focused "0xchrome"}
        placed (hypr/arrange wm view wins "b" nil {:remembered "2"})]
    (is (= #{"0xa" "0xb" "0xc" "0xb2"} (set (map #(subs (get-in % [1 :window]) 8) (moves @(:log wm)))))
        "each shown window goes to workspace 2")
    (is (every? #(= {:workspace "2" :follow false} (dissoc (second %) :window)) (moves @(:log wm))) "without following")
    (is (empty? (focuses @(:log wm))) "Chrome keeps the focus")
    (is (= "1" (:home (meta placed))) "home reads the windows' workspace as they were when asked")))

(deftest a-window-new-to-a-placed-session-joins-it-where-it-is
  ;; A split while the session sits on 3: the new window mapped on 1 goes to 3.
  (let [p1 (hypr/placement view (dissoc wins "b2") "b")
        wm {:kind :fake :log (atom []) :workspaces (atom (assoc (zipmap (vals wins) (repeat "3")) "0xb2" "1"))}]
    (hypr/arrange wm view wins "b2" p1 {:remembered "2"})
    (is (= [["window.move" {:workspace "3" :follow false :window "address:0xb2"}]] (moves @(:log wm)))
        "the session's own workspace wins over the remembered one")
    (is (seq (focuses @(:log wm))) "Rex had the focus (no :focused), so the split takes it")))

(deftest focus-moves-only-while-rex-has-it-or-when-asked
  (let [p1 (hypr/placement view wins "b")
        away {:kind :fake :log (atom []) :home 2 :focused "0xchrome"}
        here {:kind :fake :log (atom []) :home 2 :focused "0xb"}]
    (hypr/arrange away (assoc view :active "w1") wins "a" p1)
    (is (empty? (focuses @(:log away))) "a tab change elsewhere does not pull the person over")
    (hypr/arrange here (assoc view :active "w1") wins "a" p1)
    (is (seq (focuses @(:log here))))
    (reset! (:log away) [])
    (hypr/arrange away view wins "b" p1 {:raise? true})
    (is (= [["focus" {:window "address:0xb"}]] (focuses @(:log away))) "GHOSTTY_REX_FOCUS: one focus, even from elsewhere")))

(deftest group-joins-wait-hidden-for-rex-to-have-the-focus-in-hyprland
  ;; A join focuses the window: while Chrome has the focus the joins wait,
  ;; and the windows that would join wait hidden, not tiled beside the group
  ;; where the person would see them jump into it on coming back (T277).
  (let [log (atom [])
        wm {:kind :hyprland}
        joins #(filter (fn [s] (= :join (first s))) @log)
        hide (fn [w] ["window.move" {:workspace hypr/hidden :follow false :window (str "address:" w)}])]
    (with-redefs [hypr/workspaces (constantly (zipmap (vals wins) (repeat "2")))
                  hypr/focused-window (constantly "0xchrome")
                  hypr/run-steps! (fn [_ ss] (swap! log into ss) #{})]
      (let [pl (hypr/arrange wm view wins "b" nil)]
        (is (= [[:join "0xa" nil]] (joins)) "only the group's founding, which takes no focus")
        (is (= ["0xa"] (:group pl)))
        (is (every? (set @log) (map hide ["0xb" "0xc"])) "the rest wait hidden")
        (is (empty? (filter #(= "focus" (first %)) @log)))
        (reset! log [])
        (is (= pl (hypr/arrange wm view wins "b" pl)) "still away: nothing to do")
        (with-redefs [hypr/focused-window (constantly "0xa")]
          (let [pl2 (hypr/arrange wm view wins "b" pl)
                ss @log
                at (fn [x] (.indexOf ^java.util.List ss x))]
            (is (= [[:join "0xb" "0xa"] [:join "0xc" "0xa"]] (joins)) "Rex has the focus: the group is built")
            (is (< (at ["window.move" {:workspace "2" :follow false :window "address:0xc"}]) (at [:join "0xc" "0xa"]))
                "each comes out of hiding before it joins")
            (is (= [:order ["0xa" "0xb" "0xc"]] (some #(when (= :order (first %)) %) ss)) "then the group goes in tab order")
            (is (= ["focus" {:window "address:0xb"}] (last ss)) "and Rex's pane has the focus")
            (is (= ["0xa" "0xb" "0xc"] (:group pl2)))))))))

(deftest windows-already-grouped-stay-put-after-a-hub-reload
  ;; M-x Client: reload: the new hub knows no placement, but the tabs are
  ;; still one group. Hiding one would move the whole group (T277).
  (let [log (atom [])
        group ["0xa" "0xb" "0xc"]]
    (with-redefs [hypr/workspaces (constantly (zipmap (vals wins) (repeat "2")))
                  hypr/grouping (constantly (zipmap group (repeat group)))
                  hypr/run-steps! (fn [_ ss] (swap! log into ss) #{})]
      (with-redefs [hypr/focused-window (constantly "0xchrome")]
        (let [pl (hypr/arrange {:kind :hyprland} view wins "b" nil)]
          (is (= group (:group pl)))
          (is (empty? (filter #(or (= :join (first %))
                                   (and (= hypr/hidden (get-in % [1 :workspace]))
                                        (some #{(get-in % [1 :window])} (map (fn [w] (str "address:" w)) group))))
                               @log))
              "no join, and no group member goes to hide")))
      (reset! log [])
      (with-redefs [hypr/focused-window (constantly "0xa")]
        (hypr/arrange {:kind :hyprland} view wins "b" nil)
        (is (empty? (filter #(= :join (first %)) @log)) "with Rex focused neither")))))

(deftest a-split-that-hyprland-grouped-leaves-the-group
  ;; Hyprland's auto_group puts a window that opens beside the focused tab
  ;; into its group; the active tab's split tiles beside it instead.
  (let [log (atom [])
        group ["0xa" "0xb" "0xb2" "0xc"]
        prev (hypr/placement view (dissoc wins "b2") "b")]
    (with-redefs [hypr/workspaces (constantly (zipmap (vals wins) (repeat "2")))
                  hypr/grouping (constantly (zipmap group (repeat group)))
                  hypr/focused-window (constantly "0xb")
                  hypr/run-steps! (fn [_ ss] (swap! log into ss) #{})]
      (hypr/arrange {:kind :hyprland} view wins "b2" prev)
      (is (= ["window.move" {:out_of_group true :window "address:0xb2"}] (first @log)))
      (is (empty? (filter #(= :join (first %)) @log))))))

(deftest no-focus-on-rexs-workspace-counts-as-rexs
  ;; A project switch can close the focused window, leaving none focused.
  (is (hypr/focused-ours? {:kind :fake :focused nil :shown "2" :workspaces (atom {"0xa" "2"})} ["0xa"]))
  (is (not (hypr/focused-ours? {:kind :fake :focused nil :shown "3" :workspaces (atom {"0xa" "2"})} ["0xa"]))
      "on another workspace with nothing focused, a join would pull the person over")
  (is (not (hypr/focused-ours? {:kind :fake :focused "0xchrome" :shown "2" :workspaces (atom {"0xa" "2"})} ["0xa"]))))

(deftest hyprland-runs-the-steps-in-one-batch
  (let [lua (hypr/batch-lua [["window.move" {:workspace "2" :follow false :window "address:0xc"}]
                             [:join "0xc" "0xa"] [:join "0xd" nil] [:order ["0xa" "0xc"]]
                             ["focus" {:window "address:0xb"}]])]
    (is (str/includes? lua "hl.dispatch(hl.dsp.window.move({ follow = false, window = \"address:0xc\", workspace = \"2\" }))"))
    (is (str/includes? lua "join(\"0xc\", \"0xa\")"))
    (is (str/includes? lua "join(\"0xd\", nil)"))
    (is (str/includes? lua "order({ \"0xa\", \"0xc\" })"))
    (is (str/includes? lua "focus(\"0xb\")") "a focus goes through the guard")
    (is (str/starts-with? lua "local MINE = nil") "no windows given: the batch focuses (raise)")
    (is (str/starts-with? (hypr/batch-lua [] ["0xa"]) "local MINE = { [\"0xa\"] = true }"))
    (is (str/ends-with? (str/trim lua) "if #refused > 0 then error('rexg-refused ' .. table.concat(refused, ' ')) end"))))

(defn- fake-group
  "Hyprland's group as it acts on the steps: a join goes after the current
  member, a focus makes a member current, move_window swaps it back, and
  :order runs group-order-steps on the group as it is by then (batch-lua's
  order), unless ORDER? is false."
  [g ss & [order?]]
  (doseq [s ss]
    (if (= :order (first s))
      (when-not (false? order?) (fake-group g (hypr/group-order-steps (:order @g) (second s))))
      (swap! g (fn [{:keys [order cur] :as st}]
                (let [[k a b] s]
                  (cond (and (= :join k) (nil? b)) {:order [a] :cur 0}
                        (= :join k) {:order (vec (concat (take (inc cur) order) [a] (drop (inc cur) order))) :cur (inc cur)}
                        (= "focus" k) (let [i (.indexOf ^java.util.List order (subs (:window a) 8))]
                                        (if (neg? i) st (assoc st :cur i)))
                        (= "group.move_window" k)
                        (let [j (if (:forward a) (mod (inc cur) (count order)) (mod (dec cur) (count order)))]
                          {:order (assoc order cur (order j) j (order cur)) :cur j})
                        :else st))))))
  #{})

(deftest the-group-bar-reads-in-tab-order
  ;; T271: tab 2 made from tab 1, then tab 3 made while tab 1 was shown and
  ;; tab 4 from tab 3. Hyprland joins each after the shown member, so its
  ;; bar read 1 3 4 2 while mx.tab.select_N goes by Rex's order.
  (let [g (atom nil)
        tab (fn [n] {:id (str "w" n) :tiles [{:block (str "t" n)}]})
        ws {"t1" "0x1" "t2" "0x2" "t3" "0x3" "t4" "0x4"}
        v (fn [n active] {:session "s" :active (str "w" active) :windows (mapv tab (range 1 (inc n)))})
        run (fn [wm]
              (reset! g nil)
              (reduce (fn [prev [n active]] (hypr/arrange wm (v n active) ws (str "t" active) prev))
                      nil [[1 1] [2 2] [2 1] [3 3] [4 4]]))
        order (fn [] (mapv (fn [w] (subs w 2)) (:order @g)))]
    (with-redefs [hypr/workspaces (constantly (zipmap (vals ws) (repeat "2")))
                  hypr/focused-window (constantly "0x1")
                  hypr/run-steps! (fn [_ ss] (fake-group g ss))]
      (testing "Hyprland's joins alone give the person's order"
        (with-redefs [hypr/run-steps! (fn [_ ss] (fake-group g ss false))]
          (run {:kind :hyprland})
          (is (= ["1" "3" "4" "2"] (order)))))
      (testing "the hub puts the group back in tab order"
        (do
          (run {:kind :hyprland})
          (is (= ["1" "2" "3" "4"] (order)))
          (is (= "0x4" (get-in @g [:order (:cur @g)])) "the active tab is shown")))
      (testing "Alt+Space t L and t H (T293): a moved tab moves in the bar too"
        (let [prev (run {:kind :hyprland})
              moved (fn [ns active] {:session "s" :active (str "w" active) :windows (mapv tab ns)})
              prev (hypr/arrange {:kind :hyprland} (moved [1 3 2 4] 2) ws "t2" prev)]
          (is (= ["1" "3" "2" "4"] (order)))
          (is (= "0x2" (get-in @g [:order (:cur @g)])) "the moved tab stays shown")
          (hypr/arrange {:kind :hyprland} (moved [2 1 3 4] 2) ws "t2" prev)
          (is (= ["2" "1" "3" "4"] (order))))))))

(deftest group-order-steps-sort-any-order
  (let [g (atom nil)]
    (doseq [p [["a" "b" "c" "d"] ["d" "c" "b" "a"] ["b" "d" "a" "c"] ["a" "c" "d" "b"]]]
      (reset! g {:order p :cur 0})
      (fake-group g (hypr/group-order-steps p ["a" "b" "c" "d"]))
      (is (= ["a" "b" "c" "d"] (:order @g)) (pr-str p)))
    (is (empty? (hypr/group-order-steps ["a" "b"] ["a" "b"])) "in order: nothing sent")
    (is (= "hl.dsp.group.move_window({ forward = false })" (hypr/lua ["group.move_window" {:forward false}])))))

(deftest a-handover-keeps-the-group-and-focus-when-rex-had-it
  ;; make refresh's rexg-panes handover (T218): every pane has a new window
  ;; while the person is still in an old one. The old windows count as Rex's,
  ;; so the new ones join the group and take the focus; Chrome's focus stays.
  (let [old (set (vals wins))
        prev (hypr/placement view wins "b")
        new (into {} (for [[k v] wins] [k (str v "n")]))
        run (fn [focused ours]
              (let [joins (atom []) focus (atom [])]
                (with-redefs [hypr/workspaces (constantly (zipmap (concat (vals wins) (vals new)) (repeat "2")))
                              hypr/focused-window (constantly focused)
                              hypr/run-steps! (fn [_ ss]
                                                (swap! joins into (filter #(= :join (first %)) ss))
                                                (swap! focus into (focuses ss)) #{})]
                  (hypr/arrange {:kind :hyprland} view new "b" prev {:ours ours}))
                [@joins @focus]))]
    (let [[joins focus] (run "0xb" old)]
      (is (= 3 (count joins)) "the new windows make the group again")
      (is (= ["focus" {:window "address:0xbn"}] (last focus)) "the focus ends on the new window of Rex's focused pane"))
    (let [[joins] (run "0xb" nil)]
      (is (= [[:join "0xan" nil]] joins) "without the old windows counted, Rex looks unfocused and the joins wait"))
    (let [[joins focus] (run "0xchrome" old)]
      (is (= [[:join "0xan" nil]] joins) "Chrome had the focus: only the group's founding")
      (is (empty? focus) "and Chrome keeps the focus"))))

(deftest a-refused-join-is-tried-again
  (with-redefs [hypr/workspaces (constantly {})
                hypr/run-steps! (fn [_ _] #{"0xc"})]
    (let [pl (hypr/arrange {:kind :fake :log (atom [])} view wins "b" nil)]
      (is (= ["0xa" "0xb"] (:group pl)) "0xc stays out of the plan's group")
      (is (:retry (meta pl)) "and the hub is asked to place again"))))

(deftest the-workspace-is-remembered-per-hub
  (let [dir (str (fs/create-temp-dir))]
    (with-redefs [hypr/memory-file (constantly (str dir "/ghostty-rex/placement.edn"))]
      (is (nil? (hypr/remembered "ghostty-rex")))
      (hypr/remember! "ghostty-rex" {:workspace "2"})
      (hypr/remember! "other" {:workspace "5"})
      (is (= {:workspace "2"} (hypr/remembered "ghostty-rex")))
      (is (= {:workspace "5"} (hypr/remembered "other"))))
    (fs/delete-tree dir)))

(deftest vela-arrange-reconciles-and-retries-on-ipc-error
  (let [sent (atom [])
        v-wins {"a" "0x1" "b" "0x2" "b2" "0x3" "c" "0x4"}]
    (with-redefs [hypr/workspaces (constantly {"0x1" "2" "0x2" "2" "0x3" "2" "0x4" "2"})
                  hypr/focused-window (constantly "0x2")
                  hypr/shown-workspace (constantly "2")
                  hypr/vela-ctl (fn [expr] (swap! sent conj expr) ":ok")]
      (let [pl (hypr/arrange {:kind :vela} view v-wins "b" nil {:remembered "2"})]
        (is (= (hypr/placement view v-wins "b") pl))
        (is (= "2" (:home (meta pl))))
        (is (false? (:retry (meta pl))))
        (is (= 1 (count @sent)))
        (is (str/includes? (first @sent) "vela.main/reconcile-rex!"))))
    (with-redefs [hypr/workspaces (constantly {"0x1" "2"})
                  hypr/focused-window (constantly "0x2")
                  hypr/shown-workspace (constantly "2")
                  hypr/vela-ctl (fn [_] (throw (ex-info "socket gone" {})))]
      (let [pl (hypr/arrange {:kind :vela} view v-wins "b" nil {:remembered "2"})]
        (is (true? (:retry (meta pl))) "failed IPC asks the hub to retry")))))

;; ---- relay frames and titles ----

(deftest frames-round-trip
  (let [b (w/frame-bytes \d (.getBytes "héllo" "UTF-8"))
        in (java.io.DataInputStream. (java.io.ByteArrayInputStream. b))
        [t payload] (w/read-frame in)]
    (is (= \d t))
    (is (= "héllo" (String. ^bytes payload "UTF-8")))
    (is (nil? (w/read-frame in)) "the end reads as nil")))

(deftest a-title-has-no-control-characters
  (is (= "\u001b]2;1 a b\u0007" (String. (w/title-bytes "1 a\u001bb") "UTF-8"))))

;; ---- the model with :all-panes ----

(deftest the-windows-mode-streams-every-pane-but-the-parked
  (let [mm (-> (m/new-model [{:label "t" :address nil}] {:all-panes true :parked #{"a2"}})
               (assoc-in [:servers 0 :view] (m/view-of {:session_id "s" :active_window_id "w2"
                                                         :windows [{:window_id "w1" :layers [{:kind "tiled" :layout {:split {:before {:block_id "a"} :after {:block_id "a2"}}}}]}
                                                                   {:window_id "w2" :layers [{:kind "tiled" :layout {:block_id "b"}}]}]})))]
    (is (= ["a" "b"] (vec (m/streamed mm (m/view mm)))))
    (is (= ["b"] (vec (m/streamed (assoc mm :all-panes false) (m/view mm)))) "the one window streams what it shows")
    (let [[m2 outs] (m/refresh-streams mm)]
      (is (= #{"a" "b"} (set (keys (:streams m2)))))
      (is (= 2 (count (filter #(= "data.connect" (nth % 2)) outs)))))))

(deftest a-window-is-named-after-its-tab
  (let [mm (-> (m/new-model [{:label "t" :address nil}] {:all-panes true})
               (assoc-in [:servers 0 :view] (m/view-of {:session_id "s" :active_window_id "w1" :label "main"
                                                         :windows [{:window_id "w1" :label "shell" :layers [{:kind "tiled" :layout {:block_id "a"}}]}
                                                                   {:window_id "w2" :label "pi" :layers [{:kind "tiled" :layout {:split {:before {:block_id "b"} :after {:block_id "c"}}}}]}]}))
               (assoc :agents [{:block "b" :state "blocked"}]))]
    (is (str/starts-with? (w/window-title mm "a") "1 "))
    (is (str/starts-with? (w/window-title mm "b") "! 2 ") "a blocked agent shows first")
    (is (= "pane" (w/window-title mm "c")) "a split before Rex tells its program")))

;; ---- what the panes cannot show ----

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

(deftest screen-lines-are-the-last-rows
  (is (= ["c" "d"] (w/screen-lines "a\nb\nc\nd\n" 2)))
  (is (= ["a"] (w/screen-lines "a" 5))))

;; ---- who draws the pane windows ----

(deftest rexg-panes-draws-the-windows-unless-ghostty-is-picked
  (when-not (System/getenv "GHOSTTY_REX_PANES")
    (is (= "own" (w/panes-choice nil)) "rexg-panes by default")
    (is (= "ghostty" (w/panes-choice :ghostty)) "config.edn's :panes picks Ghostty")
    (is (nil? (w/panes-program "/nowhere/rexg-render" "ghostty" true)) "Ghostty: no program")
    (when-not (or (System/getenv "REXG_PANES") (babashka.fs/which "rexg-panes"))
      (is (nil? (w/panes-program "/nowhere/rexg-render" "own" false)) "by default, Ghostty when rexg-panes is missing")
      (is (= "rexg-panes" (w/panes-program "/nowhere/rexg-render" "own" true)) "asked for by name, tried anyway"))))

;; ---- keymap chords from a pane window (T225) ----

(deftest a-pane-windows-chord-is-the-key-the-model-matches
  (doseq [n (range 1 10) :let [ch (str "ctrl+" n)]]
    (is (= {:key (str n) :ctrl true} (w/chord-key ch)))
    (is (= ch (rexg.keys/chord (w/chord-key ch))) "named back as the keymap names it"))
  (is (= {:key "x" :ctrl true :alt true} (w/chord-key "ctrl+alt+x")))
  (is (nil? (w/chord-key "hyper+1")))
  (is (nil? (w/chord-key ""))))
