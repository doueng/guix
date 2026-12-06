;; ~/.config/vela/init.clj — hot-reloaded on save inside vela's error boundary.
;; Default M1 bindings, leader trees, Chrome routes, and window rules are loaded
;; from vela.default and vela.state before this file runs.
(ns user.config
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [vela.core :as core]
            [vela.default :as defaults]
            [vela.keys :as keys]
            [vela.main :as vm]))

;; Visual tuning for Apple M1 Air (2560x1600 @ 1.6x).
(core/set-visuals! {:blur true
                    :blur-passes 2
                    :blur-offset 2.0
                    :radius 11.0})

;; App launcher entries (matches desktop/bin/custom-launcher).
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
       {:label "Show vela performance toast"
        :on-press (fn []
                    (let [p (vm/perf)]
                      (vm/notify! "vela perf"
                                  (format "p50=%dus p99=%dus direct=%d blur=%d/%d"
                                          (:p50-us p) (:p99-us p)
                                          (:direct-scanout p)
                                          (:blur-run p) (:blur-skipped p)))))})

;; Volume and brightness keys (T340). vela.default's bindings showed fixed
;; levels (50, 45, 0 muted, 60, 55) in the OSD, whatever the real one was.
;; These change the level, read back the result and show that, so the OSD
;; pill (one, replaced on every press, with a progress bar) matches
;; `wpctl get-volume @DEFAULT_AUDIO_SINK@` after each press. Both calls run
;; synchronously, about 10 ms each, so the reading is never older than the
;; change. Volume up stops at 100% (-l 1.0); wpctl stops volume down at 0.

(def ^:private volume-step "5%")

(defn- run
  "Output of CMD, or nil when it fails or can't start."
  [& cmd]
  (let [r (try (apply p/shell {:out :string :err :string :continue true} (map str cmd))
               (catch Exception _ nil))]
    (when (and r (zero? (:exit r)))
      (:out r))))

(defn parse-wpctl-volume
  "{:percent :muted?} from `wpctl get-volume` output such as
  \"Volume: 0.55 [MUTED]\", or nil."
  [text]
  (when-let [[_ level] (and text (re-find #"Volume:\s+([0-9.]+)" text))]
    {:percent (Math/round (* 100.0 (parse-double level)))
     :muted? (str/includes? text "[MUTED]")}))

(defn parse-brightnessctl
  "Percent from `brightnessctl -m` output (device,class,value,percent%,max)."
  [text]
  (when-let [[_ pct] (and text (re-find #"^[^,]*,[^,]*,[^,]*,([0-9]+)%" (str/trim text)))]
    (parse-long pct)))

(defn sink-volume []
  (parse-wpctl-volume (run "wpctl" "get-volume" "@DEFAULT_AUDIO_SINK@")))

(defn volume!
  "Run `wpctl ARGS`, then show the sink's level as it now is. Returns it."
  [& args]
  (apply run "wpctl" args)
  (when-let [{:keys [percent muted?] :as level} (sink-volume)]
    (vm/show-osd! "Vol" percent muted?)
    level))

(defn brightness!
  "Run `brightnessctl -m set STEP` and show the level it reports."
  [step]
  (when-let [pct (parse-brightnessctl (run "brightnessctl" "-m" "set" step))]
    (vm/show-osd! "Bri" pct false)
    pct))

(defn- rebind!
  "Point every binding of CHORD at F, keeping its label, :locked and :repeating."
  [chord f]
  (swap! vm/keyreg
         (fn [reg]
           (reduce (fn [r {:keys [id]}] (assoc-in r [:actions id :on-press] f))
                   reg
                   (filter #(= chord (:chord %)) (:bindings reg))))))

(rebind! "XF86AudioRaiseVolume"
         #(volume! "set-volume" "-l" "1.0" "@DEFAULT_AUDIO_SINK@" (str volume-step "+")))
(rebind! "XF86AudioLowerVolume"
         #(volume! "set-volume" "@DEFAULT_AUDIO_SINK@" (str volume-step "-")))
(rebind! "XF86AudioMute"
         #(volume! "set-mute" "@DEFAULT_AUDIO_SINK@" "toggle"))
(rebind! "XF86MonBrightnessUp" #(brightness! "+5%"))
(rebind! "XF86MonBrightnessDown" #(brightness! "5%-"))

;; Session autostart (runs once per bare-metal vela session, never on hot reload
;; or inside --nested / --headless test runs).
(defonce ^:private session-started
  (when (and (= "session" (System/getenv "VELA_MODE"))
             (nil? (System/getenv "VELA_NO_AUTOSTART")))
    (defaults/spawn! "dbus-update-activation-environment"
                     "WAYLAND_DISPLAY" "VELA_SOCKET" "XDG_CURRENT_DESKTOP" "XDG_SESSION_TYPE")
    (defaults/spawn! "/run/current-system/profile/libexec/polkit-gnome-authentication-agent-1")
    (defaults/spawn! "sh" "-c" "~/.local/bin/mux-terminal")
    (defaults/spawn! "hex" "start")
    true))
