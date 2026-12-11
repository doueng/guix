(ns brygga.revive-test
  "The client's revive after a Rex restart (brygga.model/revive, revive-again,
  revive-records) against a simulated restored pane. Rex resumes a program
  that reported OSC 7577 at its login shell's first prompt, in the shell's
  process group, so the pane can look like a bare shell for a while or for
  good. resume.qnt's noKilledResume says the same: the client never replaces
  a pane whose resumed program reported again, and it still turns a pane
  Rex left bare into fish or the startup tab's program. The second look comes
  at tick 3, after the program started, as revive-recheck-ms assumes."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.properties :as prop]
            [brygga.gens.revive :as gens]
            [brygga.model :as m]))

(def block "block:p")

(defn- model [shell]
  (-> (m/new-model [{:label "t" :address nil}]
                   {:startup {:label "main" :windows [{:label "varv" :command ["emacs-varv"]} {:label "shell"}]}})
      (assoc :shell "fish")
      (assoc-in [:servers 0 :view] {:session "session:a" :windows [{:id "w" :label "varv" :tiles [{:block block}] :focused block}] :active "w"})
      (assoc :restored-shell shell)))

(defn- running? [{:keys [kind start]} t] (and (= :resumed kind) (>= t start)))

(defn- process
  "What Rex's process method says of the pane at tick T."
  [{:keys [shows-shell] :as pane} t shell]
  (let [sh {:pid 5 :name shell :cwd "/home/u/proj"}]
    (if (and (running? pane t) (not shows-shell))
      {:child sh :foreground {:pid 9 :name "pi" :cwd "/home/u/proj"}}
      {:child sh :foreground sh})))

(defn- records [{:keys [reports] :as pane} t]
  {:records (if (and reports (running? pane t)) [{:program "pi" :chosen true :trusted true}] [])})

