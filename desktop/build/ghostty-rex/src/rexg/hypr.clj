(ns rexg.hypr
  "Where the windows mode's pane windows go (rexg.windows): Hyprland does
  the layout, this only tells it the Rex session's shape.

  - Tabs are a Hyprland group: the first pane of each Rex tab is in one
    group on the session's workspace, in tab order, so the group bar is the
    tab bar and the group's active window is Rex's active tab.
  - The other panes of the active tab tile beside the group; those of the
    other tabs wait on the special workspace rexg, hidden.
  - Focus follows Rex's focused pane, and Hyprland's focus goes back to Rex
    (events!), so either side can move it.

  - Where they live is remembered (W377): the session's workspace is kept in
    $XDG_STATE_HOME/ghostty-rex/placement.edn, and windows the hub opens
    later (a restart, a reboot, a pane made again) map there without focus
    (open-rule!), so Rex comes back where it was and never takes the focus
    from the window the person is in. The hub moves focus only while one of
    its windows has it, or once when asked to (GHOSTTY_REX_FOCUS=1).

  placement is the plan, pure; arrange diffs it against the last one and
  dispatches only the change. A window manager is a map: {:kind :hyprland},
  {:kind :sway} (the hidden test display: focus and workspaces) or {:kind :fake} (tests:
  dispatches are recorded in :log)."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(def hidden "special:rexg")

(defn detect
  "The window manager this process runs under, or nil. GHOSTTY_REX_WM=none
  turns placement off."
  []
  (let [want (System/getenv "GHOSTTY_REX_WM")]
    (cond (= "none" want) nil
          (or (= "sway" want) (and (nil? want) (System/getenv "SWAYSOCK") (nil? (System/getenv "HYPRLAND_INSTANCE_SIGNATURE")))) {:kind :sway}
          (System/getenv "HYPRLAND_INSTANCE_SIGNATURE") {:kind :hyprland}
          :else nil)))

;; ---- the plan ----

(defn placement
  "Where each window goes for VIEW (rexg.model/view-of) with WINS, block to
  window, and FOCUS, the focused block: {:group [win ..] in tab order, :tiled
  #{win} beside it, :hidden #{win}, :active win (the group's shown member),
  :focus win}. A pane without a window is left out."
  [view wins focus]
  (let [tabs (:windows view)
        active (or (some #(when (= (:id %) (:active view)) %) tabs) (first tabs))
        firsts (keep #(some-> % :tiles first :block) tabs)
        rest-of (fn [t] (keep #(wins (:block %)) (rest (:tiles t))))]
    {:group (vec (keep wins firsts))
     :active (some-> active :tiles first :block wins)
     :tiled (set (rest-of active))
     :hidden (set (mapcat rest-of (remove #(= % active) tabs)))
     :focus (or (wins focus) (some-> active :tiles first :block wins))}))

(defn group-order-steps
  "The dispatches that put the group's members ACTUAL (Hyprland's order) in
  the order WANTED (the plan's :group, Rex's tab order), so the group bar's
  Nth window is Rex's tab N, the one mx.tab.select_N goes to. Hyprland puts
  a joining window after the group's current member, not last, so a tab
  made while an earlier one was shown lands in the middle (T271). Each
  window, first to last, is focused (which makes it the group's current
  member) and swapped back to its place; it never sits at the front when
  swapped, so Hyprland's wrap-around never applies. Windows in ACTUAL that
  the plan lacks end up after the rest."
  [actual wanted]
  (let [actual (vec actual)
        wanted (filterv (set actual) wanted)]
    (loop [order actual i 0 out []]
      (if (>= i (count wanted))
        out
        (let [w (nth wanted i)
              j (.indexOf ^java.util.List order w)]
          (if (= i j)
            (recur order (inc i) out)
            (recur (vec (concat (subvec order 0 i) [w] (subvec order i j) (subvec order (inc j))))
                   (inc i)
                   (into (conj out ["focus" {:window (str "address:" w)}])
                         (repeat (- j i) ["group.move_window" {:forward false}])))))))))

(defn- lua-value [v]
  (cond (map? v) (str "{ " (str/join ", " (for [[k x] (sort-by (comp name key) v)] (str (name k) " = " (lua-value x)))) " }")
        (string? v) (str "\"" (str/escape v {\" "\\\"" \\ "\\\\"}) "\"")
        (keyword? v) (lua-value (name v))
        :else (str v)))

(defn lua
  "The Lua dispatcher expression for [PATH ARGS], as hyprctl dispatch takes it."
  [[path args]]
  (str "hl.dsp." path "(" (when args (lua-value args)) ")"))

(defn- addr [w] (str "address:" w))

(defn steps
  "The dispatches from placement PREV to NEXT, as [path args] pairs: windows
  to hide or show, the group to fix, the active tab and the focus. HOME is the
  session's workspace."
  [prev next home]
  (let [shown (fn [pl] (into (set (:group pl)) (:tiled pl)))
        to-hide (remove (:hidden prev #{}) (:hidden next))
        to-show (filter (:hidden prev #{}) (shown next))
        grouped (set (:group prev))
        joins (remove grouped (:group next))
        ;; The group's member that founds it, when it has none yet.
        anchor (or (first (filter grouped (:group next))) (first joins))
        leaves (filter grouped (concat (:tiled next) (:hidden next)))]
    (concat
     (for [w to-hide] ["window.move" {:workspace hidden :follow false :window (addr w)}])
     (when home (for [w to-show] ["window.move" {:workspace (str home) :follow false :window (addr w)}]))
     (for [w leaves] ["window.move" {:out_of_group true :window (addr w)}])
     ;; The group's first member makes it; each one after joins it (join!).
     (for [w joins] [:join w (when (not= w anchor) anchor)])
     (when (and (:active next) (not= (:active next) (:active prev)) (not= (:active next) (:focus next)))
       [["focus" {:window (addr (:active next))}]])
     (when (and (:focus next) (or (not= (:focus next) (:focus prev)) (not= (:active next) (:active prev))))
       [["focus" {:window (addr (:focus next))}]]))))

;; ---- Hyprland ----

(defn- hyprctl [& args]
  (let [{:keys [exit out err]} (apply p/sh "hyprctl" args)]
    (if (zero? exit) out (throw (ex-info (str "hyprctl " (str/join " " args) ": " err) {})))))

(defn clients
  "Hyprland's windows as {address {:class :title :workspace :ws-name :grouped}}."
  []
  (into {} (for [c (json/parse-string (hyprctl "-j" "clients") true)]
             [(:address c) {:class (:class c) :title (:title c) :workspace (get-in c [:workspace :id])
                            :ws-name (get-in c [:workspace :name])
                            :grouped (vec (:grouped c))}])))

(defn dispatch!
  "Run one dispatcher; false when Hyprland refused it."
  [d]
  (let [out (try (str/trim (hyprctl "dispatch" (lua d))) (catch Exception e (ex-message e)))]
    (= "ok" out)))

(defn- lua-string [s] (str "\"" (str/escape (str s) {\" "\\\"" \\ "\\\\"}) "\""))

(defn join!
  "Put window W into the group G is in, or make W a group when G is nil.
  Hyprland joins a window to the group beside it in a direction, so try each
  until it holds."
  [w g]
  (if (nil? g)
    (or (seq (:grouped (get (clients) w)))
        (dispatch! ["group.toggle" {:window (addr w)}]))
    ;; The join moves the focused window: W first (arrange gives the focus
    ;; back to Rex's pane after).
    (loop [[d & more] ["l" "r" "u" "d"]]
      (if-not d
        false
        (do (dispatch! ["focus" {:window (addr w)}])
            (dispatch! ["window.move" {:into_group d :window (addr w)}])
            (or (boolean (some #{w} (:grouped (get (clients) g))))
                (recur more)))))))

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

;; ---- the interface rexg.windows uses ----

(defn find-window
  "The window of CLASS titled TITLE, waiting up to 5 s for it to map."
  [wm class title]
  (loop [i 0]
    (let [w (try (case (:kind wm)
                   :hyprland (some (fn [[a c]] (when (and (= class (:class c)) (= title (:title c))) a)) (clients))
                   :sway (some #(when (and (= class (:app_id %)) (= title (:name %))) (str (:id %))) (sway-windows))
                   :fake (get @(:titles wm) title)
                   nil)
                 (catch Exception _ nil))]
      (or w (when (< i 25) (Thread/sleep 200) (recur (inc i)))))))

(defn- special? [ws] (str/starts-with? (str ws) "special"))

(defn workspaces
  "The workspace name of each window: {window name}; {} when unknown."
  [wm]
  (try (case (:kind wm)
         :hyprland (into {} (for [[a c] (clients)] [a (:ws-name c)]))
         :sway (sway-workspaces)
         :fake (or (some-> (:workspaces wm) deref) {})
         {})
       (catch Exception _ {})))

(defn home-workspace
  "The workspace of the session's windows: the one most of WINS are on,
  leaving out special ones (the hidden tabs'), as a name such as \"2\"; on
  a tie, that of the earliest. WSM is workspaces' map, read when not given."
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
         :hyprland (:address (json/parse-string (hyprctl "-j" "activewindow") true))
         :sway (some #(when (:focused %) (str (:id %))) (sway-windows))
         :fake (:focused wm)
         nil)
       (catch Exception _ nil)))

(defn focused-ours?
  "Whether one of WINS has the focus. A fake window manager with no
  :focused counts as focused, as tests of the plan assume."
  [wm wins]
  (if (and (= :fake (:kind wm)) (not (contains? wm :focused)))
    true
    (contains? (set wins) (focused-window wm))))

(defn group-members
  "The members of the group window W is in, in Hyprland's order; [] when
  unknown or under another window manager."
  [wm w]
  (try (case (:kind wm)
         :hyprland (:grouped (get (clients) w) [])
         [])
       (catch Exception _ [])))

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
  their labels by it (rexg.hints/rects)."
  [wm w]
  (try (case (:kind wm)
         :hyprland (let [c (some #(when (= w (:address %)) %) (json/parse-string (hyprctl "-j" "clients") true))
                         m (some #(when (= (:monitor c) (:id %)) %) (json/parse-string (hyprctl "-j" "monitors") true))]
                     (when (and c m)
                       (let [[x y] (:at c) [cw ch] (:size c)]
                         {:x (- x (:x m)) :y (- y (:y m)) :w cw :h ch :scale (:scale m 1)})))
         :sway (sway-window-rect w)
         :fake (get (:rects wm) w)
         nil)
       (catch Exception _ nil)))

(defn run-steps!
  "Run the steps SS; returns the windows whose join Hyprland refused."
  [wm ss]
  (reduce
   (fn [failed s]
    (let [ok (case (:kind wm)
               :hyprland (if (= :join (first s)) (join! (second s) (nth s 2)) (dispatch! s))
               ;; sway has no groups or special workspaces: only focus and
               ;; moves between real workspaces.
               :sway (let [[k {:keys [window workspace]}] s
                           id (some-> window (subs (count "address:")))]
                       (cond (= "focus" k) (sway-msg! (str "[con_id=" id "] focus"))
                             (and (= "window.move" k) workspace (not (special? workspace)))
                             (sway-msg! (str "[con_id=" id "] move container to workspace " workspace))
                             :else true))
               :fake (do (swap! (:log wm) conj s) true)
               true)]
      (when-let [log (:log-fn wm)] (log "wm" (pr-str s) (if ok "ok" "refused")))
      (cond-> failed (and (not ok) (= :join (first s))) (conj (second s)))))
   #{} ss))

;; ---- where the session lives, across restarts ----

(defn memory-file []
  (str (fs/path (or (System/getenv "XDG_STATE_HOME") (str (fs/home) "/.local/state")) "ghostty-rex" "placement.edn")))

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

(defn- hypr-workspace [ws] (if (re-matches #"-?\d+" (str ws)) (str ws) (str "name:" ws)))

(defn open-rule!
  "Before the hub opens a window of CLASS: make it map on workspace HOME
  without taking the focus. Hyprland: one named window rule, replaced each
  time (a window's title is set after it maps, so the rule matches the
  class). sway: an assign and a no_focus, which sway keeps until it exits."
  [wm class home]
  (when home
    (let [re (str "^" (str/replace class "." "\\.") "$")
          sway-re (str "^" class "$")]
      (case (:kind wm)
        :hyprland (try (hyprctl "eval" (str "hl.window_rule({ name = \"ghostty-rex-home\", match = { class = " (lua-string re) " }, "
                                             "workspace = " (lua-string (str (hypr-workspace home) " silent")) ", no_initial_focus = true })"))
                       (catch Exception _ nil))
        :sway (do (sway-msg! (str "assign [app_id=\"" sway-re "\"] workspace " home))
                  (sway-msg! (str "no_focus [app_id=\"" sway-re "\"]")))
        :fake (swap! (:log wm) conj [:open-rule home])
        nil))))

(defn arrange
  "Place the windows for VIEW, WINS (block to window) and FOCUS, given the
  last placement PREV; returns the new placement, whose metadata's :home is
  the workspace the shown windows are on. OPTS: :remembered, the workspace
  of the last run, for when no window placed before is shown; :raise?, focus
  the session even when another window has the focus (once, when asked);
  :ours, more windows that count as the session's for the focus (the old
  windows of a rexg-panes handover).

  A window that is new to the plan goes to the session's workspace, moved
  without following, wherever Hyprland mapped it. Focus moves only while one
  of the session's windows has it, so a restart never pulls the person away."
  ([wm view wins focus prev] (arrange wm view wins focus prev nil))
  ([wm view wins focus prev {:keys [remembered raise? ours]}]
   (let [next (placement view wins focus)]
     (if (and (= next prev) (not raise?))
       prev
       (let [known (into (set (:group prev)) (concat (:tiled prev) (:hidden prev)))
             shown (vec (concat (:group next) (:tiled next)))
             wsm (workspaces wm)
             home (or (home-workspace wm (filter known shown) wsm) remembered (home-workspace wm shown wsm))
             ours? (or raise? (focused-ours? wm (concat (vals wins) ours)))
             ss (concat (when home
                          (for [w (remove known shown) :when (not= home (get wsm w))]
                            ["window.move" {:workspace (str home) :follow false :window (addr w)}]))
                        (steps prev next home)
                        (when (and raise? (:focus next)) [["focus" {:window (addr (:focus next))}]]))
             ;; Hyprland joins a group only on a shown workspace, and the
             ;; join focuses the window: the joins wait until the session
             ;; has the focus, when the person comes back to it.
             defer? (and (not ours?) (= :hyprland (:kind wm)) (some #(= :join (first %)) ss))
             ss (cond->> ss
                  (not ours?) (remove #(= "focus" (first %)))
                  defer? (remove #(= :join (first %))))
             next (cond-> next defer? (assoc :group (filterv (set (:group prev)) (:group next))))
             ;; A join moves the focus: Rex's pane gets it back last.
             ss (cond-> (vec ss)
                  (and ours? (:focus next) (some #(= :join (first %)) ss)
                       (not= ["focus" {:window (addr (:focus next))}] (last ss)))
                  (conj ["focus" {:window (addr (:focus next))}]))]
         (let [failed (try (run-steps! wm ss) (catch Exception _ #{}))
               ;; A refused join (during a workspace switch's animation the
               ;; neighbours are not where they will be) stays out of the
               ;; group, so the next arrange tries it again; :retry asks for one.
               next (cond-> next (seq failed) (update :group #(filterv (complement failed) %)))]
           ;; Hyprland orders the group by when and where each window
           ;; joined: put it back in tab order, then Rex's pane gets the focus.
           (when (and ours? (= :hyprland (:kind wm)) (< 1 (count (:group next)))
                      (or (some #(= :join (first %)) ss) (not= (:group prev) (:group next))))
             (let [rs (try (group-order-steps (group-members wm (first (:group next))) (:group next))
                           (catch Exception _ nil))]
               (when (seq rs)
                 (try (run-steps! wm (cond-> (vec rs)
                                        ;; The group shows the active tab again.
                                        (:active next) (conj ["focus" {:window (addr (:active next))}])
                                        (and (:focus next) (not= (:focus next) (:active next)))
                                        (conj ["focus" {:window (addr (:focus next))}])))
                      (catch Exception _ nil)))))
           (with-meta next {:home (or (home-workspace wm shown) home) :retry (boolean (seq failed))})))))))

(defn events!
  "Call (on-focus window) from a thread whenever Hyprland focuses a window,
  so a click or Hyprland's own focus keys move Rex's focus too, and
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
   (when (= :hyprland (:kind wm))
     (future
       (try
         (let [dir (or (System/getenv "XDG_RUNTIME_DIR") "/tmp")
               sock (str dir "/hypr/" (System/getenv "HYPRLAND_INSTANCE_SIGNATURE") "/.socket2.sock")
               ch (java.nio.channels.SocketChannel/open (java.net.UnixDomainSocketAddress/of sock))
               rd (java.io.BufferedReader. (java.io.InputStreamReader. (java.nio.channels.Channels/newInputStream ch) "UTF-8"))]
           (loop []
             (when-let [l (.readLine rd)]
               (when (str/starts-with? l "activewindowv2>>")
                 (on-focus (str "0x" (str/replace (subs l (count "activewindowv2>>")) #"^0x" ""))))
               (when (str/starts-with? l "movewindowv2>>")
                 (on-move (str "0x" (str/replace (first (str/split (subs l (count "movewindowv2>>")) #",")) #"^0x" ""))))
               (recur))))
         (catch Exception _ nil))))))
