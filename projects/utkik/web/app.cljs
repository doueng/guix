(ns utkik.web
  (:require [clojure.string :as str]
            [replicant.dom :as r]))

(defonce ui (atom {:state nil
                   :view :desk
                   :draft ""
                   :inspector true
                   :selected-loop nil
                   :selected-step nil
                   :artifact nil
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

(defn- md-inline
  "Inline markdown -> hiccup children: `code`, **bold**, *italic*, [text](http-url)."
  [text]
  (let [re #"`([^`]+)`|\*\*(.+?)\*\*|__(.+?)__|\*([^*\s][^*]*?)\*|\[([^\]]+)\]\((https?://[^)\s]+)\)"
        s (str text)]
    (loop [pos 0 out []]
      (let [rx (js/RegExp. (.-source re) "g")
              _ (set! (.-lastIndex rx) pos)
              mm (.exec rx s)]
          (if-not mm
            (conj out (subs s pos))
            (let [i (.-index mm)
                  pre (subs s pos i)
                  [_ code b1 b2 em lt lu] (vec mm)
                  node (cond code [:code code]
                             (or b1 b2) [:strong (or b1 b2)]
                             em [:em em]
                             :else [:a {:href lu :target "_blank" :rel "noopener noreferrer"} lt])]
              (recur (+ i (count (aget mm 0)))
                     (cond-> out (seq pre) (conj pre) true (conj node)))))))))

(defn- md-heading [[_ hashes txt]]
  [(keyword (str "h" (min 6 (+ 2 (count hashes))))) (into [:span] (md-inline txt))])

(defn- md-list-item [l] (re-matches #"\s*(?:[-*•]|\d+[.)])\s+(.*)" l))

(defn- md-block [lines]
  (if (md-list-item (first lines))
    (into [(if (re-matches #"\s*\d.*" (first lines)) :ol :ul)]
          (map (fn [l] [:li (into [:span] (md-inline (second (md-list-item l))))]) lines))
    (into [:p] (interpose [:br] (map #(into [:span] (md-inline %)) lines)))))

(defn- md-block-split [para]
  (map md-block (partition-by (comp boolean md-list-item) para)))

(defn- md->hiccup
  "Small safe markdown renderer (no innerHTML): fences, headings, lists, paragraphs."
  [text]
  (let [flush (fn [out para] (if (seq para) (into out (md-block-split para)) out))]
    (loop [ls (str/split-lines (str text)) para [] out []]
      (if (empty? ls)
        (into [:div.md] (flush out para))
        (let [l (first ls)
              h (re-matches #"(#{1,6})\s+(.*)" l)]
          (cond
            (re-matches #"\s*```.*" l)
            (let [[code more] (split-with #(not (re-matches #"\s*```\s*" %)) (rest ls))]
              (recur (rest more) [] (conj (flush out para) [:pre.md-code (str/join "\n" code)])))
            h (recur (rest ls) [] (conj (flush out para) (md-heading h)))
            (str/blank? l) (recur (rest ls) [] (flush out para))
            :else (recur (rest ls) (conj para l) out)))))))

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
  (set! (.-hash js/window.location) (cond (= :desk v) "#desk"
                                          (= :loops v) "#loops"
                                          :else (str "#" v)))
  (swap! ui assoc :view v))

(defn- fetch-artifact! [lid step-idx]
  (swap! ui assoc :selected-loop lid :selected-step step-idx :artifact {:loading true})
  (fetch-json! (str "/api/loops/" lid "/step/" step-idx) {}
               (fn [d] (swap! ui assoc :artifact d))))

(defn- run-idea-forge-web! []
  (fetch-json! "/api/loops/run"
               {:method "POST"
                :headers {"Content-Type" "application/json"}
                :body (js/JSON.stringify (clj->js {:loop_kind "idea-forge" :source "web"}))}
               (fn [d]
                 (when (:state d) (swap! ui assoc :state (:state d)))
                 (when (:loop-id d) (swap! ui assoc :selected-loop (:loop-id d) :selected-step nil :artifact nil)))))

(defn- mission-by-id [st mid]
  (some #(when (= mid (:id %)) %) (:missions st)))

(defn- render-rail [st view]
  (let [ms (remove #(= "archived" (:attention %)) (:missions st))
        needs (filter #(= "needs-you" (:attention %)) ms)
        stuck (filter #(= "stuck" (:attention %)) ms)
        working (filter #(= "working" (:attention %)) ms)
        quiet (filter #(= "quiet" (:attention %)) ms)
        mode (get-in st [:policy :accept-mode] "auto")
        frozen? (boolean (get-in st [:policy :frozen]))
        sc (:loop-scorecard st)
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
      [:div {:style {:display "flex" :gap "5px"}}
       (when frozen? [:span.pill.off "FROZEN"])
       [:span.pill {:class mode} mode]]]
     [:div.rail-list
      [:button.nav-item {:class (when (= view :desk) "active")
                         :on {:click (fn [_] (select-view! :desk))}}
       [:div.nav-top
        [:span.dot {:class (if (pos? (:needs-you counts 0)) "needs-you" "quiet")}]
        [:span.nav-title "Super-Agent Desk"]]
       [:div.nav-sub
        [:span "Write to ONE agent"]
        [:span (str (:needs-you counts 0) "● " (:working counts 0) "◐")]]]
      [:button.nav-item {:class (when (= view :loops) "active")
                         :on {:click (fn [_] (select-view! :loops))}}
       [:div.nav-top
        [:span.dot {:class (cond frozen? "stuck"
                                 (pos? (:running sc 0)) "working"
                                 (pos? (:awaiting-gate sc 0)) "needs-you"
                                 :else "quiet")}]
        [:span.nav-title "Loops · Trace"]]
       [:div.nav-sub
        [:span (str "idea-forge · " (:today-count sc 0) "/" (:daily-cap sc 12))]
        [:span (str (:pitched sc 0) "↑ " (:dropped sc 0) "↓")]]]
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
        (str "Mode: " mode)]
       [:button.btn {:class (when frozen? "danger")
                     :on {:click (fn [_]
                                   (send-signal! {:type "policy/set-frozen" :data {:frozen (not frozen?)}}))}}
        (if frozen? "Unfreeze" "Freeze")]]]]))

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
         (md->hiccup "Write naturally to one Super-Agent.\n• \"status\" or \"restart all stuck\" -> instant ops (zero tickets).\n• \"design then build <task>\" -> Architect -> Approval -> Implementer under ONE Mission.\n• \"M1 <note>\" / \"approve M1\" -> direct steer or 1-move gate.")])
      (for [[i entry] (map-indexed vector (:desk st))]
        [:div.msg {:key i :class (:from entry)}
         [:div.msg-head
          [:span (:from entry)]
          (when-let [mid (:mission-id entry)]
            [:button.msg-link {:on {:click (fn [_] (select-view! mid))}} (str "Open " mid " →")])]
         (md->hiccup (:text entry))])]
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
           (md->hiccup (:output r)))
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

(defn- node-steps [loop-rec node-name]
  (filterv #(= node-name (:node %)) (:steps loop-rec)))

(defn- node-fill [st]
  (case st
    "done" "#1d3524"
    "running" "#1e364c"
    "awaiting-gate" "#252119"
    "failed" "#3a1f24"
    "dropped" "#232531"
    "#1b1f2a"))

(defn- node-stroke [st selected?]
  (cond
    selected? "#67b0e8"
    (= st "done") "#7bc275"
    (= st "awaiting-gate") "#e5b567"
    (= st "running") "#67b0e8"
    (= st "failed") "#e06c75"
    (= st "dropped") "#8c96ad"
    :else "#2b3245"))

(defn- render-loop-svg [l selected-step]
  (let [s-steps (node-steps l "sensor")
        sy-steps (node-steps l "synth")
        cr-steps (node-steps l "critic")
        last-of (fn [xs] (last xs))
        gate-active? (boolean (or (:mission-id l) (= "pitched" (:outcome l))))
        drop-active? (contains? #{"dropped" "retry-exhausted" "frozen" "failed"} (:outcome l))
        retries (long (or (:retries l) 0))
        node-box (fn [x y w h title sub status step-rec on-click]
                   (let [sel? (and step-rec (= selected-step (:idx step-rec)))]
                     [:g {:class "svg-node" :on {:click on-click}}
                      [:rect {:x x :y y :width w :height h :rx 8
                              :fill (node-fill status)
                              :stroke (node-stroke status sel?)
                              :stroke-width (if sel? 2.2 1.4)}]
                      [:text {:x (+ x 12) :y (+ y 22) :fill "#e7ebf4" :font-size 12.5 :font-weight 600} title]
                      [:text {:x (+ x 12) :y (+ y 41) :fill "#8c96ad" :font-size 10.5 :font-family "monospace"} sub]]))]
    [:svg.loop-svg {:viewBox "0 0 760 210"}
     ;; Edges
     [:line {:x1 150 :y1 90 :x2 195 :y2 90 :stroke (if (seq sy-steps) "#7bc275" "#2b3245") :stroke-width 2}]
     [:line {:x1 335 :y1 90 :x2 380 :y2 90 :stroke (if (seq cr-steps) "#7bc275" "#2b3245") :stroke-width 2}]
     ;; Revise back-edge (Critic -> Synth)
     [:path {:d "M 450 62 C 450 18, 265 18, 265 62"
             :fill "none"
             :stroke (if (pos? retries) "#e5b567" "#2b3245")
             :stroke-width (if (pos? retries) 2 1.2)
             :stroke-dasharray (when (zero? retries) "4 4")}]
     [:text {:x 325 :y 26 :fill (if (pos? retries) "#e5b567" "#8c96ad") :font-size 10 :font-family "monospace"}
      (if (pos? retries) (str "revise ×" retries) "revise (max 1)")]
     ;; Outgoing edges to Gate / Quiet Log
     [:path {:d "M 520 82 C 550 82, 550 54, 580 54"
             :fill "none"
             :stroke (if gate-active? "#e5b567" "#2b3245")
             :stroke-width (if gate-active? 2.2 1.2)}]
     [:path {:d "M 520 98 C 550 98, 550 144, 580 144"
             :fill "none"
             :stroke (if drop-active? "#8c96ad" "#2b3245")
             :stroke-width (if drop-active? 2 1.2)}]
     ;; Nodes
     (let [r (last-of s-steps)]
       (node-box 20 62 130 56 "1. Sensor" (if r (str (:elapsed-ms r) "ms · scrubbed") "idle")
                 (:status r) r (fn [_] (when r (fetch-artifact! (:id l) (:idx r))))))
     (let [r (last-of sy-steps)]
       (node-box 195 62 140 56 (str "2. Synth" (when (> (count sy-steps) 1) (str " ×" (count sy-steps))))
                 (if r (str "tool-less · " (:elapsed-ms r) "ms") "waiting")
                 (:status r) r (fn [_] (when r (fetch-artifact! (:id l) (:idx r))))))
     (let [r (last-of cr-steps)]
       (node-box 380 62 140 56 (str "3. Critic" (when (> (count cr-steps) 1) (str " ×" (count cr-steps))))
                 (if r (str (:verdict r) " · " (:elapsed-ms r) "ms") "waiting")
                 (:status r) r (fn [_] (when r (fetch-artifact! (:id l) (:idx r))))))
     (node-box 580 26 160 56
               (if (:mission-id l) (str "4. Gate → " (:mission-id l)) "4. Triage Gate")
               (or (:gate-outcome l) (if gate-active? "open in inbox" "not reached"))
               (if gate-active? "awaiting-gate" nil) nil
               (fn [_] (when-let [mid (:mission-id l)] (select-view! mid))))
     (node-box 580 116 160 56 "Quiet Log"
               (if drop-active? (str (:outcome l)) "drop / exhausted")
               (when drop-active? "dropped") nil (fn [_] nil))]))

(defn- render-loops-stage [st selected-loop selected-step artifact]
  (let [loops (:loops st)
        sc (:loop-scorecard st)
        frozen? (boolean (get-in st [:policy :frozen]))
        cur (or (some #(when (= selected-loop (:id %)) %) loops) (first loops))
        acc-pct (if-let [r (:acceptance-rate sc)] (str (.round js/Math (* 100 r)) "%") "n/a")]
    [:main.stage
     [:header.stage-head
      [:div
       [:h2 "Autonomous Loops · Read-Only Trace"]
       [:div.stage-meta
        [:span (str "Runs: " (:total sc 0))]
        [:span (str "Pitched: " (:pitched sc 0))]
        [:span (str "Dropped: " (:dropped sc 0))]
        [:span (str "Accepted: " (:gate-accepted sc 0) " (" acc-pct ")")]
        [:span (str "Today: " (:today-count sc 0) "/" (:daily-cap sc 12))]]]
      [:div.row-btns
       [:button.btn.primary {:disabled frozen? :on {:click (fn [_] (run-idea-forge-web!))}} "Run idea-forge"]
       [:button.btn {:class (when frozen? "danger")
                     :on {:click (fn [_] (send-signal! {:type "policy/set-frozen" :data {:frozen (not frozen?)}}))}}
        (if frozen? "Unfreeze" "Freeze")]
       [:button.btn {:on {:click (fn [_] (select-view! :desk))}} "← Desk"]]]
     [:div.stream
      (if (empty? loops)
        [:div.msg.utkik
         [:div.msg-head [:span "idea-forge v0"]]
         "No loop runs yet. Click 'Run idea-forge' (or run `utkik loop run idea-forge`) to test the sequential tool-less pipeline and inspect each step."]
        [:div {:style {:display "flex" :flex-direction "column" :gap "12px"}}
         [:div.row-btns
          (for [l (take 12 loops)]
            [:button.chip {:key (:id l)
                           :class (when (= (:id l) (:id cur)) "active-chip")
                           :on {:click (fn [_] (swap! ui assoc :selected-loop (:id l) :selected-step nil :artifact nil))}}
             (str (:id l) " · " (:status l)
                  (when (:outcome l) (str " (" (:outcome l) ")")))])]
         (when cur
           [:div.run-card
            [:div.run-head
             [:span (str (:id cur) " · " (:kind cur) " · " (or (:pitch-title cur) (:title cur)))]
             [:span (str (:status cur) " · " (:active-ms cur 0) "ms · " (:tokens cur 0) " tok")]]
            (when (:reason cur)
              [:div {:style {:font-size "12px" :color "var(--muted)" :margin-bottom "8px"}} (:reason cur)])
            (render-loop-svg cur selected-step)
            [:div.row-btns {:style {:margin-top "10px"}}
             (for [s (:steps cur)]
               [:button.chip {:key (:idx s)
                              :class (when (= selected-step (:idx s)) "active-chip")
                              :on {:click (fn [_] (fetch-artifact! (:id cur) (:idx s)))}}
                (str "#" (:idx s) " " (:node s) " [" (:verdict s) "] " (:elapsed-ms s) "ms")])]
            (when artifact
              [:div.artifact-box
               (if (:loading artifact)
                 [:div {:style {:color "var(--muted)"}} "Loading off-snapshot step artifact…"]
                 [:div
                  [:div.msg-head [:span (str "Step #" (:step-idx artifact) " · " (:node artifact) " (privacy-scrubbed, fetched on demand)")]]
                  (when (:rendered-prompt artifact)
                    [:div
                     [:div.sec-label {:style {:padding "4px 0"}} "Rendered Prompt"]
                     [:pre.run-out (:rendered-prompt artifact)]])
                  (when (:raw-output artifact)
                    [:div
                     [:div.sec-label {:style {:padding "4px 0"}} "Raw Output"]
                     [:pre.run-out (:raw-output artifact)]])])])])])]]))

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
  (let [{:keys [state view draft inspector selected-loop selected-step artifact error]} @ui
        root (js/document.getElementById "app")]
    (if-not state
      (r/render root [:div.boot "Loading utkik state…"])
      (let [m (when (string? view) (mission-by-id state view))]
        (r/render root
                  [:div.shell {:class (when-not inspector "no-inspector")}
                   (render-rail state (cond m view (= :loops view) :loops :else :desk))
                   (cond
                     m (render-mission-stage state m draft)
                     (= :loops view) (render-loops-stage state selected-loop selected-step artifact)
                     :else (render-desk-stage state draft))
                   (when inspector (render-inspector state))
                   (when error
                     [:div {:style {:position "fixed" :bottom "14px" :right "14px" :background "#3a1f24"
                                    :border "1px solid var(--red)" :padding "8px 12px" :border-radius "8px"}}
                      error])])
        (when-let [el (js/document.getElementById "desk-stream")]
          (set! (.-scrollTop el) (.-scrollHeight el)))))))

(add-watch ui ::render (fn [_ _ _ _] (render!)))

(defn- hash->view [h]
  (cond
    (= h "#loops") :loops
    (and h (re-matches #"^#M\d+$" h)) (subs h 1)
    :else :desk))

(defn- boot! []
  (swap! ui assoc :view (hash->view (.-hash js/window.location)))
  (js/window.addEventListener "hashchange"
                              (fn [_] (swap! ui assoc :view (hash->view (.-hash js/window.location)))))
  (fetch-json! "/api/state" {} (fn [d] (swap! ui assoc :state d)))
  (when-not (str/includes? (str (.-search js/window.location)) "nosse=1")
    (let [es (js/EventSource. "/api/events")]
      (.addEventListener es "state"
                         (fn [e]
                           (let [d (js->clj (js/JSON.parse (.-data e)) :keywordize-keys true)]
                             (swap! ui assoc :state d)))))))

(boot!)
