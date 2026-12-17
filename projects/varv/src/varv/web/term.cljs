(ns varv.web.term
  "Lazy-loaded Scittle + Replicant terminal tab speaking Kaj's compact binary
  cell-grid delta wire format (Section 5.2) and native structured skal tables
  over varv.web's Tailscale-authenticated proxy."
  (:require [clojure.string :as str]
            [varv.web.app :as app]))

(defonce tstate
  (atom {:status nil
         :pane-id 1
         :connected false
         :reconnecting false
         :fit-to-phone false
         :last-gen 0
         :cols 120
         :rows 40
         :grid {}
         :table nil
         :sort-col nil
         :sort-desc false
         :input ""
         :error nil}))

(defn- b64->bytes [b64]
  (let [bin (js/atob b64)
        n (.-length bin)
        arr (js/Uint8Array. n)]
    (dotimes [i n]
      (aset arr i (.charCodeAt bin i)))
    arr))

(defn decode-delta
  "Decode Kaj's 20-byte binary PhoneDeltaHeader + RLE RowDelta runs via DataView."
  [b64]
  (let [bytes (b64->bytes b64)
        dv (js/DataView. (.-buffer bytes) (.-byteOffset bytes) (.-byteLength bytes))]
    (when (>= (.-byteLength dv) 20)
      (let [pane-id (.getUint16 dv 0 true)
            gen (+ (.getUint32 dv 2 true) (* 4294967296 (.getUint32 dv 6 true)))
            cols (.getUint16 dv 10 true)
            rows (.getUint16 dv 12 true)
            cursor-x (.getInt16 dv 14 true)
            cursor-y (.getInt16 dv 16 true)
            flags (.getUint8 dv 18)
            changed (.getUint8 dv 19)
            dec (js/TextDecoder. "utf-8")]
        (loop [i 0 pos 20 acc {}]
          (if (or (>= i changed) (> (+ pos 4) (.-byteLength dv)))
            {:pane-id pane-id :gen gen :cols cols :rows rows
             :cursor-x cursor-x :cursor-y cursor-y :flags flags
             :keyframe? (not (zero? (bit-and flags 1)))
             :rows-map acc}
            (let [row-idx (.getUint16 dv pos true)
                  run-count (.getUint16 dv (+ pos 2) true)]
              (let [[next-pos runs]
                    (loop [r 0 p (+ pos 4) rvec []]
                      (if (or (>= r run-count) (> (+ p 12) (.-byteLength dv)))
                        [p rvec]
                        (let [fg (.getUint32 dv p true)
                              bg (.getUint32 dv (+ p 4) true)
                              attrs (.getUint16 dv (+ p 8) true)
                              tlen (.getUint16 dv (+ p 10) true)
                              end (+ p 12 tlen)
                              txt (if (<= end (.-byteLength dv))
                                    (.decode dec (.subarray bytes (+ p 12) end))
                                    "")]
                          (recur (inc r) end (conj rvec {:fg fg :bg bg :attrs attrs :text txt})))))]
                (recur (inc i) next-pos (assoc acc row-idx runs))))))))))

(defn- apply-frame! [data]
  (when (:ok data)
    (let [decoded (when-let [b64 (:delta_b64 data)] (decode-delta b64))]
      (swap! tstate
             (fn [s]
               (cond-> (assoc s :connected true :reconnecting false :error nil
                              :table (or (:table data) (:table s)))
                 decoded
                 (assoc :last-gen (:gen decoded)
                        :cols (:cols decoded)
                        :rows (:rows decoded)
                        :grid (if (:keyframe? decoded)
                                (:rows-map decoded)
                                (merge (:grid s) (:rows-map decoded))))))))))

(defn- fetch-json! [url on-ok]
  (-> (js/fetch url #js {:credentials "same-origin"})
      (.then (fn [r] (.json r)))
      (.then (fn [j] (on-ok (js->clj j :keywordize-keys true))))
      (.catch (fn [e] (swap! tstate assoc :connected false :reconnecting true :error (str e))))))

(defn sync-status! []
  (fetch-json! "/api/kaj/status"
               (fn [res]
                 (if (:ok res)
                   (let [tabs (:tabs res)
                         active (get tabs (or (:active res) 0))
                         pid (or (:id active) (:pane-id @tstate) 1)]
                     (swap! tstate assoc :status res :pane-id pid :connected true :error nil)
                     (fetch-json! (str "/api/kaj/pane/" pid "/frame") apply-frame!))
                   (swap! tstate assoc :connected false :error (or (:error res) "kaj offline"))))))

(defn ctl! [op arg]
  (-> (js/fetch "/api/kaj/ctl"
                #js {:method "POST"
                     :credentials "same-origin"
                     :headers #js {"content-type" "application/json"}
                     :body (js/JSON.stringify (clj->js (cond-> {:op op} (some? arg) (assoc :arg arg))))})
      (.then (fn [_] (sync-status!)))
      (.catch (fn [e] (swap! tstate assoc :error (str e))))))

