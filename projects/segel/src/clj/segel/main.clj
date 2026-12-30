(ns segel.main
  "Main compositor event loop, Zig error boundary, IPC Clojure/EDN evaluator,
  live ~/.config/segel/init.clj hot-reload, and public scripting API."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [segel.clipboard :as clip]
            [segel.compat :as compat]
            [segel.core :as core]
            [segel.default :as defaults]
            [segel.facts :as sfacts]
            [segel.keys :as keys]
            [segel.state :as state]
            [segel.ui :as ui]))

(defonce wm (atom (state/initial-state)))
(defonce keyreg (atom (keys/make-registry)))
(defonce ui-state
  (atom {:notifications []
         :osd nil
         :osd-until 0
         :launcher nil
         :leader-panel nil
         :winhints nil
         :ipc-reply nil
         :error-msg nil}))

(defonce ^:private last-config-mtime (atom nil))

(defn config-path []
  (let [xdg (or (System/getenv "XDG_CONFIG_HOME")
                (str (System/getenv "HOME") "/.config"))]
    (str xdg "/segel/init.clj")))

(defn state-db-path
  "segel.db in the state folder. A vela.db left by vela, segel's old name, is
  renamed with its -wal and -shm."
  []
  (let [xdg (or (System/getenv "XDG_STATE_HOME")
                (str (System/getenv "HOME") "/.local/state"))
        dir (str xdg "/segel")
        db (str dir "/segel.db")
        old (str xdg "/vela")]
    (when (and (not (fs/exists? dir)) (fs/directory? old) (not (fs/sym-link? old)))
      (try (fs/move old dir)
           (fs/create-sym-link old "segel")
           (catch Exception _ nil)))
    (try (fs/create-dirs dir) (catch Exception _ nil))
    (when (and (not (fs/exists? db)) (fs/exists? (str dir "/vela.db")))
      (doseq [suffix ["" "-wal" "-shm"]]
        (try (when (fs/exists? (str dir "/vela.db" suffix))
               (fs/move (str dir "/vela.db" suffix) (str db suffix)))
             (catch Exception _ nil))))
    db))

(defonce ^:private last-sync (atom {}))

(defonce ^:private dropdown-leaving-at (atom nil))

(defonce chrome-tabs (atom {:tabs [] :window-id nil}))
(defonce ^:private chrome-icon-slots (atom {:by-key {} :next 1}))

