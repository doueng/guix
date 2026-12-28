(ns utkik.web
  (:require [clojure.string :as str]
            [replicant.dom :as r]))

(defonce ui (atom {:state nil
                   :view :desk
                   :draft ""
                   :inspector true
                   :error nil}))

(defn- fetch-json! [url opts on-ok]
  (-> (js/fetch url (clj->js opts))
      (.then (fn [resp]
               (-> (.json resp)
                   (.then (fn [data]
                            (let [d (js->clj data :keywordize-keys true)]
                              (if (.-ok resp)
                                (do (swap! ui assoc :error nil) (on-ok d))
                                (swap! ui assoc :error (or (:message d) (:error d) "Request failed")))))))))
      (.catch (fn [e] (swap! ui assoc :error (str e))))))

(defn- send-desk! [text]
  (when-not (str/blank? text)
    (swap! ui assoc :draft "")
    (fetch-json! "/api/desk"
                 {:method "POST"
                  :headers {"Content-Type" "application/json"}
                  :body (js/JSON.stringify (clj->js {:text text :source "web"}))}
                 (fn [d] (when (:state d) (swap! ui assoc :state (:state d)))))))

(defn- send-signal! [payload]
  (fetch-json! "/api/signal"
               {:method "POST"
                :headers {"Content-Type" "application/json"}
                :body (js/JSON.stringify (clj->js (assoc payload :source "web")))}
               (fn [d] (when (:state d) (swap! ui assoc :state (:state d))))))

(defn- select-view! [v]
  (set! (.-hash js/window.location) (if (= :desk v) "#desk" (str "#" v)))
  (swap! ui assoc :view v))

