(ns brygga.tabs-mbt
  "Model-based tests of Rex's tabs (T431) against tabs.qnt's fixed module
  (desktop/build/brygga/verify/quint). quint run --mbt writes random traces;
  each step runs the person's command the way a key does, through the
  sidecar's real registry (rexmux.commands, filled from context as M-x
  fills it) and a throwaway Rex server's API, and then reads the state back
  the way the person sees it: brygga's view of the session (brygga.model)
  and its tab bar, both the windows mode's (segel's tab group: a window per
  pane, titled by brygga.windows/window-title) and the one-window client's
  (brygga.screen, row 0). ABSTRACT maps that to tabs.qnt's variables, and
  every step's two states must agree. A tab closed by something other than
  its own key (a program ending, the phone) is session.close_window from
  outside.

  snabb verify:tabs [--traces N] [--steps N] [--seed S] runs it, after the
  saved traces in test/brygga/traces/ (the regressions); --trace FILE
  replays only that one."
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]
            [brygga.model :as m]
            [brygga.rex :as rex]
            [brygga.ws :as ws]
            [brygga.screen :as screen]
            [brygga.windows :as windows]
            [clojure.edn :as edn]
            [pbt.mbt :as mbt]
            [quint.core :as quint]
            [rexmux.engine :as engine]
            [rexmux.registry :as reg]
            [rexmux.testserver :as ts]))

(def spec (str (fs/path (fs/parent *file*) ".." ".." "verify" "quint" "tabs.qnt")))

;; ---- Rex ----

(defn connect
  "S with a control connection, brygga's own (brygga.rex), that CALL uses."
  [s]
  (let [waiting (atom {})
        c (rex/connect! (rex/socket-path (:address s)) "tabs-mbt"
                        ;; Under the lock CALL holds while it sends, so no answer comes
                        ;; before its promise is there.
                        (fn [[k id r]] (when (= :response k) (some-> (locking waiting (get @waiting id)) (deliver r)))))]
    (assoc s :conn c :waiting waiting)))

(defn call
  "Rex METHOD with PARAMS on server S, through its connection: the result,
  or {:error text}."
  [{:keys [conn waiting]} method params]
  (let [p (promise)
        id (locking waiting
             (let [id ((:send! conn) method params)] (swap! waiting assoc id p) id))
        r (deref p 10000 {:error (str method " timed out")})]
    (swap! waiting dissoc id)
    (if (contains? r :ok) (:ok r) r)))

(defn registry
  "The sidecar's registry over S's help document, as the sidecar builds it."
  [s]
  (:registry (engine/build-registry (json/parse-string (:out (ts/rex! s "api" "list" "--json")) true) {})))

;; ---- what the person sees ----

(defn- row-text [spans row w]
  (let [cells (char-array (repeat w \space))]
    (doseq [{r :row c :col t :text f :flags} spans :when (and (= r row) (not= 128 f))
            [i ch] (map-indexed vector t) :when (< (+ c i) w)]
      (aset cells (+ c i) ch))
    (String. cells)))

