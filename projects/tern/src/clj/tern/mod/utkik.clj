(ns tern.mod.utkik
  "Minimal 2-pane Tern interface for the `utkik` Super-Agent Desk:
   - Top pane (`*utkik chat*`): independently scrollable Conversation stream (or
     focused Mission detail view when pressing RET on any mission, q back).
   - Bottom Kaj-paired pane (`*utkik overview*`, separated by a real Kaj gap via
     `tern.pair`): pinned live overview (fleet, policy, providers, sensors, open
     gates, missions) — never scrolls away as the conversation grows.
   Both panes use pure minimal glass (`nostatus noeob glass noecho`) with zero
   bottom status bars; outbound messages are sent via the global `Cmd+i` popup."
  (:require [clojure.string :as str]
            [tern.api :as t :refer [defcommand]]
            [tern.control :as control]
            [tern.design :as design]
            [tern.pair :as pair]
            [tern.utkik.client :as client]
            [tern.utkik.view :as v]))

(def overview-buf "*utkik overview*")
(def chat-buf "*utkik chat*")
(def help-buf "*utkik help*")

(defonce config
  (atom {:overview-rows 15
         :panes nil}))

(defn panes? []
  (if-some [on (:panes @config)] on (not= "0" (System/getenv "TERN_UTKIK_PANES"))))

(defonce desk
  (atom {:state nil
         :overview-view nil
         :chat-view nil
         :mission nil
         :help? false
         :help-from :overview
         :show-archived? false
         :show-sensors? false
         :filter nil
         :query nil
         :last-desk-count 0
         :pane-wanted? false
         :loaded? false
         :error nil}))

(defonce listener (atom nil))

