(ns config
  (:require [babashka.classpath :as classpath]
            [babashka.fs :as fs]
            [clojure.string :as str]
            [dusk.core :as dusk]
            [dusk.ui :as ui]))

(def theme
  {:primary "#cba6f7"
   :on-primary "#11111b"
   :surface "#1e1e2e"
   :on-surface "#cdd6f4"
   :surface-variant "#313244"
   :on-surface-variant "#a3b4eb"
   :outline "#4c4f69"
   :error "#f38ba8"})

(def corner-radius-scale 1.3)
(def radius (* 9 corner-radius-scale))
(def popup-opacity 0.6)

(ui/defaults! {:scale 1.125 :font-family "sans-serif" :color (:on-surface theme)})

(defn card-style [opacity]
  {:bg (ui/alpha (:surface theme) opacity)
   :border 1
   :border-color (:outline theme)
   :radius radius
   :shadow :md})

(def wallpaper-path "~/.config/dusk/wallpaper.jpg")

(defn wallpaper []
  (ui/layer {:id :wallpaper
             :layer :background
             :anchor #{:top :bottom :left :right}
             :exclusive-zone -1
             :scale 1}
    (ui/image {:src wallpaper-path :fit :cover :width :full :height :full})))


(def notifications (dusk/signal :notifications))

(defn- default-action? [actions]
  (some (fn [[k]] (= k "default")) actions))

(defn toast [{:keys [id summary body urgency actions]}]
  (ui/column
    (merge (card-style popup-opacity)
           {:key id
            :width :full
            :padding [10 12]
            :gap 3
            :border-color (if (= urgency :critical) (:error theme) (:outline theme))
            :on-click #(if (default-action? actions)
                         (dusk/call! :notifications/invoke id "default")
                         (dusk/call! :notifications/dismiss id))})
    (when-not (str/blank? summary)
      (ui/text {:font-size 15 :font-weight :semibold :line-clamp 6} summary))
    (when-not (str/blank? body)
      (ui/text {:font-size 13 :line-clamp 6 :color (:on-surface-variant theme)} body))))

(defn notification-stack []
  (when-let [items (seq (take 5 @notifications))]
    (ui/layer {:id :notifications
               :layer :overlay
               :anchor #{:top :right}
               :margin [0 6 0 0]
               :width 360
               :height :auto
               :padding 8
               :gap 8}
      (map toast items))))


(defonce osd (dusk/state nil))

