(ns riverwm.policy
  "Window placement as pure functions. Events from river update STATE; at a
  manage or render sequence the policy answers with requests, vectors of
  [object-id request-name & args], and effects for the outside world."
  (:require [clojure.string :as str]))

;; ---- keys ----

(def modifier-bits {"shift" 1 "ctrl" 4 "alt" 8 "super" 64 "cmd" 64})

(def named-keysyms
  {"return" 0xff0d "space" 0x20 "escape" 0xff1b "tab" 0xff09 "comma" 0x2c "period" 0x2e
   "slash" 0x2f "minus" 0x2d "equal" 0x3d "print" 0xff61 "left" 0xff51 "up" 0xff52
   "right" 0xff53 "down" 0xff54
   "xf86audioraisevolume" 0x1008ff13 "xf86audiolowervolume" 0x1008ff11 "xf86audiomute" 0x1008ff12
   "xf86monbrightnessup" 0x1008ff02 "xf86monbrightnessdown" 0x1008ff03})

(defn parse-chord
  "Super+Shift+Return -> {:keysym 0xff0d :modifiers 65}. A letter is its lower-case keysym."
  [chord]
  (let [parts (map str/lower-case (str/split chord #"\+"))
        k (last parts)
        mods (butlast parts)]
    (doseq [m mods] (when-not (modifier-bits m) (throw (ex-info (str "unknown modifier " m " in " chord) {}))))
    {:keysym (or (named-keysyms k)
                 (when (re-matches #"[a-z0-9]" k) (int (first k)))
                 (throw (ex-info (str "unknown key " k " in " chord) {})))
     :modifiers (reduce + 0 (distinct (map modifier-bits mods)))}))

;; ---- state ----

(defn initial-state
  "The state at start. REMEMBERED is the workspace :remember's windows were
  last moved to (main keeps it across restarts)."
  ([config] (initial-state config nil))
  ([config remembered]
   {:config config :windows {} :order [] :ws 1 :focus {} :output [0 0 1600 1000]
    :seat nil :pending [] :bindings {} :focused-app nil :remembered remembered}))

(defn remembered?
  "Whether APP-ID's windows go back where they were moved (config :remember,
  the Rex windows): a restarted Rex opens on its workspace, not the shown one."
  [config app-id]
  (boolean (some-> (:remember config) :app-id-re re-pattern (re-find (str app-id)))))

(defn rule-workspace [config app-id]
  (some (fn [{:keys [app-id-re workspace]}] (when (re-find (re-pattern app-id-re) (str app-id)) workspace))
        (:rules config)))

(defn on-ws [state ws]
  (filter #(= ws (get-in state [:windows % :ws])) (:order state)))

(defn tiled-on [state ws]
  (remove #(get-in state [:windows % :float?]) (on-ws state ws)))

(defn event
  "Fold one river event into STATE. ID is the object the event is on."
  [state [id iface ev vals]]
  (case [iface ev]
    ["river_window_manager_v1" "window"]
    (let [w (first vals)]
      (-> state
          (assoc-in [:windows w] {:ws (:ws state) :new? true})
          (update :order #(into [w] %))))
    ["river_window_manager_v1" "seat"] (assoc state :seat (first vals))
    ["river_window_manager_v1" "output"] (assoc state :output-id (first vals))
    ["river_window_v1" "app_id"]
    (let [app (first vals)
          ws (when (get-in state [:windows id :new?])
               (or (when (remembered? (:config state) app) (:remembered state))
                   (rule-workspace (:config state) app)))]
      (cond-> (assoc-in state [:windows id :app-id] app)
        ws (assoc-in [:windows id :ws] ws)))
    ["river_window_v1" "title"] (assoc-in state [:windows id :title] (first vals))
    ["river_window_v1" "parent"] (cond-> state (pos? (or (first vals) 0)) (assoc-in [:windows id :float?] true))
    ["river_window_v1" "dimensions"] (assoc-in state [:windows id :dims] vals)
    ["river_window_v1" "fullscreen_requested"] (update state :pending conj [:fullscreen id true])
    ["river_window_v1" "exit_fullscreen_requested"] (update state :pending conj [:fullscreen id false])
    ["river_window_v1" "closed"]
    (-> state
        (update :windows dissoc id)
        (update :order #(vec (remove #{id} %)))
        (update :focus #(into {} (remove (fn [[_ w]] (= w id))) %))
        (update :closed (fnil conj []) id))
    ["river_output_v1" "dimensions"] (update state :output (fn [[x y]] [x y (first vals) (second vals)]))
    ["river_output_v1" "position"] (update state :output (fn [[_ _ w h]] [(first vals) (second vals) w h]))
    ["river_seat_v1" "window_interaction"]
    (let [w (first vals)]
      (cond-> state (get-in state [:windows w]) (assoc-in [:focus (get-in state [:windows w :ws])] w)))
    ["river_xkb_binding_v1" "pressed"]
    (if-let [action (get-in state [:bindings id :action])]
      (update state :pending conj action)
      state)
    state))

;; ---- layout ----

(defn tiles
  "Master and stack: the first window takes the left half, the rest share the right."
  [n [ox oy w h] {:keys [inner outer] :or {inner 5 outer 9}}]
  (let [x0 (+ ox outer) y0 (+ oy outer) w (- w outer outer) h (- h outer outer)]
    (cond
      (zero? n) []
      (= n 1) [[x0 y0 w h]]
      :else (let [mw (quot (- w inner) 2)
                  sw (- w mw inner)
                  sh (quot (- h (* inner (- n 2))) (dec n))]
              (into [[x0 y0 mw h]]
                    (for [i (range (dec n))]
                      [(+ x0 mw inner) (+ y0 (* i (+ sh inner))) sw sh]))))))

(defn focused [state] (get-in state [:focus (:ws state)]))

(defn- cycle-focus [state delta]
  (let [ws (on-ws state (:ws state))
        cur (focused state)
        i (.indexOf ^java.util.List (vec ws) cur)]
    (if (seq ws)
      (assoc-in state [:focus (:ws state)] (nth ws (mod (+ (max i 0) delta) (count ws))))
      state)))

(defn apply-action
  "Apply one bound action to STATE. Returns [state requests effects]."
  [state [kind a b]]
  (case kind
    :workspace [(assoc state :ws a) [] []]
    :move-to (if-let [w (focused state)]
               (let [keep? (remembered? (:config state) (get-in state [:windows w :app-id]))]
                 [(cond-> (-> state (assoc-in [:windows w :ws] a) (update :focus dissoc (:ws state)) (assoc-in [:focus a] w))
                    keep? (assoc :remembered a))
                  []
                  (if keep? [[:remember a]] [])])
               [state [] []])
    :focus [(cycle-focus state (if (= a :next) 1 -1)) [] []]
    :swap-master (if-let [w (focused state)]
                   [(update state :order #(into [w] (remove #{w} %))) [] []]
                   [state [] []])
    :close [state (if-let [w (focused state)] [[w "close"]] []) []]
    :fullscreen (let [w (if (number? a) a (focused state))
                      on? (if (some? b) b (not (get-in state [:windows w :fullscreen?])))]
                  (if (and w (get-in state [:windows w]))
                    [(assoc-in state [:windows w :fullscreen?] on?)
                     (if on? [[w "fullscreen" (:output-id state 0)] [w "inform_fullscreen"]]
                         [[w "exit_fullscreen"] [w "inform_not_fullscreen"]])
                     []]
                    [state [] []]))
    ;; desktop/bin/mux-tab: focus the Rex window, or pick its tab A when it has focus.
    :mux-tab (let [{:keys [app-id select start]} (:mux (:config state))
                   w (first (filter #(= app-id (get-in state [:windows % :app-id])) (:order state)))
                   ws (get-in state [:windows w :ws])]
               (cond (nil? w) [state [] [[:spawn start]]]
                     (= w (focused state)) [state [] [[:spawn (format select a)]]]
                     :else [(-> state (assoc :ws ws) (assoc-in [:focus ws] w)) [] []]))
    :spawn [state [] [[:spawn a]]]
    :exit [state [[:wm "exit_session"]] []]
    [state [] [[:log (str "unknown action " kind)]]]))

(defn manage
  "The answer to manage_start: [state requests effects]."
  [state]
  (let [new-windows (for [[w {:keys [new?]}] (:windows state) :when new?] w)
        [state reqs effs] (reduce (fn [[s rs es] a] (let [[s2 r e] (apply-action s a)] [s2 (into rs r) (into es e)]))
                                  [(assoc state :pending []) [] []] (:pending state))
        ;; a new window takes focus on its workspace
        state (reduce (fn [s [w {:keys [new? ws]}]] (if new? (-> s (assoc-in [:focus ws] w) (update-in [:windows w] dissoc :new?)) s))
                      state (:windows state))
        ;; focus falls back to the first window left on the workspace
        ws (:ws state)
        state (if (focused state) state
                  (if-let [w (first (on-ws state ws))] (assoc-in state [:focus ws] w) state))
        tiled (tiled-on state ws)
        cfg (:gaps (:config state))
        sizes (for [[w [_ _ tw th]] (map vector tiled (tiles (count tiled) (:output state) cfg))
                    :when (not (get-in state [:windows w :fullscreen?]))
                    :when (not= [tw th] (get-in state [:windows w :proposed]))]
                [w tw th])
        state (reduce (fn [s [w tw th]] (assoc-in s [:windows w :proposed] [tw th])) state sizes)
        shown (set (on-ws state ws))
        vis (for [[w {:keys [visible?]}] (:windows state)
                  :let [want (contains? shown w)] :when (not= want visible?)] [w want])
        state (reduce (fn [s [w want]] (assoc-in s [:windows w :visible?] want)) state vis)
        f (focused state)
        app (get-in state [:windows f :app-id])
        focus-reqs (cond f [[:seat "focus_window" f]] (:seat state) [[:seat "clear_focus"]] :else [])]
    [(assoc state :focused-app app :closed [])
     (vec (concat (for [w new-windows] [w "use_ssd"])
                  reqs
                  (for [[w tw th] sizes] [w "propose_dimensions" tw th])
                  (for [[w _ _] sizes] [w "set_tiled" 15])
                  (for [[w want] vis] [w (if want "show" "hide")])
                  focus-reqs))
     (cond-> effs (not= app (:focused-app state)) (conj [:focused-app app]))]))

(defn render
  "The answer to render_start: requests that place each visible window."
  [state]
  (let [ws (:ws state)
        tiled (tiled-on state ws)
        [ox oy ow oh] (:output state)
        cfg (:gaps (:config state))
        pos (map vector tiled (tiles (count tiled) (:output state) cfg))
        floats (filter #(get-in state [:windows % :float?]) (on-ws state ws))
        node #(get-in state [:windows % :node])]
    (vec (concat
          (for [[w [x y]] pos :when (node w)] [(node w) "set_position" x y])
          (for [w floats :when (node w)
                :let [[dw dh] (get-in state [:windows w :dims] [0 0])]]
            [(node w) "set_position" (+ ox (quot (- ow dw) 2)) (+ oy (quot (- oh dh) 2))])
          (for [w floats :when (node w)] [(node w) "place_top"])
          (when-let [f (focused state)]
            (when (and (node f) (get-in state [:windows f :fullscreen?])) [[(node f) "place_top"]]))))))
