#!/usr/bin/env bb
;; The tab bar of a Hyprland group, the windows mode's tabs (T225): each tab
;; is drawn on an opaque fill, its text is readable on it (WCAG contrast of at
;; least 4.5), and the active tab stands out from the others.
;;
;; Runs the repo's Hyprland config nested, hidden on a special workspace of
;; yours without focus, as chrome-fullscreen-check.bb does: Hyprland can not
;; run headless and will not nest in sway, so the hidden test display can not
;; draw a group bar. The nested session's background is magenta, so a bar
;; that lets it through shows. Three Ghostty windows make one group; grim
;; takes the band above the active window. Args: [--keep DIR] saves the
;; screenshot there.
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[cheshire.core :as json]
         '[clojure.string :as str])

(def repo (str (fs/canonicalize ".")))
(def work (str (fs/create-temp-dir {:prefix "groupbar-check"})))
(def cfg (str work "/cfg"))
(def keep-dir (second (drop-while #(not= "--keep" %) *command-line-args*)))
(def magenta [255 0 255])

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
  (when-not ok? (swap! failures conj what)))

;; ---- colour ----

(defn- lin [c] (let [c (/ c 255.0)] (if (<= c 0.03928) (/ c 12.92) (Math/pow (/ (+ c 0.055) 1.055) 2.4))))
(defn luminance [[r g b]] (+ (* 0.2126 (lin r)) (* 0.7152 (lin g)) (* 0.0722 (lin b))))
(defn contrast [a b]
  (let [[hi lo] (sort > [(luminance a) (luminance b)])] (/ (+ hi 0.05) (+ lo 0.05))))
(defn dist [a b] (apply max (map #(Math/abs (- (long %1) (long %2))) a b)))
(defn hex [c] (apply format "#%02x%02x%02x" c))

(defn read-ppm
  "grim's P6 output as {:w :h :px (fn [x y] [r g b])}."
  [^bytes b]
  (let [hdr (loop [i 0 fields [] cur ""]
              (let [ch (char (bit-and 0xff (aget b i)))]
                (cond (= 4 (count fields)) [fields i]
                      (Character/isWhitespace ch) (recur (inc i) (if (seq cur) (conj fields cur) fields) "")
                      :else (recur (inc i) fields (str cur ch)))))
        [[_ w h _] start] hdr
        w (parse-long w) h (parse-long h)]
    {:w w :h h
     :px (fn [x y] (let [o (+ start (* 3 (+ x (* y w))))]
                     [(bit-and 0xff (aget b o)) (bit-and 0xff (aget b (inc o))) (bit-and 0xff (aget b (+ 2 o)))]))}))

(defn tab-stats
  "One tab's part of the band [X0 X1) by rows [0 H): the bar's rows (those
  whose commonest colour is not the background), its fill, and its text's
  contrast on the fill, from the most contrasting tenth of the pixels that
  differ from the fill."
  [{:keys [px]} x0 x1 h]
  (let [rows (for [y (range h)]
               (let [cs (frequencies (for [x (range x0 x1)] (px x y)))
                     [c] (apply max-key val cs)]
                 {:y y :fill c}))
        bar (filter #(> (dist (:fill %) magenta) 24) rows)
        fill (some->> (seq bar) (map :fill) frequencies (apply max-key val) key)
        ys (set (map :y (filter #(= fill (:fill %)) bar)))
        text (when fill
               (sort > (for [y ys x (range x0 x1) :let [c (px x y)] :when (> (dist c fill) 40)] (contrast c fill))))
        top (when (seq text) (nth text (quot (count text) 10)))]
    {:fill fill :rows (count ys) :text-px (count text) :contrast top}))

;; ---- the nested session ----

(fs/create-dirs cfg)
(doseq [f (fs/glob (str repo "/desktop/configs/hypr") "*.lua")]
  (fs/copy f (str cfg "/" (fs/file-name f))))
(spit (str cfg "/startup.lua") "-- startup disabled in the nested check\n")
(spit (str cfg "/hyprland.lua")
      (str (slurp (str cfg "/hyprland.lua"))
           ;; Magenta behind everything: what a see-through bar lets through.
           ;; And no banner about start-hyprland over the bar.
           "\nhl.config({ misc = { background_color = \"rgb(ff00ff)\", disable_watchdog_warning = true }, decoration = { blur = { enabled = false } } })\n"))

(sh user-env "hyprctl" "eval"
    (str "hl.window_rule({ name = \"test-display-nested-hyprland\", match = { class = \"^aquamarine$\" }, "
         "workspace = \"special:test-display silent\", no_initial_focus = true, render_unfocused = true })"))
(def nested (p/process ["Hyprland" "-c" (str cfg "/hyprland.lua")] {:dir work :out :discard :err :discard :extra-env user-env}))
(defn own-instance [] (first (filter #(= (.pid (:proc nested)) (:pid %)) (instances))))
(assert (wait-for own-instance 100) "nested Hyprland did not start")
(def inst (own-instance))
(def env {"HYPRLAND_INSTANCE_SIGNATURE" (:instance inst) "WAYLAND_DISPLAY" (:wl_socket inst)})
(defn hypr [& args] (apply sh env "hyprctl" args))
(defn clients [] (filter #(str/starts-with? (str (:class %)) "gb.") (json/parse-string (hypr "-j" "clients") true)))
(def windows (atom []))
(defn window! [title]
  (swap! windows conj (p/process ["ghostty" "--gtk-single-instance=false" (str "--class=gb." title) (str "--title=" title) "-e" "sleep" "300"]
                                 {:out :discard :err :discard :extra-env env}))
  (wait-for #(some (fn [c] (= (str "gb." title) (:class c))) (clients)) 150))

(try
  (check (str/blank? (hypr "configerrors")) (str "config loads without errors " (hypr "configerrors")))
  (window! "shell")
  (let [a (:address (first (clients)))]
    (hypr "dispatch" (str "hl.dsp.group.toggle({ window = \"address:" a "\" })")))
  (window! "bbh")
  (window! "pi")
  (Thread/sleep 1500)
  (hypr "dismissnotify")
  (Thread/sleep 300)
  (let [cs (clients)
        active (json/parse-string (hypr "-j" "activewindow") true)
        group (:grouped active)
        scale (:scale (first (json/parse-string (hypr "-j" "monitors") true)))
        [ax ay] (:at active) [aw _] (:size active)
        band 40
        y0 (max 0 (- ay band))
        geo (str ax "," y0 " " aw "x" (- ay y0))
        shot (str work "/groupbar.ppm")
        _ (sh env "grim" "-t" "ppm" "-g" geo shot)
        img (read-ppm (fs/read-all-bytes shot))
        n (count group)
        idx (.indexOf ^java.util.List (vec group) (:address active))
        tw (quot (:w img) (max n 1))
        tabs (vec (for [i (range n)] (tab-stats img (+ (* i tw) 6) (- (* (inc i) tw) 6) (:h img))))]
    (check (= 3 n (count cs)) (str "three windows make one group, got " n " in the group of " (count cs)))
    (when keep-dir
      (fs/create-dirs keep-dir)
      (sh env "grim" "-g" geo (str keep-dir "/groupbar.png"))
      (sh env "grim" (str keep-dir "/groupbar-screen.png"))
      (println "screenshots" (str keep-dir "/groupbar.png") (str keep-dir "/groupbar-screen.png")))
    (doseq [[i t] (map-indexed vector tabs)
            :let [what (str "tab " (inc i) (when (= i idx) " (active)"))
                  min-rows (long (* 10 scale))]]
      (println "  " what (pr-str (update t :fill #(some-> % hex))))
      (check (and (:fill t) (>= (:rows t) min-rows))
             (str what ": an opaque fill " (:rows t) " px high, at least " min-rows ", not the magenta behind it"))
      (check (and (:contrast t) (>= (:contrast t) 4.5) (> (:text-px t) 20))
             (str what ": its title is readable on its fill, contrast " (some->> (:contrast t) (format "%.1f")) " (at least 4.5)")))
    (let [act (get tabs idx) others (keep :fill (map tabs (remove #{idx} (range n))))]
      (check (and (:fill act) (seq others) (every? #(> (dist (:fill act) %) 60) others))
             (str "the active tab's fill " (some-> (:fill act) hex) " stands out from the others' " (str/join " " (map hex others))))))
  (finally
    (doseq [w @windows] (p/destroy-tree w))
    (p/destroy-tree nested)
    (sh user-env "kill" (str (:pid inst)))
    (wait-for #(not-any? (fn [i] (= (:instance inst) (:instance i))) (instances)) 50)
    (fs/delete-tree work)))

(if (seq @failures)
  (do (println (count @failures) "failed") (System/exit 1))
  (println "all passed"))
