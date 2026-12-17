(ns brygga.model-test
  (:require [babashka.process :as p]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [brygga.keys :as keys]
            [brygga.model :as m]))

(defn- with-startup []
  (m/new-model [{:label "t" :address nil}]
               {:startup {:label "main" :windows [{:label "emacs" :command ["emacs-project-start"]}
                                                  {:label "varv" :command ["emacs-varv"]}
                                                  {:label "shell"}]}}))

(defn- with-view [model session]
  (assoc-in model [:servers 0 :view] {:session session :label "" :revision 0 :active nil :windows []}))

(deftest a-server-with-no-sessions-gets-the-startup-session
  (let [[_ [[_ _ method payload]]] (m/rex-response (with-startup) [:sessions 0] {:ok {:sessions []}})
        ws (:initial_windows payload)]
    (is (= "session.create" method))
    (is (= "main" (:label payload)))
    (is (= 3 (count ws)))
    (is (= "varv" (:window_label (ws 1))))
    (is (= ["emacs-varv"] (get-in ws [1 :layout :block :options :command])))
    (is (= {:exit {:on_completion false}} (get-in ws [2 :layout :block :options])) "no command is a login shell")
    (is (every? #(= {:on_completion false} (get-in % [:layout :block :options :exit])) ws)
        "every startup tab outlives its program, so a reboot's SIGTERM cannot close it (T234)")))

(deftest a-server-with-only-other-sessions-still-gets-the-startup-session
  (let [[_ [[_ _ method payload]]] (m/rex-response (assoc (with-startup) :shell "fish") [:sessions 0]
                                                   {:ok {:sessions [{:session_id "session:x" :label "spike"}
                                                                    {:session_id "session:y" :label "w242"}]}})]
    (is (= "session.create" method))
    (is (every? #(= "fish" (get-in % [:layout :block :options :shell])) (:initial_windows payload)))))

(deftest the-startup-session-is-shown-first-when-it-exists
  (let [[_ [[_ _ method payload]]] (m/rex-response (with-startup) [:sessions 0]
                                                   {:ok {:sessions [{:session_id "session:a" :label "main"}
                                                                    {:session_id "session:b" :label "other"}]}})]
    (is (= ["session.attach" "session:a"] [method (:session_id payload)]))))

(deftest new-shell-blocks-get-the-configured-shell
  (let [v (m/with-options {:layout {:split {:before {:block {:flavor "com.superlogical.terminal.shell"}}
                                            :after {:block {:flavor "com.superlogical.terminal.shell" :options {:shell "none"}}}}}}
                          {:shell "fish"})]
    (is (= "fish" (get-in v [:layout :split :before :block :options :shell])))
    (is (= "none" (get-in v [:layout :split :after :block :options :shell])) "an explicit shell stays")))

(deftest a-restored-bare-shell-is-replaced-by-its-program-in-the-configured-shell
  (let [model (-> (with-startup) (assoc :shell "fish")
                  (with-view "session:a"))
        bare {:child {:pid 5 :name "bash" :cwd "/home/u/guix"} :foreground {:pid 5 :name "bash"}}
        out (fn [block window proc] (some-> (m/revive model 0 block window proc) second first))
        opts (fn [block window proc] (some-> (out block window proc) (nth 3) :layout :block :options))
        [_ _ method payload tag] (out "block:b" "varv" bare)]
    (is (= "session.new_split" method) "nothing is typed into the old shell")
    (is (= {:shell "fish" :command ["emacs-varv"] :cwd "/home/u/guix" :exit {:on_completion false}} (get-in payload [:layout :block :options])))
    (is (= "varv" (get-in payload [:layout :block :label])))
    (is (= ["block:b" "horizontal" "after"] ((juxt :anchor_id :direction :side) payload)))
    (is (= :replaced (first tag)))
    (testing "the new block up, the old one closes"
      (let [[m2 outs] (m/rex-response model tag {:ok {:block_ids ["block:n"]}})]
        (is (= ["block.close" "block:b"] ((juxt #(nth % 2) #(:block_id (nth % 3))) (first outs))))
        (is (nil? (:echo (first (m/rex-response (dissoc m2 :echo) [:ignore] {:error "block not found: block:b (not_found)"}))))
            "a late request for the replaced block shows no error")))
    (testing "a pane that looks bare is looked at again before it is replaced, since Rex may be resuming its program"
      (let [[_ [[kind ms again]]] (m/revive model 0 "block:b" "varv" bare false)]
        (is (= [:after m/revive-recheck-ms [:revive-again 0 "block:b" "varv"]] [kind ms again]))
        (let [[_ [[_ _ method payload tag]]] (m/revive-again model 0 "block:b" "varv")]
          (is (= {:block_id "block:b" :method "program_resume_records"} (select-keys payload [:block_id :method])))
          (is (= [:revive-records 0 "block:b" "varv"] tag))
          (testing "a program that reported how to resume runs there, even when the pane looks like its shell"
            (is (= [] (second (m/rex-response model tag {:ok {:records [{:program "varv" :trusted true}]}})))))
          (let [[_ [[_ _ method payload tag]]] (m/rex-response model tag {:ok {:records []}})]
            (is (= "block.method" method))
            (is (= {:block_id "block:b" :method "process"} (select-keys payload [:block_id :method])))
            (is (= [:revive 0 "block:b" "varv" true] tag) "with no record, its process decides"))
          (is (= "process" (:method (nth (first (second (m/rex-response model tag {:ok {:records [{:program "skal" :command ["skal"] :untrusted_reason "no_rule"}]}}))) 3)))
              "Rex 1.0's record of the shell the block was made with is no program, so its process decides (T357)")
          (is (= "process" (:method (nth (first (second (m/rex-response model tag {:error "needs API revision 24 (revision_too_low)"}))) 3)))
              "a connection that may not read the records asks the process"))
        (is (nil? (some-> (m/revive model 0 "block:b" "varv" {:foreground {:pid 9 :name "pi"} :child {:pid 5 :name "bash"}} true) second first))
            "by then the resumed program runs, and the pane stays")))
    (testing "a running program, or a fish shell tab, is left alone; a bash shell tab becomes fish"
      (is (nil? (out "block:b" "varv" {:foreground {:name "emacs"}})))
      (is (nil? (out "block:s" "shell" {:foreground {:name "fish"}})))
      (is (= {:shell "fish" :cwd "/home/u/guix" :exit {:on_completion false}} (opts "block:s" "shell" bare))))
    (testing "a split's bare bash gets fish, a bash started inside fish does not"
      (is (= {:shell "fish" :cwd "/home/u/guix" :exit {:on_completion false}} (opts "block:t" "" bare)))
      (let [nested {:child {:pid 1 :name "fish"} :foreground {:pid 2 :name "bash"}}]
        (is (nil? (out "block:t" "" nested)))
        (is (nil? (out "block:b" "varv" nested)))))))

(deftest a-lost-connection-retries-and-reattaches-the-session-it-showed
  (let [model (-> (with-startup) (with-view "session:p") (assoc :streams {"block:a" :open}))
        model (assoc-in model [:servers 0 :sessions] [["session:p" "project"]])
        [m outs] (m/disconnected model 0 "server closed the connection" 250)]
    (is (= :down (get-in m [:servers 0 :conn])))
    (is (nil? (get-in m [:servers 0 :view])))
    (is (= [[:close-stream "block:a"]] outs) "the panes' streams close")
    (is (str/includes? (:echo m) "retrying in 0.3 s"))
    (testing "the status line says so"
      (is (= [250 500 1000 2000 4000 4000] (map m/retry-ms [0 1 2 3 4 9]))))
    (testing "connected again, it attaches the session it showed, not the startup one"
      (let [[m [[_ _ gen]]] (m/connect m 0)
            [m [adopt & outs]] (m/connected m 0 gen "client:new")
            [_ outs2] (m/rex-response m [:sessions 0] {:ok {:sessions [{:session_id "session:main" :label "main"}
                                                                       {:session_id "session:p" :label "project"}]}})]
        (is (= :up (get-in m [:servers 0 :conn])))
        (is (= [:conn/adopt 0 gen] adopt))
        (is (= "t: connected again" (:echo m)))
        (is (= "session.list" (nth (first outs) 2)))
        (is (= ["session.attach" "session:p"] ((juxt #(nth % 2) #(:session_id (nth % 3))) (first outs2))))))))

(deftest a-pane-exit-schedules-closing
  (let [model (-> (with-startup)
                  (assoc-in [:servers 0 :view] {:session "session:p" :label "" :revision 0 :active "w1"
                                                :windows [{:id "w1" :focused "block:a" :layout {:block {:id "block:a"}}}]}))
        [m1 outs] (m/child-exited model "block:a" 3)]
    (is (= :closing (get-in m1 [:blocks "block:a"])))
    (is (= [[:after m/close-exited-ms [:close-exited 0 "block:a"]]] outs))))

(deftest the-scrollback-float-closes-silently
  (let [rex-view {:session_id "session:p" :active_window_id "w1"
                  :windows [{:window_id "w1" :focused_block_id "block:f"
                             :layers [{:kind "tiled" :layout {:block_id "block:a"} :blocks [{:block_id "block:a" :label "shell"}]}
                                      {:kind "floating" :layout {:block_id "block:f" :rect [0.02 0.04 0.96 0.92]}
                                       :blocks [{:block_id "block:f" :label (str m/float-prefix "rexmux-scrollback")}]}]}]}
        model (-> (with-startup) (assoc :current 0)
                  (assoc-in [:servers 0 :view] (m/view-of rex-view))
                  (assoc :streams {"block:a" :open "block:f" :open}))
        asks (fn [outs] (set (keep #(when (= "data.connect" (nth % 2 nil)) (:block_id (nth % 3))) outs)))
        not-found (fn [b] {:error (str "block not found: " b " (not_found)")})]
    (doseq [code [0 1 -1]]
      (testing (str "its editor exits with " code)
        (let [[m1 o1] (m/child-exited model "block:f" code)
              [m2 o2] (m/stream-closed m1 "block:f")]
          (is (= [[:after m/close-exited-ms [:close-exited 0 "block:f"]]] o1) "the float goes, whatever the exit")
          (is (str/blank? (:echo m1)) "no 'ended by a signal' for a float")
          (is (empty? (asks o2)) "its stream is not asked for again")
          (is (str/blank? (:echo (first (m/rex-response m2 [:ticket 0 "block:f"] (not-found "block:f")))))
              "a late not_found for it is no news")
          (let [gone (assoc-in m2 [:servers 0 :view] (m/view-of (update-in rex-view [:windows 0 :layers] pop)))]
            (is (nil? (get-in (first (m/close-exited gone 0 "block:f")) [:blocks "block:f"])) "gone, it is forgotten")))))
    (testing "a tiled pane a signal ended stays, and says so"
      (is (not (str/blank? (:echo (first (m/child-exited model "block:a" -1)))))))
    (testing "any other block's not_found still shows"
      (is (= "block not found: block:x (not_found)" (:echo (first (m/rex-response model [:ticket 0 "block:x"] (not-found "block:x")))))))))

(deftest a-perform-request-is-answered-under-its-call-id
  (let [[_ outs] (m/rex-event (m/new-model [{:label "t"}]) 0 {:type "client_perform_requested" :payload {:call_id "7" :action "mx.nothing"}})
        [_ _ method payload] (last outs)]
    (is (= "client.reply" method))
    (is (= "7" (:call_id payload)))))

(deftest a-segel-key-runs-a-command-by-its-action-name-with-no-one-to-answer
  (let [m (assoc (m/new-model [{:label "t"}]) :engine-up true
                 :catalogue [{:id "tab/select-2" :action "mx.tab.select_2"}])
        [m2 outs] (m/perform-action m "mx.tab.select_2" {} nil)]
    (is (= [:engine] (mapv first outs)))
    (is (= "tab/select-2" (:command (second (first outs)))))
    (is (nil? (get-in m2 [:pending (:id (second (first outs)))])) "nothing waits to be answered"))
  (testing "a tab select shows that tab at once, before Rex's view says so"
    (let [v {:session "s" :active "w1" :windows [{:id "w1" :focused "b1"} {:id "w2" :focused "b3"}]}
          m (assoc-in (assoc (m/new-model [{:label "t"}]) :engine-up true
                             :catalogue [{:id "tab/select-2" :action "mx.tab.select_2"}
                                         {:id "tab/select-9" :action "mx.tab.select_9"}])
                      [:servers 0 :view] v)]
      (is (= "b3" (m/focused-block (first (m/perform-action m "mx.tab.select_2" {} nil)))) "tab 2's remembered pane")
      (is (= "b3" (m/focused-block (first (m/perform-action m "mx.tab.select_9" {} nil)))) "9, the last tab")
      (is (= "b1" (m/focused-block (first (m/perform-action m "mx.leader.w_w" {} nil)))) "not a tab select")))
  (testing "an unknown action does nothing and answers no one"
    (is (= [] (second (m/perform-action (m/new-model [{:label "t"}]) "mx.nothing" {} nil))))))

(deftest a-reload-asked-through-rex-answers-before-it-reloads
  (let [model (assoc (m/new-model [{:label "t"}]) :pending {1 [0 "7"]} :invoked {1 "client/reload"})
        [_ outs] (m/engine model {:op :reply :id 1 :effects [[:client/reload {}]]})
        [_ _ method payload tag] (last outs)]
    (is (not-any? #{[:reload]} outs) "an exec now would drop the answer")
    (is (= ["client.reply" "7" [:reload-after]] [method (:call_id payload) tag]))
    (is (= [[:reload]] (second (m/rex-response model tag {:ok {}}))) "Rex has the answer: reload")
    (is (= [[:reload]] (second (m/rex-response model tag {:error "gone"}))) "or refused it: reload all the same"))
  (let [[_ outs] (m/engine (m/new-model [{:label "t"}]) {:op :effects :effects [[:client/reload {}]]})]
    (is (= [[:reload]] outs) "M-x Client: reload has no caller to answer")))

(deftest resizing-moves-the-nearest-border-of-the-right-kind
  (let [layout {:split {:direction "horizontal" :ratio 0.5
                        :before {:block_id "block:a"}
                        :after {:split {:direction "vertical" :ratio 0.5
                                        :before {:block_id "block:b"} :after {:block_id "block:c"}}}}}
        r (m/resize-request layout "block:c" "left" 0.05)]
    (is (= ["horizontal" "block:a" "block:b"] ((juxt :direction :before_block_id :after_block_id) r)))
    (is (< (Math/abs (- 0.45 (:ratio r))) 1e-9))
    (is (= ["block:b" "block:c"] ((juxt :before_block_id :after_block_id) (m/resize-request layout "block:b" "down" 0.05))))
    (is (nil? (m/resize-request layout "block:a" "up" 0.05)) "no horizontal border above a")))

(deftest tiny-fingers-copy-open-or-paste-the-picked-text
  (let [model (with-view (m/new-model [{:label "t"}]) "session:a")
        lines ["see https://example.com/x and /tmp/f"]
        h (m/open-hints model "block:a" lines 80)]
    (is (= 2 (count (get-in h [:hints :targets]))))
    (let [[h2 outs] (m/key h (keys/parse "a"))]
      (is (= [[:clipboard "https://example.com/x"] [:open "https://example.com/x"]] outs))
      (is (nil? (:hints h2))))
    (let [[_ outs] (m/key h (keys/parse "shift+s"))]
      (is (= [[:paste 0 "session:a" "block:a" "/tmp/f"]] outs)))
    (let [[h3 outs] (m/key h (keys/parse "escape"))]
      (is (empty? outs))
      (is (nil? (:hints h3)) "Escape leaves tiny fingers"))))

(deftest tiny-fingers-in-a-tern-pair-label-both-panes
  (let [model (-> (with-view (m/new-model [{:label "t"}]) "session:a")
                  (update-in [:servers 0 :view] assoc :active "w"
                             :labels {"block:top" "varv" "block:list" "tern-pair:11:block:top" "block:other" "shell"}
                             :windows [{:id "w" :focused "block:list"
                                        :tiles [{:block "block:top"} {:block "block:list"}]}]))
        [r outs] (m/apply-effect model ["hints/open" nil])]
    (is (= [[:read-text [:hints "block:top"] "block:top"] [:read-text [:hints "block:list"] "block:list"]] outs)
        "the details on top first, then the list; not the unrelated pane")
    (let [[r _] (m/text-read r [:hints "block:list"] ["* NEW T1 thread"] 80)
          _ (is (nil? (:hints r)) "waits for the other pane")
          [r _] (m/text-read r [:hints "block:top"] ["see https://example.com/d in /tmp/d.txt"] 80)
          ts (get-in r [:hints :targets])]
      (is (= [["block:top" "https://example.com/d"] ["block:top" "/tmp/d.txt"]] (map (juxt :block :text) ts)))
      (is (= "block:list" (get-in r [:hints :block])) "Shift pastes where the person types")
      (let [[_ outs] (m/key r (keys/parse "a"))]
        (is (= [[:clipboard "https://example.com/d"] [:open "https://example.com/d"]] outs)
            "a URL in the details opens from the list's Cmd+Y")))))

(defn- with-bindings [model]
  (assoc model :engine-up true
         :catalogue [{:id "tab/select-2" :title "Tabs: select 2" :action "mx.tab.select_2" :enabled true}
                     {:id "pane/split-right" :title "Panes: split right" :action "mx.pane.split_right" :enabled true}]
         :bindings [[["ctrl+2"] "mx.tab.select_2"]]))

(deftest a-bound-chord-runs-its-command
  (let [model (with-bindings (with-view (m/new-model [{:label "t"}]) "session:a"))
        [_ [[kind msg]]] (m/key model (keys/parse "ctrl+2"))]
    (is (= :engine kind))
    (is (= [:commands/invoke "tab/select-2"] ((juxt :op :command) msg)))))

(deftest an-unbound-key-goes-to-the-focused-pane-through-rex
  (let [model (-> (m/new-model [{:label "t"}])
                  (assoc-in [:servers 0 :view] {:session "session:a" :active "w" :revision 1
                                                 :windows [{:id "w" :focused "block:a" :tiles []}]}))
        [_ [[_ _ method payload]]] (m/key model (keys/parse "x"))]
    (is (= "client.key" method))
    (is (= "block:a" (:block_id payload)))
    (is (= {:key "key_x" :text "x" :mods ""} (select-keys (:key payload) [:key :text :mods])))
    (testing "Ctrl+b binds nothing, so the shell or Emacs gets it"
      (let [[_ [[_ _ method payload]]] (m/key (with-bindings model) (keys/parse "ctrl+b"))]
        (is (= "client.key" method))
        (is (= {:key "key_b" :mods "ctrl"} (select-keys (:key payload) [:key :mods])))))))

(deftest a-pane-never-has-two-streams
  (let [view {:session "s" :active "w" :revision 1 :windows [{:id "w" :focused "b1" :tiles [{:block "b1" :rect [0 0 1 1]}]}]}
        [model outs] (m/set-view (m/new-model [{:label "t"}]) 0 view)
        [model2 outs2] (m/set-view model 0 (assoc view :revision 2))]
    (is (= 1 (count (filter #(= "data.connect" (nth % 2 nil)) outs))))
    (is (empty? (filter #(= "data.connect" (nth % 2 nil)) outs2)) "the same view asks for no second stream")
    (let [[_ outs3] (m/set-view model2 0 (assoc view :revision 3 :windows [{:id "w" :tiles [{:block "b2" :rect [0 0 1 1]}]}]))]
      (is (some #(= [:close-stream "b1"] %) outs3) "a pane no longer shown closes its stream"))))

(deftest a-closing-tab-hands-its-focus-to-its-neighbour
  (let [v {:session "s" :active "w2"
           :windows [{:id "w1" :blocks ["b1"]} {:id "w2" :blocks ["b2"]} {:id "w3" :blocks ["b3" "f3"]}]}]
    (is (= [["session.focus_window" {:session_id "s" :window_id "w3"}]
            ["session.close_window" {:session_id "s" :window_id "w2"}]]
           (m/close-calls v {:window "w2"})) "the focused middle tab: focus right first, then close")
    (is (= [["session.focus_window" {:session_id "s" :window_id "w2"}]
            ["session.close_window" {:session_id "s" :window_id "w3"}]]
           (m/close-calls (assoc v :active "w3") {:window "w3"})) "the last tab: focus left")
    (is (= [["session.close_window" {:session_id "s" :window_id "w1"}]]
           (m/close-calls v {:window "w1"})) "a tab without focus closes alone")
    (is (= [["session.focus_window" {:session_id "s" :window_id "w3"}]
            ["session.close_window" {:session_id "s" :window_id "w2"}]]
           (m/close-calls v {:block "b2"})) "a tab's only pane closes the tab by the same rule")
    (is (= [["block.close" {:session_id "s" :block_id "b3"}]]
           (m/close-calls v {:block "b3"})) "a pane beside a float closes alone")
    (is (= [["session.close_window" {:session_id "s" :window_id "w1"}]]
           (m/close-calls {:session "s" :active "w1" :windows [{:id "w1" :blocks ["b1"]}]} {:window "w1"}))
        "the only tab closes, leaving none")))

(deftest a-closed-pane-is-never-streamed-again-nor-its-late-errors-echoed
  (let [v {:session "s" :active "w1" :revision 1
           :windows [{:id "w1" :blocks ["b1" "b2"] :tiles [{:block "b1"} {:block "b2"}] :focused "b2"}]}
        m0 (-> (m/new-model [{:label "t" :address nil}] {:all-panes true})
               (assoc-in [:servers 0 :view] v)
               (assoc :streams {"b1" :open "b2" :open}))
        [m outs] (m/apply-effect m0 [:rex/call "block.close" {:session_id "s" :block_id "b2"}])]
    (is (= :closed (get-in m [:blocks "b2"])))
    (is (= [:close 0 #{"b2"}] (last (first outs))) "the close is tagged with what it ends")
    (is (= ["b1"] (m/streamed m (m/view m))))
    (let [[m2 outs2] (m/stream-closed m "b2")]
      (is (not-any? #(= "data.connect" (nth % 2 nil)) outs2) "no stream is asked for the closed pane")
      (is (= "" (:echo (first (m/rex-response m2 [:ticket 0 "b2"] {:error "block not found: b2 (not_found)"}))))
          "a late error about it is no news")
      (is (= "" (:echo (first (m/child-exited m2 "b2" -1)))) "nor its program's end by Rex's signal"))
    (testing "a view without it forgets it"
      (is (empty? (:blocks (first (m/set-view m 0 (assoc v :revision 2 :windows [{:id "w1" :blocks ["b1"] :tiles [{:block "b1"}] :focused "b1"}])))))))
    (testing "a close Rex refuses shows the pane again"
      (let [[m3 outs3] (m/rex-response (first (m/stream-closed m "b2")) [:close 0 #{"b2"}] {:error "nope (bad_request)"})]
        (is (empty? (:blocks m3)))
        (is (= "nope (bad_request)" (:echo m3)))
        (is (some #(= "data.connect" (nth % 2 nil)) outs3))))))

(deftest a-tab-with-live-work-names-it
  (let [m (-> (m/new-model [{:label "t" :address nil}])
              (assoc-in [:servers 0 :procs] {"b1" {:fg {:name "tern"}} "b2" {:fg {:name "node"}} "b3" {:fg {:name "bash"}}})
              (assoc :agents [{:block "b2" :state "working" :app "pi"} {:block "b3" :state "done" :app "pi"}]))]
    (is (= ["tern" "pi (working)"] (m/live-work m {:id "w" :blocks ["b1" "b2" "b3"]})))
    (is (= [] (m/live-work m {:id "w" :blocks ["b3"]})) "a shell and a finished agent close at once")))

(deftest the-sidecars-closes-go-through-the-neighbour-rule
  (let [model (-> (m/new-model [{:label "t" :address nil}])
                  (assoc-in [:servers 0 :view] {:session "s" :active "w1" :windows [{:id "w1" :blocks ["b1"]} {:id "w2" :blocks ["b2"]}]}))
        calls (fn [effect] (mapv (juxt #(nth % 2) #(nth % 3)) (second (m/apply-effect model effect))))]
    (is (= [["session.focus_window" {:session_id "s" :window_id "w2"}] ["session.close_window" {:session_id "s" :window_id "w1"}]]
           (calls [:rex/call "session.close_window" {:session_id "s" :window_id "w1"}])) "Tabs: close")
    (is (= [["session.focus_window" {:session_id "s" :window_id "w2"}] ["session.close_window" {:session_id "s" :window_id "w1"}]]
           (calls [:rex/call "block.close" {:session_id "s" :block_id "b1" :window_id "w1"}]))
        "Panes: close on a tab's only pane, with the window's id M-x filled in")
    (is (= [["session.close_window" {:session_id "other" :window_id "w1"}]]
           (calls [:rex/call "session.close_window" {:session_id "other" :window_id "w1"}])) "another session's call goes as it is")))

(deftest resize-request-returns-nil-when-block-is-absent-and-retry-ms-guards-negatives
  (let [layout {:split {:direction "horizontal" :ratio 0.5
                        :before {:block_id "b1"}
                        :after {:block_id "b2"}}}]
    (is (some? (m/resize-request layout "b1" "right" 0.1)))
    (is (nil? (m/resize-request layout "missing" "right" 0.1)) "absent block must not return root split"))
  (is (= 250 (m/retry-ms -1)) "negative attempt clamps to 0")
  (is (= 250 (m/retry-ms -100))))

(defn- label-tree
  "Assigns distinct leaf :block_id values deterministically from a pure tree shape."
  ([shape] (first (label-tree shape 0)))
  ([shape n]
   (if (= :leaf shape)
     [{:block_id (str "b" n)} (inc n)]
     (let [[dir ratio b-shape a-shape] shape
           [b n1] (label-tree b-shape n)
           [a n2] (label-tree a-shape n1)]
       [{:split {:direction dir :ratio ratio :before b :after a}} n2]))))

(defn- gen-shape [depth]
  (if (zero? depth)
    (gen/return :leaf)
    (gen/frequency
     [[1 (gen/return :leaf)]
      [2 (gen/tuple (gen/elements ["horizontal" "vertical"])
                    (gen/elements [0.15 0.3 0.5 0.7 0.85])
                    (gen-shape (dec depth))
                    (gen-shape (dec depth)))]])))

(defn- layout-leaves [n]
  (if-let [sp (:split n)]
    (concat (layout-leaves (:before sp)) (layout-leaves (:after sp)))
    (when-let [b (:block_id n)] [b])))

(defn- has-matching-ancestor? [node block orient]
  (when-let [sp (:split node)]
    (let [in-before (some #{block} (layout-leaves (:before sp)))
          in-after (some #{block} (layout-leaves (:after sp)))]
      (when (or in-before in-after)
        (or (= orient (:direction sp))
            (boolean (has-matching-ancestor? (if in-before (:before sp) (:after sp)) block orient)))))))

(deftest property-resize-request-respects-presence-orientation-and-bounds
  (let [seen (atom #{})
        r (tc/quick-check 250
                          (prop/for-all [shape (gen-shape 3)
                                         dir (gen/elements ["left" "right" "up" "down" "bogus"])
                                         delta (gen/elements [0.05 0.1 0.5 1.0])
                                         pick (gen/choose 0 20)
                                         absent? gen/boolean]
                            (let [layout (label-tree shape)
                                  leaves (vec (layout-leaves layout))
                                  block (if (or absent? (empty? leaves))
                                          "missing-block"
                                          (nth leaves (mod pick (count leaves))))
                                  orient ({"left" "horizontal" "right" "horizontal"
                                           "up" "vertical" "down" "vertical"} dir)
                                  req (m/resize-request layout block dir delta)
                                  expect? (boolean (and orient (some #{block} leaves)
                                                        (has-matching-ancestor? layout block orient)))]
                              (when (not (some #{block} leaves)) (swap! seen conj :absent))
                              (when expect? (swap! seen conj :resized))
                              (when (and orient (some #{block} leaves) (not expect?)) (swap! seen conj :no-matching-orient))
                              (when (nil? orient) (swap! seen conj :bad-dir))
                              (if expect?
                                (and (some? req)
                                     (= orient (:direction req))
                                     (<= 0.1 (:ratio req) 0.9)
                                     (contains? (set leaves) (:before_block_id req))
                                     (contains? (set leaves) (:after_block_id req))
                                     (not= (:before_block_id req) (:after_block_id req)))
                                (nil? req)))))]
    (is (:pass? r) (pr-str (select-keys r [:seed :shrunk])))
    (is (= #{:absent :resized :no-matching-orient :bad-dir} @seen))))
