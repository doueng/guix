(ns varv.web.term
  "Lazy-loaded Scittle + Replicant terminal tab speaking Kaj's compact binary
  cell-grid delta wire format (Section 5.2) over binary WebSockets. The grid is
  drawn as HTML (varv.web.termgrid): one line per row, colored spans, wrapped
  to the phone's width or left at the pane's columns to scroll sideways, in a
  font size the phone keeps (T571); alongside native structured skal tables."
  (:require [app :as app]
            [clojure.string :as str]
            [varv.web.termgrid :as tg]))

(def ^:private min-backoff-ms 400)
(def ^:private max-backoff-ms 10000)
(def ^:private fallback-poll-ms 1200)

(def ^:private prefs-key "varv-term")
(def ^:private font-sizes [9 10 11 12 13 14 16 18 20])

(defn- saved-prefs []
  (try (some-> (.getItem js/localStorage prefs-key) js/JSON.parse (js->clj :keywordize-keys true))
       (catch :default _ nil)))

(defonce tstate
  (atom (merge {:status nil
                :pane-id 1
                :connected false
                :reconnecting false
                :transport nil
                :wrap true
                :font-px 12
                :view-mode :screen
                :last-gen 0
                :cols 120
                :rows 40
                :cursor-x 0
                :cursor-y 0
                :cursor-vis true
                :flags 0
                :has-structured-val false
                :grid {}
                ;; kaj's scrollback above the screen: {:pane :lines :at}, or nil
                :history nil
                :history-loading false
                :table nil
                :table-filter ""
                :sort-col nil
                :sort-desc false
                :input ""
                :error nil}
               (select-keys (saved-prefs) [:wrap :font-px]))))

(defn- save-prefs! []
  (try (.setItem js/localStorage prefs-key (js/JSON.stringify (clj->js (select-keys @tstate [:wrap :font-px]))))
       (catch :default _ nil)))

(defonce ^:private ws-conn
  (atom {:ws nil
         :backoff-ms min-backoff-ms
         :reconnect-timer nil
         :fallback-timer nil}))

(defonce ^:private kbd-ref (atom nil))
(defonce ^:private screen-ref (atom nil))
;; The screen's distance from its bottom to keep when history is put above it,
;; so loading it does not move what the person is reading.
(defonce ^:private anchor (atom nil))
;; Whether the screen follows new output: true until the person scrolls up.
(defonce ^:private stuck (atom true))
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
;; State Application, WebSocket Streaming & Clean HTTP Fallback
;; ---------------------------------------------------------------------------

(defn- apply-decoded!
  "Take a decoded frame into the screen, unless it is for a pane other than
  the one shown, as a frame still in flight after a tab switch is."
  [decoded transport]
  (when (and decoded (= (str (:pane-id decoded)) (str (:pane-id @tstate))))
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
                            (merge (:grid s) (:rows-map decoded))))))))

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
                                             ;; another pane now: drop the old one's rows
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
        ;; When the shown pane has closed, show the active one: subscribe to
        ;; it, so the stream and the screen follow and none of the closed
        ;; pane's rows linger under the new tab.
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

