;; ~/.config/segel/init.clj — hot-reloaded on save inside segel's error boundary.
;; Default M1 bindings, leader trees, Chrome routes, and window rules are loaded
;; from segel.default and segel.state before this file runs.
(ns user.config
  (:require [babashka.fs :as fs]
            [segel.core :as core]
            [segel.default :as defaults]
            [segel.keys :as keys]
            [segel.main :as vm]))

;; Visual tuning for Apple M1 Air (2560x1600 @ 1.6x).
(core/set-visuals! {:blur true
                    :blur-passes 2
                    :blur-offset 2.0
                    :radius 11.0})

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
