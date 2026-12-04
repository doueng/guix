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
          (or (= "vela" want) (and (nil? want) (not-empty (System/getenv "VELA_SOCKET")) (nil? (System/getenv "HYPRLAND_INSTANCE_SIGNATURE")))) {:kind :vela}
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
     ;; Out of the group first: moving a grouped window moves its group.
     (for [w leaves] ["window.move" {:out_of_group true :window (addr w)}])
     (for [w to-hide] ["window.move" {:workspace hidden :follow false :window (addr w)}])
     (when home (for [w to-show] ["window.move" {:workspace (str home) :follow false :window (addr w)}]))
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

(defn- lua-string [s] (str "\"" (str/escape (str s) {\" "\\\"" \\ "\\\\"}) "\""))

(def ^:private lua-prelude
  ;; join: put W into the group G is in, or make W a group when G is nil.
  ;; Hyprland joins a window to the group beside it in a direction, so try
  ;; each until it holds; the join focuses W (the batch gives the focus back
  ;; to Rex's pane after). order: what group-order-steps does, reading the
  ;; group as it is by then.
  "local function A(w) return 'address:' .. w end
local function grp(w) local x = hl.get_window(A(w)); return x and x.group end
local refused = {}
local function rex_has_focus(mine)
  if mine == nil then return true end
  local a = hl.get_active_window()
  if a ~= nil then return mine[a.address] == true end
  local ws = hl.get_active_workspace()
  if ws == nil then return false end
  for _, w in ipairs(hl.get_windows()) do
    if mine[w.address] and w.workspace ~= nil and w.workspace.name == ws.name then return true end
  end
  return false
end
local OURS = rex_has_focus(MINE)
local function focus(w) if OURS then hl.dispatch(hl.dsp.focus({ window = A(w) })) end end
local function join(w, g)
  if g ~= nil then
    local x, y = grp(w), grp(g)
    if x ~= nil and y ~= nil and x == y then return end
    if not OURS then refused[#refused + 1] = w; return end
  end
  if g == nil then
    if grp(w) == nil then hl.dispatch(hl.dsp.group.toggle({ window = A(w) })) end
    if grp(w) == nil then refused[#refused + 1] = w end
    return
  end
  for _, d in ipairs({ 'l', 'r', 'u', 'd' }) do
    hl.dispatch(hl.dsp.focus({ window = A(w) }))
    hl.dispatch(hl.dsp.window.move({ into_group = d, window = A(w) }))
    local x, y = grp(w), grp(g)
    if x ~= nil and y ~= nil and x == y then return end
  end
  refused[#refused + 1] = w
end
local function order(wanted)
  local g = grp(wanted[1])
  if g == nil or not OURS then return end
  local want = {}
  for _, w in ipairs(wanted) do
    local x = grp(w)
    if x ~= nil and x == g then want[#want + 1] = w end
  end
  for i, w in ipairs(want) do
    local j
    for k, m in ipairs(grp(w).members) do if m.address == w then j = k end end
    if j and j > i then
      hl.dispatch(hl.dsp.focus({ window = A(w) }))
      for _ = 1, j - i do hl.dispatch(hl.dsp.group.move_window({ forward = false })) end
    end
  end
end
")

(defn batch-lua
  "Steps SS as one Lua chunk for hyprctl eval: [path args] dispatches,
  [:join w g] and [:order wanted]. Hyprland runs it in one go and draws no
  frame in between, so a window that joins the group never shows beside it
  (T277). MINE, the session's windows, guards the focus: when the person is
  elsewhere by the time it runs (they switched away while the hub placed),
  it focuses nothing and refuses the joins, which focus, for the next try.
  Without MINE (asked to raise Rex) it focuses. A refused join ends it with
  an error naming the windows."
  ([ss] (batch-lua ss nil))
  ([ss mine]
   (let [q #(lua-value (str %))]
     (str (if mine
            (str "local MINE = { " (str/join ", " (for [w mine] (str "[" (q w) "] = true"))) " }\n")
            "local MINE = nil\n")
          lua-prelude
          (str/join "\n" (for [[k a b] ss]
                             (case k
                               :join (str "join(" (q a) ", " (if b (q b) "nil") ")")
                               :order (str "order({ " (str/join ", " (map q a)) " })")
                               "focus" (str "focus(" (q (subs (:window a) (count "address:"))) ")")
                               (str "hl.dispatch(" (lua [k a]) ")"))))
          "\nif #refused > 0 then error('rexg-refused ' .. table.concat(refused, ' ')) end\n"))))

(defn- run-batch!
  "Run steps SS in Hyprland at once; the windows whose join it refused."
  [ss mine]
  (let [{:keys [out err]} (p/sh "hyprctl" "eval" (batch-lua ss mine))
        out (str/trim (str out err))]
    (cond (= "ok" out) #{}
          :else (if-let [[_ ws] (re-find #"rexg-refused ([0-9a-fx ]+)" out)]
                  (set (str/split (str/trim ws) #" "))
                  ;; Hyprland ran none of it: every join waits for the retry.
                  (set (keep (fn [[k w]] (when (= :join k) w)) ss))))))

;; ---- vela, via its Unix domain control socket ($VELA_SOCKET) ----

(defn- vela-socket []
  (or (not-empty (System/getenv "VELA_SOCKET")) "/tmp/vela.sock"))

(defn- vela-ctl
  "Send one EDN/Clojure expression to vela's IPC socket and return its trimmed reply."
  [expr]
  (with-open [ch (java.nio.channels.SocketChannel/open (java.net.UnixDomainSocketAddress/of (vela-socket)))]
    (let [out (java.nio.channels.Channels/newOutputStream ch)
          in (java.io.BufferedReader. (java.io.InputStreamReader. (java.nio.channels.Channels/newInputStream ch) "UTF-8"))]
      (.write out (.getBytes (str expr "\n") "UTF-8"))
      (.flush out)
      (.shutdownOutput ch)
      (str/trim (or (.readLine in) "")))))

(defn- vela-id [w]
  (cond
    (integer? w) (long w)
    (string? w) (if-let [[_ hex] (re-find #"^0x([0-9a-fA-F]+)$" w)]
                  (Long/parseLong hex 16)
                  (parse-long w))
    :else nil))

(defn- vela-clients []
  (into {} (for [c (json/parse-string (vela-ctl "[:hyprctl \"clients\"]") true)]
             [(:address c) {:class (:class c) :title (:title c) :workspace (get-in c [:workspace :id])
                            :ws-name (get-in c [:workspace :name])
                            :grouped (vec (:grouped c))}])))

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
                   :vela (some (fn [[a c]] (when (and (= class (:class c)) (= title (:title c))) a)) (vela-clients))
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
         :vela (into {} (for [[a c] (vela-clients)] [a (:ws-name c)]))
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

(defn grouping
  "Each window's group, in Hyprland's order: {window [member ..]}, only the
  grouped ones; {} when unknown or under another window manager."
  [wm]
  (try (case (:kind wm)
         :hyprland (into {} (for [[a c] (clients) :when (seq (:grouped c))] [a (:grouped c)]))
         :vela (into {} (for [[a c] (vela-clients) :when (seq (:grouped c))] [a (:grouped c)]))
         :fake (or (some-> (:grouping wm) deref) {})
         {})
       (catch Exception _ {})))

(defn focused-window
  "The window that has the focus: an address, a sway con id, or :fake's :focused."
  [wm]
  (try (case (:kind wm)
         :hyprland (:address (json/parse-string (hyprctl "-j" "activewindow") true))
         :vela (:address (json/parse-string (vela-ctl "[:hyprctl \"activewindow\"]") true))
         :sway (some #(when (:focused %) (str (:id %))) (sway-windows))
         :fake (:focused wm)
         nil)
       (catch Exception _ nil)))

(defn shown-workspace
  "The name of the workspace Hyprland shows, or nil."
  [wm]
  (try (case (:kind wm)
         :hyprland (:name (json/parse-string (hyprctl "-j" "activeworkspace") true))
         :vela (:name (json/parse-string (vela-ctl "[:hyprctl \"activeworkspace\"]") true))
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
  their labels by it (rexg.hints/rects)."
  [wm w]
  (try (case (:kind wm)
         :hyprland (let [c (some #(when (= w (:address %)) %) (json/parse-string (hyprctl "-j" "clients") true))
                         m (some #(when (= (:monitor c) (:id %)) %) (json/parse-string (hyprctl "-j" "monitors") true))]
                     (when (and c m)
                       (let [[x y] (:at c) [cw ch] (:size c)]
                         {:x (- x (:x m)) :y (- y (:y m)) :w cw :h ch :scale (:scale m 1)})))
         :vela (let [c (some #(when (= w (:address %)) %) (json/parse-string (vela-ctl "[:hyprctl \"clients\"]") true))
                     m (first (json/parse-string (vela-ctl "[:hyprctl \"monitors\"]") true))]
                 (when (and c m)
                   (let [[x y] (:at c) [cw ch] (:size c)]
                     {:x (- x (:x m 0)) :y (- y (:y m 0)) :w cw :h ch :scale (:scale m 1)})))
         :sway (sway-window-rect w)
         :fake (get (:rects wm) w)
         nil)
       (catch Exception _ nil)))

(defn- run-each!
  "Run the steps SS one by one, under sway or a fake window manager."
  [wm ss]
  (reduce
   (fn [failed s]
    (let [ok (case (:kind wm)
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

(defn run-steps!
  "Run the steps SS; returns the windows whose join Hyprland refused.
  Hyprland runs them all in one batch (batch-lua)."
  [wm ss]
  (if (= :hyprland (:kind wm))
    (if (empty? ss)
      #{}
      (let [failed (run-batch! ss (:mine wm))]
        (when-let [log (:log-fn wm)]
          (doseq [s ss] (log "wm" (pr-str s) (if (and (= :join (first s)) (failed (second s))) "refused" "ok"))))
        failed))
    (run-each! wm ss)))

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
        :vela (when-let [ws (parse-long (str home))]
                (try (vela-ctl (pr-str (list 'vela.main/set-rule!
                                             {:name "ghostty-rex-home" :class re :workspace ws :no-focus true})))
                     (catch Exception _ nil)))
        :sway (do (sway-msg! (str "assign [app_id=\"" sway-re "\"] workspace " home))
                  (sway-msg! (str "no_focus [app_id=\"" sway-re "\"]")))
        :fake (swap! (:log wm) conj [:open-rule home])
        nil))))

(defn- arrange-vela
  "Declaratively reconcile Rex tabs and tiled panes in vela via one IPC call."
  [wm full prev wins ours remembered raise?]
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
        spec {:workspace ws
              :tabs (vec (keep vela-id (:group full)))
              :active (some-> (:active full) vela-id)
              :tiled (vec (keep vela-id (:tiled full)))
              :hidden (vec (keep vela-id (:hidden full)))
              :focus (some-> (:focus full) vela-id)
              :ours? (boolean ours?)
              :raise? (boolean raise?)}
        ok? (try
              (let [reply (vela-ctl (pr-str (list 'vela.main/reconcile-rex! spec)))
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
   (let [full (placement view wins focus)]
     (cond
       (and (= full prev) (not raise?))
       prev

       (= :vela (:kind wm))
       (arrange-vela wm full prev wins ours remembered raise?)

       :else
       (let [hypr? (= :hyprland (:kind wm))
             ours? (or raise? (focused-ours? wm (concat (vals wins) ours)))
             ;; Windows in one group with a tab of the plan's are in the
             ;; group, whatever the last plan says: a hub after M-x Client:
             ;; reload starts with none, and Hyprland's auto_group puts a
             ;; window that opens beside the focused tab in it. Tabs stay,
             ;; others leave.
             actual (grouping wm)
             together? (fn [w] (some (set (:group full)) (remove #{w} (get actual w))))
             prev (if-let [more (seq (remove (set (:group prev))
                                             (filter together? (concat (:group full) (:tiled full) (:hidden full)))))]
                    (update prev :group #(vec (concat % more)))
                    prev)
             grouped (set (:group prev))
             ;; A join focuses the window, so while another window has the
             ;; focus the windows that would join the group wait hidden, not
             ;; tiled beside it: there they would show when the person comes
             ;; back and then jump into the group (T277). The first of a new
             ;; group founds it now: that takes no focus.
             wait (when (and hypr? (not ours?))
                    (let [joins (remove grouped (:group full))]
                      (set (if (some grouped (:group full)) joins (rest joins)))))
             next (cond-> full
                    (seq wait) (-> (update :group #(filterv (complement wait) %))
                                   (update :hidden into wait)))
             known (into grouped (concat (:tiled prev) (:hidden prev)))
             shown (vec (concat (:group next) (:tiled next)))
             wsm (workspaces wm)
             home (or (home-workspace wm (filter known shown) wsm) remembered (home-workspace wm shown wsm))
             ss (concat (when home
                          (for [w (remove known shown) :when (not= home (get wsm w))]
                            ["window.move" {:workspace (str home) :follow false :window (addr w)}]))
                        (steps prev next home)
                        (when (and raise? (:focus next)) [["focus" {:window (addr (:focus next))}]]))
             ss (cond->> ss (not ours?) (remove #(= "focus" (first %))))
             joined? (some #(= :join (first %)) ss)
             ;; Hyprland orders the group by when and where each window
             ;; joined: put it back in tab order, then the group shows the
             ;; active tab and Rex's pane gets the focus, which a join moves.
             order? (and ours? hypr? (< 1 (count (:group next))) (or joined? (not= (:group prev) (:group next))))
             ss (cond-> (vec ss)
                  order? (into (cond-> [[:order (:group next)]]
                                 (:active next) (conj ["focus" {:window (addr (:active next))}]))))
             to-focus ["focus" {:window (addr (:focus next))}]
             ss (cond-> ss
                  (and ours? (:focus next) (or joined? order?) (not= to-focus (peek ss)))
                  (conj to-focus))
             _ (when-let [log (:log-fn wm)]
                 (when (or (seq wait) (seq ss)) (log "place" (if ours? "with Rex focused" "while away") (pr-str {:wait wait}))))
             failed (try (run-steps! (cond-> wm (not raise?) (assoc :mine (set (concat (vals wins) ours)))) ss)
                         (catch Exception _ #{}))
             ;; A refused join stays out of the group, so the next arrange
             ;; tries it again; :retry asks for one.
             next (cond-> next (seq failed) (update :group #(filterv (complement failed) %)))]
         (with-meta next {:home (or (home-workspace wm shown) home) :retry (boolean (seq failed))}))))))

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
   (when (= :vela (:kind wm))
     (future
       (loop []
         (when-not (.isInterrupted (Thread/currentThread))
           (try
             (with-open [ch (java.nio.channels.SocketChannel/open (java.net.UnixDomainSocketAddress/of (vela-socket)))]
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
                           nil)))
                     (recur)))))
             (catch Exception _ nil))
           (try (Thread/sleep 1000) (catch InterruptedException _ nil))
           (recur)))))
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