(defn- alloc-icon-slot! [k b64]
  (when (and (string? k) (not (str/blank? k)))
    (or (get-in @chrome-icon-slots [:by-key k])
        (when (and (string? b64) (not (str/blank? b64)))
          (let [slot (:next @chrome-icon-slots)]
            (when (core/upload-icon! slot b64)
              (swap! chrome-icon-slots
                     (fn [{:keys [by-key next]}]
                       (let [by-key (into {} (remove #(= slot (val %)) by-key))]
                         {:by-key (assoc by-key k slot)
                          :next (if (>= next 64) 1 (inc next))})))
              slot))))))

(declare sync-scene!)

(defn set-chrome-tabs!
  "Update the vertical Chrome rail's tab list and upload any new base64 PNG icons.
  Called over IPC by ext-reload whenever Chrome's tabs change."
  [{:keys [tabs icons window-id]}]
  (doseq [[k b64] icons]
    (alloc-icon-slot! (name k) b64))
  (let [by-key (:by-key @chrome-icon-slots)
        mapped (mapv (fn [t]
                       (let [ik (:icon-key t)
                             slot (when ik (get by-key ik))]
                         (cond-> t slot (assoc :icon slot))))
                     (or tabs []))]
    (reset! chrome-tabs {:tabs mapped :window-id window-id})
    (sync-scene!)
    (count mapped)))

(defn set-page-fullscreen!
  "Give a chromeless Chrome window the whole output while its page is
  fullscreen (state/set-page-fullscreen). Called over IPC by ext-reload."
  [report]
  (let [before @wm]
    (when (not= before (swap! wm state/set-page-fullscreen report))
      (sync-scene!)))
  nil)

(defn toggle-chrome-shell!
  "Toggle tiled-fullscreen chromeless Chrome mode and its vertical glass rail."
  []
  (swap! wm state/toggle-chrome-shell)
  (sync-scene!)
  (not (:chrome-shell-disabled @wm)))

(defn sync-scene!
  "Commit active workspace layout + unified Dusk UI tree to Zig atomically.
  Only what changed goes to Zig: a title or an overlay does not re-commit the
  layout (each commit redraws the screen and its blur), and windows that do
  not show are sized ahead for their workspace or tab."
  []
  (let [st (swap! wm state/settle-dropdown)]
    (cond
      (not (get-in st [:dropdown :leaving])) (reset! dropdown-leaving-at nil)
      (nil? @dropdown-leaving-at) (reset! dropdown-leaving-at (core/clock-us))))
  (let [st @wm
        solved (state/solve-active st)
        ui-s @ui-state
        labels (apply merge (vals (:ws-tab-labels st)))
        tree (ui/build-ui-tree
              (assoc ui-s
                     :tab-bars (:tab-bars solved)
                     :chrome-rails (:chrome-rails solved)
                     :chrome-tabs @chrome-tabs
                     :windows (reduce-kv (fn [ws id l] (if (contains? ws id) (assoc-in ws [id :title] l) ws))
                                         (:windows st) (or labels {})))
              (:output st))
        prev @last-sync
        lkey (state/layout-key st)]
    (when (not= (:windows solved) (:layout prev))
      (core/commit-layout! (:windows solved)))
    (when (not= tree (:tree prev))
      (core/commit-ui! tree))
    (core/focus! (or (:focused st) 0))
    (when (not= lkey (:layout-key prev))
      (core/preconfigure! (state/hidden-placements st)))
    (reset! last-sync {:layout (:windows solved) :tree tree :layout-key lkey})
    solved))

(defn resync!
  "Send the whole scene to Zig again, as after an output change."
  []
  (reset! last-sync {})
  (sync-scene!))

(defn windows [] (vec (vals (:windows @wm))))
(defn active-workspace [] (:active-ws @wm))
(defn focused [] (:focused @wm))
(defn perf [] (core/perf))

(defn set-annotations!
  "Replaces the marks drawn over every window, at most 64. An op is
  {:kind :ring :x :y :r}, {:kind :box :x :y :w :h},
  {:kind :arrow :x1 :y1 :x2 :y2} or {:kind :label :x :y :label}, in the logical
  px of `windows`; each takes :label and :color, a \"#rrggbb\", \"#rrggbbaa\"
  or a u32 ARGB. They take no input, and Escape clears them. A bad op throws
  and leaves the marks as they were."
  [ops]
  {:ok true :count (core/set-annotations! ops)})

(defn clear-annotations! []
  (core/set-annotations! nil)
  {:ok true})

(defn annotations [] (core/annotations))

(defn frame-state
  "What the screen shows: :frame-hash, 16 hex digits that change when windows,
  their contents, segel's UI or the focus do, but not with the pointer or the
  annotations; :damage-seq, how many frames were composed; :focused-window.
  With a window ID the hash is of that window, what covers it and the focus:
  other windows do not change it, nor does the cursor of a terminal that draws
  through SGTG. It is nil when the screen does not show the window."
  ([] (assoc (core/frame-state)
             :focused-window (get-in @wm [:windows (:focused @wm)])))
  ([id] (assoc (core/frame-state id)
               :focused-window (get-in @wm [:windows (:focused @wm)]))))

(defn window-damage
  "Window-local damage rectangles committed for window ID since SINCE-SEQ:
  {:seq <damage-seq> :overflowed <bool> :rects [{:x :y :w :h} ...]}."
  [id since-seq]
  (core/window-damage id since-seq))

(defn agent-seat-state
  ":active when armed, :preempted when the person has used a key, the pointer
  or the touchpad since."
  []
  (core/agent-seat-state))

(defn set-agent-seat!
  "Arms the agent seat, clearing :preempted, or disarms it. agent-key!,
  agent-pointer! and agent-click! are dropped unless it is armed and not
  preempted. Arming takes TOKEN, a biogate CapTokenV1 for cua_live_control as
  384 hex digits, good once. Returns agent-seat-state, with :refused, the
  reason, when the token does not arm it; the seat then stays as it was."
  ([on?] (core/set-agent-seat! (boolean on?)))
  ([on? token] (core/set-agent-seat! (boolean on?) token)))

(defn agent-key!
  "Presses and releases an evdev keycode in the focused window with mods
  (shift 1, ctrl 2, alt 4, super 8). False when dropped."
  [mods keycode]
  (core/agent-key! mods keycode))

(defn agent-pointer!
  "Moves the pointer to logical x y. False when dropped."
  [x y]
  (core/agent-pointer! x y))

(defn agent-click!
  "Clicks an evdev button (left 272) under the pointer. False when dropped."
  [button]
  (core/agent-click! button))

(defn agent-button!
  "Presses or releases an evdev button (left 272, right 273, middle 274) under
  the pointer. Held buttons are released on disarm or physical preemption.
  False when dropped."
  [button pressed?]
  (core/agent-button! button (boolean pressed?)))

(defn agent-scroll!
  "Emits pointer wheel scroll (dx, dy) under the pointer. False when dropped."
  [dx dy]
  (core/agent-scroll! (double dx) (double dy)))

(def await-place-ms
  "How long a window an :await-place rule holds waits for a reconcile
  before it shows anyway."
  1500)

(defn- release-awaiting! []
  (when (seq (:awaiting @wm))
    (let [before @wm]
      (swap! wm state/release-awaiting (System/currentTimeMillis) await-place-ms)
      (when-not (identical? before @wm) (sync-scene!)))))

(defn- broadcast-focus-if-changed! [prev]
  (let [cur (:focused @wm)]
    (when (and cur (not= prev cur))
      (core/ipc-broadcast! (str (pr-str {:event :window-focus :id cur}) "\n")))))

(defn focus! [id]
  (let [prev (:focused @wm)]
    (swap! wm state/focus-window id)
    (sync-scene!)
    (broadcast-focus-if-changed! prev)
    id))

(defn focus-tab-pane!
  "Activate TAB-ID's tab and focus its most recently focused non-floating pane."
  [tab-id]
  (let [prev (:focused @wm)]
    (swap! wm state/focus-tab tab-id)
    (sync-scene!)
    (broadcast-focus-if-changed! prev)
    (:focused @wm)))

(defn switch-workspace! [ws]
  (let [prev (:focused @wm)]
    (swap! wm state/switch-workspace ws)
    (sync-scene!)
    (broadcast-focus-if-changed! prev)
    ws))

(defn move-window-to-workspace! [id ws]
  (when id
    (let [old-ws (get-in @wm [:windows id :ws])]
      (swap! wm state/move-to-workspace id ws)
      (sync-scene!)
      (let [new-ws (get-in @wm [:windows id :ws])]
        (when (and new-ws (not= old-ws new-ws))
          (core/ipc-broadcast! (str (pr-str {:event :window-move :id id :ws new-ws}) "\n"))))
      :ok)))

(defn move-to-workspace! [ws]
  (when-let [id (:focused @wm)]
    (move-window-to-workspace! id ws)))

(defn stashed
  "The windows a :stash rule holds unseen, as {:id :class :title ...}."
  []
  (state/stashed @wm))

(defn unstash!
  "Show stashed window ID on the active workspace with the focus (Cmd+I's
  popup, started ahead). Nil when ID is not stashed."
  [id]
  (when (get-in @wm [:stashed id])
    (let [prev (:focused @wm)]
      (swap! wm state/unstash id)
      (sync-scene!)
      (let [{:keys [class title tag]} (get-in @wm [:windows id])]
        (core/ipc-broadcast! (str (pr-str {:event :window-map :id id :class class :title title :tag tag}) "\n")))
      (broadcast-focus-if-changed! prev)
      id)))

(defn set-rule!
  "Add or replace a named window rule (accepting regex or pattern string)."
  [rule]
  (let [rule (cond-> rule
               (string? (:class rule)) (update :class re-pattern)
               (string? (:title rule)) (update :title re-pattern)
               (string? (:tag rule)) (update :tag re-pattern))]
    (swap! wm state/set-rule rule)
    :ok))

(defonce ^:private dropdown-launch (atom nil))

(defn set-dropdown!
  "Make windows of CLASS (a regex or pattern string) the drop-down terminal:
  LAUNCH (a fn) starts one when toggle-dropdown! finds none; HEIGHT is the
  share of the screen it covers from the top (0.5), MS its slide (360; 0 at
  once)."
  [{:keys [class launch height ms]}]
  (set-rule! {:name "dropdown" :class class :dropdown true})
  (reset! dropdown-launch launch)
  (swap! wm update :opts merge (cond-> {} height (assoc :drop-height height) ms (assoc :drop-ms ms)))
  (resync!)
  :ok)

(defn dropdown
  "The drop-down's state: its windows (:ids, the last one shows), :shown,
  :leaving (sliding up)."
  []
  (select-keys (:dropdown @wm) [:ids :shown :leaving :want :return]))

(defn toggle-dropdown!
  "Bring the drop-down terminal down over everything, or send it back up
  and give the focus back. With none open yet, set-dropdown!'s :launch
  starts one, which comes down as it maps."
  []
  (let [prev (:focused @wm)
        launch @dropdown-launch]
    (when (or launch (state/dropdown-current @wm))
      (swap! wm state/toggle-dropdown)
      (when (and launch (get-in @wm [:dropdown :want]))
        (launch))
      (sync-scene!)
      (broadcast-focus-if-changed! prev))
    (:shown (dropdown))))

(defn release-dropdown!
  "Take the drop-down out of the layout once its slide up is over (main's
  loop calls it every step)."
  []
  (when-let [at @dropdown-leaving-at]
    (when (>= (core/clock-us)
              (+ at (* 1000 (+ (state/drop-ms @wm) 40))))
      (swap! wm state/release-dropdown)
      (sync-scene!))))

(defn focus-dir! [dir]
  (let [prev (:focused @wm)]
    (swap! wm state/focus-direction dir)
    (sync-scene!)
    (broadcast-focus-if-changed! prev)))

(defn move-dir! [dir]
  (swap! wm state/swap-direction dir)
  (sync-scene!))

(defn toggle-float! []
  (when-let [id (:focused @wm)]
    (swap! wm state/toggle-float id)
    (sync-scene!)))

(defn toggle-fullscreen! []
  (when-let [id (:focused @wm)]
    (swap! wm state/toggle-fullscreen id)
    (sync-scene!)))

(defn close-focused! []
  (when-let [id (:focused @wm)]
    (core/close! id)))

(defn reconcile-kaj!
  "Declarative Kaj tab-group reconciliation callable directly over segel.sock."
  [spec]
  (let [prev (:focused @wm)]
    (swap! wm state/reconcile-kaj-tabs spec)
    (sync-scene!)
    (broadcast-focus-if-changed! prev)
    :ok))

(defn reconcile-kaj-auto!
  "Single-round-trip atomic Kaj reconciliation: resolves `home` workspace and
  `ours?` focus ownership directly from live segel state inside one transaction,
  eliminating multi-RTT hyprctl queries and TOCTOU races."
  [{:keys [known ours remembered raise? tabs tiled] :as spec}]
  (let [st @wm
        wins-map (:windows st)
        shown (vec (concat tabs tiled))
        known-set (set known)
        awaiting (:awaiting st)
        placed-known (remove awaiting (filter known-set shown))
        pick-home (fn [ids]
                    (let [wss (keep #(get-in wins-map [% :ws]) ids)
                          freqs (frequencies wss)]
                      (when (seq wss)
                        (reduce (fn [best w] (if (> (freqs w) (freqs best)) w best)) wss))))
        ws (or (pick-home placed-known)
               (when remembered (parse-long (str remembered)))
               (when (some awaiting shown) (:kaj-home-ws st))
               (pick-home (filter known-set shown))
               (pick-home shown)
               (:kaj-home-ws st)
               (:active-ws st)
               1)
        f (:focused st)
        ours-set (set ours)
        ours? (boolean (or raise?
                           (contains? ours-set f)
                           (and (nil? f)
                                (some #(= (:active-ws st) (get-in wins-map [% :ws])) ours-set))))
        prev f]
    (swap! wm state/reconcile-kaj-tabs (assoc spec :workspace ws :ours? ours?))
    (sync-scene!)
    (broadcast-focus-if-changed! prev)
    {:ok true :home (str ws)}))

(defn snapshot-for-reload!
  "Record currently open windows matching SPEC ({:classes [...] :tags [...]})
  into :restore for TTL-MS (default 30 s) so an external app reload/respawn
  remaps them onto their original workspace instead of (:active-ws @wm)."
  ([spec] (snapshot-for-reload! spec 30000))
  ([spec ttl-ms]
   (swap! wm state/snapshot-windows-for-restore spec (System/currentTimeMillis) ttl-ms)
   {:ok true :restore-count (count (:restore @wm))}))

(defn set-layout!
  "Set an explicit declarative layout tree for workspace WS (defaults to active)."
  ([tree] (set-layout! (:active-ws @wm) tree))
  ([ws tree]
   (swap! wm assoc-in [:ws-trees ws] tree)
   (sync-scene!)
   :ok))

(def history-limit 100)

(defonce ^:private session (delay (System/currentTimeMillis)))

(defn remember
  "HISTORY with ITEM in front: one replacing an item of the same id and
  session moves up in its place, and only the newest LIMIT stay."
  [history item limit]
  (vec (take limit (cons item (remove #(= (select-keys % [:id :session]) (select-keys item [:id :session])) history)))))

(defn forget
  "HISTORY without notification ID shown at AT (every one of ID when AT is nil)."
  [history id at]
  (vec (remove #(and (= (:id %) id) (or (nil? at) (= (:at %) at))) history)))

(defn- history-path []
  (str (fs/parent (state-db-path)) "/notifications.edn"))

(defonce ^:private history
  (delay (atom (or (try (let [h (read-string (slurp (history-path)))] (when (vector? h) h))
                        (catch Exception _ nil))
                   []))))

(defn- save-history! [h]
  (try (spit (history-path) (pr-str h)) (catch Exception _ nil))
  h)

(defn notification-history
  "The notifications shown, newest first, up to history-limit."
  []
  @@history)

(defn forget-notification!
  "Drops notification ID shown at AT from the history, and ID from the screen."
  [id & [at]]
  (save-history! (swap! @history forget id at))
  (swap! ui-state update :notifications #(vec (remove (fn [n] (= (:id n) id)) %)))
  (sync-scene!)
  :ok)

(defn clear-notification-history!
  "Empties the history and the toasts on screen."
  []
  (save-history! (reset! @history []))
  (swap! ui-state assoc :notifications [])
  (sync-scene!)
  :ok)

(defonce ^:private local-notif-id (atom 4999))

(defn- next-local-notif-id []
  (swap! local-notif-id #(let [n (inc %)] (if (>= n ui/click-band-size) 5000 n))))

(defn- non-blank [s]
  (when (and (string? s) (not (str/blank? s))) s))

(defn notify! [summary body & {:keys [id urgency timeout-ms app transient? action-key action-label action-cmd dbus?]
                               :or {urgency 1 timeout-ms -1}}]
  (let [nid (or id (next-local-notif-id))
        effective-ms (cond
                       (nil? timeout-ms) 5000
                       (neg? timeout-ms) 5000
                       :else timeout-ms)
        expires-at (when (pos? effective-ms) (+ (System/currentTimeMillis) effective-ms))
        item (cond-> {:id nid :summary (or summary "") :body (or body "") :urgency urgency :expires-at expires-at}
               (non-blank app) (assoc :app app)
               dbus? (assoc :dbus? true)
               (non-blank action-key) (assoc :action-key action-key)
               (non-blank action-label) (assoc :action-label action-label)
               (non-blank action-cmd) (assoc :action-cmd action-cmd))]
    (swap! ui-state update :notifications
           (fn [ns]
             (vec (take 8 (cons item (remove #(= (:id %) nid) ns))))))
    (when-not transient?
      (save-history! (swap! @history remember
                            (-> item
                                (dissoc :expires-at :dbus? :action-key)
                                (assoc :at (System/currentTimeMillis) :session @session))
                            history-limit)))
    (sync-scene!)
    nid))

(defn dismiss-notification!
  ([id] (dismiss-notification! id nil))
  ([id reason]
   (let [cur (first (filter #(= (:id %) id) (:notifications @ui-state)))]
     (swap! ui-state update :notifications #(vec (remove (fn [n] (= (:id n) id)) %)))
     (when (and reason (:dbus? cur))
       (when-let [f (resolve 'segel.core/dbus-notification-closed!)]
         (@f id reason)))
     (sync-scene!))))

(defn activate-notification! [id]
  (let [cur (first (filter #(= (:id %) id) (:notifications @ui-state)))]
    (cond
      (non-blank (:action-cmd cur))
      (defaults/spawn! "sh" "-c" (:action-cmd cur))

      (and (:dbus? cur) (non-blank (:action-key cur)))
      (when-let [f (resolve 'segel.core/dbus-action-invoked!)]
        (@f id (:action-key cur))))
    (dismiss-notification! id 2)))

(defn show-osd! [label percent muted?]
  (swap! ui-state assoc
         :osd {:label label :percent percent :muted? muted?}
         :osd-until (+ (System/currentTimeMillis) 1400))
  (sync-scene!))

(defn- finish-ipc-reply! [val]
  (let [[old _] (swap-vals! ui-state assoc :ipc-reply nil)]
    (when-let [client-idx (:ipc-reply old)]
      (core/ipc-reply! client-idx (pr-str {:ok true :value val})))))

(defn- end-overlay!
  "Answer whoever waits on the open overlay, and free the image viewer's
  picture, which can hold hundreds of megabytes."
  []
  (finish-ipc-reply! nil)
  (when (:viewer (first (swap-vals! ui-state assoc :viewer nil)))
    (core/viewer-clear!)))

(defn close-overlays! []
  (end-overlay!)
  (swap! ui-state assoc :launcher nil :winhints nil :region-picker nil :leader-panel nil :hud nil)
  (core/set-overlay-grab! false)
  (core/set-overlay-pointer-grab! false)
  (core/set-leader-active! nil)
  (sync-scene!))

(defn default-palette-entries []
  (concat
   (for [w (sort-by (comp not :urgent) (vals (:windows @wm)))]
     {:label (str (when (:urgent w) "● ") (:class w) " — " (:title w))
      :keys (str "ws " (:ws w) (when (:urgent w) " · wants attention"))
      :source "win"
      :on-select #(focus! (:id w))})
   (for [b (:bindings @keyreg)]
     {:label (:label b)
      :keys (:chord b)
      :source "segel"
      :on-select (fn []
                   (when-let [f (get-in @keyreg [:actions (:id b) :on-press])]
                     (f)))})))

(defn open-palette!
  "Open the palette on ITEMS under PROMPT. OPTS: :on-pick gets the picked
  item's :value (else its :on-select runs); :free gives it the typed text
  when nothing matches; :secret draws the typed text as dots, for a password;
  :id names the palette for update-palette!."
  ([] (open-palette! (vec (default-palette-entries)) "Command Palette" nil))
  ([items prompt] (open-palette! items prompt nil))
  ([items prompt opts]
   (end-overlay!)
   (let [items (vec items)]
     (swap! ui-state assoc
            :launcher {:items items
                       :matches (ui/rank-entries items "")
                       :query ""
                       :selected 0
                       :prompt prompt
                       :free (boolean (:free opts))
                       :secret (boolean (:secret opts))
                       :id (:id opts)
                       :on-pick (:on-pick opts)
                       :on-query (:on-query opts)}
            :winhints nil :region-picker nil :leader-panel nil :hud nil
            :ipc-reply (:ipc-reply opts))
     (core/set-overlay-grab! true)
     (core/set-overlay-pointer-grab! false)
     (sync-scene!)
     :open)))

(defn update-palette!
  "Give the open palette named ID new ITEMS, for a list that fills in while
  it shows. The typed text stays, and so does the selection, by its item's
  :value. True when that palette was open."
  [id items]
  (if (and id (= id (:id (:launcher @ui-state))))
    (do (swap! ui-state update :launcher ui/refresh-launcher items)
        (sync-scene!)
        true)
    false))

(defonce ^:private hud-session
  (atom {:gen 0 :open? false :opts nil :data nil}))

(defn- merge-hud-data
  "OLD with NEW over it, a section replacing the one with its :id in place
  (or added at the end), so a feed may push some sections at a time."
  [old new]
  (let [secs (reduce (fn [acc s]
                       (if-let [i (first (keep-indexed (fn [i o] (when (= (:id o) (:id s)) i)) acc))]
                         (assoc acc i s)
                         (conj acc s)))
                     (vec (:sections old)) (:sections new))]
    (assoc (merge old (dissoc new :sections)) :sections secs)))

(defn hud-open?
  "Whether the HUD shows: opened and not since closed, by its keys or by any
  close of the overlays (another overlay opening, a config error)."
  []
  (boolean (and (:open? @hud-session) (:hud @ui-state))))

(defn hud-update!
  "Show DATA ({:title :note :sections [{:id :title :rows [...]}] :keys
  [[key label]]}, merged over what shows) when the HUD from opening GEN is
  still open. True while it is, so the feed keeps going; false otherwise, its
  cue to exit."
  [gen data]
  (let [{g :gen} @hud-session]
    (if (and (hud-open?) (= g gen))
      (let [d (merge-hud-data (:data @hud-session) data)]
        (swap! hud-session assoc :data d)
        (swap! ui-state assoc :hud d)
        (sync-scene!)
        true)
      false)))

(defn close-hud! []
  (let [[old _] (swap-vals! hud-session assoc :open? false)]
    (when (:open? old) (close-overlays!))))

(defn open-hud!
  "Open the HUD: OPTS {:title :feed argv :chord :on-key}. It draws the last
  data at once and starts the feed with --gen N appended; the feed pushes
  with hud-update! until that answers false. OPTS' :chord (the chord bound to
  it) or Esc closes it, any other key goes to :on-key."
  [opts]
  (close-overlays!)
  (let [{:keys [gen]} (swap! hud-session (fn [s] (assoc s :gen (inc (:gen s)) :open? true :opts opts)))
        data (merge {:title (or (:title opts) "HUD") :sections []}
                    (:data @hud-session)
                    (when-not (:data @hud-session) {:note "gathering…"}))]
    (end-overlay!)
    (swap! ui-state assoc :hud data :launcher nil :winhints nil :region-picker nil :leader-panel nil)
    (core/set-overlay-grab! true)
    (core/set-overlay-pointer-grab! false)
    (sync-scene!)
    (when-let [feed (seq (:feed opts))]
      (apply defaults/spawn! (concat feed ["--gen" (str gen)])))
    gen))

(defn toggle-hud!
  "Open the HUD with OPTS, or close it when it shows."
  [opts]
  (if (hud-open?) (close-hud!) (open-hud! opts)))

(defn- chord-of? [chord {:keys [keycode ctrl? shift? alt? super?]}]
  (when chord
    (let [{:keys [mods] kc :keycode} (try (keys/parse-chord chord) (catch Exception _ nil))]
      (and kc (= kc keycode)
           (= mods (cond-> 0 shift? (bit-or 1) ctrl? (bit-or 2) alt? (bit-or 4) super? (bit-or 8)))))))

(defn- handle-hud-key! [{:keys [key char] :as k}]
  (let [{:keys [chord on-key]} (:opts @hud-session)]
    (cond
      (or (= key "escape") (chord-of? chord k)) (close-hud!)
      (and on-key (or char key)) (on-key (str/lower-case (or char key))))))

(defn- clipboard-entries [query]
  (let [hits (mapv (fn [e]
                     (assoc e :on-select
                            (fn []
                              (core/clipboard-set! (:value e))
                              ;; Shift+Insert (Shift=1, KEY_INSERT=110) delivered on the focused
                              ;; client's Wayland socket right after wl_data_device.selection.
                              (core/send-key! 1 110))))
                   (clip/search query))]
    (if (str/blank? query)
      (conj hits {:label "Clear clipboard history"
                  :value ::wipe
                  :source "clip"
                  :on-select (fn []
                               (clip/wipe!)
                               (core/clipboard-clear!))})
      hits)))

(defn- act-viewer!
  "Do OP (:keep, :in, :out, :fit, :actual, :left, :right, :up or :down) to the
  viewer's image."
  [op]
  (let [[w h] (:image (ui/viewer-size (:output @wm)))]
    (swap! ui-state update :viewer merge (core/viewer-act! (name op) w h))
    (sync-scene!)))

(defn- viewer-failed!
  "Show ERROR for the viewer's image. Failing the first image closes the
  viewer and answers the waiting IPC client with the error instead."
  [error]
  (let [{:keys [paths index first?]} (:viewer @ui-state)]
    (if first?
      (let [client-idx (:ipc-reply @ui-state)]
        (swap! ui-state assoc :ipc-reply nil)
        (close-overlays!)
        (when client-idx
          (core/ipc-reply! client-idx (pr-str {:ok false :error (str (nth paths index) ": " error)}))))
      (swap! ui-state update :viewer assoc :error error :loading nil))))

(defn- show-viewer-image!
  "Start loading the image at INDEX of the viewer's paths on a worker thread,
  keeping the zoom and pan when KEEP?. poll-viewer! shows it once decoded."
  [index keep?]
  (let [error (:error (core/viewer-load! (nth (:paths (:viewer @ui-state)) index) keep?))]
    (swap! ui-state update :viewer
           #(assoc (select-keys % [:paths :title :first? :detach?]) :index index :loading (when-not error true)))
    (when error (viewer-failed! error))))

(defn poll-viewer!
  "Take the viewer's finished load, if any, onto the screen."
  []
  (when (:loading (:viewer @ui-state))
    (when-let [{:keys [error] :as image} (core/viewer-poll!)]
      (if error
        (viewer-failed! error)
        (let [detach? (:detach? (:viewer @ui-state))]
          (swap! ui-state update :viewer assoc :loading nil :first? nil :detach? nil :error nil :image image)
          (act-viewer! :keep)
          (when detach? (finish-ipc-reply! nil)))))))

(defn open-image!
  "Open the image viewer on IMAGE: a path, or {:paths [...] :index 0 :title
  ...}, where :title takes the file name's place and :ipc-reply is the IPC
  client to answer when the viewer closes. Returns {:ok true}, or
  {:ok false :error ...} with nothing opened when that image cannot load."
  [image]
  (let [{:keys [paths index title ipc-reply detach?]} (if (string? image) {:paths [image]} image)
        detach? (when (map? image) (:detach? image))
        paths (vec paths)
        index (or index 0)]
    (if-not (and (seq paths) (every? string? paths) (contains? paths index))
      {:ok false :error "no such image in :paths"}
      (do
        (close-overlays!)
        (swap! ui-state assoc :viewer {:paths paths :index index :title title :first? true :detach? detach?}
               :ipc-reply ipc-reply)
        (core/set-overlay-grab! true)
        (show-viewer-image! index false)
        {:ok true}))))

(defn- handle-viewer-key! [{:keys [key char ctrl? alt? super?]}]
  (let [{:keys [paths index over-x]} (:viewer @ui-state)
        step! (fn [d] (when (next paths) (show-viewer-image! (mod (+ index d) (count paths)) false)))]
    (cond
      (or ctrl? alt? super?) nil
      (or (= key "escape") (= char "q")) (close-overlays!)
      (#{"+" "="} char) (act-viewer! :in)
      (= char "-") (act-viewer! :out)
      (= char "0") (act-viewer! :fit)
      (= char "1") (act-viewer! :actual)
      (= char "r") (show-viewer-image! index true)
      (or (= char "n") (= key "space") (and (= key "right") (not over-x))) (step! 1)
      (or (= char "p") (= key "backspace") (and (= key "left") (not over-x))) (step! -1)
      (or (= char "h") (= key "left")) (act-viewer! :left)
      (or (= char "l") (= key "right")) (act-viewer! :right)
      (or (= char "k") (= key "up")) (act-viewer! :up)
      (or (= char "j") (= key "down")) (act-viewer! :down))))

(defn open-clipboard! []
  (open-palette! (clipboard-entries "") "Clipboard (FTS5)"
                 {:on-query clipboard-entries}))

(defn poll-clipboard!
  "Drain any completed Wayland clipboard capture or clear event and update
  segel.clipboard using the in-process focused window (no IPC round-trip)."
  []
  (when-let [{:keys [kind text]} (core/clipboard-poll!)]
    (case kind
      :text (let [win (get-in @wm [:windows (:focused @wm)])]
              (clip/handle-copy! text win))
      :clear (clip/forget-latest!)
      nil)))

(def ^:private hint-chars ["a" "s" "d" "f" "g" "h" "j" "k" "l" "q" "w" "e" "r" "u" "i" "o" "p"])

(defn open-winhints!
  ([]
   (let [solved (state/solve-active @wm)
         targets (vec (map-indexed
                       (fn [i r]
                         (assoc r :label (nth hint-chars (mod i (count hint-chars)))))
                       (:windows solved)))]
     (when (seq targets)
       (open-winhints! targets nil))))
  ([targets opts]
   (end-overlay!)
   (let [targets (vec targets)]
     (if (seq targets)
       (do (swap! ui-state assoc
                  :winhints {:targets targets
                             :typed ""
                             :style (:style opts)
                             :on-pick (:on-pick opts)}
                  :launcher nil :region-picker nil :leader-panel nil :hud nil
                  :ipc-reply (:ipc-reply opts))
           (core/set-overlay-grab! true)
           (core/set-overlay-pointer-grab! false)
           (sync-scene!)
           :open)
       (when-let [client-idx (:ipc-reply opts)]
         (core/ipc-reply! client-idx (pr-str {:ok true :value nil})))))))

(defn- default-picker-boxes []
  (vec (for [{:keys [x y w h]} (:windows (state/solve-active @wm))
             :when (and (pos? w) (pos? h))]
         {:x (long x) :y (long y) :w (long w) :h (long h)})))

(defn open-region-picker!
  "Open the native interactive region picker overlay.
  OPTS: :boxes [{:x :y :w :h} ...] (defaults to visible windows),
        :on-pick (fn [region-or-nil]),
        :ipc-reply client-idx."
  ([] (open-region-picker! nil))
  ([opts]
   (end-overlay!)
   (let [boxes (vec (if (contains? opts :boxes) (:boxes opts) (default-picker-boxes)))]
     (swap! ui-state assoc
            :region-picker {:dragging? false
                            :start nil
                            :current nil
                            :boxes boxes
                            :on-pick (:on-pick opts)}
            :launcher nil :winhints nil :leader-panel nil :hud nil
            :ipc-reply (:ipc-reply opts))
     (core/set-overlay-grab! true)
     (core/set-overlay-pointer-grab! true)
     (sync-scene!)
     :open)))

(defn- finish-region-picker! [region]
  (let [on-pick (get-in @ui-state [:region-picker :on-pick])]
    (swap! ui-state assoc :region-picker nil)
    (core/set-overlay-grab! false)
    (core/set-overlay-pointer-grab! false)
    (sync-scene!)
    (core/render-now!)
    (if on-pick
      (on-pick region)
      (finish-ipc-reply! nil))))

(defn- handle-region-picker-key! [{:keys [key]}]
  (when (= key "escape")
    (finish-region-picker! nil)))

(defn- handle-region-picker-pointer! [id x y]
  (when-let [{:keys [dragging? start boxes]} (:region-picker @ui-state)]
    (let [action (bit-and id 3)
          button (bit-shift-right id 2)
          [vw vh] (:output @wm)]
      (cond
        ;; Right click cancels
        (and (= action 1) (= button 273))
        (finish-region-picker! nil)

        ;; Left press starts drag
        (and (= action 1) (= button 272))
        (do (swap! ui-state update :region-picker assoc
                   :dragging? true :start [x y] :current [x y])
            (sync-scene!))

        ;; Motion during drag updates cutout
        (and (= action 0) dragging?)
        (do (swap! ui-state assoc-in [:region-picker :current] [x y])
            (sync-scene!))

        ;; Left release completes drag or clicks a predefined box
        (and (= action 2) (= button 272) dragging?)
        (let [[x0 y0] start
              rx (max 0 (min vw (min x0 x)))
              ry (max 0 (min vh (min y0 y)))
              rx2 (max 0 (min vw (max x0 x)))
              ry2 (max 0 (min vh (max y0 y)))
              rw (- rx2 rx)
              rh (- ry2 ry)
              region (if (and (> rw 2) (> rh 2))
                       {:x (long rx) :y (long ry) :w (long rw) :h (long rh)}
                       (some (fn [{:keys [x y w h] :as b}]
                               (when (and (<= x x0 (+ x w)) (<= y y0 (+ y h)))
                                 {:x (long x) :y (long y) :w (long w) :h (long h)}))
                             boxes))]
          (finish-region-picker! region))))))

(defn- handle-launcher-key! [{:keys [key char ctrl? shift?]}]
  (let [{:keys [items query matches selected free on-pick on-query]} (:launcher @ui-state)]
    (cond
      (= key "escape") (close-overlays!)
      (= key "enter")
      (let [choice (get matches selected)]
        (if on-pick
          (let [val (if choice (:value choice) (when free query))]
            (on-pick val)
            (close-overlays!))
          (do (close-overlays!)
              (when-let [f (:on-select choice)] (f)))))
      (or (= key "down") (and (= key "tab") (not shift?)) (and ctrl? (#{"n" "j"} key)))
      (when (pos? (count matches))
        (swap! ui-state update-in [:launcher :selected] #(mod (inc %) (count matches)))
        (sync-scene!))
      (or (= key "up") (and (= key "tab") shift?) (and ctrl? (#{"p" "k"} key)))
      (when (pos? (count matches))
        (swap! ui-state update-in [:launcher :selected] #(mod (dec %) (count matches)))
        (sync-scene!))
      (= key "backspace")
      (let [q' (if (pos? (count query)) (subs query 0 (dec (count query))) "")
            matches' (if on-query (vec (on-query q')) (ui/rank-entries items q'))]
        (swap! ui-state assoc-in [:launcher :query] q')
        (swap! ui-state assoc-in [:launcher :matches] matches')
        (swap! ui-state assoc-in [:launcher :selected] 0)
        (sync-scene!))
      (and char (not ctrl?))
      (let [q' (str query char)
            matches' (if on-query (vec (on-query q')) (ui/rank-entries items q'))]
        (swap! ui-state assoc-in [:launcher :query] q')
        (swap! ui-state assoc-in [:launcher :matches] matches')
        (swap! ui-state assoc-in [:launcher :selected] 0)
        (sync-scene!)))))

(defn- handle-winhints-key! [{:keys [key char]}]
  (let [{:keys [targets typed on-pick]} (:winhints @ui-state)]
    (cond
      (= key "escape") (close-overlays!)
      (= key "backspace")
      (do (swap! ui-state update-in [:winhints :typed] #(if (pos? (count %)) (subs % 0 (dec (count %))) ""))
          (sync-scene!))
      char
      (let [t' (str typed (str/lower-case char))
            hits (filter #(str/starts-with? (:label %) t') targets)]
        (cond
          (empty? hits) (close-overlays!)
          (= 1 (count hits))
          (let [target (first hits)]
            (if on-pick
              (do (on-pick target)
                  (close-overlays!))
              (do (close-overlays!)
                  (focus! (:id target)))))
          :else
          (do (swap! ui-state assoc-in [:winhints :typed] t')
              (sync-scene!)))))))

(defn- chrome-rail-cmd! [& args]
  (let [home (System/getProperty "user.home")
        bin (or (when (fs/executable? (str home "/.local/bin/ext-reload"))
                  (str home "/.local/bin/ext-reload"))
                (some-> (fs/which "ext-reload") str)
                "ext-reload")]
    (apply defaults/spawn! bin args)))

(defn- handle-ui-click! [click-id button]
  (let [[band n] (ui/click-target click-id)]
    (case band
      :chrome-tab
      (when-let [tab (get (:tabs @chrome-tabs) n)]
        (if (= button 274)
          (chrome-rail-cmd! "tab" "close" (str (:id tab)))
          (chrome-rail-cmd! "tab" "activate" (str (:id tab)))))
      :pane (focus-tab-pane! n)
      :notification (if (= button 273)
                      (dismiss-notification! n 2)
                      (activate-notification! n))
      :choice
      (let [{:keys [matches on-pick]} (:launcher @ui-state)
            choice (get matches n)]
        (if on-pick
          (do (on-pick (:value choice))
              (close-overlays!))
          (do (close-overlays!)
              (when-let [f (:on-select choice)] (f)))))
      :window
      (do (close-overlays!)
          (focus! n))
      :hud-key
      (let [[k] (get (:keys (:hud @ui-state)) n)
            k (some-> k str str/lower-case)
            {:keys [on-key]} (:opts @hud-session)]
        (cond (#{"esc" "escape"} k) (close-hud!)
              (and k on-key) (on-key k)))
      :hint
      (let [{:keys [targets typed on-pick]} (:winhints @ui-state)
            vis (vec (filter (fn [{:keys [label x]}] (and x (str/starts-with? label typed))) targets))
            target (get vis n)]
        (if (and target on-pick)
          (do (on-pick target)
              (close-overlays!))
          (do (close-overlays!)
              (when-let [id (:id target)] (focus! id)))))
      nil)))

(defn reload-config!
  "Load defaults + optional ~/.config/segel/init.clj inside an error boundary.
  If user config throws, retains the last valid keymap/state and displays an error banner."
  []
  (let [prev-reg @keyreg]
    (try
      (let [reg (defaults/install-defaults!
                 (keys/make-registry)
                 {:focus-dir! focus-dir!
                  :move-dir! move-dir!
                  :switch-ws! switch-workspace!
                  :move-ws! move-to-workspace!
                  :close-focused! close-focused!
                  :toggle-float! toggle-float!
                  :toggle-fullscreen! toggle-fullscreen!
                  :open-palette! open-palette!
                  :open-clipboard! open-clipboard!
                  :open-winhints! open-winhints!
                  :open-region-picker! open-region-picker!
                  :show-osd! show-osd!})]
        (reset! keyreg reg)
        (let [cfg (config-path)]
          (when (fs/exists? cfg)
            (reset! last-config-mtime (fs/last-modified-time cfg))
            (load-file cfg)))
        (keys/sync-to-zig! @keyreg)
        (swap! ui-state assoc :error-msg nil)
        (sync-scene!)
        :ok)
      (catch Exception e
        (reset! keyreg prev-reg)
        (keys/sync-to-zig! prev-reg)
        (swap! ui-state assoc :error-msg (or (ex-message e) (str e)))
        (sync-scene!)
        :error))))

(defn reload-ns!
  "Loads SRC, the source of segel namespace NS, over the running one; defonce
  state stays. :ok, or {:error msg}."
  [ns-name src]
  (try
    (load-string src)
    :ok
    (catch Exception e
      {:error (str ns-name ": " (or (ex-message e) (str e)))})))

(defonce build (atom {}))

(defn build-info [] @build)

(defn after-reload!
  "After segel reload: init.clj again (over the new defaults), and the whole
  scene redrawn by the new code. CLJ is the id of the sources it loaded."
  ([] (after-reload! nil))
  ([clj]
   (when clj (swap! build assoc :clj clj))
   (let [r (reload-config!)]
     (resync!)
     r)))

(defn hotswap-load!
  "Live-swaps a pre-flighted Malm .so into native HotSlot SLOT at the next frame boundary."
  [slot so-path]
  (let [seq-n (core/hotswap-load! slot so-path)]
    (when (:needs-reapply (core/hotswap-status slot))
      (resync!))
    {:ok true :slot slot :seq seq-n}))

(defn hotswap-schema
  "Returns the expected 64-bit hex schema_hash for native HotSlot SLOT."
  [slot]
  (core/hotswap-schema slot))

(defn hotswap-status
  "Returns live telemetry for native HotSlot SLOT."
  [slot]
  (core/hotswap-status slot))

(defonce restart-requested (atom false))

(def restore-ms 120000)

(defn- restore-path []
  (str (fs/parent (state-db-path)) "/restore.edn"))

(defonce ^:private saved-snapshot (atom nil))

(defn save-snapshot!
  "Writes restore.edn and emits a virke.facts Desktop Time Machine keyframe when windows moved."
  []
  (let [s (update (state/snapshot @wm) :windows into (:restore @wm))]
    (when (not= s @saved-snapshot)
      (reset! saved-snapshot s)
      (sfacts/emit-state-checkpoint! @wm)
      (try (spit (restore-path) (pr-str s))
           (catch Exception _ nil)))))

(defonce relaunch (atom {}))

(defn relaunch-on-restart!
  "After a restart, start ARGV once for each CLASS -> ARGV of M that had a
  window, e.g. {\"google-chrome\" [\"chrome\" \"--restore-last-session\"]}."
  [m]
  (reset! relaunch m)
  :ok)

(defn restore-session!
  "In a restarted segel: reads the latest virke.facts keyframe (unless
  VIRKE_FACTS_RESTORE=0, falling back to restore.edn), pre-populates :restore
  rules so every relaunched window draws its first frame at its final rect,
  switches to the active workspace, and relaunches registered programs."
  []
  (let [now (System/currentTimeMillis)
        use-facts? (not= "0" (System/getenv "VIRKE_FACTS_RESTORE"))
        s (or (when use-facts? (sfacts/latest-checkpoint))
              (try (read-string (slurp (restore-path))) (catch Exception _ nil)))]
    (when (map? s)
      (swap! wm assoc :restore (vec (:windows s)) :restore-until (+ now restore-ms))
      (when-let [ws (:active-ws s)] (switch-workspace! ws))
      (vec (for [cls (distinct (map :class (:windows s)))
                 :let [argv (get @relaunch cls)]
                 :when (seq argv)]
             (do (apply defaults/spawn! argv) cls))))))

(defn scrub-to!
  "Desktop Time Machine live scrub: applies historical checkpoint at T-NS
  via declarative layout diff (100% reversible via scrub-undo!)."
  [t-ns]
  (if-let [ckpt (sfacts/latest-checkpoint t-ns)]
    (do
      (sfacts/push-undo-checkpoint! @wm)
      (swap! wm sfacts/apply-checkpoint-diff ckpt)
      (when-let [ws (:active-ws ckpt)] (switch-workspace! ws))
      {:scrubbed true :as-of t-ns :active-ws (:active-ws ckpt) :windows (count (:windows ckpt))})
    {:scrubbed false :reason :no-checkpoint}))

(defn scrub-undo!
  "Reverts the last Desktop Time Machine scrub back to the pre-scrub state."
  []
  (if-let [prev (sfacts/pop-undo-checkpoint!)]
    (do
      (swap! wm sfacts/apply-checkpoint-diff prev)
      (when-let [ws (:active-ws prev)] (switch-workspace! ws))
      {:undone true :active-ws (:active-ws prev)})
    {:undone false :reason :empty-undo-stack}))

(defn open-scrub-palette!
  "Opens a glass timeline picker overlay of recent virke.facts keyframes."
  []
  (let [kfs (sfacts/list-keyframes 40)
        items (mapv (fn [{:keys [t active-ws window-count]}]
                      {:label (str "ws " active-ws " · " window-count " windows · " (java.time.Instant/ofEpochMilli (quot t 1000000)))
                       :value t
                       :source :time-machine})
                    kfs)]
    (if (empty? items)
      {:open false :reason :no-keyframes}
      (do
        (open-palette! items "Time Machine Scrub..."
                       {:on-pick (fn [t-ns] (when t-ns (scrub-to! t-ns)))})
        {:open true :count (count items)}))))

(defn- expire-restore! []
  (when (some-> (:restore-until @wm) (< (System/currentTimeMillis)))
    (swap! wm dissoc :restore :restore-until)))

(defn restart!
  "Ends segel so its login session starts it again (segel-session): a new
  segel binary takes over, and windows close but you stay logged in; the
  restarted segel puts them back as their programs return (restore-session!)."
  []
  (sfacts/emit-state-checkpoint! @wm :durable? true)
  (save-snapshot!)
  (reset! restart-requested true)
  (core/quit!)
  :restarting)

(defn- maybe-hot-reload! []
  (let [cfg (config-path)]
    (when (fs/exists? cfg)
      (let [mt (fs/last-modified-time cfg)]
        (when (and @last-config-mtime (not= mt @last-config-mtime))
          (reload-config!))))))

(defn- eval-ipc-expr [expr-str]
  (try
    (let [form (read-string expr-str)]
      (cond
        (and (vector? form) (= :hyprctl (first form)))
        (compat/hyprctl-json @wm (core/output-size) (second form))

        (= form [:state])
        (pr-str (sfacts/checkpoint-of @wm))

        (and (vector? form) (= :restore-checkpoint (first form)))
        (do
          (sfacts/push-undo-checkpoint! @wm)
          (swap! wm sfacts/apply-checkpoint-diff (second form))
          (when-let [ws (:active-ws (second form))] (switch-workspace! ws))
          (pr-str {:restored true :active-ws (:active-ws (second form))}))

        (= form [:scrub])
        (pr-str (open-scrub-palette!))

        (and (vector? form) (= :scrub-to (first form)))
        (pr-str (scrub-to! (second form)))

        (= form [:scrub-undo])
        (pr-str (scrub-undo!))

        :else
        (binding [*ns* (find-ns 'segel.main)]
          (pr-str (eval form)))))
    (catch Exception e
      (pr-str {:error (or (ex-message e) (str e))}))))

(defn- handle-ipc-request! [client-idx req]
  (let [req-name (or (:name req) (:op req))
        args (or (:args req) req)]
    (case req-name
      :palette
      (let [{:keys [prompt free secret id source entries]} args
            items (mapv (fn [e]
                          (if (vector? e)
                            {:label (first e) :value (first e) :keys (second e) :source source}
                            (cond-> e
                              (and source (nil? (:source e))) (assoc :source source))))
                        (or entries []))]
        (open-palette! items (or prompt "Search...")
                       {:free (boolean free)
                        :secret secret
                        :id id
                        :ipc-reply client-idx
                        :on-pick #(finish-ipc-reply! %)}))

      :window-hints
      (let [{:keys [targets style]} args]
        (open-winhints! (or targets [])
                        {:style style
                         :ipc-reply client-idx
                         :on-pick #(finish-ipc-reply! (:label %))}))

      :region-picker
      (let [{:keys [boxes]} args]
        (open-region-picker! (cond-> {:ipc-reply client-idx
                                      :on-pick #(finish-ipc-reply! %)}
                               (some? boxes) (assoc :boxes boxes))))

      :image-view
      (let [r (open-image! (assoc (select-keys args [:paths :index :title :detach?]) :ipc-reply client-idx))]
        (when-not (:ok r) (core/ipc-reply! client-idx (pr-str r))))

      (core/ipc-reply! client-idx (pr-str {:ok false :error (str "unknown request: " req-name)})))))

(defn- handle-ipc-eval! [client-idx expr-str]
  (let [form (try (read-string expr-str) (catch Exception e ::parse-error))]
    (cond
      (= form ::parse-error)
      (core/ipc-reply! client-idx (eval-ipc-expr expr-str))

      (and (vector? form) (= :request (first form)) (map? (second form)))
      (handle-ipc-request! client-idx (second form))

      (and (map? form) (= :request (:op form)))
      (handle-ipc-request! client-idx form)

      :else
      (core/ipc-reply! client-idx (eval-ipc-expr expr-str)))))

(def leader-repeat-ms
  "How long a leader's repeat mode waits for the next press."
  1500)

(defn handle-event! [{:keys [kind id a b text extra app transient? action-key action-label action-cmd]}]
  (try
    (case kind
      :window-new
      (let [r (state/predict-window @wm {:id id :class text :title extra :dialog (= 1 a) :tag (get-in @wm [:pending-tags id] "")})]
        (core/initial-configure! id (long (:w r 0)) (long (:h r 0))
                                 (boolean (and r (not (:floating r))))
                                 (boolean (:fullscreen r))))

      (:output-change :lid-toggle)
      (let [[w h] (core/output-size)
            reserved (vec (core/layer-reserved))]
        (when (not= [w h] (:output @wm))
          (swap! wm assoc :output [w h]))
        (when (not= reserved (get-in @wm [:opts :reserved] [0 0 0 0]))
          (swap! wm assoc-in [:opts :reserved] reserved))
        (resync!))

      :window-map
      (let [prev (:focused @wm)]
        (swap! wm state/map-window (cond-> {:id id :class text :title extra :at (System/currentTimeMillis)}
                                     (and (pos? a) (pos? b)) (assoc :dialog true :w a :h b)))
        (sync-scene!)
        (when-let [{:keys [tag]} (get-in @wm [:windows id])]
          (core/ipc-broadcast! (str (pr-str {:event :window-map :id id :class text :title extra :tag tag}) "\n")))
        (broadcast-focus-if-changed! prev))

      (:window-unmap :window-destroy)
      (let [prev (:focused @wm)]
        (swap! wm state/unmap-window id (System/currentTimeMillis))
        (sync-scene!)
        (core/ipc-broadcast! (str (pr-str {:event kind :id id}) "\n"))
        (broadcast-focus-if-changed! prev))

      :window-size
      (do (swap! wm state/update-size id a b)
          (sync-scene!))

      :window-title
      (do (swap! wm state/update-title id text)
          (when-not (some #(contains? % id) (vals (:ws-tab-labels @wm)))
            (sync-scene!)))

      :window-class
      (do (swap! wm state/update-class id text)
          (sync-scene!))

      :window-tag
      (do (swap! wm state/update-tag id text)
          (core/ipc-broadcast! (str (pr-str {:event :window-tag :id id :tag text}) "\n")))

      :window-urgent
      (cond (= 1 a) (focus! id)
            (= id (:focused @wm)) nil
            :else (do (swap! wm state/mark-urgent id true)
                      (sync-scene!)))

      :window-fullscreen-req
      (do (swap! wm state/set-fullscreen id (= 1 a))
          ;; The client left the state it was given, so even an unchanged layout
          ;; has to tell it again: a :chromeless one would keep its toolbar.
          (swap! last-sync dissoc :layout)
          (sync-scene!))

      :window-focus
      (focus! id)

      :bind-fire
      (when-let [{:keys [on-press chord label]} (get-in @keyreg [:actions id])]
        (clip/log-key! :action chord label)
        (when on-press (on-press)))

      :hold-start
      (when-let [{:keys [on-press chord label]} (get-in @keyreg [:actions id])]
        (clip/log-key! :hold-start chord label)
        (when on-press
          (let [v (on-press)]
            (swap! keyreg assoc-in [:hold-values id] v))))

      :hold-end
      (when-let [{:keys [on-release]} (get-in @keyreg [:actions id])]
        (let [v (get-in @keyreg [:hold-values id])]
          (swap! keyreg update :hold-values dissoc id)
          (when on-release (on-release v))))

      :leader-enter
      (when-let [node (get-in @keyreg [:leader-nodes id])]
        (swap! ui-state assoc :leader-panel {:title (:title node) :rows (:rows node)})
        (sync-scene!))

      :leader-fire
      (let [{:keys [on-press chord label mode] :as action} (get-in @keyreg [:actions id])]
        (swap! ui-state assoc :leader-panel
               (when-let [{:keys [title rows]} (get-in @keyreg [:leader-nodes mode])]
                 {:title title :rows rows :until (+ (System/currentTimeMillis) leader-repeat-ms)}))
        (sync-scene!)
        (when action
          (clip/log-key! :leader chord label)
          (when on-press (on-press))))

      :leader-cancel
      (do (swap! ui-state assoc :leader-panel nil)
          (sync-scene!))

      :overlay-key
      (let [k (keys/decode-overlay-key a b)]
        (when (:pressed? k)
          (cond
            (:launcher @ui-state) (handle-launcher-key! k)
            (:winhints @ui-state) (handle-winhints-key! k)
            (:region-picker @ui-state) (handle-region-picker-key! k)
            (:viewer @ui-state) (handle-viewer-key! k)
            (:hud @ui-state) (handle-hud-key! k))))

      :overlay-pointer
      (handle-region-picker-pointer! id a b)

      :ui-click
      (handle-ui-click! id a)

      :notification
      (let [timeout-ms (if (>= b 0x80000000) (- b 0x100000000) b)]
        (notify! text extra
                 :id (when (pos? id) id)
                 :dbus? (boolean (pos? id))
                 :urgency a
                 :timeout-ms timeout-ms
                 :app app
                 :transient? (boolean transient?)
                 :action-key action-key
                 :action-label action-label
                 :action-cmd action-cmd))

      :notification-close
      (dismiss-notification! id nil)

      :ipc-eval
      (handle-ipc-eval! id text)

      :emergency-reload
      (reload-config!)

      nil)
    (catch Exception e
      (swap! ui-state assoc :error-msg (or (ex-message e) (str e)))
      (sync-scene!))))

(defn init-runtime!
  "Initialize output size, SQLite DB, wallpaper, and default/user config."
  []
  (let [[vw vh _] (core/output-size)]
    (reset! wm (state/initial-state [vw vh])))
  (clip/init! (state-db-path))
  (let [wp (str (System/getenv "HOME") "/.config/dusk/wallpaper.jpg")]
    (when (fs/exists? wp)
      (core/load-wallpaper! wp)))
  (reload-config!)
  (when (System/getenv "SEGEL_RESTARTED") (restore-session!))
  (case (System/getenv "SEGEL_RESTARTED")
    "upgrade" (notify! "segel restarted" "A new segel build took over; you are still logged in."
                       :app "segel" :timeout-ms 4000 :transient? true)
    "crash" (notify! "segel restarted after a crash" "You are still logged in. Click to view session.log."
                     :app "segel" :urgency 2 :timeout-ms 15000
                     :action-label "Open session.log"
                     :action-cmd "KAJ_FOCUS=1 ~/.local/bin/mux-terminal tab.new -- tern ~/.local/state/segel/session.log")
    nil))

(defn expire-leader!
  "End a leader's repeat mode once leader-repeat-ms pass without a press. Call it
  after a step's events, so a press the router already took extends the mode."
  []
  (when (some-> @ui-state :leader-panel :until (<= (System/currentTimeMillis)))
    (swap! ui-state assoc :leader-panel nil)
    (core/set-leader-active! nil)
    (sync-scene!)))

(defn next-wait-ms
  "Compute the epoll timeout for segel's main loop: 500 ms when idle, clamped
  to the nearest active UI/dropdown/housekeeping deadline so idle CPU wakeups
  drop from 62.5 Hz to ~2 Hz without adding latency to animations or timers."
  [now last-housekeeping ui drop-at drop-ms]
  (let [clamp (fn [cur deadline]
                (if deadline
                  (min cur (max 0 (- deadline now)))
                  cur))
        {:keys [osd osd-until notifications leader-panel]} ui
        w (clamp 500 (+ last-housekeeping 500))
        w (if osd (clamp w osd-until) w)
        w (clamp w (:until leader-panel))
        w (if (:loading (:viewer ui)) (min w 8) w)
        w (reduce (fn [acc n] (clamp acc (:expires-at n))) w notifications)
        w (if drop-at
            (let [drop-done-ms (+ (quot drop-at 1000) drop-ms 40)]
              (min w (max 0 (- drop-done-ms (quot (core/clock-us) 1000)))))
            w)]
    (int (max 0 (min 500 w)))))

(defn main []
  (init-runtime!)
  (loop [last-housekeeping 0]
    (when (core/running?)
      (let [wait-ms (next-wait-ms (System/currentTimeMillis) last-housekeeping @ui-state
                                  @dropdown-leaving-at (state/drop-ms @wm))
            events (core/step! wait-ms)]
        (doseq [ev events]
          (handle-event! ev))
        (poll-clipboard!)
        (poll-viewer!)
        (let [now (System/currentTimeMillis)
              {:keys [osd osd-until notifications]} @ui-state
              osd-expired? (and osd (>= now osd-until))
              notif-expired? (some #(and (:expires-at %) (>= now (:expires-at %))) notifications)]
          (release-dropdown!)
          (expire-leader!)
          (when (or osd-expired? notif-expired?)
            (let [expired (filter #(and (:expires-at %) (>= now (:expires-at %))) notifications)]
              (swap! ui-state
                     (fn [u]
                       (cond-> u
                         osd-expired? (assoc :osd nil)
                         notif-expired? (update :notifications
                                                #(vec (remove (fn [n] (and (:expires-at n) (>= now (:expires-at n)))) %))))))
              (when-let [f (resolve 'segel.core/dbus-notification-closed!)]
                (doseq [n expired :when (:dbus? n)]
                  (@f (:id n) 1))))
            (sync-scene!))
          (if (>= (- now last-housekeeping) 500)
            (do
              (maybe-hot-reload!)
              (save-snapshot!)
              (expire-restore!)
              (release-awaiting!)
              (recur now))
            (recur last-housekeeping)))))))
