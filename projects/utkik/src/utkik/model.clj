(ns utkik.model
  "utkik's domain. The state is `fold` over the events and nothing else.
  `decide` turns one command into events or refuses it, and `thread-view`
  and `sections` derive what a surface shows. utkik.core, the compiled Malm
  core, decides every bucket, status glyph, attention rank, unread, snooze-due
  and owner card transition, so this namespace never re-derives them."
  (:require [clojure.string :as str]
            [utkik.core :as core])
  (:import [java.time Instant LocalDate LocalTime ZoneId ZonedDateTime DayOfWeek]
           [java.time.temporal TemporalAdjusters]))

(def empty-state {:threads {} :cards {} :messages {} :last-seq 0})

(def thread-fields
  [:id :source :external-id :handle :title :preview :project :jump :work-state :trouble
   :updated-at :created-at :milestone-seq :read-seq :snoozed-until :archived-at :draft :meta
   :final :final-from])

(def connector-fields
  "The thread fields a connector owns; utkik owns the rest."
  [:handle :title :preview :project :jump :work-state :trouble :updated-at :meta :final :final-from])

(def card-fields
  [:id :thread :short-id :kind :state :version :text :options :recommended :details :evidence
   :severity :why :due :due-at :blocking :stale-meta :seq :draft])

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
  its thread), :card (the card's whole new value), :message (appended), and
  the flags :milestone, :archive and :read, which stamp the thread with the
  event's own seq."
  [state {:keys [seq thread data]}]
  (let [{:keys [thread-fields card message milestone archive read]} data]
    (cond-> (assoc state :last-seq seq)
      thread-fields (update-in [:threads thread] merge thread-fields)
      message (update-in [:messages thread] (fnil conj []) (assoc message :seq seq))
      card (assoc-in [:cards (:id card)] (assoc card :seq seq))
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

(defn live?
  "Whether CARD still takes owner actions. Every kind takes :dismiss in
  exactly its live states, so utkik.core's answer to a dismiss is the test."
  [{:keys [state kind version]}]
  (contains? (core/step-card {:state state :kind kind :action :dismiss
                              :expected-ver version :current-ver version :owner-confirmed true})
             :ok))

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

(defn thread-view
  "Thread TID as a surface shows it: its fields, :bucket :status :rank
  :unread :badge from utkik.core, and its live :cards. FULL adds every card
  and the :messages."
  ([state now-ms tid] (thread-view state now-ms tid (thread-cards state tid) false))
  ([state now-ms tid cards full]
   (let [t (get-in state [:threads tid])
         live (filterv live? cards)
         ob (count (filter open-blocking? live))
         dt (count (filter #(due-triage? now-ms %) live))
         unread (core/unread? (:milestone-seq t 0) (:read-seq t 0))
         snooze (:snoozed-until t)
         ws (or (:work-state t) :idle)
         bucket (core/classify-bucket {:has-blocking-card (pos? ob)
                                       :has-due-triage (pos? dt)
                                       :has-trouble (some? (:trouble t))
                                       :work-state ws
                                       :has-pending-sent (boolean (some #(= :dispatched (:state %)) cards))
                                       :unread unread
                                       :snoozed (some? snooze)
                                       :snooze-due (core/snooze-due? snooze now-ms)
                                       :archived (some? (:archived-at t))})]
     (cond-> (assoc t
                    :bucket bucket
                    :status (core/classify-status bucket ws (some? (:trouble t)))
                    :rank (core/attention-rank bucket ob dt)
                    :unread unread
                    :badge (+ ob dt)
                    :cards (if full cards live))
       full (assoc :messages (get-in state [:messages tid] []))))))

(defn full-view [state now-ms tid]
  (thread-view state now-ms tid (thread-cards state tid) true))

(defn- by-attention
  "Higher rank first, then the most recently updated, then by id."
  [a b]
  (let [c (compare (:rank b) (:rank a))
        c (if (zero? c) (compare (str (:updated-at b)) (str (:updated-at a))) c)]
    (if (zero? c) (compare (:id a) (:id b)) c)))

(defn sections
  "The :sections read: every thread grouped by bucket in utkik.core's order,
  highest rank first, then most recently updated. SOURCE keeps one source;
  archived threads only with INCLUDE-ARCHIVED. :badge counts open decisions
  across every source."
  [state now-ms {:keys [source include-archived]}]
  (let [source (some-> source keyword)
        by-thread (group-by :thread (sort-by card-order (vals (:cards state))))
        views (mapv #(thread-view state now-ms % (vec (by-thread %)) false) (keys (:threads state)))
        shown (cond->> views source (filter #(= source (:source %))))
        order (into {} (map-indexed (fn [i b] [b i]) core/buckets))]
    {:badge (reduce + 0 (map :badge views))
     :sources (->> (group-by :source views)
                   (map (fn [[s vs]] {:source s :threads (count vs) :badge (reduce + 0 (map :badge vs))}))
                   (sort-by (comp name :source))
                   vec)
     :sections (->> shown
                    (remove #(and (= :archived (:bucket %)) (not include-archived)))
                    (group-by :bucket)
                    (sort-by (comp order key))
                    (mapv (fn [[b ts]]
                            {:bucket b
                             :title (bucket-titles b)
                             :threads (vec (sort by-attention ts))})))}))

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

(defn- message-event [now-ms tid {:keys [text from milestone]}]
  (when (str/blank? text) (refuse! :invalid "a message needs :text"))
  (event :message-appended tid {:message {:from (or (kw from) :them) :text (str text) :at (iso now-ms)}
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

(defn- owner-message [now-ms tid text]
  (message-event now-ms tid {:text text :from :owner :milestone false}))

(defn- card-event [now-ms action card]
  (event :card-stepped (:thread card) {:action action :card card :thread-fields {:updated-at (iso now-ms)}}))

(defn- decision [action tid card & {:as more}]
  (merge {:action action :thread tid} (when card {:card card}) more))

(declare decide)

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
      (let [drafted (filter #(and (= :drafted (:state %)) (:draft %)) (thread-cards state tid))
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
            {:events [(card-event now-ms :send card) (owner-message now-ms tid text)]
             :result (card-result card)
             :outbound (decision :send tid card :draft draft :text text)})
          (let [text (get-in t [:draft :text])]
            {:events [(owner-message now-ms tid text)
                      (event :draft-sent tid {:thread-fields {:draft nil}})]
             :result {:thread tid}
             :outbound (decision :send tid nil :text text)})))

      :approve!
      (let [card (pick-card state tid (:card args) #(and (= :approval (:kind %)) (live? %)) "approval")
            s (step! card :approve (:version args))
            card (stepped card :approve s {})]
        {:events [(card-event now-ms :approve card) (owner-message now-ms tid (str "Approved " (:short-id card)))]
         :result (card-result card)
         :outbound (decision :approve tid card)})

      :triage!
      (let [d (kw (:decision args))
            action (get {:accept :accept :defer :defer :dismiss :dismiss} d)
            _ (when-not action (refuse! :invalid (str "triage takes accept, defer or dismiss, not " (pr-str (:decision args)))))
            card (pick-card state tid (:card args) #(and (= :triage (:kind %)) (live? %)) "triage")
            due (when (= :defer action) (parse-until (or (:until args) "tomorrow") now-ms))
            s (step! card action (:version args))
            card (stepped card action s (when due {:due-at due}))]
        {:events [(card-event now-ms action card)]
         :result (card-result card)
         :outbound (decision action tid card)})

      :dismiss!
      (let [card (pick-card state tid (:card args) live? "live")
            s (step! card :dismiss nil)
            card (stepped card :dismiss s {})]
        {:events [(card-event now-ms :dismiss card)] :result (card-result card) :outbound (decision :dismiss tid card)})

      :note!
      (do (when (str/blank? (:text args)) (refuse! :invalid "note needs :text"))
          {:events [(owner-message now-ms tid (:text args))]
           :result {:thread tid}
           :outbound (decision :note tid nil :text (:text args))})

      :snooze!
      (let [until (parse-until (:until args) now-ms)]
        {:events [(event :snoozed tid {:thread-fields {:snoozed-until until}})] :result {:thread tid :snoozed-until until}})

      ;; An owner's archive goes out to the source; one the source reported (:from-source) does not.
      :archive! {:events [(event :archived tid {:archive true})]
                 :result {:thread tid}
                 :outbound (when-not (:from-source args) (decision :archive tid nil))}

      :reopen! {:events [(event :reopened tid {:thread-fields {:archived-at nil :snoozed-until nil}})] :result {:thread tid}}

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

      :cancel! {:events [(event :cancel-requested tid {})] :result {:thread tid} :outbound (decision :cancel tid nil)}

      :open!
      (let [unread (core/unread? (:milestone-seq t 0) (:read-seq t 0))]
        {:events (if unread [(event :read tid {:read true})] [])
         :result {:thread tid :jump (:jump t)}
         :outbound (decision :open tid nil :jump (:jump t))}))))

(defn decide
  "What COMMAND {:command :args} does to STATE at NOW-MS:
  {:events [...] :result value :outbound decision-or-nil}, or a refusal
  (ex-info with :error). Owner card actions go through utkik.core/step-card."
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
            st (fold-all st events)]
        (recur st more (-> acc
                           (update :events into events)
                           (update :results conj result)
                           (cond-> outbound (update :outbound conj outbound))))))))
