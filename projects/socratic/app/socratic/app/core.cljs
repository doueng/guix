(ns socratic.app.core
  "The phone app: state, actions, sync and the tutor stream. Views are in
  socratic.app.views and dispatch actions as data."
  (:require [clojure.string :as str]
            [replicant.dom :as r]
            [socratic.app.fsrs :as fsrs]
            [socratic.app.store :as store]
            [socratic.app.views :as views]
            [socratic.deck :as deck]
            [socratic.refs :as refs]
            [socratic.sync :as sync]))

(defonce state
  (atom {:route [:home] :subject "julius-caesar" :cards {} :logs-by-card {} :outbox {:cards {} :logs []}
         :cursor 0 :texts {} :server nil :mem {} :states-before {} :online true}))

(defn now [] (.now js/Date))
(defn new-id [] (str (random-uuid)))
(defn offset-min [] (- (.getTimezoneOffset (js/Date.))))

;; Persistence

(defn- persist! []
  (let [{:keys [cards logs-by-card outbox cursor server subject]} @state]
    (store/put-key! "deck" {:cards cards :logs (vec (mapcat val logs-by-card)) :outbox outbox :cursor cursor
                             :server (select-keys server [:settings :params]) :subject subject})))

;; FSRS

(defn- recompute!
  "Replay every card (or only IDS) with the current scheduler."
  ([] (recompute! nil))
  ([ids]
   (when-let [s (:sched @state)]
     (let [{:keys [cards logs-by-card]} @state
           some-cards (if ids (select-keys cards ids) cards)
           {:keys [mem states-before]} (fsrs/all-memory s some-cards logs-by-card (now))]
       (swap! state (fn [st] (-> st (update :mem merge mem) (update :states-before merge states-before))))))))

(defn- reschedule!
  "A new scheduler for the current settings and parameters, then replay all."
  []
  (let [{:keys [settings params]} (:server @state)]
    (-> (fsrs/scheduler (or settings {:model "FSRS-7" :retention 0.9}) params)
        (.then (fn [s] (swap! state assoc :sched s :sched-key [settings params]) (recompute!))))))

;; Sync

(declare sync!)

(defn- json [x] (js/JSON.stringify (clj->js x)))
(defn- parse [s] (js->clj (js/JSON.parse s) :keywordize-keys true))

(defn- api
  ([path] (api path nil))
  ([path body]
   (-> (js/fetch path (clj->js (cond-> {:headers {"Content-Type" "application/json"}}
                                 body (assoc :method "POST" :body (json body)))))
       (.then (fn [resp] (-> (.text resp) (.then (fn [t] (let [b (when (seq t) (parse t))]
                                                          (if (.-ok resp) b (throw (ex-info (or (:error b) "request failed") b))))))))))))

(defn- apply-changes!
  "Merge what the server sent: logs are a set; a card replaces ours only when
  newer and not waiting in our outbox with a newer edit."
  [{:keys [cards logs cursor] :as resp}]
  (let [before (:server @state)]
    (swap! state
           (fn [st]
             (let [pending (get-in st [:outbox :cards])
                   cards (filter #(and (sync/card-wins? (get-in st [:cards (:id %)]) %)
                                       (sync/card-wins? (get pending (:id %)) %)) cards)]
               (-> st
                   (update :cards into (map (juxt :id identity)) cards)
                   (update :logs-by-card deck/add-logs logs)
                   (assoc :cursor cursor :online true
                          :server (select-keys resp [:settings :params :reviews :min-reviews :optimiser-running :history]))))))
    (persist!)
    (if (not= [(:settings before) (:params before)] [(get-in @state [:server :settings]) (get-in @state [:server :params])])
      (reschedule!)
      (recompute! (distinct (concat (map :id cards) (map :card logs)))))))

(defonce ^:private sync-timer (atom nil))

