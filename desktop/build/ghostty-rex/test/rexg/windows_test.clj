(ns rexg.windows-test
  "The windows mode's pure parts: which window shows which pane (rexg.slots),
  where Hyprland puts them (rexg.hypr), the relay's frames and the model's
  :all-panes streams."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [rexg.hypr :as hypr]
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