(defn send-input! [text]
  (let [pid (:pane-id @tstate)]
    (-> (js/fetch "/api/kaj/input"
                  #js {:method "POST"
                       :credentials "same-origin"
                       :headers #js {"content-type" "application/json"}
                       :body (js/JSON.stringify #js {:pane_id pid :text text})})
        (.then (fn [_]
                 (js/setTimeout #(fetch-json! (str "/api/kaj/pane/" pid "/frame") apply-frame!) 60)))
        (.catch (fn [e] (swap! tstate assoc :error (str e)))))))

(defn- send-line! []
  (let [txt (:input @tstate)]
    (swap! tstate assoc :input "")
    (send-input! (str txt "\r"))))

(defn- sorted-table [{:keys [cols rows]} sort-col sort-desc]
  (if (and sort-col (seq rows))
    (let [cmp (fn [a b] (compare (str (nth a sort-col "")) (str (nth b sort-col ""))))
          s (sort cmp rows)]
      {:cols cols :rows (if sort-desc (reverse s) s)})
    {:cols cols :rows rows}))

(defn- table-view [{:keys [table sort-col sort-desc]}]
  (when (and table (seq (:cols table)))
    (let [{:keys [cols rows]} (sorted-table table sort-col sort-desc)]
      [:div.kaj-table
       [:h2 "Structured skal value (" (or (:total table) (count rows)) " rows)"]
       [:div.table-wrap
        [:table
         [:thead
          [:tr
           (for [[ci col] (map-indexed vector cols)]
             [:th {:key ci
                   :on {:click (fn [_]
                                 (swap! tstate (fn [s]
                                                 (if (= (:sort-col s) ci)
                                                   (update s :sort-desc not)
                                                   (assoc s :sort-col ci :sort-desc false)))))}}
              col (when (= sort-col ci) (if sort-desc " ↓" " ↑"))])]]
         [:tbody
          (for [[ri row] (map-indexed vector rows)]
            [:tr {:key ri}
             (for [[ci cell] (map-indexed vector row)]
               [:td {:key ci} (str cell)])])]]]])))

(defn- grid-text [grid rows]
  (str/join "\n"
            (for [r (range (min (or rows 40) 80))]
              (if-let [runs (get grid r)]
                (str/trimr (apply str (map :text runs)))
                ""))))

(defn view [_app-state]
  (let [ts @tstate
        tabs (get-in ts [:status :tabs])]
    [:section.list.kaj-term
     [:header.lh
      [:a.link {:href "#" :on {:click (fn [e] (.preventDefault e) (app/go! "#"))}} "← varv"]
      [:h1 "kaj"]
      [:span.muted (cond (:reconnecting ts) "Reconnecting…"
                         (:connected ts) (str "gen " (:last-gen ts))
                         :else "Offline")]
      [:button.chip {:on {:click (fn [_] (ctl! "tab.new" nil))}} "+ Tab"]
      [:button.chip {:class (when (:fit-to-phone ts) "on")
                     :on {:click (fn [_] (swap! tstate update :fit-to-phone not))}}
       (if (:fit-to-phone ts) "Fit: Phone" "Fit: Laptop")]]
     (when (seq tabs)
       [:div.chips
        (for [[idx t] (map-indexed vector tabs)]
          [:button.chip {:key (:id t)
                         :class (when (= (:id t) (:pane-id ts)) "on")
                         :on {:click (fn [_]
                                       (swap! tstate assoc :pane-id (:id t))
                                       (ctl! "tab.select" (inc idx)))}}
           (str (inc idx) ": " (:title t))])])
     (when-let [err (:error ts)] [:p.empty err])
     (table-view ts)
     [:pre.kaj-grid {:style {:overflow-x "auto" :font-family "ui-monospace,monospace" :font-size "12px"
                             :background "#1e1e2e" :color "#cdd6f4" :padding "10px" :border-radius "8px"}}
      (let [txt (grid-text (:grid ts) (:rows ts))]
        (if (str/blank? txt) "Waiting for SGTG v2 / kaj frame…" txt))]
     [:div.chips {:style {:margin-top "8px"}}
      (for [[lbl seq-str] [["Esc" "\u001b"] ["Tab" "\t"] ["Ctrl+C" "\u0003"] ["Ctrl+D" "\u0004"]
                           ["↑" "\u001b[A"] ["↓" "\u001b[B"] ["Enter" "\r"]]]
        [:button.chip {:key lbl :on {:click (fn [_] (send-input! seq-str))}} lbl])]
     [:form {:style {:display "flex" :gap "8px" :margin-top "8px"}
             :on {:submit (fn [e] (.preventDefault e) (send-line!))}}
      [:input {:type "text"
               :value (:input ts)
               :placeholder "Type command to send to pane…"
               :autocomplete "off"
               :autocapitalize "off"
               :spellcheck false
               :style {:flex "1" :padding "8px 10px" :border-radius "8px"
                       :background "#181825" :color "#cdd6f4" :border "1px solid #45475a"}
               :on {:input (fn [e] (swap! tstate assoc :input (.. e -target -value)))}}]
      [:button.chip {:type "submit"} "Send"]]]))

(defn route! [_sub]
  (sync-status!))

(defonce listeners-installed
  (do
    (.addEventListener js/document "visibilitychange"
                       (fn [_] (when (= "visible" (.-visibilityState js/document)) (sync-status!))))
    (.addEventListener js/window "online" (fn [_] (sync-status!)))
    (js/setInterval
     (fn []
       (when (and (= :term (first (:view @app/state)))
                  (= "visible" (.-visibilityState js/document)))
         (let [pid (:pane-id @tstate)]
           (fetch-json! (str "/api/kaj/pane/" pid "/frame") apply-frame!))))
     500)
    (add-watch tstate ::render (fn [_ _ _ _] (swap! app/state assoc :kaj-tick (js/Date.now))))
    true))

(swap! app/lazy assoc :term {:view view :route! route!})
(route! (second (:view @app/state)))
