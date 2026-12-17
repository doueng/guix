(ns varv.web.term
  "Lazy-loaded Scittle + Replicant terminal tab speaking Kaj's compact binary
  cell-grid delta wire format (Section 5.2) over binary WebSockets and rendering
  onto a HiDPI HTML5 <canvas> alongside native structured skal tables."
  (:require [app :as app]
            [clojure.string :as str]))

(def ^:private attr-bold 0x0001)
(def ^:private attr-italic 0x0002)
(def ^:private attr-wide 0x0004)
(def ^:private attr-bg-custom 0x0010)
(def ^:private attr-strikethrough 0x0020)
(def ^:private attr-overline 0x0040)
(def ^:private attr-dim 0x0080)
(def ^:private attr-underline-mask 0x0700)
(def ^:private attr-inverse 0x0800)

(def ^:private default-bg-css "#1e1e2e")
(def ^:private default-fg-css "#cdd6f4")
(def ^:private cursor-css "rgba(203, 166, 247, 0.78)")
(def ^:private cursor-border-css "#cba6f7")

(def ^:private min-backoff-ms 400)
(def ^:private max-backoff-ms 10000)
(def ^:private fallback-poll-ms 1200)

(defonce tstate
  (atom {:status nil
         :pane-id 1
         :connected false
         :reconnecting false
         :transport nil
         :fit-to-phone false
         :view-mode :canvas
         :cursor-style :block
         :last-gen 0
         :cols 120
         :rows 40
         :cursor-x 0
         :cursor-y 0
         :cursor-vis true
         :flags 0
         :has-structured-val false
         :grid {}
         :table nil
         :table-filter ""
         :sort-col nil
         :sort-desc false
         :input ""
         :error nil}))

(defonce ^:private ws-conn
  (atom {:ws nil
         :backoff-ms min-backoff-ms
         :reconnect-timer nil
         :fallback-timer nil}))

(defonce ^:private canvas-ref (atom nil))
(defonce ^:private kbd-ref (atom nil))
(defonce ^:private raf-pending (atom false))
(defonce ^:private touch-tap (atom nil))
(defonce ^:private utf8-decoder (js/TextDecoder. "utf-8"))

