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

  placement is the plan, pure; arrange diffs it against the last one and
  dispatches only the change. A window manager is a map: {:kind :hyprland},
  {:kind :sway} (the hidden test display: focus only) or {:kind :fake} (tests:
  dispatches are recorded in :log)."
  (:require [babashka.process :as p]
            [cheshire.core :as json]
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
  "Hyprland's windows as {address {:class :title :workspace :grouped}}."
  []
  (into {} (for [c (json/parse-string (hyprctl "-j" "clients") true)]
             [(:address c) {:class (:class c) :title (:title c) :workspace (get-in c [:workspace :id])
                            :grouped (vec (:grouped c))}])))

(defn dispatch!
  "Run one dispatcher; false when Hyprland refused it."
  [d]
  (let [out (try (str/trim (hyprctl "dispatch" (lua d))) (catch Exception e (ex-message e)))]
    (= "ok" out)))

(defn join!
  "Put window W into the group G is in, or make W a group when G is nil.
  Hyprland joins a window to the group beside it in a direction, so try each
  until it holds."
  [w g]
  (if (nil? g)
    (when (empty? (:grouped (get (clients) w)))
      (dispatch! ["group.toggle" {:window (addr w)}]))
    (loop [[d & more] ["l" "r" "u" "d"]]
      (when d
        (dispatch! ["window.move" {:into_group d :window (addr w)}])
        (when-not (some #{w} (:grouped (get (clients) g)))
          (recur more))))))

;; ---- sway, for the hidden test display ----

(defn- sway-tree []
  (json/parse-string (:out (p/sh "swaymsg" "-t" "get_tree")) true))

(defn- sway-windows []
  (filter :app_id (tree-seq map? #(concat (:nodes %) (:floating_nodes %)) (sway-tree))))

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

(defn home-workspace
  "The workspace of the session's windows: that of a window of the group."
  [wm wins]
  (case (:kind wm)
    :hyprland (let [cs (try (clients) (catch Exception _ {}))]
                (some #(:workspace (get cs %)) wins))
    :fake (:home wm)
    nil))

(defn run-steps!
  [wm ss]
  (doseq [s ss]
    (case (:kind wm)
      :hyprland (if (= :join (first s)) (join! (second s) (nth s 2)) (dispatch! s))
      :sway (when (= "focus" (first s))
              (p/sh "swaymsg" (str "[con_id=" (subs (get-in s [1 :window]) (count "address:")) "] focus")))
      :fake (swap! (:log wm) conj s)
      nil)))

(defn arrange
  "Place the windows for VIEW, WINS (block to window) and FOCUS, given the
  last placement PREV; returns the new placement."
  [wm view wins focus prev]
  (let [next (placement view wins focus)]
    (when (not= next prev)
      (let [home (home-workspace wm (concat (:group next) (:tiled next)))]
        (try (run-steps! wm (steps prev next home))
             (catch Exception _ nil))))
    next))

(defn events!
  "Call (on-focus window) from a thread whenever Hyprland focuses a window,
  so a click or Hyprland's own focus keys move Rex's focus too."
  [wm on-focus]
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
              (recur))))
        (catch Exception _ nil)))))
