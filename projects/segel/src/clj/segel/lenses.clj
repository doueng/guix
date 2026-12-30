(ns segel.lenses
  "Declarative Tier-A HUD lens builders for `segel.main/open-hud!` and direct
  `natives.zig:buildUiNode` glass panels.

  Renders:
    1. `malm-hole --edn` typed-hole closure (`Gamma`, `sigma`) and `:requires`/`:ensures` contracts.
    2. Compact `varv`/`facts` status tables (active threads, open asks, and runtime metrics).

  All emitted UI trees satisfy `projects/segel/src/limits.malm` (`ui-nodes-max = 1024`)
  and `projects/segel/src/bridge/natives.zig:buildUiNode` (`depth <= 24`, strict keyset,
  `:border`, `:border-color`, `:blur` GlassOverride map, and `:backdrop :wallpaper`)."
  (:require [clojure.string :as str]
            [segel.ui :as ui]))

;; Bounds mirrored from projects/segel/src/limits.malm:39 and natives.zig:1067
;; so builders truncate before Zig silently drops trailing nodes or deep subtrees.
(def ui-nodes-max 1024)
(def ui-max-depth 24)

(def allowed-node-kinds
  #{:column :row :box :text :progress :input})

(def allowed-aligns
  #{:start :center :end :right})

(def allowed-node-keys
  #{:kind :position :left :top :width :height :grow :padding :gap
    :align :justify :bg :border :border-color :radius :shadow :blur :backdrop
    :text :font-size :color :text-align :bold :value :fill :track
    :click-id :anim-id :icon :viewer :children})

(def allowed-glass-keys
  #{:refraction :bezel :sharp :highlight :tint :tint-alpha :tint-a :tint-r :tint-g :tint-b})

(def default-glass-override
  {:refraction 1.0
   :bezel 1.0
   :sharp 0.35
   :highlight 0.25
   :tint "#1e1e2e"
   :tint-alpha 0.85})

(def ^:private hex-color-re #"^#[0-9a-fA-F]{6}(?:[0-9a-fA-F]{2})?$")

(defn- tok [& path]
  (get-in (ui/tokens) path))

(defn- color [role]
  (or (tok :color role) "#cdd6f4"))

(defn- tone-color [tone]
  (case tone
    :ok (ui/hex-alpha (color :ok) 1.0)
    :warn (ui/hex-alpha (color :warn) 1.0)
    :danger (ui/hex-alpha (color :danger) 1.0)
    (ui/hex-alpha (color :text) 1.0)))

(defn- clip-text
  "Truncate S to MAX-LEN chars with an ellipsis so HUD rows stay single-line."
  [s max-len]
  (let [s (str/replace (str s) #"\s+" " ")]
    (if (<= (count s) max-len)
      s
      (str (subs s 0 (max 1 (dec max-len))) "…"))))

(defn- format-val [v max-len]
  (clip-text (if (string? v) v (pr-str v)) max-len))

(defn- clamp01 [x]
  (max 0.0 (min 1.0 (double x))))

(defn tree-stats
  "Count total nodes, maximum depth (root = 0), and UTF-8 EDN byte size of TREE."
  [tree]
  (let [nodes (atom 0)
        max-d (atom 0)]
    (letfn [(walk [n depth]
              (when (map? n)
                (swap! nodes inc)
                (swap! max-d max depth)
                (doseq [ch (:children n)]
                  (walk ch (inc depth)))))]
      (walk tree 0)
      {:node-count @nodes
       :max-depth @max-d
       :utf8-bytes (count (.getBytes (pr-str tree) "UTF-8"))})))

(defn validate-ui-tree
  "Validate declarative UI tree against `natives.zig:buildUiNode` and `limits.malm`.
  Returns {:valid? bool :node-count n :max-depth d :utf8-bytes b :errors [...]}."
  [tree]
  (let [errors (atom [])
        err! (fn [path msg] (swap! errors conj {:path path :message msg}))
        nodes (atom 0)
        max-d (atom 0)]
    (letfn [(check-color [path k v]
              (when (some? v)
                (when-not (and (string? v) (re-matches hex-color-re v))
                  (err! (conj path k) (str "invalid hex color: " (pr-str v))))))
            (walk [n depth path]
              (cond
                (nil? n) nil
                (not (map? n)) (err! path (str "node must be map, got " (type n)))
                :else
                (do
                  (swap! nodes inc)
                  (swap! max-d max depth)
                  (when (> depth ui-max-depth)
                    (err! path (str "depth " depth " exceeds limit " ui-max-depth)))
                  (doseq [k (keys n)]
                    (when-not (contains? allowed-node-keys k)
                      (err! (conj path k) (str "unknown buildUiNode key: " k))))
                  (when-let [k (:kind n)]
                    (when-not (contains? allowed-node-kinds k)
                      (err! (conj path :kind) (str "invalid node kind: " k))))
                  (doseq [ak [:align :justify :text-align]]
                    (when-let [av (get n ak)]
                      (when-not (or (contains? allowed-aligns av)
                                    (and (string? av) (contains? allowed-aligns (keyword av))))
                        (err! (conj path ak) (str "invalid align: " (pr-str av))))))
                  (doseq [ck [:bg :border-color :color :fill :track]]
                    (check-color path ck (get n ck)))
                  (when-let [bw (:border n)]
                    (when-not (and (number? bw) (not (neg? bw)))
                      (err! (conj path :border) (str "border must be non-negative number: " bw))))
                  (when-let [bl (:blur n)]
                    (cond
                      (boolean? bl) nil
                      (map? bl)
                      (doseq [[gk gv] bl]
                        (when-not (contains? allowed-glass-keys gk)
                          (err! (conj path :blur gk) (str "unknown GlassOverride key: " gk)))
                        (if (= gk :tint)
                          (check-color (conj path :blur) :tint gv)
                          (when-not (number? gv)
                            (err! (conj path :blur gk) (str "GlassOverride field must be number: " gv)))))
                      :else (err! (conj path :blur) (str "blur must be bool or GlassOverride map: " (pr-str bl)))))
                  (when-let [bd (:backdrop n)]
                    (when-not (= bd :wallpaper)
                      (err! (conj path :backdrop) (str "backdrop must be :wallpaper, got " (pr-str bd)))))
                  (when-let [cid (:click-id n)]
                    (when-not (and (int? cid) (not (neg? cid)))
                      (err! (conj path :click-id) (str "click-id must be non-negative int: " cid))))
                  (when (= :progress (:kind n))
                    (when-let [v (:value n)]
                      (when-not (and (number? v) (<= 0.0 (double v) 1.0))
                        (err! (conj path :value) (str "progress :value must be in [0,1]: " v)))))
                  (when-let [chs (:children n)]
                    (if-not (sequential? chs)
                      (err! (conj path :children) "children must be sequential")
                      (doseq [[i ch] (map-indexed vector chs)]
                        (walk ch (inc depth) (conj path :children i))))))))]
      (if (nil? tree)
        (err! [] "tree is nil")
        (walk tree 0 []))
      (when (> @nodes ui-nodes-max)
        (err! [] (str "node count " @nodes " exceeds ui-nodes-max " ui-nodes-max)))
      {:valid? (empty? @errors)
       :node-count @nodes
       :max-depth @max-d
       :utf8-bytes (count (.getBytes (pr-str tree) "UTF-8"))
       :errors @errors})))

(defn- bounded-rows
  "Keep at most MAX-ROWS entries, appending a summary row when truncated."
  [rows max-rows overflow-label]
  (let [v (vec rows)
        n (count v)]
    (if (<= n max-rows)
      v
      (conj (subvec v 0 (max 1 (dec max-rows)))
            {:label overflow-label
             :value (str "+" (- n (max 1 (dec max-rows))) " more")
             :tone :warn
             :note (str "of " n " total")}))))

(defn hole-hud-data
  "Build `segel.main/open-hud!` / `hud-update!` data from `malm-hole --edn` output.
  OPTS: {:max-bindings int :max-contracts int :keys [[k label]]}."
  ([hole-edn] (hole-hud-data hole-edn {}))
  ([hole-edn {:keys [max-bindings max-contracts keys]
              :or {max-bindings 10 max-contracts 6
                   keys [["R" "Refresh"] ["Esc" "Close"]]}}]
   (if-not (:ok hole-edn)
     {:title "Malm Hole · Error"
      :note (clip-text (or (:file hole-edn) "") 40)
      :sections [{:id :error
                  :title "Inspector Error"
                  :rows [{:label (name (or (:error hole-edn) :error))
                          :value (clip-text (or (:message hole-edn) "inspection failed") 64)
                          :tone :danger}]}]
      :keys keys}
     (let [fn-name (or (:fn hole-edn) "<fn>")
           file-base (last (str/split (str (or (:file hole-edn) "")) #"/"))
           elapsed (when-let [ms (:elapsed-ms hole-edn)] (str ms " ms"))
           note (str/join " · " (remove str/blank? [file-base elapsed]))
           holes (vec (:holes hole-edn))
           reached-n (count (filter :reached? holes))
           fill-check (:fill-check hole-edn)
           meta-rows
           (cond-> [{:label "Function"
                     :value (str fn-name " -> " (pr-str (:ret-type hole-edn)))
                     :tone :ok
                     :note (if (:total? hole-edn) "^:total" "impure")}
                    {:label "Holes"
                     :value (str reached-n "/" (count holes) " reached")
                     :meter (if (pos? (count holes)) (/ (double reached-n) (count holes)) 0.0)
                     :tone (if (= reached-n (count holes)) :ok :warn)
                     :note (when (some? (:args hole-edn))
                             (str "args=" (format-val (:args hole-edn) 24)))}]
             fill-check
             (conj {:label "Fill"
                    :value (format-val (:expr fill-check) 32)
                    :tone (if (:ok fill-check) :ok :danger)
                    :note (if (:ok fill-check)
                            (str "= " (format-val (:value fill-check) 22))
                            (str "FAIL: " (or (:trap fill-check) (:error fill-check))))}))
           contract-rows
           (concat
            (for [{:keys [name expr passed?]} (:requires hole-edn)]
              {:label (str "req " name)
               :value (clip-text expr 38)
               :tone (when (some? passed?) (if passed? :ok :danger))
               :note (cond (true? passed?) "requires [ok]"
                           (false? passed?) "requires [FAIL]"
                           :else "requires")})
            (for [{:keys [name expr]} (:ensures hole-edn)]
              {:label (str "ens " name)
               :value (clip-text expr 38)
               :tone :ok
               :note "ensures"}))
           hole-sections
           (for [[idx h] (map-indexed vector (take 3 holes))
                 :let [hid (str (:id h))
                       gamma (or (:gamma h) {})
                       sigma (or (:sigma h) {})
                       env-names (sort (distinct (concat (clojure.core/keys gamma)
                                                         (clojure.core/keys sigma))))
                       env-rows
                       (bounded-rows
                        (for [nm env-names]
                          {:label (clip-text nm 18)
                           :value (if (contains? sigma nm)
                                    (format-val (get sigma nm) 34)
                                    "<unreached>")
                           :tone (if (contains? sigma nm) :ok :warn)
                           :note (when (contains? gamma nm)
                                   (str ": " (format-val (get gamma nm) 20)))})
                        max-bindings
                        "more")]]
             {:id (keyword (str "hole-" idx))
              :title (str "Hole " hid " <= " (pr-str (:expected-type h))
                          " (L" (:line h) ":" (:col h) ", hits=" (or (:hit-count h) 0) ")")
              :rows (if (seq env-rows)
                      env-rows
                      [{:label "closure" :value "<empty>" :tone :warn}])})]
       {:title (str "Malm Hole · " fn-name)
        :note note
        :sections (vec (concat
                        [{:id :meta :title "Target" :rows meta-rows}]
                        (when (seq contract-rows)
                          [{:id :contracts
                            :title "Contracts"
                            :rows (bounded-rows contract-rows max-contracts "more")}])
                        hole-sections))
        :keys keys}))))

(defn- status-tone [st]
  (case (keyword (or st :unknown))
    (:done :ok :healthy :active :running :pass :passed :green) :ok
    (:waiting :queued :ask :paused :warn :degraded :pending :review) :warn
    (:failed :fail :error :conflict :danger :red :blocked :cancelled) :danger
    nil))

(defn status-hud-data
  "Build `segel.main/open-hud!` / `hud-update!` data for compact `varv`/`facts` status tables.

  STATUS-MAP keys (all optional):
    :title    - panel heading (default \"Varv & Facts\")
    :note     - header timestamp / host note
    :varv     - {:threads [{:id :title :status :phase :repo :worker :progress?}]
                 :asks    [{:id :thread :kind :summary}]
                 :queue   {:active int :queued int :cap int}}
    :facts    - [{:label :value :meter? :tone? :note?}] or {:title str :rows [...]}
    :keys     - [[key label] ...]"
  ([status-map] (status-hud-data status-map {}))
  ([{:keys [title note varv facts keys] :as _status-map}
    {:keys [max-threads max-asks max-facts]
     :or {max-threads 8 max-asks 4 max-facts 8}}]
   (let [threads (vec (:threads varv))
         asks (vec (:asks varv))
         queue (:queue varv)
         fact-rows (cond
                     (map? facts) (vec (:rows facts))
                     (sequential? facts) (vec facts)
                     :else [])
         fact-title (if (and (map? facts) (:title facts)) (:title facts) "Facts")
         queue-row (when queue
                     (let [act (long (or (:active queue) 0))
                           cap (max 1 (long (or (:cap queue) 1)))
                           q (long (or (:queued queue) 0))]
                       {:label "Workers"
                        :value (str act "/" cap " active" (when (pos? q) (str ", " q " queued")))
                        :meter (clamp01 (/ (double act) cap))
                        :tone (if (pos? q) :warn :ok)
                        :note (or (:note queue) "")}))
         thread-rows
         (bounded-rows
          (concat
           (when queue-row [queue-row])
           (for [{:keys [id title status phase repo worker progress]} threads]
             (let [st-name (if (keyword? status) (name status) (str (or status "unknown")))]
               (cond-> {:label (clip-text (or id "T?") 16)
                        :value (clip-text (str st-name (when title (str " · " title))) 38)
                        :tone (status-tone status)
                        :note (clip-text (str/join " " (remove str/blank? [worker repo phase])) 24)}
                 (number? progress) (assoc :meter (clamp01 progress))))))
          max-threads
          "threads")
         ask-rows
         (bounded-rows
          (for [{:keys [id thread kind summary]} asks]
            {:label (clip-text (str (or thread "T?") "/" (or id "a?")) 16)
             :value (clip-text (or summary "") 38)
             :tone :warn
             :note (if kind (name (keyword kind)) "ask")})
          max-asks
          "asks")
         norm-facts
         (bounded-rows
          (for [{:keys [label value meter tone note status]} fact-rows]
            (cond-> {:label (clip-text (or label "metric") 18)
                     :value (format-val value 34)
                     :tone (or tone (status-tone status))
                     :note (clip-text (or note "") 24)}
              (number? meter) (assoc :meter (clamp01 meter))))
          max-facts
          "facts")
         sections
         (vec (concat
               (when (seq thread-rows)
                 [{:id :varv :title "Varv Threads" :rows thread-rows}])
               (when (seq ask-rows)
                 [{:id :asks :title "Open Asks" :rows ask-rows}])
               (when (seq norm-facts)
                 [{:id :facts :title fact-title :rows norm-facts}])))]
     {:title (or title "Varv & Facts")
      :note (or note "")
      :sections (if (seq sections)
                  sections
                  [{:id :empty :title "Status"
                    :rows [{:label "state" :value "idle" :tone :ok}]}])
      :keys (or keys [["R" "Refresh"] ["Esc" "Close"]])})))

(defn- kv-row-node
  "Compact key/value row using 3 nodes (row + 2 texts), or 4 when a note is shown."
  [{:keys [label value tone note meter]}]
  {:kind :row
   :width :full
   :gap 8
   :align :center
   :padding [2 6 2 6]
   :children
   (vec (concat
         [{:kind :text
           :width 120
           :text (clip-text label 18)
           :font-size 12.0
           :bold true
           :color (ui/hex-alpha (color :current) 1.0)}
          {:kind :text
           :grow true
           :text (clip-text value 46)
           :font-size 12.0
           :color (tone-color tone)}]
         (when (number? meter)
           [{:kind :progress
             :width 84
             :height 6
             :value (clamp01 meter)
             :fill (tone-color (or tone :ok))
             :track (ui/hex-alpha (color :raised) 0.9)}])
         (when-not (str/blank? (str note))
           [{:kind :text
             :width 150
             :text (clip-text note 24)
             :font-size 11.0
             :color (ui/hex-alpha (color :text-dim) 1.0)}])))})

(defn- card-node [title border-role rows]
  {:kind :column
   :width :full
   :padding [8 10 8 10]
   :gap 4
   :radius 7
   :bg (ui/hex-alpha (color :bg-deep) 0.92)
   :border 1.0
   :border-color (ui/hex-alpha (color border-role) 0.85)
   :children
   (into [{:kind :text
           :text (clip-text title 72)
           :font-size 12.5
           :bold true
           :color (ui/hex-alpha (color border-role) 1.0)}]
         (map kv-row-node rows))})

(defn hud-data->ui-tree
  "Render HUD-DATA (from `hole-hud-data` or `status-hud-data`) into a direct
  `natives.zig:buildUiNode` glass panel with `:border`, `:border-color`,
  `:blur` GlassOverride map, and `:backdrop :wallpaper`, guaranteeing `depth <= 24`
  and `node-count <= 1024`."
  ([hud-data] (hud-data->ui-tree hud-data {}))
  ([{:keys [title note sections keys]}
    {:keys [viewport width left top border-role glass]
     :or {viewport [1600 1000] width 680 border-role :accent glass default-glass-override}}]
   (let [[vw _vh] viewport
         w (min width (- vw 48))
         l (or left (quot (- vw w) 2))
         t (or top 24)
         ;; Budget node count proactively: root + header(3) + keys(1 + 3*k) + per-section(2 + 5*r).
         keys (vec (take 8 keys))
         fixed-nodes (+ 5 (* 3 (count keys)))
         node-budget (max 16 (- ui-nodes-max fixed-nodes))
         cards
         (loop [secs (seq sections), rem-budget node-budget, acc []]
           (if (or (nil? secs) (< rem-budget 8))
             acc
             (let [{:keys [id title rows]} (first secs)
                   max-r (max 1 (quot (- rem-budget 2) 5))
                   trimmed (bounded-rows rows max-r "more")
                   role (case id
                          :error :danger
                          :asks :warn
                          :contracts :ok
                          :meta :accent
                          :varv :current
                          :facts :ok
                          :warn)
                   card (card-node title role trimmed)
                   used (:node-count (tree-stats card))]
               (recur (next secs) (- rem-budget used) (conj acc card)))))
         key-row
         (when (seq keys)
           {:kind :row
            :width :full
            :gap 10
            :padding [4 0 0 0]
            :align :center
            :children
            (vec (map-indexed
                  (fn [i [k lbl]]
                    {:kind :row
                     :gap 6
                     :padding [3 8 3 8]
                     :radius 4
                     :bg (ui/hex-alpha (color :raised) 0.9)
                     :click-id (ui/click-id :hud-key i)
                     :children
                     [{:kind :text :text (str k) :font-size 11.0 :bold true
                       :color (ui/hex-alpha (color :accent) 1.0)}
                      {:kind :text :text (str lbl) :font-size 11.0
                       :color (ui/hex-alpha (color :text-dim) 1.0)}]})
                  keys))})]
     {:kind :column
      :position :absolute
      :left l
      :top t
      :width w
      :padding [14 16 14 16]
      :gap 10
      :radius 11
      :bg (ui/hex-alpha (color :bg) 0.85)
      :border 1.5
      :border-color (ui/hex-alpha (color border-role) 1.0)
      :blur glass
      :backdrop :wallpaper
      :shadow :lg
      :children
      (vec (concat
            [{:kind :row
              :width :full
              :gap 8
              :align :center
              :children
              [{:kind :text
                :grow true
                :text (clip-text (or title "Lens") 60)
                :font-size 14.0
                :bold true
                :color (ui/hex-alpha (color :text) 1.0)}
               {:kind :text
                :text (clip-text (or note "") 40)
                :font-size 11.0
                :color (ui/hex-alpha (color :text-dim) 1.0)}]}]
            cards
            (when key-row [key-row])))})))

(defn hole-ui-tree
  "Build a `natives.zig`-conformant glass UI tree directly from `malm-hole --edn` output."
  ([hole-edn] (hole-ui-tree hole-edn {}))
  ([hole-edn opts]
   (hud-data->ui-tree (hole-hud-data hole-edn opts)
                      (merge {:border-role (if (:ok hole-edn) :warn :danger)} opts))))

(defn status-ui-tree
  "Build a `natives.zig`-conformant glass UI tree directly from a `varv`/`facts` status map."
  ([status-map] (status-ui-tree status-map {}))
  ([status-map opts]
   (hud-data->ui-tree (status-hud-data status-map opts)
                      (merge {:border-role :current} opts))))

(defn wrap-viewport
  "Wrap a lens panel node in a full-viewport `:box` root for `segel.core/commit-ui!`."
  [panel [vw vh]]
  {:kind :box
   :width vw
   :height vh
   :children [panel]})

(defn hud-opts
  "Build an options map suitable for `segel.main/open-hud!`."
  [{:keys [title chord feed on-key] :or {title "Lens"}}]
  (cond-> {:title title}
    chord (assoc :chord chord)
    feed (assoc :feed feed)
    on-key (assoc :on-key on-key)))
