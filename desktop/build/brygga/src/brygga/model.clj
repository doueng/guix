(ns brygga.model
  (:require [clojure.string :as str]
            [brygga.hints :as hints]
            [brygga.keys :as keys]
            [brygga.names :as names]))

(defn- leaves [node floating]
  (cond (nil? node) []
        (:block_id node) [{:block (:block_id node) :rect (vec (or (:rect node) [0 0 1 1])) :floating floating}]
        (:split node) (into (leaves (get-in node [:split :before]) floating)
                            (leaves (get-in node [:split :after]) floating))
        :else []))

(defn view-of
  [v]
  (let [v (or (:view v) v)]
    {:session (str (:session_id v)) :label (str (:label v)) :revision (or (:revision v) 0)
     :active (:active_window_id v)
     :labels (into {} (for [w (:windows v) l (:layers w) b (:blocks l) :when (:block_id b)] [(:block_id b) (:label b)]))
     :windows (vec (for [w (:windows v)]
                     {:id (str (:window_id w)) :label (str (:label w))
                      :block-labels (set (keep :label (mapcat :blocks (:layers w))))
                      :blocks (vec (keep :block_id (mapcat :blocks (:layers w))))
                      :focused (:focused_block_id w) :zoomed (:zoomed_block_id w)
                      :layout (some #(when (= "tiled" (:kind %)) (:layout %)) (:layers w))
                      :tiles (vec (mapcat #(when-not (= "minimized" (:state %))
                                             (leaves (:layout %) (not= "tiled" (:kind %))))
                                          (:layers w)))}))}))

(def float-prefix
  "float:")

(defn passing-float?
  [v block]
  (str/starts-with? (str (get-in v [:labels block])) float-prefix))

(def pair-prefix
  "tern-pair:")

