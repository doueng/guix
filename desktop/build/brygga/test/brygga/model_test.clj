(ns brygga.model-test
  "rexmux's model.rs tests, ported: the brygga model keeps the same rules."
  (:require [babashka.process :as p]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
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

(deftest typing-into-a-scrolled-pane-follows-the-output-and-drops-the-selection
  (let [model (-> (with-startup)
                  (assoc-in [:servers 0 :view] {:session "session:p" :label "" :revision 0 :active "w1"
                                                :windows [{:id "w1" :focused "block:a" :layout {:block {:id "block:a"}}}]})
                  (assoc :selection ["block:a" [0 0] [3 0]]))
        scrolled (first (m/renderer-mode model "block:a" 2))
        [m1 outs] (m/key scrolled (keys/parse "x"))]
    (is (= {:mouse false :scrolled true} (get-in scrolled [:panes "block:a"])))
    (is (= [:scroll-bottom "block:a"] (first outs)) "brygga-render scrolls it back first")
    (is (= "client.key" (nth (second outs) 2)))
    (is (nil? (:selection m1)))
    (is (not-any? #(= :scroll-bottom (first %)) (second (m/key model (keys/parse "x")))) "a pane at the bottom stays")
    (is (not-any? #(= :scroll-bottom (first %)) (second (m/key (assoc scrolled :minibuffer {:mode {:kind :mx} :input "" :selected 0}) (keys/parse "x"))))
        "keys for the minibuffer leave the pane alone")
    (is (= 3 (get-in (first (m/child-exited scrolled "block:a" 3)) [:panes "block:a" :exited])))))

(deftest a-perform-request-is-answered-under-its-call-id
  (let [[_ outs] (m/rex-event (m/new-model [{:label "t"}]) 0 {:type "client_perform_requested" :payload {:call_id "7" :action "mx.nothing"}})
        [_ _ method payload] (last outs)]
    (is (= "client.reply" method))
    (is (= "7" (:call_id payload)))))

(deftest a-segel-key-runs-a-command-by-its-action-name-with-no-one-to-answer
  ;; segel's keys reach the hub as a D frame, with no Rex call to answer (T421).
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
  ;; T272: focus in varv's Inbox list (a Tern pair's bottom pane); Cmd+Y
  ;; reads the details above too and labels both as one set.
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
         :catalogue [{:id "tab/new" :title "Tabs: new" :action "mx.tab.new" :enabled true}
                     {:id "pane/split-right" :title "Panes: split right" :action "mx.pane.split_right" :enabled true}]
         :bindings [[["alt+space" "t" "n"] "mx.tab.new"] [["alt+space" "w" "v"] "mx.pane.split_right"]]))

(deftest a-prefix-key-waits-then-runs-its-command
  (let [model (with-bindings (with-view (m/new-model [{:label "t"}]) "session:a"))
        [w outs] (m/key model (keys/parse "alt+space"))]
    (is (empty? outs))
    (is (= ["alt+space"] (:prefix w)))
    (is (= [["t n" "Tabs: new"] ["w v" "Panes: split right"]] (m/continuations w)) "which-key lists what may follow")
    (let [[done [[kind msg]]] (reduce (fn [[mm _] k] (m/key mm (keys/parse k))) [w nil] ["w" "v"])]
      (is (= :engine kind))
      (is (= [:commands/invoke "pane/split-right"] ((juxt :op :command) msg)))
      (is (empty? (:prefix done))))
    (let [[u outs] (m/key w (keys/parse "q"))]
      (is (empty? outs))
      (is (= "alt+space q is undefined" (:echo u))))))

(deftest an-unbound-key-goes-to-the-focused-pane-through-rex
  (let [model (-> (m/new-model [{:label "t"}])
                  (assoc-in [:servers 0 :view] {:session "session:a" :active "w" :revision 1
                                                 :windows [{:id "w" :focused "block:a" :tiles []}]}))
        [_ [[_ _ method payload]]] (m/key model (keys/parse "x"))]
    (is (= "client.key" method))
    (is (= "block:a" (:block_id payload)))
    (is (= {:key "key_x" :text "x" :mods ""} (select-keys (:key payload) [:key :text :mods])))
    (testing "Ctrl+b binds nothing, so the shell or Emacs gets it"
      (let [[w [[_ _ method payload]]] (m/key (with-bindings model) (keys/parse "ctrl+b"))]
        (is (empty? (:prefix w)))
        (is (= "client.key" method))
        (is (= {:key "key_b" :mods "ctrl"} (select-keys (:key payload) [:key :mods])))))))

(deftest m-x-runs-the-fuzzy-best-command
  (let [model (with-bindings (with-view (m/new-model [{:label "t"}]) "session:a"))
        [mx] (m/key model (keys/parse "alt+x"))
        mx (reduce (fn [mm k] (first (m/key mm (keys/parse k)))) mx ["s" "p" "l"])
        [_ [[_ msg]]] (m/key mx (keys/parse "enter"))]
    (is (= "pane/split-right" (:command msg)))))

(deftest a-pane-never-has-two-streams
  (let [view {:session "s" :active "w" :revision 1 :windows [{:id "w" :focused "b1" :tiles [{:block "b1" :rect [0 0 1 1]}]}]}
        [model outs] (m/set-view (m/new-model [{:label "t"}]) 0 view)
        [model2 outs2] (m/set-view model 0 (assoc view :revision 2))]
    (is (= 1 (count (filter #(= "data.connect" (nth % 2 nil)) outs))))
    (is (empty? (filter #(= "data.connect" (nth % 2 nil)) outs2)) "the same view asks for no second stream")
    (let [[_ outs3] (m/set-view model2 0 (assoc view :revision 3 :windows [{:id "w" :tiles [{:block "b2" :rect [0 0 1 1]}]}]))]
      (is (some #(= [:close-stream "b1"] %) outs3) "a pane no longer shown closes its stream"))))

(deftest the-mouse-selects-copies-scrolls-and-passes-reports-on
  (let [model (-> (with-startup)
                  (assoc-in [:servers 0 :view] {:session "session:p" :label "" :revision 0 :active "w1"
                                                :windows [{:id "w1" :focused "block:a" :layout {:block {:id "block:a"}}}]}))
        press {:button 0 :kind :press} drag {:button 32 :kind :press} release {:button 0 :kind :release}]
    (testing "a press on another pane focuses it and starts a selection"
      (let [[m outs] (m/mouse model ["block:b" 2 1] press)]
        (is (= [[:rex 0 "session.focus_block" {:session_id "session:p" :block_id "block:b"} [:effect]]] outs))
        (is (= ["block:b" [2 1] [2 1]] (:selection m)))))
    (testing "a drag extends it, and a release asks for the text to copy"
      (let [[m] (m/mouse model ["block:a" 2 1] press)
            [m] (m/mouse m ["block:a" 5 2] drag)
            [m outs] (m/mouse m ["block:a" 5 2] release)]
        (is (= [[:read-text [:select "block:a" [2 1] [5 2]] "block:a"]] outs))
        (let [[m2 outs] (m/text-read m [:select "block:a" [2 1] [5 2]] ["zero" "one line  " "two lines"] 80)]
          (is (= [[:clipboard "e line\ntwo li"]] outs))
          (is (= "Copied 13 characters" (:echo m2))))))
    (testing "a click without a drag selects nothing"
      (let [[m] (m/mouse model ["block:a" 2 1] press)
            [m outs] (m/mouse m ["block:a" 2 1] release)]
        (is (= [] outs))
        (is (nil? (:selection m)))))
    (testing "the wheel scrolls the pane, unless its program wants mouse reports"
      (is (= [[:scroll "block:a" -1]] (second (m/mouse model ["block:a" 1 1] {:button 64 :kind :press}))))
      (let [vim (assoc-in model [:panes "block:a" :mouse] true)
            [_ [[_ _ method payload]]] (m/mouse vim ["block:a" 1 1] {:button 65 :kind :press})]
        (is (= "block.event" method))
        (is (= {:type "wheel" :payload {:x 1 :y 1 :delta_y 1 :delta_mode "line"}} (:event payload)))))
    (testing "a middle press pastes; a release off the panes drops the selection"
      (is (= [[:paste 0 "session:p" "block:a" nil]] (second (m/mouse model ["block:a" 1 1] {:button 1 :kind :press}))))
      (is (nil? (:selection (first (m/mouse (assoc model :selection ["block:a" [0 0] [1 1]]) nil release))))))
    (testing "no session, no effect"
      (is (= [(with-startup) []] (m/mouse (with-startup) ["block:a" 1 1] press))))))

(deftest pop-out-opens-the-focused-pane-in-its-own-window
  ;; M-x Pane: pop out: main runs brygga popout for it.
  (let [model (-> (with-startup)
                  (assoc-in [:servers 0 :view] {:session "session:p" :label "" :revision 0 :active "w1"
                                                :windows [{:id "w1" :focused "block:a" :layout {:block {:id "block:a"}}}]}))]
    (is (= [[:pop-out 0 "session:p" "block:a"]] (second (m/apply-effect model [:pane/pop-out {}]))))
    (is (= [] (second (m/apply-effect (with-startup) [:pane/pop-out {}]))) "no session: nothing to pop out")))

(deftest the-client-claims-a-shown-pane-it-does-not-own
  ;; T248: Rex sizes a pane by its owner, or by the last resize when it has none.
  (let [claims (fn [cache me owners] (m/size-claims cache me owners {"b" [132 35]}))
        [c0 first-claim] (claims {} "me" {"b" nil})
        [c1 again] (claims c0 "me" {"b" "me"})]
    (is (= ["b"] first-claim) "a pane shown for the first time")
    (is (= [] again) "ours at our size: nothing to send")
    (is (= ["b"] (second (m/size-claims c1 "me" {"b" "me"} {"b" [100 30]}))) "a new size")
    (testing "a reconnect owns nothing, though the size is unchanged"
      (is (= ["b"] (second (claims c1 "me2" {"b" nil})))))
    (testing "the phone gave the pane up and it has no owner: claim it"
      (is (= ["b"] (second (claims c1 "me" {"b" nil})))))
    (testing "a phone that took the pane keeps it until it leaves, and no claim repeats"
      (let [[c2 none] (claims c1 "me" {"b" "phone"})]
        (is (= [] none))
        (is (= [] (second (claims c2 "me" {"b" "phone"}))))))
    (testing "no owner seen yet: a claim on no news does not repeat"
      (is (= [] (second (claims c0 "me" {"b" nil})))))
    (testing "M-x Client: fit panes empties the cache, which claims again"
      (is (= ["b"] (second (claims {} "me" {"b" "phone"})))))))

(deftest the-view-keeps-each-blocks-owner
  (is (= {"b1" "c1" "b2" nil}
         (:owners (m/view-of {:session_id "s" :windows [{:window_id "w" :layers [{:kind "tiled" :blocks [{:block_id "b1" :owner "c1"} {:block_id "b2"}]}]}]})))))

(deftest a-closing-tab-hands-its-focus-to-its-neighbour
  ;; tabs.qnt's fixed module (T431): right neighbour, else left; Rex alone
  ;; would focus the tab focused before.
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
        "the only tab closes, leaving none")
    (is (= [["session.focus_window" {:session_id "s" :window_id "w1"}]
            ["session.close_window" {:session_id "s" :window_id "w3"}]]
           (m/close-calls (assoc v :active "w3") {:window "w3"} [(first (:windows v)) (last (:windows v))]))
        "with w2 parked, focus goes past it to the tab the bar shows (W615)")))

(deftest a-closed-pane-is-never-streamed-again-nor-its-late-errors-echoed
  ;; o7535: Rex ends the closed pane's stream before the view without it
  ;; arrives; the stream asked again was refused as not_found and echoed.
  (let [v {:session "s" :active "w1" :revision 1
           :windows [{:id "w1" :blocks ["b1" "b2"] :tiles [{:block "b1"} {:block "b2"}] :focused "b2"}]}
        m0 (-> (m/new-model [{:label "t" :address nil}] {:all-panes true :parked #{}})
               (assoc-in [:servers 0 :view] v)
               (assoc :streams {"b1" :open "b2" :open}))
        [m outs] (m/apply-effect m0 [:rex/call "block.close" {:session_id "s" :block_id "b2"}])]
    (is (= #{"b2"} (:closed m)))
    (is (= [:close 0 #{"b2"}] (last (first outs))) "the close is tagged with what it ends")
    (is (= ["b1"] (m/streamed m (m/view m))))
    (let [[m2 outs2] (m/stream-closed m "b2")]
      (is (not-any? #(= "data.connect" (nth % 2 nil)) outs2) "no stream is asked for the closed pane")
      (is (= "" (:echo (first (m/rex-response m2 [:ticket 0 "b2"] {:error "block not found: b2 (not_found)"}))))
          "a late error about it is no news")
      (is (= "" (:echo (first (m/child-exited m2 "b2" -1)))) "nor its program's end by Rex's signal"))
    (testing "a view without it forgets it"
      (is (empty? (:closed (first (m/set-view m 0 (assoc v :revision 2 :windows [{:id "w1" :blocks ["b1"] :tiles [{:block "b1"}] :focused "b1"}])))))))
    (testing "a close Rex refuses shows the pane again"
      (let [[m3 outs3] (m/rex-response (first (m/stream-closed m "b2")) [:close 0 #{"b2"}] {:error "nope (bad_request)"})]
        (is (empty? (:closed m3)))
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