(defn send-input! [text]
  (when (and (string? text) (pos? (.-length text)))
    ;; Typing brings the newest output back into view, as a terminal does,
    ;; though the person had scrolled up into the history.
    (reset! stuck true)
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
;; The screen: the grid as HTML
;; ---------------------------------------------------------------------------

(defn- near-bottom? [el]
  (< (- (.-scrollHeight el) (.-scrollTop el) (.-clientHeight el)) 24))

(defn- follow!
  "Keep the screen EL where the person reads: at the same distance from the
  bottom once history has gone in above, else at the newest line while it is
  following output."
  [el]
  (if-let [from-bottom @anchor]
    (do (reset! anchor nil)
        (set! (.-scrollTop el) (- (.-scrollHeight el) from-bottom)))
    (when @stuck
      (set! (.-scrollTop el) (.-scrollHeight el)))))

(def ^:private history-lines 2000)

(defn- load-history!
  "Fetch the shown pane's scrollback from kaj and put it above the screen."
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
  "Follow output only at the bottom; at the top, bring in kaj's scrollback,
  or refresh it when it is older than a few seconds."
  [el]
  (reset! stuck (near-bottom? el))
  (when (and (< (.-scrollTop el) 8) (> (.-scrollHeight el) (.-clientHeight el)))
    (let [{:keys [history]} @tstate]
      (when (or (nil? history) (> (- (js/Date.now) (:at history)) 3000))
        (load-history!)))))

(defn- segment-view [{:keys [text style cursor]}]
  [:span (cond-> {}
           cursor (assoc :class "kaj-cursor")
           (seq style) (assoc :style (tg/css (cond-> style cursor (dissoc :fg :bg)))))
   text])

(defn- row-view
  "Row R as a span; JOINT is the space a row that ran on at a trimmed space
  gives back before the next."
  [grid cursor-x cursor-y cursor-vis r joint]
  (let [segs (tg/row-segments (get grid r) (when (and cursor-vis (= r cursor-y)) cursor-x))]
    [:span.kaj-row {:key r :data-row (str r)}
     (if (seq segs) (map segment-view segs) " ")
     (when (= " " joint) " ")]))

(defn- history-joint [cols a b]
  (tg/run-on (tg/text-width a) (tg/starts-wide? b) cols))

(defn- screen-joint [grid cols a b]
  (tg/run-on (tg/row-width (get grid a)) (tg/row-starts-wide? (get grid b)) cols))

(defn- history-view
  "Kaj's scrollback rows (plain text) above the screen, joined into lines
  where a row ran on when Wrap is on."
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

(defn- screen-view [{:keys [grid rows cols cursor-x cursor-y cursor-vis wrap font-px pane-id last-gen history]}]
  [:div.kaj-screen
   {:class (if wrap "wrap" "cols")
    :style {:font-size (str font-px "px")}
    :data-pane (str pane-id)
    :data-gen (str last-gen)
    :replicant/on-mount (fn [{:replicant/keys [node]}] (reset! screen-ref node) (follow! node))
    :replicant/on-update (fn [{:replicant/keys [node]}] (follow! node))
    :replicant/on-unmount (fn [_] (reset! screen-ref nil))
    :on {:scroll (fn [e] (on-scroll! (.-currentTarget e)))
         ;; A tap opens the keyboard; selecting text to copy does not.
         :click (fn [_] (when (str/blank? (str (.getSelection js/window))) (focus-kbd!)))}}
   (when (and (seq (:lines history)) (= pane-id (:pane history)))
     (history-view (:lines history) cols wrap))
   (if (empty? grid)
     [:p.kaj-wait "Waiting for the pane…"]
     ;; With Wrap on, a row that fills the pane ran on into the next: one
     ;; line, so the phone wraps it at its own width.
     (let [shown (tg/shown-rows grid rows cursor-y cursor-vis)]
       (for [grp (if wrap
                   (tg/logical-lines shown (partial screen-joint grid cols))
                   (map vector shown))]
         [:div.kaj-line {:key (first grp)}
          (for [[r nxt] (map vector grp (concat (rest grp) [nil]))]
            (row-view grid cursor-x cursor-y cursor-vis r (when nxt (screen-joint grid cols r nxt))))])))])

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
    :on {:input (fn [e]
                  (let [el (.-target e)
                        v (.-value el)]
                    (set! (.-value el) "")
                    (when (pos? (.-length v))
                      (send-input! v))))
         :keydown (fn [e]
                    (when-let [vt (keydown->vt e)]
                      (.preventDefault e)
                      (send-input! vt)))}}])

(defn- set-font! [step]
  (swap! tstate (fn [s]
                  (let [i (or (first (keep-indexed (fn [i px] (when (>= px (:font-px s)) i)) font-sizes)) 3)]
                    (assoc s :font-px (nth font-sizes (max 0 (min (dec (count font-sizes)) (+ i step))))))))
  (save-prefs!))

(defn- status-label [ts]
  (cond (:reconnecting ts) "Reconnecting…"
        (:connected ts) (if (= :ws (:transport ts)) "Live" "Polling")
        :else "Offline"))

(def ^:private keys-row
  [["Esc" "\u001b"] ["Tab" "\t"] ["^C" "\u0003"] ["^D" "\u0004"] ["^L" "\u000c"] ["^R" "\u0012"]
   ["←" "\u001b[D"] ["↑" "\u001b[A"] ["↓" "\u001b[B"] ["→" "\u001b[C"] ["⏎" "\r"]])

