(ns user.config
  (:require [babashka.fs :as fs]
            [clojure.edn]
            [clojure.string :as str]
            [segel.core :as core]
            [segel.default :as defaults]
            [segel.keys :as keys]
            [segel.main :as vm]))

(def tokens
  (let [f (str (System/getenv "HOME") "/.config/design/tokens.edn")]
    (when (fs/exists? f) (clojure.edn/read-string (slurp f)))))

(defn- token [& path] (get-in tokens path))

(some-> (resolve 'segel.ui/set-tokens!) deref (apply [tokens]))

(core/set-visuals! (let [pane (token :glass :pane)
                         {:keys [resize-ms tab-ms reduce]} (token :motion)]
                     (cond-> {:blur true
                              :radius (double (or (token :radius :lg) 11))
                              :glass true
                              :glass-layers true}
                       pane (assoc :glass-bezel (:bezel pane) :glass-refraction (:refraction pane)
                                   :glass-sharp (:sharp pane) :glass-tint-alpha (:tint-alpha pane)
                                   :glass-blur (:levels pane))
                       resize-ms (assoc :resize-ms (if reduce 0 resize-ms))
                       tab-ms (assoc :tab-ms (if reduce 0 tab-ms)))))

(some-> (resolve 'segel.core/set-touchpad!)
        deref
        (apply [{:tap true
                 :tap-button-map :lrm
                 :tap-drag false
                 :drag-lock :off
                 :three-finger-drag true
                 :natural-scroll true
                 :pointer-speed 0.55
                 :scroll-speed 1.0
                 :scroll-axis-lock true
                 :dwt true
                 :dwt-ms 180}]))

(some-> (resolve 'segel.core/set-cursor!)
        deref
        (apply [{:size 20.0
                 :hide-on-type true
                 :hide-idle-ms 3000}]))

(let [wallpaper (str (System/getenv "HOME") "/.config/segel/wallpaper.jpg")]
  (when (fs/exists? wallpaper)
    (core/load-wallpaper! wallpaper)))

(def ^:private kaj-pane-class "dev.engstrand.KajPane")

(defn- kaj-run! [action]
  (let [kaj-cmd (case action
                  ("mx.tab.new" "mx.leader.t_n") ["tab.new"]
                  ("mx.tab.close" "mx.leader.d" "mx.leader.t_d" "mx.leader.b_d" "mx.leader.w_d") ["tab.close"]
                  ("mx.tab.next" "mx.leader.w_w") ["tab.next"]
                  "mx.tab.prev" ["tab.prev"]
                  "mx.leader.t_shift_h" ["tab.move_left"]
                  "mx.leader.t_shift_l" ["tab.move_right"]
                  (if-let [[_ n] (re-matches #"mx\.tab\.select_(\d+)" (str action))]
                    ["tab.select" n]
                    [action]))]
    (apply defaults/spawn! "kaj" "ctl" kaj-cmd)))

(defn- kaj-do [action] #(kaj-run! action))

(defn- copy-by-hint! [] (defaults/spawn! "sh" "-c" "~/.local/bin/kaj-hints"))

(defn- kaj-panes []
  (filter #(= kaj-pane-class (:class %)) (vm/windows)))

(defn- close-kaj-window!
  "Close every Kaj pane: to the user, all the tabs are one window. The server stays, with
  the windows that are in no tab, and opens a fresh tab when next asked."
  []
  (doseq [w (kaj-panes)] (core/close! (:id w))))

(defn- focus-window! [id]
  (vm/focus! id)
  (= id (vm/focused)))

(defn- window-id [addr]
  (when-let [[_ hex] (re-find #"^0x([0-9a-fA-F]+)$" (str addr))]
    (Long/parseLong hex 16)))

(defn- window-id-by-tag [tag]
  (when (string? tag)
    (some #(when (= tag (:tag %)) (:id %)) (vm/windows))))

(defn- tab-panes
  "The windows of the Kaj tab window ID is in, the tab's own first: a Tern
  pair (the Inbox's thread over its list) is one tab of two windows."
  [id]
  (let [st @vm/wm
        ws (get-in st [:windows id :ws])]
    (or (some (fn [[tab {:keys [tiled]}]]
                (when (some #{id} (cons tab tiled)) (into [tab] tiled)))
              (get-in st [:ws-kaj-tabs ws :layouts]))
        [id])))

(defn- last-pane
  "The pane of ID's tab that had the keyboard last. Focusing the tab's own
  window instead sends the Inbox list's j and k to the thread above it."
  [id]
  (when id
    (let [st @vm/wm
          history (get-in st [:focus-history (get-in st [:windows id :ws])] [])]
      (or (some (set (tab-panes id)) (rseq history)) id))))

(defn- tab-win-id [tab]
  (or (window-id (:focus tab))
      (window-id-by-tag (:tag tab))))

(defn- focus-tab-pane!
  "Focus the last-focused pane of window ID's Kaj tab, delegating to
  segel.main/focus-tab-pane! when available."
  [id]
  (when id
    (if-let [f (resolve 'segel.main/focus-tab-pane!)]
      (do (f id) (boolean (some #{(vm/focused)} (tab-panes id))))
      (focus-window! (last-pane id)))))

(defn- kaj-windows []
  (try (clojure.edn/read-string
        (slurp (str (or (System/getenv "XDG_RUNTIME_DIR") "/tmp") "/kaj/windows.edn")))
       (catch Exception _ nil)))

(defn- tab-at [tabs n]
  (when (seq tabs)
    (nth tabs (dec (if (< n 9) (min n (count tabs)) (count tabs))))))

(defn- show-tab!
  ([n] (show-tab! (:tabs (kaj-windows)) n))
  ([tabs n]
   (let [id (tab-win-id (tab-at tabs n))]
     (when-not (and id (focus-tab-pane! id))
       (kaj-run! (str "mx.tab.select_" n))))))

(defn- step-tab! [delta action]
  (let [tabs (:tabs (kaj-windows))
        here (first (tab-panes (vm/focused)))
        here-tag (get-in @vm/wm [:windows here :tag])
        i (first (keep-indexed
                  (fn [i t]
                    (when (or (some #(= here (window-id %)) (:wins t))
                              (and here-tag (= here-tag (:tag t))))
                      i))
                  tabs))
        j (when i (max 0 (min (dec (count tabs)) (+ i delta))))
        id (when j (tab-win-id (nth tabs j)))]
    (cond
      (and id (focus-tab-pane! id)) nil
      (and j (< j 8)) (kaj-run! (str "mx.tab.select_" (inc j)))
      :else (kaj-run! action))))

(defn- kaj-tab! [n]
  (let [here (get-in @vm/wm [:windows (vm/focused)])
        hw (kaj-windows)
        focus-id (tab-win-id {:focus (:focus hw) :tag (:focus hw)})]
    (cond
      (empty? (kaj-panes)) (defaults/spawn! "sh" "-c" (str "~/.local/bin/mux-tab " n))
      (= kaj-pane-class (:class here)) (show-tab! n)
      :else (when-not (and focus-id (focus-tab-pane! focus-id))
              (defaults/spawn! "sh" "-c" (str "~/.local/bin/mux-tab " n))))))

(defn- jj-tab! []
  (let [tabs (:tabs (kaj-windows))
        i (first (keep-indexed (fn [i t] (when (re-find #"^jj(ui)?( |$)" (str (:label t))) i)) tabs))
        id (when i (tab-win-id (nth tabs i)))]
    (cond
      (or (and id (focus-tab-pane! id)) (and i (< i 8) (do (kaj-run! (str "mx.tab.select_" (inc i))) true)))
      (when-not (= "jjui" (str (:label (nth tabs i))))
        (defaults/spawn! "nice" "-n" "10" "sh" "-c" "~/.local/bin/repos retitle"))
      :else (defaults/spawn! "sh" "-c" "~/.local/bin/repos tab"))))

(defonce ^:private take-counter (atom 0))

(def ^:private kaj-leader
  {:title "Kaj"
   :keys [["SPC" {:label "Command Palette (M-x)" :fn (kaj-do "mx.leader.palette")}]
          [","   {:label "Switch buffer/tab" :fn (kaj-do "mx.leader.comma")}]
          ["."   {:label "Switch workspace" :fn (kaj-do "mx.leader.period")}]
          ["d"   {:label "Close pane" :fn (kaj-do "mx.leader.d")}]
          ["a"   {:label "Agents" :fn (kaj-do "mx.leader.a")}]
          ["e"   {:label "Edit scrollback" :fn (kaj-do "mx.leader.e")}]
          ["u"   {:label "Next blocked agent" :fn (kaj-do "mx.leader.u")}]
          ["U"   {:label "Next agent wanting attention" :fn (kaj-do "mx.leader.shift_u")}]
          ["i"   {:label "Utkik inbox" :fn (kaj-do "mx.leader.i")}]
          ["V"   {:label "varv inbox" :fn (kaj-do "mx.leader.shift_v")}]
          ["?"   {:label "Describe command" :fn (kaj-do "mx.leader.question")}]
          ["w"   {:title "Window"
                  :keys [["h" {:label "Focus left" :fn #(vm/focus-dir! :left)}]
                         ["j" {:label "Focus down" :fn #(vm/focus-dir! :down)}]
                         ["k" {:label "Focus up" :fn #(vm/focus-dir! :up)}]
                         ["l" {:label "Focus right" :fn #(vm/focus-dir! :right)}]
                         ["s" {:label "Split below" :fn (kaj-do "mx.leader.w_s")}]
                         ["v" {:label "Split right" :fn (kaj-do "mx.leader.w_v")}]
                         ["d" {:label "Close pane" :fn (kaj-do "mx.leader.w_d")}]
                         ["m" {:label "Zoom" :fn (kaj-do "mx.leader.w_m")}]
                         ["w" {:label "Next pane" :fn (kaj-do "mx.leader.w_w")}]
                         ["r" {:label "Redraw and relayout panes" :fn (kaj-do "redraw")}]]}]
          ["b"   {:title "Buffer"
                  :keys [["b" {:label "Choose tab" :fn (kaj-do "mx.leader.b_b")}]
                         ["n" {:label "Next tab" :fn #(step-tab! 1 "mx.leader.b_n")}]
                         ["p" {:label "Prev tab" :fn #(step-tab! -1 "mx.leader.b_p")}]
                         ["d" {:label "Close tab" :fn (kaj-do "mx.leader.b_d")}]]}]
          ["s"   {:title "Search"
                  :keys [["b" {:label "Search buffer" :fn (kaj-do "mx.leader.s_b")}]
                         ["l" {:label "Copy by hint" :fn copy-by-hint!}]]}]
          ["o"   {:title "Open"
                  :keys [["g" {:label "jjui layer" :fn (kaj-do "mx.leader.o_g")}]]}]
          ["p"   {:title "Project"
                  :keys [["p" {:label "Switch project" :fn (kaj-do "mx.leader.p_p")}]]}]
          ["TAB" {:title "Workspace"
                  :keys [["." {:label "Switch workspace" :fn (kaj-do "mx.leader.tab_period")}]
                         ["`" {:label "Last workspace" :fn (kaj-do "mx.leader.tab_grave")}]
                         ["r" {:label "Rename workspace" :fn (kaj-do "mx.leader.tab_r")}]]}]
          ["t"   {:title "Tab"
                  :keys [["n" {:label "New tab" :fn (kaj-do "mx.leader.t_n")}]
                         ["l" {:label "Next tab" :fn #(step-tab! 1 "mx.leader.t_l")}]
                         ["h" {:label "Prev tab" :fn #(step-tab! -1 "mx.leader.t_h")}]
                         ["d" {:label "Close tab" :fn (kaj-do "mx.leader.t_d")}]
                         ["r" {:label "Rename tab" :fn (kaj-do "mx.leader.t_r")}]
                         ["H" {:label "Move tab left" :repeat "Move tab" :fn (kaj-do "mx.leader.t_shift_h")}]
                         ["L" {:label "Move tab right" :repeat "Move tab" :fn (kaj-do "mx.leader.t_shift_l")}]
                         ["1" {:label "Tab 1" :fn #(show-tab! 1)}]
                         ["2" {:label "Tab 2" :fn #(show-tab! 2)}]
                         ["3" {:label "Tab 3" :fn #(show-tab! 3)}]
                         ["4" {:label "Tab 4" :fn #(show-tab! 4)}]
                         ["5" {:label "Tab 5" :fn #(show-tab! 5)}]
                         ["6" {:label "Tab 6" :fn #(show-tab! 6)}]
                         ["7" {:label "Tab 7" :fn #(show-tab! 7)}]
                         ["8" {:label "Tab 8" :fn #(show-tab! 8)}]
                         ["9" {:label "Last tab" :fn #(show-tab! 9)}]]}]]})

(declare open-chrome-palette!)

(def ^:private youtube-ws 5)
;; Flatpak Chrome 159 prefixes app windows with com.google.Chrome.flextop. (T585); match both.
(def ^:private youtube-classes ["chrome-www.youtube.com__-Default"
                                "com.google.Chrome.flextop.chrome-www.youtube.com__-Default"])

(defn- yt-play! [& args]
  (apply defaults/spawn!
         (or (not-empty (System/getenv "YT_PLAY_BIN"))
             (str (System/getenv "HOME") "/.local/bin/yt-play"))
         args))

(defn- youtube-workspace! []
  (vm/switch-workspace! youtube-ws)
  (yt-play! "workspace"))

(def ^:private gemini-ws 6)

(defn- gemini-workspace! []
  (vm/switch-workspace! gemini-ws)
  (defaults/spawn! (or (not-empty (System/getenv "GEMINI_APP_BIN"))
                       (str (System/getenv "HOME") "/.local/bin/gemini-app"))
                   "workspace"))

(def ^:private chrome-leader
  {:title "Chrome"
   :keys [["SPC" {:label "Chrome's actions" :fn #(open-chrome-palette!)}]
          ["b"   {:label "Toggle Chrome toolbar" :fn #(when-let [f (resolve 'segel.main/toggle-chrome-shell!)] (f))}]
          ["t"   {:title "Tab"
                  :keys [["n" {:label "New tab" :fn #(core/send-key! 3 21)}]
                         ["l" {:label "Next tab" :fn #(core/send-key! 2 109)}]
                         ["h" {:label "Prev tab" :fn #(core/send-key! 2 104)}]
                         ["d" {:label "Close tab" :fn #(core/send-key! 2 17)}]]}]]})

(defn- sh! [cmd] (defaults/spawn! "sh" "-c" cmd))

(def ^:private proofroom-ws 3)

(defn- proofroom-lens!
  "Cmd+I: open floating native sgtg2 Proofroom Glass Lens over current workspace."
  []
  (sh! "~/.local/bin/proofroom --lens"))

(defn- proofroom-open!
  "Cmd+E: switch to dedicated Proofroom Studio workspace (WS 3) and ensure it is running."
  []
  (vm/switch-workspace! proofroom-ws)
  (if-let [w (some #(when (= "proofroom" (:class %)) %) (vm/windows))]
    (vm/focus! (:id w))
    (sh! "~/.local/bin/proofroom")))

(defn- open-kaj! [] (sh! "KAJ_FOCUS=1 ~/.local/bin/mux-terminal"))
(defn- restart-segel! [] (sh! "segel restart"))
(defn- restart-kaj! []
  (sh! "KAJ_FOCUS=1 ~/.local/bin/mux-terminal --restart --notify"))

(swap! vm/keyreg
       (fn [r]
         (-> r
             (keys/register-bind "SUPER+RETURN" {:label "Kaj tab 1" :on-press #(kaj-tab! 1)})
             (keys/register-bind "SUPER+U" {:label "Workspace 2 (Chrome)" :on-press #(vm/switch-workspace! 2)})
             (keys/register-bind "SUPER+SHIFT+U" {:label "Workspace 3" :on-press #(vm/switch-workspace! 3)})
             (keys/register-bind "SUPER+O" {:label "Workspace 5 (YouTube)" :on-press youtube-workspace!})
             (keys/register-bind "SUPER+A" {:label "Workspace 6 (Gemini)" :on-press gemini-workspace!})
             (keys/register-bind "SUPER+E" {:label "Workspace 3 (Proofroom Studio)" :on-press proofroom-open!})
             (keys/register-bind "SUPER+G" {:label "jj tab (repos)" :on-press jj-tab!})
             (keys/register-bind "SUPER+B" {:label "Open Kaj" :on-press open-kaj!})
             (keys/register-bind "SUPER+I" {:label "Proofroom Glass Lens" :on-press proofroom-lens!})
             (keys/register-bind "SUPER+Y" {:label "Copy visible text by hint" :on-press copy-by-hint!})
             (keys/register-bind "SUPER+COMMA" {:label "Edit segel config" :on-press #(sh! "~/.local/bin/mux-terminal tab.new -- tern ~/.config/segel/init.clj")})
             (keys/register-bind "SUPER+SLASH" {:label "Key guide" :on-press #(sh! "~/.local/bin/keyguide")})
             (keys/register-bind "SUPER+SHIFT+M"
                                 {:label "Agent dictation (hold)"
                                  :on-press (fn []
                                              (let [tid (str (quot (System/currentTimeMillis) 1000) "-" (swap! take-counter inc))]
                                                (sh! (str "~/.local/bin/varv say start " tid))
                                                tid))
                                  :on-release (fn [tid]
                                                (when tid
                                                  (sh! (str "~/.local/bin/varv say stop " tid))))})
             (keys/register-bind "SUPER+M"
                                 {:label "Dictation (hold)"
                                  :on-press #(do (defaults/spawn! "eko" "dictation" "start") :eko)
                                  :on-release (fn [_] (defaults/spawn! "eko" "dictation" "stop"))})
             (keys/register-bind "SUPER+ALT+M"
                                 {:label "Annotate by voice (spejare)"
                                  :on-press (fn []
                                              (defaults/spawn! "eko" "dictation" "start")
                                              (defaults/spawn! (str (System/getenv "HOME") "/.local/bin/spejare")
                                                               "voice" "--mode" "annotate" "--snapshot")
                                              :spejare)
                                  :on-release (fn [_]
                                                (defaults/spawn! (str (System/getenv "HOME") "/.local/bin/spejare")
                                                                 "voice" "--mode" "annotate"))})
             (keys/register-bind "SUPER+CTRL+M"
                                 {:label "Voice OS (hold)"
                                  :on-press (fn []
                                              (let [tid (str (quot (System/currentTimeMillis) 1000) "-" (swap! take-counter inc))]
                                                (sh! (str "~/.local/bin/voice-os start " tid))
                                                tid))
                                  :on-release (fn [tid]
                                                (when tid
                                                  (sh! (str "~/.local/bin/voice-os stop " tid))))})
             (keys/register-bind "XF86AudioMicMute" {:label "System info" :on-press #(sh! "~/.local/bin/system-info")})
             (keys/register-bind "F20" {:label "System info (F20)" :on-press #(sh! "~/.local/bin/system-info")})
             (keys/register-bind "XF86LaunchA" {:label "Connect AirPods" :on-press #(sh! "~/.local/bin/connect-airpods")})
             (keys/register-leader-tree :local-kaj kaj-leader)
             (keys/register-leader-tree :local-chrome chrome-leader)
             (keys/register-app-route {:class "google-chrome" :chord "ALT+E" :remap "CTRL+SHIFT+E"})
             (keys/register-app-route {:class "google-chrome" :chord "CTRL+T" :remap "CTRL+SHIFT+Y"})
             (keys/register-app-route {:class "google-chrome" :chord "CTRL+L" :remap "CTRL+SHIFT+H"})
             (keys/register-app-route {:class kaj-pane-class :chord "ALT+SPACE" :leader :local-kaj})
             (keys/register-app-route {:class kaj-pane-class :chord "ALT+W" :label "Close Kaj window" :fn close-kaj-window!})
             (keys/register-app-route {:class kaj-pane-class :chord "ALT+COMMA" :label "Prev Kaj tab" :fn #(step-tab! -1 "mx.tab.prev")})
             (keys/register-app-route {:class kaj-pane-class :chord "ALT+PERIOD" :label "Next Kaj tab" :fn #(step-tab! 1 "mx.tab.next")})
             (as-> r (reduce (fn [r n] (keys/register-app-route r {:class kaj-pane-class :chord (str "CTRL+" n) :label (str "Kaj tab " n)
                                                                   :fn #(show-tab! n)}))
                             r (range 1 10)))
             (as-> r (reduce (fn [r c]
                               (-> r
                                   (keys/register-app-route {:class c :chord "CTRL+H" :label "YouTube: history" :fn #(yt-play! "goto" "history")})
                                   (keys/register-app-route {:class c :chord "CTRL+R" :label "YouTube: recommendations" :fn #(yt-play! "goto" "home")})
                                   (keys/register-app-route {:class c :chord "CTRL+W" :label "YouTube: watch later" :fn #(yt-play! "goto" "watch-later")})
                                   (keys/register-app-route {:class c :chord "CTRL+L" :remap "CTRL+SHIFT+H"})))
                             r youtube-classes))
             (keys/register-app-route {:class "google-chrome" :chord "ALT+SPACE" :leader :local-chrome}))))

(vm/set-rule! {:name "glass-all" :glass true})
(vm/set-rule! {:name "kaj-await" :class "^dev\\.engstrand\\.KajPane$" :tag "^kaj-pane-" :await-place true})
(vm/set-rule! {:name "chrome-opaque" :class "^google-chrome" :glass false :chromeless true :chrome-rail-width 40})
(vm/set-rule! {:name "youtube-browser" :class "^(com\\.google\\.Chrome\\.flextop\\.)?chrome-www\\.youtube\\.com__-Default$" :workspace youtube-ws :glass false :fullscreen true})
(vm/set-rule! {:name "gemini-browser" :class "^(com\\.google\\.Chrome\\.flextop\\.)?chrome-gemini\\.google\\.com__app-Default$" :workspace gemini-ws :glass false :fullscreen true})
(vm/set-rule! {:name "intellij-workspace" :class "^jetbrains-idea$" :workspace 4})
(vm/set-rule! {:name "proofroom-studio" :class "^proofroom$" :workspace proofroom-ws :glass false})
(vm/set-rule! {:name "proofroom-lens" :class "^proofroom-lens$"
               :float true :w 760 :h 150 :center true
               :border-w (or (token :border :card) 1) :border-color (or (token :color :outline) "#45475a")
               :glass (or (token :glass :lens :popup) {:bezel 28 :tint-alpha 0.2})})
(vm/set-rule! {:name "varv-popup" :class "^dev\\.engstrand\\.VarvPopup$"
               :float true :w 760 :h 300 :center true
               :border-w (or (token :border :card) 1) :border-color (or (token :color :outline) "#45475a")
               :glass (or (token :glass :lens :popup) {:bezel 28 :tint-alpha 0.2})})

(def ^:private home (or (System/getenv "HOME") (System/getProperty "user.home")))

(defn- executable [name]
  (or (some (fn [dir]
              (let [candidate (str dir "/" name)]
                (when (fs/executable? candidate) candidate)))
            [(str home "/.local/bin")
             (str home "/.guix-home/profile/bin")])
      (some-> (fs/which name) str)
      name))

(defn app-entries []
  (let [chrome (executable "chrome-unified")]
    [{:label "Open Kaj"
      :keys "Cmd+B"
      :shortcut "kaj"
      :source "app"
      :on-select open-kaj!}
     {:label "Kaj Restart"
      :keys "kaj restart"
      :shortcut "kaj-restart"
      :source "app"
      :on-select restart-kaj!}
     {:label "Segel Restart"
      :keys "segel restart"
      :shortcut "segel-restart"
      :source "app"
      :on-select restart-segel!}
     {:label "Open Chrome"
      :keys "chrome"
      :shortcut "chrome"
      :source "app"
      :on-select #(defaults/spawn! chrome)}
     {:label "Open Chrome Incognito"
      :keys "incognito"
      :shortcut "chrome-incognito"
      :source "app"
      :on-select #(defaults/spawn! chrome "--incognito")}
     {:label "Wi-Fi: join a network"
      :keys "wifi"
      :shortcut "wifi"
      :source "app"
      :on-select #(defaults/spawn! (executable "wifi"))}
     {:label "Bluetooth: connect a device"
      :keys "bluetooth"
      :shortcut "bluetooth"
      :source "app"
      :on-select #(defaults/spawn! (executable "bluetooth"))}
     {:label "Annotate by voice (spejare)"
      :keys "Cmd+Alt+M"
      :shortcut "oa"
      :source "app"
      :on-select #(defaults/spawn! (executable "spejare") "voice" "--mode" "annotate" "--toggle")}
     {:label "Open oilfm"
      :keys "oilfm"
      :shortcut "oilfm"
      :source "app"
      :on-select #(defaults/spawn! (executable "oilfm") home)}
     {:label "Open Proofroom Studio"
      :keys "Cmd+E"
      :shortcut "proofroom"
      :source "app"
      :on-select proofroom-open!}]))

;; Wait for old Flatpak Chrome to exit or it absorbs --restore-last-session,
;; then relaunch the unified Chrome session (and ensure YouTube/Gemini app windows return).
(when-let [relaunch! (resolve 'segel.main/relaunch-on-restart!)]
  (relaunch! {"google-chrome"
              ["sh" "-c" (str "for i in $(seq 40); do flatpak ps --columns=application | grep -qx com.google.Chrome || break; sleep 0.5; done; "
                              "\"$0\" --restore-last-session; "
                              "\"$1\" start; \"$2\" start")
               (executable "chrome-unified")
               (or (not-empty (System/getenv "YT_PLAY_BIN")) (str home "/.local/bin/yt-play"))
               (or (not-empty (System/getenv "GEMINI_APP_BIN")) (str home "/.local/bin/gemini-app"))]}))

(def ^:private chrome-class "google-chrome")

(defn- config-home []
  (or (not-empty (System/getenv "XDG_CONFIG_HOME")) (str home "/.config")))

(defn chrome-rows []
  (try (:chrome (clojure.edn/read-string (slurp (str (config-home) "/keybindings/palette.edn"))))
       (catch Exception _ [])))

(defn- chrome-window []
  (let [{:keys [windows focus-history]} @vm/wm
        chrome? #(= chrome-class (:class (get windows %)))]
    (or (when (chrome? (vm/focused)) (vm/focused))
        (last (filter chrome? (mapcat val focus-history)))
        (some #(when (chrome? (:id %)) (:id %)) (vals windows)))))

(def ^:private key-names
  {"=" "EQUAL" "-" "MINUS" "ESC" "ESCAPE" "DEL" "DELETE"})

(defn chord-key [chord]
  (keys/parse-chord (str/join "+" (map #(let [k (str/upper-case %)] (get key-names k k))
                                       (str/split chord #"\+(?=.)")))))

(def ^:private char-keys
  (merge (into {} (for [[code ch] keys/keycode->char] [ch {:mods 0 :keycode code}]))
         (into {} (for [[code ch] keys/keycode->char :when (re-matches #"[a-z]" ch)]
                    [(str/upper-case ch) {:mods 1 :keycode code}]))
         (into {} (for [[code ch] keys/keycode->char :let [up (get keys/shifted-char ch)] :when up]
                    [up {:mods 1 :keycode code}]))))

(defn key-steps [{:keys [chord type]}]
  (vec (mapcat (fn [step]
                 (cond (string? step) [(chord-key step)]
                       (:text step) (map #(or (char-keys (str %)) (throw (ex-info (str "no key for " %) {}))) (:text step))
                       (:wait step) [step]))
               (cond type [{:text type}] (string? chord) [chord] :else chord))))

(defn send-steps! [steps]
  (let [[now later] (split-with #(not (:wait %)) steps)]
    (doseq [{:keys [mods keycode]} now] (core/send-key! mods keycode))
    (when-let [{:keys [wait]} (first later)]
      (defaults/spawn! "sh" "-c" (format "sleep %.3f; exec \"$0\" ctl \"$1\"" (/ wait 1000.0))
                       (or (some-> (fs/which "segel") str) "segel")
                       (pr-str (list 'user.config/send-steps! (vec (rest later))))))))

(defn- ext-reload! [& args]
  (apply defaults/spawn! (or (some-> (fs/which "ext-reload") str) (executable "ext-reload"))
         (concat args ["--notify"])))

(defn run-chrome-row! [e]
  (cond (:url e) (ext-reload! "open" (:url e))
        (:api e) (ext-reload! "do" (:api e))
        (:bin e) (apply defaults/spawn! (executable (first (:bin e))) (rest (:bin e)))
        :else (if-let [id (chrome-window)]
                (do (when (not= id (vm/focused)) (vm/focus! id))
                    (send-steps! (key-steps e)))
                (vm/notify! "Chrome" "Chrome is not open." :app "Chrome" :timeout-ms 2500 :transient? true))))

(defn chrome-entries [all? global?]
  (for [e (chrome-rows)
        :when (or all? (not (:type e)))]
    {:label (str (when global? "Chrome: ") (:label e))
     :keys (or (:keys e) (some-> (:url e) (str/replace #"^chrome://" "")))
     :source "chrome"
     :on-select #(run-chrome-row! e)}))

(defn- chrome-focused? []
  (= chrome-class (:class (get-in @vm/wm [:windows (vm/focused)]))))

(defn open-chrome-palette! []
  (vm/open-palette! (vec (chrome-entries true false)) "Chrome"))

(def ^:private unlisted-classes #{kaj-pane-class chrome-class})

(defn palette-windows []
  (for [w (sort-by (comp not :urgent) (remove #(unlisted-classes (:class %)) (vm/windows)))]
    {:label (str (when (:urgent w) "● ") (:class w) " — " (:title w))
     :keys (str "ws " (:ws w) (when (:urgent w) " · wants attention"))
     :source "win"
     :on-select #(vm/focus! (:id w))}))

(defonce ^:private base-palette-entries (deref (var vm/default-palette-entries)))

(defn palette-entries []
  (let [apps (set (map :label (app-entries)))
        others (remove #(or (= "win" (:source %)) (and (= "segel" (:source %)) (apps (:label %))))
                       (base-palette-entries))
        chrome (chrome-entries (chrome-focused?) true)]
    (if (chrome-focused?)
      (concat chrome (palette-windows) (app-entries) others)
      (concat (palette-windows) (app-entries) chrome others))))

(alter-var-root (var vm/default-palette-entries) (constantly palette-entries))

(defn open-apps! []
  (vm/open-palette! (vec (app-entries)) "Apps"))

(swap! vm/keyreg keys/register-bind "SUPER+SHIFT+P"
       {:label "Show segel performance toast"
        :on-press (fn []
                    (let [p (vm/perf)]
                      (vm/notify! "segel perf"
                                  (format "p50=%dus p99=%dus direct=%d blur=%d/%d"
                                          (:p50-us p) (:p99-us p)
                                          (:direct-scanout p)
                                          (:blur-run p) (:blur-skipped p))
                                  :app "segel" :transient? true)))})

(when (resolve 'segel.main/toggle-hud!)
  (let [bin (str (System/getenv "HOME") "/.local/bin/system-hud")
        hud {:title "System" :chord "SUPER+D" :feed [bin "feed"]
             :on-key (fn [k]
                       (case k
                         "c" (defaults/spawn! bin "cap" "toggle")
                         "t" (do ((resolve 'segel.main/close-hud!))
                                 (sh! "KAJ_FOCUS=1 ~/.local/bin/mux-terminal tab.new -- ~/.local/bin/obs top"))
                         nil))}]
    (swap! vm/keyreg keys/register-bind "SUPER+D"
           {:label "System HUD" :on-press #((resolve 'segel.main/toggle-hud!) hud)})))

(when (resolve 'segel.main/set-dropdown!)
  ((resolve 'segel.main/set-dropdown!)
   {:class "^dev\\.engstrand\\.Kaj\\.drop$"
    :launch #(sh! (str "export KAJ_PROFILE=drop; "
                       "if kaj ctl status >/dev/null 2>&1; then kaj ctl tab.new >/dev/null; "
                       "else exec kaj server; fi"))})
  (swap! vm/keyreg keys/register-bind "SUPER+P"
         {:label "Drop-down terminal" :on-press (resolve 'segel.main/toggle-dropdown!)}))

(defn- screenshot!
  "Save a PNG screenshot (whole screen or REGION) under ~/Pictures and copy it
  to the Wayland clipboard."
  [& [region]]
  (let [dir (str home "/Pictures")
        path (str dir "/screenshot-"
                  (.format (java.time.format.DateTimeFormatter/ofPattern "yyyyMMdd-HHmmss")
                           (java.time.LocalDateTime/now))
                  ".png")]
    (fs/create-dirs dir)
    (when (if region
            (core/capture! path {:region region})
            (core/capture! path))
      (defaults/spawn! "sh" "-c" "exec \"$1\" --type image/png < \"$2\""
                       "sh" (executable "wl-copy") path))))

(defn- qr-capture!
  "Capture REGION to a private runtime PNG, decode any QR code via qr-capture
  into `wl-copy --sensitive`, and delete the temporary image immediately."
  [region]
  (let [dir (or (not-empty (System/getenv "XDG_RUNTIME_DIR")) "/tmp")
        path (str dir "/qr-capture-" (System/nanoTime) ".png")]
    (when (core/capture! path {:region region})
      (try (fs/set-posix-file-permissions path "rw-------") (catch Throwable _ nil))
      (defaults/spawn! (str home "/.local/bin/qr-capture") "--unlink" path))))

(swap! vm/keyreg
       (fn [r]
         (-> r
             (keys/register-bind "PRINT"
                                 {:label "Screenshot"
                                  :on-press #(screenshot!)})
             (keys/register-bind "SHIFT+PRINT"
                                 {:label "Region screenshot"
                                  :on-press #(when-let [pick (resolve 'segel.main/open-region-picker!)]
                                               (@pick {:on-pick (fn [region]
                                                                  (when region
                                                                    (screenshot! region)))}))})
             (keys/register-bind "CTRL+SHIFT+PRINT"
                                 {:label "Scan QR code (sensitive)"
                                  :on-press #(when-let [pick (resolve 'segel.main/open-region-picker!)]
                                               (@pick {:on-pick (fn [region]
                                                                  (when region
                                                                    (qr-capture! region)))}))})
             (keys/register-bind "SUPER+SHIFT+I"
                                 {:label "Open Proofroom Deck"
                                  :on-press proofroom-open!}))))

(defonce ^:private session-started
  (when (and (= "session" (System/getenv "SEGEL_MODE"))
             (nil? (System/getenv "SEGEL_NO_AUTOSTART")))
    (when (System/getenv "SEGEL_LOCK_ON_START")
      (defaults/spawn! "swaylock" "--color" "000000"))
    (defaults/spawn! "dbus-update-activation-environment"
                     "WAYLAND_DISPLAY" "SEGEL_SOCKET" "XDG_CURRENT_DESKTOP" "XDG_SESSION_TYPE")
    (defaults/spawn! "/run/current-system/profile/libexec/polkit-gnome-authentication-agent-1")
    (defaults/spawn! "sh" "-c" "~/.local/bin/mux-terminal")
    ;; Unified Chrome session: main browser first, then YouTube (Cmd+O) and Gemini (Cmd+A)
    ;; app windows inside the same browser/GPU process (serialized by chrome-unified's start lock).
    ;; On segel restart, relaunch-on-restart! waits for the old Flatpak Chrome to exit first
    ;; and restores the session with --restore-last-session, so skip fresh-login autostart here.
    (when (nil? (System/getenv "SEGEL_RESTARTED"))
      (defaults/spawn! (executable "chrome-unified")) ; Cmd+U Chrome
      (yt-play! "start")
      (defaults/spawn! (or (not-empty (System/getenv "GEMINI_APP_BIN"))
                           (str (System/getenv "HOME") "/.local/bin/gemini-app"))
                       "start"))
    true))
