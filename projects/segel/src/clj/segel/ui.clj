(ns segel.ui
  "Built-in Dusk replacement rendered directly by segel's GPU SDF + FreeType pass.

  Covers every visual surface Dusk + Hyprland groupbar draw:
    1. Tab group bars: glass pills like the panes, the active one tinted brighter
    2. Notification toasts (top-right stack, max 5, critical error border)
    3. OSD popup (volume / mic / brightness progress pill, bottom centre)
    4. Command Palette / Launcher (Cmd+Space) & Clipboard FTS5 picker (Cmd+Ctrl+V)
    5. Which-Key Leader Hint panel (Alt+Space ...)
    6. Window & Token Hints (Cmd+F / Cmd+Y)
    7. The HUD: a glass panel of sections a feed pushes (segel.main/open-hud!)

  Every colour, size, radius, padding and alpha comes from the design
  tokens (default-tokens, which a config replaces with set-tokens!), named
  by role: no surface has numbers of its own."
  (:require [clojure.string :as str]))

(def default-tokens
  "The look's design tokens, by role (Catppuccin Mocha, JetBrains Mono).
  A config passes its own to set-tokens!; keys it leaves out keep these."
  {:color {:bg "#1e1e2e" :bg-deep "#11111b" :raised "#313244" :outline "#45475a"
           :text "#cdd6f4" :text-dim "#a6adc8" :text-faint "#6c7086"
           :accent "#cba6f7" :current "#89b4fa"
           :danger "#f38ba8" :warn "#f9e2af" :ok "#a6e3a1"}
   :font {:size {:xs 11 :sm 12.5 :md 14 :lg 18 :display 36}}
   :space {:1 2 :2 4 :3 6 :4 8 :6 12 :8 16 :tab 6 :card 12 :overlay 12}
   :radius {:lg 11 :md 7 :sm 4}
   :glass {:pane {:alpha 0.55 :bezel 24 :refraction 11 :sharp 0.6 :tint-alpha 0.12 :levels 2}
           :card {:alpha 0.85} :solid {:alpha 0.95} :wash {:alpha 0.25} :tint {:alpha 0.16}
           :lens {:popup {:bezel 28 :tint-alpha 0.2}
                  :pill {:bezel 6 :refraction 2 :sharp 0}}}
   :border {:card 1 :focus 2}})

(defn- deep-merge [a b]
  (if (and (map? a) (map? b)) (merge-with deep-merge a b) b))

(defonce ^:private tokens* (atom default-tokens))

(defn set-tokens!
  "Use the design tokens M (the shape of default-tokens, as in
  ~/.config/design/tokens.edn) over the defaults; nil restores them. The next
  scene sync draws with them."
  [m]
  (reset! tokens* (deep-merge default-tokens (or m {}))))

(defn tokens [] @tokens*)

(defn- tok [& path] (get-in @tokens* path))
(defn- color [role] (tok :color role))
(defn- size [step] (tok :font :size step))
(defn- space [step] (tok :space step))
(defn- rad [step] (tok :radius step))
(defn- alpha [material] (tok :glass material :alpha))

(defn hex-alpha
  "Append 2-digit hex alpha (0.0..1.0) to a #RRGGBB (or #RRGGBBAA) string."
  [hex a]
  (let [h (if (str/starts-with? hex "#") (subs hex 1) hex)
        rgb (if (= 8 (count h)) (subs h 0 6) h)
        byte-v (max 0 (min 255 (long (Math/round (* 255.0 (double a))))))]
    (format "#%s%02x" rgb byte-v)))

(defn subsequence? [item query]
  (loop [cs (seq query) from 0]
    (if-not cs
      true
      (when-let [i (str/index-of item (first cs) from)]
        (recur (next cs) (inc i))))))

(defn score-entry [{:keys [label keys shortcut]} query]
  (let [q (str/trim (or query ""))
        lq (str/lower-case q)
        ll (str/lower-case (or label ""))]
    (cond
      (str/blank? q) 0
      (and shortcut (= shortcut (str/replace q " " ""))) 4
      (str/starts-with? ll lq) 3
      (str/includes? ll lq) 2
      (subsequence? ll lq) 1
      (and keys (str/includes? (str/lower-case keys) lq)) 0.5
      :else nil)))

(defn rank-entries [items query]
  (if (str/blank? query)
    (vec (map-indexed (fn [i it] (assoc it :idx i)) items))
    (->> items
         (keep-indexed (fn [i it]
                         (when-let [s (score-entry it query)]
                           [s i it])))
         (sort-by (fn [[s i]] [(- s) i]))
         (mapv (fn [[_ i it]] (assoc it :idx i))))))