(defn view [_app-state]
  (let [ts @tstate
        tabs (get-in ts [:status :tabs])
        has-table? (boolean (table-cols (:table ts)))
        table-total (or (get-in ts [:table :total]) (count (get-in ts [:table :rows])))
        mode (if (and (= :table (:view-mode ts)) has-table?) :table :screen)]
    [:section.list.kaj-term
     [:header.lh
      [:a.link {:href "#" :on {:click (fn [e] (.preventDefault e) (app/go! "#"))}} "← varv"]
      [:h1 "Term"]
      [:span.kaj-status
       {:class (cond (:reconnecting ts) "wait" (:connected ts) "on" :else "off")
        :title (str "generation " (:last-gen ts))}
       (status-label ts)]
      [:button.chip {:type "button" :on {:click (fn [_] (ctl! "tab.new" nil))}} "+ Tab"]]

     (when (seq tabs)
       [:div.chips.kaj-tabs
        (for [[idx t] (map-indexed vector tabs)]
          [:button.chip {:key (:id t)
                         :type "button"
                         :data-pane (str (:id t))
                         :class (when (= (:id t) (:pane-id ts)) "on")
                         :on {:click (fn [_]
                                       (subscribe-pane! (:id t))
                                       (ctl! "tab.select" (inc idx)))}}
           (str (inc idx) ": " (:title t))])])

     [:div.chips.kaj-view-bar
      (when has-table?
        (list
         [:button.chip {:key "screen" :type "button" :class (when (= :screen mode) "on")
                        :on {:click (fn [_] (swap! tstate assoc :view-mode :screen))}}
          "Screen"]
         [:button.chip {:key "table" :type "button" :class (when (= :table mode) "on")
                        :on {:click (fn [_] (swap! tstate assoc :view-mode :table))}}
          (str "Table (" table-total ")")]))
      [:button.chip.kaj-history-chip
       {:type "button"
        :class (when (:history ts) "on")
        :aria-pressed (str (boolean (:history ts)))
        :title "kaj's scrollback above the screen (scroll to the top to refresh)"
        :on {:click (fn [_] (if (:history ts) (swap! tstate assoc :history nil) (load-history!)))}}
       (cond (:history-loading ts) "History…"
             (:history ts) (str "History (" (count (get-in ts [:history :lines])) ")")
             :else "History")]
      [:button.chip.kaj-wrap {:type "button"
                              :class (when (:wrap ts) "on")
                              :aria-pressed (str (boolean (:wrap ts)))
                              :on {:click (fn [_] (swap! tstate update :wrap not) (reset! stuck true) (save-prefs!))}}
       "Wrap"]
      [:button.chip.kaj-smaller {:type "button" :aria-label "Smaller text"
                                 :on {:click (fn [_] (set-font! -1))}} "A−"]
      [:span.kaj-font (str (:font-px ts) "px")]
      [:button.chip.kaj-bigger {:type "button" :aria-label "Larger text"
                                :on {:click (fn [_] (set-font! 1))}} "A+"]
      [:span.kaj-size (str (:cols ts) "×" (:rows ts))]]

     (when-let [err (:error ts)] [:p.kaj-err err])

     (if (= :table mode)
       (table-view ts)
       [:div.kaj-screen-wrap
        (kbd-sink)
        (screen-view ts)])

     [:div.kaj-keys
      (for [[lbl seq-str] keys-row]
        [:button.chip {:key lbl :type "button" :on {:click (fn [_] (send-input! seq-str))}} lbl])]

     [:form.kaj-cmdbar
      {:on {:submit (fn [e] (.preventDefault e) (send-line!))}}
      [:input.kaj-cmd-input
       {:type "text"
        :value (:input ts)
        :placeholder "Command for the pane"
        :enterkeyhint "send"
        :autocomplete "off"
        :autocorrect "off"
        :autocapitalize "off"
        :spellcheck false
        :on {:input (fn [e] (swap! tstate assoc :input (.. e -target -value)))}}]
      [:button.send {:type "submit"} "Send"]]]))

(defn- disconnect!
  "Close the stream and stop polling, when the Term tab is left."
  []
  (clear-reconnect-timer!)
  (stop-fallback-poll!)
  (when-let [ws (:ws @ws-conn)]
    (swap! ws-conn assoc :ws nil)
    (try (.close ws) (catch :default _ nil)))
  (swap! tstate assoc :connected false :reconnecting false))

(defn route! [_sub]
  (reset! stuck true)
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
    (add-watch app/state ::leave
               (fn [_ _ old new]
                 (when (and (= :term (first (:view old))) (not= :term (first (:view new))))
                   (disconnect!))))
    (add-watch tstate ::render (fn [_ _ _ _] (swap! app/state assoc :kaj-tick (js/Date.now))))
    true))

(swap! app/lazy assoc :term {:view view :route! route!})
(route! (second (:view @app/state)))