(defn show-osd! [kind level]
  (reset! osd {:kind kind :level level})
  (dusk/after! ::osd-hide 1400 #(reset! osd nil)))

(doseq [kind [:volume :microphone :brightness]]
  (dusk/changes [::osd kind] (dusk/signal kind)
                (fn [old new]
                  (when (and old new)
                    (show-osd! kind new)))))

(defn- osd-icon [kind {:keys [percent muted?]}]
  (case kind
    :volume (cond muted? "audio-volume-muted-symbolic"
                  (< percent 34) "audio-volume-low-symbolic"
                  (< percent 67) "audio-volume-medium-symbolic"
                  :else "audio-volume-high-symbolic")
    :microphone (if muted?
                  "microphone-sensitivity-muted-symbolic"
                  "microphone-sensitivity-high-symbolic")
    :brightness "display-brightness-symbolic"))

(defn osd-popup []
  (when-let [{:keys [kind level]} @osd]
    (let [{:keys [percent muted?]} level]
      (ui/layer {:id :osd
                 :layer :overlay
                 :anchor #{:top :right}
                 :margin [0 6 0 0]
                 :width 270
                 :height :auto
                 :padding 8}
        (ui/row (merge (card-style popup-opacity)
                       {:height 46 :padding [0 14] :gap 12})
          (ui/icon (osd-icon kind level) {:size 20 :color (:primary theme)})
          (ui/progress {:value (if muted? 0 (/ (min percent 100) 100.0))
                        :grow true
                        :height 6
                        :fill (:primary theme)
                        :track (:surface-variant theme)})
          (ui/text {:width 38 :text-align :right :font-size 13}
                   (if muted? "Off" (str percent "%"))))))))


(defonce launcher (dusk/state nil))

(defn- subsequence? [item query]
  (loop [[c & cs] (seq query) from 0]
    (if-not c
      true
      (let [i (str/index-of item c from)]
        (and i (recur cs (inc i)))))))

(defn- score [item query]
  (let [item (str/lower-case item)
        query (str/lower-case query)]
    (cond
      (str/blank? query) 0
      (str/starts-with? item query) 3
      (str/includes? item query) 2
      (subsequence? item query) 1
      :else nil)))

(defn- entry [item]
  (if (string? item) {:label item :value item} item))

(defn- entry-score
  "Match the label first. A query that only matches the keys, such as SPC c,
  still finds the entry, below every label match. A query that is exactly an
  entry's :shortcut, spaces aside and case kept, ranks it above all: the
  launcher's old Cmd+Space sequences, such as bb (T208)."
  [{:keys [label keys shortcut]} query]
  (or (when (and shortcut (= shortcut (str/replace query " " ""))) 4)
      (score label query)
      (when (and keys (str/includes? (str/lower-case keys) (str/lower-case query))) 0.5)))

(defn- ranked-items [items query]
  (let [ranked (if (str/blank? query)
                 (map-indexed (fn [i item] [0 i (entry item)]) items)
                 (->> items
                      (keep-indexed (fn [i item]
                                      (let [e (entry item)]
                                        (when-let [s (entry-score e query)] [s i e]))))
                      (sort-by (fn [[s i]] [(- s) i]))))]
    (mapv (fn [[_ i e]] (assoc e :id i :text (:label e))) ranked)))

(defn- visible-results [items selected]
  (let [start (min (max 0 (- (count items) 8)) (max 0 (- selected 7)))]
    (map-indexed (fn [i item] [(+ start i) item])
                 (subvec items start (min (count items) (+ start 8))))))

(defn close-launcher! [choice]
  (when-let [{:keys [respond]} @launcher]
    (reset! launcher nil)
    (respond choice)))

(defn- open-launcher! [items prompt respond]
  (close-launcher! nil)
  (let [items (vec items)]
    (reset! launcher {:items items :matches (ranked-items items "")
                      :prompt prompt :query "" :selected 0 :respond respond})))

(dusk/on-request :dmenu
  (fn [{:keys [items prompt]} respond]
    (open-launcher! items prompt respond)))

(dusk/on-request :palette
  (fn [{:keys [entries prompt source free]} respond]
    (open-launcher! (mapv #(if (vector? %)
                            {:label (first %) :value (first %) :keys (second %) :source source}
                            %)
                         entries)
                    prompt respond)
    ;; :free (ghostty-rex's prompts): Enter with nothing matching returns the typed text.
    (when free (swap! launcher assoc :free true))))

(defn search-launcher! [query]
  (when (not= query (:query @launcher))
    (swap! launcher assoc :query query :selected 0
           :matches (ranked-items (:items @launcher) query)))
  nil)

(defn- results [] (:matches @launcher))

(defn- move! [delta]
  (let [n (count (results))]
    (when (pos? n)
      (swap! launcher update :selected #(mod (+ % delta) n)))))

(defn launcher-key [{:keys [key ctrl? shift?]}]
  (cond
    (= key "escape") (close-launcher! nil)
    (= key "enter") (close-launcher! (or (:value (get (results) (:selected @launcher)))
                                         (when (:free @launcher) (:query @launcher))))
    (or (= key "down") (and (= key "tab") (not shift?)) (and ctrl? (#{"n" "j"} key))) (move! 1)
    (or (= key "up") (and (= key "tab") shift?) (and ctrl? (#{"p" "k"} key))) (move! -1)))

(defn- dismiss-backdrop [close]
  (ui/box {:position :absolute :top 0 :left 0 :width :full :height :full
           :on-click #(close nil)}))

(defn launcher-panel []
  (when-let [{:keys [query selected prompt]} @launcher]
    (ui/layer {:id :launcher
               :layer :overlay
               :anchor #{:top :bottom :left :right}
               :keyboard :exclusive
               :exclusive-zone -1
               :on-key launcher-key
               :align :center
               :justify :end
               :padding [0 0 24 0]}
      (dismiss-backdrop close-launcher!)
      (ui/column (merge (card-style 0.85)
                        {:width 760 :padding 12 :gap 8 :occlude true :shadow :lg})
        (ui/input {:value query
                   :placeholder (if (str/blank? prompt) "Search" prompt)
                   :placeholder-color (:on-surface-variant theme)
                   :caret-color (:primary theme)
                   :font-size 14
                   :height 32
                   :padding [0 12]
                   :gap 1
                   :radius (* 6 1.3)
                   :bg (ui/alpha (:surface-variant theme) 0.8)
                   :on-change search-launcher!})
        (for [[i {:keys [id text keys source value]}] (visible-results (results) selected)
              :let [chosen? (= i selected)
                    dim (if chosen? (:on-primary theme) (:on-surface-variant theme))]]
          (ui/row {:key id
                   :height 28
                   :padding [0 12]
                   :gap 12
                   :radius (* 6 1.3)
                   :font-size 12
                   :bg (when chosen? (:primary theme))
                   :color (when chosen? (:on-primary theme))
                   :hover (when-not chosen? {:bg (ui/alpha (:surface-variant theme) 0.8)})
                   :on-click #(close-launcher! value)}
            (ui/text {:grow true :line-clamp 1} text)
            (when keys (ui/text {:font-size 11 :color dim} keys))
            (when source (ui/text {:width 64 :text-align :right :font-size 10 :color dim} source))))))))


(defonce leader-hint (dusk/state nil))

(defn show-leader-hint! [{:keys [rows] :as panel}]
  (reset! leader-hint (when (seq rows) panel)))

(dusk/on-request :leader-hint
  (fn [panel respond]
    (show-leader-hint! panel)
    (respond true)))

(defn leader-panel []
  (when-let [{:keys [title rows]} @leader-hint]
    (ui/layer {:id :leader-hint
               :layer :overlay
               :anchor #{:bottom}
               :margin [0 0 24 0]
               :keyboard :none
               :width 420
               :height :auto
               :padding 8}
      (ui/column (merge (card-style 0.9) {:padding [10 14] :gap 4 :shadow :lg})
        (ui/text {:font-size 13 :color (:on-surface-variant theme)} title)
        (for [[k label] rows]
          (ui/row {:key k :gap 12 :height 22}
            (ui/text {:width 40 :font-size 14 :font-weight :semibold :color (:primary theme)} k)
            (ui/text {:font-size 14} label)))
        (ui/text {:font-size 12 :color (:on-surface-variant theme)} "Esc  Cancel")))))

(defonce window-hints (dusk/state nil))

(defn close-window-hints! [choice]
  (when-let [{:keys [respond]} @window-hints]
    (reset! window-hints nil)
    (respond choice)))

(dusk/on-request :window-hints
  (fn [{:keys [targets style]} respond]
    (close-window-hints! nil)
    (reset! window-hints {:targets targets :style style :typed "" :respond respond})))

(defn window-hints-key [{:keys [key]}]
  (let [{:keys [targets typed]} @window-hints
        typed (str typed key)
        matching (filter #(str/starts-with? (:label %) typed) targets)]
    (cond
      (= key "escape") (close-window-hints! nil)
      (= key "backspace") (swap! window-hints update :typed #(subs % 0 (max 0 (dec (count %)))))
      (not= 1 (count key)) nil
      (empty? matching) (close-window-hints! nil)
      (some #(= typed (:label %)) matching) (close-window-hints! typed)
      :else (swap! window-hints assoc :typed typed))))

(defn token-hint
  "A label over a token on screen, as tiny fingers draw it (Rex's Cmd+Y,
  rexg.windows/ask-hints!): the token outlined and the label over its first
  cells, one letter a cell when the cell's width :cw is given."
  [{:keys [label x y w h cw]} typed]
  (let [fs (max 8 (min 15 (- h 3) (if cw (* 1.5 cw) 15)))]
    (list
     (ui/column {:key (str label "-box") :position :absolute :left x :top y :width w :height h
                 :border 1 :border-color (ui/alpha (:primary theme) 0.7) :radius 2
                 :on-click #(close-window-hints! label)})
     (ui/row (merge {:key label :position :absolute :left x :top y :height h :radius 2
                     :align :center :justify :center :bg (:primary theme) :shadow :md
                     :on-click #(close-window-hints! label)}
                    (if cw {:width (* (count label) cw)} {:padding [0 3]}))
       (when (seq typed)
         (ui/text {:font-size fs :font-weight :bold :color (ui/alpha (:on-primary theme) 0.5)} typed))
       (ui/text {:font-size fs :font-weight :bold :color (:on-primary theme)} (subs label (count typed)))))))

(def window-list-rows
  "How many of the listed targets show at once; typing a label's first key
  narrows the list to the rest."
  22)

(defn window-list
  "The targets with no place on screen (T273: Rex tabs and panes, Tern's
  windows and buffers, bbh's views), each a row of label, app and title."
  [listed typed]
  (when (seq listed)
    (ui/column (merge (card-style 0.9) {:width 760 :padding [10 14] :gap 2 :occlude true :shadow :lg})
      (for [{:keys [label app title]} (take window-list-rows listed)]
        (ui/row {:key label :height 26 :gap 12 :padding [0 6] :radius (* 6 1.3)
                 :hover {:bg (ui/alpha (:surface-variant theme) 0.8)}
                 :on-click #(close-window-hints! label)}
          (ui/row {:width 44}
            (when (seq typed) (ui/text {:font-size 16 :font-weight :bold :color (:on-surface-variant theme)} typed))
            (ui/text {:font-size 16 :font-weight :bold :color (:primary theme)} (subs label (count typed))))
          (ui/text {:width 56 :font-size 12 :color (:on-surface-variant theme)} app)
          (ui/text {:grow true :line-clamp 1 :font-size 14} title)))
      (when (< window-list-rows (count listed))
        (ui/text {:font-size 12 :color (:on-surface-variant theme)}
                 (str (- (count listed) window-list-rows) " more: type a label's first key"))))))

(defn window-hints-panel []
  (when-let [{:keys [targets typed style]} @window-hints]
    (ui/layer {:id :window-hints
               :layer :overlay
               :anchor #{:top :bottom :left :right}
               :keyboard :exclusive
               :exclusive-zone -1
               :scale 1
               :on-key window-hints-key
               :align :center
               :justify :end
               :padding [0 0 24 0]}
      (dismiss-backdrop close-window-hints!)
      (window-list (filter #(and (nil? (:x %)) (str/starts-with? (:label %) typed)) targets) typed)
      (for [{:keys [label x y w h] :as t} targets
            :when (and x (str/starts-with? label typed))]
        (if (= :token style)
          (token-hint t typed)
          (ui/column {:key label :position :absolute :left x :top y :width w :height h
                      :align :center :justify :center
                      :border 2 :border-color (:primary theme) :radius radius
                      :bg (ui/alpha (:surface theme) 0.25)
                      :on-click #(close-window-hints! label)}
           (ui/row (merge (card-style 0.9) {:padding [6 16] :shadow :lg})
             (when (seq typed)
               (ui/text {:font-size 40 :font-weight :bold :color (:on-surface-variant theme)} typed))
             (ui/text {:font-size 40 :font-weight :bold :color (:primary theme)} (subs label (count typed))))))))))

(defn shell []
  [(wallpaper)
   (notification-stack)
   (osd-popup)
   (launcher-panel)
   (leader-panel)
   (window-hints-panel)])

(dusk/shell! #'shell)

;; hyprkan's focus-to-kanata layer, keyleader's which-key panel and the
;; Cmd+Space launcher run in this process; desktop/bin/palette asks for :palette-open.
(classpath/add-classpath (str (fs/normalize (fs/path (fs/parent (fs/real-path *file*)) ".." ".." "lib"))))
(require 'dusk.session)
(dusk.session/follow! #(show-leader-hint! %))
(dusk/on-request :palette-open
  (fn [_ respond]
    (dusk.session/open-launcher!)
    (respond true)))
