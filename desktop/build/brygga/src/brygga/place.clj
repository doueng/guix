(ns brygga.place
  "Where the windows hub's pane windows go (brygga.windows): the compositor
  does the layout, this only tells it the Rex session's shape.

  - Tabs are one tab bar: the first pane of each Rex tab is in it, on the
    session's workspace, in tab order, and its shown window is Rex's active
    tab.
  - The other panes of the active tab tile beside it; those of the other
    tabs are hidden.
  - Focus follows Rex's focused pane, and the compositor's focus goes back
    to Rex (events!), so either side can move it.

  - Where they live is remembered (W377): the session's workspace is kept in
    $XDG_STATE_HOME/brygga/placement.edn, and windows the hub opens
    later (a restart, a reboot, a pane made again) map there without focus
    (open-rule!), so Rex comes back where it was and never takes the focus
    from the window the person is in. The hub moves focus only while one of
    its windows has it, or once when asked to (BRYGGA_FOCUS=1).

  placement is the plan, pure; arrange sends it to the window manager:
  {:kind :segel} reconciles the session in one declarative call (arrange-segel),
  {:kind :sway} (the hidden test display and fallback session) handles
  workspace moves and focus, and {:kind :fake} (tests) records actions in :log."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [brygga.model :refer [pair-label]]))

(defn detect
  "The window manager this process runs under, or nil. BRYGGA_WM=none
  turns placement off."
  []
  (let [want (System/getenv "BRYGGA_WM")]
    (cond (= "none" want) nil
          (or (= "segel" want) (and (nil? want) (not-empty (System/getenv "SEGEL_SOCKET")))) {:kind :segel}
          (or (= "sway" want) (and (nil? want) (not-empty (System/getenv "SWAYSOCK")))) {:kind :sway}
          :else nil)))

;; ---- the plan ----

(defn- below-of
  "A Tern pair's bottom pane in tab T (T415): stacked under its owner (T's
  first pane), at the rows it asks for; nil when none."
  [view wins t]
  (let [owner (some-> t :tiles first :block)]
    (first (for [{:keys [block]} (rest (:tiles t))
                 :let [{:keys [rows owner-b]} (let [p (pair-label (get-in view [:labels block]))]
                                                {:rows (:rows p) :owner-b (:owner p)})]
                 :when (and rows (wins block) (= owner-b owner))]
             {:window (wins block) :rows rows}))))

