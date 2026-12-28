(ns tern.mod.utkik
  "Static two-window Tern interface for the `utkik` Super-Agent Desk:
   - Top window (`*utkik desk*`): live overview (fleet status, policy, providers,
     external sensors, pinned open gates, missions) + Desk conversation, or
     drilled-in Mission detail view (`RET` on any mission, `q` back).
   - Bottom window (`*utkik write*`): permanent Tern Vim input buffer where full
     Vim editing works and `C-n` sends (in both Normal and Insert modes)."
  (:require [clojure.string :as str]
            [tern.api :as t :refer [defcommand]]
            [tern.control :as control]
            [tern.design :as design]
            [tern.doc :as doc]
            [tern.utkik.client :as client]
            [tern.utkik.view :as v]))

(def desk-buf "*utkik desk*")
(def input-buf "*utkik write*")
(def help-buf "*utkik help*")

(def input-style "status noeob glass cursor nocursorline echo")

(defonce config
  (atom {:input-rows 7}))

(defonce desk
  (atom {:state nil
         :view nil
         :mission nil
         :help? false
         :show-archived? false
         :show-sensors? true
         :filter nil
         :query nil
         :attachments []
         :scroll-bottom? false
         :last-desk-count 0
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

(defn- input-chrome! []
  (t/ex! (str "setlocal " input-style)))

(defn- buf-text [bname]
  (cond (current? bname) (tern.core/text 0 (tern.core/buf-len))
        (window-of bname) (in-window (window-of bname) #(tern.core/text 0 (tern.core/buf-len)))))

(defn- cursor-line [bname]
  (if (current? bname)
    (first (tern.core/line-col))
    (if-let [w (window-of bname)] (in-window w #(first (tern.core/line-col))) 0)))

(defn- top-window []
  (or (window-of (if (:help? @desk) help-buf desk-buf))
      (window-of desk-buf)
      (first (sort-by :y (remove #(= (handle-of input-buf) (:buffer %)) (tern.core/windows))))))

(defn- laid-out? []
  (let [top (top-window)
        bot (window-of input-buf)]
    (and top bot
         (< (:y top) (:y bot))
         (= [(:x top) (:w top)] [(:x bot) (:w bot)])
         (= 2 (count (tern.core/windows))))))

(defn- ensure-input-buf! []
  (if-let [h (handle-of input-buf)]
    (tern.core/show-buffer! h)
    (tern.core/scratch! input-buf ""))
  (tern.core/readonly! false)
  (tern.core/set-lang! "markdown")
  (input-chrome!))

(defn- clear-input-buf! []
  (let [do-clear #(do (tern.core/scratch! input-buf "")
                      (tern.core/readonly! false)
                      (tern.core/set-lang! "markdown")
                      (input-chrome!)
                      (tern.core/set-cursor! 0))]
    (cond (current? input-buf) (do-clear)
          (window-of input-buf) (in-window (window-of input-buf) do-clear)
          :else nil)))

(defn- restore-input-buf! [text]
  (when (and (not (str/blank? text)) (str/blank? (str (buf-text input-buf))))
    (when-let [h (handle-of input-buf)]
      (tern.core/set-text! h text))))

(defn- show-top!
  [bname text & {:as opts}]
  (tern.core/replace-view! bname text (merge {:lang "org" :glass true :cursor false :cursorline true :wrap true} opts))
  (when-let [w (window-of bname)]
    (in-window w #(t/ex! "setlocal status echo"))))

(defn- badge! []
  (let [{:keys [state mission filter query attachments error]} @desk
        c (:counts state)
        ny (:needs-you c 0)
        st (:stuck c 0)
        wk (:working c 0)
        mode (some-> (get-in state [:policy :accept-mode]) name)
        target (if mission (str "→ " mission " (C-n steers)") "→ desk (C-n sends)")]
    (tern.core/status!
     (str "utkik " target
          (when (pos? ny) (str "  ● " ny))
          (when (pos? st) (str "  ✖ " st))
          (when (pos? wk) (str "  ◐ " wk))
          (when mode (str "  [" mode "]"))
          (when filter (str "  [" (name filter) "]"))
          (when-not (str/blank? (str query)) (str "  /" query "/"))
          (when (seq attachments) (str "  📎" (count attachments)))
          (when error "  [disconnected]")))))

(defn draw-top!
  [& {:keys [reset-top?]}]
  (let [{:keys [state mission help? show-archived? show-sensors? filter query scroll-bottom? last-desk-count] :as st} @desk]
    (badge!)
    (when-not help?
      (let [rendered (if mission
                       (v/mission-view state mission {:now-ms (System/currentTimeMillis)})
                       (v/desk-view state {:now-ms (System/currentTimeMillis)
                                           :show-archived? show-archived?
                                           :show-sensors? show-sensors?
                                           :filter-provider filter
                                           :query query}))
            n-lines (max 1 (count (:lines rendered)))
            old-n (max 1 (count (get-in st [:view :lines])))
            prev-line (if (or (window-of desk-buf) (current? desk-buf)) (cursor-line desk-buf) 0)
            desk-cnt (count (:desk state))
            new-msg? (and (nil? mission) (> desk-cnt last-desk-count))
            near-bottom? (and (nil? mission) (>= prev-line (max 0 (- old-n 4))))
            target-line (cond
                          reset-top? (or (when mission (v/first-action-line rendered)) 0)
                          (and (nil? mission) (or scroll-bottom? (and new-msg? near-bottom?))) (max 0 (- n-lines 2))
                          :else (min prev-line (dec n-lines)))]
        (swap! desk assoc
               :view rendered
               :scroll-bottom? false
               :last-desk-count desk-cnt)
        (show-top! desk-buf (:text rendered)
                   :doc (:doc rendered)
                   :cursor-line target-line
                   :reset-top? (boolean reset-top?))))))

(defn- lay-out!
  "Ensures the permanent static two-window layout:
   top = `*utkik desk*` (or `*utkik help*`), bottom = `*utkik write*` (Vim input)."
  []
  (when-not (handle-of desk-buf)
    (show-top! desk-buf "Connecting to utkik…"))
  (let [top-name (if (:help? @desk) help-buf desk-buf)
        top-h (or (handle-of top-name) (handle-of desk-buf))]
    (if (laid-out?)
      (when (not= top-h (:buffer (top-window)))
        (in-window (top-window) #(tern.core/show-buffer! top-h)))
      (do
        (t/ex! "only")
        (tern.core/show-buffer! top-h)
        (t/ex! "setlocal status echo")
        (tern.core/split-below! (:input-rows @config))
        (ensure-input-buf!)))))

(defn- focus! [where]
  (case where
    :input (when-let [w (window-of input-buf)] (tern.core/select-window! (:index w)))
    :top (when-let [w (top-window)] (tern.core/select-window! (:index w)))
    nil))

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
        (swap! desk assoc :state st :loaded? true :error nil)
        (draw-top!)))))

(defn refresh! []
  (async! #(client/state!)
          (fn [st] (apply-state! st))
          (fn [e]
            (swap! desk assoc :error (or (ex-message e) (str e)))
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
                                   (badge!))))))))

;; ---------------------------------------------------------------------------
;; Cursor target resolution
;; ---------------------------------------------------------------------------

(defn- target-here []
  (let [l (cursor-line desk-buf)]
    (get-in @desk [:view :targets l])))

(defn- mission-here []
  (or (:mission @desk)
      (let [t (target-here)]
        (or (:id t) (:mission-id t)))
      (first (keep #(when (v/gate-open? %) (:id %)) (:missions (:state @desk))))
      (:id (first (remove :archived (:missions (:state @desk)))))))

(defn- open-gate-mission-here []
  (let [st (:state @desk)
        t (target-here)
        cand (or (:mission @desk) (:mission-id t) (:id t))]
    (or (when-let [m (v/mission-by-id st cand)]
          (when (v/gate-open? m) m))
        (first (filter #(and (not (:archived %)) (v/gate-open? %)) (:missions st))))))

(defn- one-line-summary [s]
  (let [s (str/trim (str/replace (str s) #"\s+" " "))]
    (if (> (count s) 120) (str (subs s 0 119) "…") s)))

;; ---------------------------------------------------------------------------
;; Commands
;; ---------------------------------------------------------------------------

(defcommand utkik-inbox "Open the static two-window Utkik Super-Agent Desk (SPC i / SPC o u)." []
  (lay-out!)
  (draw-top! :reset-top? (not (:loaded? @desk)))
  (focus! :input)
  (listen!)
  (refresh!))

(defcommand utkik-refresh "Refresh Super-Agent Desk state from utkik serve (g r)." []
  (t/message "refreshing utkik…")
  (refresh!))

(defcommand utkik-focus-input "Jump to bottom Vim input window in Insert mode (i)." []
  (lay-out!)
  (focus! :input)
  (tern.core/set-cursor! (tern.core/buf-len))
  (when-not (= :insert (tern.core/mode)) (t/keys! "A")))

(defcommand utkik-other-pane "Switch focus between top overview/conversation and bottom Vim input (o / M-o)." []
  (when (= :insert (tern.core/mode)) (t/keys! "<Esc>"))
  (if (current? input-buf)
    (focus! :top)
    (focus! :input)))

(defn- scroll-top! [delta]
  (when-let [w (top-window)]
    (tern.core/scroll-window! (:index w) delta)))

(defcommand utkik-page-down "Scroll the top overview/conversation pane down without leaving input (M-j)." []
  (scroll-top! 6))

(defcommand utkik-page-up "Scroll the top overview/conversation pane up without leaving input (M-k)." []
  (scroll-top! -6))

(defcommand utkik-send "Send the bottom Vim input buffer to Desk or the focused Mission (C-n)." []
  (let [typed (str/trim (str (buf-text input-buf)))
        {:keys [mission attachments]} @desk
        full-text (if (seq attachments)
                    (str/join "\n" (cons typed (into ["" "Attached files:"] attachments)))
                    typed)]
    (if (str/blank? full-text)
      (t/message "write something first (C-n sends)")
      (let [desk-override? (or (str/starts-with? typed "/") (str/starts-with? (str/lower-case typed) "desk:"))
            steer-mid (when (and mission (not desk-override?)) mission)
            send-text (if (and mission (str/starts-with? (str/lower-case typed) "desk:"))
                        (str/trim (subs full-text 5))
                        full-text)]
        (clear-input-buf!)
        (swap! desk assoc :attachments [] :scroll-bottom? (nil? steer-mid))
        (badge!)
        (t/message (if steer-mid (str "steering " steer-mid "…") "sending to utkik…"))
        (async! #(if steer-mid
                   (client/signal! {:type :mission/steer
                                    :source :tern
                                    :subject steer-mid
                                    :data {:text send-text}})
                   (client/desk! send-text {:source "tern"}))
                (fn [resp]
                  (when-let [st (:state resp)] (apply-state! st))
                  (t/message (one-line-summary (or (:reply resp)
                                                   (if steer-mid (str "steered " steer-mid) "sent")))))
                (fn [_]
                  (restore-input-buf! typed)
                  (swap! desk assoc :attachments attachments)
                  (badge!)))))))

(defcommand utkik-input-clear "Clear the bottom Vim input buffer and attachments (C-c C-l)." []
  (clear-input-buf!)
  (swap! desk assoc :attachments [])
  (badge!)
  (t/message "input cleared"))

(defcommand utkik-input-attach "Attach a file path to the next message sent from bottom input (C-c C-a)." []
  (when-let [typed (some-> (t/read-line* "Attach file: ") str/trim not-empty)]
    (let [path (str/replace-first typed #"^~(?=/)" (System/getProperty "user.home"))
          path (if (str/starts-with? path "/") path (str (System/getProperty "user.dir") "/" path))]
      (if-not (.isFile (java.io.File. path))
        (t/message (str "no file: " path))
        (do (swap! desk update :attachments #(vec (distinct (conj (vec %) path))))
            (badge!)
            (t/message (str "attached " (last (str/split path #"/")) " (C-n sends)")))))))

(defn open-mission! [mid]
  (when mid
    (swap! desk assoc :mission (str mid) :help? false)
    (lay-out!)
    (draw-top! :reset-top? true)))

(defn return-to-desk! []
  (swap! desk assoc :mission nil :help? false)
  (lay-out!)
  (draw-top! :reset-top? true))

(defn- approve-gate! [m & [option-label]]
  (let [mid (:id m)
        ver (get-in m [:gate :version] 1)
        note (or option-label "")]
    (t/message (str "approving " mid "…"))
    (async! #(client/signal! {:type :gate/resolve
                              :source :tern
                              :subject mid
                              :data {:action "approve" :expected-version ver :text note}})
            (fn [resp]
              (when-let [st (:state resp)] (apply-state! st))
              (t/message (one-line-summary (or (:reply resp) (str "approved " mid))))))))

(defn- dismiss-gate! [m]
  (let [mid (:id m)
        ver (get-in m [:gate :version] 1)]
    (t/message (str "dismissing gate on " mid "…"))
    (async! #(client/signal! {:type :gate/resolve
                              :source :tern
                              :subject mid
                              :data {:action "dismiss" :expected-version ver :text "Dismissed from Tern"}})
            (fn [resp]
              (when-let [st (:state resp)] (apply-state! st))
              (t/message (one-line-summary (or (:reply resp) (str "dismissed " mid))))))))

(defcommand utkik-ret "Open the mission under cursor, pick a gate option, or toggle a section (RET)." []
  (let [t (target-here)]
    (case (:kind t)
      :mission (open-mission! (:id t))
      :gate (open-mission! (:mission-id t))
      :option (when-let [m (v/mission-by-id (:state @desk) (:mission-id t))]
                (if (v/gate-open? m)
                  (approve-gate! m (:label t))
                  (open-mission! (:mission-id t))))
      :archived-toggle (do (swap! desk update :show-archived? not) (draw-top!))
      :sensors-toggle (do (swap! desk update :show-sensors? not) (draw-top!))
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

(defn- pick-number! [n]
  (let [m (open-gate-mission-here)
        opts (when m (vec (get-in m [:gate :options])))]
    (cond
      (and m (<= 1 n (count opts)))
      (let [opt (nth opts (dec n))
            lbl (if (map? opt) (or (:label opt) (:text opt) (str opt)) (str opt))]
        (approve-gate! m lbl))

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

(defcommand utkik-sync "Sync external agy/varv fleet sensors (S)." []
  (t/message "syncing external fleet sensors…")
  (async! #(client/desk! "sync fleet" {:source "tern"})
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

(defcommand utkik-filter "Cycle provider filter on Missions (f)." []
  (let [nxt (v/next-filter (:filter @desk))]
    (swap! desk assoc :filter nxt)
    (draw-top!)
    (t/message (if nxt (str "filter: " (name nxt)) "filter: all providers"))))

(defcommand utkik-search "Filter Missions by text (blank clears) (F)." []
  (let [q (some-> (t/read-line* "Filter missions (blank clears): ") str/trim)]
    (swap! desk assoc :query (when-not (str/blank? q) q))
    (draw-top!)))

(defn- jump-action! [dir]
  (let [targets (get-in @desk [:view :targets])
        lines (sort (keep (fn [[l t]] (when (#{:mission :gate :option} (:kind t)) l)) targets))
        cur (cursor-line desk-buf)]
    (when (seq lines)
      (let [nxt (if (pos? dir)
                  (or (first (filter #(> % cur) lines)) (first lines))
                  (or (last (filter #(< % cur) lines)) (last lines)))]
        (when-let [w (window-of desk-buf)]
          (in-window w #(tern.core/set-cursor! (tern.core/pos nxt 0))))))))

(defcommand utkik-next-item "Jump to next gate or mission row (n)." [] (jump-action! 1))
(defcommand utkik-prev-item "Jump to previous gate or mission row (p)." [] (jump-action! -1))

(defcommand utkik-back "Return from Mission Detail or Help to the main Desk view (0 / BS)." []
  (return-to-desk!))

(defn- standalone? []
  (some? (not-empty (System/getenv "TERN_UTKIK"))))

(defcommand utkik-quit "Return to Desk from Mission/Help, or quit Utkik (q)." []
  (cond
    (:help? @desk) (do (swap! desk assoc :help? false) (lay-out!) (draw-top!))
    (:mission @desk) (return-to-desk!)
    (standalone?) (t/ex! (if (some #(and (:dirty %) (not (:scratch %))) (tern.core/buffers)) "qa" "qa!"))
    :else (do (unlisten!)
              (swap! desk assoc :mission nil :help? false :loaded? false)
              (doseq [b [desk-buf input-buf help-buf]]
                (when-let [h (handle-of b)] (tern.core/kill-buffer! h)))
              (t/ex! "only")
              (tern.core/status! ""))))

(def desk-keys
  [["RET" "utkik-ret"]
   ["i" "utkik-focus-input"]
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

(def input-keys
  [["C-n" "utkik-send"]
   ["M-j" "utkik-page-down"]
   ["M-k" "utkik-page-up"]
   ["M-o" "utkik-other-pane"]
   ["C-c C-l" "utkik-input-clear"]
   ["C-c C-a" "utkik-input-attach"]])

(defcommand utkik-help "Show Utkik Super-Agent Desk keybindings (g ?)." []
  (let [lines (concat ["* [utkik] Super-Agent Desk Keys  q closes"
                       ""
                       "** Top Window (*utkik desk*)"
                       "  RET       Open mission / pick gate option / toggle section"
                       "  i         Focus bottom Vim input in Insert mode"
                       "  o / TAB   Switch between top overview and bottom Vim input"
                       "  A / D     Approve / dismiss open gate"
                       "  1-9       Pick gate option N (or open mission M<N>)"
                       "  x / R     Cancel mission / retry stuck"
                       "  S         Sync external agy/varv fleet sensors"
                       "  f / F     Cycle provider filter / search missions"
                       "  n / p     Next / previous gate or mission"
                       "  g m       Cycle inferred accept-mode (off/observe/auto)"
                       "  g r       Manual refresh"
                       "  0 / q     Back to Desk (or quit on Desk)"
                       ""
                       "** Bottom Window (*utkik write* — full Vim bindings)"
                       "  C-n       Send message to Desk (or steer focused Mission) [Normal & Insert]"
                       "  M-j / M-k Scroll top overview/conversation pane without leaving input"
                       "  M-o       Switch focus to top window [Normal & Insert]"
                       "  C-c C-a   Attach file path to draft"
                       "  C-c C-l   Clear input draft"])
        text (str/join "\n" lines)]
    (swap! desk assoc :help? true)
    (show-top! help-buf text :doc (doc/org-blocks lines) :cursor-line 0 :reset-top? true)
    (lay-out!)
    (focus! :top)))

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

(defn frontend? [] (boolean (or (standalone?) @listener)))

(defn views [] (when (frontend?) [{:id "inbox" :title "Utkik Super-Agent Desk"}]))

(defn bind-keys! []
  (doseq [[k c] desk-keys] (t/bind! [:buffer desk-buf] k c))
  (doseq [n (range 1 10)] (t/bind! [:buffer desk-buf] (str n) (str "utkik-pick-" n)))
  (doseq [[k c] input-keys] (t/bind! [:buffer input-buf] k c))
  (t/bind! {:buffer input-buf :mode :normal} "S-TAB" "utkik-other-pane")
  (t/bind! [:buffer help-buf] "q" "utkik-quit")
  (t/bind! [:normal] "SPC i" "utkik-inbox" "Utkik inbox")
  (t/bind! [:normal] "SPC o u" "utkik-inbox" "Utkik inbox"))

(defn init! []
  (bind-keys!)
  (t/add-hook! :startup ::env start-from-env!)
  (t/add-hook! :quit ::listener unlisten!)
  (control/view-source! :utkik views open-view!))

(t/module! :utkik "Utkik Super-Agent Desk: static two-window overview, conversation, and Vim C-n input." init!)