(defn tab-bar
  "Row 0 of the one-window client for model M: [{:number :name :active}] in
  order, from the text after the session's name."
  [m]
  (let [row (row-text (:spans (screen/render m 300 30 {})) 0 300)
        tabs (second (str/split row #"│" 2))]
    (vec (for [[_ act n nm] (re-seq #"(\[)?(\d+)(?: ([^\]\s]+))?\]?" (str tabs))]
           {:number (parse-long n) :name (str nm) :active (some? act)}))))

(defn segel-bar
  "The windows mode's tab bar for model M: segel's tab group shows a window
  for each pane the hub streams (brygga.model/streamed), titled by
  window-title; a tab's entry is the title that starts
  with its number. [{:window :number :name}] in Rex's order."
  [m]
  (let [v (m/view m)
        shown (set (m/streamed m v))]
    (vec (for [w (:windows v)
               b (map :block (:tiles w)) :when (shown b)
               :let [[_ n nm] (re-matches #"(\d+) ?(.*)" (str (windows/window-title m b)))]
               :when n]
           {:window (:id w) :number (parse-long n) :name nm}))))

(defn abstract
  "tabs.qnt's variables for world W: IDS maps the model's ids to Rex's
  windows; a window Rex shows that no id names is :unknown. :screen is the
  one-window client's bar."
  [{:keys [m ids]}]
  (let [v (m/view m)
        back (into {} (map (fn [[k w]] [w k])) ids)
        id-of #(get back % :unknown)
        bar (segel-bar m)
        tabs (mapv (comp id-of :id) (:windows v))
        s (tab-bar m)]
    {:tabs tabs
     :active (if (:active v) (id-of (:active v)) 0)
     :bar (mapv (comp id-of :window) bar)
     :numbers (mapv :number bar)
     :label (into {} (map (fn [{:keys [window name]}] [(id-of window) name])) bar)
     :panes (into {} (map (fn [id w] [id (count (:tiles w))]) tabs (:windows v)))
     :screen {:numbers (mapv :number s)
              :active (some #(when (:active %) (get tabs (dec (:number %)) :unknown)) s)}}))

(defn expected
  "The same from a tabs.qnt state: the bar is every tab, numbered 1..n."
  [{:keys [tabs active label panes]}]
  (let [numbers (vec (range 1 (inc (count tabs))))]
    {:tabs tabs :active active
     :bar tabs
     :numbers numbers
     :label (into {} (for [t tabs] [t (get label t)]))
     :panes (into {} (for [t tabs] [t (get panes t)]))
     :screen {:numbers numbers :active (when (seq tabs) active)}}))

;; ---- the driver ----

(defn refresh
  "W with brygga's view of the session as Rex has it now, taken in as the
  hub takes a view (brygga.model/set-view); the calls it would make are
  dropped."
  [{:keys [s sid] :as w}]
  (let [v (m/view-of (call s "session.view" {:session_id sid}))]
    (update w :m #(first (m/set-view % 0 v)))))

(defn run-command
  "W after the person runs command ID with ARGS: the sidecar's effects, each
  applied by brygga (brygga.model/apply-effect) and the Rex calls that makes
  run in turn. :refused holds an error the registry or Rex gave."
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
  "W after tabs.qnt's action NAME with PICKS, and ID, the id the model gave
  a new tab."
  [w name picks new-id]
  (let [w (dissoc w :refused :predicted)
        v (m/view (:m w))
        {:keys [active]} (abstract w)]
    (case name
      "newTab" (let [w2 (run-command w :tab/new {})]
                 (assoc-in w2 [:ids new-id] (new-window v (m/view (:m w2)))))
      "closeTab" (if (= (:t picks) active)
                   (run-command w :tab/close {})
                   ;; Closed from elsewhere: its program ended, or the phone closed it.
                   (do (call (:s w) "session.close_window" {:session_id (:sid w) :window_id (get-in w [:ids (:t picks)])})
                       (refresh w)))
      "split" (run-command w :pane/split-right {})
      "closePane" (run-command w :pane/close {})
      "nextTab" (run-command w :tab/next {})
      "previousTab" (run-command w :tab/previous {})
      "selectTab" (let [action (str "mx.tab.select_" (:n picks))
                        ;; What the windows hub shows before Rex answers (T421).
                        predicted (:active (m/view (m/select-tab-now (:m w) action)))]
                    (assoc (run-command w (keyword "tab" (str "select-" (:n picks))) {}) :predicted predicted))
      "move" (run-command w (if (neg? (:d picks)) :tab/move-left :tab/move-right) {})
      "rename" (run-command w :tab/rename {:label (:l picks)})
      "focusElsewhere" (do (call (:s w) "session.focus_window" {:session_id (:sid w) :window_id (get-in w [:ids (:t picks)])})
                           (refresh w)))))

(defn world
  "A new session on S with one tab, as tabs.qnt's init."
  [s registry]
  (let [sid (:session_id (call s "session.create" {:label (str "mbt-" (random-uuid))
                                                    :initial_windows [{:layout (:layout reg/arg-defaults)}]}))
        ;; session.view answers a connection attached to the session.
        _ (call s "session.attach" {:session_id sid})
        ;; The windows mode's model, as the hub makes it.
        w (refresh {:s s :sid sid :registry registry :m (m/new-model [{:label "local"}] {:all-panes true :env {}}) :ids {}})]
    (assoc w :ids {1 (:id (first (:windows (m/view (:m w)))))})))

(defn replay-trace
  "Follow STATES, a quint run --mbt trace of tabs.qnt's fixed module, on a
  new session of server S. Returns nil when every state agrees, else the
  first step where they differ: {:step :action :quint :real}."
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
              (and (:predicted w2) (not= (:predicted w2) (get-in w2 [:ids (:active st)])))
              {:step i :action a :trace done :problem :prediction-differs :quint (expected st) :real real}
              :else (recur w2 st more (inc i) done)))))
      (finally (call s "session.destroy" {:session_id (:sid w0)})))))

(defn saved-trace
  "A trace saved as EDN (test/brygga/traces/): tabs.qnt states with their
  :action and :picks, as pbt.mbt reads a quint run --mbt trace."
  [file]
  (edn/read-string (slurp (str file))))

(def traces-dir (str (fs/path (fs/parent *file*) "traces")))

(defn check
  "Replay the saved traces (traces-dir, the regressions) and N random ones of
  up to STEPS steps from SEED against a throwaway Rex server, or with TRACE
  only the one saved there. Returns {:traces :steps :actions :divergences}."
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
  "tabs.qnt's invariants, which verify:tabs-symbolic checks with Apalache."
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
