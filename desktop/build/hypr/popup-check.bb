#!/usr/bin/env bb
;; Cmd+I's popup to write to bbh's Router (T298) in the real Hyprland
;; config: it loads without errors and binds Super+I to bbh-popup; the popup
;; floats at the size its rule gives, centred on the monitor, with focus; a
;; second Cmd+I focuses it and opens no other.
;;
;; Runs the repo's Hyprland config nested, hidden on a special workspace of
;; yours without focus, as groupbar-check.bb does: the hidden test display
;; runs sway, which ignores Hyprland's window rules. Tern runs the popup view
;; with a temp XDG_STATE_HOME, so no draft of yours is read or written. Args: [--keep DIR]
;; saves a screenshot there.
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[cheshire.core :as json]
         '[clojure.string :as str])

(def repo (str (fs/canonicalize ".")))
(def work (str (fs/create-temp-dir {:prefix "popup-check"})))
(def cfg (str work "/cfg"))
(def home (str (fs/create-dirs (str work "/state"))))
(def keep-dir (second (drop-while #(not= "--keep" %) *command-line-args*)))
(def class "dev.engstrand.BbhPopup")

(defn sh [env & args]
  (let [{:keys [out err]} @(p/process (vec args) {:out :string :err :string :extra-env env})]
    (str/trim (str out err))))
(defn instances [] (json/parse-string (sh {} "hyprctl" "-j" "instances") true))
(defn wait-for [pred n] (loop [i 0] (cond (pred) true (= i n) false :else (do (Thread/sleep 100) (recur (inc i))))))

(def user-env
  (let [i (first (sort-by :time (filter #(fs/exists? (str "/proc/" (:pid %))) (instances))))]
    (if i {"HYPRLAND_INSTANCE_SIGNATURE" (:instance i) "WAYLAND_DISPLAY" (:wl_socket i)} {})))

(def failures (atom []))
(defn check [ok? what]
  (println (if ok? "PASS" "FAIL") what)
  (when-not ok? (swap! failures conj what))
  ok?)

(fs/create-dirs cfg)
(doseq [f (fs/glob (str repo "/desktop/configs/hypr") "*.lua")]
  (fs/copy f (str cfg "/" (fs/file-name f))))
(spit (str cfg "/startup.lua") "-- startup disabled in the nested check\n")
(spit (str cfg "/hyprland.lua")
      (str (slurp (str cfg "/hyprland.lua"))
           "\nhl.config({ misc = { disable_watchdog_warning = true } })\n"))

(sh user-env "hyprctl" "eval"
    (str "hl.window_rule({ name = \"test-display-nested-hyprland\", match = { class = \"^aquamarine$\" }, "
         "workspace = \"special:test-display silent\", no_initial_focus = true, render_unfocused = true })"))
(def nested (p/process ["Hyprland" "-c" (str cfg "/hyprland.lua")] {:dir work :out :discard :err :discard :extra-env user-env}))
(defn own-instance [] (first (filter #(= (.pid (:proc nested)) (:pid %)) (instances))))
(assert (wait-for own-instance 100) "nested Hyprland did not start")
(def inst (own-instance))
(def env {"HYPRLAND_INSTANCE_SIGNATURE" (:instance inst) "WAYLAND_DISPLAY" (:wl_socket inst)})
(defn hypr [& args] (apply sh env "hyprctl" args))
(defn popups [] (filter #(= class (:class %)) (json/parse-string (hypr "-j" "clients") true)))
(def launches (atom []))
(defn cmd-i!
  "What Super+I runs, as Hyprland would run it, with the temp state dir."
  []
  (swap! launches conj (p/process [(str repo "/desktop/bin/bbh-popup")]
                                  {:out :discard :err (fs/file (str work "/popup.err"))
                                   :extra-env (merge env {"XDG_STATE_HOME" (str home "/.local/state")})})))

(try
  (check (str/blank? (hypr "configerrors")) (str "config loads without errors " (hypr "configerrors")))
  (let [binds (json/parse-string (hypr "-j" "binds") true)
        b (some #(when (and (= 64 (:modmask %)) (= "I" (:key %)) (str/blank? (:submap %))) %) binds)]
    (check (some? b) "Super+I is bound")
    (check (= 1 (count (filter #(and (= 64 (:modmask %)) (= "I" (:key %)) (str/blank? (:submap %))) binds)))
           "only once")
    (check (and (= 64 (:modmask (some #(when (= "F" (:key %)) %) binds)))) "binds after the rule still load (Super+F)"))
  (let [t0 (System/currentTimeMillis)]
    (cmd-i!)
    (when-not (check (wait-for #(seq (popups)) 150) "the popup opens")
      (println (slurp (str work "/popup.err")))
      (throw (ex-info "no popup" {})))
    (println (format "  mapped after %d ms" (- (System/currentTimeMillis) t0))))
  (Thread/sleep 1000)
  (let [[w] (popups)
        mon (first (json/parse-string (hypr "-j" "monitors") true))
        scale (:scale mon)
        mw (long (/ (:width mon) scale)) mh (long (/ (:height mon) scale))
        [x y] (:at w) [ww wh] (:size w)
        cx (+ x (quot ww 2)) cy (+ y (quot wh 2))
        active (json/parse-string (hypr "-j" "activewindow") true)]
    (println "  popup" (pr-str (select-keys w [:at :size :floating])) "monitor" mw "x" mh)
    (check (:floating w) "it floats")
    (check (and (<= (Math/abs (- ww 760)) 2) (<= (Math/abs (- wh 300)) 2)) (str "760x300, got " ww "x" wh))
    (check (and (<= (Math/abs (- cx (+ (:x mon) (quot mw 2)))) 4) (<= (Math/abs (- cy (+ (:y mon) (quot mh 2)))) 4))
           (str "centred on the monitor, its centre at " cx "," cy))
    (check (= (:address w) (:address active)) "it has focus")
    (when keep-dir
      (fs/create-dirs keep-dir)
      (sh env "grim" (str keep-dir "/popup.png"))
      (println "screenshot" (str keep-dir "/popup.png")))
    (hypr "dispatch" "hl.dsp.focus({ direction = \"left\" })")
    (cmd-i!)
    (Thread/sleep 1500)
    (check (= 1 (count (popups))) (str "a second Cmd+I opens no other popup, got " (count (popups))))
    (check (= (:address w) (:address (json/parse-string (hypr "-j" "activewindow") true))) "and focuses the open one"))
  (finally
    (doseq [w @launches] (p/destroy-tree w))
    (p/destroy-tree nested)
    (sh user-env "kill" (str (:pid inst)))
    (wait-for #(not-any? (fn [i] (= (:instance inst) (:instance i))) (instances)) 50)
    (fs/delete-tree work)))

(if (seq @failures)
  (do (println (count @failures) "failed") (System/exit 1))
  (println "all passed"))
