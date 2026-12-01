(ns riverwm.policy-test
  (:require [clojure.test :refer [deftest is testing run-tests]]
            [riverwm.policy :as p]))

(def config {:gaps {:inner 5 :outer 9}
             :rules [{:app-id-re "^google-chrome$" :workspace 2}]})

(defn feed [state & events] (reduce p/event state events))

(defn open [state w app]
  (feed state [0 "river_window_manager_v1" "window" [w]] [w "river_window_v1" "app_id" [app]]))

(defn base []
  (-> (p/initial-state config)
      (feed [0 "river_window_manager_v1" "seat" [50]]
            [0 "river_window_manager_v1" "output" [60]]
            [60 "river_output_v1" "dimensions" [1600 1000]])))

(defn managed [state] (first (p/manage state)))

(deftest chords
  (is (= {:keysym 0xff0d :modifiers 65} (p/parse-chord "Super+Shift+Return")))
  (is (= {:keysym (int \u) :modifiers 64} (p/parse-chord "Super+U")))
  (is (thrown? Exception (p/parse-chord "Hyper+U"))))

(deftest tiling
  (is (= [[9 9 1582 982]] (p/tiles 1 [0 0 1600 1000] {:inner 5 :outer 9})))
  (testing "master and stack fill the output with the configured gaps"
    (let [[m a b] (p/tiles 3 [0 0 1600 1000] {:inner 5 :outer 9})]
      (is (= [9 9] (take 2 m)))
      (is (= (+ 9 (nth m 2) 5) (first a)))
      (is (= 1591 (+ (first a) (nth a 2))))
      (is (= (+ (second a) (nth a 3) 5) (second b))))))

(deftest new-windows
  (let [[s reqs effs] (p/manage (-> (base) (open 1 "ghostty") (open 2 "ghostty")))]
    (testing "the newest window is master and has focus"
      (is (= [2 1] (:order s)))
      (is (= 2 (p/focused s)))
      (is (some #{[:seat "focus_window" 2]} reqs)))
    (testing "each new window is asked to drop its own decorations, sized and shown"
      (is (= #{1 2} (set (for [[w r] reqs :when (= r "use_ssd")] w))))
      (is (= 2 (count (filter #(= "propose_dimensions" (second %)) reqs))))
      (is (= #{1 2} (set (for [[w r] reqs :when (= r "show")] w)))))
    (is (= [[:focused-app "ghostty"]] effs))
    (testing "a second manage with nothing new asks for nothing but focus"
      (let [[_ reqs2 effs2] (p/manage s)]
        (is (= [[:seat "focus_window" 2]] reqs2))
        (is (empty? effs2))))))

(deftest rules-and-workspaces
  (let [s (managed (-> (base) (open 1 "ghostty") (open 2 "google-chrome")))]
    (is (= 2 (get-in s [:windows 2 :ws])) "Chrome's rule sends it to workspace 2")
    (is (= 1 (p/focused s)) "workspace 1 keeps its own window focused")
    (is (false? (get-in s [:windows 2 :visible?])))
    (let [[s2 reqs] (p/manage (update s :pending conj [:workspace 2]))]
      (is (= 2 (:ws s2)))
      (is (= #{[1 "hide"] [2 "show"]} (set (filter #(#{"hide" "show"} (second %)) reqs))))
      (is (some #{[:seat "focus_window" 2]} reqs)))))

(deftest bindings
  (let [s (-> (managed (open (base) 1 "ghostty"))
              (assoc :bindings {70 {:action [:spawn "palette"]} 71 {:action [:close]}}))
        [_ reqs effs] (p/manage (feed s [70 "river_xkb_binding_v1" "pressed" []]))]
    (is (= [[:spawn "palette"]] effs))
    (is (not-any? #(= "close" (second %)) reqs))
    (let [[_ reqs] (p/manage (feed s [71 "river_xkb_binding_v1" "pressed" []]))]
      (is (some #{[1 "close"]} reqs)))))

(deftest mux-tab
  (let [cfg (assoc config :mux {:app-id "rex" :select "select %d" :start "start-rex"})
        s0 (managed (-> (p/initial-state cfg) (feed [0 "river_window_manager_v1" "seat" [50]])))]
    (is (= [[:spawn "start-rex"]] (last (p/apply-action s0 [:mux-tab 2]))) "no Rex window: start one")
    (let [s (managed (-> s0 (open 1 "rex") (open 2 "google-chrome")))
          s (managed (update s :pending conj [:workspace 2]))]
      (is (= 2 (p/focused s)))
      (let [[s2 _ effs] (p/apply-action s [:mux-tab 3])]
        (is (= [1 1] [(:ws s2) (p/focused s2)]) "elsewhere: go to the Rex window")
        (is (empty? effs))
        (is (= [[:spawn "select 3"]] (last (p/apply-action s2 [:mux-tab 3]))) "focused: pick the tab")))))

(deftest closing
  (let [s (managed (-> (base) (open 1 "a") (open 2 "b") (open 3 "c")))
        s2 (managed (feed s [3 "river_window_v1" "closed" []]))]
    (is (= [2 1] (:order s2)))
    (is (= 2 (p/focused s2)) "focus falls to the next window on the workspace")))

(deftest fullscreen
  (let [s (managed (open (base) 1 "mpv"))
        [s2 reqs] (p/manage (feed s [1 "river_window_v1" "fullscreen_requested" [60]]))]
    (is (get-in s2 [:windows 1 :fullscreen?]))
    (is (some #{[1 "fullscreen" 60]} reqs))
    (is (some #{[1 "inform_fullscreen"]} reqs))))

(deftest render-positions
  (let [s (-> (managed (-> (base) (open 1 "a") (open 2 "b")))
              (assoc-in [:windows 1 :node] 11) (assoc-in [:windows 2 :node] 12))]
    (is (= #{[12 "set_position" 9 9] [11 "set_position" 802 9]} (set (p/render s))))))

(deftest rex-comes-back-where-it-was-moved
  (let [cfg (assoc config :remember {:app-id-re "^dev\\.engstrand\\.Rex(Pane)?$"})
        start #(-> (p/initial-state cfg %)
                   (feed [0 "river_window_manager_v1" "seat" [50]]))
        ;; Rex on workspace 1, moved to 3 (Super+Shift+3).
        s (managed (open (start nil) 1 "dev.engstrand.RexPane"))
        [s2 _ effs] (p/manage (update s :pending conj [:move-to 3]))]
    (is (= 3 (:remembered s2)))
    (is (some #{[:remember 3]} effs) "main writes it down for the next start")
    (testing "a restart: Rex's new windows open on 3 while the person stays on 1, focused where they were"
      (let [s3 (managed (-> (start 3) (open 7 "google-chrome-other") (open 8 "dev.engstrand.RexPane")))]
        (is (= 3 (get-in s3 [:windows 8 :ws])))
        (is (= 1 (:ws s3)))
        (is (= 7 (p/focused s3)))))
    (testing "other windows still open on the shown workspace"
      (is (= 1 (get-in (managed (open (start 3) 9 "foot")) [:windows 9 :ws]))))))

(defn -main [& _]
  (let [{:keys [fail error]} (run-tests 'riverwm.policy-test)]
    (System/exit (if (zero? (+ fail error)) 0 1))))
