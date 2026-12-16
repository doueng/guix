;; ~/.config/segel/init.clj — hot-reloaded on save inside segel's error boundary.
;; segel.default's keymap is loaded before this file runs; my own keys, leader
;; trees, app routes and window rules are below.
(ns user.config
  (:require [babashka.fs :as fs]
            [clojure.edn]
            [clojure.string :as str]
            [segel.core :as core]
            [segel.default :as defaults]
            [segel.keys :as keys]
            [segel.main :as vm]))

;; The desktop's design tokens (T447): colours, sizes, radii, glass and
;; motion by role, from desktop/configs/design/tokens.edn (linked to
;; ~/.config/design by desktop/stow-home). segel's cards draw from them; after
;; editing tokens.edn, save this file to apply it. Without the file segel
;; keeps its built-in tokens, which are the same values.
(def tokens
  (let [f (str (System/getenv "HOME") "/.config/design/tokens.edn")]
    (when (fs/exists? f) (clojure.edn/read-string (slurp f)))))

(defn- token [& path] (get-in tokens path))

;; Resolved, so a segel without design tokens (before T447) skips it.
(some-> (resolve 'segel.ui/set-tokens!) deref (apply [tokens]))

;; Visual tuning for Apple M1 Air (2560x1600 @ 1.6x). :blur puts segel's own
;; cards (launcher, OSD, notifications) on glass; :glass false turns all glass
;; off at once, whatever the rules below say (save and it applies). The pane
;; glass is the :glass :pane token; :resize-ms glides window and pane resizes
;; and :tab-ms springs the tab pills (the :motion token; :reduce true in it
;; turns both off).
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

;; Rex tabs from segel's own process (T421): a tab key spawns nothing. In the
;; windows mode each Rex pane is a RexPane window titled "N label" (an
;; agent's icon may come first); focusing one shows its tab and the hub has
;; Rex follow. A Rex command goes to the hub's socket as a D frame, the
;; action rex -C brygga do names, which the hub answers at once; rex runs only
;; when no hub answers (the one-window mode, or a hub from before T421).
(def ^:private pane-class "dev.engstrand.RexPane")

(defn- hub-socket []
  (or (not-empty (System/getenv "BRYGGA_WINDOWS_SOCKET"))
      (str (System/getenv "XDG_RUNTIME_DIR") "/brygga-windows-"
           (str/replace (or (System/getenv "WAYLAND_DISPLAY") "wayland-0") "/" "_") ".sock")))

(defn- d-frame
  "The hub's D frame for ACTION: D, a 4-byte big-endian length, the name.
  Built by hand: snabb's DataOutputStream has no writeByte or writeInt."
  ^bytes [action]
  (let [b (.getBytes ^String action "UTF-8")
        n (alength b)]
    (byte-array (map unchecked-byte (concat [68 (bit-shift-right n 24) (bit-and 255 (bit-shift-right n 16)) (bit-and 255 (bit-shift-right n 8)) (bit-and 255 n)]
                                            (seq b))))))

(defn- hub-do!
  "Have the windows hub run ACTION: :ok once it answered, :none with no hub
  or one from before T421, which closes without an answer, and :late when
  no answer came in 20 ms (taken as done: rex do would run it twice). The
  hub answers as it reads the frame, before running it. On segel's thread,
  so it never blocks longer than that; a future started from a key waits
  for segel's next evaluation."
  [action]
  (try
    (with-open [ch (java.nio.channels.SocketChannel/open (java.net.UnixDomainSocketAddress/of ^String (hub-socket)))]
      (let [out (java.nio.channels.Channels/newOutputStream ch)]
        (.write out (d-frame action))
        (.flush out)
        (.configureBlocking ch false)
        (let [buf (java.nio.ByteBuffer/allocate 1)]
          (loop [i 0]
            (let [n (.read ch buf)]
              (cond (pos? n) :ok
                    (neg? n) :none
                    (> i 20) :late
                    :else (do (Thread/sleep 1) (recur (inc i)))))))))
    (catch Exception _ :none)))

(defn- rex-run!
  "Run Rex command ACTION: the hub, else rex do."
  [action]
  (when (= :none (hub-do! action))
    (defaults/spawn! "rex" "-C" "brygga" "do" action)))

(defn- rex-do [action] #(rex-run! action))

(defn- rex-panes [] (filter #(= pane-class (:class %)) (vm/windows)))

(defn- focus-window!
  "Focus window ID; true when it took the focus (segel keeps a hidden pane
  unfocused)."
  [id]
  (vm/focus! id)
  (= id (vm/focused)))

(defn- window-id
  "segel's id of a window the hub names as 0x-hex, else nil."
  [addr]
  (when-let [[_ hex] (re-find #"^0x([0-9a-fA-F]+)$" (str addr))]
    (Long/parseLong hex 16)))

(defn- hub-windows
  "What the hub publishes beside its socket (brygga.windows/windows-file):
  :focus, the window of Rex's focused pane, and :tabs in order, each
  {:label :focus :wins}, :focus the window of the pane Rex remembers for the
  tab. nil without a hub; no :tabs from one before T421."
  []
  (try (clojure.edn/read-string (slurp (str/replace (hub-socket) #"\.sock$" ".edn")))
       (catch Exception _ nil)))

(defn- tab-at
  "Tab N (from 1) of TABS, the last for 9 or a number past it, as Rex does
  (T385)."
  [tabs n]
  (when (seq tabs)
    (nth tabs (dec (if (< n 9) (min n (count tabs)) (count tabs))))))

(defn- show-tab!
  "From Rex, show tab N: focus the window of the pane Rex remembers for it,
  else have the hub select it (a pane segel keeps hidden, or a hub that
  publishes no tabs). Ctrl+N in a pane window (Cmd+N through roder), which
  brygga-panes would hand the hub, comes here first."
  ([n] (show-tab! (:tabs (hub-windows)) n))
  ([tabs n]
   (let [id (window-id (:focus (tab-at tabs n)))]
     (when-not (and id (focus-window! id))
       (rex-run! (str "mx.tab.select_" n))))))

(defn- step-tab!
  "Next (DELTA 1) or previous (-1) tab from Rex, by its place among TABS
  (any number of them), stopping at the ends as Rex does; ACTION, the
  leader's (Rex's own next or previous), when no pane window has the focus,
  or past tab 8 when the tab's window cannot take it."
  [delta action]
  (let [tabs (:tabs (hub-windows))
        here (vm/focused)
        i (first (keep-indexed (fn [i t] (when (some #(= here (window-id %)) (:wins t)) i)) tabs))
        j (when i (max 0 (min (dec (count tabs)) (+ i delta))))
        id (when j (window-id (:focus (nth tabs j))))]
    (cond
      (and id (focus-window! id)) nil
      ;; A pane segel keeps hidden: the hub selects tab J+1 at once.
      (and j (< j 8)) (rex-run! (str "mx.tab.select_" (inc j)))
      :else (rex-run! action))))

(defn- rex-tab!
  "Super+Return and E: from Rex, show tab N; from another app, go back to Rex
  as it was left. Without pane windows, desktop/bin/mux-tab does it."
  [n]
  (let [here (get-in @vm/wm [:windows (vm/focused)])]
    (cond
      (empty? (rex-panes)) (defaults/spawn! "sh" "-c" (str "~/.local/bin/mux-tab " n))
      (= pane-class (:class here)) (show-tab! n)
      :else (when-not (some-> (:focus (hub-windows)) window-id focus-window!)
              (defaults/spawn! "sh" "-c" (str "~/.local/bin/mux-tab " n))))))

(defn- jj-tab!
  "Super+G: focus the jj tab's window, then have repos retitle it jjui in
  the background (an old tab may read jj guix ●); repos tab makes the tab when it is
  missing, and in the one-window mode."
  []
  (let [tabs (:tabs (hub-windows))
        i (first (keep-indexed (fn [i t] (when (re-find #"^jj(ui)?( |$)" (str (:label t))) i)) tabs))
        id (when i (window-id (:focus (nth tabs i))))]
    (cond
      ;; Its window, or (a pane segel keeps hidden) the hub selects tab I+1.
      (or (and id (focus-window! id)) (and i (< i 8) (do (rex-run! (str "mx.tab.select_" (inc i))) true)))
      (when-not (= "jjui" (str (:label (nth tabs i))))
        (defaults/spawn! "nice" "-n" "10" "sh" "-c" "~/.local/bin/repos retitle"))
      :else (defaults/spawn! "sh" "-c" "~/.local/bin/repos tab"))))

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
                         ["n" {:label "Next tab" :fn #(step-tab! 1 "mx.leader.b_n")}]
                         ["p" {:label "Prev tab" :fn #(step-tab! -1 "mx.leader.b_p")}]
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
                         ["l" {:label "Next tab" :fn #(step-tab! 1 "mx.leader.t_l")}]
                         ["h" {:label "Prev tab" :fn #(step-tab! -1 "mx.leader.t_h")}]
                         ["d" {:label "Close tab" :fn (rex-do "mx.leader.t_d")}]
                         ["r" {:label "Rename tab" :fn (rex-do "mx.leader.t_r")}]
                         ["H" {:label "Move tab left" :fn (rex-do "mx.leader.t_shift_h")}]
                         ["L" {:label "Move tab right" :fn (rex-do "mx.leader.t_shift_l")}]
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

;; The YouTube workspace (T489): Cmd+O shows workspace 5, where desktop/bin/
;; yt-play keeps a minimal YouTube browser (a Chrome --app window of its own
;; profile, class youtube-class) on the left third and one mpv window
;; (dev.engstrand.YtPlayer), on the AVD decoder and the display's overlay
;; plane, on the right. Unified keys work from either window: f/j/k/u/d drive
;; Vimium in the browser (focusing it from mpv), h/l seek mpv 10 s and Space
;; pauses it (directly in mpv, and via vimium-cljs + ext-reload in the browser
;; normal mode), and Ctrl+H/R/W jump YouTube to History, Recommendations and
;; Watch Later. vimium-cljs's M and gm send a video to mpv; Alt+Space v drives
;; the player too.
(def ^:private youtube-ws 5)
(def ^:private youtube-class "chrome-www.youtube.com__-Default")
(def ^:private yt-player-class "dev.engstrand.YtPlayer")

(defn- yt-play! [& args]
  (apply defaults/spawn!
         (or (not-empty (System/getenv "YT_PLAY_BIN"))
             (str (System/getenv "HOME") "/.local/bin/yt-play"))
         args))

(defn- yt-browser-window
  "The YouTube workspace's Chrome window id, or nil."
  []
  (some #(when (= youtube-class (:class %)) (:id %)) (vm/windows)))

(defn- yt-chrome-key!
  "From the YouTube workspace's mpv: focus the YouTube browser, ensure Vimium
  is in normal mode (Escape), and send CHORD (F, J, K, U, D)."
  [chord]
  (when-let [id (yt-browser-window)]
    (when (not= id (vm/focused)) (vm/focus! id))
    (let [{esc-mods :mods esc-code :keycode} (keys/parse-chord "ESCAPE")
          {:keys [mods keycode]} (keys/parse-chord chord)]
      (core/send-key! esc-mods esc-code)
      (core/send-key! mods keycode))))

(defn- youtube-workspace!
  "Cmd+O: the workspace at once, then yt-play starts what is missing and lays it out."
  []
  (vm/switch-workspace! youtube-ws)
  (yt-play! "workspace"))

(def ^:private video-group
  ["v" {:title "Video in mpv"
        :keys [["f" {:label "Toggle fullscreen" :fn #(yt-play! "fullscreen")}]
               ["SPC" {:label "Play or pause" :fn #(yt-play! "pause")}]
               ["h" {:label "Back 10 s" :fn #(yt-play! "seek" "-10")}]
               ["l" {:label "Forward 10 s" :fn #(yt-play! "seek" "10")}]
               ["d" {:label "Close the player" :fn #(yt-play! "stop")}]]}])

(def ^:private chrome-leader
  {:title "Chrome"
   :keys [["SPC" {:label "Chrome's actions" :fn #(open-chrome-palette!)}]
          ["t"   {:title "Tab"
                  :keys [["n" {:label "New tab" :fn #(core/send-key! 3 21)}]
                         ["l" {:label "Next tab" :fn #(core/send-key! 2 109)}]
                         ["h" {:label "Prev tab" :fn #(core/send-key! 2 104)}]
                         ["d" {:label "Close tab" :fn #(core/send-key! 2 17)}]]}]]})

(defn- sh! [cmd] (defaults/spawn! "sh" "-c" cmd))

;; Open Rex: what make rex runs (desktop/bin/brygga, through mux-terminal),
;; which starts the windows hub or, when one runs, focuses Rex's window.
(defn- open-rex! [] (sh! "BRYGGA_FOCUS=1 ~/.local/bin/mux-terminal"))

(swap! vm/keyreg
       (fn [r]
         (-> r
             (keys/register-bind "SUPER+RETURN" {:label "Rex tab 1" :on-press #(rex-tab! 1)})
             (keys/register-bind "SUPER+U" {:label "Workspace 2 (Chrome)" :on-press #(vm/switch-workspace! 2)})
             (keys/register-bind "SUPER+SHIFT+U" {:label "Workspace 3" :on-press #(vm/switch-workspace! 3)})
             (keys/register-bind "SUPER+O" {:label "Workspace 5 (YouTube)" :on-press youtube-workspace!})
             (keys/register-bind "SUPER+E" {:label "Rex tab 2" :on-press #(rex-tab! 2)})
             (keys/register-bind "SUPER+G" {:label "jj tab (repos)" :on-press jj-tab!})
             (keys/register-bind "SUPER+B" {:label "Open Rex" :on-press open-rex!})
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
             ;; eko (T446): nothing runs until the press; the release types.
             (keys/register-bind "SUPER+M"
                                 {:label "Dictation (hold)"
                                  :on-press #(do (defaults/spawn! "eko" "dictation" "start") :eko)
                                  :on-release (fn [_] (defaults/spawn! "eko" "dictation" "stop"))})
             (keys/register-bind "XF86AudioMicMute" {:label "System info" :on-press #(sh! "~/.local/bin/system-info")})
             (keys/register-bind "F20" {:label "System info (F20)" :on-press #(sh! "~/.local/bin/system-info")})
             (keys/register-bind "XF86LaunchA" {:label "Connect AirPods" :on-press #(sh! "~/.local/bin/connect-airpods")})
             (keys/register-leader-tree :local-rex rex-leader)
             (keys/register-leader-tree :local-chrome chrome-leader)
             (keys/register-leader-tree :local-yt {:title "YouTube player" :keys [video-group]})
             ;; Chrome: Vimium remaps and Alt+Space routing.
             (keys/register-app-route {:class "google-chrome" :chord "ALT+E" :remap "CTRL+SHIFT+E"})
             (keys/register-app-route {:class "google-chrome" :chord "CTRL+T" :remap "CTRL+SHIFT+Y"})
             (keys/register-app-route {:class "google-chrome" :chord "CTRL+L" :remap "CTRL+SHIFT+H"})
             (keys/register-app-route {:class "dev.engstrand.Rex" :chord "ALT+SPACE" :pass true})
             (keys/register-app-route {:class "com.mitchellh.ghostty" :chord "ALT+SPACE" :pass true})
             (keys/register-app-route {:class "dev.engstrand.RexPane" :chord "ALT+SPACE" :leader :local-rex})
             ;; Alt+W in a pane window closes its Rex tab and ends every program
             ;; in it (Tabs: close, which asks first for an editor or a live
             ;; agent, T438) before any window closes. A pane window closed
             ;; another way closes its tab too, through the hub (T482).
             (keys/register-app-route {:class pane-class :chord "ALT+W" :label "Close Rex tab" :fn (rex-do "mx.tab.close")})
             ;; Cmd+1..9 (Ctrl+N from roder) in a pane window: tab N, 9 the last.
             (as-> r (reduce (fn [r n] (keys/register-app-route r {:class pane-class :chord (str "CTRL+" n) :label (str "Rex tab " n)
                                                                   :fn #(show-tab! n)}))
                             r (range 1 10)))
             (keys/register-app-route {:class yt-player-class :chord "ALT+SPACE" :leader :local-yt})
             ;; Unified YouTube workspace keys in mpv: f/j/k/u/d jump to the YouTube
             ;; browser's Vimium, Ctrl+H/R/W jump YouTube sections; h/l/Space stay in mpv.
             (as-> r (reduce (fn [r [k lbl]]
                               (keys/register-app-route r {:class yt-player-class :chord k
                                                           :label (str "YouTube: " lbl)
                                                           :fn #(yt-chrome-key! k)}))
                             r [["F" "Vimium link hints"] ["J" "scroll down"] ["K" "scroll up"]
                                ["U" "half page up"] ["D" "half page down"]]))
             (as-> r (reduce (fn [r cls]
                               (-> r
                                   (keys/register-app-route {:class cls :chord "CTRL+H" :label "YouTube: history" :fn #(yt-play! "goto" "history")})
                                   (keys/register-app-route {:class cls :chord "CTRL+R" :label "YouTube: recommendations" :fn #(yt-play! "goto" "home")})
                                   (keys/register-app-route {:class cls :chord "CTRL+W" :label "YouTube: watch later" :fn #(yt-play! "goto" "watch-later")})))
                             r [yt-player-class youtube-class]))
             ;; The YouTube browser: the player's keys, and Ctrl+L for the Vomnibar as in Chrome.
             (keys/register-app-route {:class youtube-class :chord "ALT+SPACE" :leader :local-yt})
             (keys/register-app-route {:class youtube-class :chord "CTRL+L" :remap "CTRL+SHIFT+H"})
             (keys/register-app-route {:class "google-chrome" :chord "ALT+SPACE" :leader :local-chrome}))))

;; Window rules; a later rule wins. Liquid Glass under every window, Chrome
;; left opaque (it paints its own background), the YouTube workspace's browser
;; and mpv on workspace 5, mpv without glass (a glass rim over its video would
;; force the GPU to compose the video instead of the overlay plane, T489), and
;; the varv popup with a deeper lens and a lighter tint, as it floats over
;; other windows.
(vm/set-rule! {:name "glass-all" :glass true})
(vm/set-rule! {:name "chrome-opaque" :class "^google-chrome" :glass false})
(vm/set-rule! {:name "youtube-browser" :class "^chrome-www\\.youtube\\.com__-Default$" :workspace youtube-ws :glass false})
(vm/set-rule! {:name "yt-player" :class "^dev\\.engstrand\\.YtPlayer$" :workspace youtube-ws :glass false})
(vm/set-rule! {:name "intellij-workspace" :class "^jetbrains-idea$" :workspace 4})
(vm/set-rule! {:name "varv-popup" :class "^dev\\.engstrand\\.VarvPopup$"
               :float true :w 760 :h 300 :center true
               :border-w (or (token :border :card) 1) :border-color (or (token :color :outline) "#45475a")
               :glass (or (token :glass :lens :popup) {:bezel 28 :tint-alpha 0.2})})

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
    [{:label "Open Rex"
      :keys "Cmd+B"
      :shortcut "rex"
      :source "app"
      :on-select open-rex!}
     {:label "Open Ghostty"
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

;; After segel restart (or a crash) segel puts every window back where it
;; was as its program returns (T391). The Rex panes return through the
;; autostart below, since the Rex server outlives segel; Chrome, which exits
;; with its Wayland connection, starts again here with its tabs, once the
;; old one has gone (a running Chrome would take the arguments and exit with
;; it). resolve: a segel from before T391 lacks it and still reloads this file.
(when-let [relaunch! (resolve 'segel.main/relaunch-on-restart!)]
  (relaunch! {"google-chrome"
              ["sh" "-c" (str "for i in $(seq 40); do flatpak ps --columns=application | grep -qx com.google.Chrome || break; sleep 0.5; done; "
                              "exec \"$0\" --restore-last-session")
               (executable "chrome-unified")]}))

;; ---------------------------------------------------------------------------
;; Chrome's actions (T441): palette.edn's :chrome table, every action in
;; Chrome's menus, in Alt+Space Space while Chrome has focus and in Cmd+Space.
;; A row runs by :url or :api through the ext-reload helper's chrome.* calls,
;; by :chord as Chrome's own shortcut, or by :type as Vimium keys in the page.

(def ^:private chrome-class "google-chrome")

(defn- config-home []
  (or (not-empty (System/getenv "XDG_CONFIG_HOME")) (str home "/.config")))

(defn chrome-rows
  "palette.edn's :chrome rows, read at each opening, so an edit shows at once."
  []
  (try (:chrome (clojure.edn/read-string (slurp (str (config-home) "/keybindings/palette.edn"))))
       (catch Exception _ [])))

(defn- chrome-window
  "The Chrome window to act on: the focused one, else the one that had the
  focus last."
  []
  (let [{:keys [windows focus-history]} @vm/wm
        chrome? #(= chrome-class (:class (get windows %)))]
    (or (when (chrome? (vm/focused)) (vm/focused))
        (last (filter chrome? (mapcat val focus-history)))
        (some #(when (chrome? (:id %)) (:id %)) (vals windows)))))

(def ^:private key-names
  "palette.edn's key names that segel's keycode table spells otherwise."
  {"=" "EQUAL" "-" "MINUS" "ESC" "ESCAPE" "DEL" "DELETE"})

(defn chord-key
  "\"ctrl+shift+i\" as segel's {:mods :keycode}."
  [chord]
  (keys/parse-chord (str/join "+" (map #(let [k (str/upper-case %)] (get key-names k k))
                                       (str/split chord #"\+(?=.)")))))

(def ^:private char-keys
  "Each character segel can type: {:mods :keycode}, shift for the upper ones."
  (merge (into {} (for [[code ch] keys/keycode->char] [ch {:mods 0 :keycode code}]))
         (into {} (for [[code ch] keys/keycode->char :when (re-matches #"[a-z]" ch)]
                    [(str/upper-case ch) {:mods 1 :keycode code}]))
         (into {} (for [[code ch] keys/keycode->char :let [up (get keys/shifted-char ch)] :when up]
                    [up {:mods 1 :keycode code}]))))

(defn key-steps
  "A row's keys as [{:mods :keycode} or {:wait ms}]: a :chord (a chord, or a
  vector of chords, {:text} and {:wait}) or the :type text."
  [{:keys [chord type]}]
  (vec (mapcat (fn [step]
                 (cond (string? step) [(chord-key step)]
                       (:text step) (map #(or (char-keys (str %)) (throw (ex-info (str "no key for " %) {}))) (:text step))
                       (:wait step) [step]))
               (cond type [{:text type}] (string? chord) [chord] :else chord))))

(defn send-steps!
  "Send STEPS to the focused window; at a {:wait}, segel ctl sends the rest
  that much later, as segel has no timer of its own."
  [steps]
  (let [[now later] (split-with #(not (:wait %)) steps)]
    (doseq [{:keys [mods keycode]} now] (core/send-key! mods keycode))
    (when-let [{:keys [wait]} (first later)]
      (defaults/spawn! "sh" "-c" (format "sleep %.3f; exec \"$0\" ctl \"$1\"" (/ wait 1000.0))
                       (or (some-> (fs/which "segel") str) "segel")
                       (pr-str (list 'user.config/send-steps! (vec (rest later))))))))

(defn- ext-reload! [& args]
  (apply defaults/spawn! (or (some-> (fs/which "ext-reload") str) (executable "ext-reload"))
         (concat args ["--notify"])))

(defn run-chrome-row!
  "Run palette.edn's row E: a page or chrome.* call through the ext-reload
  helper, a program from desktop/bin, else its keys to Chrome, focused first."
  [e]
  (cond (:url e) (ext-reload! "open" (:url e))
        (:api e) (ext-reload! "do" (:api e))
        (:bin e) (apply defaults/spawn! (executable (first (:bin e))) (rest (:bin e)))
        :else (if-let [id (chrome-window)]
                (do (when (not= id (vm/focused)) (vm/focus! id))
                    (send-steps! (key-steps e)))
                (vm/notify! "Chrome" "Chrome is not open."))))

(defn chrome-entries
  "Palette entries for Chrome's rows; ALL? lists the Vimium keys too, which
  only mean something while Chrome has focus. GLOBAL? names each row
  \"Chrome: ...\", as it sits among the rest of Cmd+Space."
  [all? global?]
  (for [e (chrome-rows)
        :when (or all? (not (:type e)))]
    {:label (str (when global? "Chrome: ") (:label e))
     :keys (or (:keys e) (some-> (:url e) (str/replace #"^chrome://" "")))
     :source "chrome"
     :on-select #(run-chrome-row! e)}))

(defn- chrome-focused? []
  (= chrome-class (:class (get-in @vm/wm [:windows (vm/focused)]))))

(defn open-chrome-palette!
  "Alt+Space Space in Chrome: Chrome's actions alone."
  []
  (vm/open-palette! (vec (chrome-entries true false)) "Chrome"))

;; ---------------------------------------------------------------------------
;; Cmd+Space: windows, apps, Chrome's actions and segel's chords. Rex panes
;; (RexPane windows, and Rex's own) and Chrome's windows, one per tab or so,
;; are left out: Rex's tab keys and vimium-cljs's tab selector go to those
;; (o7573, o7575).

(def ^:private unlisted-classes #{pane-class "dev.engstrand.Rex" chrome-class})

(defn palette-windows
  "segel's window rows, without the classes Cmd+Space leaves out."
  []
  (for [w (sort-by (comp not :urgent) (remove #(unlisted-classes (:class %)) (vm/windows)))]
    {:label (str (when (:urgent w) "● ") (:class w) " — " (:title w))
     :keys (str "ws " (:ws w) (when (:urgent w) " · wants attention"))
     :source "win"
     :on-select #(vm/focus! (:id w))}))

(defonce ^:private base-palette-entries (deref (var vm/default-palette-entries)))

(defn palette-entries []
  (let [apps (set (map :label (app-entries)))
        ;; segel's rows, less the windows and the chords an app row runs already (Open Rex).
        others (remove #(or (= "win" (:source %)) (and (= "segel" (:source %)) (apps (:label %))))
                       (base-palette-entries))
        chrome (chrome-entries (chrome-focused?) true)]
    (if (chrome-focused?)
      (concat chrome (palette-windows) (app-entries) others)
      (concat (palette-windows) (app-entries) chrome others))))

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

;; Cmd+D (T462): the System HUD, a glass panel of live watts, battery and its
;; charge cap, RAM, zram and memory pressure, CPU, disk headroom, varv's
;; Workers and threads on you, and what make status finds stale. segel runs
;; desktop/bin/system-hud only while it shows; Cmd+D again or Esc closes it,
;; C toggles the 80 % charge cap (through root-helper). Resolved, so a segel
;; before the HUD skips it.
(when (resolve 'segel.main/toggle-hud!)
  (let [bin (str (System/getenv "HOME") "/.local/bin/system-hud")
        hud {:title "System" :chord "SUPER+D" :feed [bin "feed"]
             :on-key (fn [k] (when (= k "c") (defaults/spawn! bin "cap" "toggle")))}]
    (swap! vm/keyreg keys/register-bind "SUPER+D"
           {:label "System HUD" :on-press #((resolve 'segel.main/toggle-hud!) hud)})))

;; Cmd+Shift+I (T353): the Router popup with a screenshot. Drag a region or
;; click a window; Escape takes nothing. Cmd+/ a W and a S take the focused
;; window or the whole screen instead.
(swap! vm/keyreg keys/register-bind "SUPER+SHIFT+I"
       {:label "Screenshot to varv's Router"
        :on-press #(defaults/spawn! "sh" "-c" "~/.local/bin/varv-popup --shot pick")})

;; Session autostart (runs once per bare-metal segel session, never on hot reload
;; or inside --nested / --headless test runs).
;; SEGEL_LOCK_ON_START: the one-shot auto-login after a reboot asked for from
;; the phone (T444, modules/engstrand/system/greeter.scm) locks the screen
;; before anything else starts.
(defonce ^:private session-started
  (when (and (= "session" (System/getenv "SEGEL_MODE"))
             (nil? (System/getenv "SEGEL_NO_AUTOSTART")))
    (when (System/getenv "SEGEL_LOCK_ON_START")
      (defaults/spawn! "swaylock" "--color" "000000"))
    (defaults/spawn! "dbus-update-activation-environment"
                     "WAYLAND_DISPLAY" "SEGEL_SOCKET" "XDG_CURRENT_DESKTOP" "XDG_SESSION_TYPE")
    (defaults/spawn! "/run/current-system/profile/libexec/polkit-gnome-authentication-agent-1")
    (defaults/spawn! "sh" "-c" "~/.local/bin/mux-terminal")
    true))
