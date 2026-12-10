;; ~/.config/segel/init.clj — hot-reloaded on save inside segel's error boundary.
;; segel.default's keymap is loaded before this file runs; my own keys, leader
;; trees, app routes and window rules are below.
(ns user.config
  (:require [babashka.fs :as fs]
            [segel.core :as core]
            [segel.default :as defaults]
            [segel.keys :as keys]
            [segel.main :as vm]))

;; Visual tuning for Apple M1 Air (2560x1600 @ 1.6x). :blur puts segel's own
;; cards (launcher, OSD, notifications) on glass; :glass false turns all glass
;; off at once, whatever the rules below say (save and it applies).
(core/set-visuals! {:blur true
                    :radius 11.0
                    :glass true
                    :glass-layers true})

;; Touchpad: tap to click with libinput's :lrm map, so a two-finger tap is a
;; right click (one finger left, three middle; :lmr swaps right and middle).
;; Keys left out take these defaults; :drag-lock is :off, :timeout or :sticky.
;; Resolved, so a segel without set-touchpad! skips it.
(some-> (resolve 'segel.core/set-touchpad!)
        deref
        (apply [{:tap true
                 :tap-button-map :lrm
                 :tap-drag true
                 :drag-lock :off
                 :dwt true}]))

;; The wallpaper, linked into ~/.config/segel by desktop/stow-home.
(let [wallpaper (str (System/getenv "HOME") "/.config/segel/wallpaper.jpg")]
  (when (fs/exists? wallpaper)
    (core/load-wallpaper! wallpaper)))

;; ---------------------------------------------------------------------------
;; My keymap on top of segel's defaults. A chord bound here replaces the
;; default for it, and an app route here wins over the catch-all Alt+Space.

(defn- rex-do [action] #(defaults/spawn! "rex" "-C" "brygga" "do" action))

(defonce ^:private take-counter (atom 0))

(def ^:private rex-leader
  {:title "Rex"
   :keys [["SPC" {:label "Command Palette (M-x)" :fn (rex-do "mx.leader.palette")}]
          [","   {:label "Switch buffer/tab" :fn (rex-do "mx.leader.comma")}]
          ["."   {:label "Switch workspace" :fn (rex-do "mx.leader.period")}]
          ["d"   {:label "Close pane" :fn (rex-do "mx.leader.d")}]
          ["a"   {:label "Agents" :fn (rex-do "mx.leader.a")}]
          ["e"   {:label "Edit scrollback" :fn (rex-do "mx.leader.e")}]
          ["u"   {:label "Next blocked agent" :fn (rex-do "mx.leader.u")}]
          ["U"   {:label "Next agent wanting attention" :fn (rex-do "mx.leader.shift_u")}]
          ["i"   {:label "varv inbox" :fn (rex-do "mx.leader.i")}]
          ["?"   {:label "Describe command" :fn (rex-do "mx.leader.question")}]
          ["w"   {:title "Window"
                  :keys [["h" {:label "Focus left" :fn #(vm/focus-dir! :left)}]
                         ["j" {:label "Focus down" :fn #(vm/focus-dir! :down)}]
                         ["k" {:label "Focus up" :fn #(vm/focus-dir! :up)}]
                         ["l" {:label "Focus right" :fn #(vm/focus-dir! :right)}]
                         ["s" {:label "Split below" :fn (rex-do "mx.leader.w_s")}]
                         ["v" {:label "Split right" :fn (rex-do "mx.leader.w_v")}]
                         ["d" {:label "Close pane" :fn (rex-do "mx.leader.w_d")}]
                         ["m" {:label "Zoom" :fn (rex-do "mx.leader.w_m")}]
                         ["w" {:label "Next pane" :fn (rex-do "mx.leader.w_w")}]]}]
          ["b"   {:title "Buffer"
                  :keys [["b" {:label "Choose tab" :fn (rex-do "mx.leader.b_b")}]
                         ["n" {:label "Next tab" :fn (rex-do "mx.leader.b_n")}]
                         ["p" {:label "Prev tab" :fn (rex-do "mx.leader.b_p")}]
                         ["d" {:label "Close tab" :fn (rex-do "mx.leader.b_d")}]]}]
          ["s"   {:title "Search"
                  :keys [["b" {:label "Search buffer" :fn (rex-do "mx.leader.s_b")}]
                         ["l" {:label "Copy by hint" :fn (rex-do "mx.leader.s_l")}]]}]
          ["o"   {:title "Open"
                  :keys [["g" {:label "jjui layer" :fn (rex-do "mx.leader.o_g")}]
                         ["c" {:label "Chrome pane" :fn (rex-do "mx.leader.o_c")}]]}]
          ["p"   {:title "Project"
                  :keys [["p" {:label "Switch project" :fn (rex-do "mx.leader.p_p")}]]}]
          ["TAB" {:title "Workspace"
                  :keys [["." {:label "Switch workspace" :fn (rex-do "mx.leader.tab_period")}]
                         ["`" {:label "Last workspace" :fn (rex-do "mx.leader.tab_grave")}]
                         ["r" {:label "Rename workspace" :fn (rex-do "mx.leader.tab_r")}]]}]
          ["t"   {:title "Tab"
                  :keys [["n" {:label "New tab" :fn (rex-do "mx.leader.t_n")}]
                         ["l" {:label "Next tab" :fn (rex-do "mx.leader.t_l")}]
                         ["h" {:label "Prev tab" :fn (rex-do "mx.leader.t_h")}]
                         ["d" {:label "Close tab" :fn (rex-do "mx.leader.t_d")}]
                         ["r" {:label "Rename tab" :fn (rex-do "mx.leader.t_r")}]
                         ["H" {:label "Move tab left" :fn (rex-do "mx.leader.t_shift_h")}]
                         ["L" {:label "Move tab right" :fn (rex-do "mx.leader.t_shift_l")}]
                         ["1" {:label "Tab 1" :fn (rex-do "mx.leader.t_1")}]
                         ["2" {:label "Tab 2" :fn (rex-do "mx.leader.t_2")}]
                         ["3" {:label "Tab 3" :fn (rex-do "mx.leader.t_3")}]
                         ["4" {:label "Tab 4" :fn (rex-do "mx.leader.t_4")}]
                         ["5" {:label "Tab 5" :fn (rex-do "mx.leader.t_5")}]
                         ["6" {:label "Tab 6" :fn (rex-do "mx.leader.t_6")}]
                         ["7" {:label "Tab 7" :fn (rex-do "mx.leader.t_7")}]
                         ["8" {:label "Tab 8" :fn (rex-do "mx.leader.t_8")}]
                         ["9" {:label "Last tab" :fn (rex-do "mx.leader.t_9")}]]}]]})

(def ^:private chrome-leader
  {:title "Chrome"
   :keys [["SPC" {:label "Command Palette" :fn vm/open-palette!}]
          ["t"   {:title "Tab"
                  :keys [["n" {:label "New tab" :fn #(core/send-key! 3 21)}]
                         ["l" {:label "Next tab" :fn #(core/send-key! 2 109)}]
                         ["h" {:label "Prev tab" :fn #(core/send-key! 2 104)}]
                         ["d" {:label "Close tab" :fn #(core/send-key! 2 17)}]]}]]})

(defn- sh! [cmd] (defaults/spawn! "sh" "-c" cmd))

(swap! vm/keyreg
       (fn [r]
         (-> r
             (keys/register-bind "SUPER+RETURN" {:label "Rex tab 1" :on-press #(sh! "~/.local/bin/mux-tab 1")})
             (keys/register-bind "SUPER+U" {:label "Workspace 2 (Chrome)" :on-press #(vm/switch-workspace! 2)})
             (keys/register-bind "SUPER+SHIFT+U" {:label "Workspace 3" :on-press #(vm/switch-workspace! 3)})
             (keys/register-bind "SUPER+E" {:label "Rex tab 2" :on-press #(sh! "~/.local/bin/mux-tab 2")})
             (keys/register-bind "SUPER+G" {:label "jj tab (repos)" :on-press #(sh! "~/.local/bin/repos tab")})
             (keys/register-bind "SUPER+B" {:label "Mux terminal" :on-press #(sh! "BRYGGA_FOCUS=1 ~/.local/bin/mux-terminal")})
             (keys/register-bind "SUPER+I" {:label "varv popup" :on-press #(sh! "~/.local/bin/varv-popup")})
             (keys/register-bind "SUPER+Y" {:label "Copy visible text by hint" :on-press (rex-do "mx.hints.open")})
             (keys/register-bind "SUPER+COMMA" {:label "Edit segel config" :on-press #(sh! "ghostty -e tern ~/.config/segel/init.clj")})
             (keys/register-bind "SUPER+SLASH" {:label "Key guide" :on-press #(sh! "~/.local/bin/keyguide")})
             ;; Hold to talk: the release fires once, on key or modifier up.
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
                                 {:label "Hex dictation (hold)"
                                  :on-press #(do (defaults/spawn! "hex" "dictation" "start") :hex)
                                  :on-release (fn [_] (defaults/spawn! "hex" "dictation" "stop"))})
             (keys/register-bind "XF86AudioMicMute" {:label "System info" :on-press #(sh! "~/.local/bin/system-info")})
             (keys/register-bind "F20" {:label "System info (F20)" :on-press #(sh! "~/.local/bin/system-info")})
             (keys/register-bind "XF86LaunchA" {:label "Connect AirPods" :on-press #(sh! "~/.local/bin/connect-airpods")})
             (keys/register-leader-tree :local-rex rex-leader)
             (keys/register-leader-tree :local-chrome chrome-leader)
             ;; Chrome: Vimium remaps and Alt+Space routing.
             (keys/register-app-route {:class "google-chrome" :chord "ALT+E" :remap "CTRL+SHIFT+E"})
             (keys/register-app-route {:class "google-chrome" :chord "CTRL+T" :remap "CTRL+SHIFT+Y"})
             (keys/register-app-route {:class "google-chrome" :chord "CTRL+L" :remap "CTRL+SHIFT+H"})
             (keys/register-app-route {:class "dev.engstrand.Rex" :chord "ALT+SPACE" :pass true})
             (keys/register-app-route {:class "com.mitchellh.ghostty" :chord "ALT+SPACE" :pass true})
             (keys/register-app-route {:class "dev.engstrand.RexPane" :chord "ALT+SPACE" :leader :local-rex})
             (keys/register-app-route {:class "google-chrome" :chord "ALT+SPACE" :leader :local-chrome}))))

;; Window rules; a later rule wins. Liquid Glass under every window, Chrome
;; left opaque (it paints its own background), and the varv popup with a
;; deeper lens and a lighter tint, as it floats over other windows.
(vm/set-rule! {:name "glass-all" :glass true})
(vm/set-rule! {:name "chrome-opaque" :class "^google-chrome" :glass false})
(vm/set-rule! {:name "intellij-workspace" :class "^jetbrains-idea$" :workspace 4})
(vm/set-rule! {:name "varv-popup" :class "^dev\\.engstrand\\.VarvPopup$"
               :float true :w 760 :h 300 :center true
               :border-w 1 :border-color "#4c4f69"
               :glass {:bezel 28 :tint-alpha 0.2}})

;; App launcher entries (desktop/bin/custom-launcher opens them).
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
    [{:label "Open Ghostty"
      :keys "ghostty"
      :shortcut "ghostty"
      :source "app"
      :on-select #(defaults/spawn! (executable "ghostty"))}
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
     {:label "Open oilfm"
      :keys "oilfm"
      :shortcut "oilfm"
      :source "app"
      :on-select #(defaults/spawn! (executable "oilfm") home)}]))

(defonce ^:private base-palette-entries (deref (var vm/default-palette-entries)))

(defn palette-entries []
  (let [base (base-palette-entries)
        wins (filter #(= "win" (:source %)) base)
        other (remove #(= "win" (:source %)) base)]
    (concat wins (app-entries) other)))

(alter-var-root (var vm/default-palette-entries) (constantly palette-entries))

(defn open-apps! []
  (vm/open-palette! (vec (app-entries)) "Apps"))

;; Quick performance toast (Super+Shift+P).
(swap! vm/keyreg keys/register-bind "SUPER+SHIFT+P"
       {:label "Show segel performance toast"
        :on-press (fn []
                    (let [p (vm/perf)]
                      (vm/notify! "segel perf"
                                  (format "p50=%dus p99=%dus direct=%d blur=%d/%d"
                                          (:p50-us p) (:p99-us p)
                                          (:direct-scanout p)
                                          (:blur-run p) (:blur-skipped p)))))})

;; Cmd+Shift+I (T353): the Router popup with a screenshot. Drag a region or
;; click a window; Escape takes nothing. Cmd+/ a W and a S take the focused
;; window or the whole screen instead.
(swap! vm/keyreg keys/register-bind "SUPER+SHIFT+I"
       {:label "Screenshot to varv's Router"
        :on-press #(defaults/spawn! "sh" "-c" "~/.local/bin/varv-popup --shot pick")})

;; Session autostart (runs once per bare-metal segel session, never on hot reload
;; or inside --nested / --headless test runs).
(defonce ^:private session-started
  (when (and (= "session" (System/getenv "SEGEL_MODE"))
             (nil? (System/getenv "SEGEL_NO_AUTOSTART")))
    (defaults/spawn! "dbus-update-activation-environment"
                     "WAYLAND_DISPLAY" "SEGEL_SOCKET" "XDG_CURRENT_DESKTOP" "XDG_SESSION_TYPE")
    (defaults/spawn! "/run/current-system/profile/libexec/polkit-gnome-authentication-agent-1")
    (defaults/spawn! "sh" "-c" "~/.local/bin/mux-terminal")
    (defaults/spawn! "hex" "start")
    true))