(defn placement
  "Where each window goes for VIEW (brygga.model/view-of) with WINS, block to
  window, and FOCUS, the focused block: {:group [win ..] in tab order, :tiled
  #{win} beside it, :hidden #{win}, :active win (the group's shown member),
  :focus win, :tab-layouts {primary-win {:tiled [win ..] :below ...}}}. A pane
  without a window is left out."
  [view wins focus]
  (let [tabs (:windows view)
        ;; Rex's active tab may have no window yet (a new tab) or no more
        ;; (a closing one): :active is then nil, and segel keeps what shows,
        ;; or its heir (T440).
        active (or (some #(when (= (:id %) (:active view)) %) tabs) (first tabs))
        firsts (keep #(some-> % :tiles first :block) tabs)
        rest-of (fn [t] (keep #(wins (:block %)) (rest (:tiles t))))
        below (below-of view wins active)
        tab-layouts (into {}
                          (for [t tabs
                                :let [pw (some-> t :tiles first :block wins)]
                                :when pw
                                :let [tb (below-of view wins t)]]
                            [pw (cond-> {:tiled (vec (rest-of t))}
                                  tb (assoc :below tb))]))]
    (cond-> {:group (vec (keep wins firsts))
             :active (some-> active :tiles first :block wins)
             :tiled (set (rest-of active))
             :hidden (set (mapcat rest-of (remove #(= % active) tabs)))
             :focus (or (wins focus) (some-> active :tiles first :block wins))
             :tab-layouts tab-layouts}
      below (assoc :below below))))

;; ---- segel, via its Unix domain control socket ($SEGEL_SOCKET) ----

(defn- segel-socket []
  (or (not-empty (System/getenv "SEGEL_SOCKET")) "/tmp/segel.sock"))

(defonce ^:private segel-conn (atom nil))
(defonce ^:private segel-lock (Object.))
(defonce ^:private segel-tag-map (atom {}))
(defonce ^:private segel-tag-waiters (atom {}))

(defn- close-segel-conn! []
  (when-let [{:keys [ch]} @segel-conn]
    (try (.close ^java.io.Closeable ch) (catch Exception _ nil)))
  (reset! segel-conn nil))

(defn- open-segel-conn! [sock]
  (let [ch (java.nio.channels.SocketChannel/open (java.net.UnixDomainSocketAddress/of sock))
        out (java.nio.channels.Channels/newOutputStream ch)
        in (java.io.BufferedReader. (java.io.InputStreamReader. (java.nio.channels.Channels/newInputStream ch) "UTF-8"))
        c {:path sock :ch ch :out out :in in}]
    (reset! segel-conn c)
    c))

(defn- segel-ctl
  "Send one EDN/Clojure expression to segel's IPC socket over a persistent
  connection (reconnecting transparently on EOF/error) and return its trimmed reply."
  [expr]
  (locking segel-lock
    (let [sock (segel-socket)
          payload (.getBytes (str expr "\n") "UTF-8")
          try-once (fn []
                     (let [{:keys [path ch out in] :as cur} @segel-conn
                           {:keys [out in]} (if (and cur (= path sock) (.isOpen ^java.nio.channels.Channel ch))
                                              cur
                                              (do (close-segel-conn!) (open-segel-conn! sock)))]
                       (.write ^java.io.OutputStream out payload)
                       (.flush ^java.io.OutputStream out)
                       (let [line (.readLine ^java.io.BufferedReader in)]
                         (if (nil? line)
                           (do (close-segel-conn!) ::eof)
                           (str/trim line)))))]
      (let [res (try (try-once) (catch Exception _ (close-segel-conn!) ::eof))]
        (if (= res ::eof)
          (let [res2 (try-once)]
            (if (= res2 ::eof) "" res2))
          res)))))

(defn- segel-id [w]
  (cond
    (integer? w) (long w)
    (string? w) (if-let [[_ hex] (re-find #"^0x([0-9a-fA-F]+)$" w)]
                  (Long/parseLong hex 16)
                  (parse-long w))
    :else nil))

(defn- segel-clients []
  (into {} (for [c (json/parse-string (segel-ctl "[:hyprctl \"clients\"]") true)]
             [(:address c) {:class (:class c) :title (:title c) :tag (:tag c)
                            :workspace (get-in c [:workspace :id])
                            :ws-name (get-in c [:workspace :name])}])))

;; ---- sway, for the hidden test display ----

(defn- sway-tree []
  (json/parse-string (:out (p/sh "swaymsg" "-t" "get_tree")) true))

(defn- sway-windows []
  (filter :app_id (tree-seq map? #(concat (:nodes %) (:floating_nodes %)) (sway-tree))))

(defn- sway-workspaces
  "Each sway window's workspace: {con-id-string workspace-name}."
  []
  (into {} (for [ws (tree-seq map? :nodes (sway-tree)) :when (= "workspace" (:type ws))
                 n (tree-seq map? #(concat (:nodes %) (:floating_nodes %)) ws) :when (:app_id n)]
             [(str (:id n)) (:name ws)])))

(defn- sway-msg! [cmd]
  (let [{:keys [out]} (p/sh "swaymsg" cmd)]
    (not (str/includes? (str out) "\"success\": false"))))

;; ---- the interface brygga.windows uses ----

(defn- find-segel-window
  "Event-driven window discovery for segel: matches xdg-toplevel-tag or title,
  waking immediately on :window-map events instead of sleeping 200 ms per poll."
  [class title]
  (let [lookup (fn []
                 (or (get @segel-tag-map title)
                     (some (fn [[a c]]
                             (when (and (= class (:class c))
                                        (or (= title (:tag c)) (= title (:title c))))
                               a))
                           (segel-clients))))
        p (promise)]
    (swap! segel-tag-waiters update title (fnil conj #{}) p)
    (try
      (loop [i 0]
        (let [w (try (lookup) (catch Exception _ nil))]
          (or w
              (when (< i 25)
                (or (deref p 200 nil)
                    (recur (inc i)))))))
      (finally
        (swap! segel-tag-waiters update title disj p)))))

(defn find-window
  "The window of CLASS titled TITLE, waiting up to 5 s for it to map."
  [wm class title]
  (if (= :segel (:kind wm))
    (find-segel-window class title)
    (loop [i 0]
      (let [w (try (case (:kind wm)
                     :sway (some #(when (and (= class (:app_id %)) (= title (:name %))) (str (:id %))) (sway-windows))
                     :fake (get @(:titles wm) title)
                     nil)
                   (catch Exception _ nil))]
        (or w (when (< i 25) (Thread/sleep 200) (recur (inc i))))))))

(defn- special? [ws] (str/starts-with? (str ws) "special"))

(defn workspaces
  "The workspace name of each window: {window name}; {} when unknown."
  [wm]
  (try (case (:kind wm)
         :segel (into {} (for [[a c] (segel-clients)] [a (:ws-name c)]))
         :sway (sway-workspaces)
         :fake (or (some-> (:workspaces wm) deref) {})
         {})
       (catch Exception _ {})))

(defn home-workspace
  "The workspace of the session's windows: the one most of WINS are on,
  leaving out special ones, as a name such as \"2\"; on a tie, that of the
  earliest. WSM is workspaces' map, read when not given."
  ([wm wins] (home-workspace wm wins nil))
  ([wm wins wsm]
   (let [wsm (or wsm (workspaces wm))
         names (keep #(let [n (get wsm %)] (when (and n (not (special? n))) n)) wins)
         counts (frequencies names)]
     (or (when (seq names) (reduce (fn [best n] (if (> (counts n) (counts best)) n best)) names))
         (when (= :fake (:kind wm)) (some-> (:home wm) str))))))

(defn focused-window
  "The window that has the focus: an address, a sway con id, or :fake's :focused."
  [wm]
  (try (case (:kind wm)
         :segel (:address (json/parse-string (segel-ctl "[:hyprctl \"activewindow\"]") true))
         :sway (some #(when (:focused %) (str (:id %))) (sway-windows))
         :fake (:focused wm)
         nil)
       (catch Exception _ nil)))

(defn shown-workspace
  "The name of the workspace the compositor shows, or nil."
  [wm]
  (try (case (:kind wm)
         :segel (:name (json/parse-string (segel-ctl "[:hyprctl \"activeworkspace\"]") true))
         :fake (:shown wm)
         nil)
       (catch Exception _ nil)))

(defn focused-ours?
  "Whether one of WINS has the focus, or no window has it and one of WINS
  is on the workspace shown (as after the focused window closed in a
  project switch): focusing it then pulls the person nowhere. A fake window
  manager with no :focused counts as focused, as tests of the plan assume."
  [wm wins]
  (if (and (= :fake (:kind wm)) (not (contains? wm :focused)))
    true
    (let [f (focused-window wm)]
      (or (contains? (set wins) f)
          (and (nil? f)
               (when-let [ws (shown-workspace wm)]
                 (let [wsm (workspaces wm)] (boolean (some #(= ws (get wsm %)) wins)))))))))

(defn- sway-window-rect [id]
  (let [t (sway-tree)
        scales (into {} (for [o (json/parse-string (:out (p/sh "swaymsg" "-t" "get_outputs" "-r")) true)]
                          [(:name o) (:scale o 1)]))]
    (first (for [out (:nodes t) :when (= "output" (:type out))
                 n (tree-seq map? #(concat (:nodes %) (:floating_nodes %)) out)
                 :when (= id (str (:id n)))
                 :let [{ox :x oy :y} (:rect out) r (:rect n) wr (:window_rect n)]]
             {:x (+ (- (:x r) ox) (:x wr 0)) :y (+ (- (:y r) oy) (:y wr 0))
              :w (:width wr (:width r)) :h (:height wr (:height r)) :scale (get scales (:name out) 1)}))))

(defn window-rect
  "Where window W shows: {:x :y :w :h :scale}, logical pixels relative to its
  monitor, and that monitor's scale; nil when unknown. Tiny fingers place
  their labels by it (brygga.hints/rects)."
  [wm w]
  (try (case (:kind wm)
         :segel (let [c (some #(when (= w (:address %)) %) (json/parse-string (segel-ctl "[:hyprctl \"clients\"]") true))
                      m (first (json/parse-string (segel-ctl "[:hyprctl \"monitors\"]") true))]
                  (when (and c m)
                    (let [[x y] (:at c) [cw ch] (:size c)]
                      {:x (- x (:x m 0)) :y (- y (:y m 0)) :w cw :h ch :scale (:scale m 1)})))
         :sway (sway-window-rect w)
         :fake (get (:rects wm) w)
         nil)
       (catch Exception _ nil)))

;; ---- where the session lives, across restarts ----

(defn memory-file []
  (str (fs/path (or (System/getenv "XDG_STATE_HOME") (str (fs/home) "/.local/state")) "brygga" "placement.edn")))

(defn remembered
  "What remember! kept for the hub LABEL: {:workspace name}, or nil."
  [label]
  (get (try (edn/read-string (slurp (memory-file))) (catch Exception _ nil)) label))

(defn remember!
  "Keep PLACE ({:workspace name}) for the hub LABEL, for the next start."
  [label place]
  (let [f (memory-file)
        all (or (try (edn/read-string (slurp f)) (catch Exception _ nil)) {})]
    (when (not= place (get all label))
      (fs/create-dirs (fs/parent f))
      (let [tmp (str f ".tmp")]
        (spit tmp (pr-str (assoc all label place)))
        (fs/move tmp f {:replace-existing true :atomic-move true})))))

(defn open-rule!
  "Before the hub opens a window of CLASS: make it map on workspace HOME
  without taking the focus. segel: one named window rule, replaced each time
  (a window's title is set after it maps, so the rule matches the class).
  sway: an assign and a no_focus, which sway keeps until it exits."
  [wm class home]
  (when home
    (let [re (str "^" (str/replace class "." "\\.") "$")
          sway-re (str "^" class "$")]
      (case (:kind wm)
        :segel (when-let [ws (parse-long (str home))]
                 (try (segel-ctl
                       (pr-str (list 'do
                                     (list 'segel.main/set-rule!
                                           {:name "brygga-home" :class re :workspace ws :no-focus true})
                                     ;; A window tagged or still titled by its relay is one the hub has
                                     ;; not placed: it waits hidden for reconcile-rex!, not
                                     ;; tiled beside the tabs for a frame (T440).
                                     (list 'segel.main/set-rule!
                                           {:name "brygga-await" :class re :title "^brygga-slot " :await-place true})
                                     (list 'segel.main/set-rule!
                                           {:name "brygga-await-tag" :class re :tag "^brygga-slot " :await-place true}))))
                      (catch Exception _ nil)))
        :sway (do (sway-msg! (str "assign [app_id=\"" sway-re "\"] workspace " home))
                  (sway-msg! (str "no_focus [app_id=\"" sway-re "\"]")))
        :fake (swap! (:log wm) conj [:open-rule home])
        nil))))

(def cell-px
  "A terminal row in segel's logical px, and a pane window's padding, top
  and bottom together: a pair's bottom pane of ROWS rows is rows x cell +
  pad high. Ghostty's 9.375 pt JetBrains Mono at scale 1.6; BRYGGA_CELL_PX
  and BRYGGA_PANE_PAD_PX change them."
  (or (some-> (System/getenv "BRYGGA_CELL_PX") parse-double) 16.0))
(def pane-pad-px (or (some-> (System/getenv "BRYGGA_PANE_PAD_PX") parse-double) 6.0))

(defn below-px [rows] (long (Math/ceil (+ pane-pad-px (* cell-px rows)))))

(defn- arrange-segel-legacy
  "Fallback for older segel builds without reconcile-rex-auto!."
  [wm full prev wins ours remembered raise? base-spec]
  (let [ours? (or raise? (focused-ours? wm (concat (vals wins) ours)))
        known (into (set (:group prev)) (concat (:tiled prev) (:hidden prev)))
        shown (vec (concat (:group full) (:tiled full)))
        wsm (workspaces wm)
        home (or (home-workspace wm (filter known shown) wsm)
                 remembered
                 (home-workspace wm shown wsm)
                 (shown-workspace wm)
                 "1")
        ws (or (parse-long (str home)) 1)
        spec (assoc base-spec :workspace ws :ours? (boolean ours?))
        ok? (try
              (let [reply (segel-ctl (pr-str (list 'segel.main/reconcile-rex! spec)))
                    parsed (try (edn/read-string reply) (catch Exception _ nil))]
                (if (and (map? parsed) (:error parsed))
                  (do (when-let [log (:log-fn wm)] (log "wm" (pr-str [:reconcile-rex! spec]) (:error parsed)))
                      false)
                  (do (when-let [log (:log-fn wm)] (log "wm" (pr-str [:reconcile-rex! spec]) "ok"))
                      true)))
              (catch Exception e
                (when-let [log (:log-fn wm)] (log "wm" (pr-str [:reconcile-rex! spec]) (ex-message e)))
                false))]
    (if ok?
      (with-meta full {:home (str ws) :retry false})
      (with-meta (or prev {}) {:home (str ws) :retry true}))))

(defn- arrange-segel
  "Declaratively reconcile Rex tabs and tiled panes in segel via a single
  atomic IPC round-trip (reconcile-rex-auto!, resolving workspace & focus
  ownership inside segel with zero TOCTOU queries)."
  [wm full prev wins ours remembered raise?]
  (let [known (into (set (:group prev)) (concat (:tiled prev) (:hidden prev)))
        base-spec {:tabs (vec (keep segel-id (:group full)))
                   :active (some-> (:active full) segel-id)
                   :tiled (vec (keep segel-id (:tiled full)))
                   :hidden (vec (keep segel-id (concat (:hidden full) (:closing full))))
                   :focus (some-> (:focus full) segel-id)
                   :below (when-let [{:keys [window rows]} (:below full)]
                            (when-let [id (segel-id window)] {:window id :px (below-px rows)}))
                   :tab-layouts (into {}
                                      (for [[pw {:keys [tiled below]}] (:tab-layouts full)
                                            :let [pid (segel-id pw)]
                                            :when pid
                                            :let [tids (vec (keep segel-id tiled))
                                                  b (when-let [{:keys [window rows]} below]
                                                      (when-let [bid (segel-id window)]
                                                        {:window bid :px (below-px rows)}))]]
                                        [pid (cond-> {:tiled tids} b (assoc :below b))]))
                   ;; What each tab's pill reads, numbered in this order, so
                   ;; segel changes the tabs, the active one and the numbers in
                   ;; one commit (T440).
                   :labels (into {} (for [[w l] (:labels full) :let [id (segel-id w)] :when id] [id l]))
                   :raise? (boolean raise?)}
        auto-spec (assoc base-spec
                         :known (vec (keep segel-id known))
                         :ours (vec (keep segel-id (concat (vals wins) ours)))
                         :remembered remembered)
        res (try
              (let [reply (segel-ctl (pr-str (list 'segel.main/reconcile-rex-auto! auto-spec)))
                    parsed (try (edn/read-string reply) (catch Exception _ nil))]
                (cond
                  (and (map? parsed) (:ok parsed))
                  (do (when-let [log (:log-fn wm)] (log "wm" (pr-str [:reconcile-rex-auto! auto-spec]) "ok"))
                      {:ok true :home (str (or (:home parsed) remembered "1"))})

                  (and (map? parsed) (string? (:error parsed))
                       (str/includes? (:error parsed) "reconcile-rex-auto!"))
                  ::legacy

                  (and (map? parsed) (:error parsed))
                  (do (when-let [log (:log-fn wm)] (log "wm" (pr-str [:reconcile-rex-auto! auto-spec]) (:error parsed)))
                      {:ok false})

                  :else
                  (do (when-let [log (:log-fn wm)] (log "wm" (pr-str [:reconcile-rex-auto! auto-spec]) "ok"))
                      {:ok true :home (str (or remembered "1"))})))
              (catch Exception e
                (when-let [log (:log-fn wm)] (log "wm" (pr-str [:reconcile-rex-auto! auto-spec]) (ex-message e)))
                {:ok false}))]
    (cond
      (= res ::legacy) (arrange-segel-legacy wm full prev wins ours remembered raise? base-spec)
      (:ok res) (with-meta full {:home (:home res) :retry false})
      :else (with-meta (or prev {}) {:home (str (or remembered "1")) :retry true}))))

(defn- arrange-simple
  "Move newly shown windows to the session's workspace and update focus under
  sway (test-display / fallback) or :fake (tests)."
  [wm full prev wins ours remembered raise?]
  (let [ours? (or raise? (focused-ours? wm (concat (vals wins) ours)))
        known (into (set (:group prev)) (concat (:tiled prev) (:hidden prev)))
        shown (vec (concat (:group full) (:tiled full)))
        wsm (workspaces wm)
        home (or (home-workspace wm (filter known shown) wsm) remembered (home-workspace wm shown wsm))
        moves (when home
                (for [w (remove known shown) :when (not= (str home) (get wsm w))]
                  [:move w (str home)]))
        focus-changed? (or raise? (not= (:focus full) (:focus prev)) (not= (:active full) (:active prev)))
        acts (cond-> (vec moves)
               (and ours? (:focus full) focus-changed?) (conj [:focus (:focus full)]))]
    (when-let [log (:log-fn wm)]
      (when (seq acts) (log "place" (if ours? "with Rex focused" "while away"))))
    (doseq [[k a b :as act] acts]
      (try
        (case (:kind wm)
          :sway (case k
                  :move (sway-msg! (str "[con_id=" a "] move container to workspace " b))
                  :focus (sway-msg! (str "[con_id=" a "] focus")))
          :fake (swap! (:log wm) conj act)
          nil)
        (catch Exception _ nil)))
    (with-meta full {:home (or (home-workspace wm shown) home) :retry false})))

(defn arrange
  "Place the windows for VIEW, WINS (block to window) and FOCUS, given the
  last placement PREV; returns the new placement, whose metadata's :home is
  the workspace the shown windows are on. OPTS: :remembered, the workspace
  of the last run, for when no window placed before is shown; :raise?, focus
  the session even when another window has the focus (once, when asked);
  :ours, more windows that count as the session's for the focus (the old
  windows of a brygga-panes handover).

  A window that is new to the plan goes to the session's workspace, moved
  without following, wherever the compositor mapped it. Focus moves only while one
  of the session's windows has it, so a restart never pulls the person away."
  ([wm view wins focus prev] (arrange wm view wins focus prev nil))
  ([wm view wins focus prev {:keys [remembered raise? ours labels hide]}]
   (let [full (cond-> (placement view wins focus)
                (seq labels) (assoc :labels labels)
                ;; Windows about to close: hidden till they go (T440).
                (seq hide) (assoc :closing (vec hide)))]
     (cond
       (and (= full prev) (not raise?)) prev
       (= :segel (:kind wm)) (arrange-segel wm full prev wins ours remembered raise?)
       :else (arrange-simple wm full prev wins ours remembered raise?)))))

(defn events!
  "Call (on-focus window) from a thread whenever the compositor focuses a
  window, so a click or its own focus keys move Rex's focus too, and
  (on-move window) when a window moves to another workspace, so the hub
  remembers where the person put Rex (sway too: the hidden test display)."
  ([wm on-focus] (events! wm on-focus (fn [_])))
  ([wm on-focus on-move]
   (when (= :sway (:kind wm))
     (future
       (try
         ;; sway's IPC itself: swaymsg -m holds its events in a pipe's buffer.
         (let [ch (java.nio.channels.SocketChannel/open (java.net.UnixDomainSocketAddress/of (System/getenv "SWAYSOCK")))
               out (java.nio.channels.Channels/newOutputStream ch)
               in (java.io.DataInputStream. (java.nio.channels.Channels/newInputStream ch))
               le (fn [^long n] (let [b (java.nio.ByteBuffer/allocate 4)] (.order b java.nio.ByteOrder/LITTLE_ENDIAN) (.putInt b (int n)) (.array b)))
               payload (.getBytes "[\"window\"]" "UTF-8")]
           (.write out (.getBytes "i3-ipc" "US-ASCII"))
           (.write out ^bytes (le (alength payload)))
           (.write out ^bytes (le 2))
           (.write out payload)
           (.flush out)
           (loop []
             (let [hdr (byte-array 14)
                   _ (.readFully in hdr)
                   bb (doto (java.nio.ByteBuffer/wrap hdr) (.order java.nio.ByteOrder/LITTLE_ENDIAN))
                   n (.getInt bb 6)
                   body (byte-array n)]
               (.readFully in body)
               (let [ev (json/parse-string (String. body "UTF-8") true)]
                 (when (= "move" (:change ev))
                   (on-move (str (get-in ev [:container :id])))))
               (recur))))
         (catch Exception _ nil))))
   (when (= :segel (:kind wm))
     (future
       (loop []
         (when-not (.isInterrupted (Thread/currentThread))
           (try
             (with-open [ch (java.nio.channels.SocketChannel/open (java.net.UnixDomainSocketAddress/of (segel-socket)))]
               (let [out (java.nio.channels.Channels/newOutputStream ch)
                     rd (java.io.BufferedReader. (java.io.InputStreamReader. (java.nio.channels.Channels/newInputStream ch) "UTF-8"))]
                 (.write out (.getBytes ":subscribe\n" "UTF-8"))
                 (.flush out)
                 (loop []
                   (when-let [l (.readLine rd)]
                     (let [ev (try (edn/read-string l) (catch Exception _ nil))]
                       (when (map? ev)
                         (case (:event ev)
                           :window-focus (when-let [id (:id ev)] (on-focus (format "0x%x" id)))
                           :window-move (when-let [id (:id ev)] (on-move (format "0x%x" id)))
                           :window-map
                           (when-let [id (:id ev)]
                             (let [addr (format "0x%x" id)
                                   keys-to-wake (keep identity [(:tag ev)
                                                                (when (and (string? (:title ev))
                                                                           (str/starts-with? (:title ev) "brygga-slot "))
                                                                  (:title ev))])]
                               (doseq [k keys-to-wake]
                                 (swap! segel-tag-map assoc k addr)
                                 (doseq [p (get @segel-tag-waiters k)]
                                   (deliver p addr)))))
                           :window-unmap
                           (when-let [id (:id ev)]
                             (let [addr (format "0x%x" id)]
                               (swap! segel-tag-map (fn [m] (into {} (remove #(= addr (val %)) m))))))
                           nil)))
                     (recur)))))
             (catch Exception _ nil))
           (try (Thread/sleep 1000) (catch InterruptedException _ nil))
           (recur)))))))
