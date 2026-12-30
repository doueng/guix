(ns app
  (:require [varv.web.conversation :as conversation]
            [varv.web.markdown :as md]
            [clojure.string :as str]
            [replicant.dom :as r]))

(def poll-ms 1000)

(def default-limit 60)
(def limit-step 100)

(def router-id
  "The Router's conversation, as varv.web/router-id."
  "router")
(def image-px 2048)
(def image-quality 0.85)

(defonce state (atom {:agents nil :current nil :conversations {} :error nil :live false :filter "all"
                      :limit default-limit :inbox-rev nil
                      :view [:inbox] :inbox nil :inbox-at nil :inbox-error nil :threads {} :conflicts {}
                      :busy-super #{} :fu-selected #{} :outgoing {} :kept-unread {} :docs nil :docs-error nil :doc-query ""}))

(defonce drafts (atom {}))

(defn- token-view [{:keys [content color italic]}]
  [:span {:style (cond-> {:color color} italic (assoc :font-style "italic"))} content])

(defn- highlight
  [lang code]
  (let [tokens (when-let [tokenize (.-highlightCode js/window)]
                 (tokenize code lang))]
    (if tokens
      (vec (interpose "\n" (map (fn [line] (into [:span] (map token-view) line))
                                (js->clj tokens :keywordize-keys true))))
      [code])))

(def ^:private highlighted-memo (memoize highlight))

(defn highlighted
  "CODE in LANG highlighted, kept once highlights.js is in. It loads after
  the first view (T253), so until then code is plain and nothing is kept."
  [lang code]
  (if (.-highlightCode js/window) (highlighted-memo lang code) [code]))

(def ^:private markdown-memo (memoize (fn [text _] (md/render text highlighted))))

(defn markdown [text]
  (markdown-memo text (boolean (.-highlightCode js/window))))

(defn- parse-json
  "TEXT as JSON, or js/undefined when it is not, since Safari's own parse
  error reads only `The string did not match the expected pattern`."
  [text]
  (try (.parse js/JSON text) (catch :default _ js/undefined)))

(defn- answer
  [path response text]
  (let [body (parse-json text)
        json? (not (undefined? body))
        error (when (and json? (some? body)) (.-error body))]
    (cond (and (.-ok response) json?) (js->clj body :keywordize-keys true)
          (string? error) (throw (js/Error. error))
          (.-ok response) (throw (js/Error. (str "The answer from " path " was not JSON")))
          :else (throw (js/Error. (str "Request failed: " (.-status response) " " (.-statusText response)
                                       (when-not (str/blank? text)
                                         (str ": " (subs text 0 (min 200 (count text)))))))))))

(def request-ms
  "How long a GET request may take. Short enough that a half-open iOS Safari
  HTTP/2 socket after sleep or network handoff aborts and retries fast instead
  of stalling for tens of seconds."
  4000)

(defn- unreachable
  [message]
  (js/Promise.reject (doto (js/Error. message) (aset "unreachable" true))))

(defn unreachable? [e]
  (boolean (some-> e (aget "unreachable"))))

(def ^:private gone
  "What Tailscale's proxy answers while varv is not there, as on a restart."
  #{502 504})

(defn- fetch!
  [path options]
  (let [ctl (js/AbortController.)
        t (when (contains? #{nil "GET"} (:method options)) (js/setTimeout #(.abort ctl) request-ms))]
    (-> (js/fetch path (doto (clj->js options) (aset "signal" (.-signal ctl))))
        (.then (fn [r] (if (gone (.-status r)) (unreachable (str "Request failed: " (.-status r))) r))
               (fn [e] (unreachable (if (= "AbortError" (.-name e)) "The request timed out" (.-message e)))))
        (.finally #(some-> t js/clearTimeout)))))

(defn request
  "The JSON body of PATH, or a rejection a person can read, even when the
  server answers with an error page or an empty body."
  [path options]
  (-> (fetch! path options)
      (.then (fn [response] (.then (.text response) #(answer path response %))))))

(declare reconnect!)

(defn- failed!
  [k e]
  (if (unreachable? e)
    (do (swap! state assoc :live false) (reconnect!))
    (swap! state assoc k (.-message e))))

(defn- conversation-path [id]
  (str "/api/agents/" id "/messages"))

(defn- store-page! [id page]
  (swap! state update-in [:conversations id] conversation/merge-page page))

(defn- thread []
  (.getElementById js/document "thread"))

(defn- to-bottom! []
  (when-let [el (thread)]
    (set! (.-scrollTop el) (.-scrollHeight el))))

(declare fill-up!)

(defn- sync-conversation!
  [id]
  (let [total (get-in @state [:conversations id :total])]
    (-> (request (str (conversation-path id) (when total (str "?after=" total))) {})
        (.then (fn [page]
                 (store-page! id page)
                 (when-not total (to-bottom!) (fill-up! id))))
        (.catch #(failed! :error %)))))

(defn- live? [{:keys [agents]} id]
  (some #(= id (:id %)) agents))

(defn- pick-current
  [{:keys [current agents]}]
  (let [hash-id (str/replace (.. js/location -hash) #"^#s/" "")]
    (or current (some #{hash-id} (map :id agents)) (:id (first agents)))))

(defn- center-tab!
  []
  (let [strip (.querySelector js/document ".tabs")
        tab (.querySelector js/document ".tab.current")
        left (- (+ (.-scrollLeft strip)
                   (- (.-left (.getBoundingClientRect tab)) (.-left (.getBoundingClientRect strip))))
                (/ (- (.-clientWidth strip) (.-offsetWidth tab)) 2))]
    (.scrollTo strip #js {:left left :behavior "smooth"})))

(defn- select!
  [id]
  (.replaceState js/history nil "" (str "#s/" id))
  (swap! state assoc :current id :view [:session id])
  (to-bottom!)
  (center-tab!)
  (sync-conversation! id))

(defn- load-earlier!
  [id]
  (let [first-index (:i (first (get-in @state [:conversations id :messages])))]
    (when (and (pos? (or first-index 0)) (not (contains? (:loading-earlier @state) id)))
      (swap! state update :loading-earlier (fnil conj #{}) id)
      (-> (request (str (conversation-path id) "?before=" first-index) {})
          (.then (fn [page]
                   (let [el (thread)
                         height (some-> el .-scrollHeight)]
                     (store-page! id page)
                     (when el (set! (.-scrollTop el) (+ (.-scrollTop el) (- (.-scrollHeight el) height)))))))
          (.catch (fn [e] (swap! state assoc :error (.-message e))))
          (.finally (fn []
                      (swap! state update :loading-earlier disj id)
                      (fill-up! id)))))))

(def earlier-px
  "How near the top scrolling fetches the page before, so history keeps coming
  as the thumb moves up."
  800)

(defn- fill-up!
  [id]
  (when-let [el (thread)]
    (when (< (.-scrollTop el) earlier-px)
      (load-earlier! id))))

(defn- jpeg-of
  [image]
  (let [width (.-naturalWidth image)
        height (.-naturalHeight image)
        scale (min 1 (/ image-px (max width height)))
        canvas (.createElement js/document "canvas")
        context (.getContext canvas "2d")]
    (set! (.-width canvas) (js/Math.round (* scale width)))
    (set! (.-height canvas) (js/Math.round (* scale height)))
    (set! (.-fillStyle context) "#fff")
    (.fillRect context 0 0 (.-width canvas) (.-height canvas))
    (.drawImage context image 0 0 (.-width canvas) (.-height canvas))
    (.toDataURL canvas "image/jpeg" image-quality)))

(defn- shrink
  [file]
  (js/Promise.
   (fn [resolve reject]
     (let [reader (js/FileReader.)
           image (js/Image.)]
       (set! (.-onerror image) #(reject (js/Error. "Could not read that image")))
       (set! (.-onload image) #(resolve (jpeg-of image)))
       (set! (.-onerror reader) #(reject (js/Error. "Could not read that image")))
       (set! (.-onload reader) #(set! (.-src image) (.-result reader)))
       (.readAsDataURL reader file)))))

(defn- attach! [id input]
  (let [files (js/Array.from (.-files input))]
    (-> (js/Promise.all (.map files shrink))
        (.then (fn [urls]
                 (swap! state update-in [:attachments id] (fnil into []) urls)
                 (set! (.-value input) "")))
        (.catch (fn [e] (swap! state assoc :error (.-message e)))))))

(defn- detach! [id n]
  (swap! state update-in [:attachments id]
         (fn [urls] (into (subvec urls 0 n) (subvec urls (inc n))))))

(defn- base64-of [data-url]
  (subs data-url (inc (str/index-of data-url ","))))

(defn- send! [id]
  (let [text (str/trim (get @drafts id ""))
        urls (get-in @state [:attachments id])]
    (when (and (or (seq text) (seq urls)) (not (:sending @state)))
      (swap! state assoc :sending true :error nil)
      (-> (request (conversation-path id)
                   {:method "POST"
                    :headers {"Content-Type" "application/json"}
                    :body (js/JSON.stringify (clj->js {:text text :images (map base64-of urls)}))})
          (.then (fn [message]
                   (swap! drafts dissoc id)
                   (when-let [input (.querySelector js/document ".composer textarea")]
                     (set! (.-value input) ""))
                   (swap! state (fn [s] (-> s
                                            (update :attachments dissoc id)
                                            (update-in [:conversations id :pending] (fnil conj []) message))))
                   (to-bottom!)))
          (.catch (fn [e] (swap! state assoc :error (.-message e))))
          (.finally (fn [] (swap! state assoc :sending false)))))))

(defn- first-line [code]
  (first (str/split-lines (str code " "))))

(defn- tool-view [{:keys [id code]} result]
  [:details.tool {:replicant/key id}
   [:summary (first-line code)]
   [:pre (into [:code] (highlighted "clojure" code))]
   (when result [:pre result])])

(defn- assistant-view [{:keys [i text calls]} results]
  (into [:div.message.assistant {:replicant/key i}]
        (concat (markdown text)
                (map (fn [call] (tool-view call (get results (:id call)))) calls))))

(defn- images-view [id images]
  (when (seq images)
    (into [:div.photos]
          (map (fn [file]
                 [:img {:src (str "/api/agents/" id "/images/" file)
                        :alt "Attached image" :loading "lazy"}]))
          images)))

(def ^:private inline-memo (memoize md/inline))

(defn- message-view [id called results {:keys [i role text call images origin] :as message}]
  (case role
    "user" [:div.message.user {:replicant/key i}
            (when origin [:span.origin origin])
            (into [:span.words] (inline-memo text))
            (images-view id images)]
    "tool" (when-not (called call)
             [:div.message {:replicant/key i}
              [:details.tool [:summary "Tool result"] [:pre text]]])
    (assistant-view message results)))

(defn- pending-view [session {:keys [id text images]}]
  [:div {:replicant/key id}
   [:div.message.user.queued text (images-view session images)]
   [:p.note "Waiting for the agent"]])

(defn- thread-view [id {:keys [messages pending]} loading]
  (let [results (into {} (for [m messages :when (= "tool" (:role m))] [(:call m) (:text m)]))
        called (set (for [m messages call (:calls m)] (:id call)))]
    [:main#thread.thread {:on {:scroll #(fill-up! id)}}
     (when (pos? (:i (first messages) 0))
       [:button.earlier {:disabled loading :on {:click #(load-earlier! id)}} (if loading "Loading earlier…" "Load earlier")])
     (map #(message-view id called results %) messages)
     (map #(pending-view id %) pending)]))

(defn- tab-view [current {:keys [id project title busy]}]
  [:button.tab {:replicant/key id
                :class (when (= id current) "current")
                :on {:click #(select! id)}}
   [:span.tab-project [:span.dot {:class (when busy "busy")}] project]
   [:span.tab-title title]])

(defn- attachments-view [id urls]
  (when (seq urls)
    (into [:div.attachments]
          (map-indexed (fn [n url]
                         [:div.attachment {:replicant/key url}
                          [:img {:src url :alt "Image to send"}]
                          [:button {:type "button" :aria-label "Remove image"
                                    :on {:click #(detach! id n)}} "×"]]))
          urls)))

(defn- composer-view [id sending]
  [:form.composer {:replicant/key id
                   :on {:submit (fn [e] (.preventDefault e) (send! id))}}
   [:textarea {:placeholder "Message"
               :aria-label "Message"
               :replicant/on-mount (fn [{:replicant/keys [node]}]
                                     (set! (.-value node) (get @drafts id "")))
               :on {:input (fn [e] (swap! drafts assoc id (.. e -target -value)))
                    :keydown (fn [e]
                               (when (and (= "Enter" (.-key e)) (or (.-metaKey e) (.-ctrlKey e)))
                                 (.preventDefault e)
                                 (send! id)))}}]
   [:div.composer-actions
    [:button {:type "submit" :disabled sending} (if sending "Sending" "Send")]
    [:label.attach
     [:input {:type "file" :accept "image/*" :multiple true
              :on {:change (fn [e] (attach! id (.-target e)))}}]
     "Photo"]]])

(defn- status-view [live busy error]
  (cond error [:div.status.error error]
        (not live) [:div.status "This session ended"]
        busy [:div.status "Working"]))

(def fallback-ms 2000)
(def undo-ms 4000)

(defn- route
  [hash]
  (let [h (str/replace (str hash) #"^#" "")]
    (cond (re-matches #"T\d+" h) [:thread h]
          (= h "router") [:router]
          (str/starts-with? h "s/") [:session (not-empty (subs h 2))]
          (re-matches #"jj(/.*)?" h) [:jj (subs h 2)]
          (re-matches #"term(/.*)?" h) [:term (subs h 4)]
          (= h "docs") [:docs]
          (= h "heavy") [:heavy]
          (= h "laptop") [:laptop]
          (str/starts-with? h "doc/") [:doc (js/decodeURIComponent (subs h 4))]
          :else [:inbox])))

(defonce depth (atom 0))

(defn go!
  "Open HASH as a new history entry, so the phone's back button returns."
  [hash]
  (when (not= hash (.-hash js/location))
    (swap! depth inc)
    (set! (.-hash js/location) hash)))

(defn back!
  "Back to where the page came from, else to HASH, the inbox by default."
  [& [hash]]
  (if (pos? @depth)
    (do (swap! depth dec) (.back js/history))
    (do (.replaceState js/history nil "" (or hash "#inbox"))
        (.dispatchEvent js/window (js/HashChangeEvent. "hashchange")))))

(declare sync-inbox! sync-agents! sync-heavy! sync-machine!)

(defn- shown-conversation
  [{:keys [view]}]
  (case (first view) :router router-id :session (second view) nil))

(defn- sync-shown-conversation! []
  (when-let [id (shown-conversation @state)] (sync-conversation! id)))

(defn- post-super! [thread verb body]
  (swap! state update :busy-super conj thread)
  (-> (request (str "/api/super/threads/" thread "/" verb)
               {:method "POST" :headers {"Content-Type" "application/json"}
                :body (js/JSON.stringify (clj->js body))})
      (.catch (fn [e] (swap! state assoc :inbox-error (.-message e))))
      (.finally (fn []
                  (swap! state update :busy-super disj thread)
                  (sync-inbox!)))))

(defn- post-followup!
  [id verb body]
  (swap! state update :busy-super conj id)
  (-> (request (str "/api/super/followups/" id "/" verb)
               {:method "POST" :headers {"Content-Type" "application/json"}
                :body (js/JSON.stringify (clj->js (assoc body :id (str verb "-" (random-uuid)))))})
      (.then (fn [_] (swap! state #(-> % (update :triage dissoc id) (update :fu-selected disj id)))))
      (.catch (fn [e] (swap! state assoc :inbox-error (.-message e))))
      (.finally (fn []
                  (swap! state update :busy-super disj id)
                  (sync-inbox!)))))

(defn- post-followups-batch!
  [ids verb body]
  (let [ids (vec ids)]
    (when (seq ids)
      (swap! state update :busy-super into ids)
      (-> (request (str "/api/super/followups/batch/" verb)
                   {:method "POST" :headers {"Content-Type" "application/json"}
                    :body (js/JSON.stringify (clj->js (assoc body :ids ids :id (str verb "-batch-" (random-uuid)))))})
          (.then (fn [_] (swap! state #(-> % (update :fu-selected (fn [sel] (apply disj (or sel #{}) ids)))
                                             (update :triage (fn [m] (apply dissoc m ids)))))))
          (.catch (fn [e] (swap! state assoc :inbox-error (.-message e))))
          (.finally (fn []
                      (swap! state update :busy-super #(apply disj % ids))
                      (sync-inbox!)))))))

(defn- mark-row-read [inbox id]
  (if-not inbox
    inbox
    (update inbox :sections
            (fn [ss]
              (mapv (fn [s]
                      (update s :threads
                              (fn [ts]
                                (mapv (fn [t] (if (= id (:id t)) (assoc t :unread false) t)) ts))))
                    ss)))))

(defn- sync-thread!
  [id]
  (-> (request (str "/api/super/threads/" id) {})
      (.then (fn [t]
               (let [mark-read? (and (> (:milestone-seq t 0) (:read-seq t 0))
                                     (not (get-in @state [:kept-unread id])))]
                 (swap! state (fn [s]
                                (cond-> (-> s
                                            (assoc-in [:threads id] t)
                                            (assoc :inbox-error nil))
                                  mark-read? (update :inbox mark-row-read id))))
                 (when mark-read?
                   (post-super! id "read" {})))))
      (.catch #(failed! :inbox-error %))))

(defn- open-thread [{:keys [view]}]
  (when (= :thread (first view)) (second view)))

(def ^:private inbox-key
  "Where the phone keeps the last inbox, so the app opens on it offline."
  "varv-inbox")

(defn- held-inbox
  []
  (some-> (try (.getItem js/localStorage inbox-key) (catch :default _ nil))
          parse-json
          (#(when (object? %) (js->clj % :keywordize-keys true)))))

(defn- threads-path
  [{:keys [held filter limit]}]
  (if (seq held)
    (str "/api/super/threads?shown=" (str/join "," (for [[id section] held] (str id ":" section))))
    (str "/api/super/threads?compact=1&limit=" (or limit default-limit)
         "&archived=" (if (= "archived" filter) "1" "0")
         "&queue=1")))

(defn- fetch-inbox
  [opts]
  (or (when-let [p (and (not (:fresh? opts)) (not (:force? opts)) (.-varvInbox js/window))]
        (set! (.-varvInbox js/window) nil)
        (.then p (fn [r] (if (gone (.-status r)) (unreachable (str "Request failed: " (.-status r))) r))
               (fn [e] (unreachable (.-message e)))))
      (-> (fetch! (threads-path @state) (if (:fresh? opts) {:cache "no-store"} {}))
          (.then (fn [r] (.then (.text r) (fn [t] #js {:ok (.-ok r) :status (.-status r) :statusText (.-statusText r) :text t})))))))

(defn- show-badge! [inbox]
  (set! (.-title js/document) (if (pos? (:badge inbox 0)) (str "(" (:badge inbox) ") varv") "varv")))

(defonce ^:private inbox-gen (atom 0))
(defonce ^:private save-timer (atom nil))

(defn- save-inbox-later! [raw-or-map]
  (js/clearTimeout @save-timer)
  (reset! save-timer
          (js/setTimeout
           (fn []
             (try (.setItem js/localStorage inbox-key
                            (if (string? raw-or-map) raw-or-map (js/JSON.stringify (clj->js raw-or-map))))
                  (catch :default _ nil)))
           0)))

(defn- apply-inbox!
  ([inbox] (apply-inbox! inbox nil))
  ([inbox raw-text]
   (swap! inbox-gen inc)
   (swap! state (fn [s]
                  (cond-> (assoc s :inbox inbox :inbox-rev (:rev inbox) :inbox-at (js/Date.now) :inbox-error nil)
                    (contains? inbox :queue) (assoc :queue (:queue inbox))
                    (some? (:vents-open inbox)) (assoc-in [:vents :open] (:vents-open inbox)))))
   (show-badge! inbox)
   (save-inbox-later! (or raw-text inbox))))

(defn- apply-patch!
  [patch]
  (let [cur (:inbox @state)
        cur-rev (:inbox-rev @state)]
    (if (or (nil? cur) (and (some? (:base-rev patch)) (not= (:base-rev patch) cur-rev)))
      (sync-inbox! {:force? true})
      (let [old-rows (into {} (for [{:keys [threads]} (:sections cur) t threads] [(:id t) t]))
            upserts (into {} (map (fn [[k v]] [(name k) v])) (:upsert patch))
            rows (merge old-rows upserts)
            missing? (atom false)
            sections (mapv (fn [{:keys [ids] :as sec}]
                             (let [ts (mapv (fn [id]
                                              (if-let [r (get rows id)]
                                                r
                                                (do (reset! missing? true) nil)))
                                            ids)]
                               (-> (dissoc sec :ids) (assoc :threads ts))))
                           (:sections patch))]
        (if @missing?
          (sync-inbox! {:force? true})
          (let [next-inbox (cond-> (assoc cur
                                          :rev (:rev patch)
                                          :badge (:badge patch)
                                          :vents-open (:vents-open patch)
                                          :router (:router patch)
                                          :needs-you (:needs-you patch)
                                          :backlog (:backlog patch)
                                          :sections sections)
                             (contains? patch :queue) (assoc :queue (:queue patch)))]
            (apply-inbox! next-inbox)
            (when-let [tid (open-thread @state)]
              (when (contains? upserts tid)
                (sync-thread! tid)))))))))

(defn- sync-inbox!
  ([] (sync-inbox! nil))
  ([opts]
   (let [g @inbox-gen]
     (-> (fetch-inbox opts)
         (.then (fn [r]
                  (let [inbox (answer "/api/super/threads" r (.-text r))]
                    (when (or (:force? opts) (= g @inbox-gen) (not= (:rev inbox) (:inbox-rev @state)))
                      (apply-inbox! inbox (.-text r))))))
         (.catch #(failed! :inbox-error %))))))

(defn- vents-path
  [{:keys [closed-vents?] f :filter}]
  (str "/api/vents?status=" (if closed-vents? "all" "open") "&limit=" (if (= "vents" f) 200 0)))

(defn- sync-vents! []
  (let [path (vents-path @state)]
    (-> (request path {})
        (.then (fn [r]
                 (when (= path (vents-path @state))
                   (swap! state assoc :vents r :vents-error nil))))
        (.catch #(failed! :vents-error %)))))

(defn- post-vent!
  [id verb body]
  (swap! state update :busy-super conj id)
  (-> (request (str "/api/vents/" id "/" verb)
               {:method "POST" :headers {"Content-Type" "application/json"}
                :body (js/JSON.stringify (clj->js body))})
      (.then (fn [_]
               (swap! drafts dissoc [:vent-note id])
               (swap! state (fn [s] (cond-> s (= id (:vent-open s)) (dissoc :vent-open))))
               (sync-vents!)))
      (.catch (fn [e] (swap! state assoc :vents-error (.-message e))))
      (.finally (fn [] (swap! state update :busy-super disj id)))))

(defn- sync-super!
  [& [opts]]
  (sync-inbox! opts)
  (when (= "vents" (:filter @state)) (sync-vents!))
  (when-let [id (open-thread @state)] (sync-thread! id)))

(defonce soon (atom nil))

(def retry-ms
  "The waits between tries while the controller cannot be reached: short,
  and capped low, so the page is back soon after the network is. The network
  coming back, or the page being shown again, tries at once."
  [150 300 600 1200 2000])

(def connect-timeout-ms
  "If EventSource stays in CONNECTING this long (e.g. a zombie iOS Safari
  HTTP/2 socket after wake), abort and retry immediately."
  3500)

(def quiet-ms
  "With no word on the stream for this long, it is dead: the server pings it
  every 6 s."
  15000)

(def ^:private touch-device?
  (boolean (try (.-matches (js/matchMedia "(hover: none) and (pointer: coarse)")) (catch :default _ false))))

(defonce link (atom {:tries 0 :heard 0}))

(defn- heard! []
  (when-let [ct (:connect-timer @link)] (js/clearTimeout ct))
  (swap! link assoc :heard (js/Date.now) :connect-timer nil))

(defn- stream-url
  [{:keys [inbox-rev limit filter view]}]
  (let [tid (when (= :thread (first view)) (second view))
        conv (when (= :session (first view)) (second view))]
    (str "/api/super/stream?push=1&limit=" (or limit default-limit)
         "&archived=" (if (= "archived" filter) "1" "0")
         (when inbox-rev (str "&rev=" inbox-rev))
         (when tid (str "&thread=" tid))
         (when conv (str "&conv=" (js/encodeURIComponent conv))))))

(defn- connect!
  []
  (let [{:keys [es timer connect-timer hide-timer]} @link]
    (js/clearTimeout timer)
    (js/clearTimeout connect-timer)
    (js/clearTimeout hide-timer)
    (some-> es .close)
    (let [es (js/EventSource. (stream-url @state))
          mine? #(identical? es (:es @link))
          ct (js/setTimeout
              (fn []
                (when (and (mine?) (= 0 (.-readyState es)))
                  (.close es)
                  (swap! link assoc :es nil :connect-timer nil)
                  (swap! state assoc :live false)
                  (reconnect!)))
              connect-timeout-ms)]
      (swap! link assoc :es es :timer nil :connect-timer ct :hide-timer nil)
      (swap! state assoc :live false)
      (set! (.-onopen es) (fn []
                            (when (mine?)
                              (heard!)
                              (swap! link assoc :tries 0)
                              (swap! state assoc :live true)
                              (when (= "vents" (:filter @state)) (sync-vents!))
                              (let [v (first (:view @state))]
                                (when (= :session v) (sync-agents!) (sync-shown-conversation!))
                                (when (= :router v) (sync-conversation! router-id))
                                (when (= :heavy v) (sync-heavy!))
                                (when (= :laptop v) (sync-machine!))))))
      (set! (.-onerror es) (fn []
                             (when (mine?)
                               (js/clearTimeout (:connect-timer @link))
                               (.close es)
                               (swap! link assoc :es nil :connect-timer nil)
                               (swap! state assoc :live false)
                               (reconnect!))))
      (.addEventListener es "ping" #(when (mine?) (heard!)))
      (.addEventListener es "synced"
                         (fn [_] (when (mine?)
                                   (heard!)
                                   (swap! state assoc :live true :inbox-at (js/Date.now)))))
      (.addEventListener es "inbox"
                         (fn [e] (when (mine?)
                                   (heard!)
                                   (swap! state assoc :live true)
                                   (if (seq (:held @state))
                                     (sync-inbox! {:force? true})
                                     (when-let [body (parse-json (.-data e))]
                                       (let [inbox (js->clj body :keywordize-keys true)]
                                         (when (or (nil? (:inbox @state))
                                                   (not= (:rev inbox) (:inbox-rev @state))
                                                   (not= (:vents-open inbox) (get-in @state [:vents :open])))
                                           (apply-inbox! inbox (.-data e))))))
                                   (when (= "vents" (:filter @state)) (sync-vents!)))))
      (.addEventListener es "patch"
                         (fn [e] (when (mine?)
                                   (heard!)
                                   (swap! state assoc :live true)
                                   (if (seq (:held @state))
                                     (sync-inbox! {:force? true})
                                     (when-let [body (parse-json (.-data e))]
                                       (apply-patch! (js->clj body :keywordize-keys true))))
                                   (when (= "vents" (:filter @state)) (sync-vents!)))))
      (.addEventListener es "thread"
                         (fn [e] (when (mine?)
                                   (heard!)
                                   (when-let [body (parse-json (.-data e))]
                                     (let [t (js->clj body :keywordize-keys true)]
                                       (when (:id t)
                                         (swap! state assoc-in [:threads (:id t)] t)))))))
      (.addEventListener es "transcript"
                         (fn [e] (when (mine?)
                                   (heard!)
                                   (when (= (.-data e) (shown-conversation @state))
                                     (sync-conversation! (.-data e))))))
      (.addEventListener es "changed"
                         (fn [] (when (mine?)
                                  (heard!)
                                  (js/clearTimeout @soon)
                                  (reset! soon (js/setTimeout #(do (sync-super!) (when (= :session (first (:view @state))) (sync-agents!))) 100))))))))

(defn- reconnect!
  []
  (let [{:keys [timer tries es connect-timer]} @link]
    (when-not (or timer (false? (.-onLine js/navigator)))
      (js/clearTimeout connect-timer)
      (some-> es .close)
      (swap! link assoc :es nil :connect-timer nil :tries (inc tries)
             :timer (js/setTimeout connect! (nth retry-ms (min tries (dec (count retry-ms))))))
      (swap! state assoc :live false))))

(defn- kick!
  []
  (when-let [ht (:hide-timer @link)]
    (js/clearTimeout ht)
    (swap! link assoc :hide-timer nil))
  (swap! link assoc :tries 0)
  (connect!)
  (sync-super! {:fresh? true})
  (sync-shown-conversation!))

(defn- hang-up!
  []
  (let [{:keys [es timer connect-timer hide-timer]} @link]
    (js/clearTimeout timer)
    (js/clearTimeout connect-timer)
    (js/clearTimeout hide-timer)
    (some-> es .close)
    (swap! link assoc :es nil :timer nil :connect-timer nil :hide-timer nil)
    (swap! state assoc :live false)))

(defn- watch-link!
  []
  (let [{:keys [es timer heard]} @link
        now (js/Date.now)]
    (cond
      (and es (= 1 (.-readyState es)) (> (- now (or heard 0)) quiet-ms))
      (kick!)

      (and (nil? es) (nil? timer) (not (false? (.-onLine js/navigator))))
      (kick!))))

(defn live-view
  "Whether the page hears the controller: live, or, keeping what it shows,
  reconnecting, or offline while the phone has no network."
  [live]
  [:span.live {:class (when-not live "off")}
   (cond live "live" (false? (.-onLine js/navigator)) "offline" :else "reconnecting")])

(def glyphs {"on-you" "●" "working" "◐" "stuck" "✖" "done" "✓" "archived" "▪" "quiet" "·"})

(def needs-you #{"stopped" "waiting" "followups"})

(def ^:private iso-ms
  "Cached ISO-8601 timestamp to epoch ms, avoiding repeated Date parsing on every render."
  (memoize (fn [iso] (.getTime (js/Date. iso)))))

(defn age-text [iso]
  (when iso
    (let [s (quot (- (js/Date.now) (iso-ms iso)) 1000)]
      (cond (< s 60) "now" (< s 3600) (str (quot s 60) "m") (< s 86400) (str (quot s 3600) "h") :else (str (quot s 86400) "d")))))

(defn- row-label [r]
  (if (and (:goal r) (:item-key r))
    (str (:goal r) "·" (:item-key r))
    (:id r)))

(defn- row-view [selected {:keys [id title line status unread updated-at came-back model final-preview] :as r}]
  [:a.row {:replicant/key id :href (str "#" id)
           :class [(when unread "unread") (when (= id selected) "sel")]
           :on {:click (fn [e] (.preventDefault e) (go! (str "#" id)))}}
   [:span.g {:class status} (glyphs status "·")]
   [:span.id (row-label r)]
   [:span.t title (when model [:span.model {:title model} (str " · " (last (str/split model #"/")))])]
   [:span.age (age-text updated-at)]
   (cond (and line (#{"on-you" "stuck"} status))
         [:span.ln (first (str/split-lines (str line))) (when came-back " · came back")]
         final-preview [:span.ln.last final-preview])])

(defn- triage-form
  [id open busy]
  (let [k (fn [f] [:triage-input id f])
        v (fn [f] (str/trim (get @drafts (k f) "")))
        input (fn [f attrs] [:input.txt (merge {:replicant/on-mount (fn [{:replicant/keys [node]}] (set! (.-value node) (get @drafts (k f) "")))
                                                :on {:input (fn [e] (swap! drafts assoc (k f) (.. e -target -value)))}}
                                               attrs)])]
    (when (= :defer open)
      [:form.own {:on {:submit (fn [e] (.preventDefault e)
                                 (let [until (v :until) after (v :after)]
                                   (when (or (seq until) (seq after))
                                     (post-followup! id "defer" (if (seq until) {:until until} {:after (str/upper-case after)})))))}}
       (input :until {:type "date" :aria-label "Until"})
       (input :after {:placeholder "or after T12" :aria-label "After thread" :size 8})
       [:button.send {:type "submit" :disabled busy} "Defer"]])))

(defn- followup-item [{:keys [busy-super triage fu-selected]} {:keys [id thread text item]}]
  (let [busy (contains? busy-super id)
        checked? (contains? fu-selected id)
        open (get triage id)
        toggle #(swap! state update :triage (fn [m] (if (= % (get m id)) (dissoc m id) (assoc m id %))))
        toggle-sel #(swap! state update :fu-selected (fn [sel] (let [sel (or sel #{})] (if (contains? sel id) (disj sel id) (conj sel id)))))]
    [:div.fu {:replicant/key id :class (when checked? "picked")}
     [:div.fh
      [:label.fsel [:input.fchk {:type "checkbox" :checked checked? :aria-label (str "Select " id) :on {:change toggle-sel}}]]
      [:span.id thread]
      [:span.t text]]
     [:div.fm (str id " · " (:severity item) (when (:due item) " · due again") (when (:imported item) " · imported") " · from " (:by item))]
     [:details [:summary (:why item)] [:p.detail (:brief item)] (when-let [e (:evidence item)] [:p.evidence e])]
     [:div.acts
      [:button {:type "button" :disabled busy :on {:click #(post-followup! id "accept" {})}} "Accept"]
      [:button {:type "button" :disabled busy :class (when (= :defer open) "on") :on {:click #(toggle :defer)}} "Defer"]
      [:button {:type "button" :disabled busy :on {:click #(post-followup! id "dismiss" {})}} "Dismiss"]]
     (triage-form id open busy)]))

(defn- batch-bar [{:keys [busy-super fu-selected]} items allow-dismiss-all?]
  (let [fu-ids (vec (keep #(when (= "followup" (name (:kind %))) (:id %)) items))
        picked (vec (filter #(contains? fu-selected %) fu-ids))
        busy (some busy-super (if (seq picked) picked fu-ids))]
    (cond (seq picked)
          [:div.fu-batch {:replicant/key "fu-batch"}
           [:span (str (count picked) " selected")]
           [:button {:type "button" :disabled busy :on {:click #(post-followups-batch! picked "accept" {})}}
            (str "Accept " (count picked) " as 1")]
           [:button {:type "button" :disabled busy :on {:click #(post-followups-batch! picked "dismiss" {})}}
            (str "Dismiss " (count picked))]
           [:button.plain {:type "button" :disabled busy :on {:click #(swap! state assoc :fu-selected #{})}} "Clear"]]
          (and allow-dismiss-all? (>= (count fu-ids) 2))
          [:div.fu-batch {:replicant/key "fu-batch-all"}
           [:span (str (count fu-ids) " low-severity items")]
           [:button {:type "button" :disabled busy :on {:click #(post-followups-batch! fu-ids "dismiss" {})}}
            "Dismiss all"]])))

(defn- post-plan!
  [id verb body]
  (swap! state update :busy-super conj id)
  (-> (request (str "/api/super/plans/" id "/" verb)
               {:method "POST" :headers {"Content-Type" "application/json"}
                :body (js/JSON.stringify (clj->js (assoc body :id (str "p-" (random-uuid)))))})
      (.then (fn [_] (sync-inbox! {:force? true})))
      (.catch (fn [e] (swap! state assoc :inbox-error (.-message e))))
      (.finally (fn [] (swap! state update :busy-super disj id)))))

(defn- format-gates [gates]
  (when (seq gates)
    (str/join " · " (for [{:keys [name status]} gates
                          :let [label (if (= "review" name) "pre-review" name)]]
                      (str label " " (case (clojure.core/name (or status :unknown)) "pass" "✓" "fail" "✗" "?"))))))

(defn- diff-stat-text [{:keys [summary files first-file]}]
  (when summary
    (str summary
         (cond (and (= 1 files) first-file) (str " · " first-file)
               files (str " · " files (if (= 1 files) " file" " files"))))))

(defn- queue-trouble-item
  [{:keys [busy-super]} selected {:keys [id thread label text resumable? blocking-count]}]
  (let [busy (contains? busy-super thread)
        ref (if (and label (not= "loose" label)) label thread)]
    [:div.q-card.q-trouble {:replicant/key id :class (when (= thread selected) "sel")}
     [:div.q-head
      [:span.g.stuck "!"]
      [:span.id ref]
      (when (pos? (or blocking-count 0))
        [:span.q-pill (str "holding up " blocking-count)])]
     [:a.q-title {:href (str "#" thread) :on {:click (fn [e] (.preventDefault e) (go! (str "#" thread)))}} text]
     [:div.q-acts
      (when resumable?
        [:button.q-btn.primary {:type "button" :disabled busy
                                :on {:click #(post-super! thread "resume" {:id (str "r-" (random-uuid))})}}
         "Resume"])
      [:button.q-btn {:type "button"
                      :on {:click #(go! (str "#" thread))}}
       "Inspect"]]]))

(defn- queue-plan-item
  [{:keys [busy-super]} {:keys [id title text item]}]
  (let [busy (contains? busy-super id)
        plan-items (:items item)
        ready-n (count (filter #(empty? (:after %)) plan-items))
        tomorrow (.slice (.toISOString (js/Date. (+ (js/Date.now) 86400000))) 0 10)]
    [:div.q-card.q-plan {:replicant/key id}
     [:div.q-head
      [:span.g.on-you "◈"]
      [:span.id id]
      [:span.q-pill.neutral (str (count plan-items) " items · " ready-n " ready")]]
     [:div.q-title (or title text)]
     (when-let [dw (:done-when item)] [:div.q-sub (str "Done when: " dw)])
     (when (seq plan-items)
       [:details.q-plan-items
        [:summary "Preview items"]
        [:ul
         (for [{:keys [ref title after]} plan-items]
           [:li {:replicant/key ref}
            [:span.id ref] " " title
            (when (seq after) [:span.q-after (str " · after " (str/join ", " after))])])]])
     [:div.q-acts
      [:button.q-btn.primary {:type "button" :disabled busy :on {:click #(post-plan! id "accept" {})}}
       (str "Start " ready-n)]
      [:button.q-btn {:type "button" :disabled busy :on {:click #(post-plan! id "defer" {:until tomorrow})}}
       "Later"]
      [:button.q-btn.muted {:type "button" :disabled busy :on {:click #(post-plan! id "dismiss" {:reason "Dismissed"})}}
       "Dismiss"]]]))

(defn- ask-item [selected {:keys [id thread text item label blocking-count gates diff-stat ask-kind]}]
  (let [ak (clojure.core/name (or ask-kind (:kind item) :question))
        review? (= "review" ak)
        gs (when review? (or (format-gates gates) "gates: not run"))
        ds (when review? (diff-stat-text diff-stat))
        has-meta? (or (pos? (or blocking-count 0)) ds gs)]
    [:a.row.q-ask {:replicant/key id :href (str "#" thread) :class (when (= thread selected) "sel")
                   :on {:click (fn [e] (.preventDefault e) (go! (str "#" thread)))}}
     [:span.g.on-you (if review? "◆" "?")]
     [:span.id (if (and label (not= "loose" label)) label thread)]
     [:span.t text]
     [:span.age (cond review? "review" (:stopped item) "waiting" :else id)]
     (when has-meta?
       [:span.q-meta
        (when (pos? (or blocking-count 0))
          [:span.q-pill (str "holding up " blocking-count)])
        (when ds [:span.q-stat ds])
        (when gs [:span.q-gates gs])])]))

(defn- goal-strip-str [strip]
  (apply str (for [{:keys [state]} strip]
               (case (clojure.core/name (or state :ready))
                 "done" "■"
                 "running" "◐"
                 "needs-you" "?"
                 "stopped" "!"
                 "□"))))

(defn- goals-list-view [goals]
  (let [active (filter #(= "active" (clojure.core/name (or (:state %) :active))) goals)]
    (if (empty? active)
      [:p.empty "No active goals yet."]
      [:div.q-goals {:replicant/key "goals"}
       (for [{:keys [id title done-when strip moving-summary waves]} active]
         [:div.q-goal-card {:replicant/key id}
          [:div.q-head
           [:span.id id]
           [:span.q-strip (goal-strip-str strip)]
           [:span.age moving-summary]]
          [:div.q-title title]
          (when done-when [:div.q-sub (str "Done when: " done-when)])
          (for [[wk wlabel] [[:now "Now"] [:next "Next"] [:later "Later"]]
                :let [xs (get waves wk)]
                :when (seq xs)]
            [:div.q-wave {:replicant/key wlabel}
             [:div.q-wave-h wlabel]
             (for [{:keys [item-key title state thread after-keys landed] iid :id} xs
                   :let [st (clojure.core/name (or state :ready))
                         g (case st "done" "✓" "running" "◐" "needs-you" "?" "stopped" "!" "ready" "·" "□")
                         cls (case st "done" "done" "running" "working" "needs-you" "on-you" "stopped" "stuck" "quiet")
                         body (list [:span.g {:class cls} g] " " [:span.id (or item-key iid)] " " title
                                    (when landed [:span.q-after (str " · " (subs landed 0 (min 8 (count landed))))])
                                    (when (seq after-keys) [:span.q-after (str " · after " (str/join ", " after-keys))]))]]
               (if thread
                 [:a.q-wave-item {:replicant/key iid :href (str "#" thread)
                                  :on {:click (fn [e] (.preventDefault e) (go! (str "#" thread)))}} body]
                 [:div.q-wave-item {:replicant/key iid} body]))])])])))

(defn- needs-you-view
  [s items selected]
  (let [q (:queue s)
        q-ny (:needs-you q)
        by-ask (into {} (for [it items :when (not= "followup" (clojure.core/name (:kind it)))] [(:id it) it]))
        fus (filter #(= "followup" (clojure.core/name (:kind %))) items)
        seen-asks (set (keep #(when (= "ask" (clojure.core/name (:kind %))) (:id %)) q-ny))
        extra-asks (remove #(or (= "followup" (clojure.core/name (:kind %))) (seen-asks (:id %))) items)
        any? (or (seq q-ny) (seq items))]
    (if any?
      [:div.needs-you {:replicant/key "needs-you"}
       (batch-bar s items false)
       (for [entry q-ny]
         (case (clojure.core/name (:kind entry))
           "trouble" (queue-trouble-item s selected entry)
           "plan" (queue-plan-item s entry)
           "ask" (ask-item selected (merge (get by-ask (:id entry)) entry))
           nil))
       (for [it extra-asks] (ask-item selected it))
       (for [fu fus] (followup-item s fu))]
      (when (and q (:calm? q))
        [:div.calm-banner {:replicant/key "calm"} (or (:calm-line q) "Nothing needs you.")]))))

(defn- backlog-view
  [s items]
  (when (seq items)
    [:div.backlog {:replicant/key "backlog"}
     (batch-bar s items true)
     (for [it items] (followup-item s it))]))

(defn- vent-view
  [{:keys [busy-super vent-open]} {:keys [id at from thread text status note by of closed-at kind area count sightings followup]}]
  (let [busy (contains? busy-super id)
        open? (= "open" status)
        times (or count (if (sequential? sightings) (clojure.core/count sightings) sightings))
        draft [:vent-note id]]
    [:div.vent {:replicant/key id}
     [:div.vh [:span.id id]
      (for [[k v] [["kind" kind] ["area" area]] :when v] [:span.vtag {:replicant/key k} v])
      (when (and (number? times) (< 1 times)) [:span.vtag (str "×" times)])
      [:span.age {:title at} (age-text at)]]
     [:details [:summary [:span.vt text]]]
     (when note [:p.vn note])
     [:div.fm (.toLocaleDateString (js/Date. at)) " · " from
      (when thread (list " · " [:a {:href (str "#" thread) :on {:click (fn [e] (.preventDefault e) (go! (str "#" thread)))}} thread]))
      (when-not open? (str " · " (case status "wontfix" "dismissed" "duplicate" (str "duplicate of " of) status)
                           (when by (str " by " by)) (when closed-at (str ", " (age-text closed-at)))))
      (when followup (str " · " (:id followup) " " (:state followup)))]
     [:div.acts
      (if open?
        (list
         (when-not (#{"proposed" "deferred"} (:state followup))
           [:button {:type "button" :replicant/key "promote" :disabled busy :on {:click #(post-vent! id "followup" {})}} "Promote to follow-up"])
         [:button {:type "button" :replicant/key "dismiss" :disabled busy :class (when (= id vent-open) "on") :aria-expanded (str (= id vent-open))
                   :on {:click #(swap! state update :vent-open (fn [o] (when-not (= id o) id)))}} "Dismiss"])
        [:button {:type "button" :replicant/key "reopen" :disabled busy :on {:click #(post-vent! id "close" {:status "open" :note note})}} "Reopen"])]
     (when (and open? (= id vent-open))
       [:form.own {:on {:submit (fn [e] (.preventDefault e)
                                  (post-vent! id "close" {:status "wontfix" :note (str/trim (get @drafts draft (or note "")))}))}}
        [:input.txt {:placeholder "Why (optional)" :aria-label (str "Why " id " is dismissed") :enterkeyhint "send"
                     :replicant/on-mount (fn [{:replicant/keys [node]}]
                                           (set! (.-value node) (get @drafts draft (or note "")))
                                           (.focus node))
                     :on {:input (fn [e] (swap! drafts assoc draft (.. e -target -value)))}}]
        [:button.send {:type "submit" :disabled busy} "Dismiss"]])]))

(def ^:private closed-vents-shown 20)

(defn- vents-view
  [{:keys [closed-vents? vents-error] {:keys [vents]} :vents :as s}]
  (let [{open true closed false} (group-by #(= "open" (:status %)) vents)]
    [:div.vents {:replicant/key "vents"}
     (when vents-error [:p.conflict {:role "alert"} vents-error])
     (cond (nil? vents) (when-not vents-error [:p.empty "Loading"])
           (and (empty? open) (not closed-vents?)) [:p.empty "No open vents"])
     ;; Each list in its own node: Replicant fails to move a reopened vent past the button between them.
     [:div {:replicant/key "open"} (for [v open] (vent-view s v))]
     [:button.vmore {:type "button" :replicant/key "more" :aria-expanded (str (boolean closed-vents?))
                     :on {:click #(do (swap! state update :closed-vents? not) (sync-vents!))}}
      (if closed-vents? "Hide closed" "Show recently closed")]
     [:div {:replicant/key "closed"} (when closed-vents? (for [v (take closed-vents-shown closed)] (vent-view s v)))]]))

(defn- filter! [f]
  (let [prev (:filter @state)]
    (.setItem js/localStorage "inbox-filter" f)
    (swap! state #(-> % (assoc :filter f) (dissoc :vent-open)))
    (when (= "vents" f) (sync-vents!))
    (when (or (= "archived" f) (= "archived" prev))
      (sync-inbox! {:force? true})
      (connect!))))

(defn- load-more! []
  (swap! state update :limit (fnil + default-limit) limit-step)
  (sync-inbox! {:force? true}))

(defn- chip [current f label]
  [:button.chip {:type "button" :class (when (= f current) "on") :on {:click #(filter! f)}} label])

(def toast-ms 5000)

(defn- router-off? [inbox]
  (false? (get-in inbox [:router :enabled])))

(defn- say!
  []
  (let [text (str/trim (get @drafts :say ""))
        sheet? (= :say (:sheet @state))
        off? (router-off? (:inbox @state))
        capture! (fn []
                   (request "/api/super/capture"
                            {:method "POST" :headers {"Content-Type" "application/json"}
                             :body (js/JSON.stringify (clj->js {:id (str "c-" (random-uuid)) :text text}))}))]
    (when-not (str/blank? text)
      (swap! state assoc :saying true :say-error nil)
      (-> (if off?
            (capture!)
            (request "/api/super/say"
                     {:method "POST" :headers {"Content-Type" "application/json"}
                      :body (js/JSON.stringify (clj->js {:id (str "s-" (random-uuid)) :text text}))}))
          (.then (fn [r]
                   (swap! drafts dissoc :say)
                   (.forEach (.querySelectorAll js/document ".say input, .say textarea") (fn [el] (set! (.-value el) "")))
                   (let [said (cond (:followup r) "Filed in Loose"
                                    (:thread r) (str "Sent to " (:thread r))
                                    :else "Sent to the Desk")]
                     (if sheet?
                       (let [toast {:text said}]
                         (swap! state (fn [s] (cond-> (assoc s :toast toast :say-closing false) (= :say (:sheet s)) (assoc :sheet nil))))
                         (js/setTimeout #(swap! state (fn [s] (cond-> s (identical? toast (:toast s)) (dissoc :toast)))) toast-ms))
                       (swap! state assoc :said said)))))
          (.catch (fn [e] (swap! state assoc (if sheet? :say-error :inbox-error) (.-message e))))
          (.finally (fn [] (swap! state assoc :saying false) (sync-inbox!)))))))

(defn- say-view [{:keys [saying said sheet inbox]}]
  (let [placeholder (or said (if (router-off? inbox) "Capture a note or ask…" "Tell the Desk…"))]
    [:form.say {:replicant/key "say" :on {:submit (fn [e] (.preventDefault e) (say!))}}
     [:input.txt {:placeholder placeholder :aria-label placeholder :enterkeyhint "send"
                  :replicant/on-mount (fn [{:replicant/keys [node]}]
                                        (set! (.-value node) (get @drafts :say ""))
                                        (when (= :say sheet) (.focus node)))
                  :on {:input (fn [e] (swap! drafts assoc :say (.. e -target -value)))}}]
     [:button.send {:type "submit" :disabled saying} (if saying "…" "Send")]]))

(defn- shown-sections
  [{:keys [inbox] :as s}]
  (let [sections (:sections inbox)]
    (case (:filter s "all")
      ("you" "goals" "backlog" "vents") []
      "archived" (filter #(= "archived" (:section %)) sections)
      (remove #(or (= "archived" (:section %)) (needs-you (:section %))) sections))))

(defn- list-order
  [{:keys [inbox] :as s}]
  (distinct (concat (when (#{"all" "you"} (:filter s "all"))
                      (for [it (:needs-you inbox) :when (not= "followup" (name (:kind it)))] (:thread it)))
                    (for [{:keys [threads]} (shown-sections s) t threads] (:id t)))))

(defn step-thread
  "The thread STEP rows from CURRENT in ORDER: the first row (or the last,
  going up) when CURRENT is not in it, and nil past either end."
  [order current step]
  (let [v (vec order)
        i (.indexOf v current)]
    (if (neg? i)
      (if (pos? step) (first v) (peek v))
      (get v (+ i step)))))

(def ^:private all-places
  [{:view :term :label "Term" :icon [[:path {:d "M4 17l6-5-6-5M12 19h8"}]]}
   {:view :router :label "Router" :icon [[:rect {:x 3 :y 4 :width 18 :height 16}] [:path {:d "M12 4v16"}]]}
   {:view :docs :label "Docs" :icon [[:path {:d "M4 6h16M4 12h16M4 18h10"}]]}
   {:view :jj :label "jj" :note "Changes in every repo"}
   {:view :heavy :label "Heavy" :note "Heavy jobs running and waiting, here and on the builder"}
   {:view :laptop :label "Laptop" :note "Uptime and reboot"}])

(defn at-login-screen? [s]
  (= "login-screen" (get-in s [:machine :session-state])))

(defn places
  "The views besides Inbox, in order: the desktop links them from the
  Inbox's header, the phone from its dock, those with a :note under More."
  [{:keys [inbox] :as s}]
  (cond->> all-places
    (router-off? inbox) (remove #(= :router (:view %)))
    (at-login-screen? s) (map #(cond-> % (= :laptop (:view %)) (assoc :badge "Login screen" :note "At the login screen")))))

(defn place-link
  "The attributes of a link to VIEW."
  [view]
  (let [hash (str "#" (name view))]
    {:href hash :on {:click (fn [e] (.preventDefault e) (swap! state assoc :sheet nil) (go! hash))}}))

(defn- icon [shapes]
  (into [:svg {:viewBox "0 0 24 24" :fill "none" :stroke "currentColor" :stroke-width "1.75" :aria-hidden "true"}] shapes))

(defn- dock-view
  [{:keys [view sheet] :as s}]
  (let [v (first view)
        here ({:thread :inbox :session :inbox :doc :docs} v v)
        {main false extra true} (group-by #(contains? % :note) (places s))
        tab (fn [v label shapes]
              [:a.dock-tab (cond-> (assoc (place-link v) :replicant/key label)
                             (= v here) (assoc :aria-current "page"))
               (icon shapes) label])]
    [:div.dock-wrap {:replicant/key "dock"}
     (when (= :more sheet)
       [:div.sheet-scrim {:replicant/key :more
                          :on {:click (fn [e] (when (= (.-target e) (.-currentTarget e)) (swap! state assoc :sheet nil)))}}
        [:nav.sheet {:aria-label "More views"}
         (for [{:keys [view label note]} extra]
           [:a.sheet-row (assoc (place-link view) :replicant/key label)
            [:b label] [:span note]])]])
     [:nav.dock {:aria-label "Views"}
      (tab :inbox "Inbox" [[:path {:d "M22 12h-6l-2 3h-4l-2-3H2"}] [:path {:d "M5.5 5 2 12v7h20v-7l-3.5-7z"}]])
      (for [{:keys [view label icon]} main] (tab view label icon))
      [:button.dock-tab {:type "button" :aria-expanded (str (= :more sheet))
                         :class (when (some #(= here (:view %)) extra) "here")
                         :on {:click #(swap! state update :sheet (fn [open] (when-not (= :more open) :more)))}}
       (icon [[:path {:d "M5 12h.01M12 12h.01M19 12h.01" :stroke-width "3" :stroke-linecap "round"}]]) "More"]]]))

(defn- list-view [{:keys [inbox inbox-error live queue] :as s}]
  (let [f (:filter s "all")
        items (:needs-you inbox)
        backlog (:backlog inbox)
        q queue
        shown (shown-sections s)
        selected (open-thread s)]
    [:section.list
     [:header.lh
      [:h1 "varv"]
      (for [{:keys [view label badge]} (places s)]
        [:a.link (merge {:replicant/key label} (place-link view)) label (when badge [:span.place-badge badge])])
      [:button.link.help-btn {:type "button" :title "Keyboard shortcuts (?)" :aria-label "Keyboard shortcuts"
                              :on {:click #(swap! state update :help-open not)}} "?"]
      (live-view live)]
     [:div.chips (chip f "all" "All") (chip f "you" "Needs you")
      (when (seq (:goals q)) (chip f "goals" "Goals"))
      (chip f "backlog" "Backlog") (chip f "archived" "Archived")
      (let [n (get-in s [:vents :open] 0)]
        (when (or (pos? n) (= f "vents")) (chip f "vents" (if (pos? n) (list "Vents " [:span.vcount n]) "Vents"))))]
     (when (and (= f "all") (:digest q)) [:p.paused (str "Desk: " (:digest q))])
     (when (at-login-screen? s)
       [:a.paused.login-line (assoc (place-link :laptop) :replicant/key "login-line") "The laptop is at its login screen ›"])
     (when-let [l (get-in inbox [:router :line])] [:p.paused l])
     (cond inbox-error [:p.empty inbox-error]
           (nil? inbox) [:p.empty "Loading"]
           (and (= f "backlog") (empty? backlog)) [:p.empty "Nothing in backlog"]
           (and (= f "you") (empty? items) (empty? (:needs-you q))) [:p.empty (or (:calm-line q) "Nothing needs you")]
           (and (not (#{"goals" "backlog" "vents"} f)) (empty? shown) (empty? items) (empty? (:needs-you q))) [:p.empty (or (:calm-line q) "No threads")])
     (when (= f "goals") (goals-list-view (:goals q)))
     (when (= f "backlog") (backlog-view s backlog))
     (when (= f "vents") (vents-view s))
     (when (#{"all" "you"} f) (needs-you-view s items selected))
     (let [ny-threads (if (= "all" f)
                        (set (concat (keep :thread (:needs-you q))
                                     (keep #(when (not= "followup" (clojure.core/name (:kind %))) (:thread %)) items)))
                        #{})
           show-quiet? (:show-quiet s)]
       (for [{:keys [section threads more]} shown
             :let [ts (if (seq ny-threads) (remove #(contains? ny-threads (:id %)) threads) threads)]
             :when (seq ts)]
         (if (and (= "all" f) (= "quiet" section))
           [:div {:replicant/key "quiet-fold"}
            [:button.quiet-toggle {:type "button"
                                   :aria-expanded (str (boolean show-quiet?))
                                   :on {:click #(swap! state update :show-quiet not)}}
             (str (if show-quiet? "▾ " "▸ ") (count ts) " loose / quiet")]
            (when show-quiet? (map #(row-view selected %) ts))
            (when (and show-quiet? more)
              [:button.more-rows {:type "button" :replicant/key "more-quiet"
                                  :on {:click load-more!}}
               "Show more"])]
           [:div {:replicant/key section}
            (map #(row-view selected %) ts)
            (when more
              [:button.more-rows {:type "button" :replicant/key (str "more-" section)
                                  :on {:click load-more!}}
               "Show more"])])))
     (say-view s)]))

(defonce timers (atom {}))

(defn- send-reply!
  [thread body]
  (swap! state update :busy-super conj thread)
  (-> (fetch! (str "/api/super/threads/" thread "/reply")
              {:method "POST" :headers {"Content-Type" "application/json"}
               :body (js/JSON.stringify (clj->js body))})
      (.then (fn [response]
               (-> (.text response)
                   (.then (fn [text]
                            (let [b (js->clj (parse-json text) :keywordize-keys true)]
                              (cond (.-ok response) (swap! state update :conflicts dissoc thread)
                                    (and (= 409 (.-status response)) (map? b)) (swap! state assoc-in [:conflicts thread] b)
                                    :else (swap! state assoc :inbox-error
                                                 (or (when (map? b) (:error b))
                                                     (str "Request failed: " (.-status response) " " (.-statusText response)))))))))))
      (.catch (fn [e] (swap! state assoc :inbox-error (.-message e))))
      (.finally (fn []
                  (swap! state update :busy-super disj thread)
                  (sync-super!)))))

(defn- queue-reply!
  [thread label body]
  (let [t (get-in @state [:threads thread])
        body (merge {:id (str "p-" (random-uuid)) :asks-version (:asks-version t) :picks {} :note ""} body)]
    (js/clearTimeout (get @timers thread))
    (swap! timers assoc thread
           (js/setTimeout (fn []
                            (swap! timers dissoc thread)
                            (swap! state update :outgoing dissoc thread)
                            (send-reply! thread body))
                          undo-ms))
    (swap! state assoc-in [:outgoing thread] {:label label :body body})))

(defn- undo! [thread]
  (js/clearTimeout (get @timers thread))
  (swap! timers dissoc thread)
  (swap! state update :outgoing dissoc thread))

(defn- ask-card [thread outgoing busy gates {:keys [id text options recommended stopped kind details evidence revision evidence-sha diff-stat]}]
  (let [waiting (when outgoing (some (fn [[k v]] (when (= (name k) id) v)) (get-in outgoing [:body :picks])))
        answer-key [:answer thread id]
        review? (= "review" (name kind))
        gs (when review? (or (format-gates gates) "gates: not run"))
        ds (when review? (diff-stat-text diff-stat))
        large-diff? (and review? (> (:total diff-stat 0) 120))
        demote-approve? (and large-diff? (or touch-device? (< (.-innerWidth js/window) 600)))]
    [:div.ask {:replicant/key id :class (when stopped "stopped")}
     [:div.kind (str (name kind) (when (and stopped (not review?)) " · waiting"))]
     [:div.q text]
     (when (and review? (or ds gs))
       [:div.q-review-meta
        (when ds [:span.q-stat ds])
        (when gs [:span.q-gates gs])])
     (when large-diff?
       [:div.q-laptop-note "Large diff — best reviewed on the laptop."])
     (when (or details evidence)
       [:details [:summary "Details"]
        (when details [:p.detail details])
        (when evidence [:p.evidence evidence])])
     (when review?
       [:button.opt {:type "button" :disabled busy
                     :class (when-not demote-approve? "rec")
                     :on {:click #(post-super! thread "approve" {:id (str "ap-" (random-uuid)) :ask id
                                                                 :revision revision :evidence-sha evidence-sha})}}
        (if demote-approve? "Approve anyway (large diff)" "Approve")])
     (into [:div.opts]
           (map (fn [{oid :id label :label}]
                  [:button.opt {:replicant/key oid :type "button" :disabled busy
                                :class [(when (= oid recommended) "rec") (when (= oid waiting) "picked")]
                                :on {:click #(queue-reply! thread label {:picks {id oid}})}}
                   [:span label]
                   (when (= oid recommended) [:span.tag "★ recommended"])]))
           options)
     [:form.own {:on {:submit (fn [e]
                                (.preventDefault e)
                                (let [v (str/trim (get @drafts answer-key ""))]
                                  (when-not (str/blank? v)
                                    (swap! drafts dissoc answer-key)
                                    (set! (.-value (.querySelector (.-target e) "input")) "")
                                    (queue-reply! thread v {:answers {id v}}))))}}
      [:input.txt {:placeholder (if review? "Request changes or comment" "Your own answer")
                   :aria-label (str "Answer to " id) :enterkeyhint "send"
                   :replicant/on-mount (fn [{:replicant/keys [node]}] (set! (.-value node) (get @drafts answer-key "")))
                   :on {:input (fn [e] (swap! drafts assoc answer-key (.. e -target -value)))}}]
      [:button.send {:type "submit" :disabled busy} (if review? "Request changes" "Send answer")]]]))

(def progress-kinds
  {"milestone" "milestone" "note" "note" "ask-opened" "asked" "reply-sent" "replied" "worker-started" "started"
   "worker-finished" "finished" "worker-steered" "steered" "asks-answered-in-chat" "in chat"})

(defn- progress-text [asks {:keys [kind data]}]
  (case kind
    ("milestone" "note") (:text data)
    "ask-opened" (:text (some #(when (= (:id data) (:id %)) %) asks) (:text data))
    "reply-sent" (str/join "; " (remove str/blank? (concat (for [[a o] (:picks data)
                                                                   :let [ask (some #(when (= (name a) (:id %)) %) asks)]]
                                                               (or (some #(when (= o (:id %)) (:label %)) (:options ask)) o))
                                                           (vals (:answers data))
                                                           [(when (seq (:dismiss data)) "dismissed") (:note data)])))
    "worker-started" (str (:id data) " started")
    "worker-finished" (str (:id data) " " (:state data) (when-let [l (:landed data)] (str ", landed " (subs l 0 (min 8 (count l))))))
    "worker-steered" "by the Router"
    "asks-answered-in-chat" "answered in the Worker's chat"
    ""))

(defn- clock [iso]
  (when iso
    (let [d (js/Date. iso)
          pad #(.padStart (str %) 2 "0")]
      (str (pad (.getHours d)) ":" (pad (.getMinutes d))))))

(defn- progress-view [t]
  (let [evs (take-last 8 (filter (comp progress-kinds :kind) (:events t)))]
    (when (seq evs)
      (list [:h2 "Progress"]
            (for [{n :seq :keys [kind at] :as e} evs]
              [:div.ev {:replicant/key n :class (when (= "milestone" kind) "ms")}
               [:span.w (clock at)]
               [:span [:span.k (progress-kinds kind)] " " (progress-text (:asks t) e)]])))))

(defn- note-view [id busy placeholder]
  [:form.own.noted {:on {:submit (fn [e]
                                  (.preventDefault e)
                                  (let [v (str/trim (get @drafts [:note id] ""))]
                                    (when-not (str/blank? v)
                                      (swap! drafts dissoc [:note id])
                                      (set! (.-value (.querySelector (.-target e) "textarea")) "")
                                      (queue-reply! id "note" {:note v}))))}}
   [:textarea {:placeholder placeholder :aria-label "Note" :rows 2
               :replicant/on-mount (fn [{:replicant/keys [node]}] (set! (.-value node) (get @drafts [:note id] "")))
               :on {:input (fn [e] (swap! drafts assoc [:note id] (.. e -target -value)))}}]
   [:button.send {:type "submit" :disabled busy} "Send note"]])

(defn- status-text [{:keys [status execution]}]
  (case status "on-you" "waiting on you" "stuck" "needs attention" (or execution status)))

(defn- detail-view [{:keys [threads conflicts busy-super inbox-error outgoing agents inbox live queue] :as s} id]
  (let [t (get threads id)
        row (some #(when (= id (:id %)) %) (mapcat :threads (:sections inbox)))
        busy (contains? busy-super id)
        open (sort-by :seq (filter #(= "open" (:state %)) (:asks t)))
        has-review? (boolean (some #(= "review" (clojure.core/name (or (:kind %) :question))) open))
        w (last (:workers t))
        paused (:paused w)
        failed? (= "failed" (some-> (:state w) clojure.core/name))
        trouble-row (some #(when (and (= "trouble" (clojure.core/name (:kind %))) (= id (:thread %))) %) (:needs-you queue))
        session (some #(when (= (:conversation w) (:id %)) (:id %)) agents)
        crumb (row-label (or t row {:id id}))
        blks (or (not-empty (:blocks-labels t)) (:blocks t))
        standing-status (cond paused "stuck" failed? "stuck" :else (:status row))
        standing-label (cond paused "paused"
                             failed? "failed"
                             has-review? "review waiting"
                             :else (status-text (merge {:execution (:execution t)} row)))]
    [:section.detail
     [:header.dh
      [:div.top
       [:button.back {:type "button" :on {:click #(back!)}} "‹ Inbox"]
       [:span.id crumb]
       (when (not= crumb id) [:span.id.sub id])
       (live-view live)]
      [:h1 (or (:title t) (:title row))]
      [:div.meta
       [:span.g {:class standing-status} (glyphs standing-status "·")] " " [:span.standing {:class standing-status} standing-label]
       (when w (str " · " (:id w) " " (cond paused "paused" :else (clojure.core/name (:state w)))))
       (when-let [gt (:goal-title t)] (str " · " (:goal t) " " gt))
       (when (seq blks) (list " · " [:span.q-pill (str "holding up " (count blks) ": " (str/join ", " blks))]))
       (when session
         (list " · " [:a {:href (str "#s/" session)
                          :on {:click (fn [e] (.preventDefault e) (go! (str "#s/" session)))}} "Transcript ›"]))]]
     [:div.body
      (cond (nil? t) [:p.empty (or inbox-error "Loading")]
            :else
            (list
             (when-let [c (get conflicts id)]
               [:p.conflict (str "Already answered elsewhere" (when (empty? (:asks c)) "; nothing is open"))])
             (when inbox-error [:p.conflict inbox-error])
             (when (or paused failed? trouble-row)
               [:div.q-card.q-trouble {:replicant/key "detail-trouble"}
                [:div.q-head [:span.g.stuck "!"] [:span.id (if paused "Worker paused" "Worker failed")]]
                [:div.q-title (or (:text trouble-row) (:reason w) "Stopped")]
                (when (or paused (:resumable? trouble-row))
                  [:div.q-acts
                   [:button.q-btn.primary {:type "button" :disabled busy
                                           :on {:click #(post-super! id "resume" {:id (str "r-" (random-uuid))})}}
                    "Resume"]])])
             (map #(ask-card id (get outgoing id) busy (:gates t) %) open)
             (when-not has-review?
               (for [f (:followups t) :when (or (= "proposed" (:state f)) (:due f))]
                 (followup-item s {:id (:id f) :thread id :text (:title f) :item f})))
             (when (and (empty? open) (:summary t)) [:p.summary (:summary t)])
             (when-let [text (:final t)]
               [:div.final [:h2 (str "Last message from " (:final-from t))] (into [:div.md] (markdown text))])
             (progress-view t)
             (note-view id busy (if (:resolved-at t) "Message to reopen this thread" "Note to the Worker"))
             (when-not (:resolved-at t)
               (list
                [:div.acts
                 [:button {:type "button" :disabled busy
                           :on {:click (fn [] (swap! state assoc-in [:kept-unread id] true)
                                         (post-super! id "read" {:read false}))}} "Unread"]
                 (when (seq open)
                   [:button {:type "button" :disabled busy :on {:click #(post-super! id "dismiss" {:id (str "d-" (random-uuid))})}} "Dismiss"])
                 [:button {:type "button" :disabled busy :on {:click #(post-super! id "archive" {:id (str "a-" (random-uuid))})}} "Archive"]]))))]]))

(defn- toast-view [{:keys [outgoing toast]}]
  (if-let [[thread {:keys [label]}] (first outgoing)]
    [:div.toast.undo-pill {:replicant/key (str thread "-" label)}
     [:span.undo-label "✓ Sending " [:b label]]
     [:button {:type "button" :on {:click #(undo! thread)}} "Undo"]
     [:div.undo-bar {:style {:animation-duration (str undo-ms "ms")}}]]
    (when toast [:div.toast {:role "status"} [:span (:text toast)]])))

(defn- empty-detail [{:keys [inbox]}]
  [:section.detail.none
   [:p.empty (if (pos? (:badge inbox 0)) "Pick a thread" (str "Nothing needs you · " (clock (.toISOString (js/Date.)))))]])

(defn- session-view [{:keys [agents current conversations error attachments sending] :as s}]
  (let [conversation (get conversations current)
        live (live? s current)]
    [:div.shell
     [:header.masthead [:button.back {:type "button" :on {:click #(back!)}} "‹ Inbox"] [:h1 "Sessions"]]
     (into [:nav.tabs] (map #(tab-view current %)) agents)
     (cond current (thread-view current conversation (contains? (:loading-earlier s) current))
           (nil? agents) [:main#thread.thread (when error [:p.empty error])]
           :else [:main#thread.thread [:p.empty "No live sessions."]])
     (when current (status-view live (:busy conversation) error))
     (when live (attachments-view current (get attachments current)))
     (when live (composer-view current sending))]))

(defn- router-view
  [{:keys [conversations error live inbox] :as s}]
  (let [conversation (get conversations router-id)]
    [:div.shell.router
     [:header.masthead [:button.back {:type "button" :on {:click #(back!)}} "‹ Inbox"] [:h1 "Router"]
      (live-view live)]
     (if conversation
       (thread-view router-id conversation (contains? (:loading-earlier s) router-id))
       [:main#thread.thread [:p.empty (if error "Could not load the Router's conversation" "Loading")]])
     (cond error [:div.status.error error]
           (get-in inbox [:router :line]) [:div.status (get-in inbox [:router :line])]
           (:busy conversation) [:div.status "Working"])
     (say-view s)]))

(defn- sync-docs! []
  (-> (request "/api/docs" {})
      (.then (fn [docs] (swap! state assoc :docs docs :docs-error nil)))
      (.catch (fn [e] (swap! state assoc :docs-error (.-message e))))))

(defn doc-hash [path]
  (str "#doc/" (js/encodeURIComponent path)))

(defn- home-path [path]
  (str/replace path #"^/home/[^/]+/" "~/"))

(defn- doc-row [{:keys [path title description thread modified temporary]}]
  [:a.row.doc {:replicant/key path :href (doc-hash path)
               :on {:click (fn [e] (.preventDefault e) (go! (doc-hash path)))}}
   [:span.t title]
   [:span.age (age-text modified)]
   (when (seq description) [:span.ds description])
   [:span.src (when thread [:b thread]) (when temporary [:b.tmp "temporary"]) (home-path path)]])

(defn- matches? [query doc]
  (str/includes? (str/lower-case (str/join " " ((juxt :title :description :path :thread) doc))) query))

(defn- docs-view [{:keys [docs docs-error doc-query]}]
  (let [q (str/lower-case (str/trim (str doc-query)))
        shown (filter #(matches? q %) docs)]
    [:div.shell.docs
     [:header.masthead [:button.back {:type "button" :on {:click #(back!)}} "‹ Inbox"] [:h1 "Docs"]]
     [:input.txt.search {:type "search" :placeholder "Search docs" :aria-label "Search docs"
                         :replicant/on-mount (fn [{:replicant/keys [node]}] (set! (.-value node) doc-query))
                         :on {:input (fn [e] (swap! state assoc :doc-query (.. e -target -value)))}}]
     [:main.doclist
      (cond docs-error [:p.empty (str "Could not load the docs. " docs-error)]
            (nil? docs) [:p.empty "Loading"]
            (empty? shown) [:p.empty (if (seq q) "No doc matches" "No docs yet")])
      (map doc-row shown)]]))

(def ^:private doc-zoom-key "varv-doc-zoom")
(def ^:private doc-zooms [1.0 1.15 1.3 0.9])
(def ^:private doc-download-max (* 5 1024 1024))
(defonce ^:private doc-frame-ref (atom nil))
(defonce ^:private doc-state-poll (atom nil))

(defn- saved-doc-zoom []
  (try (let [v (js/parseFloat (.getItem js/localStorage doc-zoom-key))]
         (if (some #{v} doc-zooms) v 1.0))
       (catch :default _ 1.0)))

(defn- post-doc! [msg]
  (when-let [win (some-> @doc-frame-ref .-contentWindow)]
    (try (.postMessage win (clj->js msg) "*") (catch :default _ nil))))

(defn- stop-doc-poll! []
  (when-let [id @doc-state-poll]
    (js/clearInterval id)
    (reset! doc-state-poll nil)))

(defn- current-doc-meta [path]
  (let [d (some #(when (= path (:path %)) %) (:docs @state))]
    {:path path
     :title (or (:title d) (home-path path))
     :thread (:thread d)
     :kind (:kind d)
     :temporary (boolean (:temporary d))}))

(defn- fetch-doc-state! [path init?]
  (-> (request (str "/api/docs/state?path=" (js/encodeURIComponent path)) {})
      (.then (fn [{:keys [version] doc-state :state}]
               (when (= [:doc path] (:view @state))
                 (let [prev (:doc-state-ver @state)]
                   (swap! state assoc :doc-state-ver version)
                   (if init?
                     (post-doc! {:type "varv-doc-init" :meta (current-doc-meta path) :version version :state doc-state})
                     (when (not= prev version)
                       (post-doc! {:type "varv-doc-state" :version version :state doc-state})))))))
      (.catch (fn [_]
                (when init?
                  (post-doc! {:type "varv-doc-init" :meta (current-doc-meta path) :version 0 :state nil}))))))

(defn- start-doc-session! [path]
  (stop-doc-poll!)
  (swap! state assoc :doc-gate nil :doc-state-ver nil)
  (post-doc! {:type "varv-doc-zoom" :scale (or (:doc-zoom @state) (saved-doc-zoom))})
  (fetch-doc-state! path true)
  (reset! doc-state-poll
          (js/setInterval #(when (and (not (.-hidden js/document)) (= [:doc path] (:view @state)))
                             (fetch-doc-state! path false))
                          3000)))

(defn- safe-filename [s]
  (let [clean (-> (str (or s "export.txt"))
                  (str/replace #"[/\\:\x00-\x1f]" "_")
                  str/trim)]
    (if (str/blank? clean) "export.txt" (subs clean 0 (min 120 (count clean))))))

(defn- confirm-doc-gate! []
  (when-let [{:keys [kind id path text action data filename content mime]} (:doc-gate @state)]
    (case kind
      :send
      (do
        (swap! state assoc-in [:doc-gate :busy] true)
        (-> (request "/api/docs/send"
                     {:method "POST" :headers {"Content-Type" "application/json"}
                      :body (js/JSON.stringify (clj->js {:path path :text text :action action :data data
                                                         :target "super" :id (str "doc-" (random-uuid))}))})
            (.then (fn [r]
                     (swap! state assoc :doc-gate nil)
                     (post-doc! {:type "varv-doc-reply" :id id :ok true :result r})))
            (.catch (fn [e]
                      (swap! state assoc :doc-gate nil)
                      (post-doc! {:type "varv-doc-reply" :id id :ok false :error (.-message e)})))))
      :download
      (do
        (try
          (let [blob (js/Blob. #js [content] #js {:type (or mime "text/plain;charset=utf-8")})
                url (.createObjectURL js/URL blob)
                a (.createElement js/document "a")]
            (set! (.-href a) url)
            (set! (.-download a) (safe-filename filename))
            (.appendChild (.-body js/document) a)
            (.click a)
            (.remove a)
            (js/setTimeout #(.revokeObjectURL js/URL url) 1000)
            (swap! state assoc :doc-gate nil)
            (post-doc! {:type "varv-doc-reply" :id id :ok true :result {:ok true :filename (safe-filename filename)}}))
          (catch :default e
            (swap! state assoc :doc-gate nil)
            (post-doc! {:type "varv-doc-reply" :id id :ok false :error (.-message e)}))))
      nil)))

(defn- dismiss-doc-gate! []
  (when-let [{:keys [id]} (:doc-gate @state)]
    (swap! state assoc :doc-gate nil)
    (post-doc! {:type "varv-doc-reply" :id id :ok false :error "Cancelled by owner"})))

(defn- handle-doc-message! [d]
  (let [t (.-type d)
        [v path] (:view @state)]
    (cond
      (= "varv-doc-headings" t)
      (let [hs (js->clj (.-headings d) :keywordize-keys true)]
        (swap! state assoc :doc-headings (vec hs)))

      (and (= :doc v) (= "varv-doc-state-refresh" t))
      (let [id (.-id d)]
        (-> (request (str "/api/docs/state?path=" (js/encodeURIComponent path)) {})
            (.then (fn [{:keys [version] doc-state :state}]
                     (swap! state assoc :doc-state-ver version)
                     (post-doc! {:type "varv-doc-reply" :id id :ok true :version version :state doc-state})))
            (.catch (fn [e]
                      (post-doc! {:type "varv-doc-reply" :id id :ok false :error (.-message e)})))))

      (and (= :doc v) (= "varv-doc-state-set" t))
      (let [id (.-id d)
            body (cond-> {:state (js->clj (.-state d))}
                   (some? (.-expectedVersion d)) (assoc :expected-version (.-expectedVersion d)))]
        (-> (request (str "/api/docs/state?path=" (js/encodeURIComponent path))
                     {:method "PUT" :headers {"Content-Type" "application/json"}
                      :body (js/JSON.stringify (clj->js body))})
            (.then (fn [{:keys [version] doc-state :state}]
                     (swap! state assoc :doc-state-ver version)
                     (post-doc! {:type "varv-doc-reply" :id id :ok true :version version :state doc-state})))
            (.catch (fn [e]
                      (post-doc! {:type "varv-doc-reply" :id id :ok false :error (.-message e)})))))

      (and (= :doc v) (= "varv-doc-send" t))
      (swap! state assoc :doc-gate {:kind :send :id (.-id d) :path path
                                    :text (str (or (.-text d) ""))
                                    :action (.-action d)
                                    :data (when (some? (.-data d)) (js->clj (.-data d)))})

      (and (= :doc v) (= "varv-doc-download" t))
      (let [content (str (or (.-content d) ""))]
        (if (> (count content) doc-download-max)
          (post-doc! {:type "varv-doc-reply" :id (.-id d) :ok false :error "Download exceeds 5 MiB limit"})
          (swap! state assoc :doc-gate {:kind :download :id (.-id d) :path path
                                        :filename (safe-filename (.-filename d))
                                        :content content
                                        :mime (str (or (.-mime d) "text/plain;charset=utf-8"))}))))))

(defn- cycle-doc-zoom! []
  (let [cur (or (:doc-zoom @state) (saved-doc-zoom))
        idx (.indexOf doc-zooms cur)
        nxt (nth doc-zooms (mod (inc (if (neg? idx) 0 idx)) (count doc-zooms)))]
    (try (.setItem js/localStorage doc-zoom-key (str nxt)) (catch :default _ nil))
    (swap! state assoc :doc-zoom nxt)
    (post-doc! {:type "varv-doc-zoom" :scale nxt})))

(defn- jump-doc-heading! [idx]
  (swap! state assoc :doc-toc-open false)
  (post-doc! {:type "varv-doc-jump" :idx idx}))

(defn- doc-gate-view [{:keys [kind text action filename content busy]}]
  (let [summary (case kind
                  :send (str "Send to agent: " (if (seq text) text action))
                  :download (str "Download " filename " (" (js/Math.max 1 (js/Math.round (/ (count content) 1024))) " KB)"))
        ok-label (case kind :send (if busy "Sending…" "Send") :download "Download")]
    [:div.doc-gate {:role "alert"}
     [:span.doc-gate-text summary]
     [:div.doc-gate-acts
      [:button.doc-ctl.on {:type "button" :disabled busy :on {:click confirm-doc-gate!}} ok-label]
      [:button.doc-ctl {:type "button" :disabled busy :on {:click dismiss-doc-gate!}} "Cancel"]]]))

(defn- doc-view [{:keys [docs doc-zoom doc-headings doc-toc-open doc-gate]} path]
  (let [{:keys [title temporary]} (some #(when (= path (:path %)) %) docs)
        scale (or doc-zoom (saved-doc-zoom))]
    [:div.reader
     [:header.masthead
      [:button.back {:type "button" :on {:click #(back! "#docs")}} "‹ Docs"]
      [:h1 (or title (home-path path))]
      (when temporary [:b.tmp "temporary"])
      (when (seq doc-headings)
        [:button.doc-ctl {:type "button"
                          :class (when doc-toc-open "on")
                          :aria-expanded (str (boolean doc-toc-open))
                          :on {:click #(swap! state update :doc-toc-open not)}}
         "Contents"])
      [:button.doc-ctl {:type "button"
                        :title (str "Text zoom " (js/Math.round (* 100 scale)) "%")
                        :on {:click cycle-doc-zoom!}}
       (if (= 1.0 scale) "Aa" (str (js/Math.round (* 100 scale)) "%"))]]
     (when doc-gate (doc-gate-view doc-gate))
     (when (and doc-toc-open (seq doc-headings))
       [:nav.doc-toc {:aria-label "Document contents"}
        (for [{:keys [idx text]} doc-headings]
          [:button.doc-toc-item {:replicant/key idx :type "button"
                                 :on {:click #(jump-doc-heading! idx)}}
           text])])
     [:iframe.page {:replicant/key path
                    :src (str "/docs/view?path=" (js/encodeURIComponent path))
                    :title (or title "Doc")
                    :replicant/on-mount (fn [{:replicant/keys [node]}] (reset! doc-frame-ref node))
                    :replicant/on-unmount (fn [_] (stop-doc-poll!) (reset! doc-frame-ref nil))
                    :on {:load (fn [_] (start-doc-session! path))}}]]))

(defonce lazy
  (atom {}))

(defn- lazy-srcs
  [name]
  (let [links (.querySelectorAll js/document (str "link[rel=x-varv-lazy][data-name=" name "]"))]
    (or (seq (map #(.getAttribute % "href") (js/Array.from links))) [(str "/" name ".cljs")])))

(defonce loading (atom #{}))

(defn- load-lazy!
  [name]
  (when-not (or (get @lazy name) (@loading name))
    (swap! loading conj name)
    (-> (js/Promise.all
         (clj->js (for [src (lazy-srcs (clojure.core/name name))]
                    (-> (js/fetch src)
                        (.then (fn [r] (if (.-ok r) (.text r) (throw (js/Error. (str "Could not load the " (clojure.core/name name) " tab: " (.-status r)))))))))))
        (.then (fn [codes] (doseq [code codes] (js/scittle.core.eval_string code))))
        (.catch (fn [e] (swap! state assoc :lazy-error (.-message e))))
        (.finally (fn [] (swap! loading disj name))))))

(defn- lazy-view [s name title]
  (if-let [view (get-in @lazy [name :view])]
    (view s)
    [:div.shell
     [:header.masthead [:button.back {:type "button" :on {:click #(back!)}} "‹ Inbox"] [:h1 title]]
     [:p.empty (or (:lazy-error s) "Loading")]]))

(def reboot-key "varv-reboot")
(def reboot-stuck-ms
  "How long the old boot may keep answering before the page says the reboot
  did not happen (the root helper looks every 2 s; shutting down takes some)."
  90000)

(defn- held-reboot []
  (some-> (.getItem js/localStorage reboot-key) parse-json (js->clj :keywordize-keys true)))

(defn- hold-reboot! [r]
  (if r
    (.setItem js/localStorage reboot-key (js/JSON.stringify (clj->js r)))
    (.removeItem js/localStorage reboot-key))
  (swap! state assoc :reboot r))

(def login-stuck-ms
  "How long after asking a login may take: a minute to approve, then the
  desktop starting."
  120000)

(defn- awaiting? [machine]
  (= "awaiting-approval" (get-in machine [:pending-op :status])))

(defn- logging-in? [{:keys [pending-op session-state]}]
  (and (= ["login" "ok"] [(:kind pending-op) (:status pending-op)])
       (not= "logged-in" session-state)
       (< (- (js/Date.now) (:at pending-op)) login-stuck-ms)))

(defn- follow-reboot
  "The reboot R this page asked for, after hearing the machine say M; nil once
  biogate or the root helper refused it."
  [{:keys [from phase at op-at approved-at] :as r} {:keys [boot-id pending-op]}]
  (let [now (js/Date.now)
        status (when (and op-at (= op-at (:at pending-op))) (:status pending-op))]
    (cond (= phase "back") r
          (not= from boot-id) (assoc r :phase "back" :back-at now)
          (= "failed" status) nil
          (= "awaiting-approval" status) (assoc r :phase "asked")
          (and (= "ok" status) (not approved-at)) (assoc r :approved-at now)
          (> (- now (or approved-at at)) reboot-stuck-ms) (assoc r :phase "stuck")
          :else r)))

(defn- sync-machine! []
  (swap! state assoc :machine-at (js/Date.now))
  (-> (request "/api/machine" {})
      (.then (fn [m]
               (swap! state assoc :machine m :machine-error nil)
               (when-let [r (:reboot @state)]
                 (let [followed (follow-reboot r m)]
                   (when (not= r followed) (hold-reboot! followed))))))
      (.catch (fn [e]
                (if (unreachable? e)
                  (when (#{"asked" "down"} (:phase (:reboot @state)))
                    (hold-reboot! (assoc (:reboot @state) :phase "down")))
                  (swap! state assoc :machine-error (.-message e)))))))

(declare sync-biogate!)

(defn- ask-machine!
  "POST the op KIND; THEN gets the machine unless it was refused at once."
  [kind then]
  (swap! state assoc :confirm-reboot false :op-error nil :op-busy true)
  (-> (request (str "/api/machine/" kind) {:method "POST" :headers {"Content-Type" "application/json"} :body "{}"})
      (.then (fn [m]
               (swap! state assoc :machine m)
               (when-not (= "failed" (get-in m [:pending-op :status])) (then m))
               (sync-biogate!)))
      (.catch (fn [e] (swap! state assoc :op-error (.-message e))))
      (.finally #(swap! state assoc :op-busy false))))

(defn- reboot! []
  (ask-machine! "reboot"
                (fn [m] (hold-reboot! {:from (:boot-id m) :at (js/Date.now) :phase "asked"
                                       :op-at (get-in m [:pending-op :at])}))))

(defn- login! []
  (ask-machine! "login" (fn [_] (hold-reboot! nil))))

(defn- since [ms]
  (let [s (js/Math.round (/ (- (js/Date.now) ms) 1000))]
    (if (< s 120) (str s "\u00a0s") (str (js/Math.round (/ s 60)) "\u00a0min"))))

(defonce biogate-asking (atom false))
(def biogate-ms 3000)

(def machine-ms
  "How old the login-screen notice may grow outside the Laptop view."
  15000)

(defn- sync-biogate! []
  (when-not @biogate-asking
    (reset! biogate-asking true)
    (-> (request "/api/biogate/pending" {})
        (.then #(swap! state assoc :biogate % :biogate-at (js/Date.now) :biogate-error nil))
        (.catch (fn [e] (swap! state assoc :biogate-at (js/Date.now) :biogate-error (.-message e))))
        (.finally #(reset! biogate-asking false)))))

(defn- deny-biogate! [id]
  (swap! state assoc :biogate-busy true :biogate-error nil)
  (-> (request (str "/api/biogate/deny/" id)
               {:method "POST" :headers {"Content-Type" "application/json"} :body "{}"})
      (.then (fn [_]
               (swap! state assoc-in [:biogate :pending] nil)
               (sync-biogate!)))
      (.catch (fn [e] (swap! state assoc :biogate-error (.-message e))))
      (.finally #(swap! state assoc :biogate-busy false))))

(defn- biogate-card [{:keys [id action risk summary trust_phrase approve-url]} busy?]
  [:div.bio-card {:replicant/key (str "bio-" id)}
   [:div.bio-head
    [:b (or action "Approval")]
    (when risk [:span.bio-risk risk])
    [:span.bio-id (str "#" id)]]
   (when (seq summary) [:pre.bio-cmd summary])
   (when (seq trust_phrase) [:p.bio-phrase "Phrase: " [:b trust_phrase]])
   [:div.bio-acts
    (when approve-url
      [:a.bio-approve {:href approve-url :target "_blank" :rel "noopener noreferrer"} "Approve (Face ID)"])
    [:button.bio-deny {:type "button" :disabled busy? :on {:click #(deny-biogate! id)}} "Deny"]]])

(defn- biogate-banner [{:keys [biogate biogate-busy biogate-error]}]
  (when-let [p (:pending biogate)]
    [:aside.bio-banner {:role "alert"}
     (biogate-card p (boolean biogate-busy))
     (when biogate-error [:p.conflict biogate-error])]))

(defn- op-view
  "What became of the last reboot or login asked for."
  [{:keys [pending-op session-state login-log] :as machine}]
  (let [{:keys [kind status error at]} pending-op
        login? (= "login" kind)]
    (cond (= "awaiting-approval" status)
          [:p.reboot-phase.op {:role "status"} "Waiting for Face ID / Touch ID approval to " (if login? "log in" "reboot") "…"]
          (= "failed" status)
          [:p.reboot-phase.error.op {:role "alert"} (if login? "Login failed: " "Reboot failed: ") error " (asked " (since at) " ago)"]
          (not (and login? (= "ok" status))) nil
          (= "logged-in" session-state)
          (when (< (- (js/Date.now) at) 600000)
            [:p.reboot-phase.good.op {:role "status"} "Logged in: desktop session started (screen locked)."])
          (logging-in? machine) [:p.reboot-phase.op {:role "status"} "Approved: starting the desktop session…"]
          :else [:p.reboot-phase.error.op {:role "alert"} "Login was approved, but no desktop session started. " (or login-log "")])))

(defn- laptop-session-view [{:keys [session-state can-login biogate-active passkey-enrolled] :as machine} busy?]
  [:section.bio-section.session
   [:h2 "Session"]
   (case session-state
     "login-screen" [:p "At login screen — desktop session is not started."]
     "logged-in" [:p "Logged in (desktop session active)."]
     [:p.muted "varv cannot tell whether anyone is logged in."])
   (op-view machine)
   (when (= "login-screen" session-state)
     [:div.confirm
      [:button.login {:type "button" :disabled (or busy? (not can-login) (logging-in? machine)) :on {:click login!}}
       "Log in to laptop"]
      (when-not can-login [:p.muted "No root helper or biogate on this machine."])])
   (when (and biogate-active (false? passkey-enrolled))
     [:p.muted.enroll "The iPhone's Face ID passkey is not enrolled yet, so the phone cannot approve. Run once on the laptop: "
      [:code.path "sudo biogate enroll-passkey"]])])

(defn- laptop-view [{:keys [machine machine-error op-error op-busy reboot confirm-reboot biogate biogate-busy biogate-error live]}]
  (let [{:keys [booted-at can-reboot reboot-log session-state biogate-active]} machine
        {:keys [phase at back-at]} reboot
        pending (:pending biogate)
        busy? (or op-busy (awaiting? machine))
        bio-origin (str "https://" (.-hostname js/location) ":8446/")]
    [:div.shell.laptop
     [:header.masthead [:button.back {:type "button" :on {:click #(back!)}} "‹ Inbox"] [:h1 "Laptop"]
      (live-view live)]
     [:main.thread
      [:section.bio-section
       [:h2 "Biogate approvals"]
       (if pending
         (biogate-card pending (boolean biogate-busy))
         [:p.muted (if (:offline biogate) "Biogate daemon is offline." "No pending approvals.")])
       (when biogate-error [:p.reboot-phase.error biogate-error])
       [:p.muted [:a.link {:href bio-origin :target "_blank" :rel "noopener noreferrer"} "Open WebAuthn approver (:8446)"]]]
      (when machine (laptop-session-view machine busy?))
      (case phase
        "asked" (when-not (awaiting? machine)
                  [:p.reboot-phase "Reboot asked for " (since at) " ago; waiting for the laptop to go down."])
        "down" [:p.reboot-phase "Rebooting: asked " (since at) " ago. The page says when varv answers again."]
        "back" [:p.reboot-phase.back "Back: varv answers from a new boot"
                (case session-state
                  "logged-in" ", and you are logged in (the screen locked). "
                  "login-screen" ", at the login screen. "
                  ". ")
                (since back-at) " ago, " (since at) " after asking."]
        "stuck" [:p.reboot-phase.error "The laptop did not reboot. " (or reboot-log "")]
        nil)
      (when booted-at
        [:p "Up since " (.toLocaleString (js/Date. (* 1000 booted-at))) "."])
      (when (and reboot-log (not= phase "stuck")) [:p.muted reboot-log])
      (when machine-error [:p.reboot-phase.error machine-error])
      (when op-error [:p.reboot-phase.error {:role "alert"} op-error])
      (cond (#{"asked" "down"} phase) nil
            confirm-reboot
            [:div.confirm
             [:p "Reboot the laptop? Running agents stop. It comes back logged in with the screen locked, in about a minute."
              (when biogate-active " Face ID or Touch ID approves it first.")]
             [:button.danger {:type "button" :disabled busy? :on {:click reboot!}} "Reboot now"]
             [:button.plain {:type "button" :on {:click #(swap! state assoc :confirm-reboot false)}} "Cancel"]]
            :else
            [:div.confirm
             [:button.danger {:type "button" :disabled (or busy? (not can-reboot))
                              :on {:click #(swap! state assoc :confirm-reboot true)}}
              "Reboot laptop…"]
             (when phase [:button.plain {:type "button" :on {:click #(hold-reboot! nil)}} "Clear"])
             (when (and machine (not can-reboot)) [:p.muted "No root helper on this machine."])])
      [:p.muted "Without the page: "
       [:code.path "ssh asahi-guix biogate exec --action root_reboot --target /run/root-helper/socket --args reboot"]]]]))

(defonce heavy-asking (atom false))

(def heavy-ms
  "How old the shown queues may grow. Reading them walks /proc, so not every tick."
  3500)

(defn- sync-heavy! []
  (when-not @heavy-asking
    (reset! heavy-asking true)
    (-> (request "/api/heavy" {})
        (.then #(swap! state assoc :heavy % :heavy-at (js/Date.now) :heavy-error nil))
        (.catch (fn [e] (swap! state assoc :heavy-error (.-message e))))
        (.finally #(reset! heavy-asking false)))))

(defn- change-heavy! [verb body]
  (swap! state assoc :heavy-busy true :heavy-open nil :heavy-refused nil)
  (-> (request (str "/api/heavy/" verb) {:method "POST" :headers {"Content-Type" "application/json"}
                                         :body (js/JSON.stringify (clj->js body))})
      (.catch (fn [e] (swap! state assoc :heavy-refused (.-message e))))
      (.then #(request "/api/heavy" {}))
      (.then #(swap! state assoc :heavy %))
      (.catch (fn [e] (swap! state assoc :heavy-error (.-message e))))
      (.finally #(swap! state assoc :heavy-busy false))))

(defn- span-text [ms]
  (let [s (js/Math.floor (/ (max 0 ms) 1000)) m (quot s 60)]
    (cond (< s 60) (str s "\u00a0s")
          (< m 60) (str m "\u00a0min")
          :else (str (quot m 60) "\u00a0h " (rem m 60) "\u00a0min"))))

(defn- gb [mb] (str (.toFixed (/ mb 1024) 1) "\u00a0GB"))

(defn- heavy-item
  [{:keys [heavy-open]} now place number {:keys [id thread title who cmd since-ms rss-kb] :as it} actions]
  (let [k (str place "/" (or id who))
        open? (and (seq actions) (= k heavy-open))]
    [:li.heavy-item {:replicant/key k :class (when open? "open")}
     [:button.heavy-row {:type "button" :aria-expanded (str open?) :disabled (empty? actions)
                         :on {:click #(swap! state assoc :heavy-open (when-not open? k))}}
      [:span.heavy-n (or number "▶")]
      [:span.heavy-what
       [:b (or title who)]
       [:code (or cmd "?")]
       [:small (str/join " · " (remove nil? [thread who (when since-ms (str (if number "waited " "running ") (span-text (- now since-ms))))
                                              (when (and rss-kb (pos? rss-kb)) (gb (/ rss-kb 1024)))
                                              (when-not (or id (nil? number)) "cannot be changed")]))]]]
     (when open?
       [:div.heavy-actions actions
        (when thread [:a.heavy-act (place-link (keyword thread)) thread])])]))

(defn- heavy-act [{:keys [heavy-busy]} label verb body & [class]]
  [:button.heavy-act {:type "button" :class class :disabled heavy-busy :replicant/key label
                      :on {:click #(change-heavy! verb body)}}
   label])

(defn- heavy-place [s now {:keys [place label running waiting]}]
  (let [ids (vec (keep :id waiting))
        move (fn [text id before] (heavy-act s text "move" {:place place :id id :before before}))]
    [:section.heavy-place {:replicant/key place}
     [:h2 label [:small (str (count running) " running, " (count waiting) " waiting")]]
     (if (or (seq running) (seq waiting))
       [:ol
        (for [{:keys [id] :as it} running]
          (heavy-item s now place nil it
                      (when id (list (heavy-act s "Stop this job" "stop" {:place place :id id} "danger")))))
        (map-indexed
         (fn [n {:keys [id] :as it}]
           (let [i (.indexOf ids id)]
             (heavy-item s now place (inc n) it
                         (when id
                           (remove nil? [(when (pos? i) (move "First" id (first ids)))
                                         (when (pos? i) (move "Up" id (get ids (dec i))))
                                         (when (< i (dec (count ids))) (move "Down" id (get ids (+ i 2))))
                                         (heavy-act s "Cancel" "cancel" {:place place :id id} "danger")])))))
         waiting)]
       [:p.muted "Nothing runs or waits."])]))

(defn- heavy-view [{:keys [heavy heavy-error heavy-refused live] :as s}]
  (let [{:keys [now places builds builder expected-ms mem-available-mb second-min-mb screenshots controller-error]} heavy
        laptop (first places)]
    [:div.shell.heavy
     [:header.masthead [:button.back {:type "button" :on {:click #(back!)}} "‹ Inbox"] [:h1 "Heavy"]
      (live-view live)]
     [:main.thread
      (when heavy-refused [:p.reboot-phase.error {:role "alert"} heavy-refused])
      (when heavy-error [:p.reboot-phase.error heavy-error])
      (when controller-error [:p.muted "Threads are unknown: " controller-error])
      (if-not heavy
        (when-not heavy-error [:p.empty "Loading"])
        (list
         (for [p places] (heavy-place s now p))
         (when (seq builds)
           [:section.heavy-place {:replicant/key "builds"}
            [:h2 "Guix builds using the builder"]
            [:ol (for [b builds] (heavy-item s now "builds" nil b nil))]])
         [:p.muted {:replicant/key "laptop-note"}
          (when (and expected-ms (seq (:running laptop))) (str "A new laptop job waits about " (span-text expected-ms) ". "))
          (when mem-available-mb (str (gb mem-available-mb) " of memory is free; a second job starts beside the first from " (gb second-min-mb) ". "))
          (when (:holder screenshots) (str "A screenshot is being taken, " (:waiting screenshots) " waiting."))]
         [:p.muted {:replicant/key "builder-note"}
          "guix-builder: " (if (:error builder) (:error builder) (str "load " (or (:load builder) "?") ", " (or (:disk builder) "?") " free"))
          (when (:age-s builder) (str ", " (span-text (* 1000 (:age-s builder))) " ago")) "."]))]]))

(defn- place-view [{:keys [view] :as s}]
  (case (first view)
    :session (session-view s)
    :router (router-view s)
    :jj (lazy-view s :jj "jj")
    :term (lazy-view s :term "Term")
    :docs (docs-view s)
    :doc (doc-view s (second view))
    :heavy (heavy-view s)
    :laptop (laptop-view s)
    (let [id (open-thread s)]
      [:div.app {:class (when id "show-detail")}
       (list-view s)
       (if id (detail-view s id) (empty-detail s))
       (toast-view s)])))

(def ^:private tell-pos-key "varv-tell-pos")
(def ^:private tell-size 52)
(def ^:private tell-margin 8)
(def ^:private tell-drag-px 8)
(defonce ^:private tell-drag (atom {:suppressed-until 0}))

(defn- clamp-tell-pos [x y]
  (let [max-x (max tell-margin (- js/innerWidth tell-size tell-margin))
        max-y (max tell-margin (- js/innerHeight tell-size tell-margin))]
    {:x (js/Math.round (max tell-margin (min max-x x)))
     :y (js/Math.round (max tell-margin (min max-y y)))}))

(defn- saved-tell-pos []
  (try (when-let [{:keys [x y]} (some-> (.getItem js/localStorage tell-pos-key) js/JSON.parse (js->clj :keywordize-keys true))]
         (when (and (number? x) (number? y) (js/isFinite x) (js/isFinite y))
           (clamp-tell-pos x y)))
       (catch :default _ nil)))

(defn- save-tell-pos! [pos]
  (try (.setItem js/localStorage tell-pos-key (js/JSON.stringify (clj->js pos)))
       (catch :default _ nil))
  (swap! state assoc :tell-pos pos))

(defn- tell-pointer-down [e]
  (when (= 0 (.-button e))
    (let [el (.-currentTarget e)
          rect (.getBoundingClientRect el)]
      (try (.setPointerCapture el (.-pointerId e)) (catch :default _ nil))
      (swap! tell-drag assoc
             :pid (.-pointerId e)
             :sx (.-clientX e) :sy (.-clientY e)
             :ox (.-left rect) :oy (.-top rect)
             :x (.-left rect) :y (.-top rect)
             :moved false))))

(defn- tell-pointer-move [e]
  (let [{:keys [pid sx sy ox oy moved]} @tell-drag]
    (when (and (some? pid) (= pid (.-pointerId e)))
      (let [dx (- (.-clientX e) sx)
            dy (- (.-clientY e) sy)
            moved? (or moved (> (max (js/Math.abs dx) (js/Math.abs dy)) tell-drag-px))]
        (when moved?
          (let [{:keys [x y]} (clamp-tell-pos (+ ox dx) (+ oy dy))
                el (.-currentTarget e)]
            (.add (.-classList el) "dragging")
            (set! (.. el -style -left) (str x "px"))
            (set! (.. el -style -top) (str y "px"))
            (set! (.. el -style -right) "auto")
            (set! (.. el -style -bottom) "auto")
            (swap! tell-drag assoc :moved true :x x :y y)))))))

(defn- tell-pointer-end [e]
  (let [{:keys [pid moved x y]} @tell-drag]
    (when (and (some? pid) (= pid (.-pointerId e)))
      (let [el (.-currentTarget e)]
        (.remove (.-classList el) "dragging")
        (try (.releasePointerCapture el pid) (catch :default _ nil)))
      (swap! tell-drag dissoc :pid :sx :sy :ox :oy :moved :x :y)
      (when moved
        (swap! tell-drag assoc :suppressed-until (+ (js/Date.now) 350))
        (save-tell-pos! (clamp-tell-pos x y))))))

(defonce ^:private say-close-timer (atom nil))
(defonce ^:private say-area-ref (atom nil))

(defn- close-say! []
  (when (= :say (:sheet @state))
    (when-let [t @say-close-timer] (js/clearTimeout t))
    (swap! state assoc :say-closing true)
    (reset! say-close-timer
            (js/setTimeout
             (fn []
               (reset! say-close-timer nil)
               (swap! state (fn [s] (if (:say-closing s) (assoc s :sheet nil :say-closing false) s))))
             190))))

(defn- open-say! [el]
  (when-let [t @say-close-timer] (js/clearTimeout t) (reset! say-close-timer nil))
  (let [origin (when el
                 (let [r (.getBoundingClientRect el)]
                   {:x (+ (.-left r) (/ (.-width r) 2.0))
                    :y (+ (.-top r) (/ (.-height r) 2.0))}))]
    (swap! state assoc :sheet :say :say-closing false :say-error nil :say-origin origin)))

(defn- say-glass-style [origin]
  (let [vv (.-visualViewport js/window)
        vw (or (when vv (.-width vv)) js/innerWidth 390)
        vh (or (when vv (.-height vv)) js/innerHeight 844)
        vtop (or (when vv (.-offsetTop vv)) 0)
        bx (or (:x origin) (- vw 40))
        by (or (:y origin) (- (+ vtop vh) 90))
        pw (js/Math.round (min 520 (max 260 (- vw 24))))
        ph (js/Math.round (max 210 (min 320 (* vh 0.35))))
        left (js/Math.round (/ (- vw pw) 2.0))
        min-top (+ vtop 12)
        max-top (max min-top (- (+ vtop vh) ph 12))
        raw-top (if (> by (+ vtop (* vh 0.5)))
                  (- (+ by 26) ph)
                  (- by 26))
        top (js/Math.round (max min-top (min max-top raw-top)))
        ox (js/Math.round (max 18 (min (- pw 18) (- bx left))))
        oy (js/Math.round (max 18 (min (- ph 18) (- by top))))]
    {:left (str left "px")
     :top (str top "px")
     :width (str pw "px")
     :height (str ph "px")
     :transform-origin (str ox "px " oy "px")}))

(defn- say-glass-sheet [{:keys [sheet say-closing say-origin say-error saying inbox]}]
  (when (= :say sheet)
    (let [off? (router-off? inbox)]
      [:div.sheet-scrim.say-scrim
       {:replicant/key :say
        :class (when say-closing "closing")
        :on {:click (fn [e] (when (= (.-target e) (.-currentTarget e)) (close-say!)))}}
       [:form.say.say-glass
        {:role "dialog"
         :aria-label "Message to the Desk"
         :class (when say-closing "closing")
         :style (say-glass-style say-origin)
         :on {:submit (fn [e] (.preventDefault e) (say!))
              :keydown (fn [e]
                         (cond
                           (= "Escape" (.-key e)) (do (.preventDefault e) (close-say!))
                           (and (= "Enter" (.-key e)) (or (.-metaKey e) (.-ctrlKey e)))
                           (do (.preventDefault e) (say!))))}}
        [:div.say-glass-head
         [:span.say-title (if off? "Capture note" "Tell the Desk")]
         [:button.say-close {:type "button" :aria-label "Close" :on {:click close-say!}} "✕"]]
        (when say-error [:p.conflict say-error])
        [:textarea.say-area
         {:placeholder (if off? "Capture a note or ask…" "Tell the Desk…")
          :aria-label "Message to the Desk"
          :enterkeyhint "enter"
          :replicant/on-mount (fn [{:replicant/keys [node]}]
                                (reset! say-area-ref node)
                                (set! (.-value node) (get @drafts :say ""))
                                (js/setTimeout #(try (.focus node #js {:preventScroll true}) (catch :default _ (.focus node))) 60))
          :replicant/on-unmount (fn [_] (reset! say-area-ref nil))
          :on {:input (fn [e] (swap! drafts assoc :say (.. e -target -value)))}}]
        [:div.say-glass-foot
         [:span.say-hint (if off? "Files in Loose" "Routes via Desk")]
         [:button.say-send {:type "submit" :disabled saying} (if saying "Sending…" "Send")]]]])))

(defn- tell-bubble [{:keys [sheet tell-pos]}]
  (when-not (= :say sheet)
    (let [pos (when tell-pos (clamp-tell-pos (:x tell-pos) (:y tell-pos)))]
      [:button.tell
       (cond-> {:type "button"
                :replicant/key "tell"
                :aria-label "Tell the Router"
                :title "Tell the Router (drag to move)"
                :on {:touchstart (fn [e] (.stopPropagation e))
                     :pointerdown tell-pointer-down
                     :pointermove tell-pointer-move
                     :pointerup tell-pointer-end
                     :pointercancel tell-pointer-end
                     :click (fn [e]
                              (when (> (js/Date.now) (:suppressed-until @tell-drag 0))
                                (open-say! (.-currentTarget e))))}}
         pos (assoc :style {:left (str (:x pos) "px")
                            :top (str (:y pos) "px")
                            :right "auto"
                            :bottom "auto"}))
       (icon [[:path {:d "M12 20h9"}] [:path {:d "M16.5 3.5a2.1 2.1 0 0 1 3 3L7 19l-4 1 1-4z"}]])])))

(def ^:private help-shortcuts
  [["j / k" "Next / previous thread"]
   ["1 / 2" "All / Needs you filter"]
   ["g" "Goals view"]
   ["b" "Backlog view"]
   ["c" "Write to the Desk"]
   ["r" "Refresh inbox"]
   ["?" "Toggle this guide"]
   ["Esc" "Close popup or composer"]])

(defn- close-help! []
  (swap! state assoc :help-open false))

(defn- help-modal-view [{:keys [help-open]}]
  (when help-open
    [:div.help-scrim
     {:replicant/key :help
      :on {:click (fn [e] (when (= (.-target e) (.-currentTarget e)) (close-help!)))}}
     [:div.help-modal {:role "dialog" :aria-modal "true" :aria-label "Keyboard shortcuts"}
      [:div.help-head
       [:span.help-title "Keyboard shortcuts"]
       [:button.say-close {:type "button" :aria-label "Close" :on {:click close-help!}} "✕"]]
      [:dl.help-list
       (for [[k desc] help-shortcuts]
         [:div.help-row {:replicant/key k}
          [:dt [:kbd k]]
          [:dd desc]])]
      [:div.help-foot "Press Esc, q, ? or click outside to close"]]]))

(defn- app-view
  [s]
  [:div.frame.docked
   (when-not (= :laptop (first (:view s))) (biogate-banner s))
   (place-view s)
   (when (and (:toast s) (not (#{:inbox :thread} (first (:view s)))))
     [:div.toast {:role "status"} [:span (:text (:toast s))]])
   (tell-bubble s)
   (say-glass-sheet s)
   (help-modal-view s)
   (dock-view s)])

(defonce touch (atom nil))

(def edge-px 24)
(def lock-px 10)
(def swipe-px 70)

(defn- scrolls-sideways? [node]
  (when-let [el (.closest node "pre, .table")]
    (> (.-scrollWidth el) (.-clientWidth el))))

(defn- swipeable? [event x]
  (let [node (.-target event)]
    (and (= :session (first (:view @state)))
         (= 1 (.. event -touches -length))
         (.closest node "#thread")
         (< edge-px x (- js/innerWidth edge-px))
         (not (scrolls-sideways? node)))))

(defn- neighbour
  [{:keys [agents current view]} step]
  (when-let [i (when (= :session (first view)) (first (keep-indexed (fn [i a] (when (= current (:id a)) i)) agents)))]
    (:id (get (vec agents) (+ i step)))))

(defn- drag! [dx]
  (let [end? (nil? (neighbour @state (if (neg? dx) 1 -1)))]
    (set! (.. (thread) -style -transform)
          (str "translateX(" (if end? (* 0.25 dx) dx) "px)"))))

(defn- touch-start [event]
  (let [finger (aget (.-touches event) 0)
        x (.-clientX finger)]
    (reset! touch (when (swipeable? event x)
                    {:x x :y (.-clientY finger) :dx 0 :axis nil}))))

(defn- touch-move [event]
  (when-let [{:keys [x y axis]} @touch]
    (let [finger (aget (.-touches event) 0)
          dx (- (.-clientX finger) x)
          dy (- (.-clientY finger) y)
          axis (or axis
                   (when (< lock-px (max (js/Math.abs dx) (js/Math.abs dy)))
                     (if (> (js/Math.abs dx) (js/Math.abs dy)) :x :y)))]
      (swap! touch assoc :dx dx :axis axis)
      (when (= :x axis) (drag! dx)))))

(defn- touch-cancel [_]
  (reset! touch nil)
  (when-let [el (thread)]
    (set! (.. el -style -transform) "")))

(defn- touch-end [event]
  (let [{:keys [dx axis]} @touch]
    (touch-cancel event)
    (when (and (= :x axis) (< swipe-px (js/Math.abs dx)))
      (when-let [id (neighbour @state (if (neg? dx) 1 -1))]
        (select! id)))))

(defn- sync-agents! []
  (-> (request "/api/agents" {})
      (.then (fn [agents]
               (swap! state (fn [s] (let [s (assoc s :agents agents :error nil)]
                                      (cond-> s (= :session (first (:view s))) (assoc :current (pick-current s))))))
               (let [{:keys [current view] :as s} @state]
                 (when (and (= :session (first view)) (live? s current))
                   (sync-conversation! current)))))
      (.catch #(failed! :error %))))

(defonce syncing (atom false))

(defn- tick!
  []
  (when-not (.-hidden js/document) (watch-link!))
  (when-not (or @syncing (.-hidden js/document))
    (let [{:keys [view live inbox-at reboot machine]} @state
          v (first view)
          under-way? (or (awaiting? machine) (logging-in? machine))]
      (when (or under-way? (> (- (js/Date.now) (:biogate-at @state 0)) biogate-ms))
        (sync-biogate!))
      (when (or (= :laptop v) under-way? (#{"asked" "down"} (:phase reboot))
                (> (- (js/Date.now) (:machine-at @state 0)) machine-ms))
        (sync-machine!))
      (when (and (= :heavy v) (not (:heavy-busy @state))
                 (> (- (js/Date.now) (:heavy-at @state 0)) heavy-ms))
        (sync-heavy!))
      (when (or (= :session v) (not live))
        (when (or (#{:session :router} v) (> (- (js/Date.now) (or inbox-at 0)) fallback-ms))
          (reset! syncing true)
          (-> (js/Promise.all
               #js [(when-not live (sync-super! {:fresh? true}))
                    (when (= :session v) (sync-agents!))
                    (when (= :router v) (sync-conversation! router-id))])
              (.finally #(reset! syncing false))))))))

(defonce stepping (atom false))

(declare paint-now!)

(defn- on-route! []
  (let [hash (.. js/location -hash)
        view (route hash)]
    (when (= [:inbox] view) (reset! depth 0))
    (cond @stepping (reset! stepping false)
          (:held @state) (do (swap! state dissoc :held) (sync-inbox! {:force? true})))
    (swap! state assoc :view view :sheet nil :help-open false :kept-unread {})
    (paint-now!)
    (case (first view)
      :thread (do (some-> (.querySelector js/document ".list a.row.sel") (.scrollIntoView #js {:block "nearest"}))
                  (sync-thread! (second view))
                  (when (nil? (:agents @state)) (sync-agents!)))
      :session (do (some->> (second view) (swap! state assoc :current))
                   (to-bottom!)
                   (sync-agents!)
                   (some-> (second view) sync-conversation!)
                   (connect!))
      :router (do (to-bottom!) (sync-conversation! router-id))
      :docs (sync-docs!)
      :heavy (do (swap! state dissoc :heavy-open :heavy-refused) (sync-heavy!))
      :laptop (do (sync-machine!) (sync-biogate!))
      :doc (do (swap! state assoc :doc-headings nil :doc-toc-open false)
               (when-not (:docs @state) (sync-docs!)))
      :jj (if-let [f (get-in @lazy [:jj :route!])] (f (second view)) (load-lazy! :jj))
      :term (if-let [f (get-in @lazy [:term :route!])] (f (second view)) (load-lazy! :term))
      nil)))

(defn- focus-say! []
  (if-let [el (some #(when (.-offsetParent %) %) (js/Array.from (.querySelectorAll js/document ".say input.txt")))]
    (.focus el)
    (open-say! nil)))

(defn- step-key!
  [e]
  (let [k (.-key e)
        target (.-target e)
        in-field? (boolean (and (.-closest target) (.closest target "input, textarea, select, [contenteditable]")))
        mods? (or (.-metaKey e) (.-ctrlKey e) (.-altKey e))
        s @state]
    (cond
      (= "Escape" k)
      (cond
        (:help-open s) (do (.preventDefault e) (close-help!))
        (= :say (:sheet s)) (do (.preventDefault e) (close-say!))
        (:sheet s) (do (.preventDefault e) (swap! state assoc :sheet nil)))

      (or mods? in-field?)
      nil

      (:help-open s)
      (when (#{"q" "?"} k)
        (.preventDefault e)
        (close-help!))

      (= "?" k)
      (do (.preventDefault e)
          (swap! state assoc :help-open true))

      (#{:inbox :thread} (first (:view s)))
      (case k
        ("j" "k")
        (let [step ({"j" 1 "k" -1} k)]
          (when-let [id (step-thread (list-order s) (open-thread s) step)]
            (.preventDefault e)
            (when-not (:held s)
              (swap! state assoc :held (vec (for [{:keys [section threads]} (:sections (:inbox s)) t threads] [(:id t) section]))))
            (reset! stepping true)
            (if (open-thread s)
              (do (.replaceState js/history nil "" (str "#" id))
                  (.dispatchEvent js/window (js/HashChangeEvent. "hashchange")))
              (go! (str "#" id)))))
        "1" (do (.preventDefault e) (filter! "all"))
        "2" (do (.preventDefault e) (filter! "you"))
        "g" (do (.preventDefault e) (filter! "goals"))
        "b" (do (.preventDefault e) (filter! "backlog"))
        "r" (do (.preventDefault e) (sync-super! {:fresh? true}))
        "c" (do (.preventDefault e) (focus-say!))
        nil))))

(defn- near-bottom? []
  (when-let [el (thread)]
    (< (- (.-scrollHeight el) (.-scrollTop el) (.-clientHeight el)) 120)))

(defonce ^:private paint-raf (atom nil))

(defn- paint-now! []
  (when-let [id @paint-raf]
    (js/cancelAnimationFrame id)
    (reset! paint-raf nil))
  (let [stick? (near-bottom?)]
    (r/render (.getElementById js/document "app") (app-view @state))
    (when stick? (to-bottom!))))

(defn- schedule-paint! [_ _ _ _]
  (if (or (.-hidden js/document) (not (fn? (.-requestAnimationFrame js/window))))
    (paint-now!)
    (when-not @paint-raf
      (reset! paint-raf (js/requestAnimationFrame paint-now!)))))

(defonce started
  (do
    (let [inbox (held-inbox)
          f (or (.getItem js/localStorage "inbox-filter") "all")
          hash (.. js/location -hash)
          view (route hash)]
      (swap! state (fn [s]
                     (cond-> (assoc s :filter f :reboot (held-reboot) :view view :tell-pos (saved-tell-pos))
                       inbox (assoc :inbox inbox :inbox-rev (:rev inbox))
                       (contains? inbox :queue) (assoc :queue (:queue inbox))
                       (some? (:vents-open inbox)) (assoc-in [:vents :open] (:vents-open inbox)))))
      (when inbox (show-badge! inbox))
      (paint-now!))
    (add-watch state :paint schedule-paint!)
    (on-route!)
    (.addEventListener js/window "message"
                       (fn [e]
                         (when (and (= (.-source e) (some-> @doc-frame-ref .-contentWindow))
                                    (.-data e))
                           (handle-doc-message! (.-data e)))))
    (.addEventListener js/window "resize"
                       (fn [_]
                         (when-let [{:keys [x y]} (:tell-pos @state)]
                           (swap! state assoc :tell-pos (clamp-tell-pos x y)))
                         (when (= :say (:sheet @state))
                           (swap! state assoc :vv-tick (js/Date.now)))))
    (when-let [vv (.-visualViewport js/window)]
      (.addEventListener vv "resize"
                         (fn [_]
                           (when (= :say (:sheet @state))
                             (swap! state assoc :vv-tick (js/Date.now))))))
    (.addEventListener js/window "hashchange" on-route!)
    (.addEventListener js/document "keydown" step-key!)
    (.addEventListener js/document "click"
                       (fn [e] (when-let [a (some-> (.-target e) (.closest "a.ref"))]
                                 (.preventDefault e)
                                 (go! (.getAttribute a "href")))))
    ;; Back from sleep, another app or a lost network: race fresh fetch + new stream.
    ;; Going hidden on a phone closes the stream cleanly after a short grace so iOS
    ;; Safari never holds a zombie HTTP/2 socket across app switches.
    (.addEventListener js/document "visibilitychange"
                       (fn []
                         (if (.-hidden js/document)
                           (when touch-device?
                             (js/clearTimeout (:hide-timer @link))
                             (swap! link assoc :hide-timer (js/setTimeout hang-up! 1500)))
                           (kick!))))
    (.addEventListener js/window "pageshow" #(when (.-persisted %) (kick!)))
    (.addEventListener js/window "pagehide" hang-up!)
    (.addEventListener js/window "online" #(kick!))
    (.addEventListener js/window "offline" #(swap! state assoc :live false))
    (.addEventListener js/window "focus"
                       #(when-not (.-hidden js/document)
                          (let [{:keys [es heard]} @link]
                            (when (or (nil? es)
                                      (and (= 1 (.-readyState es)) (> (- (js/Date.now) (or heard 0)) 8000)))
                              (kick!)))))
    (doseq [[event handler] {"touchstart" touch-start "touchmove" touch-move
                             "touchend" touch-end "touchcancel" touch-cancel}]
      (.addEventListener js/document event handler #js {:passive true}))
    (js/setInterval tick! poll-ms)
    (sync-inbox!)
    (sync-machine!)
    (sync-biogate!)
    (when (= "vents" (:filter @state)) (sync-vents!))
    (when-not (:es @link) (connect!))
    true))
