(ns brygga.tabs-mbt
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]
            [brygga.model :as m]
            [brygga.rex :as rex]
            [brygga.ws :as ws]
            [brygga.windows :as windows]
            [clojure.edn :as edn]
            [pbt.mbt :as mbt]
            [quint.core :as quint]
            [rexmux.engine :as engine]
            [rexmux.registry :as reg]
            [rexmux.testserver :as ts]))

(def spec (str (fs/path (fs/parent *file*) ".." ".." "verify" "quint" "tabs.qnt")))

(defn connect
  [s]
  (let [waiting (atom {})
        c (rex/connect! (rex/socket-path (:address s)) "tabs-mbt"
                        (fn [[k id r]] (when (= :response k) (some-> (locking waiting (get @waiting id)) (deliver r)))))]
    (assoc s :conn c :waiting waiting)))

(defn call
  [{:keys [conn waiting]} method params]
  (let [p (promise)
        id (locking waiting
             (let [id ((:send! conn) method params)] (swap! waiting assoc id p) id))
        r (deref p 10000 {:error (str method " timed out")})]
    (swap! waiting dissoc id)
    (if (contains? r :ok) (:ok r) r)))

(defn registry
  [s]
  (:registry (engine/build-registry (json/parse-string (:out (ts/rex! s "api" "list" "--json")) true) {})))

