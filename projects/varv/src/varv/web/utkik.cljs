(ns utkik
  "Mobile-first & desktop Super-Agent Desk UI inside varv.web.
   Renders in the warm FT paper theme on touch screens (phone.css) and dark
   Catppuccin theme on desktop (style.css)."
  (:require [app :as app]
            [clojure.string :as str]
            [varv.web.utkik :as u]))

(def link-limits {:connect-ms 4500 :quiet-ms 18000})
(def retry-ms [300 600 1200 2500 5000])
(def store-key "varv-utkik-desk-v3")

(defn- uk [] (:utkik @app/state))
(defn- put! [& kvs] (swap! app/state update :utkik #(apply assoc % kvs)))
(defn- enc [s] (js/encodeURIComponent (str s)))

(defn- open-mission-id [{:keys [view]}]
  (when (= :utkik (first view))
    (some-> (u/sub-route (second view)) js/decodeURIComponent)))

(defn- loops-view? [{:keys [view]}]
  (and (= :utkik (first view)) (u/loops-route? (second view))))

(defn- hold! [desk-state]
  (put! :desk-state desk-state :error nil)
  (try (.setItem js/localStorage store-key (js/JSON.stringify (clj->js desk-state)))
       (catch :default _ nil)))

(defn- held []
  (try (some-> (.getItem js/localStorage store-key) js/JSON.parse (js->clj :keywordize-keys true))
       (catch :default _ nil)))

(defonce link (atom {:phase :closed :tries 0}))

(defn- close! []
  (some-> (:es @link) .close)
  (reset! link {:phase :closed :tries 0})
  (put! :live false))

(defn- lost! []
  (let [{:keys [tries]} @link]
    (close!)
    (reset! link {:phase :closed :tries (inc tries)
                  :retry-at (+ (js/Date.now) (nth retry-ms (min tries (dec (count retry-ms)))))})))

(defn- sync-once! []
  (-> (app/request "/api/utkik/state" {})
      (.then (fn [st] (hold! st) (put! :live true)))
      (.catch (fn [e] (put! :error (.-message e) :live false)))))

(defn- open! []
  (some-> (:es @link) .close)
  (let [es (js/EventSource. "/api/utkik/events")
        on (fn [event f]
             (.addEventListener es event
                                (fn [e]
                                  (when (identical? es (:es @link))
                                    (swap! link assoc :heard (js/Date.now))
                                    (f (js->clj (js/JSON.parse (.-data e)) :keywordize-keys true))))))
        live! (fn [] (swap! link assoc :tries 0) (when-not (:live (uk)) (put! :live true)))]
    (swap! link assoc :phase :connecting :at (js/Date.now) :heard nil :retry-at nil :es es)
    (set! (.-onopen es) (fn [_] (when (identical? es (:es @link))
                                  (swap! link assoc :phase :open :at (js/Date.now)))))
    (set! (.-onerror es) (fn [_] (when (identical? es (:es @link)) (lost!))))
    (on "state" (fn [st] (hold! st) (live!)))
    (on "down" (fn [{:keys [error]}] (put! :error error :live false)))
    (on "ping" (fn [_] (live!)))))

(defn- wanted? []
  (and (= :utkik (first (:view @app/state))) (not (.-hidden js/document))))

(defn- step-link! []
  (let [{:keys [phase]} @link]
    (case (u/link-step @link (js/Date.now) (wanted?) link-limits)
      :open (open!)
      :close (if (and (wanted?) (not= :closed phase)) (lost!) (close!))
      nil)))

(defn- kick! [] (close!) (when (wanted?) (sync-once!) (open!)))

(defn- post! [path body & [on-ok]]
  (put! :busy true :error nil)
  (-> (app/request path {:method "POST"
                         :headers {"Content-Type" "application/json"}
                         :body (js/JSON.stringify (clj->js body))})
      (.then (fn [r]
               (put! :busy false)
               (when (:state r) (hold! (:state r)))
               (when on-ok (on-ok r))))
      (.catch (fn [e]
                (put! :busy false :error (.-message e))))))

(defn- send-desk! [text]
  (let [t (str/trim (str text))]
    (when-not (str/blank? t)
      (put! :draft "")
      (post! "/api/utkik/desk" {:text t :source "phone"}))))

(defn- send-signal! [payload]
  (post! "/api/utkik/signal" (assoc payload :source "phone")))

(defn- goto-desk! [] (app/go! "#utkik"))
(defn- goto-loops! [] (app/go! "#utkik/loops"))
(defn- goto-mission! [mid] (app/go! (str "#utkik/m/" (enc mid))))

(defn- fetch-artifact! [lid step-idx]
  (if (and (= lid (:selected-loop (uk))) (= step-idx (:selected-step (uk))))
    (put! :selected-step nil :artifact nil)
    (do
      (put! :selected-loop lid :selected-step step-idx :artifact {:loading true})
      (-> (app/request (str "/api/utkik/loops/" (enc lid) "/step/" step-idx) {})
          (.then (fn [art] (put! :artifact art)))
          (.catch (fn [e] (put! :artifact {:error (.-message e)})))))))

(defn- run-idea-forge! []
  (post! "/api/utkik/loops/run" {:loop_kind "idea-forge" :source "phone"}
         (fn [r]
           (when (:loop-id r)
             (put! :selected-loop (:loop-id r) :selected-step nil :artifact nil)))))

(defn- dot-glyph [att]
  (case (str att)
    "needs-you" "●"
    "stuck" "!"
    "working" "○"
    "quiet" "✓"
    "·"))

(defn- render-gate-card [m busy?]
  (let [g (:gate m)]
    (when (and g (= "open" (:state g)))
      [:article.ud-gate {:replicant/key (str "gate-" (:id m) "-" (:id g))}
       [:div.ud-gate-head
        [:span.ud-badge.needs-you (str "● " (:id m) " · " (str/upper-case (str (:kind g))))]
        [:button.ud-link {:type "button" :on {:click (fn [_] (goto-mission! (:id m)))}} "Open →"]]
       [:h3.ud-gate-title (:title g)]
       (when (:details g) [:p.ud-gate-details (:details g)])
       (when (:spec g) [:pre.ud-spec (:spec g)])
       [:div.ud-actions
        (if (= "approval" (:kind g))
          [:button.ud-btn.approve {:type "button" :disabled busy?
                                   :on {:click (fn [_]
                                                 (send-signal! {:type "gate/resolve" :subject (:id m)
                                                                :data {:action "approve"
                                                                       :expected-version (:version g)
                                                                       :text "Approved from phone"}}))}}
           "Approve & Launch"]
          (for [[i opt] (map-indexed vector (or (:options g) ["Accept"]))]
            [:button.ud-btn.primary {:type "button" :replicant/key i :disabled busy?
                                     :on {:click (fn [_]
                                                   (send-signal! {:type "gate/resolve" :subject (:id m)
                                                                  :data {:action "reply"
                                                                         :expected-version (:version g)
                                                                         :text opt}}))}}
             (str (inc i) ". " opt)]))
        [:button.ud-btn.danger {:type "button" :disabled busy?
                                :on {:click (fn [_]
                                              (send-signal! {:type "gate/resolve" :subject (:id m)
                                                             :data {:action "dismiss"
                                                                    :expected-version (:version g)
                                                                    :text "Dismissed"}}))}}
         "Dismiss"]]])))

(defn- render-pill-strip [missions active-id loops? sc frozen?]
  [:nav.ud-pills {:aria-label "Missions"}
   [:button.ud-pill {:type "button" :class (when (and (nil? active-id) (not loops?)) "active")
                     :on {:click (fn [_] (goto-desk!))}}
    "Desk"]
   [:button.ud-pill {:type "button"
                     :class (str (when frozen? "stuck ") (when loops? "active"))
                     :on {:click (fn [_] (goto-loops!))}}
    [:span.ud-dot {:class (cond frozen? "stuck"
                                (pos? (:running sc 0)) "working"
                                (pos? (:awaiting-gate sc 0)) "needs-you"
                                :else "quiet")}
     (dot-glyph (cond frozen? "stuck"
                      (pos? (:running sc 0)) "working"
                      (pos? (:awaiting-gate sc 0)) "needs-you"
                      :else "quiet"))]
    [:span "Loops"]
    (when (pos? (:total sc 0))
      [:span.ud-pill-title (str (:pitched sc 0) "↑/" (:dropped sc 0) "↓")])]
   (for [m (u/active-missions missions)]
     [:button.ud-pill {:type "button"
                       :replicant/key (:id m)
                       :class (str (:attention m) (when (= active-id (:id m)) " active"))
                       :on {:click (fn [_] (goto-mission! (:id m)))}}
      [:span.ud-dot {:class (:attention m)} (dot-glyph (:attention m))]
      [:span (:id m)]
      [:span.ud-pill-title (:title m)]])])

(defn- render-desk-body [st busy?]
  (let [gates (u/open-gates (:missions st))
        entries (:desk st)
        snap (:fleet-snapshot st)]
    ;; The id opts into app/paint-now!, which keeps #thread at its foot as messages
    ;; arrive; the key stops a mission's scroll position carrying over to the Desk.
    [:div#thread.ud-body {:replicant/key "desk"
                          :replicant/on-mount (fn [{:replicant/keys [node]}]
                                                (set! (.-scrollTop node) (.-scrollHeight node)))}
     (when (seq gates)
       [:section.ud-pinned
        (for [m gates] (render-gate-card m busy?))])
     [:section.ud-stream {:replicant/key "stream"}
      (when (empty? entries)
        [:div.ud-msg.utkik
         [:div.ud-msg-meta "utkik · one super-agent"]
         "Write naturally to one agent:\n• \"status\" or \"restart all stuck\" (zero tickets)\n• \"design then build <task>\" (1 Mission: Architect → Gate → Implementer)\n• \"@claude <task>\" or \"M1 <steer>\""])
      (for [[i e] (map-indexed vector entries)]
        [:div.ud-msg {:replicant/key i :class (name (or (:from e) :utkik))}
         [:div.ud-msg-meta
          [:span (name (or (:from e) :utkik))]
          (when-let [mid (:mission-id e)]
            [:button.ud-link {:type "button" :on {:click (fn [_] (goto-mission! mid))}} (str "Open " mid " →")])]
         [:div.ud-msg-text (:text e)]])
      (when (and snap (or (seq (:agy snap)) (seq (:varv snap))))
        [:details.ud-sensors
         [:summary (str "External sensors · agy " (count (:agy snap)) " · varv " (count (:varv snap)))]
         [:div.ud-sensor-list
          (for [item (take 10 (concat (:agy snap) (:varv snap)))]
            [:div.ud-sensor-row {:replicant/key (str (:source item) (:handle item))}
             [:b (str "[" (:source item) "] " (:handle item))]
             [:span " " (:title item)]])]])]]))

(defn- render-mission-body [m busy?]
  (let [runs (:runs m)
        q (:queue m)
        active? (some #(contains? #{"starting" "running"} (:status %)) runs)]
    [:div.ud-body {:replicant/key (:id m)}
     [:div.ud-mission-head
      [:div
       [:h2.ud-mission-title (str (:id m) " · " (:title m))]
       [:div.ud-mission-meta (str (:phase m) " · " (count runs) " run" (when (not= 1 (count runs)) "s")
                                  (when (seq q) (str " · " (count q) " queued")))]]
      [:div.ud-actions
       (when active?
         [:button.ud-btn.danger {:type "button" :disabled busy?
                                 :on {:click (fn [_] (send-signal! {:type "mission/cancel" :subject (:id m)}))}}
          "Stop"])
       (when (= "failed" (:phase m))
         [:button.ud-btn.primary {:type "button" :disabled busy?
                                  :on {:click (fn [_] (send-desk! (str "retry " (:id m))))}}
          "Retry"])]]
     (render-gate-card m busy?)
     [:section.ud-runs
      (for [r runs]
        [:article.ud-run {:replicant/key (:id r)}
         [:div.ud-run-head
          [:b (str (:id r) " · " (:provider r)
                   (when-not (str/blank? (str (:model r))) (str "/" (:model r)))
                   " (" (:role r) ")")]
          [:span (:status r)]]
         [:div.ud-run-prompt (:prompt r)]
         (when-not (str/blank? (str (:output r)))
           [:pre.ud-run-out (:output r)])
         (when (:error r)
           [:div.ud-err (str "ERROR: " (:error r))])])]
     (when (seq q)
       [:div.ud-queued
        [:b "Queued follow-ups (auto-run on turn settle):"]
        (for [[i item] (map-indexed vector q)]
          [:div {:replicant/key i} (str "· " (:text item))])])]))

(defn- render-loops-body [st {:keys [selected-loop selected-step artifact busy]}]
  (let [loops (:loops st)
        sc (:loop-scorecard st)
        frozen? (boolean (get-in st [:policy :frozen]))
        cur (or (some #(when (= selected-loop (:id %)) %) loops) (first loops))
        acc-pct (if-let [r (:acceptance-rate sc)] (str (.round js/Math (* 100 r)) "%") "n/a")]
    [:div.ud-body
     [:div.ud-mission-head
      [:div
       [:h2.ud-mission-title "Loops · idea-forge"]
       [:div.ud-mission-meta
        (str (:total sc 0) " runs · " (:pitched sc 0) "↑ " (:dropped sc 0) "↓ · "
             "acc " acc-pct " · today " (:today-count sc 0) "/" (:daily-cap sc 12))]]
      [:div.ud-actions
       [:button.ud-btn.primary {:type "button" :disabled (or busy frozen?)
                                :on {:click (fn [_] (run-idea-forge!))}}
        "Run"]]]
     (if (empty? loops)
       [:div.ud-msg.utkik
        [:div.ud-msg-meta "idea-forge v0"]
        [:div.ud-msg-text "No loop runs yet. Tap Run to test the tool-less sensor → synth ↔ critic pipeline."]]
       (list
        [:div.ud-loop-chips {:replicant/key "loop-chips"}
         (for [l (take 10 loops)]
           [:button.ud-chip {:type "button"
                             :replicant/key (:id l)
                             :class (when (= (:id l) (:id cur)) "active")
                             :on {:click (fn [_] (put! :selected-loop (:id l) :selected-step nil :artifact nil))}}
            (str (:id l) " · " (:status l) (when (:outcome l) (str " (" (:outcome l) ")")))])]
        (when cur
          [:section.ud-loop-flow {:replicant/key (str "flow-" (:id cur))}
           [:div.ud-run-head
            [:b (str (:id cur) " · " (or (:pitch-title cur) (:title cur)))]
            [:span (str (:active-ms cur 0) "ms · " (:tokens cur 0) " tok")]]
           (when (:reason cur)
             [:div.ud-run-prompt (:reason cur)])
           (for [[i step] (map-indexed vector (:steps cur))]
             (let [open? (and (= (:id cur) selected-loop) (= (:idx step) selected-step))]
               [:div.ud-step-wrap {:replicant/key (:idx step)}
                (when (pos? i)
                  [:div.ud-step-arrow (if (and (= "synth" (:node step)) (> i 1)) "↺ revise" "↓")])
                [:button.ud-step-card {:type "button"
                                       :class (str (:status step) (when open? " open"))
                                       :on {:click (fn [_] (fetch-artifact! (:id cur) (:idx step)))}}
                 [:div.ud-step-top
                  [:b (str "#" (:idx step) " · " (:node step))]
                  [:span (str (:verdict step) " · " (:elapsed-ms step) "ms")]]
                 [:div.ud-step-sum (:summary step)]]
                (when open?
                  [:div.ud-artifact
                   (cond
                     (:loading artifact) [:div.ud-run-prompt "Loading scrubbed step artifact…"]
                     (:error artifact) [:div.ud-err (:error artifact)]
                     :else
                     (list
                      (when (:rendered-prompt artifact)
                        [:div {:replicant/key "p"}
                         [:div.ud-msg-meta "Rendered prompt"]
                         [:pre.ud-run-out (:rendered-prompt artifact)]])
                      (when (:raw-output artifact)
                        [:div {:replicant/key "o"}
                         [:div.ud-msg-meta "Raw output"]
                         [:pre.ud-run-out (:raw-output artifact)]])))])]))
           (when-let [mid (:mission-id cur)]
             [:div.ud-step-wrap {:replicant/key "gate-link"}
              [:div.ud-step-arrow "↓ pitched"]
              [:button.ud-step-card.gate {:type "button" :on {:click (fn [_] (goto-mission! mid))}}
               [:div.ud-step-top
                [:b (str "Triage Gate → " mid)]
                [:span (or (:gate-outcome cur) "open →")]]
               [:div.ud-step-sum (or (:pitch-title cur) "Open mission gate")]]])])))]))

(defn view [s]
  (let [{:keys [desk-state draft busy live error] :as uk-st} (:utkik s)
        mid (open-mission-id s)
        loops? (loops-view? s)
        m (when (and desk-state mid) (u/mission-by-id (:missions desk-state) mid))
        counts (:counts desk-state)
        sc (:loop-scorecard desk-state)
        mode (get-in desk-state [:policy :accept-mode] "auto")
        frozen? (boolean (get-in desk-state [:policy :frozen]))
        next-mode (case mode "auto" "observe" "observe" "off" "auto")]
    [:section.ud-shell
     [:header.ud-top
      [:div.ud-brand
       [:h1 (cond m (:id m) loops? "Loops" :else "Utkik")]
       [:span.ud-live {:class (if live "on" "off")} (if live "Z3" "offline")]
       (when counts
         [:span.ud-counts
          (str (:needs-you counts 0) " need · " (:stuck counts 0) " stuck · " (:working counts 0) " active")])]
      [:div.ud-top-acts
       [:button.ud-chip {:type "button" :on {:click (fn [_] (send-signal! {:type "sensor/request-sync" :data {}}))}} "Sync"]
       [:button.ud-chip {:type "button" :class mode
                         :on {:click (fn [_] (send-signal! {:type "policy/set-mode" :data {:mode next-mode}}))}}
        mode]
       [:button.ud-chip {:type "button" :class (when frozen? "frozen")
                         :on {:click (fn [_] (send-signal! {:type "policy/set-frozen" :data {:frozen (not frozen?)}}))}}
        (if frozen? "FROZEN" "Freeze")]]]
     (when error [:div.ud-error error])
     (if-not desk-state
       [:div.ud-empty "Connecting to utkik…"]
       (list
        (render-pill-strip (:missions desk-state) (when m (:id m)) loops? sc frozen?)
        (cond
          m (render-mission-body m busy)
          loops? (render-loops-body desk-state uk-st)
          :else (render-desk-body desk-state busy))))
     (when (and (not m) (not loops?))
       [:div.ud-chips
        (for [q ["status" "restart all stuck" "sync fleet"]]
          [:button.ud-chip {:type "button" :replicant/key q
                            :on {:click (fn [_] (send-desk! q))}} q])])
     (when-not loops?
       [:form.ud-compose {:on {:submit (fn [e]
                                         (.preventDefault e)
                                         (let [txt (:draft (uk))]
                                           (when-not (str/blank? txt)
                                             (if m
                                               (do (put! :draft "")
                                                   (send-signal! {:type "mission/steer" :subject (:id m) :data {:text txt}}))
                                               (send-desk! txt)))))}}
        [:input {:type "text"
                 :placeholder (if m (str "Steer or queue on " (:id m) "…") "Write to your Super-Agent…")
                 :value (or draft "")
                 :on {:input (fn [e] (put! :draft (.. e -target -value)))}}]
        [:button.ud-btn.primary {:type "submit" :disabled busy} "Send"]])]))

(defn route! [_r]
  (step-link!)
  (when (wanted?) (sync-once!)))

(defonce started
  (do
    (when-let [h (held)] (put! :desk-state h))
    (js/setInterval step-link! 1000)
    (.addEventListener js/document "visibilitychange"
                       #(if (.-hidden js/document) (step-link!) (kick!)))
    (.addEventListener js/window "pagehide" (fn [_] (close!)))
    (.addEventListener js/window "pageshow" (fn [e] (when (.-persisted e) (kick!))))
    (.addEventListener js/window "online" (fn [_] (kick!)))
    true))

(swap! app/lazy assoc :utkik {:view view :route! route!})
(route! (second (:view @app/state)))