(defn- mission-by-id [st mid]
  (some #(when (= mid (:id %)) %) (:missions st)))

(defn- render-rail [st view]
  (let [ms (remove #(= "archived" (:attention %)) (:missions st))
        needs (filter #(= "needs-you" (:attention %)) ms)
        stuck (filter #(= "stuck" (:attention %)) ms)
        working (filter #(= "working" (:attention %)) ms)
        quiet (filter #(= "quiet" (:attention %)) ms)
        mode (get-in st [:policy :accept-mode] "auto")
        counts (:counts st)
        nav-mission (fn [m]
                      (let [last-r (last (:runs m))
                            ptag (if last-r (:provider last-r) "—")]
                        [:button.nav-item {:key (:id m)
                                           :class (when (= view (:id m)) "active")
                                           :on {:click (fn [_] (select-view! (:id m)))}}
                         [:div.nav-top
                          [:span.dot {:class (:attention m)}]
                          [:span.nav-title (str (:id m) " · " (:title m))]]
                         [:div.nav-sub
                          [:span (str "[" ptag "] " (:phase m))]
                          [:span (str (count (:runs m)) " run" (when (not= 1 (count (:runs m))) "s"))]]]))]
    [:aside.rail
     [:div.brand
      [:h1 "utkik " [:span.pill "Z3"]]
      [:span.pill {:class mode} mode]]
     [:div.rail-list
      [:button.nav-item {:class (when (= view :desk) "active")
                         :on {:click (fn [_] (select-view! :desk))}}
       [:div.nav-top
        [:span.dot {:class (if (pos? (:needs-you counts 0)) "needs-you" "quiet")}]
        [:span.nav-title "Super-Agent Desk"]]
       [:div.nav-sub
        [:span "Write to ONE agent"]
        [:span (str (:needs-you counts 0) "● " (:working counts 0) "◐")]]]
      (when (seq needs) (cons [:div.sec-label "Needs You"] (map nav-mission needs)))
      (when (seq stuck) (cons [:div.sec-label "Stuck"] (map nav-mission stuck)))
      (when (seq working) (cons [:div.sec-label "Active"] (map nav-mission working)))
      (when (seq quiet) (cons [:div.sec-label "Settled"] (map nav-mission quiet)))]
     [:div.rail-foot
      [:div.row-btns
       [:button.btn {:on {:click (fn [_] (send-signal! {:type "sensor/request-sync" :data {}}))}} "Sync Fleet"]
       [:button.btn {:on {:click (fn [_] (send-desk! "restart all stuck"))}} "Restart Stuck"]
       [:button.btn {:on {:click (fn [_]
                                   (let [nxt (case mode "auto" "observe" "observe" "off" "auto")]
                                     (send-signal! {:type "policy/set-mode" :data {:mode nxt}})))}}
        (str "Mode: " mode)]]]]))

(defn- render-gate-card [m]
  (let [g (:gate m)]
    (when (and g (= "open" (:state g)))
      [:div.gate-card {:key (:id g)}
       [:h3 (str "● " (:id m) " · " (str/upper-case (:kind g)) " — " (:title g))]
       (when (:details g) [:div (:details g)])
       (when (:spec g) [:pre.gate-spec (:spec g)])
       [:div.row-btns {:style {:margin-top "10px"}}
        (if (= "approval" (:kind g))
          [:button.btn.approve {:on {:click (fn [_]
                                              (send-signal! {:type "gate/resolve" :subject (:id m)
                                                             :data {:action "approve" :expected-version (:version g) :text "Approved"}}))}}
           "Approve & Launch"]
          (for [[idx opt] (map-indexed vector (or (:options g) ["Accept"]))]
            [:button.btn.primary {:key idx
                                  :on {:click (fn [_]
                                                (send-signal! {:type "gate/resolve" :subject (:id m)
                                                               :data {:action "reply" :expected-version (:version g) :text opt}}))}}
             (str (inc idx) ". " opt)]))
        [:button.btn.danger {:on {:click (fn [_]
                                           (send-signal! {:type "gate/resolve" :subject (:id m)
                                                          :data {:action "dismiss" :expected-version (:version g) :text "Dismissed"}}))}}
         "Dismiss"]]])))

(defn- render-desk-stage [st draft]
  (let [open-gates (filter #(= "open" (get-in % [:gate :state])) (:missions st))]
    [:main.stage
     [:header.stage-head
      [:div
       [:h2 "Super-Agent Desk"]
       [:div.stage-meta
        [:span (str "Default: " (get-in st [:policy :default-provider]))]
        [:span (str "Missions: " (count (:missions st)))]
        [:span (str "Event #" (:seq st))]]]
      [:button.btn {:on {:click (fn [_] (swap! ui update :inspector not))}} "Inspector"]]
     (when (seq open-gates)
       [:div.pinned-gates
        (for [m open-gates] (render-gate-card m))])
     [:div#desk-stream.stream
      (when (empty? (:desk st))
        [:div.msg.utkik
         [:div.msg-head [:span "utkik"]]
         "Write naturally to one Super-Agent.\n• \"status\" or \"restart all stuck\" -> instant ops (zero tickets).\n• \"design then build <task>\" -> Architect -> Approval -> Implementer under ONE Mission.\n• \"M1 <note>\" / \"approve M1\" -> direct steer or 1-move gate."])
      (for [[i entry] (map-indexed vector (:desk st))]
        [:div.msg {:key i :class (:from entry)}
         [:div.msg-head
          [:span (:from entry)]
          (when-let [mid (:mission-id entry)]
            [:button.msg-link {:on {:click (fn [_] (select-view! mid))}} (str "Open " mid " →")])]
         (:text entry)])]
     [:div.hint-bar
      (for [s ["status" "sync fleet" "restart all stuck" "design then build zero-flicker tabs"]]
        [:button.chip {:key s :on {:click (fn [_] (send-desk! s))}} s])]
     [:form.composer {:on {:submit (fn [e] (.preventDefault e) (send-desk! (:draft @ui)))}}
      [:input {:type "text"
               :placeholder "Tell utkik what to do (status, M1 steer, @claude task, design then build...)"
               :value draft
               :on {:input (fn [e] (swap! ui assoc :draft (.. e -target -value)))}}]
      [:button.btn.primary {:type "submit"} "Send"]]]))

(defn- render-mission-stage [st m draft]
  (let [runs (:runs m)
        q (:queue m)
        active? (some #(contains? #{"starting" "running"} (:status %)) runs)]
    [:main.stage
     [:header.stage-head
      [:div
       [:h2 (str (:id m) " · " (:title m))]
       [:div.stage-meta
        [:span (str "phase: " (:phase m))]
        [:span (str "attention: " (:attention m))]
        [:span (str "runs: " (count runs))]]]
      [:div.row-btns
       (when active?
         [:button.btn.danger {:on {:click (fn [_] (send-signal! {:type "mission/cancel" :subject (:id m)}))}} "Stop Now"])
       [:button.btn {:on {:click (fn [_] (select-view! :desk))}} "← Desk"]
       [:button.btn {:on {:click (fn [_] (swap! ui update :inspector not))}} "Inspector"]]]
     [:div.stream
      (render-gate-card m)
      (for [r runs]
        [:div.run-card {:key (:id r)}
         [:div.run-head
          [:span (str (:id r) " · [" (:provider r) " · " (:role r) "]")]
          [:span (str (:status r) (when (:external-ref r) (str " · " (:external-ref r))))]]
         [:div {:style {:font-size "12.5px" :margin-bottom "6px" :color "var(--muted)"}} (:prompt r)]
         (when-not (str/blank? (str (:output r)))
           [:pre.run-out (:output r)])
         (when (:error r)
           [:div {:style {:color "var(--red)" :margin-top "6px" :font-family "var(--mono)"}} (str "ERROR: " (:error r))])])
      (when (seq q)
        [:div.msg.system
         [:div.msg-head [:span "QUEUED FOLLOW-UPS (fires automatically on turn settle)"]]
         (str/join "\n" (map #(str "· " (:text %)) q))])]
     [:form.composer {:on {:submit (fn [e]
                                     (.preventDefault e)
                                     (let [txt (:draft @ui)]
                                       (when-not (str/blank? txt)
                                         (swap! ui assoc :draft "")
                                         (send-signal! {:type "mission/steer" :subject (:id m) :data {:text txt}}))))}}
      [:input {:type "text"
               :placeholder (str "Steer or follow up on " (:id m) " (honest live-steer vs auto-queue)…")
               :value draft
               :on {:input (fn [e] (swap! ui assoc :draft (.. e -target -value)))}}]
      [:button.btn.primary {:type "submit"} "Send"]]]))

(defn- render-inspector [st]
  (let [snap (:fleet-snapshot st)]
    [:aside.inspector
     [:div.insp-box
      [:h4 "Providers (Honest Capabilities)"]
      (for [p (:providers st)]
        [:div.cap-row {:key (:id p)}
         [:span (:label p)]
         [:span (str (if (:can-steer p) "steer " "")
                     (if (:can-workspace p) "ws " "")
                     (if (:can-fork p) "fork" ""))]])]
     (when (or (:updated-at snap) (seq (:agy snap)) (seq (:varv snap)))
       [:div.insp-box
        [:h4 (str "External Sensors (agy:" (count (:agy snap)) " varv:" (count (:varv snap)) ")")]
        (for [item (take 8 (concat (:agy snap) (:varv snap)))]
          [:div.sig-row {:key (str (:source item) (:handle item))}
           [:span.sig-type (str "[" (:source item) "] ")]
           (str (:handle item) " " (:title item))])])
     [:div.insp-box
      [:h4 "Causal Signal Trace (Jido)"]
      (for [s (reverse (take-last 14 (:signals st)))]
        [:div.sig-row {:key (:id s)}
         [:span.sig-type (:type s)]
         (when (:subject s) (str " → " (:subject s)))
         (str " (" (:source s) ")")])]]))

(defn- render! []
  (let [{:keys [state view draft inspector error]} @ui
        root (js/document.getElementById "app")]
    (if-not state
      (r/render root [:div.boot "Loading utkik state…"])
      (let [m (when (string? view) (mission-by-id state view))]
        (r/render root
                  [:div.shell {:class (when-not inspector "no-inspector")}
                   (render-rail state (if m view :desk))
                   (if m
                     (render-mission-stage state m draft)
                     (render-desk-stage state draft))
                   (when inspector (render-inspector state))
                   (when error
                     [:div {:style {:position "fixed" :bottom "14px" :right "14px" :background "#3a1f24"
                                    :border "1px solid var(--red)" :padding "8px 12px" :border-radius "8px"}}
                      error])])
        (when-let [el (js/document.getElementById "desk-stream")]
          (set! (.-scrollTop el) (.-scrollHeight el)))))))

(add-watch ui ::render (fn [_ _ _ _] (render!)))

(defn- boot! []
  (let [h (.-hash js/window.location)]
    (when (and h (re-matches #"^#M\d+$" h))
      (swap! ui assoc :view (subs h 1))))
  (js/window.addEventListener "hashchange"
                              (fn [_]
                                (let [h (.-hash js/window.location)]
                                  (swap! ui assoc :view (if (re-matches #"^#M\d+$" h) (subs h 1) :desk)))))
  (fetch-json! "/api/state" {} (fn [d] (swap! ui assoc :state d)))
  (when-not (str/includes? (str (.-search js/window.location)) "nosse=1")
    (let [es (js/EventSource. "/api/events")]
      (.addEventListener es "state"
                         (fn [e]
                           (let [d (js->clj (js/JSON.parse (.-data e)) :keywordize-keys true)]
                             (swap! ui assoc :state d)))))))

(boot!)
