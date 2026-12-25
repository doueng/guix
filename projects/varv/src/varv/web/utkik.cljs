;; The Utkik tab, loaded the first time #utkik opens: utkik's inbox by
;; section, a thread with its cards, evidence and messages, and the owner's
;; decisions on them. varv.utkik answers it.
(ns utkik
  (:require [app :as app]
            [clojure.string :as str]
            [varv.web.utkik :as u]))

(def page-step 60)
(def undo-ms 4000)
(def toast-ms 4000)

(def link-limits
  "While utkik answers, the server pings at least every 7 s, so 15 s of silence is a dead stream."
  {:connect-ms 4000 :quiet-ms 15000})

(def retry-ms [300 600 1200 2500 5000])

(defn- uk [] (:utkik @app/state))

(defn- put! [& kvs] (swap! app/state update :utkik #(apply assoc % kvs)))

(defn- enc [s] (js/encodeURIComponent (str s)))

(defn- open-id
  "The thread S has open here, or nil."
  [{:keys [view]}]
  (when (= :utkik (first view))
    (some-> (u/sub-route (second view)) js/decodeURIComponent)))

(defn- thread-hash [id] (str "#utkik/t/" (enc id)))

(defn- goto [hash]
  {:href hash :on {:click (fn [e] (.preventDefault e) (app/go! hash))}})

;; Reading

(def store-key "varv-utkik")

(defn- query-string []
  (let [{:keys [filter limit]} (uk)]
    (str/join "&" (for [[k v] (sort-by first (u/query filter limit))] (str (name k) "=" (enc v))))))

(defn- hold! [inbox]
  (put! :inbox inbox :error nil)
  (try (.setItem js/localStorage store-key (js/JSON.stringify (clj->js {:query (query-string) :inbox inbox})))
       (catch :default _ nil)))

(defn- held
  "The inbox this phone last had for the query it asks now, or nil."
  []
  (try (let [{:keys [query inbox]} (js->clj (js/JSON.parse (.getItem js/localStorage store-key)) :keywordize-keys true)]
         (when (= query (query-string)) inbox))
       (catch :default _ nil)))

;; {id n}: the last read asked for each thread, so a slow answer never
;; replaces a newer one.
(defonce asked (atom {}))

(defn- sync-thread! [id]
  (let [n (get (swap! asked update id inc) id)
        newest? #(= n (get @asked id))]
    (-> (app/request (str "/api/utkik/thread?id=" (enc id)) {})
        (.then (fn [t] (when (newest?)
                         (swap! app/state update :utkik #(-> % (assoc-in [:threads id] t) (update :thread-errors dissoc id))))))
        (.catch (fn [e] (when (newest?)
                          (swap! app/state assoc-in [:utkik :thread-errors id] (.-message e))))))))

(defn- sync-open! [] (some-> (open-id @app/state) sync-thread!))

(defn- load-evidence! [thread card]
  (when-not (:text (get-in (uk) [:evidence card]))
    (-> (app/request (str "/api/utkik/evidence?thread=" (enc thread) "&card=" (enc card)) {})
        (.then (fn [r] (swap! app/state assoc-in [:utkik :evidence card] r)))
        (.catch (fn [e] (swap! app/state assoc-in [:utkik :evidence card] {:error (.-message e)}))))))

;; The stream. It lives while the tab shows, and opens again from the rev held.

(defonce link (atom {:phase :closed :tries 0}))

(defn- close! []
  (some-> (:es @link) .close)
  (reset! link {:phase :closed :tries 0})
  (put! :live false))

(defn- lost!
  "The stream failed, or fell silent: try again after the next wait."
  []
  (let [{:keys [tries]} @link]
    (close!)
    (reset! link {:phase :closed :tries (inc tries)
                  :retry-at (+ (js/Date.now) (nth retry-ms (min tries (dec (count retry-ms)))))})))

(defn- open! []
  (some-> (:es @link) .close)
  (let [rev (:rev (:inbox (uk)))
        es (js/EventSource. (str "/api/utkik/stream?" (query-string) (when rev (str "&rev=" rev))))
        on (fn [event f]
             (.addEventListener es event
                                (fn [e]
                                  (when (identical? es (:es @link))
                                    (swap! link assoc :heard (js/Date.now))
                                    (f (js->clj (js/JSON.parse (.-data e)) :keywordize-keys true))))))
        live! (fn [] (swap! link assoc :tries 0) (when-not (:live (uk)) (put! :live true)))]
    (swap! link assoc :phase :connecting :at (js/Date.now) :heard nil :retry-at nil :es es)
    (set! (.-onopen es) (fn [_] (when (identical? es (:es @link))
                                  (swap! link assoc :phase :open :at (js/Date.now))
                                  ;; What touched the open thread while away was never streamed.
                                  (sync-open!))))
    (set! (.-onerror es) (fn [_] (when (identical? es (:es @link)) (lost!))))
    (on "inbox" (fn [inbox] (hold! inbox) (live!)))
    (on "patch" (fn [p]
                  (if-let [inbox (u/patched (:inbox (uk)) p)]
                    (do (hold! inbox) (live!))
                    (do (put! :inbox nil) (open!)))))
    (on "synced" (fn [_] (put! :error nil) (live!)))
    (on "touched" (fn [ids] (when (some #{(open-id @app/state)} ids) (sync-open!))))
    (on "down" (fn [{:keys [error]}] (put! :error error :live false)))
    (on "ping" (fn [_] nil))))

(defn- wanted? []
  (and (= :utkik (first (:view @app/state))) (not (.-hidden js/document))))

(defn- step-link! []
  (let [{:keys [phase]} @link]
    (case (u/link-step @link (js/Date.now) (wanted?) link-limits)
      :open (open!)
      :close (if (and (wanted?) (not= :closed phase)) (lost!) (close!))
      nil)))

(defn- kick!
  "The network or the page is back: open anew at once, as the old stream may
  be dead without saying so."
  []
  (close!)
  (step-link!))

(defn- ask-again! [& kvs]
  (apply put! kvs)
  (put! :inbox (held))
  (kick!))

;; Deciding

(defn- say! [text]
  (let [toast {:text text}]
    (put! :toast toast)
    (js/setTimeout #(when (identical? toast (:toast (uk))) (put! :toast nil)) toast-ms)))

(defn- post! [path body & [keepalive?]]
  (app/request path {:method "POST" :headers {"Content-Type" "application/json"}
                     :keepalive (boolean keepalive?) :body (js/JSON.stringify (clj->js body))}))

(defn- acting!
  "POST BODY about THREAD, with its buttons off until utkik has answered and
  the thread has been read again. DONE is what the toast then says."
  [thread path body done & [keepalive?]]
  (swap! app/state update :utkik #(-> % (update :busy (fnil conj #{}) thread) (update :refused dissoc thread)))
  (-> (post! path body keepalive?)
      (.then (fn [_] (say! done)))
      (.catch (fn [e] (swap! app/state assoc-in [:utkik :refused thread] (.-message e))))
      (.then (fn [] (sync-thread! thread)))
      (.finally (fn [] (swap! app/state update-in [:utkik :busy] disj thread)))))

(defn- command! [thread command args done]
  (acting! thread "/api/utkik/cmd" {:command command :args (merge {:thread thread} args)} done))

;; {card timer}
(defonce timers (atom {}))

(defn- send-decision! [card & [keepalive?]]
  (js/clearTimeout (get @timers card))
  (swap! timers dissoc card)
  (when-let [{:keys [body label]} (get-in (uk) [:outgoing card])]
    (swap! app/state update-in [:utkik :outgoing] dissoc card)
    (acting! (:thread body) "/api/utkik/decide" body label keepalive?)))

(defn- decide!
  "Take ACTION on CARD as shown, after undo-ms unless Undo comes first."
  [thread {:keys [id version]} action label & [more]]
  (js/clearTimeout (get @timers id))
  (swap! app/state assoc-in [:utkik :outgoing id]
         {:label label :body (merge {:thread thread :card id :version version :action action} more)})
  (swap! timers assoc id (js/setTimeout #(send-decision! id) undo-ms)))

(defn- undo! [card]
  (js/clearTimeout (get @timers card))
  (swap! timers dissoc card)
  (swap! app/state update-in [:utkik :outgoing] dissoc card))

(defn- flush!
  "Send what still waits for an Undo: a page being left may never run again."
  []
  (doseq [card (keys (:outgoing (uk)))] (send-decision! card true)))

;; The list

(defn- filter! [f]
  (try (.setItem js/localStorage "utkik-filter" f) (catch :default _ nil))
  (ask-again! :filter f :limit page-step))

(defn- chip [current f & label]
  (into [:button.chip {:type "button" :replicant/key f :class (when (= f current) "on") :on {:click #(filter! f)}}] label))

(defn- row-view [selected {:keys [id title status unread updated-at ask preview ticket project] :as t}]
  [:a.row (assoc (goto (thread-hash id)) :replicant/key id
                 :class [(when unread "unread") (when (= id selected) "sel")])
   [:span.g {:class status} (app/glyphs status "·")]
   [:span.id (u/tag t)]
   [:span.t title]
   [:span.age (app/age-text updated-at)]
   (cond ask [:span.ln (:text ask)]
         preview [:span.ln.last (str (when ticket (str (:phase ticket) " · ")) (when project (str project " · "))
                                     (first (str/split-lines preview)))])])

(defn- list-view [{:keys [inbox live error limit] f :filter} s]
  (let [shown (u/shown-sections inbox f)
        selected (open-id s)]
    [:section.list
     [:header.lh [:h1 "utkik"]
      [:a.link (app/place-link :inbox) "Inbox"]
      (for [{:keys [view label]} (app/places s) :when (not= :utkik view)]
        [:a.link (merge {:replicant/key label} (app/place-link view)) label])
      (app/live-view live)]
     [:div.chips
      (chip f "all" "All")
      (chip f "you" "Needs you" (when (pos? (:badge inbox 0)) [:span.vcount (str " " (:badge inbox))]))
      (for [{:keys [source]} (:sources inbox)] (chip f (str "source:" source) source))
      (chip f "archived" "Archived")]
     (when error [:p.conflict error])
     (cond (and (nil? inbox) (not error)) [:p.empty "Loading"]
           (and inbox (empty? shown)) [:p.empty (if (= "you" f) "Nothing needs you" "No threads")])
     (for [{:keys [section title threads total more]} shown]
       [:div.uk-section {:replicant/key section}
        [:h2 title [:small total]]
        (map #(row-view selected %) threads)
        (when more
          [:button.more-rows {:type "button" :on {:click #(ask-again! :limit (+ limit page-step))}} "Show more"])])]))

;; A thread

(defn- evidence-view [thread {:keys [id evidence]} shown]
  (let [path (str/trim (str evidence))]
    (if (str/ends-with? path ".html")
      [:p.evidence [:a (goto (app/doc-hash path)) (str "Open " (last (str/split path #"/")))]]
      [:details {:on {:toggle (fn [e] (when (.. e -target -open) (load-evidence! thread id)))}}
       [:summary "Evidence"]
       [:p.evidence path]
       (cond (:error shown) [:p.conflict (:error shown)]
             (:text shown) (list [:pre.uk-text (:text shown)]
                                 (when (:truncated shown) [:p.detail "The rest of the file is not shown."]))
             :else [:p.detail "Loading"])])))

(defn- text-form
  "One line of text for DRAFT-KEY, handed to SEND."
  [draft-key placeholder start busy send]
  [:form.own {:on {:submit (fn [e]
                             (.preventDefault e)
                             (let [v (str/trim (get @app/drafts draft-key start))]
                               (when-not (str/blank? v)
                                 (swap! app/drafts dissoc draft-key)
                                 (set! (.-value (.querySelector (.-target e) "input")) "")
                                 (send v))))}}
   [:input.txt {:placeholder placeholder :aria-label placeholder :enterkeyhint "send"
                :replicant/on-mount (fn [{:replicant/keys [node]}] (set! (.-value node) (get @app/drafts draft-key start)))
                :on {:input (fn [e] (swap! app/drafts assoc draft-key (.. e -target -value)))}}]
   [:button.send {:type "submit" :disabled busy} "Send"]])

(defn- card-view [{:keys [outgoing evidence busy]} thread {:keys [id kind severity text details why draft] :as card}]
  (let [can (u/actions card)
        {waiting :body} (get outgoing id)
        off (contains? busy thread)
        decide (fn [action label & [more]] #(decide! thread card action label more))]
    [:div.ask {:replicant/key id :class (when (:blocking card) "stopped")}
     [:div.kind (str/join " · " (remove nil? [kind severity (when (:due card) "due")]))]
     [:div.q text]
     (when (seq (str details why))
       [:details [:summary "Details"]
        (when (seq details) [:p.detail details])
        (when (seq why) [:p.detail why])])
     (when-not (str/blank? (str (:evidence card))) (evidence-view thread card (get evidence id)))
     (when (:approve can)
       [:button.opt.rec {:type "button" :disabled off :class (when (= "approve" (:action waiting)) "picked")
                         :on {:click (decide "approve" "Approved")}} "Approve"])
     (when (and (:send can) draft)
       [:div.uk-draft
        [:p.detail (str "Draft: " (or (:text draft) (:label draft)))]
        [:div.acts
         [:button {:type "button" :disabled off :on {:click (decide "send" "Sent")}} "Send draft"]
         [:button {:type "button" :disabled off :on {:click (decide "discard" "Draft discarded")}} "Discard draft"]]])
     (when (:pick can)
       (into [:div.opts]
             (map (fn [{:keys [n label recommended]}]
                    [:button.opt {:replicant/key n :type "button" :disabled off
                                  :class [(when recommended "rec") (when (= n (:option waiting)) "picked")]
                                  :on {:click (decide "pick" label {:option n})}}
                     [:span label]
                     (when recommended [:span.tag "★ recommended"])]))
             (u/options card)))
     (when (:edit-draft can)
       (text-form [:utkik id] "Your own answer" "" off
                  (fn [v] (decide! thread card "answer" v {:text v}))))
     [:div.acts
      (when (:accept can)
        (list [:button {:type "button" :replicant/key "accept" :disabled off :on {:click (decide "accept" "Accepted")}} "Accept"]
              [:button {:type "button" :replicant/key "defer" :disabled off
                        :on {:click (decide "defer" "Deferred to tomorrow" {:until "tomorrow"})}} "Tomorrow"]))
      [:button {:type "button" :replicant/key "dismiss" :disabled off :on {:click (decide "dismiss" "Dismissed")}} "Dismiss"]]]))

(defn- ticket-view [{:keys [id phase mandate parent children proposed-spec]}]
  (let [ticket-link (fn [t] [:a (assoc (goto (thread-hash (str "ticket:" t))) :replicant/key t) t])]
    [:div.uk-ticket
     [:h2 (str "Ticket " id)]
     [:p.detail (str/join " · " (remove nil? [phase (:tier mandate)
                                              (when mandate (str "mandate " (:status mandate)))]))]
     (when parent [:p.detail "Part of " (ticket-link parent)])
     (when (seq children) [:p.detail "Split into " (interpose ", " (map ticket-link children))])
     (when-let [path (:path proposed-spec)]
       [:p.detail [:a (goto (app/doc-hash path)) "Design spec"]
        (when (seq (:summary proposed-spec)) (str " · " (:summary proposed-spec)))])]))

(defn- settled-view [cards]
  (when (seq cards)
    [:details.uk-settled [:summary (str (count cards) (if (= 1 (count cards)) " settled card" " settled cards"))]
     (for [{:keys [id text state]} cards] [:p.detail {:replicant/key id} [:b state] " " text])]))

(defn- message-view [{:keys [seq from text at]}]
  [:div.uk-msg {:replicant/key seq :class from}
   [:div.kind (str from " · " (app/age-text at))]
   (into [:div.md] (app/markdown (str text)))])

(defn- detail-view [{:keys [inbox threads thread-errors refused busy live] :as k} id]
  (let [t (get threads id)
        row (some #(when (= id (:id %)) %) (mapcat :threads (:sections inbox)))
        {:keys [title status work-state source project trouble final final-from messages ticket archived-at cards badge] :as h} (or t row)
        off (contains? busy id)]
    [:section.detail {:replicant/key id}
     [:header.dh
      [:div.top
       [:button.back {:type "button" :on {:click #(app/back! "#utkik")}} "‹ Utkik"]
       [:span.id (when h (u/tag h))]
       (app/live-view live)]
      [:h1 (or title id)]
      [:div.meta (when h (list [:span.g {:class status} (app/glyphs status "·")] " "
                               (str/join " · " (distinct (remove nil? [work-state source project])))))]]
     [:div.body
      (when-let [e (get thread-errors id)] [:p.conflict e])
      (when-let [e (get refused id)] [:p.conflict e])
      (when trouble [:p.conflict trouble])
      (cond
        (and (nil? t) (get thread-errors id)) nil
        (nil? t) [:p.empty "Loading"]
        :else
        (list
         (map #(card-view k id %) (filter u/live-card? cards))
         (when ticket (ticket-view ticket))
         (when-not (str/blank? final)
           [:div.final [:h2 (str "Last message" (when final-from (str " from " final-from)))]
            (into [:div.md] (app/markdown final))])
         (when (seq messages)
           (list [:h2 "Messages"] (map message-view messages)))
         (settled-view (remove u/live-card? cards))
         [:div.noted (text-form [:utkik-note id] "Add a note" "" off #(command! id "note!" {:text %} "Note added"))]
         [:div.acts
          [:button {:type "button" :disabled off :on {:click #(command! id "unread!" {} "Marked unread")}} "Unread"]
          [:button {:type "button" :disabled off :on {:click #(command! id "snooze!" {:until "tomorrow"}
                                                                               (if (some u/holds-snooze? cards)
                                                                                 "Snoozed, but its decision still needs you"
                                                                                 "Snoozed until tomorrow"))}} "Snooze"]
          (if archived-at
            [:button {:type "button" :disabled off :on {:click #(command! id "reopen!" {} "Reopened")}} "Reopen"]
            (if (pos? (or badge 0))
              [:button {:type "button" :disabled off :on {:click #(command! id "archive!" {:dismiss true} "Dismissed and archived")}} "Dismiss and archive"]
              [:button {:type "button" :disabled off :on {:click #(command! id "archive!" {} "Archived")}} "Archive"]))]))]]))

(defn- toast-view [{:keys [outgoing toast]}]
  (if-let [[card {:keys [label]}] (first outgoing)]
    [:div.toast [:span "Sending " [:b label]]
     [:button {:type "button" :on {:click #(undo! card)}} "Undo"]]
    (when toast [:div.toast {:role "status"} [:span (:text toast)]])))

(defn view [s]
  (let [k (:utkik s)
        id (open-id s)]
    [:div.app {:class (when id "show-detail")}
     (list-view k s)
     (if id
       (detail-view k id)
       [:section.detail.none [:p.empty (if (pos? (get-in k [:inbox :badge] 0)) "Pick a thread" "Nothing needs you")]])
     (toast-view k)]))

(defn route!
  "Fetch what the utkik view R (after #utkik) shows."
  [r]
  (step-link!)
  (when-let [id (some-> (u/sub-route r) js/decodeURIComponent)]
    (swap! app/state update-in [:utkik :refused] dissoc id)
    (sync-thread! id)
    (-> (post! "/api/utkik/cmd" {:command "read!" :args {:thread id}})
        ;; The thread still opens when utkik cannot mark it read; its own read shows the error.
        (.catch (fn [_] nil)))))

(defonce started
  (do
    (put! :filter (or (.getItem js/localStorage "utkik-filter") "all") :limit page-step)
    (put! :inbox (held))
    (js/setInterval step-link! 1000)
    (.addEventListener js/document "visibilitychange"
                       #(if (.-hidden js/document) (do (flush!) (step-link!)) (kick!)))
    (.addEventListener js/window "pagehide" (fn [_] (flush!) (close!)))
    (.addEventListener js/window "pageshow" (fn [e] (when (.-persisted e) (kick!))))
    (.addEventListener js/window "online" (fn [_] (kick!)))
    true))

(swap! app/lazy assoc :utkik {:view view :route! route!})
(route! (second (:view @app/state)))