(defn- replaces? [outs] (some #(= "session.new_split" (nth % 2 nil)) outs))

(defn run-pane
  "The client's looks at PANE: [[tick what outs] ...]."
  [{:keys [window shell] :as pane}]
  (let [m0 (model shell)
        [m1 outs1] (m/revive m0 0 block window (process pane 0 shell) false)
        again (some #(when (= :after (first %)) (nth % 2)) outs1)]
    (if-not again
      [[0 :first outs1]]
      (let [[m2 [[_ _ _ _ tag2]]] (apply m/revive-again m1 (rest again))
            [m3 outs3] (m/rex-response m2 tag2 {:ok (records pane 3)})
            tag3 (some #(when (= :rex (first %)) (nth % 4)) outs3)]
        (cond-> [[0 :first outs1] [3 :records outs3]]
          tag3 (conj [3 :process (second (m/rex-response m3 tag3 {:ok (process pane 3 shell)}))]))))))

(defn check
  "What the client's looks at PANE break, [] when nothing: a replace at the
  first look, a resumed program that reported and was replaced, or a pane
  Rex left a bare bash that stays."
  [pane]
  (let [looks (run-pane pane)
        replaced (some (fn [[_ _ outs]] (replaces? outs)) looks)]
    (cond-> []
      (replaces? (nth (first looks) 2)) (conj [:replaced-at-first-look])
      (and (= :resumed (:kind pane)) (:reports pane) replaced) (conj [:killed-a-resumed-program])
      (and (= :bare (:kind pane)) (= "bash" (:shell pane)) (not replaced)) (conj [:bare-bash-kept]))))

(defn observe
  "PANE's looks as the harness sees them, and labels for the paths that matter."
  [pane]
  (let [looks (run-pane pane)]
    {:steps (for [[t what outs] looks] {:state [t what (boolean (replaces? outs))] :action (:kind pane)})
     :labels (set (concat
                   (when (some (fn [[_ what outs]] (and (= :records what) (empty? outs))) looks) [:kept-by-records])
                   (when (some (fn [[_ what outs]] (and (= :process what) (not (replaces? outs)))) looks) [:kept-by-process])
                   (when (some (fn [[_ _ outs]] (replaces? outs)) looks) [:replaced])
                   (when (and (= :resumed (:kind pane)) (not (:reports pane)) (some (fn [[_ _ outs]] (replaces? outs)) looks))
                     [:silent-program-replaced])))}))

(deftest a-startup-tab-left-in-skal-gets-its-command-back
  ;; skal reports itself (OSC 7577), so Rex resumes it, not bash: Rex names it
  ;; snabb, with argv0 skal (T274).
  (let [skal {:pid 5 :name "snabb" :argv0 "skal" :cwd "/home/u/proj"}
        m0 (assoc (model "bash") :shell "/x/bin/skal")
        revive #(second (m/revive m0 0 block % {:child skal :foreground skal} true))]
    (is (replaces? (revive "varv")) "the varv tab runs emacs-varv again")
    (is (not (replaces? (revive ""))) "any other pane keeps its skal")))

(deftest the-client-keeps-resumed-programs-and-revives-bare-shells
  (let [r (tc/quick-check 300 (prop/for-all [pane gens/gen-case] (empty? (check pane))) :seed 7577)]
    (is (:pass? r) (pr-str (:shrunk r)))))

(deftest a-passing-float-that-lost-its-program-closes-and-never-shows
  ;; T414: copy mode's float came back from a Rex restart as a bare skal, and
  ;; the windows mode gave it a window.
  (let [skal {:pid 5 :name "snabb" :argv0 "skal" :cwd "/home/u"}
        float "block:f"
        raw {:session_id "session:a" :label "main" :revision 1 :active_window_id "w"
             :windows [{:window_id "w" :label "shell" :focused_block_id block
                        :layers [{:kind "tiled" :layout {:block_id block} :blocks [{:block_id block :label "shell"}]}
                                 {:kind "floating" :layout {:block_id float :rect [0.02 0.04 0.96 0.92]}
                                  :blocks [{:block_id float :label (str m/float-prefix "rexmux-scrollback")}]}]}]}
        m0 (-> (m/new-model [{:label "t" :address nil}] {:shell "/x/bin/skal"})
               (assoc :all-panes true :parked #{} :revive-pending true))
        [m1 outs] (m/set-view m0 0 (m/view-of raw))
        closes? (fn [outs] (some #(and (= "block.close" (nth % 2 nil)) (= float (get-in % [3 :block_id]))) outs))]
    (is (some #(= [:revive 0 float ""] (nth % 4 nil)) outs) "the revive looks at the float")
    (is (= [block] (m/streamed m1 (m/view m1))) "the float shows no window while it is checked")
    (let [[m2 outs2] (m/revive m1 0 float "" {:child skal :foreground skal} false)]
      (is (= :after (ffirst outs2)) "a second look first")
      (let [[m3 outs3] (m/revive m2 0 float "" {:child skal :foreground skal} true)]
        (is (closes? outs3) "a float left a bare shell closes")
        (is (= [block] (m/streamed m3 (m/view m3))))))
    (testing "a float whose program runs stays and shows"
      (let [tern {:pid 9 :name "tern" :cwd "/home/u"}
            [m2 outs2] (m/revive m1 0 float "" {:child skal :foreground tern} false)]
        (is (not (closes? outs2)))
        (is (= #{block float} (set (m/streamed m2 (m/view m2)))))))
    (testing "a pane a person floated is no passing float"
      (let [raw (assoc-in raw [:windows 0 :layers 1 :blocks 0 :label] "shell")
            [_ outs] (m/set-view m0 0 (m/view-of raw))]
        (is (not-any? #(= [:revive 0 float ""] (nth % 4 nil)) outs))))))

(deftest a-tern-pair-pane-that-lost-its-tern-closes-and-is-not-replaced
  ;; T414, o7555: varv's pair pane (T415) came back from a Rex restart as a
  ;; bare shell, and revive-pane replaced it with a fresh skal at / tiled
  ;; beside the tab: an empty window the person never opened.
  (let [skal {:pid 5 :name "snabb" :argv0 "skal" :cwd "/"}
        bash {:pid 6 :name "bash" :cwd "/"}
        pair "block:pair"
        raw {:session_id "session:a" :label "main" :revision 1 :active_window_id "w"
             :windows [{:window_id "w" :label "shell" :focused_block_id block
                        :layers [{:kind "tiled"
                                  :layout {:split {:before {:block_id block} :after {:block_id pair}}}
                                  :blocks [{:block_id block :label "shell"}
                                           {:block_id pair :label (str "tern-pair:11:" block)}]}]}]}
        m0 (-> (m/new-model [{:label "t" :address nil}] {:shell "/x/bin/skal"})
               (assoc :all-panes true :parked #{} :revive-pending true))
        [m1 outs] (m/set-view m0 0 (m/view-of raw))
        closes? (fn [outs] (some #(and (= "block.close" (nth % 2 nil)) (= pair (get-in % [3 :block_id]))) outs))
        splits? (fn [outs] (some #(= "session.new_split" (nth % 2 nil)) outs))]
    (is (some #(= [:revive 0 pair ""] (nth % 4 nil)) outs) "the revive looks at the pair's pane")
    (is (= [block] (m/streamed m1 (m/view m1))) "the pair's pane shows no window while it is checked")
    (doseq [sh [skal bash]]
      (let [[m2 outs2] (m/revive m1 0 pair "" {:child sh :foreground sh} false)]
        (is (= :after (ffirst outs2)) "a second look first")
        (let [[m3 outs3] (m/revive m2 0 pair "" {:child sh :foreground sh} true)]
          (is (closes? outs3) (str "a pair's pane left a bare " (:name sh) " closes"))
          (is (not (splits? outs3)) "and no shell takes its place")
          (is (= [block] (m/streamed m3 (m/view m3)))))))
    (testing "a pair's pane whose Tern attached stays and shows"
      (let [tern {:pid 9 :name "tern" :cwd "/"}
            [m2 outs2] (m/revive m1 0 pair "" {:child skal :foreground tern} false)]
        (is (not (closes? outs2)))
        (is (= #{block pair} (set (m/streamed m2 (m/view m2)))))))))