(defn handle-of [bname]
  (:handle (some #(when (= bname (:name %)) %) (tern.core/buffers))))

(defn window-of [bname]
  (when-let [h (handle-of bname)]
    (some #(when (= h (:buffer %)) %) (tern.core/windows))))

(defn current? [bname]
  (= bname (:name (t/buffer))))

(defn in-window [w f]
  (let [back (tern.core/window)]
    (tern.core/select-window! (:index w) :raw)
    (try (f) (finally (tern.core/select-window! back :raw)))))

(defn- cursor-line [bname]
  (if (current? bname)
    (first (tern.core/line-col))
    (if-let [w (window-of bname)] (in-window w #(first (tern.core/line-col))) 0)))

(defn- top-window []
  (or (window-of (if (:help? @desk) help-buf chat-buf))
      (window-of chat-buf)))

(defn- laid-out? []
  (let [top (top-window)
        bot (window-of overview-buf)]
    (and top bot
         (< (:y top) (:y bot))
         (= [(:x top) (:w top)] [(:x bot) (:w bot)])
         (= 2 (count (tern.core/windows))))))

(defn- show-glass!
  [bname text & {:as opts}]
  (tern.core/replace-view! bname text (merge {:lang "org" :glass true :cursor false :cursorline true :wrap true} opts)))

(defn- badge! []
  (let [{:keys [state mission filter query error]} @desk
        c (:counts state)
        ny (:needs-you c 0)
        st (:stuck c 0)
        wk (:working c 0)
        mode (some-> (get-in state [:policy :accept-mode]) name)]
    (tern.core/status!
     (str "utkik"
          (when mission (str " → " mission))
          (when (pos? ny) (str " ● " ny))
          (when (pos? st) (str " ✖ " st))
          (when (pos? wk) (str " ◐ " wk))
          (when mode (str " [" mode "]"))
          (when filter (str " [" (name filter) "]"))
          (when-not (str/blank? (str query)) (str " /" query "/"))
          (when error " [offline]")))))

(defn draw-overview! []
  (let [{:keys [state mission show-archived? show-sensors? filter query error] :as st} @desk
        rendered (v/overview-view state {:now-ms (System/currentTimeMillis)
                                         :show-archived? show-archived?
                                         :show-sensors? show-sensors?
                                         :filter-provider filter
                                         :query query
                                         :selected-mission mission
                                         :error error})
        n-lines (max 1 (count (:lines rendered)))
        prev-line (if (or (window-of overview-buf) (current? overview-buf)) (cursor-line overview-buf) 0)
        target-line (if (not (:loaded? st))
                      (or (v/first-action-line rendered) 0)
                      (min prev-line (dec n-lines)))]
    (swap! desk assoc :overview-view rendered)
    (show-glass! overview-buf (:text rendered)
                 :doc (:doc rendered)
                 :wrap false
                 :cursor-line target-line
                 :reset-top? (not (:loaded? st)))))

(defn draw-chat! [& {:keys [reset-top?]}]
  (let [{:keys [state mission help? last-desk-count] :as st} @desk]
    (when-not help?
      (let [rendered (if mission
                       (v/mission-view state mission {:now-ms (System/currentTimeMillis)})
                       (v/chat-view state {}))
            n-lines (max 1 (count (:lines rendered)))
            old-n (max 1 (count (get-in st [:chat-view :lines])))
            prev-line (if (or (window-of chat-buf) (current? chat-buf)) (cursor-line chat-buf) 0)
            desk-cnt (count (:desk state))
            new-msg? (and (nil? mission) (> desk-cnt last-desk-count))
            near-bottom? (and (nil? mission) (>= prev-line (max 0 (- old-n 4))))
            first-load? (and (nil? mission) (not (:loaded? st)))
            target-line (cond
                          (and mission reset-top?) (or (v/first-action-line rendered) 0)
                          (and (nil? mission) (or first-load? new-msg? (and near-bottom? reset-top?) reset-top?))
                          (max 0 (dec n-lines))
                          :else (min prev-line (dec n-lines)))]
        (swap! desk assoc
               :chat-view rendered
               :last-desk-count desk-cnt)
        (show-glass! chat-buf (:text rendered)
                     :doc (:doc rendered)
                     :cursor-line target-line
                     :reset-top? (boolean (and mission reset-top?)))))))

(defn redraw! [& {:keys [reset-top?]}]
  (badge!)
  (draw-overview!)
  (draw-chat! :reset-top? reset-top?))

(defn- open-pane!
  "Puts the pinned Overview (`*utkik overview*`) in its own Kaj pane below
   Conversation/Mission Detail via `tern.pair`, giving a clean compositor gap."
  []
  (let [ours? (contains? #{nil :utkik} (:owner @pair/state))]
    (swap! desk assoc :pane-wanted? (not ours?))
    (when (and ours? (panes?) (pair/available?))
      (pair/start-sync! (inc (:overview-rows @config)) :utkik 500))))

(defn- lay-out!
  "Ensures the static 2-pane minimal layout:
   - Top pane: `*utkik chat*` (Conversation or Mission Detail, scrolls independently)
   - Bottom Kaj-paired pane: `*utkik overview*` (fixed height, never scrolls away)."
  []
  (when-not (handle-of chat-buf) (show-glass! chat-buf ""))
  (when-not (handle-of overview-buf) (show-glass! overview-buf "Connecting to utkik…" :wrap false))
  (let [top-name (if (:help? @desk) help-buf chat-buf)
        top-h (or (handle-of top-name) (handle-of chat-buf))]
    (if (laid-out?)
      (when (not= top-h (:buffer (top-window)))
        (in-window (top-window) #(tern.core/show-buffer! top-h)))
      (do
        (t/ex! "only")
        (tern.core/show-buffer! top-h)
        (tern.core/split-below! (:overview-rows @config))
        (tern.core/show-buffer! (handle-of overview-buf))))))

(defn- focus! [where]
  (when-let [w (case where
                 :overview (window-of overview-buf)
                 :chat (top-window)
                 nil)]
    (tern.core/select-window! (:index w))
    (pair/after-key!)))

(defn async!
  ([f] (async! f (fn [_])))
  ([f done] (async! f done nil))
  ([f done failed]
   (future
     (try (let [r (f)] (t/post! #(done r)))
          (catch Throwable e
            (t/post! #(do (when failed (failed e))
                          (t/error-message (str "utkik: " (or (ex-message e) e))))))))))

(defn- apply-state! [st]
  (when (map? st)
    (let [cur-seq (get-in @desk [:state :seq])
          new-seq (:seq st)]
      (when (or (nil? cur-seq) (nil? new-seq) (>= new-seq cur-seq))
        (let [first? (not (:loaded? @desk))]
          (swap! desk assoc :state st :error nil)
          (redraw! :reset-top? first?)
          (swap! desk assoc :loaded? true))))))

(defn refresh! []
  (async! #(client/state!)
          (fn [st] (apply-state! st))
          (fn [e]
            (swap! desk assoc :error (or (ex-message e) (str e)))
            (draw-overview!)
            (badge!))))

(defn- unlisten! []
  (when-let [stop! @listener]
    (reset! listener nil)
    (try (stop!) (catch Throwable _))))

(defn- listen! []
  (when-not @listener
    (reset! listener
            (client/watch-events!
             (fn [st] (t/post! #(apply-state! st)))
             (fn [e] (t/post! #(do (swap! desk assoc :error (or (ex-message e) (str e)))
                                   (draw-overview!)
                                   (badge!))))))))

;; ---------------------------------------------------------------------------
;; Cursor target resolution across Overview and Chat
;; ---------------------------------------------------------------------------

(defn- target-here []
  (cond
    (current? overview-buf) (get-in @desk [:overview-view :targets (cursor-line overview-buf)])
    (current? chat-buf) (get-in @desk [:chat-view :targets (cursor-line chat-buf)])
    :else (get-in @desk [:overview-view :targets (cursor-line overview-buf)])))

(defn- mission-here []
  (or (let [t (target-here)] (or (:id t) (:mission-id t)))
      (:mission @desk)
      (first (keep #(when (v/gate-open? %) (:id %)) (:missions (:state @desk))))
      (:id (first (remove :archived (:missions (:state @desk)))))))

(defn- open-gate-mission-here []
  (let [st (:state @desk)
        t (target-here)
        cand (or (:mission-id t) (:id t) (:mission @desk))]
    (or (when-let [m (v/mission-by-id st cand)]
          (when (v/gate-open? m) m))
        (first (filter #(and (not (:archived %)) (v/gate-open? %)) (:missions st))))))

(defn- one-line-summary [s]
  (let [s (str/trim (str/replace (str s) #"\s+" " "))]
    (if (> (count s) 120) (str (subs s 0 119) "…") s)))

;; ---------------------------------------------------------------------------
;; Commands
;; ---------------------------------------------------------------------------

(defcommand utkik-inbox "Open the minimal 2-pane Utkik Super-Agent Desk (SPC i / SPC o u)." []
  (open-pane!)
  (lay-out!)
  (redraw! :reset-top? (not (:loaded? @desk)))
  (focus! :overview)
  (listen!)
  (refresh!))

(defcommand utkik-refresh "Refresh Super-Agent Desk state from utkik serve (g r)." []
  (t/message "refreshing utkik…")
  (refresh!))

(defcommand utkik-other-pane "Switch focus between Conversation/Mission Detail and Overview (o / TAB / M-o)." []
  (if (current? overview-buf)
    (focus! :chat)
    (focus! :overview)))

;; delta is in PAGES (scroll-window! pages are rows-2, so each page keeps 2 lines of overlap).
(defn- scroll-chat! [delta]
  (when-let [w (top-window)]
    (tern.core/scroll-window! (:index w) delta)))

(defcommand utkik-page-down "Scroll the top Conversation/Mission pane down (M-j)." []
  (scroll-chat! 1))

(defcommand utkik-page-up "Scroll the top Conversation/Mission pane up (M-k)." []
  (scroll-chat! -1))

(defn open-mission! [mid]
  (when mid
    (swap! desk assoc :mission (str mid) :help? false)
    (lay-out!)
    (redraw! :reset-top? true)))

(defn return-to-desk! []
  (swap! desk assoc :mission nil :help? false)
  (lay-out!)
  (redraw! :reset-top? true))

(defn- gate-kind-of [m]
  (or (some-> (get-in m [:gate :kind]) keyword) :approval))

(defn- approve-gate! [m & [option-label]]
  (let [mid (:id m)
        ver (get-in m [:gate :version] 1)
        gkind (gate-kind-of m)
        action (if (#{:question :escalation} gkind) "reply" "approve")
        note (or option-label "")]
    (t/message (str (if (= "reply" action) "answering " "approving ") mid "…"))
    (async! #(client/signal! {:type :gate/resolve
                              :source :tern
                              :subject mid
                              :data {:action action :expected-version ver :text note}})
            (fn [resp]
              (when-let [st (:state resp)] (apply-state! st))
              (t/message (one-line-summary (or (:reply resp) (str "resolved " mid))))))))

(defn- dismiss-gate! [m & [reason]]
  (let [mid (:id m)
        ver (get-in m [:gate :version] 1)]
    (t/message (str "dismissing gate on " mid "…"))
    (async! #(client/signal! {:type :gate/resolve
                              :source :tern
                              :subject mid
                              :data {:action "dismiss" :expected-version ver :text (or reason "Dismissed from Tern")}})
            (fn [resp]
              (when-let [st (:state resp)] (apply-state! st))
              (t/message (one-line-summary (or (:reply resp) (str "dismissed " mid))))))))

(defn- revise-approval! [m]
  (let [mid (:id m)
        notes (some-> (t/read-line* (str "Revision notes for " mid ": ")) str/trim)]
    (when-not (str/blank? notes)
      (t/message (str "requesting revision on " mid "…"))
      (async! #(client/signal! {:type :mission/steer
                                :source :tern
                                :subject mid
                                :data {:text (str "revise " mid ": " notes)}})
              (fn [resp]
                (when-let [st (:state resp)] (apply-state! st))
                (t/message (one-line-summary (or (:reply resp) (str "revising " mid)))))))))

(defn- pick-gate-option! [m label]
  (let [gkind (gate-kind-of m)
        low (str/lower-case (str label))]
    (cond
      (and (= :triage gkind) (re-find #"\b(?:dismiss|reject|skip)\b" low))
      (dismiss-gate! m label)

      (and (= :approval gkind) (re-find #"\b(?:revise|request changes|changes|reject)\b" low))
      (revise-approval! m)

      :else
      (approve-gate! m label))))

(defcommand utkik-compose "Ask a question or send a task directly to the Super-Agent Desk (i / c)." []
  (let [prompt (if-let [mid (:mission @desk)]
                 (str "Ask utkik (or 's' to steer " mid "): ")
                 "Ask utkik: ")
        text (some-> (t/read-line* prompt) str/trim)]
    (when-not (str/blank? text)
      (t/message "sending to utkik…")
      (async! #(client/desk! text {:source "tern"})
              (fn [resp]
                (when-let [st (:state resp)] (apply-state! st))
                (t/message (one-line-summary (or (:reply resp) "sent"))))))))

(defcommand utkik-steer "Steer, follow-up, or reply directly on the mission under cursor or focused Mission (s)." []
  (if-let [mid (mission-here)]
    (let [m (v/mission-by-id (:state @desk) mid)
          open? (v/gate-open? m)
          gkind (when open? (gate-kind-of m))
          prompt (cond
                   (= :approval gkind) (str "Revise " mid " plan: ")
                   (#{:question :escalation} gkind) (str "Answer " mid ": ")
                   :else (str "Steer " mid ": "))
          text (some-> (t/read-line* prompt) str/trim)]
      (when-not (str/blank? text)
        (t/message (str "sending to " mid "…"))
        (async! #(client/signal! {:type :mission/steer
                                  :source :tern
                                  :subject mid
                                  :data {:text text}})
                (fn [resp]
                  (when-let [st (:state resp)] (apply-state! st))
                  (t/message (one-line-summary (or (:reply resp) (str "updated " mid))))))))
    (t/message "no mission to steer")))

(defcommand utkik-reply "Reply to an open question gate or request revisions on an approval gate (r)." []
  (if-let [m (open-gate-mission-here)]
    (let [mid (:id m)
          gkind (gate-kind-of m)]
      (if (= :approval gkind)
        (revise-approval! m)
        (let [text (some-> (t/read-line* (str "Reply to " mid ": ")) str/trim)]
          (when-not (str/blank? text)
            (approve-gate! m text)))))
    (t/message "no open gate to reply to")))

(defcommand utkik-archive "Archive the mission under cursor (or reopen if archived) (a)." []
  (if-let [mid (mission-here)]
    (let [m (v/mission-by-id (:state @desk) mid)
          archived? (boolean (:archived m))
          sig-type (if archived? :mission/reopen :mission/archive)]
      (t/message (str (if archived? "reopening " "archiving ") mid "…"))
      (async! #(client/signal! {:type sig-type :source :tern :subject mid :data {}})
              (fn [resp]
                (when-let [st (:state resp)] (apply-state! st))
                (when (and (not archived?) (= mid (:mission @desk)))
                  (return-to-desk!))
                (t/message (one-line-summary (or (:reply resp) (str (if archived? "reopened " "archived ") mid)))))))
    (t/message "no mission to archive")))

(defcommand utkik-ret "Open the mission under cursor, pick a gate option, or toggle a section (RET)." []
  (let [t (target-here)]
    (case (:kind t)
      :mission (open-mission! (:id t))
      :gate (open-mission! (:mission-id t))
      :option (when-let [m (v/mission-by-id (:state @desk) (:mission-id t))]
                (if (v/gate-open? m)
                  (pick-gate-option! m (:label t))
                  (open-mission! (:mission-id t))))
      :archived-toggle (do (swap! desk update :show-archived? not) (draw-overview!))
      :sensors-toggle (do (swap! desk update :show-sensors? not) (draw-overview!))
      :sensor (t/message (str "[" (some-> (get-in t [:item :source]) name) "] "
                              (get-in t [:item :handle]) " — " (get-in t [:item :title])))
      (if-let [mid (and (nil? (:mission @desk)) (mission-here))]
        (open-mission! mid)
        (t/message "nothing actionable on this line")))))

(defcommand utkik-approve "Approve the open gate under cursor or focused Mission (A)." []
  (if-let [m (open-gate-mission-here)]
    (approve-gate! m)
    (t/message "no open gate to approve")))

(defcommand utkik-dismiss "Dismiss the open gate under cursor or focused Mission (D)." []
  (if-let [m (open-gate-mission-here)]
    (dismiss-gate! m)
    (t/message "no open gate to dismiss")))

(defn- focused-open-gate-mission []
  (let [st (:state @desk)
        t (target-here)]
    (cond
      ;; 1. Currently viewing a Mission Detail with an open gate
      (when-let [m (v/mission-by-id st (:mission @desk))]
        (when (v/gate-open? m) m))
      (v/mission-by-id st (:mission @desk))

      ;; 2. Cursor is explicitly on a gate or option row
      (#{:gate :option} (:kind t))
      (when-let [m (v/mission-by-id st (:mission-id t))]
        (when (v/gate-open? m) m))

      ;; 3. Cursor in Overview is NOT on a non-gated mission row -> first open gate
      (and (current? overview-buf) (not= :mission (:kind t)))
      (first (filter #(and (not (:archived %)) (v/gate-open? %)) (:missions st)))

      :else nil)))

(defn- pick-number! [n]
  (let [m (focused-open-gate-mission)
        opts (when m (vec (get-in m [:gate :options])))]
    (cond
      (and m (<= 1 n (count opts)))
      (let [opt (nth opts (dec n))
            lbl (if (map? opt) (or (:label opt) (:text opt) (str opt)) (str opt))]
        (pick-gate-option! m lbl))

      (v/mission-by-id (:state @desk) (str "M" n))
      (open-mission! (str "M" n))

      :else (t/message (str "no gate option " n " or mission M" n)))))

(doseq [n (range 1 10)]
  (t/command! (str "utkik-pick-" n)
              (str "Pick gate option " n " or open mission M" n ".")
              #(pick-number! n)
              :module "tern.mod.utkik"))

(defcommand utkik-cancel "Cancel the mission under cursor or focused Mission (x)." []
  (if-let [mid (mission-here)]
    (do (t/message (str "cancelling " mid "…"))
        (async! #(client/signal! {:type :mission/cancel
                                  :source :tern
                                  :subject mid
                                  :data {:reason "Cancelled from Tern"}})
                (fn [resp]
                  (when-let [st (:state resp)] (apply-state! st))
                  (t/message (one-line-summary (or (:reply resp) (str "cancelled " mid)))))))
    (t/message "no mission to cancel")))

(defcommand utkik-retry "Retry stuck mission under cursor, or restart all stuck missions (R)." []
  (let [mid (mission-here)
        m (v/mission-by-id (:state @desk) mid)
        stuck? (= :stuck (some-> (:attention m) keyword))]
    (if stuck?
      (do (t/message (str "retrying " mid "…"))
          (async! #(client/desk! (str "retry " mid) {:source "tern"})
                  (fn [resp]
                    (when-let [st (:state resp)] (apply-state! st))
                    (t/message (one-line-summary (or (:reply resp) (str "retrying " mid)))))))
      (do (t/message "restarting stuck missions…")
          (async! #(client/desk! "restart all stuck" {:source "tern"})
                  (fn [resp]
                    (when-let [st (:state resp)] (apply-state! st))
                    (t/message (one-line-summary (or (:reply resp) "checked stuck missions")))))))))

(defcommand utkik-sync "Silently sync external agy/varv fleet sensors (S)." []
  (t/message "syncing external fleet sensors…")
  (async! #(client/signal! {:type :sensor/request-sync :source :tern :data {}})
          (fn [resp]
            (when-let [st (:state resp)] (apply-state! st))
            (t/message (one-line-summary (or (:reply resp) "fleet synced"))))))

(def ^:private mode-order [:off :observe :auto])

(defcommand utkik-cycle-mode "Cycle inferred accept-mode: off -> observe -> auto (g m)." []
  (let [cur (or (some-> (get-in @desk [:state :policy :accept-mode]) keyword) :observe)
        i (.indexOf ^java.util.List mode-order cur)
        nxt (get mode-order (mod (inc (max 0 i)) (count mode-order)))]
    (t/message (str "setting accept-mode to " (name nxt) "…"))
    (async! #(client/signal! {:type :policy/set-mode :source :tern :data {:mode (name nxt)}})
            (fn [resp]
              (when-let [st (:state resp)] (apply-state! st))
              (t/message (str "utkik accept-mode: " (name nxt)))))))

(defcommand utkik-filter "Cycle provider filter across providers present in missions (f)." []
  (let [present (set (keep #(let [p (v/mission-provider %)] (when (not= "—" p) (keyword p)))
                           (get-in @desk [:state :missions])))
        choices (into [nil] (filter present (rest v/provider-filters)))
        cur (:filter @desk)
        i (.indexOf ^java.util.List choices cur)
        nxt (get choices (mod (inc (if (neg? i) -1 i)) (count choices)))]
    (swap! desk assoc :filter nxt)
    (draw-overview!)
    (badge!)
    (t/message (if nxt (str "filter: " (name nxt)) "filter: all providers"))))

(defcommand utkik-search "Filter Missions by text (blank clears) (F)." []
  (let [q (some-> (t/read-line* "Filter missions (blank clears): ") str/trim)]
    (swap! desk assoc :query (when-not (str/blank? q) q))
    (draw-overview!)
    (badge!)))

(defn- jump-action! [dir]
  (let [targets (get-in @desk [:overview-view :targets])
        lines (sort (keep (fn [[l t]] (when (#{:mission :gate :option} (:kind t)) l)) targets))
        cur (cursor-line overview-buf)]
    (when (seq lines)
      (let [nxt (if (pos? dir)
                  (or (first (filter #(> % cur) lines)) (first lines))
                  (or (last (filter #(< % cur) lines)) (last lines)))]
        (focus! :overview)
        (when-let [w (window-of overview-buf)]
          (in-window w #(tern.core/set-cursor! (tern.core/pos nxt 0))))))))

(defcommand utkik-next-item "Jump to next gate or mission row in Overview (n)." [] (jump-action! 1))
(defcommand utkik-prev-item "Jump to previous gate or mission row in Overview (p)." [] (jump-action! -1))

(defcommand utkik-back "Return from Mission Detail or Help to Conversation (0 / BS)." []
  (return-to-desk!))

(defn- standalone? []
  (some? (not-empty (System/getenv "TERN_UTKIK"))))

(defn frontend? [] (boolean (or (standalone?) @listener)))

(defcommand utkik-quit "Return to Conversation from Mission/Help, or quit Utkik (q)." []
  (cond
    (:help? @desk) (let [back (:help-from @desk :overview)]
                     (swap! desk assoc :help? false)
                     (lay-out!)
                     (draw-chat!)
                     (focus! back))
    (:mission @desk) (return-to-desk!)
    (standalone?) (t/ex! (if (some #(and (:dirty %) (not (:scratch %))) (tern.core/buffers)) "qa" "qa!"))
    :else (do (unlisten!)
              (pair/sync! :utkik nil)
              (swap! desk assoc :mission nil :help? false :loaded? false :pane-wanted? false)
              (doseq [b [overview-buf chat-buf help-buf]]
                (when-let [h (handle-of b)] (tern.core/kill-buffer! h)))
              (t/ex! "only")
              (tern.core/status! ""))))

(def view-keys
  [["RET" "utkik-ret"]
   ["i" "utkik-compose"]
   ["c" "utkik-compose"]
   ["s" "utkik-steer"]
   ["r" "utkik-reply"]
   ["a" "utkik-archive"]
   ["o" "utkik-other-pane"]
   ["TAB" "utkik-other-pane"]
   ["M-o" "utkik-other-pane"]
   ["M-j" "utkik-page-down"]
   ["M-k" "utkik-page-up"]
   ["A" "utkik-approve"]
   ["D" "utkik-dismiss"]
   ["x" "utkik-cancel"]
   ["R" "utkik-retry"]
   ["S" "utkik-sync"]
   ["f" "utkik-filter"]
   ["F" "utkik-search"]
   ["n" "utkik-next-item"]
   ["p" "utkik-prev-item"]
   ["0" "utkik-back"]
   ["<backspace>" "utkik-back"]
   ["g r" "utkik-refresh"]
   ["g m" "utkik-cycle-mode"]
   ["g ?" "utkik-help"]
   ["q" "utkik-quit"]])

(defcommand utkik-help "Show Utkik Super-Agent Desk keybindings (g ?)." []
  (let [rendered (v/help-view)
        from (if (current? overview-buf) :overview :chat)]
    (swap! desk assoc :help? true :help-from from)
    (show-glass! help-buf (:text rendered) :doc (:doc rendered) :cursor-line 0 :reset-top? true)
    (lay-out!)
    (focus! :chat)))

(defn goto! [id]
  (when id
    (swap! desk assoc :mission (str id) :help? false)
    (t/run-command "utkik-inbox")))

(defn open-view! [s]
  (let [[verb a] (str/split (str/trim (str s)) #"\s+")]
    (case verb
      "inbox" (t/run-command "utkik-inbox")
      "desk" (t/run-command "utkik-inbox")
      "goto" (goto! a)
      (t/error-message "utkik: no view" s))))

(defn start-from-env! []
  (when-let [s (not-empty (System/getenv "TERN_UTKIK"))]
    (try (design/design-faces!)
         (catch Exception e (t/error-message "utkik: design tokens:" (ex-message e))))
    (t/post! #(open-view! s))))

(defn views [] (when (frontend?) [{:id "inbox" :title "Utkik Super-Agent Desk"}]))

(defn panes! [on]
  (swap! config assoc :panes (boolean on))
  (when-not on (pair/sync! :utkik nil)))

(defn- after-command! []
  (when (and (:pane-wanted? @desk) (panes?) (window-of overview-buf) (pair/available?))
    (when (nil? @pair/state) (swap! desk assoc :pane-wanted? false))
    (pair/sync! :utkik (inc (:overview-rows @config)))))

(defn bind-keys! []
  (doseq [b [overview-buf chat-buf] [k c] view-keys] (t/bind! [:buffer b] k c))
  (doseq [b [overview-buf chat-buf] n (range 1 10)] (t/bind! [:buffer b] (str n) (str "utkik-pick-" n)))
  (t/bind! [:buffer help-buf] "q" "utkik-quit")
  (t/bind! [:normal] "SPC i" "utkik-inbox" "Utkik inbox")
  (t/bind! [:normal] "SPC o u" "utkik-inbox" "Utkik inbox"))

(defn init! []
  (bind-keys!)
  (t/add-hook! :pair-closed ::panes (fn [owner] (when (and (= :utkik owner) (frontend?)) (t/ex! "qa!"))))
  (t/add-hook! :after-command ::panes after-command!)
  (t/add-hook! :startup ::env start-from-env!)
  (t/add-hook! :quit ::listener unlisten!)
  (control/view-source! :utkik views open-view!))

(t/module! :utkik "Utkik Super-Agent Desk: minimal 2-pane Conversation over Kaj-paired Overview (input via Cmd+i popup)." init!)
