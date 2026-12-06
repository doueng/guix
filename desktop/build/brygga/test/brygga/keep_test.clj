(ns brygga.keep-test
  "Panes through a day and a reboot (T234). Every shell block the client
  makes is kept by Rex when its program exits (brygga.model/keep-open); the
  client closes a pane itself close-exited-ms after its program exits with a
  status (child-exited, close-exited). A reboot ends with one SIGTERM to
  every process, programs and client alike. Against a simulated Rex that
  saves whatever blocks remain:
  - a program a signal ended never closes its pane;
  - a pane whose program exits after the client is gone, or less than
    close-exited-ms before, is in Rex's final save;
  - a program that exits during the day, with the client up long enough,
    has its pane closed, so exited panes do not linger.
  restore.qnt models the same."
  (:require [clojure.test :refer [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.properties :as prop]
            [brygga.gens.keep :as gens]
            [brygga.model :as m]))

(defn- block [i] (str "block:" i))

(defn- with-view [model blocks]
  (assoc-in model [:servers 0 :view]
            {:session "session:a" :label "main" :revision 0 :active "w"
             :windows [{:id "w" :label "shell" :tiles (mapv (fn [b] {:block b}) (sort blocks))}]}))

(defn- step
  "Apply model function F to the simulated world W at time T: the outs'
  timers are queued and block.close removes the block from Rex."
  [w t f & args]
  (let [[model outs] (apply f (:model w) args)]
    (reduce (fn [w [kind a b & more :as o]]
              (case kind
                :after (update w :timers conj [(+ t a) b])
                :rex (if (= "block.close" b)
                       (update w :rex disj (:block_id (first more)))
                       w)
                w))
            (assoc w :model model)
            outs)))

(defn- sync-view [w]
  (update w :model #(-> (with-view % (:rex w))
                        (assoc-in [:servers 0 :procs] (zipmap (:rex w) (repeat {}))))))

