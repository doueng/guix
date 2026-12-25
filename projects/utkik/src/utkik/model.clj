(ns utkik.model
  "utkik's domain. The state is `fold` over the events and nothing else.
  `decide` turns one command into events or refuses it, and `full-view`
  and `sections` derive what a surface shows. utkik.core, the compiled Malm
  core, decides every bucket, status glyph, attention rank, unread, snooze-due
  and owner card transition, so this namespace never re-derives them."
  (:require [clojure.string :as str]
            [utkik.core :as core]
            [utkik.jev :as jev]
            [utkik.policy :as policy])
  (:import [java.time Instant LocalDate LocalTime ZoneId ZonedDateTime DayOfWeek]
           [java.time.temporal TemporalAdjusters]))

(def empty-state {:threads {} :cards {} :messages {} :tickets {} :assignments {} :triggers {} :usage [] :last-seq 0})

(declare budget-status open-ticket?)

(def thread-fields
  [:id :source :external-id :handle :title :preview :project :jump :work-state :trouble
   :updated-at :created-at :milestone-seq :read-seq :snoozed-until :archived-at :draft :meta
   :final :final-from])

(def connector-fields
  "The thread fields a connector owns; utkik owns the rest."
  [:handle :title :preview :project :jump :work-state :trouble :updated-at :meta :final :final-from])

(def card-fields
  [:id :thread :short-id :kind :state :version :text :options :recommended :details :evidence
   :severity :why :due :due-at :blocking :stale-meta :seq :draft :dismissed-at])

(def card-content
  "The card fields a connector sets; a change to any of them bumps :version."
  [:kind :text :options :recommended :details :evidence :severity :why :due :due-at :blocking :stale-meta])

(defn refuse!
  "Throws the refusal ERROR (a keyword) with MESSAGE; the server answers
  {:error ERROR :message MESSAGE}."
  ([error message] (refuse! error message {}))
  ([error message data] (throw (ex-info message (assoc data :error error)))))

;; ---------------------------------------------------------------- fold