(defn pair-label
  [label]
  (when-let [[_ rows owner] (re-find #"^tern-pair:(\d+):(.+)$" (str label))]
    {:rows (parse-long rows) :owner owner}))

(defn pair-blocks
  [v block]
  (into #{block}
        (for [[b l] (:labels v)
              :let [{:keys [owner]} (pair-label l)]
              :when owner
              x [b owner]
              :when (or (= block b) (= block owner))]
          x)))

(defn hint-panes
  [v block]
  (vec (sort-by (fn [b] [(boolean (pair-label (get-in v [:labels b]))) (str b)]) (pair-blocks v block))))

(defn active-window [view]
  (or (some #(when (= (:id %) (:active view)) %) (:windows view)) (first (:windows view))))

(defn visible
  [view]
  (when-let [w (active-window view)]
    (if-let [z (:zoomed w)] [{:block z :rect [0 0 1 1] :floating false}] (:tiles w))))

(defn resize-request
  [layout block direction delta]
  (when-let [[orient sign] ({"left" ["horizontal" -1] "right" ["horizontal" 1]
                             "up" ["vertical" -1] "down" ["vertical" 1]} direction)]
    (letfn [(contains [n] (or (= block (:block_id n))
                              (and (:split n) (or (contains (get-in n [:split :before])) (contains (get-in n [:split :after]))))))
            (first-leaf [n] (or (:block_id n) (some-> (get-in n [:split :before]) first-leaf)))
            (find [n best] (if-let [sp (:split n)]
                             (let [best (if (= orient (:direction sp)) sp best)]
                               (or (some #(when (contains (get sp %)) (find (get sp %) best)) [:before :after]) best))
                             best))]
      (when (and (contains layout) (not (nil? layout)))
        (when-let [sp (find layout nil)]
          (let [b (first-leaf (:before sp)) a (first-leaf (:after sp))]
            (when (and b a)
              {:direction orient :before_block_id b :after_block_id a
               :ratio (-> (+ (or (:ratio sp) 0.5) (* sign delta)) (max 0.1) (min 0.9))})))))))

(defn new-model
  [servers & [opts]]
  (merge {:servers (mapv #(assoc % :client-id "" :view nil :sessions []) servers)
          :current 0 :catalogue [] :bindings [] :keymap-layer nil :keymap-actions nil
          :minibuffer nil :echo "" :agents [] :attention []
          :streams {} :blocks {} :engine-up false :hints nil
          :previous-session nil :revive-pending false :focus-first-pending false
          :next-id 0 :pending {} :invoked {} :last-ctx nil}
         opts))

(defn server [m] (get-in m [:servers (:current m)]))
(defn view [m] (:view (server m)))
(defn session-id [m] (:session (view m)))
(defn focused-block [m] (some-> (view m) active-window :focused))

(declare procs)

(defn home [m info] (or (:home info) (get-in m [:env "HOME"])))

(defn pane-info
  [m block]
  (when-let [info (get (procs m) block)]
    (if-let [app (some #(when (= block (:block %)) (:app %)) (:agents m))]
      (assoc info :app app)
      info)))

(defn tab-label
  [m win]
  (let [info (pane-info m (or (:focused win) (:block (first (:tiles win)))))]
    (names/tab-name win info (home m info) (get-in m [:startup :windows]))))

(defn pane-title
  [m block]
  (when-let [info (pane-info m block)]
    (names/pane-title info (home m info))))

(defn session-label
  [m]
  (when-let [v (view m)]
    (names/session-name (:session v) (:label v) (:sessions (server m)))))

(def editors
  #{"tern" "emacs" "vim" "nvim" "vi" "nano" "hx" "kak" "micro"})

(defn window-blocks [w] (distinct (concat (:blocks w) (map :block (:tiles w)))))

(defn live-work
  [m w]
  (vec (distinct (for [b (window-blocks w)
                       :let [agent (some #(when (= b (:block %)) %) (:agents m))
                             fg (get-in (procs m) [b :fg :name])]
                       x [(when (#{"working" "blocked"} (:state agent))
                            (str (or (not-empty (:app agent)) "agent") " (" (:state agent) ")"))
                          (when (contains? editors fg) fg)]
                       :when x]
                   x))))

(defn context [m]
  (let [v (view m) w (some-> v active-window) ws (some-> v :windows vec)]
    (cond-> {:server (:label (server m))}
      v (assoc :session-id (:session v) :window-ids (mapv :id ws) :window-labels (mapv #(str (tab-label m %)) ws))
      w (assoc :window-id (:id w) :window-live (live-work m w))
      (and w (:focused w)) (assoc :block-id (:focused w))
      (seq (:client-id (server m))) (assoc :client-id (:client-id (server m))))))

(defn with-options
  [v opts]
  (cond
    (map? v) (let [v (if (and (= "com.superlogical.terminal.shell" (:flavor v)) (seq opts))
                       (update v :options #(merge opts (or % {})))
                       v)]
               (into {} (map (fn [[k x]] [k (with-options x opts)])) v))
    (sequential? v) (mapv #(with-options % opts) v)
    :else v))

;; Rex drops blocks whose process exits before reboot SIGTERM save unless exit.on_completion is false.
(def keep-open
  {:on_completion false})

(defn block-options [m] (cond-> {:exit keep-open} (:shell m) (assoc :shell (:shell m))))

(defn- rex [m method payload tag]
  [:rex (:current m) method (with-options payload (block-options m)) tag])

(defn rex-out [m method payload] (rex m method payload [:effect]))

(defn perform-reply [server request result]
  [:rex server "client.reply"
   (if (contains? result :error)
     {:call_id request :error {:code "refused" :message (:error result)}}
     {:call_id request :result (:ok result)})
   [:ignore]])

(defn startup-window-request
  [spec w shell]
  (let [opts (cond-> {:exit keep-open}
               (vector? (:command w)) (assoc :command (:command w))
               shell (assoc :shell shell)
               (:cwd spec) (assoc :cwd (:cwd spec)))]
    {:window_label (or (:label w) "")
     :layout {:block (cond-> {:flavor "com.superlogical.terminal.shell" :options opts}
                       (:label w) (assoc :label (:label w)))}}))

(defn startup-request
  [spec shell]
  {:label (or (:label spec) "main")
   :initial_windows (mapv #(startup-window-request spec % shell) (:windows spec))})

(defn shell-quote [s]
  (if (and (seq s) (re-matches #"[A-Za-z0-9\-_./=:@+,]+" s))
    s
    (str "'" (str/replace s "'" "'\"'\"'") "'")))

(defn icon [state] (get {"blocked" "!" "error" "✗" "done" "✓" "working" "●" "idle" "○"} state "?"))

(defn fuzzy
  [query text]
  (if (str/blank? query)
    0
    (let [t (str/lower-case text)]
      (loop [qs (remove #{\space} (str/lower-case query)) ti 0 prev nil score 0]
        (if-let [qc (first qs)]
          (when-let [i (str/index-of t (str qc) ti)]
            (recur (rest qs) (inc i) i
                   (+ score 1 (if (= prev (dec i)) 5 0)
                      (if (or (zero? i) (not (Character/isLetterOrDigit (.charAt t (dec i))))) 3 0))))
          (- (* score 100) (count t)))))))

(defn coerce [spec text]
  (let [t (str/trim text)]
    (case (:kind spec)
      "integer" (or (parse-long t) t)
      "number" (or (parse-double t) t)
      "boolean" (case t ("true" "yes" "y") true ("false" "no" "n") false t)
      ("object" "array") (try (cheshire.core/parse-string t true) (catch Exception _ t))
      text)))

(defn- spec-of [v]
  {:name (some-> (:name v) name) :required (boolean (:required v)) :complete (some-> (:complete v) name)
   :doc (str (:doc v)) :choices (mapv str (:enum v))
   :kind (let [t (:type v)] (if (sequential? t) (or (first (remove #{"null"} t)) "string") (or t "string")))})

(defn- ctx-changed [m]
  (let [ctx (context m)]
    (if (or (= ctx (:last-ctx m)) (not (:engine-up m)))
      [m []]
      [(assoc m :last-ctx ctx) [[:engine {:op :context :ctx ctx}]]])))

(defn hello [m]
  [(assoc m :engine-up true :last-ctx (context m))
   [[:engine {:op :hello :client-id (:client-id (server m)) :ctx (context m)}]]])

(defn invoke
  [m id args origin & [ctx]]
  (if-not (:engine-up m)
    [(assoc m :echo "commands are still loading")
     (if origin [(perform-reply (first origin) (second origin) {:error "commands are still loading"})] [])]
    (let [n (inc (:next-id m))]
      [(-> m (assoc :next-id n) (assoc-in [:pending n] origin) (assoc-in [:invoked n] id))
       [[:engine {:op :commands/invoke :id n :command id :args (or args {}) :ctx (or ctx (context m))}]]])))

(defn select-tab-now
  [m action]
  (let [n (some-> (re-find #"^mx\.tab\.select_([1-9])$" (str action)) second parse-long)
        ws (some-> (view m) :windows vec)]
    (if (and n (seq ws))
      (assoc-in m [:servers (:current m) :view :active] (:id (nth ws (dec (if (< n 9) (min n (count ws)) (count ws))))))
      m)))

(defn perform-action
  [m action args origin]
  (if-let [id (some #(when (= action (:action %)) (:id %)) (:catalogue m))]
    (invoke (select-tab-now m action) id (or args {}) origin)
    [m (if origin [(perform-reply (first origin) (second origin) {:error (str "no action " action)})] [])]))

(defn send-keymap [m]
  (if (nil? (:keymap-layer m))
    []
    (vec (for [i (range (count (:servers m))) :when (seq (get-in m [:servers i :client-id]))]
           [:rex i "client.keymap" {:defaults [(:keymap-layer m)] :actions (:keymap-actions m) :server_actions "none"} [:ignore]]))))

(declare apply-effects)

(defn- reply [m msg]
  (let [id (:id msg)]
    (if-not (contains? (:pending m) id)
      [m []]
      (let [origin (get-in m [:pending id])
            m (update m :pending dissoc id)]
        (cond
          (:error msg)
          (let [detail (for [i (:invalid msg)] (str (:path i) ": " (:error i)))]
            [(-> m (update :invoked dissoc id)
                 (assoc :echo (if (seq detail) (str (:error msg) " (" (str/join "; " detail) ")") (:error msg))))
             (if origin [(perform-reply (first origin) (second origin) {:error (:error msg)})] [])])

          (:prompt msg)
          (let [command (get-in m [:invoked id]) m (update m :invoked dissoc id)]
            [(assoc m :minibuffer {:mode {:kind :prompt :command command :specs (mapv spec-of (:prompt msg)) :index 0
                                          :partial (or (:partial msg) {})}
                                   :input "" :selected 0})
             (if origin [(perform-reply (first origin) (second origin) {:ok {}})] [])])

          :else
          (let [[m outs] (apply-effects (update m :invoked dissoc id) (:effects msg))
                answer (when origin (perform-reply (first origin) (second origin) {:ok {}}))]
            (if (and answer (some #{[:reload]} outs))
              [m (conj (vec (remove #{[:reload]} outs)) (assoc answer 4 [:reload-after]))]
              [m (cond-> outs answer (conj answer))])))))))

(defn engine
  [m msg]
  (case (:op msg)
    :ready (hello m)
    :commands/changed (let [m (assoc m :catalogue (mapv (fn [c] (-> c (update :id #(str (if (keyword? %) (subs (str %) 1) %)))
                                                                  (update :enabled #(if (nil? %) true %))))
                                                       (:commands msg))
                                     :bindings (vec (for [b (get-in msg [:keymap :bindings])] [(vec (:keys b)) (:action b)]))
                                     :keymap-layer (:keymap msg) :keymap-actions (:actions msg))]
                        [m (send-keymap m)])
    :agents [(assoc m :agents (vec (:rows msg)) :attention (vec (:attention msg))) []]
    :reply (reply m msg)
    :effects (apply-effects m (:effects msg))
    :log [(assoc m :echo (str (:text msg))) []]
    [m []]))

(defn attach [m srv session]
  (if (str/blank? session)
    [m []]
    (let [old (get-in m [:servers srv :view :session])]
      [(cond-> (assoc m :current srv) (and old (not= old session)) (assoc :previous-session old))
       [[:rex srv "session.attach" {:session_id session} [:view srv]]]])))

(declare view-blocks)

(def streamless
  #{:checking :closing :closed})

(defn streamed
  [m v]
  (remove #(streamless (get-in m [:blocks %])) (view-blocks v)))

(defn refresh-streams
  [m]
  (if-let [v (view m)]
    (let [want (streamed m v)
          vis (set want)
          stale (remove vis (keys (:streams m)))
          m (update m :streams #(apply dissoc % stale))
          fresh (remove #(contains? (:streams m) %) want)]
      [(reduce #(assoc-in %1 [:streams %2] :asked) m fresh)
       (into (mapv #(vector :close-stream %) stale)
             (for [b fresh]
               [:rex (:current m) "data.connect" {:session_id (:session v) :block_id b :data_ref_id "terminal"
                                                   :subprotocol "rex.data.terminal.v1"}
                [:ticket (:current m) b]]))])
    [m []]))

(defn- focus-block [m j]
  (let [m (if-let [i (and (:server j) (first (keep-indexed #(when (= (:server j) (:label %2)) %1) (:servers m))))]
            (assoc m :current i) m)
        session (or (:session j) (session-id m) "")
        [m outs] (if (not= session (session-id m)) (attach m (:current m) session) [m []])]
    [m (conj outs (rex m "session.focus_block" {:session_id session :block_id (:block j)} [:effect]))]))

(defn startup-window [m label]
  (some #(when (= label (:label %)) %) (get-in m [:startup :windows])))

;; Rex 1.0.1 focuses MRU tab on close; focus right/left neighbour first.
(defn close-calls
  [v {:keys [window block]}]
  (let [ws (:windows v)
        w (if window
            (some #(when (= window (:id %)) %) ws)
            (some #(when (= [block] (:blocks %)) %) ws))
        bar (vec ws)
        i (when w (first (keep-indexed #(when (= (:id w) (:id %2)) %1) bar)))
        heir (when (and w i (= (:id w) (:active v)))
               (:id (or (get bar (inc i)) (get bar (dec i)))))
        sid (:session v)]
    (cond
      (nil? w) (if block [["block.close" {:session_id sid :block_id block}]]
                   [["session.close_window" {:session_id sid :window_id window}]])
      :else (cond-> []
              heir (conj ["session.focus_window" {:session_id sid :window_id heir}])
              true (conj ["session.close_window" {:session_id sid :window_id (:id w)}])))))

(defn closing-blocks
  [v {:keys [window block]}]
  (if block
    #{block}
    (set (some #(when (= window (:id %)) (window-blocks %)) (:windows v)))))

;; Rex rejects block.close when window_id is also passed; strip it via close-calls.
(defn- close-call?
  [m method payload]
  (and (view m) (= (:session_id payload) (session-id m))
       (or (and (= "block.close" method) (:block_id payload))
           (and (= "session.close_window" method) (:window_id payload)))))

(defn apply-effect [m [kind arg arg2]]
  (case (if (keyword? kind) (subs (str kind) 1) (str kind))
    "rex/call" (let [method (str arg) payload (or arg2 {})]
                 (if (close-call? m method payload)
                  (let [target (if (:block_id payload) {:block (:block_id payload)} {:window (:window_id payload)})
                         gone (closing-blocks (view m) target)]
                     [(reduce #(assoc-in %1 [:blocks %2] :closed) m gone)
                      (vec (for [[mt p] (close-calls (view m) target)]
                             (rex m mt p (if (#{"block.close" "session.close_window"} mt) [:close (:current m) gone] [:effect]))))])
                  [m [(rex m method payload [:effect])]]))
    "rex/key" (if-let [sid (session-id m)]
                [m (mapv #(rex m "client.key" {:session_id sid :key (keys/to-rex (keys/parse %))} [:ignore]) arg)]
                [m []])
    "pane/write" [m [(rex m "com.superlogical.terminal.write"
                           {:session_id (or (:session arg) (session-id m) "") :block_id (:block arg) :args {:data (:text arg)}}
                           [:effect])]]
    "focus/block" (focus-block m arg)
    "focus/window" (if-let [sid (session-id m)]
                     [m [(rex m "session.focus_window" {:session_id sid :window_id (:window arg)} [:effect])]]
                     [m []])
    "focus/session" (attach m (:current m) (str (:session arg)))
    "focus/server" (let [label (:server arg)
                         i (first (keep-indexed #(when (= label (:label %2)) %1) (:servers m)))]
                     (if i
                       (let [[m o1] (refresh-streams (assoc m :current i :echo (str "server " label)))
                             [m o2] (ctx-changed m)]
                         [m (cond-> (into o1 o2)
                              (nil? (get-in m [:servers i :view])) (conj [:rex i "session.list" {} [:sessions i]]))])
                       [(assoc m :echo (str "no server " label)) []]))
    "session/create" [m [(rex m "session.create" {:label (:label arg)} [:created (:current m)])]]
    "layer/float" (if-let [sid (session-id m)]
                    (let [[w h] (or (:size arg) [0.8 0.7])
                          argv (if-let [wd (System/getenv "WAYLAND_DISPLAY")]
                                 (into ["env" (str "WAYLAND_DISPLAY=" wd)] (:argv arg))
                                 (:argv arg))
                          label (str float-prefix (or (:label arg) (last (str/split (str (first (:argv arg))) #"/"))))
                          opts (cond-> {:command argv}
                                 (:cwd arg) (assoc :cwd (:cwd arg))
                                 true (assoc :exit {:on_completion true}))]
                      [m [(rex m "session.new_layer"
                               {:session_id sid :bounds [(/ (- 1 w) 2) (/ (- 1 h) 2) w h] :focus true
                                :layout {:block {:flavor "com.superlogical.terminal.shell" :label label :options opts}}}
                               [:effect])]])
                    [m []])
    "ui/message" [(assoc m :echo (if (string? arg) arg (pr-str arg))) []]
    "ui/mx" [(assoc m :minibuffer {:mode {:kind :mx} :input "" :selected 0}) []]
    "ui/pick" [(assoc m :minibuffer {:mode {:kind :pick :title (or (:title arg) "Pick")
                                            :items (mapv (fn [i] [(str (:label i)) (:value i)]) (:items arg))
                                            :then (let [t (:then arg)] (if (keyword? t) (subs (str t) 1) (str t)))
                                            :arg (name (or (:arg arg) "value"))}
                                     :input "" :selected 0})
               []]
    "clipboard/copy" [m [[:clipboard (str arg)]]]
    "hints/open" (if-let [b (focused-block m)]
                   (let [bs (hint-panes (view m) b)]
                     [(assoc m :hints-reading {:block b :panes bs :read {}})
                      (mapv (fn [x] [:read-text [:hints x] x]) bs)])
                   [(assoc m :echo "No focused pane.") []])
    "clipboard/paste" (if (and (session-id m) (focused-block m))
                        [m [[:paste (:current m) (session-id m) (focused-block m) nil]]]
                        [m []])
    "session/last" (if-let [p (:previous-session m)]
                     (attach m (:current m) p)
                     [(assoc m :echo "No previous session.") []])
    "session/startup" [m [[:rex (:current m) "session.list" {} [:project (:current m) (or (:label arg) "main") (:cwd arg)]]]]
    "pane/resize" (let [sid (session-id m) block (focused-block m)
                        layout (some-> (view m) active-window :layout)
                        delta (or (:delta arg) (if (:cells arg) (/ (double (:cells arg)) (if (#{"up" "down"} (:direction arg)) 40 120)) 0.05))]
                    (if-let [p (and sid block (resize-request layout block (:direction arg) delta))]
                      [m [(rex m "session.resize_pane" (assoc p :session_id sid) [:effect])]]
                      [(assoc m :echo "No border to move that way.") []]))
    "keymap/layer" [m (send-keymap m)]
    "client/reload" [(assoc m :echo "reloading the client") [[:reload]]]
    [(assoc m :echo (str "unknown effect " kind)) []]))

(defn apply-effects [m effects]
  (reduce (fn [[m outs] e] (let [[m o] (apply-effect m e)] [m (into outs o)])) [m []] effects))

(defn passing-floats
  [v]
  (vec (for [w (:windows v) t (:tiles w) :when (and (:floating t) (passing-float? v (:block t)))] (:block t))))

(defn pair-pane?
  [v block]
  (some? (pair-label (get-in v [:labels block]))))

(defn passing-tools
  [v]
  (into (passing-floats v)
        (for [w (:windows v) t (:tiles w) :when (and (not (:floating t)) (pair-pane? v (:block t)))] (:block t))))

(defn revive-checks [m srv]
  (if-let [v (get-in m [:servers srv :view])]
    (vec (concat
          (for [w (:windows v)
                [i t] (map-indexed vector (remove :floating (:tiles w)))]
            [:rex srv "block.method" {:session_id (:session v) :block_id (:block t) :method "process"}
             [:revive srv (:block t) (if (and (startup-window m (:label w)) (zero? i)) (:label w) "")]])
          (for [b (passing-floats v)]
            [:rex srv "block.method" {:session_id (:session v) :block_id b :method "process"} [:revive srv b ""]])))
    []))

(defn- settled
  [m block]
  (if (= :checking (get-in m [:blocks block]))
    (refresh-streams (update m :blocks dissoc block))
    [m []]))

(def revive-recheck-ms
  2500)

(defn- revive-pane
  [m srv block window process confirmed]
  (let [spec (startup-window m window)
        fg (or (names/program (:foreground process)) "")
        bare (or (nil? (get-in process [:child :pid])) (= (get-in process [:child :pid]) (get-in process [:foreground :pid])))
        shell (or (:shell m) "bash")
        argv (when spec (:command spec))
        replace? (and (#{"bash" "sh" "zsh" "fish" "dash" "skal"} fg) bare
                      (or argv (not= fg (last (str/split shell #"/")))))
        v (get-in m [:servers srv :view])
        sid (:session v)
        w (some #(when (some (fn [t] (= block (:block t))) (:tiles %)) %) (:windows v))
        focus? (and w (= block (:focused w)) (= (:id w) (:active v)))
        cwd (or (get-in process [:child :cwd]) (get-in process [:foreground :cwd]))
        opts (cond-> {:shell shell}
               argv (assoc :command (vec argv))
               cwd (assoc :cwd cwd))]
    (cond
      (not (and replace? sid)) [m []]
      (not confirmed) [m [[:after revive-recheck-ms [:revive-again srv block window]]]]
      :else
      [(assoc m :echo (if (str/blank? window) "restored a pane's shell" (str "restored tab " window)))
       [[:rex srv "session.new_split"
         (with-options {:session_id sid :anchor_id block :direction "horizontal" :side "after" :focus false
                        :layout {:block (cond-> {:flavor "com.superlogical.terminal.shell" :options opts}
                                          (seq window) (assoc :label window))}}
                       (block-options m))
         [:replaced srv block focus?]]]])))

(defn- revive-float
  [m srv block process confirmed]
  (let [fg (or (names/program (:foreground process)) "")
        bare (or (nil? (get-in process [:child :pid])) (= (get-in process [:child :pid]) (get-in process [:foreground :pid])))
        sid (get-in m [:servers srv :view :session])]
    (cond
      (not (and (names/shells fg) bare sid)) (settled m block)
      (not confirmed) [m [[:after revive-recheck-ms [:revive-again srv block ""]]]]
      :else [m [[:rex srv "block.close" {:session_id sid :block_id block} [:effect]]]])))

(defn revive
  ([m srv block window process] (revive m srv block window process true))
  ([m srv block window process confirmed]
   (if (let [v (get-in m [:servers srv :view])] (or (passing-float? v block) (pair-pane? v block)))
     (revive-float m srv block process confirmed)
     (revive-pane m srv block window process confirmed))))

(defn revive-again
  [m srv block window]
  (if-let [sid (get-in m [:servers srv :view :session])]
    [m [[:rex srv "block.method" {:session_id sid :block_id block :method "program_resume_records"}
         [:revive-records srv block window]]]]
    [m []]))

;; Rex 1.0 also records the block's shell in OSC 7577; a shell-only record is not a resumed program.
(defn revive-records
  [m srv block window records]
  (let [sid (get-in m [:servers srv :view :session])
        programs (remove #(names/shells (:program %)) (:records records))]
    (if (or (seq programs) (nil? sid))
      (settled m block)
      [m [[:rex srv "block.method" {:session_id sid :block_id block :method "process"} [:revive srv block window true]]]])))

(defn replaced
  [m srv old focus? result]
  (let [sid (get-in m [:servers srv :view :session])
        new (first (:block_ids result))]
    (if sid
      [(assoc-in m [:blocks old] :closed)
       (cond-> [[:rex srv "block.close" {:session_id sid :block_id old} [:effect]]]
           (and focus? new) (conj [:rex srv "session.focus_block" {:session_id sid :block_id new} [:effect]]))]
      [m []])))

(defn view-blocks [v] (distinct (mapcat #(map :block (:tiles %)) (:windows v))))

(defn- ask-procs
  [m srv v]
  (let [blocks (view-blocks v)
        procs (select-keys (get-in m [:servers srv :procs]) blocks)
        fresh (remove #(contains? procs %) blocks)]
    [(assoc-in m [:servers srv :procs] (reduce #(assoc %1 %2 {}) procs fresh))
     (vec (for [b fresh method ["process" "title" "pwd"]]
            [:rex srv "block.method" {:session_id (:session v) :block_id b :method method} [:proc srv b method]]))]))

(defn- proc-fields
  [what r]
  (case what
    "process" (cond-> {:fg (select-keys (:foreground r) [:name :argv0 :script :cwd :pid])}
                (:home r) (assoc :home (:home r)))
    "title" {:title (str (:title r)) :title-owner (:owner r)}
    "pwd" {:pwd (:pwd r) :pwd-owner (:owner r)}
    {}))

(declare child-exited)

(defn proc-answer
  [m srv block what r]
  (if (contains? (get-in m [:servers srv :procs]) block)
    (let [[m outs] (ctx-changed (update-in m [:servers srv :procs block] #(merge (proc-fields what r) %)))]
      (if (and (= "process" what) (nil? (:child r)) (:last_exit r))
        (let [[m more] (child-exited m srv block (get-in r [:last_exit :exit_code]))]
          [m (into outs more)])
        [m outs]))
    [m []]))

(defn proc-event
  [m srv {:keys [block_id name payload]}]
  (let [what ({"process_changed" "process" "title_changed" "title" "pwd_changed" "pwd"} name)]
    (cond
      (= "child_exited" name) (child-exited m srv block_id (:exit_code payload))
      (and what (contains? (get-in m [:servers srv :procs]) block_id))
      (ctx-changed (update-in m [:servers srv :procs block_id] merge (proc-fields what payload)))
      :else [m []])))

(defn procs [m] (:procs (server m)))

(defn refill-startup
  [m srv v]
  (let [{:keys [label windows] :as spec} (:startup m)
        have (into (set (map :label (:windows v))) (mapcat :block-labels (:windows v)))]
    (if (and spec (= (or label "main") (:label v)))
      (vec (for [[i w] (map-indexed vector windows)
                 :when (and (:label w) (not (have (:label w))))
                 :let [later (set (keep :label (drop (inc i) windows)))
                       before (some #(when (later (:label %)) (:id %)) (:windows v))]]
             [:rex srv "session.new_window"
              (assoc (startup-window-request spec w (:shell m)) :session_id (:session v) :focus false)
              [:refilled srv before]]))
      [])))

(defn set-view [m srv v]
  (let [old (get-in m [:servers srv :view])]
    (if (and old (= (:session old) (:session v)) (> (:revision old) (:revision v)))
      [m []]
      (let [present (set (view-blocks v))
            m (cond-> (assoc-in m [:servers srv :view] v)
                (:revive-pending m) (update :blocks #(reduce (fn [bs b] (assoc bs b :checking)) (or % {}) (passing-tools v)))
                (and (seq (:blocks m)) (= srv (:current m)))
                (update :blocks #(into {} (remove (fn [[b st]] (and (= :closed st) (not (present b))))) %)))
            [m o0] (ask-procs m srv v)
            [m o1] (if (= srv (:current m)) (refresh-streams m) [m []])
            o2 (if (:revive-pending m) (into (revive-checks m srv) (refill-startup m srv v)) [])
            first-w (first (:windows v))
            o3 (if (and (:focus-first-pending m) first-w (not= (:id first-w) (:active v)))
                 [[:rex srv "session.focus_window" {:session_id (:session v) :window_id (:id first-w)} [:effect]]]
                 [])
            m (assoc m :revive-pending false :focus-first-pending false)
            [m o4] (ctx-changed m)]
        [m (vec (concat o0 o1 o2 o3 o4))]))))

(defn local-server?
  [m srv]
  (and (nil? (get-in m [:servers srv :address])) (nil? (get-in m [:env "REX_SERVER"]))))

(defn- current?
  [m srv gen conn]
  (and (= gen (get-in m [:servers srv :gen])) (= conn (get-in m [:servers srv :conn]))))

(defn connect
  [m srv]
  (if (#{:up :connecting} (get-in m [:servers srv :conn]))
    [m []]
    (let [gen (inc (get-in m [:servers srv :gen] 0))]
      [(update-in m [:servers srv] assoc :conn :connecting :gen gen) [[:connect srv gen]]])))

(defn connected
  [m srv gen client-id]
  (if-not (current? m srv gen :connecting)
    [m [[:conn/close srv gen]]]
    (let [again? (get-in m [:servers srv :lost])
          m (-> m
                (update-in [:servers srv] assoc :client-id client-id :conn :up :attempt 0)
                (update-in [:servers srv] dissoc :started :lost)
                (cond-> again? (assoc :echo (str (get-in m [:servers srv :label]) ": connected again"))))]
      [m (into [[:conn/adopt srv gen] [:rex srv "session.list" {} [:sessions srv]]]
               (filter #(= srv (second %)) (send-keymap m)))])))

(defn- down
  [m srv]
  (let [v (get-in m [:servers srv :view])
        cur? (= srv (:current m))
        s (get-in m [:servers srv])]
    [(cond-> (update-in m [:servers srv] assoc :conn :down :lost true :client-id "" :view nil :procs {}
                        :reattach (or (:session v) (:reattach s)))
       cur? (assoc :streams {}))
     (if cur? (mapv #(vector :close-stream %) (keys (:streams m))) [])]))

(defn- reason
  [why]
  (if (str/blank? (str why)) "the server closed the connection" why))

(defn disconnected
  [m srv why in-ms]
  (let [s (get-in m [:servers srv])
        [m outs] (down m srv)]
    [(-> m
         (assoc-in [:servers srv :attempt] (inc (or (:attempt s) 0)))
         (assoc :echo (str (:label s) " not connected: " (reason why) "; retrying in "
                           (format "%.1f" (/ in-ms 1000.0)) " s")))
     outs]))

(defn retry-ms
  [n]
  (min 4000 (* 250 (bit-shift-left 1 (min (max 0 (or n 0)) 4)))))

(defn- failed
  [m srv why]
  (if (and (local-server? m srv) (not (get-in m [:servers srv :started])))
    (let [[m outs] (connect (-> m
                                (update-in [:servers srv] assoc :conn :down :started true)
                                (assoc :echo (str (get-in m [:servers srv :label]) " not connected: " (reason why)
                                                  "; starting the server")))
                            srv)]
      [m (into [[:start-local-server srv]] outs)])
    (let [ms (retry-ms (get-in m [:servers srv :attempt] 0))
          [m outs] (disconnected m srv why ms)]
      [(update-in m [:servers srv] dissoc :started) (conj outs [:after ms [:connect srv]])])))

(defn connect-failed
  [m srv gen why]
  (if (current? m srv gen :connecting) (failed m srv why) [m []]))

(defn closed
  [m srv gen why]
  (cond
    (current? m srv gen :up)
    (let [[m outs] (down m srv)
          [m more] (failed m srv why)]
      [m (-> [[:conn/drop srv gen]] (into outs) (into more))])
    (current? m srv gen :connecting) (failed m srv why)
    :else [m []]))

(defn rex-response [m [tk srv & more :as tag] result]
  (cond
    (= tk :reload-after) [m [[:reload]]]
    (= tk :proc) (if (contains? result :error) [m []] (apply proc-answer m srv (concat more [(:ok result)])))
    (= tk :revive-records) (revive-records m srv (first more) (second more) (when-not (contains? result :error) (:ok result)))
    (and (= tk :close) (contains? result :error))
    (refresh-streams (-> m (update :blocks #(apply dissoc % (first more))) (assoc :echo (:error result))))
    (contains? result :error)
    (let [stale (some (fn [[b st]] (and (#{:closing :closed} st) (str/includes? (str (:error result)) b))) (:blocks m))]
      [(cond-> m
         (not stale) (assoc :echo (:error result))
         (= tk :ticket) (update :streams dissoc (first more)))
       []])
    :else
    (let [v (:ok result)]
      (case tk
        :view (set-view m srv (view-of v))
        :sessions (let [lst (mapv (fn [s] [(str (:session_id s)) (str (:label s))]) (:sessions v))
                        m (assoc-in m [:servers srv :sessions] lst)]
                    (if (and (nil? (get-in m [:servers srv :view])) (= srv (:current m)))
                      (let [match (fn [want] (when want (some (fn [[id l :as e]] (when (or (= id want) (= l want) (str/ends-with? id want)) e)) lst)))
                            found (or (match (:prefer-session m)) (match (get-in m [:servers srv :reattach]))
                                      (when-not (:prefer-session m) (match (get-in m [:startup :label]))))
                            startup-missing (and (nil? (:prefer-session m)) (nil? found))]
                        (if (and (or startup-missing (empty? lst)) (:startup m))
                          [(assoc m :echo "starting the startup session")
                           [[:rex srv "session.create" (with-options (startup-request (:startup m) (:shell m)) (block-options m)) [:created srv]]]]
                          (let [m (assoc m :revive-pending (boolean (and found (nil? (:prefer-session m)))))]
                            (if-let [[sid] (or found (last lst))] (attach m srv sid) [m []]))))
                      [m []]))
        :created (attach (assoc m :focus-first-pending true) srv (str (:session_id v)))
        :ticket (let [block (first more)]
                  (if (and (:ticket v) (contains? (:streams m) block))
                    [(assoc-in m [:streams block] :open) [[:open-stream srv block (:ticket v)]]]
                    [m []]))
        :revive (revive m srv (first more) (second more) v (boolean (nth more 2 false)))
        :replaced (replaced m srv (first more) (second more) v)
        :refilled (let [sid (get-in m [:servers srv :view :session])]
                    (if (and sid (first more) (:window_id v))
                      [m [[:rex srv "session.move_window" {:session_id sid :window_id (:window_id v) :before_window_id (first more)} [:effect]]]]
                      [m []]))
        :project (let [[label cwd] more
                       found (some #(when (= label (:label %)) (:session_id %)) (:sessions v))]
                   (if found
                     (attach m srv found)
                     (let [spec (cond-> (assoc (or (:startup m) {:windows [{:label "shell"}]}) :label label)
                                  cwd (assoc :cwd cwd))]
                       [m [[:rex srv "session.create" (with-options (startup-request spec (:shell m)) (block-options m)) [:created srv]]]])))
        [m []]))))

(defn stream-closed [m block]
  (refresh-streams (update m :streams dissoc block)))

(defn rex-event [m srv ev]
  (let [kind (:type ev) payload (:payload ev)]
    (case kind
      "session_event" (let [sid (:session_id payload)
                            shown (= sid (get-in m [:servers srv :view :session]))]
                        (cond
                          (and shown (#{"session_view_changed" "active_window_changed" "window_created" "window_closed" "block_closed"}
                                      (get-in payload [:event :type])))
                          [m [[:rex srv "session.view" {:session_id sid} [:view srv]]]]
                          (and shown (= "block_event" (get-in payload [:event :type])))
                          (proc-event m srv (get-in payload [:event :payload]))
                          :else [m []]))
      ("session_created" "session_destroyed") [m [[:rex srv "session.list" {} [:sessions srv]]]]
      "client_perform_requested" (perform-action m (:action payload) (:args payload) [srv (str (:call_id payload))])
      [m []])))

(defn open-hints
  ([m block lines width] (open-hints m block [[block lines width]]))
  ([m block screens]
   (let [ts (hints/pane-targets screens)]
     (if (empty? ts)
       (assoc m :echo "Nothing to copy on this pane.")
       (assoc m :echo (str (count ts) " hints: type one to copy, Shift to paste, Esc to quit")
              :hints {:block block :session (session-id m) :targets ts :input ""})))))

(defn- hint-screen
  [m block lines width]
  (let [{:keys [panes read] :as r} (:hints-reading m)]
    (if-not (some #{block} panes)
      m
      (let [read (assoc read block [block lines width])]
        (if (every? read panes)
          (open-hints (dissoc m :hints-reading) (:block r) (mapv read panes))
          (assoc-in m [:hints-reading :read] read))))))

(defn- hint-key [m k]
  (let [h (:hints m)]
    (cond
      (or (= "escape" (:key k)) (and (:ctrl k) (#{"c" "g"} (:key k)))) [(assoc m :hints nil :echo "") []]
      (= "backspace" (:key k)) [(update-in m [:hints :input] #(subs % 0 (max 0 (dec (count %))))) []]
      (not (and (re-matches #"[a-z]" (:key k)) (not (:ctrl k)) (not (:alt k)) (not (:super k)))) [m []]
      :else
      (let [input (str (:input h) (:key k))
            r (hints/step (:targets h) input)]
        (case r
          :none [(assoc-in m [:hints :input] "") []]
          :more [(assoc-in m [:hints :input] input) []]
          (let [text (:text r) short (subs text 0 (min 40 (count text))) m (assoc m :hints nil)]
            (if (:shift k)
              [(assoc m :echo (str "Pasted: " short)) [[:paste (:current m) (:session h) (:block h) text]]]
              [(assoc m :echo (str "Copied: " short))
               (cond-> [[:clipboard text]] (hints/web-url? text) (conj [:open text]))])))))))

(defn candidates
  [m]
  (if-let [mb (:minibuffer m)]
    (let [mode (:mode mb)
          items (case (:kind mode)
                  :mx (vec (for [c (:catalogue m) :when (:enabled c)] [(str (:title c) "  (" (:id c) ")") (:id c)]))
                  :pick (:items mode)
                  :prompt (let [spec (get (:specs mode) (:index mode))]
                            (if (seq (:choices spec))
                              (mapv #(vector % %) (:choices spec))
                              (case (:complete spec)
                                "commands" (mapv #(vector (:id %) (:id %)) (:catalogue m))
                                "agents" (mapv #(vector (str (:state %) " " (:app %) " " (:msg %)) (:block %)) (:agents m))
                                "session" (let [ss (:sessions (server m))] (mapv (fn [[id l]] [(names/session-name id l ss) id]) ss))
                                []))))
          scored (keep-indexed (fn [i it] (when-let [s (fuzzy (:input mb) (first it))] [s i it])) items)]
      (mapv #(nth % 2) (if (str/blank? (:input mb)) scored (sort-by (fn [[s i]] [(- s) i]) scored))))
    []))

(defn prompt-text [m]
  (let [mode (get-in m [:minibuffer :mode])]
    (case (:kind mode)
      :mx "M-x "
      :pick (str (:title mode) ": ")
      :prompt (let [s (get (:specs mode) (:index mode))] (str (:command mode) " " (:name s) (when (seq (:kind s)) (str " (" (:kind s) ")")) ": "))
      "")))

(defn- mini-accept [m]
  (let [cands (candidates m)
        mb (:minibuffer m)
        chosen (get cands (min (:selected mb) (max 0 (dec (count cands)))))
        m (assoc m :minibuffer nil)
        mode (:mode mb)]
    (case (:kind mode)
      :mx (if chosen (invoke m (str (second chosen)) {} nil) [(assoc m :echo (str "no command matches " (:input mb))) []])
      :pick (if chosen (invoke m (:then mode) {(keyword (:arg mode)) (second chosen)} nil) [m []])
      :prompt (let [spec (get (:specs mode) (:index mode))
                    value (if (or (seq (:choices spec)) (:complete spec))
                            (cond chosen (second chosen)
                                  (and (:complete spec) (seq (:input mb))) (coerce spec (:input mb))
                                  :else ::invalid)
                            (coerce spec (:input mb)))]
                (cond
                  (= value ::invalid) [(assoc m :minibuffer (assoc mb :selected 0)
                                              :echo (str (:name spec) " must be one of " (str/join ", " (:choices spec))))
                                       []]
                  (< (inc (:index mode)) (count (:specs mode)))
                  [(assoc m :minibuffer {:mode (-> mode (update :index inc) (assoc-in [:partial (keyword (:name spec))] value))
                                         :input "" :selected 0})
                   []]
                  :else (invoke m (:command mode) (assoc (:partial mode) (keyword (:name spec)) value) nil))))))

(defn overlay
  [m]
  (cond
    (:hints m) (let [h (:hints m)]
                 {:token [:hints (:block h) (:targets h)] :prompt "Copy" :free false
                  :entries (vec (map-indexed (fn [i t] {:label (:text t) :value (str i) :shortcut (:hint t) :keys (:hint t)})
                                             (:targets h)))})
    (:minibuffer m) (let [mode (get-in m [:minibuffer :mode])
                          spec (when (= :prompt (:kind mode)) (get (:specs mode) (:index mode)))
                          free? (boolean (and spec (empty? (:choices spec)) (not (:complete spec))))]
                      {:token [:mini mode] :prompt (str/trim (prompt-text m)) :free free?
                       :entries (if free? []
                                    (vec (map-indexed (fn [i [l _]] {:label l :value (str i)})
                                                      (candidates (assoc-in m [:minibuffer :input] "")))))})))

(defn overlay-answer
  [m token answer]
  (let [o (overlay m)]
    (cond
      (or (nil? o) (not= token (:token o))) [m []]
      (nil? answer) (if (:hints m)
                      [(assoc m :hints nil :echo "") []]
                      (let [pending (into {} (filter (fn [[_ o]] o)) (:pending m))]
                        [(assoc m :minibuffer nil :echo "Quit" :pending pending
                                :invoked (select-keys (:invoked m) (keys pending)))
                         []]))
      (:hints m) (if-let [t (get-in m [:hints :targets (parse-long answer)])]
                   (reduce (fn [[m outs] c] (let [[m o] (hint-key m {:key (str c)})] [m (into outs o)]))
                           [(assoc-in m [:hints :input] "") []] (:hint t))
                   [(assoc m :hints nil) []])
      (:free o) (mini-accept (update m :minibuffer assoc :input answer :selected 0))
      :else (mini-accept (update m :minibuffer assoc :input "" :selected (or (parse-long answer) 0))))))

(def close-exited-ms
  500)

(defn child-exited
  ([m block code] (child-exited m (:current m) block code))
  ([m srv block code]
   (cond
     (#{:closing :closed} (get-in m [:blocks block])) [m []]
     (or (and (int? code) (>= code 0))
         (some-> (get-in m [:servers srv :view]) (passing-float? block)))
     [(assoc-in m [:blocks block] :closing) [[:after close-exited-ms [:close-exited srv block]]]]
     :else [(assoc m :echo "A pane's program was ended by a signal; Alt+Space w d closes the pane.") []])))

(defn close-exited
  [m srv block]
  (let [v (get-in m [:servers srv :view])]
    (if (and v (some #{block} (view-blocks v)))
      [(assoc-in m [:blocks block] :closed)
       (vec (for [[mt p] (close-calls v {:block block})] [:rex srv mt p [:effect]]))]
      [(update m :blocks dissoc block) []])))

(defn window-closed
  [m block]
  (let [v (view m)
        w (some #(when (some #{block} (window-blocks %)) %) (:windows v))
        live (when w (live-work m w))
        [m outs] (cond
                   (nil? w) [m []]
                   (seq live) (invoke m "tab/close" {} nil
                                      (assoc (context m) :window-id (:id w) :window-live live))
                   :else (apply-effect m [:rex/call "session.close_window" {:session_id (:session v) :window_id (:id w)}]))
        [m more] (refresh-streams m)]
    [m (into outs more)]))

(defn text-read
  [m [what & args] lines cols]
  (case what
    :hints [(hint-screen m (first args) lines cols) []]
    [m []]))

(defn key
  [m k]
  (let [ch (keys/chord k)]
    (cond
      (:hints m) (hint-key m k)
      :else
      (if-let [bound (some (fn [[ks a]] (when (= ks [ch]) a)) (:bindings m))]
        (if-let [id (some #(when (= bound (:action %)) (:id %)) (:catalogue m))]
          (invoke (assoc m :echo "") id {} nil)
          [(assoc m :echo (str bound " is not a command")) []])
        (if-let [sid (session-id m)]
          [m [(rex m "client.key" (cond-> {:session_id sid :key (keys/to-rex k)}
                                    (focused-block m) (assoc :block_id (focused-block m)))
                   [:ignore])]]
          [m []])))))
