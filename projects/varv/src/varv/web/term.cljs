(ns varv.web.term
  "Lazy-loaded Scittle + Replicant terminal tab speaking Kaj's compact binary
  cell-grid delta wire format (Section 5.2) over binary WebSockets. Draws the
  grid and scrollback as HTML (varv.web.termgrid), on warm paper on a phone
  and in the page's dark palette on the desktop, with Wrap/Cols
  reflow, a Markdown Reader view, structured skal tables, app-aware command
  chips with learned habits, predictive local echo, sticky Ctrl/Alt/Shift
  modifiers, expandable Shortcuts/Symbols/F1-F12 drawers, and bracketed paste."
  (:require [app :as app]
            [clojure.string :as str]
            [varv.web.markdown :as md]
            [varv.web.termgrid :as tg]))

(def ^:private min-backoff-ms 400)
(def ^:private max-backoff-ms 10000)
(def ^:private fallback-poll-ms 1200)

(def ^:private prefs-key "varv-term")
(def ^:private freq-key "varv-term-freq")
(def ^:private font-sizes [9 10 11 12 13 14 16 18 20])
(def ^:private default-mods {:ctrl :off :alt :off :shift :off})

(def ^:private paper?
  (.-matches (js/matchMedia "(hover: none) and (pointer: coarse)")))

(def ^:private paper-ink "#33302e")
(def ^:private paper-surface "#fffaf5")
(def ^:private paper-muted "#66605c")
(def ^:private paper-wheat "#f2dfce")
(def ^:private paper-tint-gray "#efe3d6")

(defn- saved-prefs []
  (try (some-> (.getItem js/localStorage prefs-key) js/JSON.parse (js->clj :keywordize-keys true))
       (catch :default _ nil)))

(defn- saved-freq []
  (try (let [raw (some-> (.getItem js/localStorage freq-key) js/JSON.parse js->clj)]
         (if (map? raw)
           (into {} (for [[k m] raw :when (map? m)]
                      [k (into {} (for [[cmd u] m :when (map? u)]
                                    [cmd {:score (or (get u "score") 0) :last (or (get u "last") 0)}]))]))
           {}))
       (catch :default _ {})))

(defonce tstate
  (atom (merge {:status nil
                :pane-id 1
                :connected false
                :reconnecting false
                :transport nil
                :wrap true
                :font-px 13
                :auto-cmds true
                :cmd-freq (saved-freq)
                :sec-open false
                :view-mode :screen
                :mods default-mods
                :drawer nil
                :view-open false
                :kbd-live false
                :copied false
                :copied-note nil
                :last-gen 0
                :cols 120
                :rows 40
                :cursor-x 0
                :cursor-y 0
                :cursor-vis true
                :flags 0
                :app-kind :unknown
                :alt-screen false
                :predict-echo-ok false
                :predict (tg/predict-init)
                :has-structured-val false
                :grid {}
                :history nil
                :history-loading false
                :table nil
                :table-filter ""
                :sort-col nil
                :sort-desc false
                :input ""
                :error nil}
               (select-keys (saved-prefs) [:wrap :font-px :auto-cmds]))))

(defn- save-prefs! []
  (try (.setItem js/localStorage prefs-key (js/JSON.stringify (clj->js (select-keys @tstate [:wrap :font-px :auto-cmds]))))
       (catch :default _ nil)))

(defn- save-freq! [uses]
  (try (.setItem js/localStorage freq-key (js/JSON.stringify (clj->js uses)))
       (catch :default _ nil)))

(defonce ^:private ws-conn
  (atom {:ws nil
         :backoff-ms min-backoff-ms
         :reconnect-timer nil
         :fallback-timer nil
         :probe-timer nil
         :last-msg-at 0}))

(defonce ^:private kbd-ref (atom nil))
(defonce ^:private cmd-input-ref (atom nil))
(defonce ^:private screen-ref (atom nil))
(defonce ^:private anchor (atom nil))
(defonce ^:private stuck (atom true))
(defonce ^:private predict-timer (atom nil))
(defonce ^:private press-timer (atom nil))
(defonce ^:private utf8-decoder (js/TextDecoder. "utf-8"))

(defn- b64->bytes [b64]
  (let [bin (js/atob b64)
        n (.-length bin)
        arr (js/Uint8Array. n)]
    (dotimes [i n]
      (aset arr i (.charCodeAt bin i)))
    arr))

(defn- ->uint8-array [src]
  (cond
    (instance? js/Uint8Array src) src
    (instance? js/ArrayBuffer src) (js/Uint8Array. src)
    (string? src) (b64->bytes src)
    :else nil))

(defn decode-delta
  "Decode Kaj's 22-byte binary PhoneDeltaHeader + RLE RowDelta runs via DataView.
  Accepts a raw ArrayBuffer (binary WebSocket frame), Uint8Array, or base64 string."
  [src]
  (when-let [bytes (->uint8-array src)]
    (let [dv (js/DataView. (.-buffer bytes) (.-byteOffset bytes) (.-byteLength bytes))
          blen (.-byteLength dv)]
      (when (>= blen 22)
        (let [pane-id (.getUint16 dv 0 true)
              gen (+ (.getUint32 dv 2 true) (* 4294967296 (.getUint32 dv 6 true)))
              cols (.getUint16 dv 10 true)
              rows (.getUint16 dv 12 true)
              cursor-x (.getInt16 dv 14 true)
              cursor-y (.getInt16 dv 16 true)
              flags (.getUint8 dv 18)
              app-kind (tg/app-kind (.getUint8 dv 19))
              changed (.getUint16 dv 20 true)]
          (loop [i 0 pos 22 acc {}]
            (if (or (>= i changed) (> (+ pos 4) blen))
              {:pane-id pane-id
               :gen gen
               :cols cols
               :rows rows
               :cursor-x cursor-x
               :cursor-y cursor-y
               :flags flags
               :app-kind app-kind
               :keyframe? (not (zero? (bit-and flags 1)))
               :cursor-vis? (not (zero? (bit-and flags 2)))
               :deflate? (not (zero? (bit-and flags 4)))
               :has-structured-val? (not (zero? (bit-and flags 8)))
               :alt-screen? (not (zero? (bit-and flags 16)))
               :predict-echo-ok? (not (zero? (bit-and flags 32)))
               :rows-map acc}
              (let [row-idx (.getUint16 dv pos true)
                    run-count (.getUint16 dv (+ pos 2) true)
                    [next-pos runs]
                    (loop [r 0 p (+ pos 4) rvec []]
                      (if (or (>= r run-count) (> (+ p 12) blen))
                        [p rvec]
                        (let [fg (.getUint32 dv p true)
                              bg (.getUint32 dv (+ p 4) true)
                              attrs (.getUint16 dv (+ p 8) true)
                              tlen (.getUint16 dv (+ p 10) true)
                              end (+ p 12 tlen)
                              txt (if (<= end blen)
                                    (.decode utf8-decoder (.subarray bytes (+ p 12) end))
                                    "")]
                          (recur (inc r) end (conj rvec {:fg fg :bg bg :attrs attrs :text txt})))))]
                (recur (inc i) next-pos (assoc acc row-idx runs))))))))))