(defn fold
  "STATE after event E. An event's :data may carry :thread-fields (merged into
  its thread), :card (the card's whole new value), :message (appended),
  :ticket, :assignment, :trigger, :accept-mode (the owner's, over the policy
  file's), and the flags :milestone, :archive and :read, which stamp the thread
  with the event's own seq."
  [state {:keys [seq thread data]}]
  (let [{:keys [thread-fields card message milestone archive read ticket assignment trigger usage accept-mode]} data]
    (cond-> (assoc state :last-seq seq)
      thread-fields (update-in [:threads thread] merge thread-fields)
      message (update-in [:messages thread] (fnil conj []) (assoc message :seq seq))
      card (assoc-in [:cards (:id card)] (assoc card :seq seq))
      ticket (assoc-in [:tickets (:id ticket)] (assoc ticket :seq seq))
      assignment (assoc-in [:assignments (:id assignment)] (assoc assignment :seq seq))
      trigger (assoc-in [:triggers (:id trigger)] (assoc trigger :seq seq))
      usage (update :usage (fn [xs] (let [v (conj (or xs []) (assoc usage :seq seq))]
                                      (if (> (count v) 2000) (subvec v (- (count v) 2000)) v))))
      accept-mode (assoc :accept-mode accept-mode)
      milestone (assoc-in [:threads thread :milestone-seq] seq)
      archive (assoc-in [:threads thread :archived-at] seq)
      read (assoc-in [:threads thread :read-seq] seq))))

;; ---------------------------------------------------------------- time

(defn iso [now-ms] (str (Instant/ofEpochMilli now-ms)))

(def ^:private morning (LocalTime/of 9 0))

(defn- at-morning ^long [^LocalDate d ^ZoneId zone]
  (.toEpochMilli (.toInstant (ZonedDateTime/of d morning zone))))

(defn parse-until
  "Epoch ms for a snooze or defer deadline: epoch ms (a number or digits),
  `tomorrow`, `next week` (Monday), or YYYY-MM-DD, the last three at 09:00 in
  ZONE. Refuses anything else with :invalid."
  ([when-arg now-ms] (parse-until when-arg now-ms (ZoneId/systemDefault)))
  ([when-arg now-ms ^ZoneId zone]
   (let [today (.toLocalDate (ZonedDateTime/ofInstant (Instant/ofEpochMilli now-ms) zone))
         s (when (or (string? when-arg) (keyword? when-arg)) (str/lower-case (str/trim (name when-arg))))]
     (cond
       (integer? when-arg) (long when-arg)
       (nil? s) (refuse! :invalid "a deadline is needed: tomorrow, next week, YYYY-MM-DD or epoch ms")
       (re-matches #"\d{10,}" s) (parse-long s)
       (= s "tomorrow") (at-morning (.plusDays today 1) zone)
       (#{"next week" "next-week" "nextweek"} s)
       (at-morning (.with today (TemporalAdjusters/next DayOfWeek/MONDAY)) zone)
       (re-matches #"\d{4}-\d{2}-\d{2}" s)
       (try (at-morning (LocalDate/parse s) zone)
            (catch Exception _ (refuse! :invalid (str "not a date: " s))))
       :else (refuse! :invalid (str "not a deadline: " when-arg "; use tomorrow, next week, YYYY-MM-DD or epoch ms"))))))

;; ---------------------------------------------------------------- lookup

(defn thread-id
  "The canonical id of a thread: source:external-id."
  [source external-id]
  (str (name source) ":" external-id))

(defn resolve-thread
  "The id of the thread REF names, a canonical id or a handle that matches
  exactly one thread. Refuses :not-found or :ambiguous."
  [state ref]
  (let [ref (some-> ref str)
        threads (:threads state)]
    (cond
      (str/blank? ref) (refuse! :invalid "a thread is needed")
      (contains? threads ref) ref
      :else (let [hits (sort (keep (fn [[id t]] (when (or (= ref (:handle t)) (= ref (:external-id t))) id)) threads))]
              (case (count hits)
                0 (refuse! :not-found (str "no thread " ref))
                1 (first hits)
                (refuse! :ambiguous (str ref " names " (str/join ", " hits) "; use the full id")
                         {:candidates (vec hits)}))))))

(defn- card-order [c] [(or (some-> (:short-id c) str parse-long) Long/MAX_VALUE) (str (:short-id c))])

(defn thread-cards
  "Thread TID's cards in short-id order."
  [state tid]
  (->> (vals (:cards state)) (filter #(= tid (:thread %))) (sort-by card-order) vec))

(def ^:private takes-dismiss?
  "Memoized, since every read asks it of every card: the core's answer to a
  current, confirmed dismiss depends on the state and kind alone."
  (memoize (fn [state kind]
             (contains? (core/step-card {:state state :kind kind :action :dismiss
                                         :expected-ver 0 :current-ver 0 :owner-confirmed true})
                        :ok))))

(defn live?
  "Whether CARD still takes owner actions. Every kind takes :dismiss in
  exactly its live states, so utkik.core's answer to a dismiss is the test."
  [{:keys [state kind]}]
  (takes-dismiss? state kind))

(defn- card-ref [tid ref]
  (let [ref (str ref)]
    (if (str/includes? ref "/") ref (str tid "/" ref))))

(defn- pick-card
  "The card of thread TID that REF names, or when REF is nil the only card
  (PRED) fits. Refuses :not-found or :ambiguous."
  [state tid ref pred what]
  (if (some? ref)
    (or (get-in state [:cards (card-ref tid ref)])
        (refuse! :not-found (str "no card " ref " on " tid)))
    (let [hits (filter pred (thread-cards state tid))]
      (case (count hits)
        0 (refuse! :not-found (str "no " what " card on " tid))
        1 (first hits)
        (refuse! :ambiguous (str tid " has " (count hits) " " what " cards: "
                                 (str/join ", " (map :short-id hits)) "; name one"))))))

;; ---------------------------------------------------------------- view

(def bucket-titles
  {:needs-decision "Needs you" :stuck "Stuck" :working "Working" :waiting-external "Waiting on others"
   :unread "Unread" :quiet "Quiet" :snoozed "Snoozed" :archived "Archived"})

(defn- blocking? [card] (if (some? (:blocking card)) (boolean (:blocking card)) (not= :triage (:kind card))))

(defn- open-blocking?
  "A live choice, approval or draft card that blocks: the owner owes a decision."
  [card]
  (and (not= :triage (:kind card)) (blocking? card) (live? card)))

(defn- due-triage?
  "A live high or medium triage card whose :due-at, if any, has come."
  [now-ms card]
  (and (= :triage (:kind card))
       (contains? #{:high :medium nil} (some-> (:severity card) keyword))
       (live? card)
       (or (nil? (:due-at card)) (core/snooze-due? (:due-at card) now-ms))))

(defn- asks-owner? [now-ms card] (or (open-blocking? card) (due-triage? now-ms card)))

(defn- view-threads
  "Each [thread cards] of PAIRS as a surface shows it: the thread's fields,
  :bucket :status :rank :unread from utkik.core, :badge, and its live :cards."
  [now-ms pairs]
  (let [rows (mapv (fn [[t cards]]
                     (let [live (filterv live? cards)]
                       {:t t :live live
                        :ob (count (filter open-blocking? live))
                        :dt (count (filter #(due-triage? now-ms %) live))
                        :sent (some #(= :dispatched (:state %)) cards)}))
                   pairs)]
    (mapv (fn [{:keys [t live ob dt]} classes]
            (merge t classes {:badge (+ ob dt) :cards live}))
          rows
          (core/classify-threads now-ms
                                 (for [{:keys [t ob dt sent]} rows]
                                   {:milestone-seq (:milestone-seq t 0) :read-seq (:read-seq t 0)
                                    :snoozed-until (:snoozed-until t) :archived (:archived-at t)
                                    :open-blocking ob :due-triage dt :has-trouble (some? (:trouble t))
                                    :work-state (:work-state t) :has-pending-sent sent})))))

(defn full-view
  "Thread TID whole: its view with every card, live or not, and its :messages."
  [state now-ms tid]
  (let [cards (thread-cards state tid)]
    (assoc (first (view-threads now-ms [[(get-in state [:threads tid]) cards]]))
           :cards cards
           :messages (get-in state [:messages tid] []))))

(defn views
  "Every thread's view with its live cards. They hold until an event is
  written or `views-until`."
  [state now-ms]
  (let [by-thread (group-by :thread (sort-by card-order (vals (:cards state))))]
    (view-threads now-ms (for [[tid t] (:threads state)] [t (vec (by-thread tid))]))))

(defn views-until
  "The first ms after NOW-MS at which a snooze or a card's :due-at runs out,
  which changes a view without an event; nil when none will."
  [state now-ms]
  (->> (concat (map :snoozed-until (vals (:threads state))) (map :due-at (vals (:cards state))))
       (filter #(and % (> % now-ms)))
       (reduce (fn [a b] (if a (min a b) b)) nil)))

(defn- by-attention
  "Higher rank first, then the most recently updated, then by id."
  [a b]
  (let [c (compare (:rank b) (:rank a))
        c (if (zero? c) (compare (str (:updated-at b)) (str (:updated-at a))) c)]
    (if (zero? c) (compare (:id a) (:id b)) c)))

(def row-fields
  "What a :sections row keeps of its thread's view: what a list shows. The
  :thread read has the rest, whose size grows with what agents write."
  [:id :source :external-id :handle :title :preview :project :jump :work-state :trouble :updated-at :created-at
   :bucket :status :rank :unread :badge :snoozed-until :archived-at :draft])

(def row-card-fields
  "What a :sections row keeps of each live card."
  [:id :short-id :kind :state :version :text :options :recommended :severity :why :due :due-at :blocking
   :stale-meta :draft])

(defn- row [{:keys [meta cards] :as view}]
  (let [tags (cond-> (select-keys meta [:ticket])
               (:agy meta) (assoc :agy (select-keys (:agy meta) [:owner :model :effort :mode :usage])))]
    (cond-> (assoc (select-keys view row-fields) :cards (mapv #(select-keys % row-card-fields) cards))
      (seq tags) (assoc :meta tags))))

(defn badge
  "How many open decisions VIEWS hold."
  [views]
  (reduce + 0 (map :badge views)))

(defn sections
  "The :sections read over VIEWS (views of STATE at NOW-MS): the threads
  grouped by bucket in utkik.core's order, highest rank first, then most
  recently updated. SOURCE keeps one source; archived threads only with
  INCLUDE-ARCHIVED. Each thread
  is a row (row-fields, row-card-fields), or its whole view with FULL, for a
  connector that compares what utkik has with its source. :badge counts open
  decisions across every source."
  ([state now-ms args] (sections (views state now-ms) args))
  ([views {:keys [source include-archived full]}]
   (let [source (some-> source keyword)
         shown (cond->> views source (filter #(= source (:source %))))
         order (into {} (map-indexed (fn [i b] [b i]) core/buckets))]
     {:badge (badge views)
      :sources (->> (group-by :source views)
                    (map (fn [[s vs]] {:source s :threads (count vs) :badge (badge vs)}))
                    (sort-by (comp name :source))
                    vec)
      :sections (->> shown
                     (remove #(and (= :archived (:bucket %)) (not include-archived)))
                     (group-by :bucket)
                     (sort-by (comp order key))
                     (mapv (fn [[b ts]]
                             {:bucket b
                              :title (bucket-titles b)
                              :threads (mapv (if full identity row) (sort by-attention ts))})))})))

;; ---------------------------------------------------------------- decide

(defn- event [kind tid data] {:kind kind :thread tid :data data})

(defn- fold-all
  "STATE after EVENTS, not yet written, numbered as the store will number them."
  [state events]
  (reduce fold state (map-indexed (fn [i e] (assoc e :seq (+ (:last-seq state) i 1))) events)))

(defn- first-line [s]
  (let [l (first (str/split-lines (str s)))]
    (if (> (count l) 160) (str (subs l 0 159) "…") l)))

(defn- kw [x] (when (some? x) (keyword (name x))))

(defn- check-enum [what allowed v]
  (when-not (some #{v} allowed)
    (refuse! :invalid (str "not a " what ": " (pr-str v)) {:allowed allowed}))
  v)

(defn- upsert-thread [state now-ms args]
  (let [[source ext] (if-let [id (:id args)]
                       (let [[_ s e] (re-matches #"([^:]+):(.+)" (str id))]
                         (when-not s (refuse! :invalid (str "not a thread id: " id)))
                         [s e])
                       [(:source args) (:external-id args)])
        source (kw source)
        ext (some-> ext str)
        _ (when (or (nil? source) (str/blank? ext))
            (refuse! :invalid "a thread needs :source and :external-id (or :id source:external-id)"))
        tid (thread-id source ext)
        old (get-in state [:threads tid])
        fields (cond-> (select-keys args connector-fields)
                 (contains? args :work-state) (update :work-state #(check-enum "work state" core/work-states (kw %))))
        fields (merge (when-not old
                        {:id tid :source source :external-id ext :handle ext :title ext :work-state :idle
                         :created-at (iso now-ms) :milestone-seq 0 :read-seq 0})
                      fields)
        changed (into {} (remove (fn [[k v]] (= v (get old k)))) fields)]
    {:tid tid
     :events (when (seq changed)
               [(event :thread-upserted tid {:thread-fields (merge {:updated-at (iso now-ms)} changed)
                                             :milestone (nil? old)})])}))

(defn- attachments-of
  "The :attachments of ARGS, absolute paths as strings, or nil when there are
  none."
  [{:keys [attachments]}]
  (when (some? attachments)
    (when-not (and (sequential? attachments) (every? #(and (string? %) (str/starts-with? % "/")) attachments))
      (refuse! :invalid ":attachments must be a list of absolute paths"))
    (not-empty (vec attachments))))

(defn- message-event [now-ms tid {:keys [text from milestone attachments]}]
  (when (str/blank? text) (refuse! :invalid "a message needs :text"))
  (event :message-appended tid {:message (cond-> {:from (or (kw from) :them) :text (str text) :at (iso now-ms)}
                                           attachments (assoc :attachments attachments))
                                :thread-fields {:preview (first-line text) :updated-at (iso now-ms)}
                                :milestone (if (some? milestone) (boolean milestone) (not= :owner (kw from)))}))

(defn- next-short-id [state tid]
  (str (inc (reduce max 0 (keep #(some-> (:short-id %) str parse-long) (thread-cards state tid))))))

(defn- upsert-card [state now-ms tid args]
  (let [short-id (or (some-> (:short-id args) str)
                     (some-> (:id args) str (str/split #"/") last)
                     (next-short-id state tid))
        id (str tid "/" short-id)
        old (get-in state [:cards id])
        content (cond-> (select-keys args card-content)
                  (contains? args :kind) (update :kind #(check-enum "card kind" core/card-kinds (kw %)))
                  (contains? args :severity) (update :severity kw)
                  (string? (:due-at args)) (update :due-at #(parse-until % now-ms)))
        state-arg (some->> (:state args) kw (check-enum "inbound card state" [:open :resolved :dismissed]))
        _ (when (and (not old) (not (:kind content))) (refuse! :invalid "a new card needs :kind"))
        merged (merge (or old {:id id :thread tid :short-id short-id :state :open :version 0})
                      content
                      (when state-arg {:state state-arg})
                      (when (= :open state-arg) {:draft nil}))
        changed (not= (dissoc merged :seq) (dissoc old :seq))
        card (update merged :version inc)]
    {:card id
     :events (when changed
               [(event :card-upserted tid {:card card
                                           :thread-fields {:updated-at (iso now-ms)}
                                           :milestone (or (nil? old) (and (= :open state-arg) (not= :open (:state old))))})])}))

(defn- step!
  "CARD's next state under owner ACTION, from utkik.core/step-card, or the
  core's refusal. The owner's command is the confirmation; EXPECTED is the
  version the owner decided on."
  [card action expected]
  (let [r (core/step-card {:state (:state card) :kind (:kind card) :action action
                           :expected-ver (long (or expected (:version card)))
                           :current-ver (:version card) :owner-confirmed true})]
    (when-let [e (:error r)]
      (refuse! e (str (:id card) " refuses " (name action) ": " (name e))
               {:card (:id card) :version (:version card) :state (:state card)}))
    (:ok r)))

(def dismiss-quiet-ms
  "How long an anomaly the owner dismissed stays out of sight when it fires
  again. Its source may not report it again for days, so the firing is kept
  as a deferred card rather than dropped."
  86400000)

(defn- stepped [card action next-state extra]
  (-> card (merge extra) (assoc :state next-state) (update :version inc)))

(defn- card-result [card] (select-keys card [:id :thread :short-id :state :version]))

(defn- option-of
  "[n label] of OPTION (1-based, or :recommended / \".\") among CARD's options."
  [card option]
  (let [opts (vec (:options card))
        label-of #(let [o (nth opts (dec %))] (if (map? o) (or (:label o) (:text o) (pr-str o)) (str o)))
        n (cond
            (#{:recommended "." "recommended"} (if (keyword? option) option (str option)))
            (let [r (:recommended card)]
              (cond (integer? r) r
                    (some? r) (some (fn [i] (when (= (str r) (label-of i)) i)) (range 1 (inc (count opts))))
                    :else (refuse! :invalid (str (:id card) " recommends nothing"))))
            (integer? option) option
            :else (parse-long (str option)))]
    (when-not (and n (<= 1 n (count opts)))
      (refuse! :invalid (str (:id card) " has " (count opts) " options, not " (pr-str option))))
    [n (label-of n)]))

(defn- owner-message [now-ms tid text & [attachments]]
  (message-event now-ms tid {:text text :from :owner :milestone false :attachments attachments}))

(defn- card-event [now-ms action card]
  (event :card-stepped (:thread card) {:action action :card card :thread-fields {:updated-at (iso now-ms)}}))

(defn- decision [action tid card & {:as more}]
  (merge {:action action :thread tid} (when card {:card card}) more))

(declare decide decide-approve-design roll-up next-ticket-id ticket-thread-id step-ticket! check-dispatch! make-assignment)

(defn- open-count
  "How many decisions thread TID still asks of the owner after EVENTS."
  [state now-ms tid events]
  (let [cards (thread-cards (fold-all state events) tid)]
    (count (filter #(asks-owner? now-ms %) cards))))

(defn- dismiss-cards
  "CARDS of thread TID dismissed by the owner: {:events :outbound}. MORE goes
  into each decision."
  [now-ms tid cards & {:as more}]
  (let [done (for [c cards] (stepped c :dismiss (step! c :dismiss nil) {:dismissed-at now-ms}))]
    {:events (mapv #(card-event now-ms :dismiss %) done)
     :outbound (mapv #(merge (decision :dismiss tid %) more) done)}))

(defn- alert?
  "Whether thread T with CARDS is an anomaly that a trigger observed. Nobody
  works on it or waits for its answer."
  [t cards]
  (or (= :obs (:source t)) (boolean (some #(get-in % [:stale-meta :trigger]) cards))))

(defn- put-away
  "The owner's archive of thread TID. An alert's cards are dismissed with it.
  Any other thread's open decisions are dismissed only with DISMISS, and
  until then keep it under Needs you; :open in the result counts them."
  [state now-ms tid dismiss]
  (let [all (thread-cards state tid)
        cards (cond (alert? (get-in state [:threads tid]) all) (filter live? all)
                    dismiss (filter #(asks-owner? now-ms %) all))
        {:keys [events outbound]} (dismiss-cards now-ms tid cards :archiving true)
        events (conj events (event :archived tid {:archive true}))]
    {:events events
     :result {:thread tid :dismissed (count cards) :open (open-count state now-ms tid events)}
     :outbound (conj outbound (decision :archive tid nil))}))

(defn- owner-command [state now-ms command args]
  (let [tid (when-not (#{:read! :register-view! :new-thread!} command) (resolve-thread state (:thread args)))
        accepts (fn [action] #(contains? (core/step-card {:state (:state %) :kind (:kind %) :action action
                                                          :expected-ver (:version %) :current-ver (:version %)
                                                          :owner-confirmed true})
                                         :ok))
        t (get-in state [:threads tid])]
    (case command
      :pick!
      (let [card (pick-card state tid (:card args) (accepts :pick) "choice")
            s (step! card :pick nil)
            [n label] (option-of card (or (:option args) (refuse! :invalid "pick needs :option")))
            card (stepped card :pick s {})
            card (assoc card :draft {:option n :label label :version (:version card)})]
        {:events [(card-event now-ms :pick card)] :result (card-result card)})

      :answer!
      (let [text (:text args)
            _ (when (str/blank? text) (refuse! :invalid "answer needs :text"))
            card (if (some? (:card args))
                   (pick-card state tid (:card args) any? "")
                   (first (filter (accepts :edit-draft) (thread-cards state tid))))]
        (if card
          (let [s (step! card :edit-draft nil)
                card (stepped card :edit-draft s {})
                card (assoc card :draft {:text text :version (:version card)})]
            {:events [(card-event now-ms :edit-draft card)] :result (card-result card)})
          {:events [(event :draft-set tid {:thread-fields {:draft {:text text}}})]
           :result {:thread tid :draft {:text text}}}))

      :discard-draft!
      (let [card (if (some? (:card args))
                   (pick-card state tid (:card args) any? "")
                   (first (filter :draft (filter live? (thread-cards state tid)))))]
        (cond
          card (do (step! card :edit-draft nil)
                   (let [card (-> card (assoc :state :open :draft nil) (update :version inc))]
                     {:events [(card-event now-ms :discard-draft card)] :result (card-result card)}))
          (:draft t) {:events [(event :draft-discarded tid {:thread-fields {:draft nil}})] :result {:thread tid}}
          :else (refuse! :not-found (str tid " has no draft"))))

      :send!
      (let [files (attachments-of args)
            drafted (filter #(and (= :drafted (:state %)) (:draft %)) (thread-cards state tid))
            card (cond (some? (:card args)) (pick-card state tid (:card args) any? "")
                       (seq drafted) (pick-card state tid nil #(some #{%} drafted) "drafted")
                       (:draft t) nil
                       :else (pick-card state tid nil live? "live"))]
        (if card
          (let [s (step! card :send (or (:version args) (get-in card [:draft :version])))
                {:keys [draft]} card
                _ (when-not draft (refuse! :no-draft (str (:id card) " has no answer to send; pick or answer first")))
                card (stepped card :send s {})
                text (or (:text draft) (str (:option draft) ". " (:label draft)))]
            {:events [(card-event now-ms :send card) (owner-message now-ms tid text files)]
             :result (card-result card)
             :outbound (merge (decision :send tid card :draft draft :text text) (when files {:attachments files}))})
          (let [text (get-in t [:draft :text])]
            {:events [(owner-message now-ms tid text files)
                      (event :draft-sent tid {:thread-fields {:draft nil}})]
             :result {:thread tid}
             :outbound (merge (decision :send tid nil :text text) (when files {:attachments files}))})))

      :approve!
      (let [card (pick-card state tid (:card args) #(and (= :approval (:kind %)) (live? %)) "approval")
            s (step! card :approve (:version args))
            card (stepped card :approve s {})
            base-evs [(card-event now-ms :approve card) (owner-message now-ms tid (str "Approved " (:short-id card)))]]
        (if (= :design-approval (get-in card [:stale-meta :utkik-role]))
          (let [st1 (fold-all state base-evs)
                app (decide-approve-design st1 now-ms {:ticket (get-in card [:stale-meta :ticket])
                                                       :spec-sha (get-in card [:stale-meta :spec-sha])
                                                       :policy (:policy args)})]
            {:events (vec (concat base-evs (:events app)))
             :result (merge (card-result card) (:result app))
             :outbound (:outbound app)})
          {:events base-evs
           :result (card-result card)
           :outbound (decision :approve tid card)}))

      :triage!
      (let [d (kw (:decision args))
            action (get {:accept :accept :defer :defer :dismiss :dismiss} d)
            _ (when-not action (refuse! :invalid (str "triage takes accept, defer or dismiss, not " (pr-str (:decision args)))))
            card (pick-card state tid (:card args) #(and (= :triage (:kind %)) (live? %)) "triage")
            due (when (= :defer action) (parse-until (or (:until args) "tomorrow") now-ms))
            s (step! card action (:version args))
            card (stepped card action s (case action :defer {:due-at due} :dismiss {:dismissed-at now-ms} nil))
            obs-trig (get-in card [:stale-meta :trigger])]
        (if (and (= :accept action) obs-trig)
          (let [pol (or (:policy args) (policy/load-policy))
                budget (budget-status state pol now-ms)
                rule-id (first (get-in card [:stale-meta :matched-rules]))
                rule (when rule-id (policy/rule-by-id pol rule-id))
                project (or (:project t) (:project rule) "guix")
                tier (or (:tier rule) :small-project)
                vopts (policy/varv-dispatch-opts pol tier {:workflow (or (:workflow rule) :investigation)
                                                           :model (:model rule)} budget)
                wf (:workflow vopts)
                uid (next-ticket-id state)
                utid (ticket-thread-id uid)
                title (or (:text card) (:title t) uid)
                brief (str title
                           (when (:details card) (str "\n\n" (:details card)))
                           (when (:evidence card) (str "\nEvidence: " (:evidence card))))
                mandate {:policy-ver (:policy-ver pol)
                         :source :local
                         :actor :owner
                         :strength :explicit
                         :matched-rules (vec (get-in card [:stale-meta :matched-rules]))
                         :tier tier
                         :status :active
                         :design-approved false
                         :scope {:project project :trigger obs-trig :origin-source (:source t)}}
                ticket0 {:id uid :thread utid :title title :project project :trigger obs-trig
                         :signature (when (= :obs (:source t)) (:external-id t))
                         :phase :intake :mandate mandate :children [] :created-at (iso now-ms) :updated-at (iso now-ms)}
                role (if (= :big-design tier) :neon-architect :opus-implementer)
                ev-kind (if (= :big-design tier) :start-design :start-impl)
                next-phase (step-ticket! ticket0 ev-kind true)
                _ (check-dispatch! ticket0 role nil pol)
                asgn (make-assignment state now-ms ticket0 role nil brief)
                ticket (assoc ticket0 :phase next-phase :active-assignment (:id asgn))
                resolved-card (-> card (assoc :state :resolved) (update :version inc))
                up (upsert-thread state now-ms {:id utid :handle uid :title title :project project
                                                :work-state :queued :preview (first-line brief)
                                                :meta {:ticket {:id uid :tier tier :phase next-phase :executor (:executor asgn)
                                                                :workflow wf}}})
                nopts (when (= :big-design tier) (policy/neon-dispatch-opts pol false budget))]
            {:events (vec (concat [(card-event now-ms action resolved-card)
                                   (event :ticket-created utid {:ticket ticket})
                                   (event :assignment-queued utid {:assignment asgn})]
                                  (:events up)))
             :result (assoc (card-result resolved-card) :ticket uid :assignment (:id asgn))
             :outbound (apply decision :assign utid nil
                              (concat [:source (:executor asgn) :ticket uid :assignment (:id asgn)
                                       :role role :tier tier :project project :workflow wf :text brief]
                                      (when-let [m (or (:model nopts) (:model vopts))] [:model m])
                                      (when-let [e (:effort nopts)] [:effort e])))})
          {:events [(card-event now-ms action card)]
           :result (card-result card)
           :outbound (decision action tid card)}))

      :dismiss!
      (let [{:keys [events outbound]} (dismiss-cards now-ms tid [(pick-card state tid (:card args) live? "live")])]
        {:events events :result (card-result (:card (first outbound))) :outbound outbound})

      :note!
      (do (when (str/blank? (:text args)) (refuse! :invalid "note needs :text"))
          {:events [(owner-message now-ms tid (:text args) (attachments-of args))]
           :result {:thread tid}
           :outbound (merge (decision :note tid nil :text (:text args))
                            (when-let [files (attachments-of args)] {:attachments files}))})

      :snooze!
      ;; Triage due before then waits with the thread. A card that blocks someone does not.
      (let [until (parse-until (:until args) now-ms)
            due (when (> until now-ms) (filter #(due-triage? now-ms %) (thread-cards state tid)))
            cards (for [c due] (stepped c :defer (step! c :defer nil) {:due-at until}))
            events (conj (mapv #(card-event now-ms :defer %) cards)
                         (event :snoozed tid {:thread-fields {:snoozed-until until}}))]
        {:events events
         :result {:thread tid :snoozed-until until :open (open-count state now-ms tid events)}
         :outbound (mapv #(decision :defer tid %) cards)})

      ;; An owner's archive goes out to the source; one the source reported
      ;; (:from-source) does not, and leaves the cards to the source.
      :archive!
      (if (:from-source args)
        {:events [(event :archived tid {:archive true})] :result {:thread tid}}
        (put-away state now-ms tid (:dismiss args)))

      :reopen! {:events [(event :reopened tid {:thread-fields {:archived-at nil :snoozed-until nil}})]
                :result {:thread tid}
                :outbound (when (and (:archived-at t) (not (:from-source args))) (decision :reopen tid nil))}

      :unread!
      {:events [(event :unread tid (if (pos? (:milestone-seq t 0))
                                     {:thread-fields {:read-seq 0}}
                                     {:thread-fields {:read-seq 0} :milestone true}))]
       :result {:thread tid}}

      :read!
      (let [ids (cond (:all args) (keys (:threads state))
                      (:threads args) (map #(resolve-thread state %) (:threads args))
                      :else [(resolve-thread state (:thread args))])
            unread (filter #(let [t (get-in state [:threads %])] (core/unread? (:milestone-seq t 0) (:read-seq t 0)))
                           (sort (distinct ids)))]
        {:events (mapv #(event :read % {:read true}) unread) :result {:read (vec unread)}})

      ;; Nobody works on an alert, so to cancel it is to put it away.
      :cancel!
      (if (alert? t (thread-cards state tid))
        (put-away state now-ms tid (:dismiss args))
        {:events [(event :cancel-requested tid {})] :result {:thread tid} :outbound (decision :cancel tid nil)})

      :open!
      (let [unread (core/unread? (:milestone-seq t 0) (:read-seq t 0))]
        {:events (if unread [(event :read tid {:read true})] [])
         :result {:thread tid :jump (:jump t)}
         :outbound (decision :open tid nil :jump (:jump t))}))))

;; ---------------------------------------------------------------- super-agent tickets & mandates

(defn next-ticket-id
  "The next free top-level ticket id U<n> in STATE."
  [state]
  (str "U" (inc (reduce max 0 (keep #(some->> (re-matches #"U(\d+)" (str %)) second parse-long)
                                    (keys (:tickets state)))))))

(defn- next-assignment-id [state]
  (str "A" (inc (reduce max 0 (keep #(some->> (re-matches #"A(\d+)" (str %)) second parse-long)
                                    (keys (:assignments state)))))))

(defn- ticket-thread-id [uid] (str "ticket:" uid))

(defn resolve-ticket
  "Resolves ticket ref REF (U1 or ticket:U1) in STATE or refuses :not-found."
  [state ref]
  (let [s (some-> ref str)
        uid (or (second (re-matches #"ticket:(.+)" (str s))) s)]
    (or (get-in state [:tickets uid])
        (refuse! :not-found (str "no ticket " ref)))))

(defn- step-ticket!
  "Steps TICKET's phase with EV through Z3-verified utkik.core/step-ticket."
  [ticket ev owner-confirmed]
  (let [r (core/step-ticket {:phase (:phase ticket) :event ev :owner-confirmed owner-confirmed})]
    (when-let [e (:error r)]
      (refuse! e (str (:id ticket) " refuses " (name ev) " in " (name (:phase ticket)) ": " (name e))
               {:ticket (:id ticket) :phase (:phase ticket) :event ev}))
    (:ok r)))

(defn- check-dispatch!
  "Checks Z3-verified utkik.core/can-dispatch-assignment for TICKET and
  EXECUTOR-ROLE against SPEC-SHA and POLICY."
  [ticket executor-role spec-sha pol]
  (let [m (:mandate ticket)
        policy-valid (if pol (policy/revalidate-mandate pol m) true)
        expected-sha (get-in m [:scope :spec-sha])
        spec-match (or (nil? expected-sha)
                       (and (some? spec-sha) (= expected-sha spec-sha)))
        r (core/can-dispatch-assignment {:mandate-status (:status m)
                                         :mandate-tier (:tier m)
                                         :design-approved (boolean (:design-approved m))
                                         :executor-role executor-role
                                         :policy-valid policy-valid
                                         :spec-match spec-match})]
    (when-let [e (:error r)]
      (refuse! e (str (:id ticket) " refuses dispatch for " (name executor-role) ": " (name e))
               {:ticket (:id ticket) :executor-role executor-role :mandate m}))
    true))

(defn- executor-for-role [role]
  (case role
    :neon-architect :agy
    :opus-implementer :varv
    :local-owner :local))

(defn- make-assignment [state now-ms ticket role spec-sha brief]
  (let [aid (next-assignment-id state)
        exec (executor-for-role role)]
    {:id aid
     :ticket (:id ticket)
     :executor exec
     :role role
     :spec-sha spec-sha
     :brief brief
     :state :pending
     :created-at (iso now-ms)}))

(def ^:private day-ms (* 24 60 60 1000))

(defn- used-share
  "The used share, 0.0 to 1.0, of the tightest window of quota POOL at NOW-MS,
  or nil when unknown. A window that has reset since it was read says nothing."
  [pool now-ms]
  (->> (vals pool)
       (filter #(and (:remaining-pct %) (or (nil? (:resets-at %)) (< now-ms (:resets-at %)))))
       (map #(/ (- 100.0 (:remaining-pct %)) 100.0))
       (reduce (fn [a b] (if a (max a b) b)) nil)))

(defn budget-status
  "Rolling 24-hour token usage across Claude (varv) and Gemini (agy) against
  POLICY's :budget thresholds, returning downgrade and inferred-pause flags.
  POLICY's :live-quota (utkik.connector/quota), when known, counts for agy as
  its tokens do: whichever is nearer its limit decides. Its :claude-gpt pool is
  shown only, since varv's Claude is not paid from agy's quota."
  [state pol now-ms]
  (let [b (:budget pol)
        cutoff (- (long now-ms) day-ms)
        recent (filter #(>= (long (:at-ms % 0)) cutoff) (:usage state))
        claude-teq (reduce + 0.0 (keep #(when (= :claude (:provider %)) (double (or (:teq %) (:tokens %) 0))) recent))
        agy-tokens (reduce + 0.0 (keep #(when (= :agy (:provider %)) (double (or (:tokens %) 0))) recent))
        claude-cap (double (or (:daily-claude-teq b) 0))
        agy-cap (double (or (:daily-agy-tokens b) 0))
        c-ratio (if (pos? claude-cap) (/ claude-teq claude-cap) 0.0)
        a-ratio (if (pos? agy-cap) (/ agy-tokens agy-cap) 0.0)
        down-at (double (or (:downgrade-at b) 0.70))
        pause-at (double (or (:pause-inferred-at b) 0.85))
        live (used-share (get-in pol [:live-quota :pools :gemini]) now-ms)
        live>= #(and (some? live) (>= live %))]
    {:claude-teq (long claude-teq)
     :agy-tokens (long agy-tokens)
     :daily-claude-teq (long claude-cap)
     :daily-agy-tokens (long agy-cap)
     :claude-ratio c-ratio
     :agy-ratio a-ratio
     :agy-live-ratio live
     :live-quota (:live-quota pol)
     :downgrade-varv? (and (pos? claude-cap) (>= c-ratio down-at))
     :downgrade-agy? (or (and (pos? agy-cap) (>= a-ratio down-at)) (live>= down-at))
     :pause-inferred? (or (and (pos? claude-cap) (>= c-ratio pause-at))
                          (and (pos? agy-cap) (>= a-ratio pause-at))
                          (live>= pause-at))}))

(defn- inferred-throttle-reason
  "Why an inferred trigger with SIGNATURE under RULE should be throttled at
  NOW-MS (:active-ticket or :cooldown), or nil when it may admit."
  [state rule signature now-ms]
  (when-not (str/blank? (str signature))
    (or (when (some #(and (= signature (:signature %)) (open-ticket? %)) (vals (:tickets state)))
          :active-ticket)
        (when-let [mins (:cooldown-minutes rule)]
          (let [cutoff (- (long now-ms) (* 60000 (long mins)))]
            (when (some #(and (= :admit-inferred (:verdict %))
                              (= signature (:signature %))
                              (some-> (:at-ms %) (>= cutoff)))
                        (vals (:triggers state)))
              :cooldown))))))

(defn- defer-quietly
  "Card event E as one the owner need not hear of until the card is due."
  [e]
  (update e :data #(-> % (assoc-in [:card :state] :deferred) (dissoc :milestone))))

(defn- decide-ingest [state now-ms args]
  (let [pol (or (:policy args) (policy/load-policy))
        trig-id (or (some-> (:id args) str not-empty)
                    (str "trig-" now-ms "-" (inc (count (:triggers state)))))]
    (if-let [seen (get-in state [:triggers trig-id])]
      {:events [] :result seen}
      (let [source (kw (or (:source args) :cli))
            actor (kw (or (:actor args) (if (= :obs source) :obs :owner)))
            kind (kw (or (:kind args) (if (= :obs source) :inferred :explicit)))
            explicit? (= :explicit kind)
            text (str (or (:text args) (:title args) ""))
            _ (when (str/blank? text) (refuse! :invalid "ingest needs :text or :title"))
            title (or (not-empty (jev/strip-inline-tags (:title args)))
                      (not-empty (first-line (jev/strip-inline-tags text)))
                      (first-line text))
            matched-rules (if explicit? [] (policy/match-rules pol args))
            budget (budget-status state pol now-ms)
            raw-verdict (core/admit-trigger {:source-listening (policy/source-listening? pol source)
                                             :actor-allowed (policy/actor-allowed? pol source actor)
                                             :is-explicit explicit?
                                             :accept-mode (:accept-mode pol)
                                             :has-matching-rule (boolean (seq matched-rules))})
            ;; When daily budget crosses pause-inferred-at, degrade auto-inferred work to observe-only.
            verdict (if (and (= :admit-inferred raw-verdict) (:pause-inferred? budget))
                      :observe-only
                      raw-verdict)
            rule (when-let [rid (first matched-rules)] (policy/rule-by-id pol rid))
            signature (not-empty (str (:signature args)))
            throttle (when (= :admit-inferred verdict)
                       (inferred-throttle-reason state rule signature now-ms))
            base-trig (cond-> {:id trig-id :source source :actor actor :kind kind
                               :verdict (if throttle :throttled verdict)
                               :policy-ver (:policy-ver pol)
                               :matched-rules matched-rules :at (iso now-ms) :at-ms now-ms}
                        signature (assoc :signature signature)
                        throttle (assoc :throttle-reason throttle)
                        (and (= :admit-inferred raw-verdict) (:pause-inferred? budget)) (assoc :budget-paused true))]
        (cond
          throttle
          {:events [(event :trigger-throttled nil {:trigger base-trig})]
           :result base-trig}

          (= :reject verdict)
          {:events [(event :trigger-rejected nil {:trigger base-trig})]
           :result base-trig}

          (= :observe-only verdict)
          (let [ext (or signature trig-id)
                tid (thread-id source ext)
                rule-desc (str (str/join ", " (map name matched-rules))
                               (if (:budget-paused base-trig)
                                 " (budget pause: observe only)"
                                 " (observe mode: would accept)"))
                mine (filter #(get-in % [:stale-meta :trigger]) (thread-cards state tid))
                ;; A signature keeps one card. Cards from before that have numbers.
                card (or (first (filter live? mine)) (some #(when (= "obs" (:short-id %)) %) mine))
                quiet-until (when (= :dismissed (:state card))
                              (let [until (+ (:dismissed-at card 0) dismiss-quiet-ms)] (when (> until now-ms) until)))
                up (upsert-thread state now-ms {:source source :external-id ext :title title
                                                :project (:project args) :preview (first-line text)})
                st1 (fold-all state (:events up))
                card-up (upsert-card st1 now-ms tid
                                     (cond-> {:short-id (:short-id card "obs")
                                              :kind :triage
                                              :severity (or (kw (:severity args)) :medium)
                                              :text title
                                              :why rule-desc
                                              :details (or (:fix args) text)
                                              :evidence (:evidence args)
                                              :due nil
                                              :blocking false
                                              :stale-meta {:trigger trig-id :matched-rules matched-rules :policy-ver (:policy-ver pol)}}
                                       ;; The owner is done with the card, but the anomaly came back: due at
                                       ;; once, whatever date the card was put off to before, unless it was
                                       ;; dismissed just now.
                                       (and card (not (live? card))) (assoc :state :open :due-at quiet-until)))
                card-up (cond-> card-up quiet-until (update :events (partial mapv defer-quietly)))
                trig (assoc base-trig :thread tid :card (:card card-up))]
            {:events (vec (concat [(event :trigger-observed tid {:trigger trig})]
                                  (:events up)
                                  (:events card-up)))
             :result trig})

          :else
          (let [project (or (:project args) (:project rule))
                tags (jev/parse-inline-tags text)
                jev-res (:jev args)
                tier (if (and (= :admit-inferred verdict) (:tier rule))
                       (:tier rule)
                       (core/classify-tier {:explicit-design (or (:explicit-design tags) (= :big-design (kw (:tier args))))
                                            :explicit-small (or (:explicit-small tags) (= :small-project (kw (:tier args))))
                                            :repo-default-big (policy/repo-default-big? pol project)
                                            :jev-available (boolean (:available jev-res))
                                            :jev-says-small (boolean (:says-small jev-res))
                                            :jev-confident (boolean (:confident jev-res))}))
                uid (next-ticket-id state)
                tid (ticket-thread-id uid)
                spec-path (when (= :big-design tier) (policy/default-spec-path pol uid title))
                mandate {:policy-ver (:policy-ver pol)
                         :source source
                         :actor actor
                         :strength (if (= :admit-explicit verdict) :explicit :inferred)
                         :matched-rules matched-rules
                         :tier tier
                         :status :active
                         :design-approved false
                         :scope (cond-> {:project project} spec-path (assoc :spec-path spec-path))}
                ticket0 (cond-> {:id uid :thread tid :title title :project project :trigger trig-id
                                 :phase :intake :mandate mandate :children [] :created-at (iso now-ms)
                                 :updated-at (iso now-ms)}
                          signature (assoc :signature signature))
                role (if (= :big-design tier) :neon-architect :opus-implementer)
                ev-kind (if (= :big-design tier) :start-design :start-impl)
                next-phase (step-ticket! ticket0 ev-kind true)
                _ (check-dispatch! ticket0 role nil pol)
                assignment (make-assignment state now-ms ticket0 role nil text)
                ticket (assoc ticket0 :phase next-phase :active-assignment (:id assignment))
                trig (assoc base-trig :ticket uid :thread tid :tier tier :assignment (:id assignment))
                nopts (when (= :big-design tier) (policy/neon-dispatch-opts pol false budget))
                vopts (when (not= :big-design tier)
                        (policy/varv-dispatch-opts pol tier
                                                   {:workflow (or (:workflow args) (:workflow rule))
                                                    :model (or (:model args) (:model rule))
                                                    :size (if (:explicit-quick tags) :trivial (:size jev-res))}
                                                   budget))
                up (upsert-thread state now-ms {:id tid :handle uid :title title :project project
                                                :work-state :queued :preview (first-line text)
                                                :meta {:ticket (cond-> {:id uid :tier tier :phase next-phase :executor (:executor assignment)}
                                                                 (:workflow vopts) (assoc :workflow (:workflow vopts))
                                                                 (or (:model nopts) (:model vopts)) (assoc :model (or (:model nopts) (:model vopts))))}})]
            {:events (vec (concat [(event :trigger-admitted tid {:trigger trig})
                                   (event :ticket-created tid {:ticket ticket})
                                   (event :assignment-queued tid {:assignment assignment})]
                                  (:events up)
                                  [(message-event now-ms tid {:text text :from (if explicit? :owner :them) :milestone true})]))
             :result trig
             :outbound (apply decision :assign tid nil
                              (concat [:source (:executor assignment)
                                       :ticket uid
                                       :assignment (:id assignment)
                                       :role role
                                       :tier tier
                                       :project project
                                       :spec-path spec-path
                                       :text text]
                                      (when-let [wf (:workflow vopts)] [:workflow wf])
                                      (when-let [m (or (:model nopts) (:model vopts))] [:model m])
                                      (when-let [e (:effort nopts)] [:effort e])))}))))))

(defn- decide-propose-plan [state now-ms args]
  (let [pol (or (:policy args) (policy/load-policy))
        t (resolve-ticket state (:ticket args))
        spec-path (or (not-empty (:spec-path args)) (get-in t [:mandate :scope :spec-path]))
        _ (when-not (policy/spec-in-dir? pol spec-path)
            (refuse! :invalid (str "design spec must live under " (:spec-dir pol) ", got " (pr-str spec-path))))
        spec-sha (or (not-empty (:spec-sha args))
                     (when-let [body (:spec-body args)] (policy/sha256-hex body))
                     (refuse! :invalid "propose-plan needs :spec-sha (or :spec-body)"))
        summary (or (not-empty (:summary args)) (str "Approve Neon design spec: " spec-path))
        next-phase (step-ticket! t :propose-design false)
        children (vec (:children args))
        tid (:thread t)
        t' (-> t
               (assoc :phase next-phase
                      :proposed-spec {:path spec-path :sha spec-sha :summary summary :children children}
                      :updated-at (iso now-ms))
               (assoc-in [:mandate :scope :spec-path] spec-path)
               (assoc-in [:mandate :scope :spec-sha] spec-sha))
        card-up (upsert-card state now-ms tid
                             {:kind :approval
                              :text (first-line summary)
                              :details (str "Spec: " spec-path " (" (subs spec-sha 0 (min 12 (count spec-sha))) ")"
                                            (when (seq children)
                                              (str "\nOpus child tickets: " (str/join ", " (map #(or (:title %) (pr-str %)) children)))))
                              :evidence spec-path
                              :blocking true
                              :stale-meta {:utkik-role :design-approval :ticket (:id t) :spec-sha spec-sha}})]
    {:events (vec (concat [(event :design-proposed tid {:ticket t'
                                                        :thread-fields {:work-state :waiting :updated-at (iso now-ms)
                                                                        :meta {:ticket {:id (:id t) :tier (get-in t' [:mandate :tier])
                                                                                        :phase next-phase :spec-sha spec-sha}}}})]
                          (:events card-up)))
     :result {:ticket (:id t) :phase next-phase :spec-sha spec-sha :card (:card card-up)}}))

(defn- decide-approve-design [state now-ms args]
  (let [pol (or (:policy args) (policy/load-policy))
        t (resolve-ticket state (:ticket args))
        proposed (:proposed-spec t)
        sha (or (:spec-sha args) (:sha proposed))
        _ (when (or (str/blank? sha) (not= sha (:sha proposed)))
            (refuse! :spec-mismatch (str (:id t) " spec-sha mismatch")))
        next-phase (step-ticket! t :approve-design true)
        tid (:thread t)
        t' (-> t
               (assoc :phase next-phase :updated-at (iso now-ms))
               (assoc-in [:mandate :design-approved] true)
               (assoc-in [:mandate :scope :spec-sha] sha))
        _ (check-dispatch! t' :opus-implementer sha pol)
        budget (budget-status state pol now-ms)
        child-specs (or (seq (:children proposed)) [{:title (:title t) :brief (:summary proposed) :project (:project t)}])
        {:keys [st events outbounds child-ids]}
        (reduce (fn [{:keys [st events outbounds child-ids]} [i c]]
                  (let [cid (str (:id t) "." (inc i))
                        ctid (ticket-thread-id cid)
                        ctitle (or (:title c) (str (:title t) " part " (inc i)))
                        cproj (or (:project c) (:project t))
                        cbrief (or (:brief c) (:summary proposed) ctitle)
                        vopts (policy/varv-dispatch-opts pol :implementation
                                                         {:workflow (:workflow c) :model (:model c)} budget)
                        cmandate (-> (:mandate t')
                                     (assoc :tier :implementation :design-approved true)
                                     (assoc-in [:scope :project] cproj)
                                     (assoc-in [:scope :spec-sha] sha))
                        cticket {:id cid :parent (:id t) :thread ctid :title ctitle :project cproj
                                 :phase :implementing :mandate cmandate :created-at (iso now-ms) :updated-at (iso now-ms)}
                        _ (check-dispatch! cticket :opus-implementer sha pol)
                        asgn (make-assignment st now-ms cticket :opus-implementer sha cbrief)
                        cticket (assoc cticket :active-assignment (:id asgn))
                        up (upsert-thread st now-ms {:id ctid :handle cid :title ctitle :project cproj
                                                     :work-state :queued :preview (first-line cbrief)
                                                     :meta {:ticket (cond-> {:id cid :parent (:id t) :tier :implementation
                                                                             :phase :implementing :executor :varv :spec-sha sha}
                                                                      (:workflow vopts) (assoc :workflow (:workflow vopts))
                                                                      (:model vopts) (assoc :model (:model vopts)))}})
                        evs (vec (concat [(event :ticket-created ctid {:ticket cticket})
                                          (event :assignment-queued ctid {:assignment asgn})]
                                         (:events up)))
                        out (apply decision :assign ctid nil
                                   (concat [:source :varv :ticket cid :parent (:id t)
                                            :assignment (:id asgn) :role :opus-implementer :tier :implementation
                                            :project cproj :spec-path (:path proposed) :spec-sha sha :text cbrief
                                            :workflow (:workflow vopts)]
                                           (when-let [m (:model vopts)] [:model m])))]
                    {:st (fold-all st evs)
                     :events (into events evs)
                     :outbounds (conj outbounds out)
                     :child-ids (conj child-ids cid)}))
                {:st state :events [] :outbounds [] :child-ids []}
                (map-indexed vector child-specs))
        t'' (assoc t' :children child-ids)
        open-design-cards (filter #(and (live? %) (= :design-approval (get-in % [:stale-meta :utkik-role])))
                                  (thread-cards state tid))
        resolve-cards (mapv #(event :card-resolved tid {:card (-> % (assoc :state :resolved) (update :version inc))
                                                        :thread-fields {:updated-at (iso now-ms)}})
                            open-design-cards)]
    {:events (vec (concat [(event :design-approved tid {:ticket t''
                                                        :thread-fields {:work-state :working :updated-at (iso now-ms)
                                                                        :meta {:ticket {:id (:id t) :tier (get-in t'' [:mandate :tier])
                                                                                        :phase next-phase :spec-sha sha}}}})]
                          resolve-cards
                          events))
     :result {:ticket (:id t) :phase next-phase :spec-sha sha :children child-ids}
     :outbound outbounds}))

(defn- decide-dispatch-assignment [state now-ms args]
  (let [pol (or (:policy args) (policy/load-policy))
        t (resolve-ticket state (:ticket args))
        role (check-enum "executor role" core/executor-roles (kw (:executor-role args)))
        sha (:spec-sha args)
        _ (check-dispatch! t role sha pol)
        asgn (make-assignment state now-ms t role sha (or (:brief args) (:title t)))
        ;; A failed ticket has to leave :failed, or its new Worker could not finish it.
        retry? (= :failed (:phase t))
        phase (if retry?
                (step-ticket! t (if (= :neon-architect role) :start-design :start-impl) false)
                (:phase t))
        t' (assoc t :phase phase :active-assignment (:id asgn) :updated-at (iso now-ms))
        queued (event :assignment-queued (:thread t)
                      (cond-> {:assignment asgn :ticket t'}
                        retry? (assoc :thread-fields {:work-state :queued :trouble nil :updated-at (iso now-ms)
                                                      :meta {:ticket {:id (:id t) :parent (:parent t) :tier (get-in t [:mandate :tier])
                                                                      :phase phase :executor (:executor asgn)}}})))]
    {:events (into [queued] (roll-up (fold-all state [queued]) now-ms t'))
     :result asgn
     :outbound (decision :assign (:thread t) nil :source (:executor asgn) :ticket (:id t)
                         :assignment (:id asgn) :role role :spec-sha sha :text (:brief asgn))}))

(defn- decide-escalate-design [state now-ms args]
  (let [pol (or (:policy args) (policy/load-policy))
        t (resolve-ticket state (:ticket args))
        reason (or (not-empty (:reason args)) (refuse! :invalid "escalate-design needs :reason"))
        next-phase (step-ticket! t :design-gap false)
        tid (:thread t)
        t' (-> t
               (assoc :phase next-phase :updated-at (iso now-ms))
               (assoc-in [:mandate :design-approved] false))
        _ (check-dispatch! t' :neon-architect (get-in t' [:mandate :scope :spec-sha]) pol)
        asgn (make-assignment state now-ms t' :neon-architect (get-in t' [:mandate :scope :spec-sha]) reason)
        t'' (assoc t' :active-assignment (:id asgn))
        nopts (policy/neon-dispatch-opts pol true (budget-status state pol now-ms))]
    {:events [(event :design-escalated tid {:ticket t''
                                            :assignment asgn
                                            :thread-fields {:work-state :working :trouble nil :updated-at (iso now-ms)
                                                            :meta {:ticket {:id (:id t) :phase next-phase :executor :agy}}}})
              (message-event now-ms tid {:text (str "Design gap escalated to Neon: " reason) :from :them :milestone true})]
     :result {:ticket (:id t) :phase next-phase :assignment (:id asgn)}
     :outbound (apply decision :assign tid nil
                      (concat [:source :agy :ticket (:id t) :assignment (:id asgn)
                               :role :neon-architect :reason reason :evidence (:evidence args) :text reason]
                              (when-let [m (:model nopts)] [:model m])
                              (when-let [e (:effort nopts)] [:effort e])))}))

(defn- open-ticket?
  "Whether TICKET can still be worked on, a failed one included: the owner may
  dispatch it again."
  [ticket]
  (not (#{:done :stopped} (:phase ticket))))

(defn- subtickets
  "The tickets under TICKET at any depth. It follows :parent, not :children,
  because approving a revised design replaces :children while the Workers of
  the earlier ones may still run."
  [state ticket]
  (mapcat #(cons % (subtickets state %))
          (sort-by :id (filter #(= (:id ticket) (:parent %)) (vals (:tickets state))))))

(defn- cancel-assignment
  "The decision that stops ASGN where it runs, or nil while no executor has
  started it."
  [asgn reason]
  (when-let [session (:external-session asgn)]
    (decision :cancel (thread-id (:executor asgn) session) nil
              :source (:executor asgn) :external-session session :ticket (:ticket asgn)
              :assignment (:id asgn) :reason (or (not-empty reason) "Stopped by owner"))))

(defn- finish-ticket
  "The event that takes TICKET through EVS, the last of which must reach :done."
  [now-ms ticket evs]
  (let [t (-> (reduce #(assoc %1 :phase (step-ticket! %1 %2 false)) ticket evs)
              (assoc :updated-at (iso now-ms)))]
    (event :ticket-verified (:thread t)
           {:ticket t :milestone true
            :thread-fields {:work-state :done :trouble nil :updated-at (iso now-ms)
                            :meta {:ticket {:id (:id t) :parent (:parent t) :tier (get-in t [:mandate :tier]) :phase (:phase t)}}}})))

(defn- roll-up
  "The events that carry a change in TICKET onto its parent, and on up. The
  parent is done once every child is done or was stopped by the owner, who
  thereby dropped that part; at least one must be done. A failed child leaves
  the parent open, in trouble, since its siblings may still be running."
  [state now-ms ticket]
  (let [p (get-in state [:tickets (:parent ticket)])
        kids (keep #(get-in state [:tickets %]) (:children p))
        failed (seq (filter #(= :failed (:phase %)) kids))
        trouble (when failed (str (str/join ", " (map :id failed)) " failed"))]
    (cond
      (not= :implementing (:phase p)) []
      (and (some #(= :done (:phase %)) kids) (not-any? open-ticket? kids))
      (let [done (finish-ticket now-ms p [:finish-impl :pass-verify])]
        (into [done] (roll-up (fold-all state [done]) now-ms p)))
      (= trouble (get-in state [:threads (:thread p) :trouble])) []
      :else [(event :thread-upserted (:thread p) {:thread-fields {:trouble trouble :updated-at (iso now-ms)}
                                                  :milestone (some? trouble)})])))

(defn- stop-one
  "The events and cancel decisions that stop TICKET alone: its mandate is
  withdrawn, its assignments end, and its design card leaves the inbox."
  [state now-ms ticket reason]
  (let [next-phase (step-ticket! ticket :owner-stop true)
        tid (:thread ticket)
        t' (-> ticket
               (dissoc :active-assignment)
               (assoc :phase next-phase :stopped-reason reason :updated-at (iso now-ms))
               (assoc-in [:mandate :status] :withdrawn))
        active (sort-by :id (filter #(and (= (:id ticket) (:ticket %)) (not= :ended (:state %)))
                                    (vals (:assignments state))))
        cards (filter #(and (live? %) (= :design-approval (get-in % [:stale-meta :utkik-role])))
                      (thread-cards state tid))]
    {:events (vec (concat
                   [(event :ticket-stopped tid {:ticket t'
                                                :thread-fields {:work-state :cancelled :updated-at (iso now-ms)
                                                                :meta {:ticket {:id (:id ticket) :parent (:parent ticket)
                                                                                :phase next-phase :status :withdrawn}}}})]
                   (for [a active]
                     (event :assignment-ended tid {:assignment (assoc a :state :ended :outcome :cancelled :ended-at (iso now-ms))}))
                   (for [c cards]
                     (event :card-resolved tid {:card (-> c (assoc :state :dismissed) (update :version inc))}))))
     :outbound (vec (keep #(cancel-assignment % reason) active))}))

(defn- decide-stop-ticket [state now-ms args]
  (let [t (resolve-ticket state (:ticket args))
        ;; The ticket itself first, so stopping one already stopped is refused.
        stops (mapv #(stop-one state now-ms % (:reason args))
                    (cons t (filter open-ticket? (subtickets state t))))
        events (into [] (mapcat :events) stops)]
    {:events (into events (roll-up (fold-all state events) now-ms t))
     :result {:ticket (:id t) :phase :stopped :mandate-status :withdrawn}
     :outbound (into [] (mapcat :outbound) stops)}))

(defn assignment-pending?
  "Whether assignment AID still waits for its executor to start it."
  [state aid]
  (= :pending (get-in state [:assignments aid :state])))

(defn- speaks-for?
  "Whether what ASGN does is what TICKET does: only the ticket's latest
  assignment, and only in the phase it was given. An architect's turn often
  ends after its plan was approved, and a replaced implementer may still finish."
  [asgn ticket]
  (and (= (:id asgn) (:active-assignment ticket))
       (= (:phase ticket) (if (= :neon-architect (:role asgn)) :designing :implementing))))

(defn assignment-superseded?
  "Whether assignment AID no longer speaks for its ticket."
  [state aid]
  (let [asgn (get-in state [:assignments aid])]
    (not (speaks-for? asgn (get-in state [:tickets (:ticket asgn)])))))

(defn- decide-assignment-started [state now-ms args]
  (let [aid (str (:assignment args))
        asgn (or (get-in state [:assignments aid])
                 (refuse! :not-found (str "no assignment " aid)))
        t (resolve-ticket state (:ticket asgn))
        tid (:thread t)
        started (assoc asgn :external-session (:external-session args) :started-at (iso now-ms))]
    (if (= :ended (:state asgn))
      ;; It ended while its executor was starting it. If the owner stopped it,
      ;; the session is known only now, so only now can it be cancelled.
      {:events [(event :assignment-started tid {:assignment started :thread-fields (select-keys args [:jump])})]
       :result started
       :outbound (when (= :cancelled (:outcome asgn)) (cancel-assignment started (:stopped-reason t)))}
      (let [asgn' (assoc started :state :running)]
        {:events [(event :assignment-started tid
                         {:assignment asgn'
                          :thread-fields (cond-> (select-keys args [:jump])
                                           (speaks-for? asgn t)
                                           (assoc :work-state (or (kw (:work-state args)) :working) :trouble nil
                                                  :updated-at (iso now-ms)))})]
         :result asgn'}))))

(defn- decide-assignment-ended [state now-ms args]
  (let [aid (str (:assignment args))
        asgn (or (get-in state [:assignments aid])
                 (refuse! :not-found (str "no assignment " aid)))
        outcome (check-enum "assignment outcome" [:done :failed :cancelled] (kw (or (:outcome args) :done)))
        t (resolve-ticket state (:ticket asgn))
        tid (:thread t)
        active? (= aid (:active-assignment t))
        current? (speaks-for? asgn t)
        step-ev (when current?
                  (case outcome
                    :failed :fail-ticket
                    :done (when-not (or (= :neon-architect (:role asgn)) (some #(some-> (get-in state [:tickets %]) open-ticket?) (:children t))) :finish-impl)
                    nil))
        next-phase (if step-ev (step-ticket! t step-ev false) (:phase t))
        t' (assoc t :phase next-phase :updated-at (iso now-ms))
        fields (cond-> {:updated-at (iso now-ms)}
                 current? (assoc :work-state outcome
                                 :meta {:ticket {:id (:id t) :parent (:parent t) :tier (get-in t' [:mandate :tier]) :phase next-phase
                                                 :executor (:executor asgn)}})
                 (and active? (:summary args)) (assoc :preview (first-line (:summary args)) :final (:summary args)
                                                      :final-from (name (:executor asgn)))
                 (and current? (= :failed outcome)) (assoc :trouble (or (:summary args) "assignment failed")))
        ended (event :assignment-ended tid {:assignment (assoc asgn :state :ended :outcome outcome :ended-at (iso now-ms))
                                            :ticket t' :thread-fields fields
                                            :milestone (and active? (not= :cancelled outcome))})]
    ;; Executors may report an end twice, or after the owner stopped the ticket.
    (if (= :ended (:state asgn))
      {:events [] :result {:assignment aid :ticket (:id t) :phase (:phase t) :outcome (:outcome asgn)}}
      {:events (into [ended] (roll-up (fold-all state [ended]) now-ms t'))
       :result {:assignment aid :ticket (:id t) :phase next-phase :outcome outcome}})))

(defn- decide-pass-verify [state now-ms args]
  (let [t (resolve-ticket state (:ticket args))
        done (finish-ticket now-ms t [:pass-verify])
        st (fold-all state [done])]
    {:events (into [done] (roll-up st now-ms t))
     :result {:ticket (:id t) :phase (get-in st [:tickets (:id t) :phase])}}))

(defn decide
  "What COMMAND {:command :args} does to STATE at NOW-MS:
  {:events [...] :result value :outbound decision-or-vec-or-nil}, or a refusal
  (ex-info with :error). Owner card actions and super-agent ticket/mandate
  transitions go through Z3-verified utkik.core."
  [state now-ms {:keys [command args]}]
  (let [command (kw command)
        args (or args {})]
    (case command
      :upsert-thread!
      (let [{:keys [tid events]} (upsert-thread state now-ms args)
            st (fold-all state events)
            msg (when-let [m (:message args)] [(message-event now-ms tid (if (string? m) {:text m} m))])]
        {:events (:events (reduce (fn [{:keys [st events]} c]
                                    (let [{es :events} (upsert-card st now-ms tid c)]
                                      {:st (fold-all st es) :events (into events es)}))
                                  {:st (fold-all st msg) :events (into (vec events) msg)}
                                  (:cards args)))
         :result tid})

      :append-message!
      (let [tid (resolve-thread state (:thread args))]
        {:events [(message-event now-ms tid args)] :result {:thread tid}})

      :upsert-card!
      (let [tid (resolve-thread state (:thread args))
            {:keys [card events]} (upsert-card state now-ms tid args)]
        {:events (vec events) :result {:card card}})

      :resolve-card!
      (let [tid (resolve-thread state (:thread args))
            card (pick-card state tid (:card args) live? "live")
            s (or (some->> (:state args) kw (check-enum "resolution" [:resolved :dismissed])) :resolved)]
        {:events (if (= s (:state card))
                   []
                   [(event :card-resolved tid {:card (-> card (assoc :state s) (update :version inc))
                                               :thread-fields {:updated-at (iso now-ms)}})])
         :result {:card (:id card) :state s}})

      :ingest! (decide-ingest state now-ms args)
      :propose-plan! (decide-propose-plan state now-ms args)
      :approve-design! (decide-approve-design state now-ms args)
      :dispatch-assignment! (decide-dispatch-assignment state now-ms args)
      :assignment-started! (decide-assignment-started state now-ms args)
      :assignment-ended! (decide-assignment-ended state now-ms args)
      :pass-verify! (decide-pass-verify state now-ms args)
      :escalate-design! (decide-escalate-design state now-ms args)
      :stop-ticket! (decide-stop-ticket state now-ms args)
      :record-usage!
      (let [prov (check-enum "provider" [:claude :agy] (kw (:provider args)))
            entry (cond-> {:provider prov :at-ms (long (or (:at-ms args) now-ms))}
                    (:tokens args) (assoc :tokens (long (:tokens args)))
                    (:teq args) (assoc :teq (long (:teq args)))
                    (:thread args) (assoc :thread (str (:thread args))))]
        {:events [(event :usage-recorded (:thread entry) {:usage entry})]
         :result entry})
      :policy-changed!
      ;; Checked here because the event is replayed at every start.
      (let [change {:policy-ver (:policy-ver args)
                    :accept-mode (check-enum "accept mode" core/accept-modes (kw (:accept-mode args)))}]
        {:events [(event :policy-changed nil change)] :result change})

      (:pick! :answer! :discard-draft! :send! :approve! :triage! :dismiss! :note! :snooze! :archive!
              :reopen! :read! :unread! :cancel! :open!)
      (owner-command state now-ms command args)

      (refuse! :unknown-command (str "unknown command " (pr-str command))))))

(defn decide-all
  "DECIDE each of COMMANDS in turn, each against the state the earlier ones
  leave: {:events :result :outbound}, with the first command's result and the
  outbound decisions in order."
  [state now-ms commands]
  (loop [st state [c & more] commands acc {:events [] :results [] :outbound []}]
    (if-not c
      {:events (:events acc) :result (first (:results acc)) :outbound (:outbound acc)}
      (let [{:keys [events result outbound]} (decide st now-ms c)
            st (fold-all st events)
            outs (cond (nil? outbound) [] (vector? outbound) outbound :else [outbound])]
        (recur st more (-> acc
                           (update :events into events)
                           (update :results conj result)
                           (update :outbound into outs)))))))