(defn sync!
  "Send the outbox and fetch changes. A failure keeps the outbox for later."
  []
  (let [{:keys [outbox cursor]} @state
        sent-cards (vals (:cards outbox))
        sent-logs (:logs outbox)]
    (swap! state assoc :syncing true)
    (-> (api "/api/sync" {:cursor cursor :cards sent-cards :logs sent-logs})
        (.then (fn [resp]
                 (swap! state update :outbox
                        (fn [o] {:cards (reduce (fn [m c] (if (= c (get m (:id c))) (dissoc m (:id c)) m)) (:cards o) sent-cards)
                                 :logs (vec (drop (count sent-logs) (:logs o)))}))
                 (apply-changes! resp)))
        (.catch (fn [_] (swap! state assoc :online false)))
        (.finally (fn [] (swap! state assoc :syncing false))))))

(defn- sync-soon! []
  (js/clearTimeout @sync-timer)
  (reset! sync-timer (js/setTimeout sync! 800)))

(defn- save-cards!
  "Save CARDS here and queue them for the server, in one step."
  [cards]
  (let [t (now)
        cs (mapv #(assoc % :updated-at t) cards)]
    (swap! state (fn [st] (reduce (fn [st c] (-> st (assoc-in [:cards (:id c)] c) (assoc-in [:outbox :cards (:id c)] c)))
                                  st cs)))
    (recompute! (mapv :id cs))
    (persist!)
    (sync-soon!)
    cs))

(defn- save-card! [card] (first (save-cards! [card])))

;; Review

(defn queue []
  (let [st @state]
    (deck/queue {:cards (:cards st) :mem (:mem st) :logs-by-card (:logs-by-card st) :now (now)
                 :new-per-day (get-in st [:server :settings :newPerDay] 20) :offset-min (offset-min)
                 :subject (:subject st)})))

(defn- next-card! []
  (swap! state assoc :review {:card (first (queue)) :shown false :started (now)}))

(defn- grade! [rating]
  (let [{:keys [card started]} (:review @state)
        t (now)
        log {:id (new-id) :card card :rating rating :at t :duration-ms (- t started) :device "phone"}]
    (swap! state (fn [st] (-> st
                              (update :logs-by-card deck/add-logs [log])
                              (update-in [:outbox :logs] conj log))))
    (recompute! [card])
    (persist!)
    (sync-soon!)
    (next-card!)))

;; Tutor

(defn- load-session! [id]
  (-> (api (str "/api/sessions/" id))
      (.then (fn [s] (swap! state assoc :session s)))
      (.catch (fn [e] (swap! state assoc :error (ex-message e))))))

(defn- load-sessions! []
  (-> (api (str "/api/sessions?subject=" (:subject @state)))
      (.then (fn [ss] (swap! state assoc :sessions ss)))
      (.catch (fn [_] nil))))

(defn- read-sse
  "Read a server-sent event stream from fetch RESP, calling (on-event name data)."
  [resp on-event]
  (let [reader (.getReader (.-body resp))
        decoder (js/TextDecoder.)
        buf (atom "")]
    (letfn [(handle [block]
              (let [lines (str/split-lines block)
                    ev (some #(when (str/starts-with? % "event: ") (subs % 7)) lines)
                    data (some #(when (str/starts-with? % "data: ") (subs % 6)) lines)]
                (when (and ev data) (on-event ev (parse data)))))
            (pump []
              (.then (.read reader)
                     (fn [chunk]
                       (if (.-done chunk)
                         (when (seq (str/trim @buf)) (handle @buf))
                         (do (swap! buf str (.decode decoder (.-value chunk) #js {:stream true}))
                             (let [parts (str/split @buf #"\n\n" -1)]
                               (reset! buf (last parts))
                               (doseq [p (butlast parts)] (handle p)))
                             (pump))))))]
      (pump))))

(defn- send-turn! [text]
  (let [id (get-in @state [:session :id])]
    (when-not (get-in @state [:session :busy])
      (swap! state update :session
             (fn [s] (cond-> (assoc s :busy true :streaming "" :error nil)
                       (seq text) (update :messages conj {:id (new-id) :role "user" :text text}))))
      (swap! state assoc :draft "")
      (-> (js/fetch (str "/api/sessions/" id "/turn")
                    #js {:method "POST" :headers #js {"Content-Type" "application/json"} :body (json {:text text})})
          (.then (fn [resp]
                   (read-sse resp
                             (fn [ev data]
                               (case ev
                                 "delta" (swap! state update-in [:session :streaming] str (:append data))
                                 "done" (do (swap! state update :session
                                                    (fn [s] (-> s (update :messages conj (assoc (:message data) :cards (mapv :id (:cards data))))
                                                                (assoc :skills (:skills data) :phase (:phase data) :busy false :streaming nil)
                                                                (update :new-cards (fnil into []) (:cards data)))))
                                            (sync!))
                                 "error" (swap! state update :session assoc :busy false :streaming nil :error (:error data))
                                 nil)))))
          (.catch (fn [_] (swap! state update :session assoc :busy false :streaming nil
                                 :error "No connection. The tutor needs the network; reviews work offline.")))))))

(defn- start-session! [{:keys [focus level]}]
  (-> (api "/api/sessions" {:subject (:subject @state) :focus focus :level level})
      (.then (fn [s]
               (swap! state assoc :session (assoc s :messages []) :route [:session (:id s)])
               (set! (.-hash js/location) (str "#/session/" (:id s)))
               (send-turn! nil)))
      (.catch (fn [e] (swap! state assoc :error (str "Could not start: " (ex-message e)))))))

;; Subjects and texts

(defn- load-text!
  "The subject's text, from the device's copy unless the server's subject
  list says the text has changed since (or there is no copy)."
  [subject]
  (let [want (:version (first (filter #(= subject (:id %)) (:subjects @state))))
        fresh? (fn [t] (or (nil? want) (= want (:version t))))]
    (when-not (and (get-in @state [:texts subject]) (fresh? (get-in @state [:text-meta subject])))
      (-> (store/get-key (str "text:" subject))
          (.then (fn [t]
                   (if (and t (fresh? t))
                     (swap! state #(-> % (assoc-in [:texts subject] (refs/index (:lines t)))
                                       (assoc-in [:text-meta subject] {:version (:version t)})))
                     (-> (api (str "/api/subjects/" subject "/text"))
                         (.then (fn [t]
                                  (let [t (update t :lines (fn [ls] (mapv #(update % :kind keyword) ls)))]
                                    (store/put-key! (str "text:" subject) t)
                                    (swap! state #(-> % (assoc-in [:texts subject] (refs/index (:lines t)))
                                                      (assoc-in [:text-meta subject] {:version (:version t)}))))))))))))))

;; Routing

(defn- parse-route [hash]
  (let [[a b] (rest (str/split (str/replace (or hash "") #"^#" "") #"/"))]
    (case a
      "session" [:session b]
      ("tutor" "review" "cards" "progress" "read" "about" "card") [(keyword a) b]
      [:home])))

(defn- on-route! []
  (let [[page arg :as route] (parse-route (.-hash js/location))]
    (swap! state assoc :route route :error nil)
    (case page
      :session (when (not= arg (get-in @state [:session :id])) (load-session! arg))
      :review (next-card!)
      :home (load-sessions!)
      :tutor (load-sessions!)
      nil)))

(defn go! [path] (set! (.-hash js/location) path))

;; Actions

(defn- settings-changed! [resp]
  (swap! state update :server merge (select-keys resp [:settings :params :reviews :min-reviews :history]))
  (persist!)
  (reschedule!))

(defn act! [[action & args]]
  (case action
    :go (go! (first args))
    :reveal (swap! state assoc-in [:review :shown] true)
    :grade (grade! (first args))
    :set (swap! state assoc-in (first args) (second args))
    :start-session (start-session! (first args))
    :start-tutor (let [st @state
                       s (first (filter #(= (:subject st) (:id %)) (:subjects st)))
                       kind (or (:focus-kind st) "scene")
                       value (or (get-in st [:focus-value kind]) (ffirst (views/focus-options s kind)))]
                   (start-session! {:focus {:kind kind :value value} :level (:level st)}))
    :send (let [t (str/trim (or (:draft @state) ""))]
            (when (seq t)
              (send-turn! t)
              ;; Replicant leaves a field alone when its rendered value did not change, so clear it here.
              (some-> (js/document.querySelector ".composer textarea") (set! -value ""))))
    :command (send-turn! (first args))
    :save-card (do (save-card! (first args)) (swap! state dissoc :editing) (go! "#/cards"))
    :delete-card (do (save-card! (assoc (get-in @state [:cards (first args)]) :deleted true))
                     (swap! state update-in [:session :new-cards] (fn [cs] (vec (remove #(= (first args) (:id %)) cs)))))
    :edit-card (do (swap! state assoc :editing (get-in @state [:cards (first args)])) (go! "#/card"))
    :new-card (do (swap! state assoc :editing (merge {:id (new-id) :subject (:subject @state) :kind "manual" :front "" :back ""
                                                      :refs [] :created-at (now) :new true}
                                                     (first args)))
                  (go! "#/card"))
    :settings (-> (api "/api/settings" (merge (get-in @state [:server :settings]) (first args) {:tzOffsetMin (offset-min)}))
                  (.then settings-changed!) (.catch (fn [_] nil)))
    :optimise (do (swap! state assoc :optimising true)
                  (-> (api "/api/optimise" {})
                      (.then (fn [r] (swap! state assoc :optimise-result (:result r)) (sync!)))
                      (.catch (fn [e] (swap! state assoc :optimise-result {:note (ex-message e)})))
                      (.finally (fn [] (swap! state assoc :optimising false)))))
    :select-line (let [ref (first args) sel (:selection @state)]
                   (swap! state assoc :selection
                          (cond (nil? sel) {:from ref :to ref}
                                (and (= (:from sel) (:to sel)) (not= ref (:from sel))) (assoc sel :to ref)
                                :else {:from ref :to ref})))
    :clear-selection (swap! state dissoc :selection)
    :subject (let [id (first args)]
               (swap! state #(-> % (assoc :subject id) (dissoc :selection :read-scene :focus-kind :focus-value :session :sessions)))
               (persist!)
               (load-text! id)
               (load-sessions!))
    :add-starter (let [st @state
                       s (first (filter #(= (:subject st) (:id %)) (:subjects st)))
                       t (now)]
                   (save-cards! (for [c (views/starter-missing st s)]
                                  (assoc (select-keys c [:id :kind :front :back :refs])
                                         :subject (:id s) :origin {:starter (:id s)} :created-at t
                                         :suspended false :deleted false))))
    :sync (sync!)
    (js/console.warn "unknown action" (pr-str action))))

;; Rendering

(defonce ^:private root (atom nil))

(defonce ^:private queued (atom false))

(defn render! []
  (reset! queued false)
  (when @root
    (r/render @root (views/app @state (now)))
    ;; When the home screen first shows the subject; the e2e reads it as the time to interactive.
    (when (and (not (.-socraticReady js/window)) (seq (:subjects @state)) (:sched @state))
      (set! (.-socraticReady js/window) (.now js/performance)))))

(defn- boot! []
  (-> (store/get-key "deck")
      (.then (fn [d]
               (when d
                 (swap! state merge (-> d (select-keys [:cards :outbox :cursor :subject])
                                        (assoc :server (:server d)
                                               :logs-by-card (deck/add-logs {} (:logs d))))))
               (reschedule!)
               (load-text! (:subject @state))
               (-> (api "/api/subjects")
                   (.then (fn [ss] (swap! state assoc :subjects ss) (load-text! (:subject @state))))
                   (.catch (fn [_] nil)))
               (sync!)
               (on-route!)))))

(defn init []
  (reset! root (js/document.getElementById "app"))
  (r/set-dispatch! (fn [{:keys [replicant/dom-event]} handler]
                     (cond
                       (and (vector? handler) (= :input (first handler)))
                       (act! [:set (second handler) (.. dom-event -target -value)])
                       (and (vector? handler) (= :submit (first handler)))
                       (do (.preventDefault dom-event) (act! (second handler)))
                       :else (act! handler))))
  (add-watch state ::render (fn [_ _ old new]
                              (when (and (not (identical? old new)) (compare-and-set! queued false true))
                                (js/requestAnimationFrame render!))))
  (.addEventListener js/window "hashchange" on-route!)
  (.addEventListener js/window "online" sync!)
  (when (.-serviceWorker js/navigator)
    (.register (.-serviceWorker js/navigator) "/sw.js"))
  (js/setInterval (fn [] (when (= :home (first (:route @state))) (swap! state assoc :tick (now)))) 60000)
  (render!)
  (boot!))