(defn refresh-launcher
  "LAUNCHER with ITEMS in place of its own: the query stays, and so does the
  selection, on the entry with the same :value while one still matches."
  [{:keys [query matches selected] :as launcher} items]
  (let [items (vec items)
        matches' (rank-entries items query)
        picked (:value (get matches selected))
        same (when (some? picked)
               (first (keep-indexed (fn [i m] (when (= picked (:value m)) i)) matches')))]
    (assoc launcher :items items :matches matches'
           :selected (or same (max 0 (min selected (dec (count matches'))))))))

(def click-band-size
  "How many targets one click band holds."
  10000)

(def ^:private click-bands
  "The first click id of every clickable surface's band. The bases follow from
  the order, so two bands can't overlap. Band 0 stays free: Zig reads click id
  0 as 'not clickable', and the greeter uses 1 to 4."
  (into {} (map-indexed (fn [i band] [band (* click-band-size (inc i))]))
        [:pane :notification :choice :window :hint :hud-key :chrome-tab]))

(defn click-id
  "The click id of target n (a pane, window or notification id, or an index)
  in band. Nil, which draws the node unclickable, when n is outside the band:
  its sum would be another surface's id."
  [band n]
  (when (and (int? n) (< -1 n click-band-size))
    (+ (click-bands band) n)))

(defn click-target
  "[band n] for a click id that click-id made, else nil."
  [id]
  (some (fn [[band base]]
          (when (< (dec base) id (+ base click-band-size))
            [band (- id base)]))
        click-bands))

(def tab-gap
  "Logical px between two tab pills (the :tab space token's default; the
  layout keeps the same distance above the window)."
  6)

(defn- tab-bars-nodes
  "Each tab bar as a row of glass pills (T440): every tab keeps a subtle glass
  pill on the cached wallpaper blur, and the active indicator (:anim-id 1 + bar-idx)
  glides smoothly on top of the pills so inactive pills never obscure it and
  closing or switching tabs never pops a pill in or out."
  [tab-bars windows]
  (map-indexed
   (fn [bar-idx {:keys [x y w h members active]}]
     (let [n (max 1 (count members))
           gap (space :tab)
           pill-w (max 20 (/ (double (- w (* gap (dec n)))) n))
           act-idx (or (first (keep-indexed (fn [i m] (when (= m active) i)) members)) 0)
           act-left (* act-idx (+ pill-w gap))
           glass {:blur (tok :glass :lens :pill) :backdrop :wallpaper}
           indicator (merge glass
                            {:kind :box
                             :position :absolute
                             :left act-left :top 0 :width pill-w :height h
                             :radius (/ h 2.0)
                             :bg (hex-alpha (color :current) (alpha :card))
                             :anim-id (+ 1 bar-idx)})
           pills (for [mid members
                       :let [act? (= mid active)
                             win (get windows mid)
                             title (let [t (or (:title win) (:class win) (str "tab " mid))]
                                     (if (str/blank? t) (str "pane " mid) t))]]
                   (merge glass
                          {:kind :row
                           :width pill-w :height h :padding [0 (quot h 2)] :radius (/ h 2.0) :align :center :justify :center
                           :bg (hex-alpha (color :bg) (alpha :wash))
                           :click-id (click-id :pane mid)
                           :anim-id (+ 100 mid)
                           :children [{:kind :text
                                       :text title
                                       :font-size (size :xs)
                                       :bold true
                                       :color (if act? (color :bg-deep) (color :text))}]}))]
       {:kind :row
        :position :absolute
        :left x :top y :width w :height h :gap gap
        :children (conj (vec pills) indicator)}))
   tab-bars))

(defn- card
  "A card on glass: the large radius, a 1 px outline and the card material
  (MATERIAL :solid for what must be read at once)."
  ([m] (card m :card))
  ([m material]
   (merge {:radius (rad :lg) :border (tok :border :card) :blur true
           :bg (hex-alpha (color :bg) (alpha material))
           :border-color (color :outline)}
          m)))

(defn- picker-card
  "A picker on the Cmd+I popup's glass: the :popup lens under the panes'
  alpha. That popup is a window, whose only edge is the glass rim, so a
  picker has no outline or shadow either."
  [m]
  (card (assoc m :blur (tok :glass :lens :popup) :border 0) :pane))

(def notification-width 360)

(defn- notifications-node [notifs vw top]
  (when (seq notifs)
    {:kind :column
     :position :absolute
     :left (- vw notification-width (space :overlay)) :top top
     :width notification-width :gap (space :4)
     :children
     (vec
      (for [{:keys [id summary body urgency action-key action-label action-cmd]} (take 5 notifs)
            :let [sum-lines (when-not (str/blank? summary) (str/split-lines summary))
                  body-lines (when-not (str/blank? body) (str/split-lines body))
                  actionable? (or (not (str/blank? action-cmd)) (not (str/blank? action-key)))
                  action-hint (when actionable?
                                (str "▸ " (if-not (str/blank? action-label) action-label "Open")
                                     "  ·  right-click to dismiss"))
                  line-nodes
                  (vec
                   (concat
                    (map-indexed
                     (fn [i line]
                       (let [title? (and (zero? i) (or (seq body-lines) (= 1 (count sum-lines))))]
                         {:kind :text
                          :width :full
                          :text line
                          :font-size (if title? (size :md) (size :sm))
                          :bold (boolean title?)
                          :color (color :text)}))
                     sum-lines)
                    (for [line body-lines]
                      {:kind :text :width :full :text line :font-size (size :sm) :color (color :text-dim)})
                    (when action-hint
                      [{:kind :text :width :full :text action-hint :font-size (size :xs) :bold true :color (color :accent)}])))]]
        (card {:kind :column
               :width :full :padding (space :card) :gap (space :2) :shadow :md
               :border-color (if (= urgency 2) (color :danger) (color :outline))
               :click-id (click-id :notification id)
               :children line-nodes})))}))

(def banner-height
  "The config-error banner's logical height: one line of :sm text in its padding."
  36)

(def osd-size
  "The OSD pill's logical width and height."
  [270 46])

(def osd-icon-size
  "The OSD icon's logical width and height: every icon draws in this box."
  [23 20])

(defn- mix
  "Opaque #RRGGBB T of the way from hex A to hex B (overlapping dots of a
  translucent colour would show their seams)."
  [a b t]
  (let [ch (fn [h i] (Integer/parseInt (subs (str/replace h "#" "") i (+ i 2)) 16))]
    (apply str "#" (for [i [0 2 4]]
                      (format "%02x" (Math/round (+ (* (- 1.0 t) (ch a i)) (* t (ch b i)))))))))

(defn- dot
  "An absolutely placed rounded rect at X Y, W by H, filled with FILL: the
  OSD icons' only primitive. Radius R defaults to fully round."
  ([x y w h fill] (dot x y w h fill (/ (min w h) 2.0)))
  ([x y w h fill r]
   {:kind :box :position :absolute :left x :top y :width w :height h :radius r :bg fill}))

(defn- stroke
  "A round-capped line W wide from [X0 Y0] to [X1 Y1]: dots close enough to
  read as one stroke."
  [[x0 y0] [x1 y1] w fill]
  (let [n (max 1 (long (Math/ceil (/ (Math/sqrt (+ (Math/pow (- x1 x0) 2) (Math/pow (- y1 y0) 2))) (/ w 6.0)))))]
    (for [i (range (inc n)) :let [t (/ i (double n))]]
      (dot (- (+ x0 (* t (- x1 x0))) (/ w 2.0)) (- (+ y0 (* t (- y1 y0))) (/ w 2.0)) w w fill))))

(defn- arc
  "A round-capped arc W wide about [CX CY] at radius R from angle A0 to A1
  (radians, 0 pointing right)."
  [[cx cy] r a0 a1 w fill]
  (let [n (max 1 (long (Math/ceil (/ (* r (- a1 a0)) (/ w 6.0)))))]
    (for [i (range (inc n)) :let [a (+ a0 (* (- a1 a0) (/ i (double n))))]]
      (dot (- (+ cx (* r (Math/cos a))) (/ w 2.0)) (- (+ cy (* r (Math/sin a))) (/ w 2.0)) w w fill))))

(defn osd-icon
  "Nodes for the OSD icon ICON (segel.levels/volume-icon or brightness-icon),
  drawn in the accent from rounded rects so every level has one stroke
  weight and box at any font: a speaker whose three waves light with the
  level (a dimmed speaker and a cross when muted), or a sun whose rays
  grow from dots to strokes. Any other label (a string from an older config)
  is text."
  [icon]
  (let [[w h] osd-icon-size
        on (color :accent)
        off (mix (color :accent) (color :bg) 0.6)
        sw 2.2
        cy (/ h 2.0)
        box (fn [children] {:kind :box :width w :height h :children (vec children)})]
    (case icon
      (:volume-muted :volume-low :volume-medium :volume-high)
      (let [lit ({:volume-muted 0 :volume-low 1 :volume-medium 2 :volume-high 3} icon)
            body (if (zero? lit) (color :text-dim) on)
            cone (for [x (range 4 9.01 0.5)
                       :let [half (+ 3 (* 5 (/ (- x 4) 5.0)))]]
                   (dot x (- cy half) 1 (* 2 half) body 0.5))]
        (box (concat [(dot 0.5 (- cy 3) 5 6 body 1.5)]
                     cone
                     (if (zero? lit)
                       (concat (stroke [14 (- cy 3.5)] [20.5 (+ cy 3.5)] sw body)
                               (stroke [14 (+ cy 3.5)] [20.5 (- cy 3.5)] sw body))
                       (mapcat (fn [i r] (arc [8 cy] r (- (/ Math/PI 4)) (/ Math/PI 4) sw (if (< i lit) on off)))
                               (range 3) [6 9.5 13])))))
      (:brightness-low :brightness-high)
      (let [high? (= icon :brightness-high)
            c [(/ w 2.0) cy]
            core 7]
        (box (concat [(dot (- (first c) (/ core 2.0)) (- cy (/ core 2.0)) core core on)]
                     (mapcat (fn [k]
                               (let [a (* k (/ Math/PI 4))
                                     at (fn [r] [(+ (first c) (* r (Math/cos a))) (+ cy (* r (Math/sin a)))])]
                                 (if high?
                                   (stroke (at 6.5) (at 9) sw on)
                                   (stroke (at 7.5) (at 7.5) sw on))))
                             (range 8)))))
      {:kind :text :text (str icon) :width 42 :font-size (size :sm) :bold true :color on})))

(defn- osd-node
  "The volume or brightness pill, at the bottom centre: clear of the
  notifications in the top-right corner and of the tab bars along the top.
  While the palette or the leader card has the bottom centre (BOTTOM-BUSY?),
  it goes to the top centre, under the config-error banner when one shows
  (BANNER?), unless the output is too narrow to keep it beside the
  notifications."
  [osd vw vh top banner? bottom-busy?]
  (when-let [{:keys [label percent muted?]} osd]
    (let [pct (long (min 100 (max 0 (or percent 0))))
          [w h] osd-size
          edge (space :overlay)
          left (quot (- vw w) 2)
          beside? (<= (+ left w edge) (- vw notification-width edge))
          top (if (and bottom-busy? beside?)
                (if banner? (max top (+ edge banner-height (space :4))) top)
                (- vh h (* 2 edge)))]
      (card {:kind :row
             :width w :height h :padding [0 (space :card)] :gap (space :card)
             :align :center :shadow :md
             :position :absolute
             :left left :top top
             :children
             [(osd-icon (or label :volume-high))
              {:kind :progress :grow true :height 6
               :value (if muted? 0.0 (/ (double pct) 100.0))
               :fill (color :accent) :track (color :raised)}
              {:kind :text :text (if muted? "Off" (str pct "%")) :width 38 :font-size (size :sm) :color (color :text)}]}))))

(defn- secret-dots
  "A dot per character of S, at most 24, so a long secret stays in the field."
  [s]
  (apply str (repeat (min (count s) 24) "●")))

(defn- launcher-node [launcher vw vh]
  (when-let [{:keys [query matches selected prompt free secret]} launcher]
    (let [visible (if (seq matches)
                    (let [start (min (max 0 (- (count matches) 8)) (max 0 (- selected 7)))]
                      (map-indexed (fn [i m] [(+ start i) m])
                                   (subvec matches start (min (count matches) (+ start 8)))))
                    [])
          card-w 760
          left (quot (- vw card-w) 2)
          ;; Anchor by the tallest card so the input stays put while matches change.
          top (max 24 (- vh (+ 78 (* 34 8)) 24))]
      (picker-card
       {:kind :column
        :position :absolute
        :left left :top top :width card-w :padding (space :card) :gap (space :3)
        :children
        (into
         [{:kind :input
           :width :full :height 32 :padding [0 (space :card)] :radius (rad :md)
           :bg (hex-alpha (color :raised) (alpha :pane))
           :text (if (str/blank? query) (or prompt "Search...")
                     (if secret (str (or prompt "Password") ": " (secret-dots query) "_") (str query "_")))
           :font-size (size :md)
           :color (if (str/blank? query) (color :text-dim) (color :text))}]
         (for [[i {:keys [label keys source]}] visible
               :let [chosen? (= i selected)
                     fg (if chosen? (color :bg-deep) (color :text))
                     dim (if chosen? (color :bg-deep) (color :text-dim))]]
           {:kind :row
            :width :full :height 28 :padding [0 (space :card)] :gap (space :card) :radius (rad :md) :align :center
            :bg (if chosen? (color :accent) "#00000000")
            :click-id (click-id :choice i)
            :children (vec (keep identity
                                 [{:kind :text :grow true :text (or label "") :font-size (size :sm) :color fg}
                                  (when keys {:kind :text :width 110 :text keys :font-size (size :xs) :color dim})
                                  (when source {:kind :text :width 64 :text source :font-size (size :xs) :color dim})]))}))}))))

(defn- leader-panel-node [leader-info vw vh]
  (when-let [{:keys [title rows]} leader-info]
    (when (seq rows)
      (let [card-w 420
            card-h (+ 58 (* 24 (count rows)))
            left (quot (- vw card-w) 2)
            top (max 24 (- vh card-h 24))]
        (picker-card
         {:kind :column
          :position :absolute
          :left left :top top :width card-w :padding (space :card) :gap (space :2)
          :children
          (-> [{:kind :text :text (or title "Leader") :font-size (size :sm) :bold true :color (color :text-dim)}]
              (into (for [[k label] rows]
                      {:kind :row :height 22 :gap (space :card) :align :center
                       :children [{:kind :text :width 44 :text k :font-size (size :sm) :bold true :color (color :accent)}
                                  {:kind :text :text label :font-size (size :sm) :color (color :text)}]}))
              (conj {:kind :text :text "Esc  Cancel" :font-size (size :xs) :color (color :text-dim)}))})))))

(def hud-width
  "The System HUD panel's logical width."
  640)

(defn- hud-height
  "About how tall the HUD panel draws HUD, for centring it: the header, each
  section's title and rows, the keys line and the gaps and padding between."
  [{:keys [sections keys]}]
  (+ (* 2 (space :overlay)) 26
     (reduce + (for [{:keys [rows]} sections] (+ (space :6) 18 (* 22 (count rows)))))
     (if (seq keys) (+ (space :6) 24) 0)))

(defn- tone-color [tone fallback]
  (if (#{:ok :warn :danger} tone) (color tone) fallback))

(defn- hud-row [{:keys [label value meter tone note]}]
  {:kind :row :width :full :height 22 :gap (space :card) :align :center
   :children
   [{:kind :text :width 110 :text (str label) :font-size (size :sm) :color (color :text-dim)}
    {:kind :text :grow true :text (str value) :font-size (size :sm) :bold (boolean tone)
     :color (tone-color tone (color :text))}
    (if meter
      {:kind :progress :width 100 :height 6
       :value (max 0.0 (min 1.0 (double meter)))
       :fill (tone-color tone (color :accent)) :track (hex-alpha (color :outline) (alpha :card))}
      {:kind :box :width 100 :height 6})
    {:kind :text :width 170 :text (str note) :font-size (size :xs) :color (color :text-dim)}]})

(defn- key-chip [[k label]]
  {:kind :row :height 24 :gap (space :3) :align :center
   :children [{:kind :row :height 20 :padding [0 (space :4)] :radius 10.0 :align :center :justify :center
               :blur (tok :glass :lens :pill) :bg (hex-alpha (color :raised) (alpha :card))
               :children [{:kind :text :text (str k) :font-size (size :xs) :bold true :color (color :accent)}]}
              {:kind :text :text (str label) :font-size (size :xs) :color (color :text-dim)}]})

(defn hud-node
  "The System HUD (T462): one Liquid Glass panel in the middle of the
  screen, on the panes' glass and rim at the :pane alpha as the greeter's
  panel is, holding HUD's sections of rows (label, value in its :tone's
  colour, an optional meter and note) and a line of key chips. Its data is
  whatever the HUD's feed pushed; segel.main keeps it."
  [hud vw vh]
  (when-let [{:keys [title note sections keys]} hud]
    (let [w (min hud-width (- vw (* 2 (space :overlay))))
          h (hud-height hud)]
      {:kind :column
       :position :absolute
       :left (quot (- vw w) 2) :top (max (space :overlay) (quot (- vh h) 2))
       :width w :padding (space :overlay) :gap (space :6)
       :radius (* 2 (rad :lg)) :blur true :shadow :lg
       :bg (hex-alpha (color :bg) (alpha :pane))
       :border (tok :border :card) :border-color (hex-alpha (color :outline) 0.6)
       :children
       (-> [{:kind :row :width :full :height 26 :align :center :gap (space :card)
             :children [{:kind :text :grow true :text (or title "System") :font-size (size :lg) :bold true :color (color :text)}
                        {:kind :text :text (str note) :font-size (size :xs) :color (color :text-dim)}]}]
           (into (for [{:keys [title rows]} sections]
                   {:kind :column :width :full :gap 0
                    :children (into [{:kind :text :height 18 :text (str title) :font-size (size :xs) :bold true :color (color :accent)}]
                                    (map hud-row rows))}))
           (cond-> (seq keys)
             (conj {:kind :row :width :full :height 24 :gap (space :8) :align :center
                    :children (vec (map-indexed (fn [i k] (assoc (key-chip k) :click-id (click-id :hud-key i))) keys))})))})))

(def viewer-keys
  [["+ -" "zoom"] ["0" "fit"] ["1" "100%"] ["h j k l" "pan"]
   ["n p" "next, previous"] ["r" "reload"] ["Esc" "close"]])

(defn viewer-size
  "The logical size of the image viewer's card on a VW by VH output, and of
  the box its image fits: :image, which segel.main also zooms and pans in."
  [[vw vh]]
  (let [pad (space :overlay)
        w (quot (* 88 vw) 100)
        h (quot (* 88 vh) 100)]
    {:card [w h]
     :image [(max 1 (- w (* 2 pad))) (max 1 (- h (* 2 pad) 26 24 (* 2 (space :6))))]}))

(defn viewer-node
  "The image viewer VIEWER on glass, as segel.main keeps it. Zig draws the
  image it holds in the :viewer box."
  [viewer vw vh]
  (when-let [{:keys [paths index title image error percent]} viewer]
    (let [{[w h] :card [iw ih] :image} (viewer-size [vw vh])
          note (str/join "   " (keep identity
                                     [(when image (str (:w image) "×" (:h image)))
                                      (when percent (str percent "%"))
                                      (str (inc index) "/" (count paths))]))]
      {:kind :column
       :position :absolute
       :left (quot (- vw w) 2) :top (quot (- vh h) 2)
       :width w :height h :padding (space :overlay) :gap (space :6)
       :radius (* 2 (rad :lg)) :blur true :shadow :lg
       :bg (hex-alpha (color :bg) (alpha :pane))
       :border (tok :border :card) :border-color (hex-alpha (color :outline) 0.6)
       :children
       [{:kind :row :width :full :height 26 :align :center :gap (space :card)
         :children [{:kind :text :grow true :text (or title (last (str/split (nth paths index) #"/")))
                     :font-size (size :lg) :bold true :color (color :text)}
                    {:kind :text :text note :font-size (size :xs) :color (color :text-dim)}]}
        (if error
          {:kind :column :width iw :height ih :align :center :justify :center
           :children [{:kind :text :text (str "Cannot show this image: " error) :font-size (size :md) :color (color :danger)}]}
          {:kind :box :width iw :height ih :viewer true})
        {:kind :row :width :full :height 24 :gap (space :8) :align :center
         :children (mapv key-chip viewer-keys)}]})))

(defn token-hint-nodes
  "Tiny fingers' look for one token at X Y (its first cell) of W by H, CW a
  cell's width, all logical: a faint wash of the accent over the token, and
  over its first cells a chip of the accent as many cells wide as LABEL has
  letters, in the terminal's own size (JetBrains Mono's advance is 0.6 em),
  as tmux-fingers and Vimium label in place. The letters already TYPED dim."
  [idx {:keys [label x y w h cw]} typed]
  (let [cw (double (or cw 8.4))
        h (or h 18)
        n (count label)
        k (min (count typed) n)]
    [{:kind :box :position :absolute :left x :top y :width (max (or w 0) (* n cw)) :height h
      :radius (rad :sm) :bg (hex-alpha (color :accent) (alpha :tint))}
     {:kind :row :position :absolute
      :left x :top y :width (long (Math/ceil (* n cw))) :height h :align :center
      :radius (rad :sm) :bg (hex-alpha (color :accent) (alpha :solid))
      :click-id (click-id :hint idx)
      :children (vec (keep identity
                           [(when (pos? k)
                              {:kind :text :text (subs label 0 k) :font-size (/ cw 0.6) :bold true
                               :color (hex-alpha (color :bg-deep) 0.45)})
                            {:kind :text :text (subs label k) :font-size (/ cw 0.6) :bold true
                             :color (color :bg-deep)}]))}]))

(defn- winhints-nodes [hints]
  (when-let [{:keys [targets typed style]} hints]
    (mapcat
     (fn [idx {:keys [label x y w h id] :as t}]
       (if (= :token style)
         (token-hint-nodes idx t typed)
         [{:kind :column
           :position :absolute
           :left x :top y :width w :height h :align :center :justify :center
           :radius (rad :lg) :border (tok :border :focus) :border-color (color :accent)
           :bg (hex-alpha (color :bg) (alpha :wash))
           :click-id (if id (click-id :window id) (click-id :hint idx))
           :children
           [(card {:kind :row :padding [(space :4) (space :8)] :shadow :lg :blur false
                   :children [{:kind :text :text label :font-size (size :display) :bold true :color (color :accent)}]}
                  :solid)]}]))
     (range)
     (filter (fn [{:keys [label x]}] (and x (str/starts-with? label typed))) targets))))

(defn- error-banner-node [err-msg vw]
  (when (and err-msg (not (str/blank? err-msg)))
    (card {:kind :row
           :position :absolute
           :left (quot (- vw 680) 2) :top (space :overlay) :width 680 :height banner-height
           :padding [0 (space :card)] :align :center
           :blur false :border-color (color :danger)
           :children [{:kind :text :text (str "segel config error: " err-msg) :font-size (size :sm) :bold true :color (color :danger)}]}
          :solid)))

(defn- top-clear
  "Where an overlay spanning X0..X1 along the top of the screen starts: the
  overlay edge, or under the tab bars there, so it covers no tab's label."
  [tab-bars x0 x1]
  (reduce max (space :overlay)
          (for [{:keys [x y w h]} tab-bars
                :when (and (< y (* 4 (space :overlay))) (< x x1) (< x0 (+ x w)))]
            (+ y h (space :4)))))

(defn- tab-monogram [tab]
  (let [raw (or (not-empty (:host tab))
                (not-empty (:title tab))
                "•")
        ch (str/upper-case (subs (str/replace raw #"^www\." "") 0 1))]
    (if (str/blank? ch) "•" ch)))

(defn- chrome-rail-window
  "Up to MAX-TABS of TABS as [index tab], in order. The pinned ones, which
  Chrome keeps first, stay put and the rest slide around the active tab; when
  the pinned ones leave no room for that, they slide too."
  [tabs max-tabs]
  (let [indexed (vec (map-indexed vector tabs))
        n (count indexed)]
    (if (<= n max-tabs)
      indexed
      (let [pins (count (take-while :pinned tabs))
            head (if (< pins max-tabs) pins 0)
            room (- max-tabs head)
            act (or (first (keep-indexed (fn [i t] (when (:active t) i)) tabs)) 0)
            start (max head (min (- n room) (- act (quot room 2))))]
        (into (subvec indexed 0 head) (subvec indexed start (+ start room)))))))

(defn chrome-rail-nodes
  "The tabs of a chromeless Chrome window as a column of round Liquid Glass
  buttons, icon only, straight on the wallpaper: no panel behind them and no
  new-tab button (Ctrl+T and the palette open tabs). The active tab's button is
  the sliding indicator, as in tab-bars-nodes. When they do not all fit, the
  shown ones slide so the active tab is among them."
  [chrome-rails chrome-tabs]
  (let [tabs (vec (:tabs chrome-tabs))
        both-kinds? (and (some :pinned tabs) (some (complement :pinned) tabs))]
    (for [{:keys [x y w h]} chrome-rails
          :let [pad 5
                gap 5
                item-sz (max 20 (- w (* 2 pad)))
                step (+ item-sz gap)
                sep-h (if both-kinds? 7 0)
                max-tabs (max 1 (quot (- (+ h gap) sep-h) step))
                vis (chrome-rail-window tabs max-tabs)
                n-pinned (count (take-while (comp :pinned second) vis))
                show-sep? (and (pos? n-pinned) (< n-pinned (count vis)))
                y-of (fn [i] (+ (* i step) (if (and show-sep? (>= i n-pinned)) sep-h 0)))
                button (fn [i m]
                         (merge {:position :absolute
                                 :left pad :top (y-of i)
                                 :width item-sz :height item-sz
                                 :radius (/ item-sz 2.0)}
                                m))
                glass {:blur (tok :glass :lens :pill) :backdrop :wallpaper}
                act-vis-idx (first (keep-indexed (fn [i [_ t]] (when (:active t) i)) vis))
                indicator (when act-vis-idx
                            (button act-vis-idx
                                    (merge glass
                                           {:kind :box
                                            :bg (hex-alpha (mix (color :current) (color :text-faint) 0.35) (alpha :card))
                                            :anim-id 9001})))
                divider (when show-sep?
                          {:kind :box
                           :position :absolute
                           :left (+ pad 4)
                           :top (+ (* n-pinned step) (quot (- sep-h gap) 2))
                           :width (max 6 (- item-sz 8)) :height 1
                           :radius 0.5
                           :bg (hex-alpha (color :text) 0.35)})
                tab-nodes (map-indexed
                           (fn [i [orig-idx t]]
                             (let [ic (:icon t)
                                   act? (:active t)
                                   dim? (:discarded t)]
                               (cond-> (button i {:kind :row
                                                  :align :center :justify :center
                                                  :bg (if act? "#00000000" (hex-alpha (color :text) (alpha :tint)))
                                                  :click-id (click-id :chrome-tab orig-idx)})
                                 (not act?) (merge glass)
                                 (and ic (pos? ic)) (assoc :icon ic)
                                 (not (and ic (pos? ic)))
                                 (assoc :children [{:kind :text
                                                    :text (tab-monogram t)
                                                    :font-size (size :sm)
                                                    :bold true
                                                    :color (cond
                                                             act? (color :bg-deep)
                                                             dim? (color :text-dim)
                                                             :else (color :text))}])
                                 (:audible t)
                                 (update :children (fnil conj [])
                                         {:kind :box :position :absolute
                                          :left (- item-sz 7) :top 3 :width 4 :height 4
                                          :radius 2 :bg (color :ok)}))))
                           vis)]]
      {:kind :box
       :position :absolute
       :left x :top y :width w :height h
       :children (vec (concat (keep identity [indicator divider]) tab-nodes))})))

(defn- region-picker-nodes
  "Interactive region selection overlay (replaces slurp/quiet-hover).
  Before a drag starts, draws one flat dimmed wash (#00000066) with no hover box.
  During a drag, cuts out the selected rectangle with four dim strips and a 2px
  accent border."
  [picker [vw vh]]
  (when picker
    (let [{:keys [dragging? start current]} picker
          wash "#00000066"
          sel (when (and dragging? start current)
                (let [[x0 y0] start
                      [x1 y1] current
                      rx (max 0 (min vw (min x0 x1)))
                      ry (max 0 (min vh (min y0 y1)))
                      rx2 (max 0 (min vw (max x0 x1)))
                      ry2 (max 0 (min vh (max y0 y1)))
                      rw (- rx2 rx)
                      rh (- ry2 ry)]
                  (when (and (> rw 2) (> rh 2))
                    {:x rx :y ry :w rw :h rh})))]
      (if-not sel
        [{:kind :box :position :absolute :left 0 :top 0 :width vw :height vh :bg wash}]
        (let [{:keys [x y w h]} sel
              x2 (+ x w)
              y2 (+ y h)]
          (vec
           (concat
            (when (pos? y)
              [{:kind :box :position :absolute :left 0 :top 0 :width vw :height y :bg wash}])
            (when (< y2 vh)
              [{:kind :box :position :absolute :left 0 :top y2 :width vw :height (- vh y2) :bg wash}])
            (when (pos? x)
              [{:kind :box :position :absolute :left 0 :top y :width x :height h :bg wash}])
            (when (< x2 vw)
              [{:kind :box :position :absolute :left x2 :top y :width (- vw x2) :height h :bg wash}])
            [{:kind :box :position :absolute :left x :top y :width w :height h
              :bg "#00000000" :border 2 :border-color (color :accent)}])))))))

(defn proofroom-glyph-node
  "Read-only passive-pull corner glyph for Proofroom (Stage 3).
  Returns nil when nothing awaits (so direct scanout stays engaged).
  Matches proofroom_safety.malm priority: frozen/fire > choice (amber) > ripe (neutral)."
  [glyph vw top-y]
  (when (map? glyph)
    (let [ripe (long (or (:ripe glyph) 0))
          choices (long (or (:choices glyph) 0))
          fire (long (or (:fire glyph) 0))
          frozen? (boolean (:frozen? glyph))]
      (when (or frozen? (pos? fire) (pos? choices) (pos? ripe))
        (let [[text fg border-c]
              (cond
                frozen? ["❄ FROZEN" (color :danger) (color :danger)]
                (pos? fire) [(str "! " fire) (color :danger) (color :danger)]
                (pos? choices) [(if (pos? ripe) (str "△ " choices " · ◆ " ripe) (str "△ " choices))
                                (color :warn) (color :warn)]
                :else [(str "◆ " ripe) (color :text) (color :outline)])
              pad-x (space :4)
              h 24
              w (max 52 (+ (* 2 pad-x) (long (* 8.2 (count text)))))
              x (max (space :overlay) (- vw w (space :overlay)))]
          {:kind :box
           :position :absolute
           :left x :top top-y :width w :height h
           :radius (rad :md)
           :bg (hex-alpha (color :bg) (alpha :card))
           :border (tok :border :card)
           :border-color border-c
           :glass (tok :glass :lens :pill)
           :children [{:kind :text
                       :position :absolute
                       :left pad-x :top 4 :width (- w (* 2 pad-x)) :height 16
                       :text text
                       :font-size (size :xs)
                       :bold true
                       :color fg}]})))))

(defn build-ui-tree
  "Assemble the single unified declarative UI tree for the current frame.
  Returns nil when no UI element is visible (so direct scanout can engage!)."
  [{:keys [tab-bars chrome-rails chrome-tabs windows notifications osd launcher leader-panel winhints region-picker error-msg hud viewer proofroom-glyph]} [vw vh]]
  (let [glyph-top (top-clear tab-bars (- vw 140 (space :overlay)) vw)
        glyph-el (proofroom-glyph-node proofroom-glyph vw glyph-top)
        notif-top (if glyph-el (+ glyph-top 30) (top-clear tab-bars (- vw notification-width (space :overlay)) vw))
        children (vec (concat
                       (tab-bars-nodes tab-bars windows)
                       (chrome-rail-nodes chrome-rails chrome-tabs)
                       (keep identity
                             [glyph-el
                              (notifications-node notifications vw notif-top)
                              (osd-node osd vw vh (top-clear tab-bars (quot (- vw (first osd-size)) 2) (quot (+ vw (first osd-size)) 2)) (not (str/blank? error-msg)) (boolean (or launcher (seq (:rows leader-panel)))))
                              (hud-node hud vw vh)
                              (viewer-node viewer vw vh)
                              (leader-panel-node leader-panel vw vh)
                              (launcher-node launcher vw vh)
                              (error-banner-node error-msg vw)])
                       (winhints-nodes winhints)
                       (region-picker-nodes region-picker [vw vh])))]
    (when (seq children)
      {:kind :box
       :width vw :height vh
       :children children})))
