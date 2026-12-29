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
(defn- goto-mission! [mid] (app/go! (str "#utkik/m/" (enc mid))))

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

(defn- render-pill-strip [missions active-id]
  [:nav.ud-pills {:aria-label "Missions"}
   [:button.ud-pill {:type "button" :class (when (nil? active-id) "active")
                     :on {:click (fn [_] (goto-desk!))}}
    "Desk"]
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

(defn view [s]
  (let [{:keys [desk-state draft busy live error]} (:utkik s)
        mid (open-mission-id s)
        m (when (and desk-state mid) (u/mission-by-id (:missions desk-state) mid))
        counts (:counts desk-state)
        mode (get-in desk-state [:policy :accept-mode] "auto")
        next-mode (case mode "auto" "observe" "observe" "off" "auto")]
    [:section.ud-shell
     [:header.ud-top
      [:div.ud-brand
       [:h1 (if m (:id m) "Utkik")]
       [:span.ud-live {:class (if live "on" "off")} (if live "Z3" "offline")]
       (when counts
         [:span.ud-counts
          (str (:needs-you counts 0) " need · " (:stuck counts 0) " stuck · " (:working counts 0) " active")])]
      [:div.ud-top-acts
       [:button.ud-chip {:type "button" :on {:click (fn [_] (send-signal! {:type "sensor/request-sync" :data {}}))}} "Sync"]
       [:button.ud-chip {:type "button" :class mode
                         :on {:click (fn [_] (send-signal! {:type "policy/set-mode" :data {:mode next-mode}}))}}
        mode]]]
     (when error [:div.ud-error error])
     (if-not desk-state
       [:div.ud-empty "Connecting to utkik…"]
       (list
        (render-pill-strip (:missions desk-state) (when m (:id m)))
        (if m
          (render-mission-body m busy)
          (render-desk-body desk-state busy))))
     (when-not m
       [:div.ud-chips
        (for [q ["status" "restart all stuck" "sync fleet"]]
          [:button.ud-chip {:type "button" :replicant/key q
                            :on {:click (fn [_] (send-desk! q))}} q])])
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
      [:button.ud-btn.primary {:type "submit" :disabled busy} "Send"]]]))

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