;; ---------------------------------------------------------------------------
;; Binary PhoneDeltaHeader + RLE RowDelta Decoding (Section 5.2)
;; ---------------------------------------------------------------------------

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
  "Decode Kaj's 20-byte binary PhoneDeltaHeader + RLE RowDelta runs via DataView.
  Accepts a raw ArrayBuffer (binary WebSocket frame), Uint8Array, or base64 string."
  [src]
  (when-let [bytes (->uint8-array src)]
    (let [dv (js/DataView. (.-buffer bytes) (.-byteOffset bytes) (.-byteLength bytes))
          blen (.-byteLength dv)]
      (when (>= blen 20)
        (let [pane-id (.getUint16 dv 0 true)
              gen (+ (.getUint32 dv 2 true) (* 4294967296 (.getUint32 dv 6 true)))
              cols (.getUint16 dv 10 true)
              rows (.getUint16 dv 12 true)
              cursor-x (.getInt16 dv 14 true)
              cursor-y (.getInt16 dv 16 true)
              flags (.getUint8 dv 18)
              changed (.getUint8 dv 19)]
          (loop [i 0 pos 20 acc {}]
            (if (or (>= i changed) (> (+ pos 4) blen))
              {:pane-id pane-id
               :gen gen
               :cols cols
               :rows rows
               :cursor-x cursor-x
               :cursor-y cursor-y
               :flags flags
               :keyframe? (not (zero? (bit-and flags 1)))
               :cursor-vis? (not (zero? (bit-and flags 2)))
               :deflate? (not (zero? (bit-and flags 4)))
               :has-structured-val? (not (zero? (bit-and flags 8)))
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

;; ---------------------------------------------------------------------------
;; HiDPI HTML5 <canvas> Terminal Renderer
;; ---------------------------------------------------------------------------

(defn- rgba->css
  "Unpack little-endian 0xAABBGGRR u32 into a CSS rgb()/rgba() color string."
  [u32 fallback]
  (if (or (nil? u32) (zero? u32))
    fallback
    (let [r (bit-and u32 0xFF)
          g (bit-and (unsigned-bit-shift-right u32 8) 0xFF)
          b (bit-and (unsigned-bit-shift-right u32 16) 0xFF)
          a (bit-and (unsigned-bit-shift-right u32 24) 0xFF)]
      (cond
        (zero? a) fallback
        (= a 255) (str "rgb(" r "," g "," b ")")
        :else (str "rgba(" r "," g "," b "," (.toFixed (/ a 255.0) 3) ")")))))

(defn- char-count [s]
  (if (str/blank? s)
    (.-length s)
    (.-length (js/Array.from s))))

(defn- compute-font-px [canvas cols fit-to-phone?]
  (if-not fit-to-phone?
    13
    (let [wrap (.-parentElement canvas)
          avail (max 240 (- (or (when wrap (.-clientWidth wrap)) (.-innerWidth js/window) 360) 16))
          ;; Monospace advance is ~0.605 * font-px
          est (/ avail (* (max 20 cols) 0.61))]
      (js/Math.max 7 (js/Math.min 15 (js/Math.floor est))))))

(defn render-canvas!
  "Paint the current terminal grid, styles, decorations, and cursor onto CANVAS."
  [canvas]
  (when canvas
    (let [{:keys [cols rows grid cursor-x cursor-y cursor-vis cursor-style fit-to-phone]} @tstate
          cols (max 1 (or cols 80))
          rows (max 1 (or rows 24))
          dpr (or (.-devicePixelRatio js/window) 1)
          font-px (compute-font-px canvas cols fit-to-phone)
          base-font (str font-px "px ui-monospace, SFMono-Regular, Menlo, monospace")
          ctx (.getContext canvas "2d")]
      (when ctx
        (set! (.-font ctx) base-font)
        (let [cell-w (max 4.5 (.-width (.measureText ctx "M")))
              cell-h (js/Math.ceil (* font-px 1.38))
              pad-x 8
              pad-y 8
              text-y-off (js/Math.floor (* (- cell-h font-px) 0.5))
              css-w (js/Math.ceil (+ (* cols cell-w) (* 2 pad-x)))
              css-h (js/Math.ceil (+ (* rows cell-h) (* 2 pad-y)))
              px-w (js/Math.round (* css-w dpr))
              px-h (js/Math.round (* css-h dpr))]
          (when (or (not= (.-width canvas) px-w) (not= (.-height canvas) px-h))
            (set! (.-width canvas) px-w)
            (set! (.-height canvas) px-h))
          (set! (.. canvas -style -width) (str css-w "px"))
          (set! (.. canvas -style -height) (str css-h "px"))
          (.setTransform ctx dpr 0 0 dpr 0 0)
          (set! (.-fillStyle ctx) default-bg-css)
          (.fillRect ctx 0 0 css-w css-h)
          (set! (.-textBaseline ctx) "top")
          (if (empty? grid)
            (do
              (set! (.-font ctx) base-font)
              (set! (.-fillStyle ctx) "#a6adc8")
              (.fillText ctx "Waiting for SGTG v2 / kaj frame…" pad-x (+ pad-y text-y-off)))
            (do
              (dotimes [r rows]
                (when-let [runs (get grid r)]
                  (let [y (+ pad-y (* r cell-h))]
                    (loop [idx 0 col 0]
                      (when (< idx (count runs))
                        (let [{:keys [fg bg attrs text]} (nth runs idx)
                              attrs (or attrs 0)
                              txt (or text "")
                              nchars (char-count txt)
                              wide? (not (zero? (bit-and attrs attr-wide)))
                              run-cols (if wide? (* 2 nchars) nchars)
                              x (+ pad-x (* col cell-w))
                              w (* run-cols cell-w)
                              bold? (not (zero? (bit-and attrs attr-bold)))
                              italic? (not (zero? (bit-and attrs attr-italic)))
                              dim? (not (zero? (bit-and attrs attr-dim)))
                              strike? (not (zero? (bit-and attrs attr-strikethrough)))
                              overline? (not (zero? (bit-and attrs attr-overline)))
                              ul-style (unsigned-bit-shift-right (bit-and attrs attr-underline-mask) 8)
                              inverse? (not (zero? (bit-and attrs attr-inverse)))
                              bg-custom? (not (zero? (bit-and attrs attr-bg-custom)))
                              raw-fg (if inverse? bg fg)
                              raw-bg (if inverse? fg bg)
                              fg-css (rgba->css raw-fg default-fg-css)
                              bg-css (rgba->css raw-bg default-bg-css)]
                          (when (and (pos? run-cols)
                                     (or inverse? bg-custom?
                                         (and (some? raw-bg) (not (zero? raw-bg)) (not= bg-css default-bg-css))))
                            (set! (.-fillStyle ctx) bg-css)
                            (.fillRect ctx x y (js/Math.ceil (+ w 0.5)) cell-h))
                          (when (pos? (.-length txt))
                            (set! (.-font ctx)
                                  (str (when italic? "italic ")
                                       (when bold? "bold ")
                                       base-font))
                            (set! (.-globalAlpha ctx) (if dim? 0.55 1.0))
                            (set! (.-fillStyle ctx) fg-css)
                            (.fillText ctx txt x (+ y text-y-off))
                            (when (pos? ul-style)
                              (set! (.-strokeStyle ctx) fg-css)
                              (set! (.-lineWidth ctx) 1)
                              (let [uy (+ y cell-h -1.5)]
                                (.beginPath ctx)
                                (.moveTo ctx x uy)
                                (.lineTo ctx (+ x w) uy)
                                (.stroke ctx)
                                (when (= ul-style 2)
                                  (.beginPath ctx)
                                  (.moveTo ctx x (- uy 2))
                                  (.lineTo ctx (+ x w) (- uy 2))
                                  (.stroke ctx))))
                            (when strike?
                              (set! (.-strokeStyle ctx) fg-css)
                              (set! (.-lineWidth ctx) 1)
                              (let [sy (+ y (js/Math.floor (* cell-h 0.52)) 0.5)]
                                (.beginPath ctx)
                                (.moveTo ctx x sy)
                                (.lineTo ctx (+ x w) sy)
                                (.stroke ctx)))
                            (when overline?
                              (set! (.-strokeStyle ctx) fg-css)
                              (set! (.-lineWidth ctx) 1)
                              (.beginPath ctx)
                              (.moveTo ctx x (+ y 0.5))
                              (.lineTo ctx (+ x w) (+ y 0.5))
                              (.stroke ctx))
                            (set! (.-globalAlpha ctx) 1.0))
                          (recur (inc idx) (+ col run-cols))))))))
              (when (and cursor-vis
                         (number? cursor-x) (number? cursor-y)
                         (>= cursor-x 0) (< cursor-x cols)
                         (>= cursor-y 0) (< cursor-y rows))
                (let [cx (+ pad-x (* cursor-x cell-w))
                      cy (+ pad-y (* cursor-y cell-h))]
                  (if (= :bar cursor-style)
                    (do
                      (set! (.-fillStyle ctx) cursor-border-css)
                      (.fillRect ctx cx cy 2 cell-h))
                    (do
                      (set! (.-fillStyle ctx) cursor-css)
                      (.fillRect ctx cx cy (js/Math.ceil cell-w) cell-h)
                      (set! (.-strokeStyle ctx) cursor-border-css)
                      (set! (.-lineWidth ctx) 1)
                      (.strokeRect ctx (+ cx 0.5) (+ cy 0.5) (max 1 (- (js/Math.ceil cell-w) 1)) (max 1 (- cell-h 1))))))))))))))

(defn- schedule-render! []
  (when (and @canvas-ref (not @raf-pending))
    (reset! raf-pending true)
    (js/requestAnimationFrame
     (fn [_]
       (reset! raf-pending false)
       (when-let [c @canvas-ref]
         (render-canvas! c))))))

;; ---------------------------------------------------------------------------
;; State Application, WebSocket Streaming & Clean HTTP Fallback
;; ---------------------------------------------------------------------------

(defn- apply-decoded! [decoded transport]
  (when decoded
    (swap! tstate
           (fn [s]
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
                    :has-structured-val (:has-structured-val? decoded)
                    :grid (if (:keyframe? decoded)
                            (:rows-map decoded)
                            (merge (:grid s) (:rows-map decoded))))))
    (schedule-render!)))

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
                     (swap! tstate assoc :status res :pane-id pid :connected true :transport :http :error nil)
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

(declare connect-ws!)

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
        (swap! tstate
               (fn [s]
                 (let [tabs (:tabs msg)
                       cur-pid (:pane-id s)
                       has-cur? (some #(= cur-pid (:id %)) tabs)
                       active (get tabs (or (:active msg) 0))
                       pid (if has-cur? cur-pid (or (:id active) cur-pid 1))]
                   (assoc s :status msg :pane-id pid :connected true :reconnecting false :error nil))))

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
         :table nil
         :table-filter ""
         :sort-col nil
         :sort-desc false)
  (schedule-render!)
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

(defn send-input! [text]
  (when (and (string? text) (pos? (.-length text)))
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

(defn- send-line! []
  (let [txt (:input @tstate)]
    (swap! tstate assoc :input "")
    (send-input! (str txt "\r"))))

(defn- focus-kbd! []
  (when-let [el @kbd-ref]
    (try
      (.focus el #js {:preventScroll true})
      (catch :default _
        (.focus el)))))

(defn- keydown->vt [e]
  (let [k (.-key e)
        ctrl? (.-ctrlKey e)]
    (cond
      (and ctrl? (= 1 (.-length k)))
      (let [code (.charCodeAt (.toLowerCase k) 0)]
        (when (and (>= code 97) (<= code 122))
          (js/String.fromCharCode (- code 96))))
      (= k "Enter") "\r"
      (= k "Backspace") "\u007f"
      (= k "Tab") "\t"
      (= k "Escape") "\u001b"
      (= k "ArrowUp") "\u001b[A"
      (= k "ArrowDown") "\u001b[B"
      (= k "ArrowRight") "\u001b[C"
      (= k "ArrowLeft") "\u001b[D"
      (= k "Home") "\u001b[H"
      (= k "End") "\u001b[F"
      :else nil)))

;; ---------------------------------------------------------------------------
;; Structured skal Table / Card View (Filtering, Numeric/Text Sort, H-Scroll)
;; ---------------------------------------------------------------------------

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

;; ---------------------------------------------------------------------------
;; Main View
;; ---------------------------------------------------------------------------

(defn view [_app-state]
  (let [ts @tstate
        tabs (get-in ts [:status :tabs])
        has-table? (boolean (table-cols (:table ts)))
        table-total (or (get-in ts [:table :total]) (count (get-in ts [:table :rows])))
        effective-mode (if (and (= :table (:view-mode ts)) has-table?) :table :canvas)]
    [:section.list.kaj-term
     [:header.lh
      [:a.link {:href "#" :on {:click (fn [e] (.preventDefault e) (app/go! "#"))}} "← varv"]
      [:h1 "kaj"]
      [:span.kaj-status
       {:class (cond (:connected ts) "on" (:reconnecting ts) "wait" :else "off")}
       (cond (:reconnecting ts) "Reconnecting…"
             (:connected ts) (str (if (= :ws (:transport ts)) "ws " "http ") "g" (:last-gen ts))
             :else "Offline")]
      [:button.chip {:type "button" :on {:click (fn [_] (ctl! "tab.new" nil))}} "+ Tab"]
      [:button.chip {:type "button"
                     :class (when (:fit-to-phone ts) "on")
                     :on {:click (fn [_]
                                   (swap! tstate update :fit-to-phone not)
                                   (schedule-render!))}}
       (if (:fit-to-phone ts) "Fit: Phone" "Fit: Laptop")]]

     (when (seq tabs)
       [:div.chips
        (for [[idx t] (map-indexed vector tabs)]
          [:button.chip {:key (:id t)
                         :type "button"
                         :class (when (= (:id t) (:pane-id ts)) "on")
                         :on {:click (fn [_]
                                       (subscribe-pane! (:id t))
                                       (ctl! "tab.select" (inc idx)))}}
           (str (inc idx) ": " (:title t))])])

     (when has-table?
       [:div.chips.kaj-mode-bar
        [:button.chip {:type "button"
                       :class (when (= :canvas effective-mode) "on")
                       :on {:click (fn [_]
                                     (swap! tstate assoc :view-mode :canvas)
                                     (schedule-render!))}}
         "Canvas"]
        [:button.chip {:type "button"
                       :class (when (= :table effective-mode) "on")
                       :on {:click (fn [_] (swap! tstate assoc :view-mode :table))}}
         (str "Table (" table-total ")")]])

     (when-let [err (:error ts)] [:p.kaj-err err])

     (if (= :table effective-mode)
       (table-view ts)
       [:div.kaj-canvas-wrap
        [:input.kaj-kbd-sink
         {:type "text"
          :aria-label "Terminal keyboard input"
          :autocomplete "off"
          :autocorrect "off"
          :autocapitalize "off"
          :spellcheck false
          :replicant/on-mount (fn [{:replicant/keys [node]}] (reset! kbd-ref node))
          :replicant/on-unmount (fn [_] (reset! kbd-ref nil))
          :on {:input (fn [e]
                        (let [el (.-target e)
                              v (.-value el)]
                          (set! (.-value el) "")
                          (when (pos? (.-length v))
                            (send-input! v))))
               :keydown (fn [e]
                          (when-let [vt (keydown->vt e)]
                            (.preventDefault e)
                            (send-input! vt)))}}]
        [:canvas.kaj-canvas
         {:data-gen (str (:last-gen ts))
          :data-fit (if (:fit-to-phone ts) "1" "0")
          :data-pane (str (:pane-id ts))
          :data-cursor (name (:cursor-style ts))
          :replicant/on-mount (fn [{:replicant/keys [node]}]
                                (reset! canvas-ref node)
                                (render-canvas! node))
          :replicant/on-update (fn [{:replicant/keys [node]}]
                                 (reset! canvas-ref node)
                                 (render-canvas! node))
          :replicant/on-unmount (fn [_] (reset! canvas-ref nil))
          :on {:click (fn [_] (focus-kbd!))
               :touchstart (fn [e]
                             (when (= 1 (.. e -touches -length))
                               (let [t (aget (.-touches e) 0)]
                                 (reset! touch-tap {:x (.-clientX t) :y (.-clientY t)}))))
               :touchend (fn [e]
                           (when-let [{:keys [x y]} @touch-tap]
                             (reset! touch-tap nil)
                             (when-let [t (aget (.-changedTouches e) 0)]
                               (when (and (< (js/Math.abs (- (.-clientX t) x)) 10)
                                          (< (js/Math.abs (- (.-clientY t) y)) 10))
                                 (focus-kbd!)))))}}]])

     [:div.chips.kaj-keys
      (for [[lbl seq-str] [["Esc" "\u001b"] ["Tab" "\t"] ["Ctrl+C" "\u0003"] ["Ctrl+D" "\u0004"]
                           ["←" "\u001b[D"] ["↑" "\u001b[A"] ["↓" "\u001b[B"] ["→" "\u001b[C"]
                           ["Enter" "\r"]]]
        [:button.chip {:key lbl :type "button" :on {:click (fn [_] (send-input! seq-str))}} lbl])
      [:button.chip {:type "button"
                     :on {:click (fn [_]
                                   (swap! tstate update :cursor-style #(if (= :block %) :bar :block))
                                   (schedule-render!))}}
       (if (= :block (:cursor-style ts)) "Cursor: ▮" "Cursor: ▏")]]

     [:form.kaj-cmdbar
      {:on {:submit (fn [e] (.preventDefault e) (send-line!))}}
      [:input.kaj-cmd-input
       {:type "text"
        :value (:input ts)
        :placeholder "Type command to send to pane…"
        :autocomplete "off"
        :autocapitalize "off"
        :spellcheck false
        :on {:input (fn [e] (swap! tstate assoc :input (.. e -target -value)))}}]
      [:button.send {:type "submit"} "Send"]]]))

(defn route! [_sub]
  (swap! ws-conn assoc :backoff-ms min-backoff-ms)
  (connect-ws!))

(defonce listeners-installed
  (do
    (.addEventListener js/document "visibilitychange"
                       (fn [_]
                         (if (term-active?)
                           (when-not (ws-open?)
                             (swap! ws-conn assoc :backoff-ms min-backoff-ms)
                             (connect-ws!))
                           (do
                             (stop-fallback-poll!)
                             (clear-reconnect-timer!)))))
    (.addEventListener js/window "online"
                       (fn [_]
                         (when (term-active?)
                           (swap! ws-conn assoc :backoff-ms min-backoff-ms)
                           (connect-ws!))))
    (.addEventListener js/window "resize" (fn [_] (schedule-render!)))
    (add-watch tstate ::render (fn [_ _ _ _] (swap! app/state assoc :kaj-tick (js/Date.now))))
    true))

(swap! app/lazy assoc :term {:view view :route! route!})
(route! (second (:view @app/state)))
