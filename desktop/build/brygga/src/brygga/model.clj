(ns brygga.model
  "The brygga client's state and rules, with no I/O: keys, engine
  messages and Rex results go in, outs come back for brygga.main to perform. A
  port of rexmux's model.rs, so the Bombadil specs and the Quint model written
  for rexmux's window check the same rules here.

  Outs: [:engine msg] [:rex server method payload tag] [:open-stream server
  block ticket] [:close-stream block] [:clipboard text] [:open url]
  [:paste server session block text] [:read-text what block] [:scroll block lines]
  [:quit]. A [:read-text] answer comes back to text-read with WHAT.
  Tags: [:view s] [:effect] [:created s] [:ticket s block] [:sessions s]
  [:revive s block window confirmed?] [:revive-records s block window] [:replaced s block focus?] [:project s label cwd]
  [:refilled s before-window] [:close s blocks]
  [:reload-after] [:ignore]."
  (:require [clojure.string :as str]
            [brygga.hints :as hints]
            [brygga.keys :as keys]
            [brygga.names :as names]))

(def mx-key "alt+x")

;; ---- views ----

(defn- leaves [node floating]
  (cond (nil? node) []
        (:block_id node) [{:block (:block_id node) :rect (vec (or (:rect node) [0 0 1 1])) :floating floating}]
        (:split node) (into (leaves (get-in node [:split :before]) floating)
                            (leaves (get-in node [:split :after]) floating))
        :else []))

(defn view-of
  "The view in a session.view or session.attach result."
  [v]
  (let [v (or (:view v) v)]
    {:session (str (:session_id v)) :label (str (:label v)) :revision (or (:revision v) 0)
     :active (:active_window_id v)
     ;; Each block's owner, whose size Rex gives it (T248); nil for none.
     :owners (into {} (for [w (:windows v) l (:layers w) b (:blocks l) :when (:block_id b)] [(:block_id b) (:owner b)]))
     ;; Each block's label, which marks a passing float (passing-float?).
     :labels (into {} (for [w (:windows v) l (:layers w) b (:blocks l) :when (:block_id b)] [(:block_id b) (:label b)]))
     :windows (vec (for [w (:windows v)]
                     {:id (str (:window_id w)) :label (str (:label w))
                      :block-labels (set (keep :label (mapcat :blocks (:layers w))))
                      ;; Every block in the window, floats and minimized ones too.
                      :blocks (vec (keep :block_id (mapcat :blocks (:layers w))))
                      :focused (:focused_block_id w) :zoomed (:zoomed_block_id w)
                      :layout (some #(when (= "tiled" (:kind %)) (:layout %)) (:layers w))
                      :tiles (vec (mapcat #(when-not (= "minimized" (:state %))
                                             (leaves (:layout %) (not= "tiled" (:kind %))))
                                          (:layers w)))}))}))

(defn size-claims
  "Which shown blocks to claim (session.own_block take) and resize, and the
  cache after. Rex sizes a block by its owner, or by the last resize when it
  has none (T248), so the client claims a block when its size for it
  changes, when it connected anew as ME (a new connection owns nothing), and
  when the view shows the block with no owner after it was ours, as when
  the phone gave it up. A client that took the block from us keeps it until
  it leaves, when Rex hands it back: the latest to take it wins, and M-x
  Client: fit panes takes it back (an empty CACHE). CACHE is {block {:size
  [c r] :me id :seen owner}}, SIZES the shown blocks' {block [c r]}, OWNERS
  the view's {block owner}. Returns [cache blocks]."
  [cache me owners sizes]
  (reduce (fn [[cache claim] [block size]]
            (let [{:keys [seen] :as e} (get cache block)
                  owner (get owners block ::unknown)
                  mine? (and (seq me) (= owner me))
                  stale? (or (nil? e) (not= size (:size e)) (not= me (:me e))
                             (and (seq me) (nil? owner) (some? seen)))]
              (cond stale? [(assoc cache block {:size size :me me :seen owner}) (conj claim block)]
                    mine? [(assoc-in cache [block :seen] me) claim]
                    :else [cache claim])))
          [cache []]
          sizes))

(def float-prefix
  "The label prefix of a passing float (layer/float): copy mode, the jj or
  varv float. Each closes with its program, and a restart that cannot bring
  the program back closes it (revive, T414)."
  "float:")

(defn passing-float?
  "Whether BLOCK of view V is a passing float."
  [v block]
  (str/starts-with? (str (get-in v [:labels block])) float-prefix))

(def pair-prefix
  "The label prefix of a Tern pair's bottom pane (T415): tern-pair:ROWS:OWNER,
  the rows it wants and the block of the Tern that draws it. segel stacks
  it under its owner, and a window closed parks both."
  "tern-pair:")