(defn- parse-rgb-css [s]
  (when (string? s)
    (when-let [[_ r g b] (re-find #"rgba?\(\s*(\d+)\s*,\s*(\d+)\s*,\s*(\d+)" s)]
      [(js/parseInt r 10) (js/parseInt g 10) (js/parseInt b 10)])))

(defn- srgb->lin [c]
  (let [v (/ c 255.0)]
    (if (<= v 0.03928)
      (/ v 12.92)
      (js/Math.pow (/ (+ v 0.055) 1.055) 2.4))))

(defn- rel-lum [r g b]
  (+ (* 0.2126 (srgb->lin r))
     (* 0.7152 (srgb->lin g))
     (* 0.0722 (srgb->lin b))))

(defn- rgb->hsl [r g b]
  (let [rn (/ r 255.0)
        gn (/ g 255.0)
        bn (/ b 255.0)
        cmax (js/Math.max rn gn bn)
        cmin (js/Math.min rn gn bn)
        d (- cmax cmin)
        l (* 0.5 (+ cmax cmin))
        s (if (zero? d)
            0.0
            (/ d (- 1.0 (js/Math.abs (- (* 2.0 l) 1.0)))))
        h (cond
            (zero? d) 0.0
            (= cmax rn) (* 60.0 (mod (/ (- gn bn) d) 6.0))
            (= cmax gn) (* 60.0 (+ (/ (- bn rn) d) 2.0))
            :else (* 60.0 (+ (/ (- rn gn) d) 4.0)))]
    [(if (neg? h) (+ h 360.0) h) s l d]))

(defn- hsl->rgb [h s l]
  (let [c (* (- 1.0 (js/Math.abs (- (* 2.0 l) 1.0))) s)
        hp (/ (mod h 360.0) 60.0)
        x (* c (- 1.0 (js/Math.abs (- (mod hp 2.0) 1.0))))
        m (- l (* 0.5 c))
        [r1 g1 b1] (cond
                     (< hp 1.0) [c x 0.0]
                     (< hp 2.0) [x c 0.0]
                     (< hp 3.0) [0.0 c x]
                     (< hp 4.0) [0.0 x c]
                     (< hp 5.0) [x 0.0 c]
                     :else [c 0.0 x])]
    [(js/Math.round (* 255.0 (+ r1 m)))
     (js/Math.round (* 255.0 (+ g1 m)))
     (js/Math.round (* 255.0 (+ b1 m)))]))

(defn- rgb-css [r g b]
  (str "rgb(" r "," g "," b ")"))

(defn- darken-for-paper [h s l]
  (let [s' (js/Math.min 0.88 (js/Math.max s 0.55))]
    (loop [lo 0.08 hi l i 0]
      (let [mid (* 0.5 (+ lo hi))
            [r g b] (hsl->rgb h s' mid)]
        (if (>= i 7)
          (rgb-css r g b)
          (if (> (rel-lum r g b) 0.14)
            (recur lo mid (inc i))
            (recur mid hi (inc i))))))))

(def ^:private paper-fg-cache (atom {}))
(def ^:private paper-bg-cache (atom {}))

(defn paper-fg
  "Remap a terminal CSS color string into high-contrast editorial ink on warm paper."
  [css-str]
  (when css-str
    (if-let [hit (find @paper-fg-cache css-str)]
      (val hit)
      (let [out (when-let [[r g b] (parse-rgb-css css-str)]
                  (let [[h s l chroma] (rgb->hsl r g b)
                        lum (rel-lum r g b)]
                    (cond
                      (and (< chroma 0.18) (> l 0.72)) nil
                      (and (< chroma 0.18) (> l 0.36)) paper-muted
                      (<= lum 0.16) (rgb-css r g b)
                      :else (darken-for-paper h s l))))]
        (when (< (count @paper-fg-cache) 512)
          (swap! paper-fg-cache assoc css-str out))
        out))))

(defn paper-bg
  "Remap a custom terminal CSS background string into a warm paper tint or nil."
  [css-str]
  (when css-str
    (if-let [hit (find @paper-bg-cache css-str)]
      (val hit)
      (let [out (when-let [[r g b] (parse-rgb-css css-str)]
                  (let [[h s l chroma] (rgb->hsl r g b)
                        lum (rel-lum r g b)]
                    (cond
                      (and (< chroma 0.12) (< lum 0.03)) nil
                      (< chroma 0.12) (if (< l 0.55) paper-wheat paper-tint-gray)
                      :else (let [[tr tg tb] (hsl->rgb h (js/Math.min 0.55 (js/Math.max 0.25 s)) 0.89)]
                              (rgb-css tr tg tb)))))]
        (when (< (count @paper-bg-cache) 512)
          (swap! paper-bg-cache assoc css-str out))
        out))))

(defn- inverse-cell?
  [fg-str bg-str]
  (when (and fg-str bg-str)
    (when-let [[fr fg fb] (parse-rgb-css fg-str)]
      (when-let [[br bg bb] (parse-rgb-css bg-str)]
        (and (< (rel-lum fr fg fb) 0.06)
             (> (rel-lum br bg bb) 0.45))))))

(defn- paper-style
  [{:keys [fg bg] :as style}]
  (if (empty? style)
    style
    (if (inverse-cell? fg bg)
      (assoc style :fg paper-surface :bg (or (paper-fg bg) paper-ink))
      (let [fg' (paper-fg fg)
            bg' (paper-bg bg)]
        (cond-> (dissoc style :fg :bg)
          fg' (assoc :fg fg')
          bg' (assoc :bg bg'))))))

(defn- apply-decoded!
  [decoded transport]
  (when (and decoded (= (str (:pane-id decoded)) (str (:pane-id @tstate))))
    (let [now-ms (js/Date.now)]
      (swap! tstate
             (fn [s]
               (let [new-grid (if (:keyframe? decoded)
                                (:rows-map decoded)
                                (merge (:grid s) (:rows-map decoded)))
                     frame-ctx {:gen (:gen decoded)
                                :cursor-x (:cursor-x decoded)
                                :cursor-y (:cursor-y decoded)
                                :cols (:cols decoded)
                                :rows (:rows decoded)
                                :grid new-grid
                                :predict-echo-ok? (:predict-echo-ok? decoded)}]
                 (assoc s
                        :connected true
                        :reconnecting false
                        :transport transport
                        :error nil
                        :last-gen (:gen decoded)
                        :cols (:cols decoded)
                        :rows (:rows decoded)
                        :cursor-x (:cursor-x decoded)
                        :cursor-y (:cursor-y decoded)
                        :cursor-vis (:cursor-vis? decoded)
                        :flags (:flags decoded)
                        :app-kind (or (:app-kind decoded) :unknown)
                        :alt-screen (boolean (:alt-screen? decoded))
                        :predict-echo-ok (boolean (:predict-echo-ok? decoded))
                        :predict (tg/predict-settle (:predict s) frame-ctx now-ms)
                        :has-structured-val (:has-structured-val? decoded)
                        :grid new-grid)))))))

(defn- apply-frame! [data]
  (when (:ok data)
    (when (contains? data :table)
      (swap! tstate assoc :table (:table data)))
    (if-let [b64 (:delta_b64 data)]
      (apply-decoded! (decode-delta b64) (or (:transport @tstate) :http))
      (swap! tstate assoc :connected true :reconnecting false :error nil))))

(defn- term-active? []
  (and (= :term (first (:view @app/state)))
       (not (.-hidden js/document))))

(defn- ws-open? []
  (boolean (when-let [ws (:ws @ws-conn)]
             (= 1 (.-readyState ws)))))

(defn- ws-send-json! [m]
  (if-let [ws (and (ws-open?) (:ws @ws-conn))]
    (do
      (.send ws (js/JSON.stringify (clj->js m)))
      true)
    false))

(defn- fetch-json! [url on-ok]
  (-> (js/fetch url #js {:credentials "same-origin"})
      (.then (fn [r] (.json r)))
      (.then (fn [j] (on-ok (js->clj j :keywordize-keys true))))
      (.catch (fn [e] (swap! tstate assoc :connected false :reconnecting true :error (str e))))))

(defn sync-status-http! []
  (fetch-json! "/api/kaj/status"
               (fn [res]
                 (if (:ok res)
                   (let [tabs (:tabs res)
                         active (get tabs (or (:active res) 0))
                         pid (or (:id active) (:pane-id @tstate) 1)]
                     (swap! tstate (fn [s] (cond-> (assoc s :status res :pane-id pid :connected true :transport :http :error nil)
                                             (not= pid (:pane-id s)) (assoc :grid {} :last-gen 0 :table nil :history nil))))
                     (fetch-json! (str "/api/kaj/pane/" pid "/frame") apply-frame!))
                   (swap! tstate assoc :connected false :error (or (:error res) "kaj offline"))))))

(defn- stop-fallback-poll! []
  (when-let [tid (:fallback-timer @ws-conn)]
    (js/clearInterval tid)
    (swap! ws-conn assoc :fallback-timer nil)))

(defn- start-fallback-poll! []
  (when (and (term-active?) (not (ws-open?)) (nil? (:fallback-timer @ws-conn)))
    (sync-status-http!)
    (let [tid (js/setInterval
               (fn []
                 (if (or (not (term-active?)) (ws-open?))
                   (stop-fallback-poll!)
                   (let [pid (:pane-id @tstate)]
                     (fetch-json! (str "/api/kaj/pane/" pid "/frame") apply-frame!))))
               fallback-poll-ms)]
      (swap! ws-conn assoc :fallback-timer tid))))

(defn- clear-reconnect-timer! []
  (when-let [tid (:reconnect-timer @ws-conn)]
    (js/clearTimeout tid)
    (swap! ws-conn assoc :reconnect-timer nil)))

(defn- ws-url [pane-id]
  (let [proto (if (= "https:" (.-protocol js/location)) "wss:" "ws:")
        host (.-host js/location)]
    (str proto "//" host "/api/kaj/ws?pane=" (or pane-id 1))))

(declare connect-ws! subscribe-pane!)

(defn- schedule-reconnect! []
  (clear-reconnect-timer!)
  (when (term-active?)
    (let [delay-ms (:backoff-ms @ws-conn)
          next-ms (min max-backoff-ms (* 2 delay-ms))
          tid (js/setTimeout
               (fn []
                 (swap! ws-conn assoc :reconnect-timer nil)
                 (when (term-active?)
                   (connect-ws!)))
               delay-ms)]
      (swap! ws-conn assoc :backoff-ms next-ms :reconnect-timer tid))))

(defn- handle-ws-text! [raw]
  (try
    (let [msg (js->clj (js/JSON.parse raw) :keywordize-keys true)]
      (case (:type msg)
        "status"
        (let [tabs (:tabs msg)
              cur-pid (:pane-id @tstate)
              has-cur? (some #(= cur-pid (:id %)) tabs)
              active (get tabs (or (:active msg) 0))
              pid (if has-cur? cur-pid (or (:id active) cur-pid 1))]
          (swap! tstate assoc :status msg :connected true :reconnecting false :error nil)
          (if (= pid cur-pid)
            (swap! tstate assoc :pane-id pid)
            (subscribe-pane! pid)))

        "table"
        (when (or (nil? (:pane_id msg)) (= (:pane_id msg) (:pane-id @tstate)))
          (swap! tstate assoc :table (:table msg)))

        (when (:delta_b64 msg)
          (apply-frame! msg))))
    (catch :default _ nil)))

(defn connect-ws!
  "Open (or reopen) the binary WebSocket stream to /api/kaj/ws with automatic
  exponential backoff reconnect and clean HTTP fallback if WS cannot connect."
  []
  (clear-reconnect-timer!)
  (when-let [prev (:ws @ws-conn)]
    (swap! ws-conn assoc :ws nil)
    (try (.close prev) (catch :default _ nil)))
  (let [pid (:pane-id @tstate)]
    (try
      (let [ws (js/WebSocket. (ws-url pid))]
        (set! (.-binaryType ws) "arraybuffer")
        (swap! ws-conn assoc :ws ws)
        (set! (.-onopen ws)
              (fn [_]
                (when (= ws (:ws @ws-conn))
                  (stop-fallback-poll!)
                  (swap! ws-conn assoc :backoff-ms min-backoff-ms)
                  (swap! tstate assoc :connected true :reconnecting false :transport :ws :error nil))))
        (set! (.-onmessage ws)
              (fn [e]
                (when (= ws (:ws @ws-conn))
                  (swap! ws-conn assoc :last-msg-at (js/Date.now))
                  (let [data (.-data e)]
                    (if (instance? js/ArrayBuffer data)
                      (when-let [decoded (decode-delta data)]
                        (apply-decoded! decoded :ws)
                        (ws-send-json! {:type "ack" :gen (:gen decoded)}))
                      (handle-ws-text! data))))))
        (set! (.-onerror ws)
              (fn [_]
                (when (= ws (:ws @ws-conn))
                  (swap! tstate assoc :connected false :reconnecting true)
                  (start-fallback-poll!))))
        (set! (.-onclose ws)
              (fn [_]
                (when (= ws (:ws @ws-conn))
                  (swap! ws-conn assoc :ws nil)
                  (swap! tstate assoc :connected false :reconnecting (term-active?))
                  (when (term-active?)
                    (start-fallback-poll!)
                    (schedule-reconnect!))))))
      (catch :default _
        (swap! tstate assoc :connected false :reconnecting true)
        (start-fallback-poll!)
        (schedule-reconnect!)))))

(defn sync-status! []
  (if (ws-open?)
    (ws-send-json! {:type "sub" :pane_id (:pane-id @tstate)})
    (do
      (swap! ws-conn assoc :backoff-ms min-backoff-ms)
      (connect-ws!))))

(defn subscribe-pane! [pane-id]
  (swap! tstate assoc
         :pane-id pane-id
         :last-gen 0
         :grid {}
         :predict (tg/predict-init)
         :sec-open false
         :history nil
         :table nil
         :table-filter ""
         :sort-col nil
         :sort-desc false)
  (reset! stuck true)
  (when-not (ws-send-json! {:type "sub" :pane_id pane-id})
    (fetch-json! (str "/api/kaj/pane/" pane-id "/frame") apply-frame!)
    (connect-ws!)))

(defn ctl! [op arg]
  (let [cmd (if (some? arg) (str op " " arg) op)]
    (when-not (ws-send-json! (cond-> {:type "ctl" :cmd cmd :op op}
                               (some? arg) (assoc :arg arg)))
      (-> (js/fetch "/api/kaj/ctl"
                    #js {:method "POST"
                         :credentials "same-origin"
                         :headers #js {"content-type" "application/json"}
                         :body (js/JSON.stringify (clj->js (cond-> {:op op} (some? arg) (assoc :arg arg))))})
          (.then (fn [_] (sync-status-http!)))
          (.catch (fn [e] (swap! tstate assoc :error (str e))))))))

(defn- schedule-predict-expire! []
  (when-let [t @predict-timer] (js/clearTimeout t))
  (reset! predict-timer
          (js/setTimeout
           (fn []
             (reset! predict-timer nil)
             (swap! tstate (fn [s]
                             (if (seq (get-in s [:predict :entries]))
                               (assoc s :predict
                                      (tg/predict-settle (:predict s)
                                                         {:gen (:last-gen s)
                                                          :cursor-x (:cursor-x s)
                                                          :cursor-y (:cursor-y s)
                                                          :cols (:cols s)
                                                          :rows (:rows s)
                                                          :grid (:grid s)
                                                          :predict-echo-ok? (:predict-echo-ok s)}
                                                         (js/Date.now)))
                               s))))
           (+ tg/echo-grace-ms 20))))

(defn- queue-prediction! [text]
  (let [s @tstate]
    (when (:predict-echo-ok s)
      (swap! tstate update :predict tg/predict-typed text (:last-gen s) (js/Date.now) true)
      (schedule-predict-expire!))))

(defn- learn-command! [line]
  (let [kind (:app-kind @tstate)]
    (when-let [cmd (tg/learnable line kind)]
      (let [next-freq (tg/record-use (:cmd-freq @tstate) kind cmd (/ (js/Date.now) 1000.0))]
        (swap! tstate assoc :cmd-freq next-freq)
        (save-freq! next-freq)))))

(defn send-input! [text]
  (when (and (string? text) (pos? (.-length text)))
    (reset! stuck true)
    (queue-prediction! text)
    (let [pid (:pane-id @tstate)]
      (when-not (ws-send-json! {:type "input" :pane_id pid :text text})
        (-> (js/fetch "/api/kaj/input"
                      #js {:method "POST"
                           :credentials "same-origin"
                           :headers #js {"content-type" "application/json"}
                           :body (js/JSON.stringify #js {:pane_id pid :text text})})
            (.then (fn [_]
                     (js/setTimeout #(fetch-json! (str "/api/kaj/pane/" pid "/frame") apply-frame!) 60)))
            (.catch (fn [e] (swap! tstate assoc :error (str e)))))))))

(defn send-paste! [text]
  (when (and (string? text) (pos? (.-length text)))
    (reset! stuck true)
    (let [pid (:pane-id @tstate)]
      (when-not (ws-send-json! {:type "paste" :pane_id pid :text text})
        (-> (js/fetch "/api/kaj/paste"
                      #js {:method "POST"
                           :credentials "same-origin"
                           :headers #js {"content-type" "application/json"}
                           :body (js/JSON.stringify #js {:pane_id pid :text text})})
            (.then (fn [_]
                     (js/setTimeout #(fetch-json! (str "/api/kaj/pane/" pid "/frame") apply-frame!) 60)))
            (.catch (fn [e] (swap! tstate assoc :error (str e)))))))))

(defn- cycle-mod [cur]
  (case cur
    :off :once
    :once :lock
    :off))

(defn- toggle-mod! [k]
  (swap! tstate update-in [:mods k] cycle-mod))

(defn- active-mods []
  (let [{:keys [ctrl alt shift]} (:mods @tstate)]
    {:ctrl? (not= :off ctrl)
     :alt? (not= :off alt)
     :shift? (not= :off shift)}))

(defn- clear-once-mods! []
  (swap! tstate update :mods
         (fn [m]
           (reduce-kv (fn [acc k v]
                        (assoc acc k (if (= :once v) :off v)))
                      {} m))))

(defn- mod-param [{:keys [ctrl? alt? shift?]}]
  (let [code (+ 1 (if shift? 1 0) (if alt? 2 0) (if ctrl? 4 0))]
    (when (> code 1) code)))

(defn ctrl-char
  "Convert single character CH into its ASCII control byte when pressed with Ctrl."
  [ch]
  (when (and (string? ch) (= 1 (.-length ch)))
    (let [lo (.toLowerCase ch)
          code (.charCodeAt lo 0)]
      (cond
        (and (>= code 97) (<= code 122)) (js/String.fromCharCode (- code 96))
        (or (= ch " ") (= ch "@") (= ch "2")) "\u0000"
        (or (= ch "[") (= ch "3")) "\u001b"
        (or (= ch "\\") (= ch "4")) "\u001c"
        (or (= ch "]") (= ch "5")) "\u001d"
        (or (= ch "^") (= ch "6")) "\u001e"
        (or (= ch "_") (= ch "/") (= ch "7")) "\u001f"
        (or (= ch "?") (= ch "8")) "\u007f"
        :else nil))))

(defn encode-text
  "Apply {:ctrl? :alt? :shift?} modifiers to UTF-8 text TEXT."
  [text {:keys [ctrl? alt? shift?]}]
  (when (and (string? text) (pos? (.-length text)))
    (let [ch (subs text 0 1)
          rest-s (subs text 1)
          ch' (cond
                ctrl? (or (ctrl-char ch) ch)
                (and shift? (= 1 (.-length ch))) (.toUpperCase ch)
                :else ch)
          head (if alt? (str "\u001b" ch') ch')]
      (str head rest-s))))

(def ^:private arrow-suffix
  {"ArrowUp" "A" "ArrowDown" "B" "ArrowRight" "C" "ArrowLeft" "D"
   "Home" "H" "End" "F"})

(def ^:private tilde-code
  {"Insert" 2 "Delete" 3 "PageUp" 5 "PageDown" 6
   "F5" 15 "F6" 17 "F7" 18 "F8" 19 "F9" 20 "F10" 21 "F11" 23 "F12" 24})

(def ^:private ss3-fn
  {"F1" "P" "F2" "Q" "F3" "R" "F4" "S"})

(defn encode-named-key
  "Encode a named terminal key (Escape, Enter, Tab, Backspace, Space, Arrow*,
  Home, End, Insert, Delete, PageUp, PageDown, F1-F12) with {:ctrl? :alt? :shift?}."
  [k {:keys [ctrl? alt? shift?] :as mods}]
  (let [mp (mod-param mods)]
    (cond
      (= k "Escape") (if alt? "\u001b\u001b" "\u001b")
      (= k "Enter") (if alt? "\u001b\r" "\r")
      (= k "Tab") (cond shift? "\u001b[Z" alt? "\u001b\t" :else "\t")
      (= k "Backspace") (cond (and ctrl? alt?) "\u001b\u0008"
                              alt? "\u001b\u007f"
                              ctrl? "\u0008"
                              :else "\u007f")
      (= k "Space") (cond (and ctrl? alt?) "\u001b\u0000"
                          ctrl? "\u0000"
                          alt? "\u001b "
                          :else " ")
      (contains? arrow-suffix k)
      (let [sfx (get arrow-suffix k)]
        (if mp (str "\u001b[1;" mp sfx) (str "\u001b[" sfx)))
      (contains? ss3-fn k)
      (let [sfx (get ss3-fn k)]
        (if mp (str "\u001b[1;" mp sfx) (str "\u001bO" sfx)))
      (contains? tilde-code k)
      (let [n (get tilde-code k)]
        (if mp (str "\u001b[" n ";" mp "~") (str "\u001b[" n "~")))
      :else nil)))

(defn- send-named-key! [k]
  (when-let [vt (encode-named-key k (active-mods))]
    (send-input! vt)
    (clear-once-mods!)))

(defn- send-char-with-mods! [ch]
  (when-let [vt (encode-text ch (active-mods))]
    (send-input! vt)
    (clear-once-mods!)))

(defn- keydown->vt [e]
  (let [k (.-key e)
        vmods (active-mods)
        mods {:ctrl? (or (.-ctrlKey e) (:ctrl? vmods))
              :alt? (or (.-altKey e) (:alt? vmods))
              :shift? (or (.-shiftKey e) (:shift? vmods))}]
    (or (encode-named-key k mods)
        (when (and (= 1 (.-length k)) (or (:ctrl? mods) (:alt? mods)))
          (encode-text k mods)))))

(defn- send-line! []
  (let [;; Read the live DOM value: a mobile IME/autocorrect may still hold
        ;; uncommitted text that never reached :input state, which cut off
        ;; the start of the message.
        txt (if-let [el @cmd-input-ref] (.-value el) (:input @tstate))]
    (swap! tstate assoc :input "")
    (learn-command! txt)
    (send-input! (str txt "\r"))))

(defn- focus-kbd! []
  (when-let [el @kbd-ref]
    (try
      (.focus el #js {:preventScroll true})
      (catch :default _
        (.focus el)))))

(defn- toggle-kbd! []
  (if (:kbd-live @tstate)
    (when-let [el @kbd-ref] (.blur el))
    (focus-kbd!)))

(defn- keep-kbd-focus [e]
  (when (:kbd-live @tstate)
    (.preventDefault e)))

(defn- set-font! [delta]
  (let [cur (:font-px @tstate)
        i (.indexOf font-sizes cur)
        i (if (neg? i) 4 i)
        next-px (nth font-sizes (max 0 (min (dec (count font-sizes)) (+ i delta))))]
    (swap! tstate assoc :font-px next-px)
    (save-prefs!)))

(defn- table-cols [table]
  (when (map? table)
    (or (seq (:cols table)) (seq (:headers table)))))

(defn- parse-num [v]
  (when (some? v)
    (let [s (str/trim (str v))]
      (when (and (pos? (count s)) (re-matches #"-?\d+(?:\.\d+)?" s))
        (let [n (js/parseFloat s)]
          (when (js/isFinite n) n))))))

(defn- compare-cells [a b]
  (let [na (parse-num a)
        nb (parse-num b)]
    (if (and (some? na) (some? nb))
      (compare na nb)
      (compare (str/lower-case (str a)) (str/lower-case (str b))))))

(defn- filtered-sorted-table [table filter-txt sort-col sort-desc]
  (let [cols (vec (table-cols table))
        q (str/lower-case (str/trim (or filter-txt "")))
        rows (vec (or (:rows table) []))
        filtered (if (str/blank? q)
                   rows
                   (filterv (fn [row]
                              (some #(str/includes? (str/lower-case (str %)) q) row))
                            rows))
        sorted (if (and (some? sort-col) (seq filtered))
                 (let [s (sort #(compare-cells (nth %1 sort-col "") (nth %2 sort-col "")) filtered)]
                   (vec (if sort-desc (reverse s) s)))
                 filtered)]
    {:cols cols :rows sorted :filtered-count (count filtered) :total-count (or (:total table) (count rows))}))

(defn- table-view [{:keys [table table-filter sort-col sort-desc]}]
  (when (table-cols table)
    (let [{:keys [cols rows filtered-count total-count]} (filtered-sorted-table table table-filter sort-col sort-desc)]
      [:div.kaj-table
       [:div.kaj-table-bar
        [:input.kaj-table-filter
         {:type "search"
          :value table-filter
          :placeholder "Filter rows…"
          :autocomplete "off"
          :autocapitalize "off"
          :spellcheck false
          :on {:input (fn [e] (swap! tstate assoc :table-filter (.. e -target -value)))}}]
        (when-not (str/blank? table-filter)
          [:button.chip {:type "button"
                         :on {:click (fn [_] (swap! tstate assoc :table-filter ""))}}
           "Clear"])
        [:span.kaj-table-meta
         (if (str/blank? table-filter)
           (str total-count " rows")
           (str filtered-count " / " total-count))]]
       [:div.kaj-table-wrap
        [:table
         [:thead
          [:tr
           (for [[ci col] (map-indexed vector cols)]
             [:th {:key ci
                   :class (when (= sort-col ci) "sorted")
                   :on {:click (fn [_]
                                 (swap! tstate (fn [s]
                                                 (if (= (:sort-col s) ci)
                                                   (update s :sort-desc not)
                                                   (assoc s :sort-col ci :sort-desc false)))))}}
              (str col)
              (when (= sort-col ci) (if sort-desc " ↓" " ↑"))])]]
         [:tbody
          (if (empty? rows)
            [:tr [:td {:colspan (max 1 (count cols)) :class "kaj-table-empty"} "No matching rows"]]
            (for [[ri row] (map-indexed vector rows)]
              [:tr {:key ri}
               (for [[ci cell] (map-indexed vector row)]
                 [:td {:key ci} (str cell)])]))]]]])))

(defn- near-bottom? [el]
  (< (- (.-scrollHeight el) (.-scrollTop el) (.-clientHeight el)) 24))

(defn- follow! [el]
  (if-let [from-bottom @anchor]
    (do (reset! anchor nil)
        (set! (.-scrollTop el) (- (.-scrollHeight el) from-bottom)))
    (when @stuck
      (set! (.-scrollTop el) (.-scrollHeight el)))))

(def ^:private history-lines 2000)

(defn- load-history!
  []
  (let [pid (:pane-id @tstate)]
    (when-not (:history-loading @tstate)
      (swap! tstate assoc :history-loading true)
      (-> (js/fetch (str "/api/kaj/pane/" pid "/history?lines=" history-lines) #js {:credentials "same-origin"})
          (.then (fn [r] (.json r)))
          (.then (fn [j]
                   (let [res (js->clj j :keywordize-keys true)]
                     (when (= pid (:pane-id @tstate))
                       (when-let [el @screen-ref]
                         (reset! anchor (- (.-scrollHeight el) (.-scrollTop el))))
                       (if (:ok res)
                         (swap! tstate assoc :history-loading false
                                :history {:pane pid :lines (vec (:lines res)) :at (js/Date.now)})
                         (swap! tstate assoc :history-loading false :error (or (:error res) "no history")))))))
          (.catch (fn [e] (swap! tstate assoc :history-loading false :error (str e))))))))

(defn- on-scroll!
  [el]
  (reset! stuck (near-bottom? el))
  (when (and (< (.-scrollTop el) 8) (> (.-scrollHeight el) (.-clientHeight el)))
    (let [{:keys [history]} @tstate]
      (when (or (nil? history) (> (- (js/Date.now) (:at history)) 3000))
        (load-history!)))))

(def ^:private link-token-re
  (re-pattern "https?://[^\\s<>)\"'`]+|[~/A-Za-z0-9._-]+/[A-Za-z0-9._/-]*\\.html|\\b[TW]\\d+\\b"))

(defn- split-trailing-punct [s]
  (let [[_ body trail] (re-matches #"^([\s\S]*?)([.,;:!?]*)$" s)]
    [(or body s) (or trail "")]))

(defn- linkify-text
  [s]
  (if (or (not (string? s)) (zero? (.-length s)))
    [s]
    (loop [rem s out []]
      (if-let [m (.exec link-token-re rem)]
        (let [at (.-index m)
              tok (aget m 0)
              out' (cond-> out (pos? at) (conj (subs rem 0 at)))
              nodes (cond
                      (str/starts-with? tok "http")
                      (let [[url trail] (split-trailing-punct tok)]
                        (cond-> [[:a.kaj-link {:href url :target "_blank" :rel "noopener noreferrer"} url]]
                          (seq trail) (conj trail)))

                      (str/ends-with? tok ".html")
                      [[:a.kaj-link.kaj-doc-link {:href (str "#doc/" (js/encodeURIComponent tok))} tok]]

                      :else
                      [[:a.kaj-ref {:href (if (str/starts-with? tok "T")
                                            (str "#" tok)
                                            (str "#s/super-" tok))}
                        tok]])]
          (recur (subs rem (+ at (.-length tok))) (into out' nodes)))
        (cond-> out (pos? (.-length rem)) (conj rem))))))

(defn- segment-view [linkify? {:keys [text style cursor predicted]}]
  (let [mapped (when (seq style) (cond-> (cond-> style cursor (dissoc :fg :bg)) paper? paper-style))
        css-map (when (seq mapped) (tg/css mapped))]
    (if (and linkify? (not cursor) (not predicted))
      (into [:span (cond-> {} (seq css-map) (assoc :style css-map))]
            (linkify-text text))
      [:span (cond-> {}
               cursor (assoc :class "kaj-cursor")
               (and predicted (not cursor)) (assoc :class "kaj-pred")
               (seq css-map) (assoc :style css-map))
       text])))

(defn- row-view
  [grid cursor-x cursor-y cursor-vis overlay linkify? r joint]
  (let [on-cur? (and cursor-vis (= r cursor-y))
        row-ov (when (and on-cur? (= r (:row overlay))) overlay)
        segs (tg/row-segments-with-overlay (get grid r) (when on-cur? cursor-x) row-ov)]
    [:span.kaj-row {:key r :data-row (str r)}
     (if (seq segs) (map (partial segment-view linkify?) segs) " ")
     (when (= " " joint) " ")]))

(defn- history-joint [cols a b]
  (tg/run-on (tg/text-width a) (tg/starts-wide? b) cols))

(defn- screen-joint [grid cols a b]
  (tg/run-on (tg/row-width (get grid a)) (tg/row-starts-wide? (get grid b)) cols))

(defn- history-view
  [lines cols wrap]
  (list
   [:div.kaj-history {:key "history"}
    (for [[i grp] (map-indexed vector (if wrap
                                        (tg/logical-lines lines (partial history-joint cols))
                                        (map vector lines)))]
      [:div.kaj-hline {:key i}
       (let [t (apply str (first grp) (mapcat (fn [[a b]] [(history-joint cols a b) b]) (partition 2 1 grp)))]
         (if (seq t) t " "))])]
   [:div.kaj-live-mark {:key "mark"} "screen"]))

(defn grid->plain-text
  "Extract clean plain UTF-8 lines from optional HISTORY + GRID up to ROWS,
  joining wrapped lines when WRAP is true."
  [{:keys [grid rows cols history pane-id wrap]}]
  (let [hist-lines (when (and (seq (:lines history)) (= pane-id (:pane history)))
                     (if wrap
                       (map (fn [grp]
                              (apply str (first grp)
                                     (mapcat (fn [[a b]] [(history-joint cols a b) b]) (partition 2 1 grp))))
                            (tg/logical-lines (:lines history) (partial history-joint cols)))
                       (:lines history)))
        shown (tg/shown-rows grid rows -1 false)
        row-txt (fn [r] (apply str (map :text (tg/row-segments (get grid r) nil))))
        screen-lines (if wrap
                       (map (fn [grp]
                              (apply str (row-txt (first grp))
                                     (mapcat (fn [[a b]]
                                               [(let [j (screen-joint grid cols a b)] (if (= " " j) " " ""))
                                                (row-txt b)])
                                             (partition 2 1 grp))))
                            (tg/logical-lines shown (partial screen-joint grid cols)))
                       (map row-txt shown))]
    (str/join "\n" (concat hist-lines screen-lines))))

(defn- flash-copied! [note]
  (swap! tstate assoc :copied true :copied-note note)
  (js/setTimeout #(swap! tstate assoc :copied false :copied-note nil) 1500))

(defn- copy-text! [txt note]
  (when (and (seq txt) (.-clipboard js/navigator))
    (-> (.writeText (.-clipboard js/navigator) txt)
        (.then (fn [_] (flash-copied! note)))
        (.catch (fn [_] nil)))))

(defn- copy-output! []
  (copy-text! (grid->plain-text @tstate) "Copied screen"))

(defn- copy-errors! []
  (let [lines (str/split-lines (grid->plain-text @tstate))
        hits (filter #(re-find #"(?i)\b(error|failed|panic|exception|fatal)\b" %) lines)
        txt (if (seq hits) (str/join "\n" (take-last 30 hits)) (grid->plain-text @tstate))]
    (copy-text! txt (if (seq hits) (str "Copied " (count hits) " err") "Copied screen"))))

(defn- group-plain-text [grid cols grp]
  (let [row-txt (fn [r] (apply str (map :text (tg/row-segments (get grid r) nil))))]
    (apply str (row-txt (first grp))
           (mapcat (fn [[a b]]
                     [(let [j (screen-joint grid cols a b)] (if (= " " j) " " ""))
                      (row-txt b)])
                   (partition 2 1 grp)))))

(defn- cancel-press! []
  (when-let [t @press-timer]
    (js/clearTimeout t)
    (reset! press-timer nil)))

(defn- start-row-press! [grid cols grp]
  (cancel-press!)
  (reset! press-timer
          (js/setTimeout
           (fn []
             (reset! press-timer nil)
             (let [txt (str/trim (group-plain-text grid cols grp))]
               (when (seq txt)
                 (copy-text! txt "Copied line"))))
           480)))

(defn- paste-from-clipboard! []
  (if (and (.-clipboard js/navigator) (.-readText (.-clipboard js/navigator)))
    (-> (.readText (.-clipboard js/navigator))
        (.then (fn [txt]
                 (when (and (string? txt) (pos? (.-length txt)))
                   (send-paste! txt))))
        (.catch (fn [_]
                  (swap! tstate assoc :error "Clipboard read blocked — paste in the command box or live keyboard."))))
    (swap! tstate assoc :error "Clipboard API unavailable — paste in the command box.")))

(defn- run-app-command! [{:keys [kind bytes text op label]}]
  (swap! tstate assoc :sec-open false)
  (case kind
    :send (do (when (str/ends-with? bytes "\r") (learn-command! label))
              (send-input! bytes))
    :fill (do (swap! tstate assoc :input text)
              (when-let [el @cmd-input-ref]
                (js/setTimeout #(.focus el) 0)))
    :local (case op
             :scroll-up (do (reset! stuck false)
                            (load-history!)
                            (when-let [el @screen-ref]
                              (set! (.-scrollTop el) (max 0 (- (.-scrollTop el) (.-clientHeight el))))))
             :copy-errors (copy-errors!)
             :new-tab (ctl! "tab.new" nil)
             nil)
    nil))

(defn- screen-view [{:keys [grid rows cols cursor-x cursor-y cursor-vis wrap font-px pane-id last-gen history predict predict-echo-ok]}]
  (let [overlay (tg/predict-overlay predict {:gen last-gen :cursor-x cursor-x :cursor-y cursor-y
                                             :cols cols :rows rows :predict-echo-ok? predict-echo-ok})]
    [:div.kaj-screen
     {:class (if wrap "wrap" "cols")
      :style {:font-size (str font-px "px")}
      :data-pane (str pane-id)
      :data-gen (str last-gen)
      :replicant/on-mount (fn [{:replicant/keys [node]}] (reset! screen-ref node) (follow! node))
      :replicant/on-update (fn [{:replicant/keys [node]}] (follow! node))
      :replicant/on-unmount (fn [_] (cancel-press!) (reset! screen-ref nil))
      :on {:scroll (fn [e] (cancel-press!) (on-scroll! (.-currentTarget e)))}}
     (when (and (seq (:lines history)) (= pane-id (:pane history)))
       (history-view (:lines history) cols wrap))
     (if (empty? grid)
       [:p.kaj-wait "Waiting for the pane…"]
       (let [shown (tg/shown-rows grid rows cursor-y cursor-vis)]
         (for [grp (if wrap
                     (tg/logical-lines shown (partial screen-joint grid cols))
                     (map vector shown))]
           [:div.kaj-line {:key (first grp)
                           :on {:touchstart (fn [_] (start-row-press! grid cols grp))
                                :touchmove (fn [_] (cancel-press!))
                                :touchend (fn [_] (cancel-press!))
                                :touchcancel (fn [_] (cancel-press!))}}
            (for [[r nxt] (map vector grp (concat (rest grp) [nil]))]
              (row-view grid cursor-x cursor-y cursor-vis overlay wrap r (when nxt (screen-joint grid cols r nxt))))])))]))

(defn- reader-view [{:keys [pane-id last-gen] :as ts}]
  (let [plain (grid->plain-text ts)]
    [:article.kaj-reader.md
     {:data-mode "reader"
      :data-pane (str pane-id)
      :data-gen (str last-gen)}
     (if (str/blank? plain)
       [:p.kaj-wait "Waiting for the pane…"]
       (into [:div.kaj-reader-body] (md/render plain app/highlighted)))]))

(defn- kbd-sink []
  [:input.kaj-kbd-sink
   {:type "text"
    :aria-label "Terminal keyboard input"
    :autocomplete "off"
    :autocorrect "off"
    :autocapitalize "off"
    :spellcheck false
    :replicant/on-mount (fn [{:replicant/keys [node]}] (reset! kbd-ref node))
    :replicant/on-unmount (fn [_] (reset! kbd-ref nil))
    :on {:focus (fn [_] (swap! tstate assoc :kbd-live true))
         :blur (fn [_] (swap! tstate assoc :kbd-live false))
         :paste (fn [e]
                  (.preventDefault e)
                  (when-let [cd (.-clipboardData e)]
                    (let [txt (.getData cd "text")]
                      (when (and (string? txt) (pos? (.-length txt)))
                        (send-paste! txt)))))
         :input (fn [e]
                  (let [el (.-target e)
                        v (.-value el)]
                    (set! (.-value el) "")
                    (when (pos? (.-length v))
                      (send-input! (encode-text v (active-mods)))
                      (clear-once-mods!))))
         :keydown (fn [e]
                    (when-let [vt (keydown->vt e)]
                      (.preventDefault e)
                      (send-input! vt)
                      (clear-once-mods!)))}}])

(defn- mod-chip [k label state]
  [:button.chip.kaj-mod
   {:key (name k)
    :type "button"
    :class (case state :once "mod-once" :lock "mod-lock" nil)
    :aria-pressed (if (= :off state) "false" "true")
    :on {:mousedown keep-kbd-focus
         :click (fn [_] (toggle-mod! k))}}
   (case state
     :once (list label [:span.kaj-mark " •"])
     :lock (list label [:span.kaj-mark " ⇪"])
     label)])

(defn- key-btn [lbl on-tap & [extra-class]]
  [:button.chip.kaj-key
   {:key lbl
    :type "button"
    :class extra-class
    :on {:mousedown keep-kbd-focus
         :click (fn [_] (on-tap))}}
   lbl])

(def ^:private more-shortcuts
  [["^C" "\u0003"] ["^D" "\u0004"] ["^Z" "\u001a"] ["^L" "\u000c"]
   ["^A" "\u0001"] ["^E" "\u0005"] ["^R" "\u0012"] ["^U" "\u0015"]
   ["^W" "\u0017"] ["^K" "\u000b"] ["^P" "\u0010"] ["^N" "\u000e"]
   ["Alt+Spc" "\u001b "] ["S-Tab" "\u001b[Z"]])

(def ^:private more-nav-keys
  [["Home" "Home"] ["End" "End"] ["PgUp" "PageUp"] ["PgDn" "PageDown"]
   ["Del" "Delete"] ["Ins" "Insert"] ["Space" "Space"]])

(def ^:private shell-symbols
  ["/" "-" "|" "~" "`" "\\" "_" "$" "*" "&" ";" ":" "=" "<" ">" "[" "]" "{" "}" "\"" "'"])

(def ^:private fn-keys
  ["F1" "F2" "F3" "F4" "F5" "F6" "F7" "F8" "F9" "F10" "F11" "F12"])

(defn- drawer-view [{:keys [drawer]}]
  (when drawer
    [:div.kaj-drawer
     [:div.kaj-drawer-tabs
      (for [[tab lbl] [[:more "Shortcuts"] [:sym "Symbols"] [:fn "F1–F12"]]]
        [:button.chip.kaj-mini
         {:key (name tab)
          :type "button"
          :class (when (= drawer tab) "on")
          :on {:mousedown keep-kbd-focus
               :click (fn [_] (swap! tstate assoc :drawer tab))}}
         lbl])
      [:button.chip.kaj-mini.kaj-drawer-close
       {:type "button"
        :aria-label "Close extra keys"
        :on {:mousedown keep-kbd-focus
             :click (fn [_] (swap! tstate assoc :drawer nil))}}
       "✕"]]
     (case drawer
       :more
       [:div.kaj-drawer-body.kaj-shortcuts
        [:div.kaj-drawer-row
         (for [[lbl seq-str] more-shortcuts]
           (key-btn lbl #(do (send-input! seq-str) (clear-once-mods!))))]
        [:div.kaj-drawer-row
         (for [[lbl kname] more-nav-keys]
           (key-btn lbl #(send-named-key! kname)))
         (key-btn "Paste" paste-from-clipboard! "kaj-act")]]

       :sym
       [:div.kaj-drawer-row
        (for [sym shell-symbols]
          (key-btn sym #(send-char-with-mods! sym) "kaj-sym"))]

       :fn
       [:div.kaj-drawer-row.kaj-fns
        (for [fk fn-keys]
          (key-btn fk #(send-named-key! fk)))]

       nil)]))

(defn- mod-banner [{:keys [ctrl alt shift]}]
  (let [parts (cond-> []
                (not= :off ctrl) (conj (if (= :lock ctrl) "Ctrl ⇪" "Ctrl"))
                (not= :off alt) (conj (if (= :lock alt) "Alt ⇪" "Alt"))
                (not= :off shift) (conj (if (= :lock shift) "Shift ⇪" "Shift")))]
    (when (seq parts)
      [:div.kaj-mod-banner
       [:span (str (str/join " + " parts) " armed — tap a key or type in ⌨")]
       [:button.link {:type "button"
                      :on {:mousedown keep-kbd-focus
                           :click (fn [_] (swap! tstate assoc :mods default-mods))}}
        "Clear"]])))

(defn- view-group
  [label & controls]
  (into [:div.kaj-group [:span.kaj-glabel label]] controls))

(defn- choice
  [on class label pick!]
  [:button.chip {:type "button"
                 :class (cond-> [class] on (conj "on"))
                 :aria-pressed (str (boolean on))
                 :on {:click (fn [_] (pick!))}}
   label])

(defn- show-as! [mode] (swap! tstate assoc :view-mode mode :view-open false))

(defn- set-wrap! [wrap]
  (swap! tstate assoc :wrap wrap :view-mode :screen)
  (reset! stuck true)
  (save-prefs!))

(defn- cmd-dock-view [{:keys [app-kind cmd-freq sec-open auto-cmds]}]
  (when auto-cmds
    (let [now-s (/ (js/Date.now) 1000.0)
          cmds (tg/dock-commands app-kind cmd-freq now-s)
          secs (tg/secondary-commands app-kind)]
      [:div.kaj-cmd-dock
       [:div.kaj-cmd-strip
        [:button.chip.kaj-app-badge
         {:type "button"
          :class (when (and sec-open (seq secs)) "on")
          :aria-expanded (str (boolean (and sec-open (seq secs))))
          :on {:mousedown keep-kbd-focus
               :click (fn [_] (when (seq secs) (swap! tstate update :sec-open not)))}}
         (str (tg/app-badge app-kind) (when (seq secs) (if sec-open " ▴" " ▾")))]
        (for [c cmds]
          [:button.chip.kaj-cmd-chip
           {:key (:label c)
            :type "button"
            :on {:mousedown keep-kbd-focus
                 :click (fn [_] (run-app-command! c))}}
           (tg/command-title c)])]
       (when (and sec-open (seq secs))
         [:div.kaj-cmd-strip.kaj-sec-row
          (for [c secs]
            [:button.chip.kaj-cmd-chip.kaj-sec-chip
             {:key (str "sec-" (:label c))
              :type "button"
              :on {:mousedown keep-kbd-focus
                   :click (fn [_] (run-app-command! c))}}
             (tg/command-title c)])])])))

(defn- set-auto-cmds! [on?]
  (swap! tstate assoc :auto-cmds on? :sec-open false)
  (save-prefs!))

(defn view [_app-state]
  (let [ts @tstate
        tabs (get-in ts [:status :tabs])
        has-table? (boolean (table-cols (:table ts)))
        table-total (or (get-in ts [:table :total]) (count (get-in ts [:table :rows])))
        mode (if (and (= :table (:view-mode ts)) (not has-table?))
               :screen
               (:view-mode ts))
        mods (:mods ts)
        drawer (:drawer ts)]
    [:section.list.kaj-term
     [:header.masthead
      [:button.back {:type "button" :on {:click #(app/back!)}} "‹ Inbox"]
      [:h1 "Term"]
      (when-let [note (:copied-note ts)]
        [:span.kaj-copied-pill note])
      [:span.kaj-status
       {:class (cond (:connected ts) "on" (:reconnecting ts) "wait" :else "off")
        :title (str (name (or (:transport ts) :none)) " g" (:last-gen ts) " " (tg/app-badge (:app-kind ts)))}
       (cond (:reconnecting ts) "Reconnecting…" (:connected ts) "Live" :else "Offline")]
      [:button.kaj-view-btn {:type "button"
                             :aria-expanded (str (boolean (:view-open ts)))
                             :on {:click (fn [_] (swap! tstate update :view-open not))}}
       "View"]]

     [:div.chips.kaj-tabs
      (for [[idx t] (map-indexed vector tabs)]
        [:button.chip {:key (:id t)
                       :type "button"
                       :data-pane (str (:id t))
                       :class (when (= (:id t) (:pane-id ts)) "on")
                       :on {:click (fn [_]
                                     (subscribe-pane! (:id t))
                                     (ctl! "tab.select" (inc idx)))}}
         (list [:b.kaj-num (inc idx)] " " (:title t))])
      [:button.chip.kaj-new {:type "button" :aria-label "New tab" :on {:click (fn [_] (ctl! "tab.new" nil))}} "+"]]

     [:div.kaj-view-sheet {:class (when (:view-open ts) "open")
                           :on {:click (fn [e] (when (= (.-target e) (.-currentTarget e))
                                                 (swap! tstate assoc :view-open false)))}}
      [:div.chips.kaj-view-bar
       [:div.kaj-sheet-top [:h2 "View"]
        [:button {:type "button" :on {:click (fn [_] (swap! tstate assoc :view-open false))}} "Done"]]
       (view-group "Show as"
                   (choice (= :screen mode) "kaj-screen-chip" "Screen" #(show-as! :screen))
                   (choice (= :reader mode) "kaj-reader-chip" "Reader" #(show-as! :reader))
                   (when has-table? (choice (= :table mode) "kaj-table-chip" (str "Table (" table-total ")") #(show-as! :table))))
       (view-group "Lines"
                   (choice (:wrap ts) "kaj-wrap" "Wrap" #(set-wrap! true))
                   (choice (not (:wrap ts)) "kaj-cols" "Columns" #(set-wrap! false)))
       (view-group "Commands"
                   (choice (:auto-cmds ts) "kaj-cmds-on" "Auto" #(set-auto-cmds! true))
                   (choice (not (:auto-cmds ts)) "kaj-cmds-off" "Off" #(set-auto-cmds! false)))
       (view-group (cond (:history-loading ts) "History…"
                         (:history ts) (str "History (" (count (get-in ts [:history :lines])) ")")
                         :else "History")
                   (choice (:history ts) "kaj-history-on" "On" #(when-not (:history @tstate) (load-history!)))
                   (choice (not (:history ts)) "kaj-history-off" "Off" #(swap! tstate assoc :history nil)))
       (view-group "Text size"
                   [:button.chip.kaj-smaller {:type "button" :aria-label "Smaller text"
                                              :on {:click (fn [_] (set-font! -1))}} "A−"]
                   [:span.kaj-font (str (:font-px ts) "px")]
                   [:button.chip.kaj-bigger {:type "button" :aria-label "Larger text"
                                             :on {:click (fn [_] (set-font! 1))}} "A+"])
       (view-group "Pane size"
                   [:button.chip.kaj-mini.kaj-copy
                    {:type "button"
                     :class (when (:copied ts) "on")
                     :on {:click (fn [_] (copy-output!))}}
                    (if (:copied ts) "Copied" "Copy the screen")]
                   [:span.kaj-size (str (:cols ts) "×" (:rows ts))])]]

     (when-let [err (:error ts)] [:p.kaj-err err])

     [:div.kaj-screen-wrap
      (kbd-sink)
      (case mode
        :table (table-view ts)
        :reader (reader-view ts)
        (screen-view ts))]

     (cmd-dock-view ts)

     (mod-banner mods)

     [:div.kaj-keys
      (mod-chip :ctrl "Ctrl" (:ctrl mods))
      (mod-chip :alt "Alt" (:alt mods))
      (mod-chip :shift "Shift" (:shift mods))
      (key-btn "Esc" #(send-named-key! "Escape"))
      (key-btn (if (not= :off (:shift mods)) "S-Tab" "Tab") #(send-named-key! "Tab"))
      (key-btn "^C" #(do (send-input! "\u0003") (clear-once-mods!)))
      (key-btn "⌫" #(send-named-key! "Backspace"))
      (key-btn "←" #(send-named-key! "ArrowLeft"))
      (key-btn "↑" #(send-named-key! "ArrowUp"))
      (key-btn "↓" #(send-named-key! "ArrowDown"))
      (key-btn "→" #(send-named-key! "ArrowRight"))
      (key-btn "Enter" #(send-named-key! "Enter") "kaj-enter")
      (key-btn (if drawer "Less" "More")
               #(swap! tstate update :drawer (fn [d] (if d nil :more)))
               (if drawer "kaj-more-pin on" "kaj-more-pin"))]

     (drawer-view ts)

     [:form.kaj-cmdbar
      {:on {:submit (fn [e] (.preventDefault e) (send-line!))}}
      [:button.kaj-kbd-btn
       {:type "button"
        :class (when (:kbd-live ts) "on")
        :aria-label "Toggle live keyboard"
        :title "Live key-by-key keyboard"
        :on {:click (fn [_] (toggle-kbd!))}}
       (if (:kbd-live ts) "⌨ Live" "⌨")]
      [:input.kaj-cmd-input
       {:type "text"
        :value (:input ts)
        :placeholder "Type command…"
        :autocomplete "off"
        :autocapitalize "off"
        :spellcheck false
        :replicant/on-mount (fn [{:replicant/keys [node]}] (reset! cmd-input-ref node))
        :replicant/on-unmount (fn [_] (reset! cmd-input-ref nil))
        :on {:input (fn [e] (swap! tstate assoc :input (.. e -target -value)))}}]
      [:button.send {:type "submit"} "Send"]]]))

(defn route! [_sub]
  (swap! tstate assoc :view-open false)
  (swap! ws-conn assoc :backoff-ms min-backoff-ms)
  (connect-ws!))

(defonce listeners-installed
  (do
    (.addEventListener js/document "visibilitychange"
                       (fn [_]
                         (when-let [pt (:probe-timer @ws-conn)]
                           (js/clearTimeout pt)
                           (swap! ws-conn assoc :probe-timer nil))
                         (if (term-active?)
                           (let [pid (:pane-id @tstate)]
                             ;; Always fetch a fresh frame in parallel on wake so
                             ;; a zombie iOS WebSocket never delays latest output.
                             (fetch-json! (str "/api/kaj/pane/" pid "/frame") apply-frame!)
                             (if (ws-open?)
                               (let [sent-at (js/Date.now)]
                                 (ws-send-json! {:type "frame"})
                                 (swap! ws-conn assoc :probe-timer
                                        (js/setTimeout
                                         (fn []
                                           (when (and (term-active?) (< (:last-msg-at @ws-conn 0) sent-at))
                                             (swap! ws-conn assoc :backoff-ms min-backoff-ms)
                                             (connect-ws!)))
                                         2000)))
                               (do
                                 (swap! ws-conn assoc :backoff-ms min-backoff-ms)
                                 (connect-ws!))))
                           (do
                             (stop-fallback-poll!)
                             (clear-reconnect-timer!)))))
    (.addEventListener js/window "online"
                       (fn [_]
                         (when (term-active?)
                           (fetch-json! (str "/api/kaj/pane/" (:pane-id @tstate) "/frame") apply-frame!)
                           (swap! ws-conn assoc :backoff-ms min-backoff-ms)
                           (connect-ws!))))
    (add-watch tstate ::render (fn [_ _ _ _] (swap! app/state assoc :kaj-tick (js/Date.now))))
    true))

(swap! app/lazy assoc :term {:view view :route! route!})
(route! (second (:view @app/state)))