(defn segel-bar
  [m]
  (let [v (m/view m)
        shown (set (m/streamed m v))]
    (vec (for [w (:windows v)
               b (map :block (:tiles w)) :when (shown b)
               :let [[_ n nm] (re-matches #"(\d+) ?(.*)" (str (windows/window-title m b)))]
               :when n]
           {:window (:id w) :number (parse-long n) :name nm}))))

(defn abstract
  [{:keys [m ids]}]
  (let [v (m/view m)
        back (into {} (map (fn [[k w]] [w k])) ids)
        id-of #(get back % :unknown)
        bar (segel-bar m)
        tabs (mapv (comp id-of :id) (:windows v))]
    {:tabs tabs
     :active (if (:active v) (id-of (:active v)) 0)
     :bar (mapv (comp id-of :window) bar)
     :numbers (mapv :number bar)
     :label (into {} (map (fn [{:keys [window name]}] [(id-of window) name])) bar)
     :panes (into {} (map (fn [id w] [id (count (:tiles w))]) tabs (:windows v)))}))

(defn expected
  [{:keys [tabs active label panes]}]
  (let [numbers (vec (range 1 (inc (count tabs))))]
    {:tabs tabs :active active
     :bar tabs
     :numbers numbers
     :label (into {} (for [t tabs] [t (get label t)]))
     :panes (into {} (for [t tabs] [t (get panes t)]))}))

(defn refresh
  [{:keys [s sid] :as w}]
  (let [v (m/view-of (call s "session.view" {:session_id sid}))]
    (update w :m #(first (m/set-view % 0 v)))))

(defn run-command
  [{:keys [s registry m] :as w} id args]
  (let [res (reg/invoke registry (m/context m) id args)]
    (if-let [e (or (:error res) (when (:prompt res) (str "asks for " (mapv :name (:prompt res)))))]
      (assoc w :refused [id e])
      (reduce (fn [w effect]
                (let [[m2 outs] (m/apply-effect (:m w) effect)]
                  (reduce (fn [w [kind _ method params]]
                            (if (= :rex kind)
                              (let [r (call s method params)]
                                (cond-> (refresh w) (:error r) (assoc :refused [id method (:error r)])))
                              w))
                          (assoc w :m m2) outs)))
              w (:effects res)))))

(defn- new-window [old new] (first (remove (set (map :id (:windows old))) (map :id (:windows new)))))

(defn step
  [w name picks new-id]
  (let [w (dissoc w :refused :predicted)
        v (m/view (:m w))
        {:keys [active]} (abstract w)]
    (case name
      "newTab" (let [w2 (run-command w :tab/new {})]
                 (assoc-in w2 [:ids new-id] (new-window v (m/view (:m w2)))))
      "closeTab" (if (= (:t picks) active)
                   (run-command w :tab/close {})
                   (do (call (:s w) "session.close_window" {:session_id (:sid w) :window_id (get-in w [:ids (:t picks)])})
                       (refresh w)))
      "split" (run-command w (if (even? (count (:tiles (m/active-window v)))) :pane/split-right :pane/split-down) {})
      "closePane" (run-command w :pane/close {})
      "nextTab" (run-command w :tab/next {})
      "previousTab" (run-command w :tab/previous {})
      "selectTab" (let [action (str "mx.tab.select_" (:n picks))
                        predicted (:active (m/view (m/select-tab-now (:m w) action)))]
                    (assoc (run-command w (keyword "tab" (str "select-" (:n picks))) {}) :predicted predicted))
      "move" (run-command w (if (neg? (:d picks)) :tab/move-left :tab/move-right) {})
      "rename" (run-command w :tab/rename {:label (:l picks)})
      "focusElsewhere" (do (call (:s w) "session.focus_window" {:session_id (:sid w) :window_id (get-in w [:ids (:t picks)])})
                           (refresh w)))))

(defn world
  [s registry]
  (let [sid (:session_id (call s "session.create" {:label (str "mbt-" (random-uuid))
                                                    :initial_windows [{:layout (:layout reg/arg-defaults)}]}))
        _ (call s "session.attach" {:session_id sid})
        w (refresh {:s s :sid sid :registry registry :m (m/new-model [{:label "local"}] {:all-panes true :env {}}) :ids {}})]
    (assoc w :ids {1 (:id (first (:windows (m/view (:m w)))))})))

(defn replay-trace
  [s registry states]
  (let [w0 (world s registry)]
    (try
      (loop [w w0 prev (first states) [st & more] (rest states) i 1 done [[:init]]]
        (cond
          (not= (expected (first states)) (abstract w0))
          {:step 0 :action [:init] :quint (expected (first states)) :real (abstract w0)}
          (not st) nil
          :else
          (let [new-id (first (remove (set (:tabs prev)) (:tabs st)))
                a [(:action st) (:picks st)]
                w2 (step w (:action st) (:picks st) new-id)
                real (abstract w2)
                done (conj done a)]
            (cond
              (:refused w2) {:step i :action a :trace done :problem :refused :refused (:refused w2) :quint (expected st) :real real}
              (not= (expected st) real) {:step i :action a :trace done :problem :states-differ :quint (expected st) :real real}
              (and (contains? w2 :predicted) (not= (:predicted w2) (get-in w2 [:ids (:active st)])))
              {:step i :action a :trace done :problem :prediction-differs :quint (expected st) :real real}
              :else (recur w2 st more (inc i) done)))))
      (finally (call s "session.destroy" {:session_id (:sid w0)})))))

(defn saved-trace
  [file]
  (edn/read-string (slurp (str file))))

(def traces-dir (str (fs/path (fs/parent *file*) "traces")))

(defn check
  [{:keys [traces steps seed trace] :or {traces 20 steps 25 seed 1}}]
  (let [s (connect (ts/start! {}))]
    (try
      (let [reg (registry s)
            ts* (if trace
                  [(saved-trace trace)]
                  (into (mapv saved-trace (sort (map str (fs/glob traces-dir "tabs-*.edn"))))
                        (mbt/traces spec "fixed" traces :max-steps steps :seed seed)))
            ds (vec (keep-indexed (fn [i t] (some-> (replay-trace s reg t) (assoc :trace-no i))) ts*))]
        {:traces (count ts*) :steps (reduce + (map (comp dec count) ts*))
         :actions (into (sorted-map) (frequencies (keep :action (mapcat rest ts*))))
         :divergences ds})
      (finally (some-> (:conn s) :ws ws/close!) (ts/stop! s)))))

(def invariants
  ["typeOK" "focusValid" "distinct" "panesValid" "recentValid" "numbersReach"])

(defn symbolic-main [& args]
  (let [steps (or (some-> (second (drop-while #(not= "--steps" %) args)) parse-long) 3)
        {:keys [ok? out]} (quint/verify spec {:main "fixed" :invariant (str/join " and " invariants) :max-steps steps})]
    (println (str "quint verify tabs.qnt fixed, " steps " steps: " (if ok? "no violation" "VIOLATION")))
    (when-not ok? (println out) (System/exit 1))))

(defn -main [& args]
  (let [opts (merge {:traces 20 :steps 30} (into {} (for [[k v] (partition 2 args)]
                                                      [(keyword (subs k 2)) (if (= "--trace" k) v (parse-long v))])))
        {:keys [traces steps actions divergences]} (check opts)]
    (println (str "tabs.qnt against Rex: " traces " traces, " steps " steps " actions))
    (doseq [d (take 3 divergences)]
      (println "DIVERGES" (pr-str (select-keys d [:trace-no :step :action :problem :refused])))
      (println "  trace:" (pr-str (:trace d)))
      (println "  quint:" (pr-str (:quint d)))
      (println "  real: " (pr-str (:real d))))
    (if (seq divergences)
      (do (println (count divergences) "of" traces "traces diverge") (System/exit 1))
      (println "every state agrees"))))