(defn pair-label
  "{:rows :owner} of a tern-pair label, or nil."
  [label]
  (when-let [[_ rows owner] (re-find #"^tern-pair:(\d+):(.+)$" (str label))]
    {:rows (parse-long rows) :owner owner}))

(defn pair-blocks
  "BLOCK with its Tern pair partners in view V: the pane a pair's owner
  draws into, or the owner of a pair's pane; just BLOCK when it has none."
  [v block]
  (into #{block}
        (for [[b l] (:labels v)
              :let [{:keys [owner]} (pair-label l)]
              :when owner
              x [b owner]
              :when (or (= block b) (= block owner))]
          x)))

(defn hint-panes
  "The panes tiny fingers label when BLOCK of view V has focus: BLOCK with
  its Tern pair partners, the owner (details, on top) before the panes it
  draws under it (the list), so labels run top to bottom (T272)."
  [v block]
  (vec (sort-by (fn [b] [(boolean (pair-label (get-in v [:labels b]))) (str b)]) (pair-blocks v block))))

(defn active-window [view]
  (or (some #(when (= (:id %) (:active view)) %) (:windows view)) (first (:windows view))))

(defn visible
  "The tiles to draw: the zoomed block alone, else every tile."
  [view]
  (when-let [w (active-window view)]
    (if-let [z (:zoomed w)] [{:block z :rect [0 0 1 1] :floating false}] (:tiles w))))

(defn resize-request
  "The session.resize_pane payload (less session_id) that moves the border
  nearest BLOCK of the split DIRECTION crosses by DELTA."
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
      (when-let [sp (find layout nil)]
        (let [b (first-leaf (:before sp)) a (first-leaf (:after sp))]
          (when (and b a)
            {:direction orient :before_block_id b :after_block_id a
             :ratio (-> (+ (or (:ratio sp) 0.5) (* sign delta)) (max 0.1) (min 0.9))}))))))

;; ---- the model ----

(defn new-model
  "SERVERS as [{:label .. :address ..}]; OPTS :startup :shell :prefer-session
  and :env, the environment the client was started in ({\"REX_SERVER\" ..})."
  [servers & [opts]]
  (merge {:servers (mapv #(assoc % :client-id "" :view nil :sessions []) servers)
          :current 0 :catalogue [] :bindings [] :keymap-layer nil :keymap-actions nil
          :prefix [] :minibuffer nil :echo "" :doc nil :agents [] :attention []
          :streams {} :panes {} :engine-up false :hints nil :selection nil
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
  "What Rex told about BLOCK, with the app an agent in it reported."
  [m block]
  (when-let [info (get (procs m) block)]
    (if-let [app (some #(when (= block (:block %)) (:app %)) (:agents m))]
      (assoc info :app app)
      info)))

(defn tab-label
  "What tab WIN shows after its number (brygga.names/tab-name), or nil."
  [m win]
  (let [info (pane-info m (or (:focused win) (:block (first (:tiles win)))))]
    (names/tab-name win info (home m info) (get-in m [:startup :windows]))))

(defn pane-title
  "BLOCK's program and directory, or nil before Rex told them."
  [m block]
  (when-let [info (pane-info m block)]
    (names/pane-title info (home m info))))

(defn session-label
  "The shown session's name: its label, else session N."
  [m]
  (when-let [v (view m)]
    (names/session-name (:session v) (:label v) (:sessions (server m)))))

(def editors
  "Foreground programs whose pane may hold unsaved work."
  #{"tern" "emacs" "vim" "nvim" "vi" "nano" "hx" "kak" "micro"})

(defn window-blocks [w] (distinct (concat (:blocks w) (map :block (:tiles w)))))

(defn live-work
  "What closing tab W would end that the person may still want, one name a
  pane: an agent working or waiting for them (OSC 7501), as \"pi (working)\",
  or an editor in the foreground. Empty when the tab can close at once."
  [m w]
  (vec (distinct (for [b (window-blocks w)
                       :let [agent (some #(when (= b (:block %)) %) (:agents m))
                             fg (get-in (procs m) [b :fg :name])]
                       x [(when (#{"working" "blocked"} (:state agent))
                            (str (or (not-empty (:app agent)) "agent") " (" (:state agent) ")"))
                          (when (contains? editors fg) fg)]
                       :when x]
                   x))))

(defn shown-windows
  "The tabs of view V the bar shows, in order: in the windows mode each
  but those whose every pane is :parked, its windows closed (T225); a parked
  tab keeps its place in Rex but has no number or key until it shows again
  (tabs.qnt, FollowBar, W615)."
  [m v]
  (let [parked (set (:parked m))]
    (if (empty? parked)
      (vec (:windows v))
      (filterv (fn [w] (some #(not (parked (:block %))) (:tiles w))) (:windows v)))))

(defn context [m]
  (let [v (view m) w (some-> v active-window) ws (some->> v (shown-windows m))]
    (cond-> {:server (:label (server m))}
      v (assoc :session-id (:session v) :window-ids (mapv :id ws) :window-labels (mapv #(str (tab-label m %)) ws))
      w (assoc :window-id (:id w) :window-live (live-work m w))
      (and w (:focused w)) (assoc :block-id (:focused w))
      (seq (:client-id (server m))) (assoc :client-id (:client-id (server m))))))

(defn with-options
  "V with each new shell block's options given OPTS where it lacks them."
  [v opts]
  (cond
    (map? v) (let [v (if (and (= "com.superlogical.terminal.shell" (:flavor v)) (seq opts))
                       (update v :options #(merge opts (or % {})))
                       v)]
               (into {} (map (fn [[k x]] [k (with-options x opts)])) v))
    (sequential? v) (mapv #(with-options % opts) v)
    :else v))

(def keep-open
  "The exit option of every shell block the client makes: Rex keeps the
  block when its program exits. A reboot or a power-off ends with one
  SIGTERM to every process, and Rex closed each block whose program died
  first, before its final save, so those panes were gone after the boot
  (T234). The client closes a pane whose program exits normally itself
  (child-exited)."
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
  "The window of startup tab W of :startup SPEC: a shell block running its
  command, or a login shell when it has none, kept when its program exits."
  [spec w shell]
  (let [opts (cond-> {:exit keep-open}
               (vector? (:command w)) (assoc :command (:command w))
               shell (assoc :shell shell)
               (:cwd spec) (assoc :cwd (:cwd spec)))]
    {:window_label (or (:label w) "")
     :layout {:block (cond-> {:flavor "com.superlogical.terminal.shell" :options opts}
                       (:label w) (assoc :label (:label w)))}}))

(defn startup-request
  "session.create's payload for a :startup SPEC: one window per entry."
  [spec shell]
  {:label (or (:label spec) "main")
   :initial_windows (mapv #(startup-window-request spec % shell) (:windows spec))})

(defn shell-quote [s]
  (if (and (seq s) (re-matches #"[A-Za-z0-9\-_./=:@+,]+" s))
    s
    (str "'" (str/replace s "'" "'\"'\"'") "'")))

(defn icon [state] (get {"blocked" "!" "error" "✗" "done" "✓" "working" "●" "idle" "○"} state "?"))

(defn fuzzy
  "Fuzzy score of QUERY in TEXT, or nil when it does not match."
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

;; ---- engine link ----

(defn- ctx-changed [m]
  (let [ctx (context m)]
    (if (or (= ctx (:last-ctx m)) (not (:engine-up m)))
      [m []]
      [(assoc m :last-ctx ctx) [[:engine {:op :context :ctx ctx}]]])))

(defn hello [m]
  [(assoc m :engine-up true :last-ctx (context m))
   [[:engine {:op :hello :client-id (:client-id (server m)) :ctx (context m)}]]])

(defn invoke [m id args origin]
  (if-not (:engine-up m)
    [(assoc m :echo "commands are still loading")
     (if origin [(perform-reply (first origin) (second origin) {:error "commands are still loading"})] [])]
    (let [n (inc (:next-id m))]
      [(-> m (assoc :next-id n) (assoc-in [:pending n] origin) (assoc-in [:invoked n] id))
       [[:engine {:op :commands/invoke :id n :command id :args (or args {}) :ctx (context m)}]]])))

(defn select-tab-now
  "For ACTION mx.tab.select_N, the view shows tab N at once (the last for 9
  or past the end, as Rex does), on the pane Rex remembers for it, before
  Rex says so: the hub places its windows without waiting for the round trip
  (T421). Rex's next view confirms it. Any other action leaves M as it is."
  [m action]
  (let [n (some-> (re-find #"^mx\.tab\.select_([1-9])$" (str action)) second parse-long)
        ws (some->> (view m) (shown-windows m))]
    (if (and n (seq ws))
      (assoc-in m [:servers (:current m) :view :active] (:id (nth ws (dec (if (< n 9) (min n (count ws)) (count ws))))))
      m)))

(defn perform-action
  "Run the command named ACTION (mx.tab.select_3), as rex -C brygga do asks
  for it, or as segel's keys do through the windows hub's socket (T421).
  ORIGIN, [srv request], is answered; nil for a caller that waits for none."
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
            ;; Windows mode (:all-panes): every command arrives as rex do, from
            ;; Alt+Space or the launcher, so its prompt opens here and the
            ;; caller is answered.
            (if (and origin (not (:all-panes m)))
              [m [(perform-reply (first origin) (second origin) {:error "the command needs arguments"})]]
              [(assoc m :minibuffer {:mode {:kind :prompt :command command :specs (mapv spec-of (:prompt msg)) :index 0
                                            :partial (or (:partial msg) {})}
                                     :input "" :selected 0})
               (if origin [(perform-reply (first origin) (second origin) {:ok {}})] [])]))

          :else
          (let [[m outs] (apply-effects (update m :invoked dissoc id) (:effects msg))
                answer (when origin (perform-reply (first origin) (second origin) {:ok {}}))]
            (if (and answer (some #{[:reload]} outs))
              ;; The reload's exec drops the connection, and with it a caller's
              ;; answer still in flight, as for make refresh: reload once Rex has it.
              [m (conj (vec (remove #{[:reload]} outs)) (assoc answer 4 [:reload-after]))]
              [m (cond-> outs answer (conj answer))])))))))

(defn engine
  "One message from the engine."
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

;; ---- effects ----

(defn attach [m srv session]
  (if (str/blank? session)
    [m []]
    (let [old (get-in m [:servers srv :view :session])]
      [(cond-> (assoc m :current srv) (and old (not= old session)) (assoc :previous-session old))
       [[:rex srv "session.attach" {:session_id session} [:view srv]]]])))

(declare view-blocks)

(defn streamed
  "The blocks that need a stream: the visible ones, or with :all-panes (the
  windows mode, where every pane has a window of its own) every pane of the
  session except those :parked, whose window is closed (brygga.windows).
  Never a block the client closed (:closed): Rex ends its stream before the
  view without it arrives, and a stream asked again was refused as not_found,
  an error notification at every close (T438)."
  [m v]
  (remove (set (:closed m))
          (if (:all-panes m)
            (remove (into (set (:parked m)) (:checking m)) (view-blocks v))
            (distinct (map :block (visible v))))))

(defn refresh-streams
  "Open a stream for each visible pane that has none and close the rest, so a
  pane never has two streams (verify/quint/rexmux.qnt, oneStreamPerPane)."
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

(defn close-calls
  "The Rex calls, [[method payload] ...], that close window WINDOW, or block
  BLOCK, of view V. A tab that closes with focus hands it to its right
  neighbour, else its left (tabs.qnt's fixed module, T431): Rex 1.0.1 gives
  it back to the tab focused before, though its notes promise the
  neighbour, so the neighbour gets focus first and the tab closes after,
  with no other tab shown between. A block closes its tab when it is the
  window's only one, floats counted. SHOWN, the tabs the bar shows
  (shown-windows), are those the heir comes from; with none of them
  beside it, Rex picks."
  [v {:keys [window block]} & [shown]]
  (let [ws (:windows v)
        w (if window
            (some #(when (= window (:id %)) %) ws)
            (some #(when (= [block] (:blocks %)) %) ws))
        bar (vec (or shown ws))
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
  "The blocks closing WINDOW, or BLOCK, of view V ends."
  [v {:keys [window block]}]
  (if block
    #{block}
    (set (some #(when (= window (:id %)) (window-blocks %)) (:windows v)))))

(defn- close-call?
  "Whether Rex call METHOD with PAYLOAD closes a tab or a pane of the shown
  session, which close-calls makes instead. A block.close from M-x (Panes:
  close) has the window's id too, filled from context, which Rex refuses
  beside the block's (T431); close-calls sends the block's alone."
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
                     [(update m :closed (fnil into #{}) gone)
                      (vec (for [[mt p] (close-calls (view m) target (shown-windows m (view m)))]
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
                                 ;; A float is a passing tool: it closes with its program.
                                 true (assoc :exit {:on_completion true}))]
                      [m [(rex m "session.new_layer"
                               {:session_id sid :bounds [(/ (- 1 w) 2) (/ (- 1 h) 2) w h] :focus true
                                :layout {:block {:flavor "com.superlogical.terminal.shell" :label label :options opts}}}
                               [:effect])]])
                    [m []])
    "ui/message" [(assoc m :echo (if (string? arg) arg (pr-str arg))) []]
    "ui/mx" [(assoc m :minibuffer {:mode {:kind :mx} :input "" :selected 0}) []]
    "ui/doc" [(assoc m :doc [(str (:title arg)) (str (:text arg))]) []]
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
    "client/fit" [(assoc m :echo "fitting the panes to this window") [[:fit]]]
    "windows/show" [m [[:windows/show]]]
    "pane/pop-out" (if (and (session-id m) (focused-block m))
                     [(assoc m :echo "popping the pane out") [[:pop-out (:current m) (session-id m) (focused-block m)]]]
                     [(assoc m :echo "No focused pane.") []])
    [(assoc m :echo (str "unknown effect " kind)) []]))

(defn apply-effects [m effects]
  (reduce (fn [[m outs] e] (let [[m o] (apply-effect m e)] [m (into outs o)])) [m []] effects))

;; ---- Rex ----

(defn passing-floats
  "The passing floats of view V, which revive-checks looks at."
  [v]
  (vec (for [w (:windows v) t (:tiles w) :when (and (:floating t) (passing-float? v (:block t)))] (:block t))))

(defn pair-pane?
  "Whether BLOCK of view V is a Tern pair's bottom pane (T415). Its program,
  tern --attach, attaches to a socket of the Tern that split it, so no
  restart can bring it back: a restored one is a leftover (T414, o7555)."
  [v block]
  (some? (pair-label (get-in v [:labels block]))))

(defn passing-tools
  "The blocks of view V that close with their program, a passing float or a
  Tern pair's bottom pane: after a restart each shows no window until a
  revive keeps it (:checking), and one left a bare shell closes."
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
  "BLOCK checked and kept: it shows again."
  [m block]
  (if (contains? (:checking m) block)
    (refresh-streams (update m :checking disj block))
    [m []]))

(def revive-recheck-ms
  "How long a bare shell must stay bare before a revive replaces it. Rex
  resumes a program that reported OSC 7577 at its shell's first prompt, so a
  pane can look bare while its login shell starts; replacing it then would
  end the program Rex is bringing back."
  2500)

(defn- revive-pane
  "After a restart Rex brings each block back as the shell it was made with
  (since Rex 1.0; before, the account's login shell, bash), without the command
  it was made with, running the program it held when that program reported how to resume it
  (OSC 7577, desktop/configs/rex/init.lua). A startup tab left a bare shell
  gets its :command again, and any other bare pane the configured shell, once
  a second look CONFIRMED, revive-recheck-ms later, finds it still bare. Typing
  exec into the old shell would echo the line on screen, so a new block
  running the program in the configured shell takes the old one's place: a
  split beside it, labelled as it was, in its directory, and then the old
  block closes."
  [m srv block window process confirmed]
  (let [spec (startup-window m window)
        ;; By argv0 too: skal runs as snabb (T274).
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
  "A passing float or a Tern pair's bottom pane (passing-tools) closes with
  its program, so one Rex brought back as a bare shell, the command it was
  made with dropped, closes once a second look CONFIRMED finds it still bare
  (T414). Else it shows again. Replacing it as revive-pane does would map an
  empty shell beside its owner (o7555)."
  [m srv block process confirmed]
  (let [fg (or (names/program (:foreground process)) "")
        bare (or (nil? (get-in process [:child :pid])) (= (get-in process [:child :pid]) (get-in process [:foreground :pid])))
        sid (get-in m [:servers srv :view :session])]
    (cond
      (not (and (names/shells fg) bare sid)) (settled m block)
      (not confirmed) [m [[:after revive-recheck-ms [:revive-again srv block ""]]]]
      ;; It stays in :checking, so no window opens before Rex's view drops it.
      :else [m [[:rex srv "block.close" {:session_id sid :block_id block} [:effect]]]])))

(defn revive
  "Bring back a restored BLOCK (revive-pane), or close a passing tool that
  lost its program, a float or a Tern pair's pane (revive-float); either
  shows no window while it is checked (:checking)."
  ([m srv block window process] (revive m srv block window process true))
  ([m srv block window process confirmed]
   (if (let [v (get-in m [:servers srv :view])] (or (passing-float? v block) (pair-pane? v block)))
     (revive-float m srv block process confirmed)
     (revive-pane m srv block window process confirmed))))

(defn revive-again
  "Look again at BLOCK, which looked bare revive-recheck-ms ago: first at the
  OSC 7577 records of its programs, since Rex runs a resumed program in its
  shell's process group, where the pane can still look like a bare shell."
  [m srv block window]
  (if-let [sid (get-in m [:servers srv :view :session])]
    [m [[:rex srv "block.method" {:session_id sid :block_id block :method "program_resume_records"}
         [:revive-records srv block window]]]]
    [m []]))

(defn revive-records
  "BLOCK's resume RECORDS: a program that reported runs there, so the pane
  stays; with none, or none to read (nil: Rex wants API revision 24 for
  them), its process decides as at the first look. Rex 1.0 also records the
  shell a block was made with, such as skal, so that it comes back as that
  shell; a record of a shell alone is no program (T357)."
  [m srv block window records]
  (let [sid (get-in m [:servers srv :view :session])
        programs (remove #(names/shells (:program %)) (:records records))]
    (if (or (seq programs) (nil? sid))
      (settled m block)
      [m [[:rex srv "block.method" {:session_id sid :block_id block :method "process"} [:revive srv block window true]]]])))

(defn replaced
  "The new block of a revive is up: close the old one, and focus the new one
  when the old had the active window's focus."
  [m srv old focus? result]
  (let [sid (get-in m [:servers srv :view :session])
        new (first (:block_ids result))]
    (if sid
      [(update m :replaced (fnil conj #{}) old)
       (cond-> [[:rex srv "block.close" {:session_id sid :block_id old} [:effect]]]
           (and focus? new) (conj [:rex srv "session.focus_block" {:session_id sid :block_id new} [:effect]]))]
      [m []])))

;; ---- what runs in each pane (T210) ----

(defn view-blocks [v] (distinct (mapcat #(map :block (:tiles %)) (:windows v))))

(defn- ask-procs
  "Keep SRV's :procs to the blocks of view V, and ask Rex what runs in each
  new one: its foreground process, title and OSC 7 directory. Events keep
  them current after that (proc-event)."
  [m srv v]
  (let [blocks (view-blocks v)
        procs (select-keys (get-in m [:servers srv :procs]) blocks)
        fresh (remove #(contains? procs %) blocks)]
    [(assoc-in m [:servers srv :procs] (reduce #(assoc %1 %2 {}) procs fresh))
     (vec (for [b fresh method ["process" "title" "pwd"]]
            [:rex srv "block.method" {:session_id (:session v) :block_id b :method method} [:proc srv b method]]))]))

(defn- proc-fields
  "The :procs fields in a block.method process, title or pwd result, or the
  payload of a process_changed, title_changed or pwd_changed event."
  [what r]
  (case what
    "process" (cond-> {:fg (select-keys (:foreground r) [:name :argv0 :script :cwd :pid])}
                (:home r) (assoc :home (:home r)))
    "title" {:title (str (:title r)) :title-owner (:owner r)}
    "pwd" {:pwd (:pwd r) :pwd-owner (:owner r)}
    {}))

(declare child-exited)

(defn proc-answer
  "Rex's answer about BLOCK of SRV: it fills what no event has told since.
  A process answer with no child and a last exit is a pane whose program
  exited while no stream or event told the client (child-exited)."
  [m srv block what r]
  (if (contains? (get-in m [:servers srv :procs]) block)
    (let [[m outs] (ctx-changed (update-in m [:servers srv :procs block] #(merge (proc-fields what r) %)))]
      (if (and (= "process" what) (nil? (:child r)) (:last_exit r))
        (let [[m more] (child-exited m srv block (get-in r [:last_exit :exit_code]))]
          [m (into outs more)])
        [m outs]))
    [m []]))

(defn proc-event
  "A block_event of the shown session: what runs in a pane changed, or its
  program exited (child-exited)."
  [m srv {:keys [block_id name payload]}]
  (let [what ({"process_changed" "process" "title_changed" "title" "pwd_changed" "pwd"} name)]
    (cond
      (= "child_exited" name) (child-exited m srv block_id (:exit_code payload))
      (and what (contains? (get-in m [:servers srv :procs]) block_id))
      (ctx-changed (update-in m [:servers srv :procs block_id] merge (proc-fields what payload)))
      :else [m []])))

(defn procs [m] (:procs (server m)))

(defn refill-startup
  "The startup tabs view V of SRV lacks, when V is the startup session: each
  made again with its program, after the tab that comes before it in the
  startup order ([:refilled srv before], then session.move_window). Tabs
  made before T234 closed with their programs, so a reboot could take them."
  [m srv v]
  (let [{:keys [label windows] :as spec} (:startup m)
        ;; A renamed tab keeps its block's label.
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

(defn unpark
  "M with :parked kept to view V's panes, and a parked tab (every pane
  parked in OLD, the view before) shown again whole when focus moves there,
  as when another client focuses it or a close hands focus to it, or when a
  pane opens in it (tabs.qnt focusShown and split, W615). Focus that stays
  put leaves it, so the tab whose windows just closed stays parked until
  segel focuses another window."
  [m old v]
  (if (empty? (:parked m))
    m
    (let [parked (into #{} (filter (set (view-blocks v))) (:parked m))
          blocks-of (fn [w] (map :block (:tiles w)))
          was (into {} (map (juxt :id blocks-of)) (:windows old))
          show? (fn [w]
                  (let [before (get was (:id w))]
                    (and (seq before) (every? parked before)
                         (or (and (= (:id w) (:active v)) (not= (:active old) (:active v)))
                             (not-every? parked (blocks-of w))))))]
      (assoc m :parked (reduce (fn [p w] (if (show? w) (reduce disj p (blocks-of w)) p))
                               parked (:windows v))))))

(defn set-view [m srv v]
  (let [old (get-in m [:servers srv :view])]
    (if (and old (= (:session old) (:session v)) (> (:revision old) (:revision v)))
      [m []]
      (let [m (cond-> (assoc-in m [:servers srv :view] v)
                (and old (= (:session old) (:session v))) (unpark old v)
                ;; Passing tools show no window until a revive keeps them.
                (:revive-pending m) (update :checking (fnil into #{}) (passing-tools v))
                ;; A closed block is forgotten once a view of its session lacks it.
                (and (seq (:closed m)) (= srv (:current m)))
                (update :closed #(into #{} (filter (set (view-blocks v))) %)))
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
  "Whether SRV is the account's local Rex server, which the client starts
  when it does not answer: no address and no REX_SERVER in :env."
  [m srv]
  (and (nil? (get-in m [:servers srv :address])) (nil? (get-in m [:env "REX_SERVER"]))))

(defn- current?
  "Whether GEN is SRV's current attempt and SRV is in state CONN. Every
  answer about a connection names its attempt, so a late one, from a try
  that lost or a connection already replaced, changes nothing."
  [m srv gen conn]
  (and (= gen (get-in m [:servers srv :gen])) (= conn (get-in m [:servers srv :conn]))))

(defn connect
  "Try SRV's control connection unless it is up or a try is under way: a
  new attempt GEN. brygga.main performs [:connect srv gen] and answers with
  [:connected srv gen client], [:connect-failed srv gen why], and later
  [:rex srv gen msg] from that connection."
  [m srv]
  (if (#{:up :connecting} (get-in m [:servers srv :conn]))
    [m []]
    (let [gen (inc (get-in m [:servers srv :gen] 0))]
      [(update-in m [:servers srv] assoc :conn :connecting :gen gen) [[:connect srv gen]]])))

(defn connected
  "Attempt GEN of SRV connected as CLIENT-ID. The current attempt is
  adopted ([:conn/adopt srv gen]); any other is closed ([:conn/close srv gen])."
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
  "SRV is not connected: forget its client id and view but keep its session
  to attach again, and close the current server's streams."
  [m srv]
  (let [v (get-in m [:servers srv :view])
        cur? (= srv (:current m))
        s (get-in m [:servers srv])]
    [(cond-> (update-in m [:servers srv] assoc :conn :down :lost true :client-id "" :view nil :procs {}
                        :reattach (or (:session v) (:reattach s)))
       cur? (assoc :streams {}))
     (if cur? (mapv #(vector :close-stream %) (keys (:streams m))) [])]))

(defn- reason
  "WHY for the status line: a close that gave none says so (T225: the echo
  read 'local not connected: ; starting the server')."
  [why]
  (if (str/blank? (str why)) "the server closed the connection" why))

(defn disconnected
  "SRV's control connection is gone, or could not be made (WHY): it is down,
  and the status line says when the next try is (IN-MS); connect-failed
  asks for that try."
  [m srv why in-ms]
  (let [s (get-in m [:servers srv])
        [m outs] (down m srv)]
    [(-> m
         (assoc-in [:servers srv :attempt] (inc (or (:attempt s) 0)))
         (assoc :echo (str (:label s) " not connected: " (reason why) "; retrying in "
                           (format "%.1f" (/ in-ms 1000.0)) " s")))
     outs]))

(defn retry-ms
  "The wait before connect attempt N (0 is the first retry): 250 ms,
  doubling to at most 4 s."
  [n]
  (min 4000 (* 250 (bit-shift-left 1 (min n 4)))))

(defn- failed
  "SRV is down after WHY. The local server is started, as the rex CLI does,
  so it runs with this window's environment, and tried again at once; rex
  server start is idempotent and replaces a socket a dead one left. The
  status line says so, as it says when the next try is otherwise, after
  model/retry-ms."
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
  "Attempt GEN of SRV did not connect (WHY): see failed. An attempt that is
  not the one under way changes nothing."
  [m srv gen why]
  (if (current? m srv gen :connecting) (failed m srv why) [m []]))

(defn closed
  "The connection of attempt GEN of SRV closed (WHY), such as when its
  server stopped: it is dropped ([:conn/drop srv gen]) and SRV goes the way
  of a failed connect, so the client always reattaches. The close of a
  connection that is neither SRV's live one nor its try changes nothing."
  [m srv gen why]
  (cond
    (current? m srv gen :up)
    (let [[m outs] (down m srv)
          [m more] (failed m srv why)]
      [m (-> [[:conn/drop srv gen]] (into outs) (into more))])
    ;; Its reader saw the close before brygga.main queued [:connected]: the
    ;; attempt failed, and that late [:connected] is closed as stale.
    (current? m srv gen :connecting) (failed m srv why)
    :else [m []]))

(defn rex-response [m [tk srv & more :as tag] result]
  (cond
    (= tk :reload-after) [m [[:reload]]]
    ;; A block that is not a terminal has no process; its tab keeps its number.
    (= tk :proc) (if (contains? result :error) [m []] (apply proc-answer m srv (concat more [(:ok result)])))
    ;; A connection below API revision 24 may not read the records: the process decides.
    (= tk :revive-records) (revive-records m srv (first more) (second more) (when-not (contains? result :error) (:ok result)))
    ;; Rex refused a close: its blocks are shown again.
    (and (= tk :close) (contains? result :error))
    (refresh-streams (-> m (update :closed #(reduce disj (set %) (first more))) (assoc :echo (:error result))))
    (contains? result :error)
    ;; A late request for a block a revive replaced, or the client closed, is no news.
    (let [stale (some #(str/includes? (str (:error result)) %) (concat (:replaced m) (:closed m)))]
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
                            ;; After a reconnect, the session shown before it.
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

;; ---- keys ----

(defn continuations
  "The commands bound under the pending prefix, for which-key."
  [m]
  (let [n (count (:prefix m))]
    (->> (:bindings m)
         (filter (fn [[ks _]] (and (> (count ks) n) (= (subvec ks 0 n) (:prefix m)))))
         (map (fn [[ks a]] [(str/join " " (subvec ks n)) (or (some #(when (= a (:action %)) (:title %)) (:catalogue m)) a)]))
         distinct sort vec)))

(defn open-hints
  "Tiny fingers with BLOCK focused, over SCREENS, [[block lines width] ...]:
  each pane's screen as LINES soft-wrapping at WIDTH, labelled as one set in
  that order. Each target names its :block; Shift pastes into BLOCK."
  ([m block lines width] (open-hints m block [[block lines width]]))
  ([m block screens]
   (let [ts (hints/pane-targets screens)]
     (if (empty? ts)
       (assoc m :echo "Nothing to copy on this pane.")
       (assoc m :echo (str (count ts) " hints: type one to copy, Shift to paste, Esc to quit")
              :hints {:block block :session (session-id m) :targets ts :input ""})))))

(defn- hint-screen
  "A pane's screen for tiny fingers, read: once every pane asked for is,
  they open over them all. A screen from an older ask is dropped."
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
  "The minibuffer's candidates, [label value], best first."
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

(defn- mini-key [m k]
  (let [ch (keys/chord k)
        n (count (candidates m))]
    (case ch
      ("escape" "ctrl+g") (let [pending (into {} (filter (fn [[_ o]] o)) (:pending m))]
                            [(assoc m :minibuffer nil :echo "Quit" :pending pending
                                    :invoked (select-keys (:invoked m) (keys pending)))
                             []])
      "backspace" [(update m :minibuffer #(-> % (update :input (fn [s] (subs s 0 (max 0 (dec (count s)))))) (assoc :selected 0))) []]
      "ctrl+u" [(update m :minibuffer assoc :input "" :selected 0) []]
      ("down" "ctrl+n" "tab") [(update-in m [:minibuffer :selected] #(if (zero? n) 0 (mod (inc %) n))) []]
      ("up" "ctrl+p" "shift+tab") [(update-in m [:minibuffer :selected] #(if (zero? n) 0 (mod (+ % n -1) n))) []]
      "enter" (mini-accept m)
      (if-let [t (and (not (:ctrl k)) (not (:alt k)) (not (:super k)) (:text k))]
        (if (#{"\r" "\t"} t) [m []] [(update m :minibuffer #(-> % (update :input str t) (assoc :selected 0))) []])
        [m []]))))

(declare dispatch-key)

(defn overlay
  "What the windows mode (brygga.windows) shows outside the panes for M, which
  draws no chrome: the minibuffer or tiny fingers as a pick list for segel's
  launcher, or nil. :token names the question, so an answer to an older one
  is dropped; :free asks for typed text rather than a choice."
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
  "The person's ANSWER to the overlay named TOKEN: an entry's :value, the typed
  text when it was :free, or nil when they cancelled."
  [m token answer]
  (let [o (overlay m)]
    (cond
      (or (nil? o) (not= token (:token o))) [m []]
      (nil? answer) (dispatch-key m {:key "escape"})
      (:hints m) (if-let [t (get-in m [:hints :targets (parse-long answer)])]
                   (reduce (fn [[m outs] c] (let [[m o] (hint-key m {:key (str c)})] [m (into outs o)]))
                           [(assoc-in m [:hints :input] "") []] (:hint t))
                   [(assoc m :hints nil) []])
      (:free o) (mini-accept (update m :minibuffer assoc :input answer :selected 0))
      :else (mini-accept (update m :minibuffer assoc :input "" :selected (or (parse-long answer) 0))))))

(defn renderer-mode
  "brygga-render's mode line for pane BLOCK: BITS 1, its program wants mouse
  reports, and 2, it is scrolled into its history."
  [m block bits]
  [(assoc-in m [:panes block] {:mouse (odd? bits) :scrolled (pos? (bit-and bits 2))}) []])

(def close-exited-ms
  "How long after a pane's program exits normally the client closes the
  pane. At a reboot the system's last SIGTERM ends the client within this
  time, so a program that exits in that same kill leaves its pane for the
  next boot."
  500)

(defn child-exited
  "Pane BLOCK's program on SRV (the current server when not given) exited
  with CODE, as its stream or a block event says. Its block is kept open
  (keep-open), so the client closes it close-exited-ms later when CODE is
  an exit status. A program a signal ended (CODE -1) leaves its pane."
  ([m block code] (child-exited m (:current m) block code))
  ([m srv block code]
   (let [m (assoc-in m [:panes block :exited] code)]
     (cond
       (or (contains? (:closing m) block) (contains? (:closed m) block)) [m []]
       (and (int? code) (>= code 0))
       [(update m :closing (fnil conj #{}) block) [[:after close-exited-ms [:close-exited srv block]]]]
       :else [(assoc m :echo "A pane's program was ended by a signal; Alt+Space w d closes the pane.") []]))))

(defn close-exited
  "Close BLOCK, whose program exited close-exited-ms ago, if SRV's view
  still holds it."
  [m srv block]
  (let [v (get-in m [:servers srv :view])
        m (update m :closing (fnil disj #{}) block)]
    (if (and v (some #{block} (view-blocks v)))
      [(update m :replaced (fnil conj #{}) block)
       (vec (for [[mt p] (close-calls v {:block block} (shown-windows m v))] [:rex srv mt p [:effect]]))]
      [m []])))

(defn selected-text
  "The text of LINES between two cells [col row], in reading order, each
  line's trailing blanks trimmed."
  [lines a z]
  (let [[[c0 r0] [c1 r1]] (sort-by (fn [[c r]] [r c]) [a z])]
    (str/join "\n" (for [r (range r0 (inc r1)) :let [l (get lines r "")]]
                       (str/trimr (subs l (min (count l) (if (= r r0) c0 0)) (min (count l) (if (= r r1) (inc c1) (count l)))))))))

(defn mouse
  "A mouse report {:button :kind} that HIT [block col row] in a pane's
  content (col and row nil on its title or border; HIT nil off every pane).
  A press focuses its pane. A program that asked for mouse reports, such as
  Vim or jjui, gets them; else the wheel scrolls the pane's history, a left
  drag selects, a release copies the selection ([:read-text [:select ..]]),
  and a middle press pastes."
  [m hit {:keys [button kind]}]
  (let [sid (session-id m)
        srv (:current m)
        ;; One line per wheel report: Ghostty already sends one report per line,
        ;; scaled by its mouse-scroll-multiplier, the one knob for scroll speed.
        wheel (when (<= 64 button 65) (if (= 64 button) -1 1))
        drag (pos? (bit-and button 32))
        btn (case (bit-and button 3) 0 "left" 1 "middle" 2 "right" "none")
        [block px py] hit
        focus (when (and (= kind :press) block (not wheel) (not drag) (not= block (focused-block m)))
                [:rex srv "session.focus_block" {:session_id sid :block_id block} [:effect]])
        [m2 outs] (cond
                   (or (nil? hit) (nil? py))
                   [(cond-> m (= kind :release) (assoc :selection nil)) []]
                   (get-in m [:panes block :mouse])
                   [m [[:rex srv "block.event"
                        {:session_id sid :block_id block
                         :event (cond wheel {:type "wheel" :payload {:x px :y py :delta_y wheel :delta_mode "line"}}
                                      drag {:type "mouse" :payload {:action "motion" :button btn :buttons {btn true} :x px :y py}}
                                      :else {:type "mouse" :payload {:action (name kind) :button btn :x px :y py}})}
                        [:ignore]]]]
                   wheel [m [[:scroll block wheel]]]
                   (and (= kind :press) (not drag) (= btn "left")) [(assoc m :selection [block [px py] [px py]]) []]
                   (and drag (= block (first (:selection m)))) [(assoc-in m [:selection 2] [px py]) []]
                   (and (= kind :press) (= btn "middle")) [m [[:paste srv sid block nil]]]
                   (= kind :release)
                   (let [[b a z] (:selection m)]
                     (if (or (nil? b) (= a z))
                       [(assoc m :selection nil) []]
                       [m [[:read-text [:select b a z] b]]]))
                   :else [m []])]
    (if sid
      [m2 (cond->> outs focus (into [focus]))]
      [m []])))

(defn text-read
  "brygga-render's answer to [:read-text WHAT block]: BLOCK's screen as LINES,
  soft-wrapping at COLS. Tiny fingers open on it, or the selection is copied."
  [m [what & args] lines cols]
  (case what
    :hints [(hint-screen m (first args) lines cols) []]
    :select (let [[_ a z] args text (selected-text lines a z)]
              [(assoc m :echo (str "Copied " (count text) " characters")) [[:clipboard text]]])
    [m []]))

(defn- dispatch-key [m k]
  (let [ch (keys/chord k)]
    (cond
      (:hints m) (hint-key m k)
      (and (:doc m) (or (#{"escape" "q" "ctrl+g"} ch))) [(assoc m :doc nil) []]
      (:minibuffer m) (mini-key m k)
      (and (empty? (:prefix m)) (= ch mx-key)) [(assoc m :minibuffer {:mode {:kind :mx} :input "" :selected 0}) []]
      (and (seq (:prefix m)) (#{"escape" "ctrl+g"} ch)) [(assoc m :prefix [] :echo "Quit") []]
      :else
      (let [sq (conj (:prefix m) ch)
            bound (some (fn [[ks a]] (when (= ks sq) a)) (:bindings m))]
        (cond
          bound (let [m (assoc m :prefix [] :echo "")]
                  (if-let [id (some #(when (= bound (:action %)) (:id %)) (:catalogue m))]
                    (invoke m id {} nil)
                    [(assoc m :echo (str bound " is not a command")) []]))
          (some (fn [[ks _]] (and (> (count ks) (count sq)) (= (subvec ks 0 (count sq)) sq))) (:bindings m))
          [(assoc m :prefix sq :echo (str (str/join " " sq) "-")) []]
          (seq (:prefix m)) [(assoc m :prefix [] :echo (str (str/join " " sq) " is undefined")) []]
          :else (if-let [sid (session-id m)]
                  [m [(rex m "client.key" (cond-> {:session_id sid :key (keys/to-rex k)}
                                             (focused-block m) (assoc :block_id (focused-block m)))
                          [:ignore])]]
                  [m []]))))))

(defn key
  "One key press K. Typing into a pane scrolled into its history follows the
  output again ([:scroll-bottom block] for brygga-render), and any key drops
  the selection."
  [m k]
  (let [fb (focused-block m)
        bottom (when (and (nil? (:minibuffer m)) (nil? (:hints m)) fb (get-in m [:panes fb :scrolled]))
                 [[:scroll-bottom fb]])
        [m outs] (dispatch-key (assoc m :selection nil) k)]
    [m (into (vec bottom) outs)]))