(defn- fire
  "Run the client's timers due by T, if it is up."
  [w t]
  (let [due (sort-by first (filter #(<= (first %) t) (:timers w)))
        w (update w :timers #(remove (set due) %))]
    (if (:client-up w)
      (reduce (fn [w [at [kind & args]]]
                (sync-view (if (= :close-exited kind) (apply step w at m/close-exited args) w)))
              w due)
      w)))

(defn- exit!
  "Pane I's program ends with CODE at T. Rex keeps the block (keep-open);
  the client, when up, hears it as HEARD says."
  [w t i code heard]
  (let [b (block i)]
    (if (or (not ((:rex w) b)) ((:dead w) b))
      w
      (let [w (update w :dead conj b)]
        (if (:client-up w)
          (cond-> w
            (#{:stream :both} heard) (step t m/child-exited b code)
            (#{:event :both} heard) (step t m/proc-event 0 {:block_id b :name "child_exited" :payload {:exit_code code}})
            (= :process heard) (step t m/proc-answer 0 b "process" {:child nil :last_exit {:exit_code code}}))
          w)))))

(defn run-case
  "The world after CASE: {:rex blocks at the final save, :day-closed, ...}."
  [{:keys [panes day shutdown client-dies]}]
  (let [blocks (set (map block (range panes)))
        w0 (sync-view {:model (m/new-model [{:label "t" :address nil}]) :rex blocks :dead #{} :timers [] :client-up true})
        [w t exited] (reduce (fn [[w t exited] [kind a code heard]]
                               (case kind
                                 :tick (let [t (+ t a)] [(fire w t) t exited])
                                 :exit [(exit! w t a code heard) t (if ((:dead w) (block a)) exited (conj exited [(block a) code t]))]))
                             [w0 0 []] day)
        ;; Let the day's timers run out before the reboot.
        t (+ t 1000)
        w (fire w t)
        at-shutdown (:rex w)
        ;; The reboot: exits and the client's death, in time order.
        evs (sort-by first (concat [[client-dies :client-dies]]
                                   (for [[i [dt code heard]] (map-indexed vector shutdown)] [dt :exit i code heard])))
        w (reduce (fn [w [dt kind i code heard]]
                    (let [w (fire w (+ t dt))]
                      (case kind
                        :client-dies (assoc w :client-up false)
                        :exit (exit! w (+ t dt) i code heard))))
                  w evs)
        w (fire w (+ t 5000))]
    {:saved (:rex w) :at-shutdown at-shutdown :exited exited :t t}))

(defn check
  "What CASE breaks, [] when nothing."
  [{:keys [shutdown client-dies] :as c}]
  (let [{:keys [saved at-shutdown exited]} (run-case c)]
    (vec (concat
          (for [[b code] exited :when (and (neg? code) (not (saved b)))] [:signal-closed b])
          (for [[b code] exited :when (and (>= code 0) (saved b))] [:exited-pane-lingers b])
          (for [[i [dt code]] (map-indexed vector shutdown)
                :let [b (block i)]
                :when (and (at-shutdown b) (not (saved b))
                           (or (neg? code) (< client-dies (+ dt m/close-exited-ms))))]
            [:lost-at-reboot b])))))

(defn observe
  "CASE as the harness sees it, with labels for the paths that matter."
  [{:keys [shutdown client-dies] :as c}]
  (let [{:keys [saved at-shutdown exited]} (run-case c)]
    {:steps (for [[b code] exited] {:state [(boolean (saved b)) (neg? code)] :action :exit})
     :labels (set (concat
                   (when (some (fn [[_ code]] (neg? code)) exited) [:signal-during-day])
                   (when (some (fn [[_ code]] (>= code 0)) exited) [:closed-during-day])
                   (when (some (fn [[dt code]] (and (>= code 0) (>= client-dies (+ dt m/close-exited-ms)))) shutdown) [:client-outlived-a-program])
                   (when (some (fn [[dt]] (< client-dies dt)) shutdown) [:client-died-first])
                   (when (= at-shutdown saved) [:all-saved])))}))

(deftest panes-live-through-a-day-and-a-reboot
  (let [r (tc/quick-check 300 (prop/for-all [c gens/gen-case] (empty? (check c))) :seed 234)]
    (is (:pass? r) (pr-str (:shrunk r)))))

(defn- shell-blocks
  "Every shell block in PAYLOAD."
  [payload]
  (filter #(and (map? %) (= "com.superlogical.terminal.shell" (:flavor %))) (tree-seq coll? seq payload)))

(deftest every-pane-the-client-makes-outlives-its-program
  (let [model (-> (m/new-model [{:label "t" :address nil}]
                               {:startup {:label "main" :windows [{:label "shell"} {:label "pi" :command ["pi"]}]}})
                  (assoc :shell "fish")
                  (with-view ["block:1"]))
        kept? (fn [outs] (let [bs (mapcat #(shell-blocks (nth % 3)) (filter #(= :rex (first %)) outs))]
                           (and (seq bs) (every? #(= {:on_completion false} (get-in % [:options :exit])) bs))))]
    (testing "the startup session, a project session, an M-x split and a new tab from the sidecar"
      (is (kept? (second (m/rex-response (assoc-in model [:servers 0 :view] nil) [:sessions 0] {:ok {:sessions []}}))))
      (is (kept? (second (m/rex-response model [:project 0 "demo" "/tmp"] {:ok {:sessions []}}))))
      (is (kept? (second (m/apply-effect model [:rex/call "session.new_split"
                                                {:session_id "session:a" :direction "vertical"
                                                 :layout {:block {:flavor "com.superlogical.terminal.shell"}}}]))))
      (is (kept? (second (m/apply-effect model [:rex/call "session.new_window"
                                                {:session_id "session:a" :layout {:block {:flavor "com.superlogical.terminal.shell"}}}])))))
    (testing "a revive's replacement"
      (is (kept? (second (m/revive model 0 "block:1" "shell" {:child {:pid 5 :name "bash"} :foreground {:pid 5 :name "bash"}} true)))))
    (testing "a float still closes with its program"
      (let [[_ outs] (m/apply-effect model [:layer/float {:argv ["jjui"]}])]
        (is (= [{:on_completion true}] (map #(get-in % [:options :exit]) (mapcat #(shell-blocks (nth % 3)) outs))))))))

(deftest a-pane-whose-program-exited-unseen-closes-when-the-client-looks
  (let [model (-> (m/new-model [{:label "t" :address nil}]) (with-view ["block:1"]) (assoc-in [:servers 0 :procs] {"block:1" {}}))
        [m1 outs] (m/proc-answer model 0 "block:1" "process" {:child nil :last_exit {:exit_code 0}})]
    (is (= [[:after m/close-exited-ms [:close-exited 0 "block:1"]]] (filterv #(= :after (first %)) outs)))
    (is (= ["block.close" "block:1"] ((juxt #(nth % 2) #(:block_id (nth % 3))) (first (second (m/close-exited m1 0 "block:1"))))))
    (is (empty? (second (m/close-exited (with-view m1 []) 0 "block:1"))) "a pane already gone is not closed again")))

(deftest missing-startup-tabs-come-back-in-their-place
  (let [model (-> (m/new-model [{:label "t" :address nil}]
                               {:startup {:label "main" :cwd "/home/u" :windows [{:label "shell"} {:label "varv" :command ["emacs-varv"]}
                                                                                 {:label "pi" :command ["pi"]} {:label "jjui" :command ["jjui"]}]}})
                  (assoc :shell "fish"))
        v {:session "session:a" :label "main" :windows [{:id "w1" :label "renamed" :block-labels #{"shell"}} {:id "w3" :label "pi"}]}
        outs (m/refill-startup model 0 v)]
    (is (= ["varv" "jjui"] (map #(:window_label (nth % 3)) outs)) "a renamed tab keeps its block's label")
    (is (= [[:refilled 0 "w3"] [:refilled 0 nil]] (map #(nth % 4) outs)) "varv goes before pi, jjui at the end")
    (is (= {:shell "fish" :command ["emacs-varv"] :cwd "/home/u" :exit {:on_completion false}}
           (get-in (nth (first outs) 3) [:layout :block :options])))
    (is (false? (:focus (nth (first outs) 3))))
    (is (empty? (m/refill-startup model 0 (assoc v :label "demo"))) "another session is left as it is")
    (let [m (with-view model ["block:1"])
          [_ [[_ _ method payload]]] (m/rex-response (assoc-in m [:servers 0 :view :session] "session:a") [:refilled 0 "w3"] {:ok {:window_id "w9"}})]
      (is (= ["session.move_window" "w9" "w3"] [method (:window_id payload) (:before_window_id payload)])))))
