(ns varv.super.model
  "The super-agent's state machine, pure. `decide` turns a command into events
  or refuses it, and `fold` applies one event, so the state is a function of the
  event log alone. Nothing here knows SQL, sockets or mailboxes."
  (:require [varv.limits :as limits]
            [clojure.string :as str]))

(def empty-state
  {:counters {} :threads {} :workers {} :asks {} :replies {} :outbox {} :tokens {} :router {}})

(defn- refuse [error & {:keys [message field] :as more}]
  (let [msg (or message
                (if field (str (name error) " (" (name field) ")") (name error)))]
    (throw (ex-info msg (assoc (dissoc more :message) :error error)))))

(def ^:private grants
  {:router #{:thread! :start-worker! :steer! :cancel! :note! :milestone! :pause-ended! :file-followup! :triage-followups!}
   :worker #{:ask! :note! :milestone! :answered! :finish-worker! :file-followup!}
   :controller #{:promote-worker! :resume! :issue-token! :register-router! :outbox-sent! :outbox-acked! :outbox-dropped! :worker-running! :worker-prepared! :job-exited! :health! :machine-observed! :finish-worker! :landing-ended! :cancel-delivered! :effect-done! :timer-fired! :limit-hit! :pause-ended! :compact!}})

(def default-policy
  "What policy.edn says when it is absent: how long a live Worker may leave a
  delivery in its mailbox before it needs you (a reply waits for the current
  turn, which can include a 10 minute job-wait), the Router's model, the
  per-thread soft spend warning threshold in token-equivalents, and how often the
  controller resumes a Worker whose session ended before it waits for the
  person instead. An optional :workers N lets at most N Workers run at
  once and queues the rest; without it every started Worker runs at once."
  {:stale-delivery-minutes 30 :worker-models [] :router-model "claude/claude-sonnet-5-5"
   :worker-budget-tokens 10000000 :auto-resumes 3})

(defn authorize
  "Throw unless PRINCIPAL may run COMMAND on STATE. A Worker acts on its own
  thread and itself only; its :thread and :worker arguments default to them."
  [state principal {:keys [command args] :as cmd}]
  (let [[kind id] (if (vector? principal) principal [principal])]
    (cond (= :owner kind) cmd
          (not (contains? (grants kind) command)) (refuse :forbidden :command command)
          (= :worker kind)
          (let [thread (:thread (get-in state [:workers id]))
                asked (or (:thread args) thread)]
            (when (not= asked thread) (refuse :forbidden :command command :thread asked))
            (when (and (:worker args) (not= (:worker args) id)) (refuse :forbidden :command command :worker (:worker args)))
            (-> cmd (assoc-in [:args :thread] thread) (assoc-in [:args :worker] id)))
          :else cmd)))

(defn- next-id [state kind prefix]
  (str prefix (inc (get-in state [:counters kind] 0))))

(defn unread?
  "Whether thread T has a milestone the owner has not read."
  [{:keys [milestone-seq read-seq]}]
  (> (or milestone-seq 0) (or read-seq 0)))

(defn- thread-of [state id]
  (or (get-in state [:threads id]) (refuse :no-such-thread :thread id :message (str "no thread " (pr-str id)))))

(defn- target-thread
  [state {:keys [thread worker]}]
  (let [id (or thread worker)
        w (get-in state [:workers id])]
    (cond (get-in state [:threads id]) id
          w (if (= id (get-in state [:threads (:thread w) :worker]))
              (:thread w)
              (refuse :not-running :worker id :message (str id " is no longer " (:thread w) "'s Worker; name the thread")))
          :else (refuse :no-such-thread :thread id :message (str "no thread or Worker " (pr-str id))))))

(defn- reply-text
  [state {:keys [id thread picks answers note dismiss approved]}]
  (let [ask-line (fn [[ask option]]
                   (let [a (get-in state [:asks ask])
                         label (or (some #(when (= option (:id %)) (:label %)) (:options a)) option)]
                     (format "- %s: %s" (:text a) label)))]
    (str/join "\n" (remove str/blank?
                            [(format "[%s reply %s]" thread id)
                             (when (seq picks) (str/join "\n" (map ask-line picks)))
                             (when (seq answers) (str/join "\n" (for [[ask text] answers] (format "- %s: %s" (get-in state [:asks ask :text]) text))))
                             (when (seq approved)
                               (str/join "\n" (for [[ask revision] approved]
                                                 (format "Approved %s at revision %s (evidence %s)." ask revision
                                                         (subs (str (get-in state [:asks ask :evidence-sha]) "        ") 0 8)))))
                             (when (seq dismiss) (str "Not answered, do not wait: " (str/join ", " dismiss)))
                             (when-not (str/blank? note) note)
                             (format "When this reply is handled, run (super-answered! \"%s\")." id)]))))

(defmulti decide*
  "Events and result for an authorized command, or a refusal."
  (fn [_state cmd] (:command cmd)))

(defmethod decide* :default [_ {:keys [command]}] (refuse :unknown-command :command command))

(defmethod decide* :thread! [state {{:keys [title parent]} :args}]
  (when (str/blank? title) (refuse :invalid :field :title))
  (when parent (thread-of state parent))
  (let [id (next-id state :threads "T")]
    {:events [{:kind :thread-created :thread id :data (cond-> {:id id :title title} parent (assoc :parent parent))}] :result id}))

(defn- open-asks [state thread]
  (into {} (filter (fn [[_ a]] (and (= thread (:thread a)) (= :open (:state a)))) (:asks state))))

(def active-states
  "The states of a Worker that has not finished. Waiting is not one: a Worker
  waits on the person while it is :working with a stopped ask open, which
  `waiting?` reads from the asks."
  #{:starting :working :cancelling})

(defn- waiting-in?
  [asks w]
  (boolean (and (= :working (:state w))
                (some #(and (= (:id w) (:worker %)) (= :open (:state %)) (:stopped %)) asks))))

(defn waiting?
  "Whether Worker W waits on the person: it is working and one of its stopped
  asks is open. The asks alone say so, so no event has to keep a second copy
  in step with them."
  [state w]
  (waiting-in? (vals (:asks state)) w))

(defn- shown-state-in [asks w]
  (if (and (waiting-in? asks w) (not (get-in w [:health :busy]))) :waiting (:state w)))

(defn shown-state
  "Worker W's state as reads show it: :waiting while it waits on the person
  and its session was not seen in a turn, else the state it holds."
  [state w]
  (shown-state-in (vals (:asks state)) w))

(defn session-ended?
  "Whether health found Worker W's session gone while it was working or
  cancelling, so it runs nothing until the person resumes or finishes it.
  It reads the process health saw, not the classification it shows, which can
  name a lost job or a missing wf run instead."
  [w]
  (and (#{:working :cancelling} (:state w)) (some? (:health w)) (empty? (get-in w [:health :process]))))

(defn holds-slot?
  "Whether Worker W counts against a :workers limit: it is active, its session
  has not ended and its thread is not archived. One on an archived thread keeps
  its state until cancelled but runs nothing a limit protects."
  [state w]
  (and (active-states (:state w)) (not (session-ended? w)) (not (get-in state [:threads (:thread w) :resolved-at]))))

(defn- active-workers [state]
  (filter #(holds-slot? state %) (vals (:workers state))))

(defn- blocked-by
  [state policy {:keys [id]}]
  (when (and (:workers policy) (>= (count (remove #(= id (:id %)) (active-workers state))) (:workers policy)))
    (str (:workers policy) " Workers already running")))

(defn id-order "The order of ids of one kind: T12 → 12, so T9 comes before T10." [id] (parse-long (subs id 1)))

(defn message-id
  "The mailbox message of outbox row OUTBOX. It is the row's alone, so sending
  the row twice leaves one message, and the names sort in row order."
  [outbox]
  (format "%010d-%s" (id-order outbox) outbox))

(defn next-queued
  "The oldest queued Worker that may start now under POLICY, or nil."
  [state policy]
  (->> (vals (:workers state)) (filter #(= :queued (:state %))) (sort-by (comp id-order :id))
       (remove #(blocked-by state policy %)) first))

(defn- thread-worker
  [state thread]
  (some #(when (and (= thread (:thread %)) (or (= :queued (:state %)) (active-states (:state %)))) (:id %))
        (vals (:workers state))))

(defn- request-origin
  [state principal for]
  (case principal
    :owner :owner
    :router (let [o (get-in state [:outbox for])]
              (when-not (and o (some? (:origin o)) (= (:conversation o) (get-in state [:router :router :conversation])))
                (refuse :invalid :field :for :message "name a message the controller recorded for the Router, such as :for \"o12\""))
              (:origin o))
    (refuse :forbidden :command :start-worker!)))

(defn- authority
  [state principal for]
  (when for {:for for :origin (request-origin state principal for)}))

(declare fold* worker-of filings followup-ids! followup-fields)

(def effect-order
  "The effects a Worker's end can leave to the controller, in the order it
  runs them: its jobs stop, its wf run closes, the person's working copy moves
  onto what it landed and its workspace goes. Its session is not among them:
  the reaper ends it from the process table, once its turn is over."
  [:stop-jobs :close-wf :advance :retire])

(defn- finished
  [w data]
  (let [owed (cond-> #{}
               (:conversation w) (conj :stop-jobs)
               (:wf-run w) (conj :close-wf)
               (:landed data) (conj :advance)
               (:workspace w) (conj :retire))]
    {:kind :worker-finished :thread (:thread w)
     :data (assoc data :id (:id w) :owes (filterv owed effect-order))}))

(defn obligations
  "The effects finished Worker W still owes, in order: those its end left that
  are not yet done. Its workspace goes at once when it is done; a failed or
  cancelled one's stays to be inspected until its thread is archived."
  [state w]
  (vec (for [kind (:owes w)
             :let [e (get-in w [:effects kind])]
             :when (not (:done e))
             :when (or (not= :retire kind) (= :done (:state w)) (get-in state [:threads (:thread w) :resolved-at]))]
         kind)))

(def deadlines
  "How long a Worker may stay in a state, in ms, before the person is told."
  {:starting 600000 :cancelling 600000})

(defn overdue
  "What to tell the person when Worker W has stayed past the deadline of the
  state it is in at NOW (epoch ms), or nil."
  ([w] (overdue w (System/currentTimeMillis)))
  ([w now]
   (when-let [limit (deadlines (:state w))]
     (when (and (:state-at w) (>= (- now (:state-at w)) limit))
       (let [minutes (quot limit 60000)]
         (case (:state w)
           :starting (format "%s has been starting for %d minutes and its session has not opened." (:id w) minutes)
           :cancelling (format "%s was told to stop %d minutes ago and has not." (:id w) minutes)))))))

(def pause-timing
  "When a paused session resumes, in ms: GRACE after the reset it names, else
  a PROBE after the limit hit, which then repeats while the limit lasts. The
  Router goes first; each Worker paused before another waits STAGGER more, and
  each adds JITTER below that, so they do not all spend the new window at once.
  The timers end at most one pause per STAGGER."
  {:grace-ms 60000 :probe-ms 900000 :stagger-ms 45000 :jitter-ms 30000})

(defn pauses
  "The sessions a usage limit paused, [[subject pause] ...]: \"router\" first,
  then Workers by id. A pause is {:at :until :window :text :resume-at}."
  [state]
  (concat (when-let [p (get-in state [:router :router :paused])] [["router" p]])
          (for [w (sort-by (comp id-order :id) (vals (:workers state))) :when (:paused w)] [(:id w) (:paused w)])))

(defn paused-conversations
  "The conversations whose mail the controller holds while a limit pauses them."
  [state]
  (set (for [[subject _] (pauses state)]
         (if (= "router" subject) (get-in state [:router :router :conversation]) (get-in state [:workers subject :conversation])))))

(defn due
  "The timer commands due in STATE at NOW, epoch ms, each under an id that is a
  function of the timer, so it commits once: the end of a pause of the Router
  or a working Worker."
  [state now]
  (let [last-r (:last-resume state)]
    (if-let [[subject p] (and (or (nil? last-r) (>= now (+' last-r (:stagger-ms pause-timing))))
                              (->> (pauses state)
                                   (filter (fn [[subject p]] (and (>= now (:resume-at p))
                                                                  (or (= "router" subject) (= :working (get-in state [:workers subject :state]))))))
                                   (sort-by (comp :resume-at second))
                                   first))]
      [{:id (str "resume-" subject "-" (:at p)) :command :pause-ended! :args {:subject subject :how :timer :at (:at p)}}]
      [])))

(defn next-due
  "The earliest epoch ms after which `due` on STATE may return a command, or
  nil when no timer is set: what the dispatcher sleeps until when nothing else
  wakes it."
  [state]
  (let [last-r (:last-resume state)
        stagger-until (when last-r (long (min Long/MAX_VALUE (+' last-r (:stagger-ms pause-timing)))))
        pause (for [[subject p] (pauses state)
                    :when (or (= "router" subject) (= :working (get-in state [:workers subject :state])))]
                (if stagger-until (max (:resume-at p) stagger-until) (:resume-at p)))]
    (when (seq pause) (apply min pause))))

(defmethod decide* :timer-fired! [state {{:keys [kind subject since] :as args} :args}]
  (let [moot? (or (not= :notify kind) (= since (get-in state [:notified subject])))]
    {:events (if moot? [] [{:kind :timer-fired :data args}])
     :result subject}))

(defn- resume-at [state subject at until]
  (let [{:keys [grace-ms probe-ms stagger-ms jitter-ms]} pause-timing
        rank (if (= "router" subject)
               0
               (inc (count (remove #(= subject (first %)) (filter #(not= "router" (first %)) (pauses state))))))]
    (long (min Long/MAX_VALUE
               (+' (if until (max until at) (+' at probe-ms))
                   grace-ms (*' rank stagger-ms) (mod (hash [subject at]) jitter-ms))))))

(defmethod decide* :limit-hit! [state {{:keys [subject at until window text]} :args :keys [policy]}]
  (when-not (and (string? subject) (integer? at)) (refuse :invalid :field :at))
  (when-not (or (nil? until) (integer? until)) (refuse :invalid :field :until))
  (let [router? (= "router" subject)
        holder (if router? (get-in state [:router :router]) (get-in state [:workers subject]))
        live? (if router? (some? holder) (= :working (:state holder)))
        alt (when (and (not router?) live? (:quota-failover policy) (nil? (:failover-from holder))
                       (:conversation holder))
              (limits/failover-model (or (:model holder) "claude/claude-opus-5-6") policy))]
    {:events (cond
               (or (not live?) (<= at (or (:limit-seen holder) 0))) []
               alt [{:kind :worker-failed-over :thread (:thread holder)
                     :data {:subject subject :at at :window window
                            :from (or (:model holder) "claude/claude-opus-5-6") :to alt
                            :outbox (next-id state :outbox "o")
                            :conversation (:conversation holder)
                            :text (str "/model " alt "\n\n[Failover] " (limits/label window)
                                       " hit on " (or (:model holder) "claude/claude-opus-5-6")
                                       "; switched to " alt ". Continue where you left off.")}}]
               :else [{:kind :session-paused :thread (:thread holder)
                       :data {:subject subject :at at :until until :window window :text (str text)
                              :resume-at (resume-at state subject at until)}}])
     :result subject}))

(defn- pause-subject
  [state subject]
  (cond (= "router" subject) subject
        (get-in state [:workers subject]) subject
        :else (or (:worker (thread-of state subject)) (refuse :no-worker :thread subject))))

(defn- resume-text [p how]
  (str "[Resumed] " (if (= :now how) "The person resumed you before the reset." "The usage limit has reset.")
       " Your last turn stopped at the " (limits/label (:window p)) " at " (limits/clock (:at p))
       ". Continue where you left off. Messages held while you were paused come with this one, oldest first."))

(defn- pause-ended
  [state subject p how]
  (let [w (get-in state [:workers subject])
        conversation (if (= "router" subject) (get-in state [:router :router :conversation]) (:conversation w))
        continue? (and (not= :cancel how) conversation (or (= "router" subject) (= :working (:state w))))]
    {:kind :session-resumed :thread (:thread w)
     :data (cond-> {:subject subject :how how :at (:at p)}
             continue? (assoc :outbox (next-id state :outbox "o") :conversation conversation :text (resume-text p how)))}))

(defmethod decide* :pause-ended! [state {{:keys [subject how at]} :args :keys [principal]}]
  (let [how (keyword how)
        subject (pause-subject state subject)
        p (first (keep (fn [[s p]] (when (= subject s) p)) (pauses state)))]
    (when-not (#{:timer :now :cancel} how) (refuse :invalid :field :how))
    (when (and (= :timer how) (not= :controller principal)) (refuse :forbidden :command :pause-ended! :how how))
    (when (and (= :router principal) (= "router" subject)) (refuse :forbidden :command :pause-ended! :subject subject))
    (cond (and (nil? p) (not= :timer how))
          (refuse :not-paused :subject subject :message (str (if (= "router" subject) "the Router" subject) " is not paused"))
          (or (nil? p) (and at (not= at (:at p)))) {:events [] :result subject}
          :else {:events [(pause-ended state subject p how)] :result subject})))

(defn pause-line
  "How a view says pause P: paused until 15:20, 5-hour limit."
  [{:keys [until resume-at window]}]
  (if until
    (format "paused until %s, %s" (limits/clock until) (limits/label window))
    (format "paused at the %s, trying again at %s" (limits/label window) (limits/clock resume-at))))

(defn router-view
  "The Router as views show it: {:paused P :line text} while a limit pauses it."
  [state]
  (when-let [p (get-in state [:router :router :paused])]
    {:paused p :line (str "Router " (pause-line p))}))

(defn- owed-effect!
  [state worker kind]
  (let [w (or (get-in state [:workers worker]) (refuse :no-such-worker :worker worker))]
    (when-not (some #{kind} (:owes w)) (refuse :not-owed :worker worker :kind kind))
    w))

(defmethod decide* :effect-done! [state {{:keys [worker kind]} :args}]
  (let [w (owed-effect! state worker kind)]
    {:events (if (get-in w [:effects kind :done]) [] [{:kind :effect-done :thread (:thread w) :data {:worker worker :kind kind}}])
     :result kind}))

(defn- clearing
  [state principal thread for new]
  (let [t (thread-of state thread)
        old (some->> (thread-worker state thread) (get (:workers state)))]
    (when (and old (not (session-ended? old)))
      (refuse :thread-has-worker :thread thread :worker (:id old)
              :message (str thread " has Worker " (:id old) " running; cancel it first, or steer it")))
    (cond-> []
      (:resolved-at t) (conj {:kind :thread-reopened :thread thread :data (or (authority state principal for) {})})
      old (conj (finished old (merge {:state :failed :reason (str "Replaced by " new (when for (str " as " for " asked")))}
                                     (authority state principal for)))))))

(defn- router-summary
  "{:summary row} telling the Router TEXT with its next batch, or nil without a
  Router. The row takes the outbox id after the first TAKEN ones."
  [state text & [taken]]
  (when-let [conversation (get-in state [:router :router :conversation])]
    {:summary {:outbox (next-id (update-in state [:counters :outbox] (fnil + 0) (or taken 0)) :outbox "o")
               :conversation conversation :text text}}))

(defn- worker-model
  [state {:keys [model replaces]} policy]
  (cond (nil? model) (when replaces (get-in state [:workers replaces :model]))
        (some #{model} (:worker-models policy)) model
        :else (refuse :invalid :field :model
                      :message (str "unknown model " (pr-str model) "; allowed: "
                                    (if (seq (:worker-models policy)) (str/join ", " (:worker-models policy)) "none, add it to :worker-models in policy.edn")))))

(defmethod decide* :start-worker! [state {{:keys [thread workflow brief repo check bench repro for replaces accepts said] :as args} :args :keys [token-hash policy requires principal]}]
  (let [id (next-id state :workers "W")
        t (thread-of state thread)
        _ (when (and replaces (not= replaces (:worker t)))
            (refuse :invalid :field :replaces :message (str replaces " is not " thread "'s Worker")))
        origin (request-origin state principal for)
        cleared (clearing state principal thread for id)
        state (reduce fold* state cleared)
        t (thread-of state thread)
        policy (merge default-policy policy)
        model (worker-model state args policy)]
    (when-not (keyword? workflow) (refuse :invalid :field :workflow))
    (when (str/blank? brief) (refuse :invalid :field :brief))
    (when (str/blank? repo) (refuse :invalid :field :repo :message "start-worker! needs :project or :repo"))
    (doseq [flag requires]
      (when (str/blank? (get args flag)) (refuse :invalid :field flag :message (str (name workflow) " needs " flag))))
    (when (and accepts (= :router principal) (nil? for))
      (refuse :invalid :field :for :message "the Router accepts a follow-up for a message of the person's: pass :for, such as \"o12\""))
    (let [worker (cond-> {:id id :generation (inc (count (:history t))) :workflow workflow :brief brief :repo repo
                          :origin origin}
                   check (assoc :check check) bench (assoc :bench bench) repro (assoc :repro repro) model (assoc :model model))
          reason (blocked-by state policy (assoc worker :thread thread))]
      {:events (cond-> (into cleared
                             [{:kind :worker-started :thread thread
                               :data (cond-> (assoc worker :state (if reason :queued :starting) :queued-reason reason)
                                       (and said (not (false? (:router-enabled policy))))
                                       (merge (router-summary state (format "[%s from %s reopened it; %s took it] %s" thread (name (:origin said)) id (:text said)))))}
                              {:kind :token-issued :thread thread :data {:hash token-hash :principal [:worker id]}}])
                 accepts (conj (let [ids (followup-ids! state accepts)]
                                 {:kind :followup-triaged :thread (get-in state [:followups (first ids) :thread])
                                  :data (merge {:ids ids :to :accepted :by principal :into-thread thread :into-worker id}
                                               (authority state principal for))})))
       :result (cond-> {:id id :state (if reason :queued :starting)} reason (assoc :reason reason))})))

(defn closed?
  "Whether THREAD has no Worker that can take a message, not even once resumed,
  so that one has to be started for it."
  [state thread]
  (let [w (get-in state [:workers (thread-worker state thread)])]
    (or (nil? w)
        (and (session-ended? w)
             (or (not= :working (:state w)) (= :missing (get-in w [:health :workflow :status])))))))

(defn- refuse-unstarted
  [state error thread]
  (let [w (thread-worker state thread)]
    (refuse error :thread thread
            :message (if w
                       (str thread "'s Worker " w " has not started yet; send this again once it runs")
                       (str thread " has no running Worker; start one")))))

(defn- thread-facts
  [state t]
  (when-let [{:keys [id landed reason last-note] outcome :state} (get-in state [:workers (peek (:history t))])]
    (let [last-note (or last-note
                        (when-let [s (:summary t)]
                          (when (str/starts-with? s (str id " "))
                            (second (re-find #"(?s)\. Last note: (.*)" s)))))]
      (str "Thread facts from the controller, not retyped: the last Worker was " id ", " (name outcome)
           (when landed (str ", landed change " landed))
           (when-not (str/blank? reason) (str " (" reason ")"))
           "."
           (when-not (str/blank? last-note) (str " Its last note: " last-note))))))

(defn- brief-text
  [{:keys [id thread brief workflow origin repo]} facts wf-run workspace wf-brief]
  (str/join "\n\n" (remove nil? [(format "[%s brief for %s]" thread id)
                                 brief
                                 facts
                                 (format "Requested from %s." (some-> origin name))
                                 (format "You are Worker %s of thread %s. Your wf run is %s (%s workflow; WF_RUN is set, so `wf status` shows it). Use (super-ask! ...) when you need the person and (super-done! {:followups [...]}) when the run is done, naming what is left, or [] when nothing is."
                                         id thread wf-run (name workflow))
                                 wf-brief
                                 (format "Work only in your jj workspace %s, your current directory. %s is the main checkout: read it if you need to, but do not edit it. Its working-copy change is described [<thread>] wip(<worker>) so jj log shows whose it is; commit your work there with a real description that starts with [<thread>], as in jj commit -m '[T12] varv super: ...' (landing adds the prefix to any that lack it): (super-done!) lands it on the tip of the person's line and removes the workspace. When it returns :conflicts instead, resolve them in your workspace and call it again."
                                         workspace repo)])))

(defn- worker-of
  ([state worker] (or (get-in state [:workers worker]) (refuse :no-such-worker :worker worker)))
  ([state worker states]
   (let [w (worker-of state worker)]
     (when-not (states (:state w)) (refuse :not-active :worker worker :state (:state w)))
     w)))

(defmethod decide* :promote-worker! [state {:keys [token-hash policy]}]
  (if-let [w (next-queued state (merge default-policy policy))]
    {:events [{:kind :worker-promoted :thread (:thread w) :data {:id (:id w)}}
              {:kind :token-issued :thread (:thread w) :data {:hash token-hash :principal [:worker (:id w)]}}]
     :result (:id w)}
    {:events [] :result nil}))

(defmethod decide* :worker-prepared! [state {{:keys [worker] :as args} :args}]
  (let [w (worker-of state worker)]
    (cond (active-states (:state w))
          {:events [{:kind :worker-prepared :thread (:thread w) :data args}] :result worker}

          (and (#{:done :failed :cancelled} (:state w)) (nil? (:workspace w)) (nil? (:wf-run w)) (nil? (:conversation w)))
          (let [owes (get-in (finished (merge w (dissoc args :worker)) (select-keys w [:landed])) [:data :owes])]
            {:events [{:kind :worker-prepared :thread (:thread w) :data (assoc args :owes owes)}] :result worker})

          :else (refuse :not-active :worker worker :state (:state w)))))

(defmethod decide* :worker-running! [state {{:keys [worker conversation wf-run workspace buffer started-at wf-brief]} :args}]
  (let [w (or (get-in state [:workers worker]) (refuse :no-such-worker :worker worker))]
    (when-not (= :starting (:state w)) (refuse :not-starting :worker worker :state (:state w)))
    {:events [{:kind :worker-running :thread (:thread w)
               :data {:id worker :conversation conversation :wf-run wf-run :workspace workspace :buffer buffer :started-at started-at
                      :outbox (next-id state :outbox "o") :text (brief-text w (thread-facts state (thread-of state (:thread w))) wf-run workspace wf-brief)}}]
     :result worker}))

(def finish-needs-followups
  "Why a Worker's finish without :followups is refused, and how to say it."
  (str "say what is left with :followups, a vector of follow-ups {:title :why :brief :severity}, or [] when nothing is: "
       "(super-done! {:followups []}) or (super-failed! \"why\" {:followups [...]}). "
       "A REPL loaded before this rule has no such option; call (super-call! :finish-worker! {:state-after :done :followups []}) instead."))

(def max-worker-followups
  "The most follow-ups one Worker may file across super-followup! and finish,
  so Workers bundle related leftovers and skip low-value nits."
  3)

(defn finish-followups!
  "The follow-ups a finish by PRINCIPAL with ARGS files, checked, or a
  refusal: a Worker's finish names them in :followups, possibly [], so none
  hides in its last message's prose (T495). Others' finishes file none."
  [principal {:keys [followups] :as args}]
  (when (and (vector? principal) (= :worker (first principal)))
    (when-not (and (contains? args :followups) (sequential? followups))
      (refuse :invalid :field :followups :message finish-needs-followups))
    (when (> (count followups) max-worker-followups)
      (refuse :invalid :field :followups
              :message (str "at most " max-worker-followups " follow-ups per Worker; bundle related items or omit low-value nits")))
    (mapv followup-fields followups)))

(def unfinished-wf
  "The wf run statuses a :done finish may not land past: its gates have not
  passed, so the checks and review would be advisory (f58)."
  #{:active :blocked})

(defn- override-option?
  [option]
  (boolean (re-find #"(?i)^\s*land with override\b" (str (:label option)))))

(defn override-approval
  "The id of the ask on which the person let WORKER land past its wf gate, or
  nil. Only their newest reply to WORKER's asks that offered an override
  counts, so a later no takes an earlier yes back."
  [state worker]
  (let [offers (into {} (filter (fn [[_ a]] (and (= worker (:worker a)) (some override-option? (:options a))))) (:asks state))
        {:keys [picks answers dismiss]} (->> (vals (:replies state))
                                             (filter #(some offers (concat (keys (:picks %)) (keys (:answers %)) (:dismiss %))))
                                             (sort-by :seq) last)
        yes? (fn [[ask option]]
               (override-option? (some #(when (= option (:id %)) %) (:options (offers ask)))))]
    (when-let [picked (seq (filter (comp offers key) picks))]
      (when (and (every? yes? picked) (not-any? offers (concat (keys answers) dismiss)))
        (key (first picked))))))

(defn landing-gate!
  "Refuse a :done finish by PRINCIPAL with ARGS while :wf-status, the status of
  the Worker's wf run, is unfinished-wf. A run that is done or abandoned, or a
  Worker without one, lands. The person or the controller may land anyway with
  an :override that says why; a Worker may not override its own gate, but lands
  past it with APPROVED, its override-approval. Returns why the gate was passed
  over, or nil when it was not."
  [principal {:keys [state-after wf-run wf-status override]} approved]
  (let [by-worker? (and (vector? principal) (= :worker (first principal)))]
    (when (and by-worker? (some? override))
      (refuse :forbidden :field :override :message "only the person overrides a Worker's wf gate"))
    (if-not (and (= :done (keyword state-after)) (unfinished-wf wf-status))
      (some->> override (str "wf gate overridden: "))
      (cond (not (str/blank? override)) (str "wf gate overridden: " override)
            approved (str "wf gate overridden: the person picked it on " approved)
            :else (refuse :wf-unfinished :wf-run wf-run :status wf-status
                          :message (str "wf run " wf-run " is " (name wf-status) ": pass its gates (wf status, wf attest) before super-done!, "
                                        "or ask the person: when they pick an option labelled \"Land with override\", super-done! lands past them"))))))

(declare check-worker-filings! filings normalize-title)

(defn landing-queued
  "What a finish returns while Worker WORKER's landing waits for its merge check."
  [worker]
  {:landing :queued :worker worker
   :todo "The merge train lands your commits once its check passes, which finishes you. End your turn and leave the workspace as it is: a conflict or a failed check comes back as mail, and only then call (super-done!) again."})

(defn landing?
  "Whether the landing of WORKER queued by event SEQ is still wanted: it has not
  ended, and neither has the Worker been cancelled or finished otherwise."
  [state worker seq]
  (and (some? seq) (= seq (get-in state [:workers worker :landing :seq]))))

(defmethod decide* :finish-worker! [state {{:keys [worker state-after reason landed followups onto] :as args} :args :keys [principal queue?]}]
  (let [w (or (get-in state [:workers worker]) (refuse :no-such-worker :worker worker))
        by-worker? (and (vector? principal) (= :worker (first principal)))]
    (when (= :cancelling (:state w)) (refuse :cancelling :worker worker))
    (when-not (#{:done :failed} state-after) (refuse :invalid :field :state-after))
    (when (#{:done :failed :cancelled} (:state w)) (refuse :already-finished :worker worker))
    (let [overridden (landing-gate! principal (assoc args :wf-run (:wf-run w)) (override-approval state worker))
          reason (or reason overridden)
          checked (finish-followups! principal args)
          _ (when by-worker? (check-worker-filings! state worker checked))
          followups (when by-worker? (vec followups))]
      (cond (not queue?)
            {:events (conj (filings state (:thread w) worker followups)
                           (finished w (cond-> {:state state-after :reason reason}
                                         (and landed (= :done state-after)) (assoc :landed landed))))
             :result worker}

            (:landing w) {:events [] :result (landing-queued worker)}

            :else
            {:events [{:kind :landing-queued :thread (:thread w)
                       :data {:id worker :onto onto :reason reason :followups followups}}]
             :result (landing-queued worker)}))))

(defmethod decide* :landing-ended! [state {{:keys [worker seq landed failed]} :args}]
  (let [w (get-in state [:workers worker])
        {:keys [reason followups]} (:landing w)]
    {:events (cond (not (landing? state worker seq)) []
                   failed [{:kind :landing-failed :thread (:thread w)
                            :data (cond-> {:id worker :reason failed}
                                    (:conversation w)
                                    (assoc :outbox (next-id state :outbox "o") :conversation (:conversation w)
                                           :text (str "[Not landed] " failed)))}]
                   :else (let [open-titles (into #{} (for [f (vals (:followups state))
                                                           :when (#{:proposed :deferred} (:state f))]
                                                       (normalize-title (:title f))))
                               fresh (filterv #(not (contains? open-titles (normalize-title (:title %)))) followups)]
                           (conj (filings state (:thread w) worker fresh)
                                 (finished w (cond-> {:state :done :reason reason} landed (assoc :landed landed))))))
     :result worker}))

(defmethod decide* :cancel! [state {{:keys [reason for] :as args} :args :keys [principal]}]
  (let [thread (target-thread state args)
        worker (or (thread-worker state thread) (refuse :no-worker :thread thread :message (str thread " has no Worker to cancel")))
        w (get-in state [:workers worker])]
    (when-not (#{:queued :starting :working} (:state w)) (refuse :not-running :worker worker))
    (when (str/blank? reason) (refuse :invalid :field :reason))
    {:events [{:kind :cancel-requested :thread (:thread w)
               :data (merge {:id worker :reason reason} (authority state principal for)
                            (when (:conversation w)
                              {:outbox (next-id state :outbox "o") :conversation (:conversation w)
                               :text (str "[Cancelled] " reason)}))}]
     :result worker}))

(defn cancel-owed?
  "Whether Worker W's session has yet to take its cancellation."
  [state w]
  (boolean (some #(and (= :cancel (:delivery %)) (= (:conversation w) (:conversation %)) (#{:pending :sent} (:state %)))
                 (vals (:outbox state)))))

(defmethod decide* :cancel-delivered! [state {{:keys [worker]} :args}]
  (let [w (get-in state [:workers worker])]
    (when-not (= :cancelling (:state w)) (refuse :not-cancelling))
    {:events [(finished w {:state :cancelled :reason (:cancel-reason w)})]
     :result worker}))

(defn- launching?
  [jobs]
  (some #(= :starting (:state %)) jobs))

(defn cancel-plan
  "The effects that move :cancelling Worker W on, from OBS, what the controller
  just read: :agent, its live session or nil, and :jobs. Each is [kind x]:
  [:command cmd] commits CMD as the controller, [:job/stop job] stops a running
  job and records its exit, or is false when it cannot, and [:promote] lets a
  queued Worker take the slot. A command without :id gets a fresh one; its
  decide is a no-op when it would change nothing. The controller performs them
  in order and stops at a stop that fails, so the cancel completes only once
  every running job stopped. Returns [] when the cancel waits on the session to
  take it or on a job that is still :starting."
  [state w {:keys [agent jobs]}]
  (let [stops (mapv #(vector :job/stop %) (filter #(= :running (:state %)) jobs))]
    (if (and (or (not agent) (not (cancel-owed? state w))) (not (launching? jobs)))
      (conj stops
            [:command {:id (str "cancelled-" (:id w)) :command :cancel-delivered! :args {:worker (:id w)}}]
            [:promote])
      stops)))

(def ^:private troubles #{:needs-human :session-ended})

(defn health
  "Worker W's health at NOW from OBS, what the controller just read from the
  world: :agent ({:pid :start} of its live session, or nil), :jobs, :wf
  ({:status :phase} of its wf run, or nil), :repl? (whether its REPL answers)
  and :waits, the milliseconds each sent row's file has waited in its mailbox,
  by row id; a row the session took has none. A row sent to a live Worker that
  waits LIMIT-MS or longer is stuck. A :needs-human or :session-ended the
  last pass did not see is :tentative; `trouble` counts it from the next."
  [state w {:keys [agent jobs wf repl? waits]} now limit-ms]
  (let [unidentified (first (filter #(#{:unknown :lost} (:state %)) jobs))
        stale (when repl?
                (->> (vals (:outbox state))
                     (filter #(and (= :sent (:state %)) (= (:conversation w) (:conversation %))))
                     (keep #(when-let [ms (get waits (:id %))] (when (>= ms limit-ms) (assoc % :waited ms))))
                     (sort-by :waited >) first))
        [classification problem]
        (cond (= :queued (:state w)) [:waiting]
              unidentified [:needs-human (format "Job %s can no longer be identified as the process that started it; check it before anything kills or reruns it."
                                                 (:id unidentified))]
              (= :missing (:status wf)) [:needs-human (format "Its wf run %s is missing, so it cannot be resumed." (:wf-run w))]
              (and agent (not repl?)) [:needs-human (format "Its session (pid %s) is alive but its REPL does not answer." (:pid agent))]
              stale [:needs-human (format "Delivery %s has waited %d min in its mailbox while the Worker runs; it is not taking messages."
                                          (:id stale) (quot (:waited stale) 60000))]
              agent [(if (and (waiting? state w) (not (:busy agent))) :waiting :running)]
              (#{:working :cancelling} (:state w))
              [:session-ended (format "Its session ended. Resume it with u in the Inbox or varv inbox resume %s." (:thread w))]
              :else [:starting])
        same? (= [classification problem] [(get-in w [:health :classification]) (get-in w [:health :problem])])]
    (cond->
     {:at now :process (select-keys agent [:pid :start]) :repl (boolean repl?)
      :busy (boolean (:busy agent)) :prompted-at (:prompted-at agent)
      :workflow wf :classification classification :problem problem
      :since (if same? (or (get-in w [:health :since]) now) now)
      :oldest-unacked (some->> (vals (:outbox state))
                               (filter #(and (= (:thread w) (:thread %)) (#{:pending :sent} (:state %))))
                               (sort-by (comp id-order :id)) first :id)
      :oldest-stopped-ask (some->> (vals (:asks state)) (filter #(and (= (:thread w) (:thread %)) (= :open (:state %)) (:stopped %))) (sort-by :seq) first :seq)
      :jobs (mapv #(select-keys % [:id :state :pid :start]) jobs)}
     (and (troubles classification) (not= classification (get-in w [:health :classification])))
     (assoc :tentative true))))

(defn trouble
  "The problem class of Worker W's health, :needs-human or :session-ended,
  once two health passes in a row saw it, else nil."
  [w]
  (when-not (get-in w [:health :tentative])
    (troubles (get-in w [:health :classification]))))

(defn health-changed?
  "Whether HEALTH, a new observation of Worker W, says anything W's stored
  health does not. Its :at alone is no change."
  [w health]
  (not= (dissoc health :at) (dissoc (:health w) :at)))

(defn- event-ms
  [at]
  (cond (number? at) (long at)
        (string? at) (try (.toEpochMilli (java.time.Instant/parse at)) (catch Exception _ nil))))

(defn answered-in-chat
  "The ids of Worker W's open asks that the person answered in its chat: asks
  opened before PROMPTED-AT, the epoch ms of the last prompt the person typed
  into W's session. Such a turn answers them, though no reply was sent."
  [state w prompted-at]
  (when (and prompted-at (= :working (:state w)))
    (->> (vals (:asks state))
         (filter #(and (= (:id w) (:worker %)) (= :open (:state %))
                       (some-> (:opened-at %) (< prompted-at))))
         (sort-by :seq) (mapv :id) not-empty)))

(defmethod decide* :health! [state {{:keys [worker health at]} :args}]
  (let [w (worker-of state worker)
        answered (answered-in-chat state w (:prompted-at health))]
    {:events (cond-> [{:kind :health-observed :data {:worker worker :health health :at at}}]
               answered (conj {:kind :asks-answered-in-chat :thread (:thread w)
                               :data {:worker worker :asks answered :prompted-at (:prompted-at health)}}))
     :result worker}))

(defmethod decide* :machine-observed! [_ {:keys [args]}]
  {:events [{:kind :machine-observed :data args}] :result nil})

(defn- rebooted-jobs
  [w]
  (keep #(when (= :rebooted (:state %)) (:id %)) (get-in w [:health :jobs])))

(declare pause-ended)

(defn auto-resume?
  "Whether the controller resumes Worker W itself: two health passes in a row
  found its session gone, with nothing else wrong, and it has not used up
  POLICY's :auto-resumes. Past them it waits for the person, who is notified."
  [w policy]
  (and (= :working (:state w)) (session-ended? w) (= :session-ended (trouble w))
       (< (:auto-resumes w 0) (:auto-resumes (merge default-policy policy)))))

(defmethod decide* :resume! [state {{:keys [thread]} :args :keys [token-hash policy principal]}]
  (let [t (thread-of state thread)
        w (or (get-in state [:workers (:worker t)]) (refuse :no-worker :thread thread))
        rebooted (rebooted-jobs w)
        auto? (= :controller principal)]
    (when (and auto? (not (auto-resume? w policy)))
      (refuse :not-auto :worker (:id w) :message (str (:id w) " is not a Worker the controller resumes")))
    (if (and (:paused w) (= :working (:state w)) (not (session-ended? w)))
      {:events [(pause-ended state (:id w) (:paused w) :now)] :result (:id w)}
      (do
        (when-not (and (session-ended? w) (= :working (:state w)))
          (refuse :not-ended :worker (:id w) :message (str (:id w) "'s session has not ended")))
        (when (= :missing (get-in w [:health :workflow :status]))
          (refuse :wf-missing :worker (:id w) :message (str (:id w) "'s wf run " (:wf-run w) " is missing, so it cannot be resumed")))
        (when-let [reason (blocked-by state (merge default-policy policy) w)]
          (refuse :cap-full :message (str reason "; resume " thread " when one finishes")))
        {:events (cond-> [{:kind :worker-resumed :thread thread
                           :data {:id (:id w) :outbox (next-id state :outbox "o") :conversation (:conversation w) :auto auto?
                                  :text (str "[Recovery] Your session ended and " (if auto? "varv" "the person") " resumed it. Continue the existing wf run " (:wf-run w)
                                             " and conversation. Inspect existing jobs before acting; do not relaunch surviving jobs."
                                             (when (seq rebooted)
                                               (str " The machine rebooted, so jobs " (str/join ", " rebooted) " died unfinished; do not wait on them, and rerun one only if you still need it, mindful of resources.")))}}
                          {:kind :token-issued :thread thread :data {:hash token-hash :principal [:worker (:id w)]}}]
                   (:paused w) (conj (pause-ended state (:id w) (:paused w) :cancel)))
         :result (:id w)}))))

(defn- deliverable?
  [w]
  (and (= :working (:state w)) (not (str/blank? (:conversation w)))))

(defn- deliverable-worker! [w]
  (when-not (deliverable? w) (refuse :not-running :worker (:id w)))
  w)

(defn- resuming
  [state cmd thread]
  (let [w (get-in state [:workers (:worker (thread-of state thread))])
        events (when (and w (= :working (:state w)) (session-ended? w))
                 (cond-> (:events (decide* state (assoc cmd :command :resume! :args {:thread thread})))
                   (:resolved-at (thread-of state thread)) (conj {:kind :thread-reopened :thread thread :data {}})))]
    [(vec events) (reduce fold* state events)]))

(defmethod decide* :steer! [state {{:keys [text for] :as args} :args :keys [principal] :as cmd}]
  (let [thread (target-thread state args)
        t (thread-of state thread)
        w (or (get-in state [:workers (:worker t)]) (refuse-unstarted state :no-worker thread))
        _ (when (str/blank? text) (refuse :invalid :field :text))
        [resumed state] (resuming state cmd thread)
        w (deliverable-worker! (get-in state [:workers (:id w)]))]
    {:events (into (vec resumed)
                   [{:kind :worker-steered :thread thread
                     :data (merge {:worker (:id w) :text text :outbox (next-id state :outbox "o")
                                   :conversation (:conversation w)
                                   :mailbox-text (str "[Steering] " text (some->> (thread-facts state t) (str "\n\n")))}
                                  (authority state principal for))}])
     :result (cond-> {:worker (:id w)} (seq resumed) (assoc :resumed true))}))

(defmethod decide* :job-exited! [state {{:keys [worker job exit log seen tail]} :args}]
  (let [w (or (get-in state [:workers worker]) (refuse :no-such-worker :worker worker))]
    (when-not (and (string? job) (not (str/blank? job)) (integer? exit) (string? log) (:conversation w))
      (refuse :invalid :field :job))
    (if (get-in w [:jobs job])
      {:events [] :result job}
      (let [header (str "[Job " job " exited with status " exit ". Log: " log "]")
            msg (if (and (string? tail) (not (str/blank? tail)))
                  (str header "\n" tail)
                  header)]
        {:events [{:kind :job-exited :thread (:thread w)
                   :data (cond-> {:worker worker :job job :exit exit :log log}
                           (not seen) (assoc :outbox (next-id state :outbox "o") :conversation (:conversation w)
                                             :text msg))}]
         :result job}))))

(def ask-text-max
  "The longest ask :text: one line the person can decide from at a glance.
  Reasoning, evidence and risk go in :details or the :evidence file."
  160)

(def reversibility-classes
  "Choice Contract reversibility classes for asks."
  #{:undoable :rollback :irreversible})

(defmethod decide* :ask! [state {{:keys [thread worker kind text options recommended stopped supersedes revision evidence-sha details evidence reversibility default ttl-s assumptions]} :args}]
  (let [t (thread-of state thread)
        worker (or worker (:worker t))
        open (open-asks state thread)]
    (when-not (#{:question :action :review} kind) (refuse :invalid :field :kind))
    (when (str/blank? text) (refuse :invalid :field :text))
    (when (or (str/includes? (str/trim text) "\n") (> (count (str/trim text)) ask-text-max))
      (refuse :invalid :field :text :message (str "an ask's :text is one line of at most " ask-text-max " characters; put the rest in :details or an :evidence file")))
    (when (and (= :review kind) (str/blank? revision))
      (refuse :invalid :field :revision :message "a review ask names the revision to approve"))
    (when (and (seq options) (not (apply distinct? (map :id options))))
      (refuse :invalid :field :options :message "ask option ids must be distinct"))
    (when (and (some? reversibility) (not (reversibility-classes (keyword reversibility))))
      (refuse :invalid :field :reversibility :message "reversibility must be :undoable, :rollback, or :irreversible"))
    (when (and (some? default) (seq options) (not (some #(= default (:id %)) options)))
      (refuse :invalid :field :default :message "ask :default must match an option :id"))
    (when (and (some? ttl-s) (not (and (integer? ttl-s) (pos? ttl-s))))
      (refuse :invalid :field :ttl-s :message "ask :ttl-s must be a positive integer of seconds"))
    (when-not (= worker (:worker t)) (refuse :no-active-worker :thread thread))
    (let [ws (get-in state [:workers worker :state])]
      (when (= :cancelling ws) (refuse :cancelling :worker worker :message (str worker " is being cancelled")))
      (when-not (#{:starting :working} ws) (refuse :no-active-worker :thread thread)))
    (doseq [a supersedes] (when-not (open a) (refuse :no-such-ask :ask a)))
    (let [id (next-id state :asks "a")
          clean-assumptions (when (sequential? assumptions)
                              (->> assumptions (map #(str/trim (str %))) (remove str/blank?) vec not-empty))]
      {:events [{:kind :ask-opened :thread thread
                 :data (cond-> {:id id :worker worker :kind kind :text (str/trim text) :options (vec options)
                                :stopped (boolean stopped) :supersedes (vec supersedes)}
                         recommended (assoc :recommended recommended)
                         (not (str/blank? details)) (assoc :details (str/trim details))
                         (not (str/blank? evidence)) (assoc :evidence (str/trim evidence))
                         (some? reversibility) (assoc :reversibility (keyword reversibility))
                         (some? default) (assoc :default default)
                         (some? ttl-s) (assoc :ttl-s ttl-s)
                         clean-assumptions (assoc :assumptions clean-assumptions)
                         (= :review kind) (assoc :revision revision :evidence-sha evidence-sha))}]
       :result id})))

(defmethod decide* :reply! [state {{:keys [thread asks-version picks answers note dismiss]} :args :keys [id] :as cmd}]
  (let [t (thread-of state thread)
        open (open-asks state thread)]
    (when (not= asks-version (:asks-version t))
      (refuse :stale :current (:asks-version t) :asks (vec (sort-by :seq (vals open)))))
    (doseq [[ask option] picks]
      (let [a (or (open ask) (refuse :no-such-ask :ask ask))]
        (when-not (some #(= option (:id %)) (:options a)) (refuse :no-such-option :ask ask :option option))))
    (doseq [[ask text] answers]
      (when-not (open ask) (refuse :no-such-ask :ask ask))
      (when (str/blank? text) (refuse :invalid :field :answers :ask ask)))
    (doseq [ask dismiss] (when-not (open ask) (refuse :no-such-ask :ask ask)))
    (let [dismiss-set (set dismiss)]
      (doseq [ask (concat (keys picks) (keys answers))]
        (when (contains? dismiss-set ask)
          (refuse :invalid :field :dismiss :ask ask :message (str "ask " ask " cannot be both answered and dismissed")))))
    (when (and (empty? picks) (empty? answers) (empty? dismiss) (str/blank? note)) (refuse :invalid :field :picks))
    (when-not (:worker t) (refuse-unstarted state :no-active-worker thread))
    (let [[resumed state] (resuming state cmd thread)
          reply (cond-> {:id id :thread thread :worker (:worker t) :picks (or picks {}) :note (or note "")
                         :dismiss (set dismiss)}
                  (seq answers) (assoc :answers (into {} (map (fn [[a s]] [a (str/trim s)])) answers)))
          outbox (next-id state :outbox "o")]
      {:events (conj resumed
                     {:kind :reply-sent :thread thread
                      :data (assoc reply :outbox outbox
                                   :conversation (get-in state [:workers (:worker t) :conversation])
                                   :text (reply-text state reply))})
       :result id})))

(defmethod decide* :approve! [state {{:keys [thread ask revision evidence-sha current-sha]} :args :keys [id] :as cmd}]
  (let [t (thread-of state thread)
        open (open-asks state thread)
        a (get open ask)
        stale (fn [why] (refuse :stale :message why :current (:asks-version t) :asks (vec (sort-by :seq (vals open)))))]
    (cond (not= :review (:kind a)) (stale "no open review ask by that id")
          (not= revision (:revision a)) (stale (str "the review is of revision " (:revision a)))
          (not= evidence-sha (:evidence-sha a)) (stale "the review's evidence is not the one you saw")
          (not= current-sha (:evidence-sha a)) (stale "the evidence changed since the review was asked"))
    (when-not (:worker t) (refuse :no-active-worker :thread thread))
    (let [[resumed state] (resuming state cmd thread)
          reply {:id id :thread thread :worker (:worker t) :picks {} :note "" :dismiss #{} :approved {ask revision}}]
      {:events (conj resumed
                     {:kind :reply-sent :thread thread
                      :data (assoc reply :outbox (next-id state :outbox "o")
                                   :conversation (get-in state [:workers (:worker t) :conversation])
                                   :text (reply-text state reply))})
       :result id})))

(defn- dismissal
  [state thread id]
  (let [t (thread-of state thread)
        open (open-asks state thread)]
    (when (and (seq open) (:worker t))
      (let [reply {:id id :thread thread :worker (:worker t) :picks {} :note "" :dismiss (set (keys open))}]
        {:kind :reply-sent :thread thread
         :data (assoc reply :outbox (next-id state :outbox "o")
                      :conversation (get-in state [:workers (:worker t) :conversation])
                      :text (reply-text state reply))}))))

(defmethod decide* :draft! [state {{:keys [thread pick answer note]} :args}]
  (let [t (thread-of state thread)
        current (:asks-version t)
        draft (or (:draft t) {:picks {} :note "" :asks-version current})]
    (when-let [[ask] answer]
      (when (not= current (:asks-version draft))
        (refuse :stale :message "Draft is stale; clear it before answering again" :current current))
      (or (get (open-asks state thread) ask) (refuse :no-such-ask :ask ask)))
    (when-let [[ask option] pick]
      (when (not= current (:asks-version draft))
        (refuse :stale :message "Draft is stale; clear it before choosing again" :current current))
      (let [a (or (get (open-asks state thread) ask) (refuse :no-such-ask :ask ask))]
        (when-not (some #(= option (:id %)) (:options a)) (refuse :no-such-option :ask ask :option option))))
    (let [draft (cond-> draft
                  pick (assoc-in [:picks (first pick)] (second pick))
                  answer (as-> d (let [[ask text] answer text (str/trim (str text))]
                                   (if (str/blank? text)
                                     (let [d (update d :answers dissoc ask)] (if (empty? (:answers d)) (dissoc d :answers) d))
                                     (assoc-in d [:answers ask] text))))
                  note (assoc :note (str/trim (str note))))]
      {:events [(if (and (empty? (:picks draft)) (empty? (:answers draft)) (str/blank? (:note draft)))
                  {:kind :draft-discarded :data {:thread thread}}
                  {:kind :draft-saved :data {:thread thread :draft draft}})]
       :result draft})))

(defmethod decide* :discard-draft! [state {{:keys [thread]} :args}]
  (thread-of state thread)
  {:events [{:kind :draft-discarded :data {:thread thread}}] :result thread})

(defmethod decide* :dismiss! [state {{:keys [thread]} :args :keys [id]}]
  {:events (filterv some? [(dismissal state thread id)]) :result thread})

(defmethod decide* :read! [state {{:keys [threads read]} :args}]
  (let [ts (mapv #(thread-of state %) threads)]
    {:events (vec (for [t ts :when (= (boolean read) (unread? t))]
                    {:kind :thread-read :data {:thread (:id t) :seq (if read (or (:milestone-seq t) 0) 0)}}))
     :result (mapv :id ts)}))

(defmethod decide* :archive! [state {{:keys [thread]} :args :keys [id]}]
  (let [queued (some #(when (and (= thread (:thread %)) (= :queued (:state %))) %) (vals (:workers state)))]
    {:events (filterv some? [(dismissal state thread id)
                             (when queued (finished queued {:state :cancelled :reason "thread archived"}))
                             {:kind :thread-resolved :thread thread :data {}}])
     :result thread}))

(def ^:private number-words
  (merge (zipmap ["zero" "one" "two" "three" "four" "five" "six" "seven" "eight" "nine" "ten" "eleven" "twelve"
                  "thirteen" "fourteen" "fifteen" "sixteen" "seventeen" "eighteen" "nineteen"] (range 20))
         {"twenty" 20 "thirty" 30 "forty" 40 "fifty" 50 "sixty" 60 "seventy" 70 "eighty" 80 "ninety" 90}))

(defn- spoken-tokens
  [s]
  (let [m (re-matcher #"([^\s,.:;!?-]+)([\s,.:;!?-]*)" s)]
    (loop [acc []]
      (if (.find m)
        (let [w (str/lower-case (.group m 1))
              sep (.group m 2)]
          (recur (conj acc {:v (or (number-words w) (when (re-matches #"\d{1,3}" w) (parse-long w)))
                            :digits? (boolean (re-matches #"\d{1,3}" w))
                            :word w
                            :stop? (boolean (re-find #"[,.:;!?]|\s-|-\s" sep))
                            :end (.end m)})))
        acc))))

(defn- spoken-number
  [s]
  (let [ts (spoken-tokens s)
        at (fn [i] (let [t (get ts i)] (when (and t (or (zero? i) (not (:stop? (get ts (dec i)))))) t)))
        below-100 (fn [i]
                    (when-let [{:keys [v digits?]} (at i)]
                      (cond (or (nil? v) digits?) nil
                            (and (>= v 20) (let [u (at (inc i))] (and u (:v u) (< 0 (:v u) 10))))
                            [(+ v (:v (at (inc i)))) (+ i 2)]
                            :else [v (inc i)])))
        digits (fn []
                 (loop [n (:v (at 0)) i 1]
                   (let [t (at i)]
                     (if (and t (:digits? t) (< (* n 10) 1000)) (recur (parse-long (str n (:word t))) (inc i)) [n i]))))
        hundreds (fn []
                   (let [u (:v (at 0))]
                     (when (and u (< 0 u 10) (not (:digits? (at 0))))
                       (if (= "hundred" (:word (at 1)))
                         (let [i (if (= "and" (:word (at 2))) 3 2)]
                           (if-let [[r j] (below-100 i)] [(+ (* 100 u) r) j] [(* 100 u) 2]))
                         (when-let [[r j] (below-100 1)] (when (>= r 10) [(+ (* 100 u) r) j]))))))
        [n i] (cond (nil? (:v (at 0))) nil
                    (:digits? (at 0)) (digits)
                    :else (or (hundreds) (below-100 0)))]
    (when n [n (if (zero? i) s (subs s (:end (get ts (dec i)))))])))

(defn parse-handle
  "[handle rest] when TEXT starts with a thread handle, typed (`T12`, `t12`)
  or spoken (`tee twelve`, `T twelve`, `tee twenty two`, `tee one seventy`); else nil."
  [text]
  (let [text (str/trim (str text))]
    (if-let [[_ n rest] (re-matches #"(?is)t\s*(\d+)\b[\s,.:;-]*(.*)" text)]
      (when-let [n (parse-long n)]
        [(str "T" n) (str/trim rest)])
      (when-let [[_ rest] (re-matches #"(?is)(?:tee|tea|t)\b[\s,.:;-]*(.*)" text)]
        (when-let [[n more] (spoken-number rest)]
          [(str "T" n) (str/trim (str/replace more #"^[\s,.:;-]+" ""))])))))

(defn- router-row
  [state text]
  (let [conversation (or (get-in state [:router :router :conversation]) (refuse :no-router))]
    {:outbox (next-id state :outbox "o") :conversation conversation :text text}))

(def max-images "How many pictures one message may carry." 4)

(defn image-line
  "The line that puts the picture at PATH, which came from ORIGIN, in a
  message. Prompts are text: varv's Claude engine attaches the file named by
  such a line to the prompt, and any agent can look at it by path."
  [origin path]
  (format "[Image from the %s: %s. See it with (look \"your question\" \"%s\").]" (name origin) path path))

(defn- with-images
  [text origin paths]
  (str/join "\n\n" (remove str/blank? [text (str/join "\n" (map #(image-line origin %) paths))])))

(defn- image-paths!
  [images]
  (when-not (and (or (nil? images) (sequential? images)) (<= (count images) max-images)
                 (every? #(and (string? %) (re-matches #"/[^\s\]]+\.(?i:png|jpe?g)" %)) images))
    (refuse :invalid :field :images :message (str "images must be at most " max-images " absolute .png or .jpg paths without spaces")))
  (vec images))

(def say-origins
  "Where a say! may come from: the person's surfaces, :obs (~/guix's obs
  triage filing an anomaly it found on its own, T464), and :sim (nightly
  virke.sim bug-hunter findings)."
  #{:phone :emacs :tern :rex :voice :popup :obs :sim})

(def automatic-origins
  "Origins no person typed. Their messages always go to the Router, even when
  they start with a thread handle: nothing automatic steers a Worker."
  #{:obs :sim})

(defn- said!
  [state {:keys [text origin images]}]
  (when (and (str/blank? text) (empty? images)) (refuse :invalid :field :text))
  (when-not (say-origins origin) (refuse :invalid :field :origin))
  (let [images (image-paths! images)
        [thread message] (when-not (automatic-origins origin) (parse-handle text))]
    (when (and thread (not (get-in state [:threads thread])))
      (refuse :no-such-thread :thread thread
              :message (str "no thread " thread ", so nothing was sent; write to the Router without it, or name a thread that exists")))
    {:thread thread :message message :images images}))

(defn thread-message
  "The free text COMMAND carries to one thread, {:thread :text}, with :origin
  when a surface of the person's named it, or nil. A reply that answers asks is
  no such message, as only the Worker that asked can take it."
  [state {:keys [command args]}]
  (case command
    :steer! (select-keys args [:thread :text])
    :reply! (when (every? #(empty? (get args %)) [:picks :answers :dismiss]) {:thread (:thread args) :text (:note args)})
    :say! (let [{:keys [thread message images]} (said! state args)
                origin (:origin args)]
            (when thread
              {:thread thread :origin origin
               :text (with-images (str (when (= :voice origin) "(dictated) ") message) origin images)}))
    nil))

(defn- resuming-if-possible
  "`resuming`, or no events when W cannot be resumed now: what the person said
  then waits in its mailbox for a later resume."
  [state cmd thread]
  (try (resuming state cmd thread)
       (catch clojure.lang.ExceptionInfo e
         (if (#{:cap-full :wf-missing} (:error (ex-data e))) [[] state] (throw e)))))

(defmethod decide* :say! [state {{:keys [text origin] :as args} :args :keys [id policy] :as cmd}]
  (let [{:keys [thread message images]} (said! state args)
        text (str text)
        w (some-> (get-in state [:workers (get-in state [:threads thread :worker])]) deliverable-worker!)
        [resumed state] (if w (resuming-if-possible state cmd thread) [[] state])]
    (if w
      {:events (conj resumed {:kind :worker-steered :thread thread
                 :data (cond-> {:id id :origin origin :text message :worker (:id w) :outbox (next-id state :outbox "o")
                                :conversation (:conversation w)
                                :mailbox-text (with-images (format "[%s from %s%s] %s" thread (name origin) (if (= :voice origin) ", dictated" "") message) origin images)}
                         (not (false? (:router-enabled policy)))
                         (merge (router-summary state (str (format "[routed to %s %s from %s] %s" thread (:id w) (name origin) message)
                                                           (case (count images) 0 "" 1 " (with a picture)" (str " (with " (count images) " pictures)")))
                                                1)))})
       :result {:thread thread :to (:id w)}}
      (do
        (when (false? (:router-enabled policy))
          (refuse :router-disabled
                  :message "varv's Router is disabled (:router-enabled false); send to utkik instead (utkik ingest)"))
        (let [said (str (when (= :voice origin) "(spoken) ") (if thread (str thread ": " message) text))]
          {:events [{:kind :router-queued :thread thread
                     :data (assoc (router-row state (with-images (format "[%s] %s" (name origin) said) origin images)) :id id :origin origin :said text)}]
           :result (cond-> {:to :router} thread (assoc :thread thread))})))))

(defmethod decide* :register-router! [state {{:keys [conversation]} :args :keys [token-hash]}]
  (when (str/blank? conversation) (refuse :invalid :field :conversation))
  {:events [{:kind :router-registered :data {:conversation conversation}}
            {:kind :token-issued :data {:hash token-hash :principal :router}}]
   :result {:conversation conversation}})

(defmethod decide* :note! [state {{:keys [thread text]} :args}]
  (thread-of state thread)
  {:events [{:kind :note :thread thread :data {:text text}}] :result thread})

(defmethod decide* :milestone! [state {{:keys [thread text news reopen]} :args}]
  {:events (cond-> [{:kind :milestone :thread thread :data (cond-> {:text text} news (assoc :news true))}]
             (and (:resolved-at (thread-of state thread)) reopen) (conj {:kind :thread-reopened :thread thread :data {}}))
   :result thread})

(def followup-severities
  "How much a follow-up matters, in the order Needs you lists them."
  [:high :medium :low])

(defn- followup-fields
  [m]
  (when-not (map? m) (refuse :invalid :field :followups :message "a follow-up is a map {:title :why :brief :severity}"))
  (let [{:keys [title why brief severity evidence]} m
        severity (some-> severity name keyword)
        title (str/trim (str title))]
    (when (or (str/blank? title) (str/includes? title "\n") (> (count title) ask-text-max))
      (refuse :invalid :field :title :message (str "a follow-up's :title is one line of at most " ask-text-max " characters")))
    (when (str/blank? why) (refuse :invalid :field :why :message (str "follow-up " (pr-str title) " needs :why, why it matters")))
    (when (str/blank? brief) (refuse :invalid :field :brief :message (str "follow-up " (pr-str title) " needs :brief, what a Worker taking it should do")))
    (when-not (some #{severity} followup-severities)
      (refuse :invalid :field :severity :message (str "follow-up " (pr-str title) " needs :severity, one of low, medium, high")))
    (cond-> {:title title :why (str/trim why) :brief (str/trim brief) :severity severity}
      (not (str/blank? evidence)) (assoc :evidence (str/trim evidence)))))

(defn- filings
  [state thread by ms & {:keys [imported]}]
  (let [n (get-in state [:counters :followups] 0)]
    (vec (map-indexed (fn [i m]
                        {:kind :followup-filed :thread thread
                         :data (cond-> (assoc (followup-fields m) :id (str "f" (+ n i 1)) :by by)
                                 (str/starts-with? by "W") (assoc :worker by)
                                 imported (assoc :imported true))})
                      ms))))

(defn- principal-label [principal]
  (if (vector? principal) (second principal) (name principal)))

(defn- normalize-title [s]
  (-> (str s) str/trim str/lower-case (str/replace #"\s+" " ")))

(defn- check-worker-filings!
  [state worker ms]
  (let [existing (count (filter #(= worker (:worker %)) (vals (:followups state))))]
    (when (> (+ existing (count ms)) max-worker-followups)
      (refuse :invalid :field :followups
              :message (str worker " already filed " existing " follow-up(s); at most " max-worker-followups
                            " per Worker — bundle related items or omit low-value nits"))))
  (let [open-by-title (into {} (for [f (vals (:followups state))
                                     :when (#{:proposed :deferred} (:state f))]
                                 [(normalize-title (:title f)) f]))]
    (loop [[m & more] ms seen #{}]
      (when m
        (let [k (normalize-title (:title m))]
          (when-let [dup (get open-by-title k)]
            (refuse :duplicate :field :title :followup (:id dup)
                    :message (str "follow-up already open as " (:id dup) " (" (:title dup) ")")))
          (when (contains? seen k)
            (refuse :duplicate :field :title :message (str "duplicate follow-up title " (pr-str (:title m)))))
          (recur more (conj seen k)))))))

(defmethod decide* :file-followup! [state {{:keys [thread imported] :as args} :args :keys [principal]}]
  (let [t (thread-of state thread)]
    (when (vector? principal)
      (let [w (get-in state [:workers (second principal)])]
        (when-not (and (= (:id w) (:worker t)) (#{:starting :working} (:state w)))
          (refuse :no-active-worker :thread thread :message "only a running Worker files follow-ups on its thread"))
        (when (:landing w)
          (refuse :landing :worker (:id w) :message "cannot file follow-ups while your landing is queued"))
        (check-worker-filings! state (:id w) [(followup-fields args)])))
    (when (and imported (not= :owner principal)) (refuse :forbidden :field :imported))
    (let [events (filings state thread (principal-label principal) [args] :imported imported)]
      {:events events :result (get-in events [0 :data :id])})))

(def ^:private triaged-states #{:accepted :dismissed})

(defn- open-followup!
  [state id]
  (let [f (or (get-in state [:followups id]) (refuse :no-such-followup :followup id :message (str "no follow-up " (pr-str id))))]
    (when (triaged-states (:state f))
      (refuse :already-triaged :followup id :state (:state f) :message (str id " is already " (name (:state f)))))
    f))

(defn followup-ids!
  "IDS as a vector of distinct follow-up ids that are still to triage, or a
  refusal naming one that is not."
  [state ids]
  (let [ids (vec (distinct (if (string? ids) [ids] ids)))]
    (when (empty? ids) (refuse :invalid :field :ids :message "name at least one follow-up"))
    (run! #(open-followup! state %) ids)
    ids))

(defn- iso-date? [s]
  (boolean (and (string? s) (try (java.time.LocalDate/parse s) (catch Exception _ nil)))))

(defmethod decide* :triage-followups! [state {{:keys [ids to reason until after for]} :args :keys [principal]}]
  (let [to (some-> to name keyword)
        ids (followup-ids! state ids)
        by (authority state principal for)]
    (when (and (= :router principal) (nil? for))
      (refuse :invalid :field :for :message "the Router triages a follow-up for a message of the person's: pass :for, such as \"o12\""))
    (case to
      :dismissed nil
      :deferred (when-not (if until (and (nil? after) (iso-date? until)) (and after (get-in state [:threads after])))
                  (refuse :invalid :field :until
                          :message "defer until a date (:until \"2026-12-20\") or until a thread's Worker finishes (:after \"T12\"), one of them"))
      (refuse :invalid :field :to :message "triage :to :dismissed or :deferred; accepting starts a Worker (accept-followups!)"))
    {:events [{:kind :followup-triaged :thread (get-in state [:followups (first ids) :thread])
               :data (cond-> (merge {:ids ids :to to :by principal} by)
                       (and (= :dismissed to) (not (str/blank? reason))) (assoc :reason (str/trim reason))
                       until (assoc :until until)
                       after (assoc :after after))}]
     :result ids}))

(defn accept-plan
  "How accepting follow-ups IDS starts their Worker: {:ids :source :title
  :brief}, the thread they came from, a title for a new thread and the brief,
  the person's WORDS first, then each item. Refused like a triage when an id is
  not still to triage."
  [state ids words]
  (let [ids (followup-ids! state ids)
        fs (map #(get-in state [:followups %]) ids)
        source (:thread (first fs))
        t (get-in state [:threads source])
        last-w (peek (:history t))]
    {:ids ids :source source
     :title (if (= 1 (count fs))
              (:title (first fs))
              (str (count fs) " follow-ups from " source ": " (:title (first fs))))
     :brief (str/join "\n\n"
                      (concat (remove str/blank? [words])
                              [(str "Accepted follow-up" (when (next fs) "s") " from " source " (" (:title t) ")"
                                    (when last-w (str ", whose last Worker was " last-w)) ":")]
                              (for [{:keys [id title why brief severity evidence by]} fs]
                                (str/join "\n" (remove nil? [(str id " (" (name severity) ", filed by " by "): " title)
                                                             (str "Why: " why)
                                                             brief
                                                             (when evidence (str "Evidence: " evidence))])))))}))

(defmethod decide* :answered! [state {{:keys [thread reply]} :args}]
  (let [r (or (get-in state [:replies reply]) (refuse :no-such-reply :reply reply))]
    (when (not= thread (:thread r)) (refuse :forbidden :reply reply))
    {:events (if (= :closed (:state r)) [] [{:kind :reply-answered :thread thread :data {:id reply}}]) :result reply}))

(defmethod decide* :issue-token! [_ {{:keys [principal]} :args :keys [token-hash]}]
  {:events [{:kind :token-issued :data {:hash token-hash :principal principal}}] :result :issued})

(defmethod decide* :outbox-sent! [state {{:keys [outbox message]} :args}]
  (let [o (or (get-in state [:outbox outbox]) (refuse :no-such-outbox :outbox outbox))]
    {:events [{:kind :outbox-sent :thread (:thread o) :data {:id outbox :message message}}] :result outbox}))

(defmethod decide* :outbox-acked! [state {{:keys [outbox]} :args}]
  (let [o (or (get-in state [:outbox outbox]) (refuse :no-such-outbox :outbox outbox))]
    {:events [{:kind :outbox-acked :thread (:thread o) :data {:id outbox}}] :result outbox}))

(defn dead-letter?
  "Whether outbox row O waits for a conversation whose Worker has finished, so
  nobody will ever read it."
  [state o]
  (and (#{:pending :sent} (:state o))
       (let [ws (filter #(= (:conversation o) (:conversation %)) (vals (:workers state)))]
         (and (seq ws) (every? #(#{:done :failed :cancelled} (:state %)) ws)))))

(defmethod decide* :outbox-dropped! [state {{:keys [outbox]} :args}]
  (let [o (or (get-in state [:outbox outbox]) (refuse :no-such-outbox :outbox outbox))]
    (if (dead-letter? state o)
      {:events [{:kind :outbox-dropped :thread (:thread o) :data {:id outbox}}] :result outbox}
      {:events [] :result outbox})))

(def compact-keep
  "How many of the newest outbox rows compaction always keeps, so the Router can
  still name a recent message with :for."
  200)

(defn compactable
  "{:outbox :workers}: what STATE holds that no view or rule needs any more.
  Outbox rows done or dropped, but not the newest N, not one an open reply
  still points at and not one to a Worker still running; and finished Workers
  with nothing left to do, whose :jobs and all of :health but its
  classification can go."
  [state n]
  (let [open-replies (set (keep #(when (= :sent (:state %)) (:outbox %)) (vals (:replies state))))
        running (set (keep #(when-not (#{:done :failed :cancelled} (:state %)) (:conversation %)) (vals (:workers state))))
        rows (sort-by (comp id-order :id) > (vals (:outbox state)))]
    {:outbox (vec (sort-by id-order (for [o (drop n rows)
                                          :when (#{:done :dropped} (:state o))
                                          :when (not (open-replies (:id o)))
                                          :when (not (running (:conversation o)))]
                                      (:id o))))
     :workers (vec (sort-by id-order (for [w (vals (:workers state))
                                           :when (#{:done :failed :cancelled} (:state w))
                                           :when (empty? (obligations state w))
                                           :when (or (contains? w :jobs)
                                                     (seq (dissoc (:health w) :classification :problem)))]
                                       (:id w))))}))

(defmethod decide* :compact! [state {{:keys [newest]} :args}]
  (let [{:keys [outbox workers] :as c} (compactable state (or newest compact-keep))]
    {:events (if (or (seq outbox) (seq workers)) [{:kind :compacted :data c}] [])
     :result {:outbox (count outbox) :workers (count workers)}}))

(defn outbox-plan
  "The effects of one dispatcher pass on STATE. WAITING is the set of :sent
  row ids whose mailbox file is still there, which the controller read. The
  Router's pending rows go together, oldest first and each opening with its
  id, unless all are summaries, which wait for a row that is not; every
  other pending row goes to its Worker's mailbox, except that a conversation
  a usage limit paused gets nothing but a cancel; a sent row whose file is
  gone is done; a row whose Worker has finished is dropped and its file
  deleted. Effects: [:mailbox/send conversation {:message-id :text :kind}],
  [:mailbox/delete conversation message-id] and [:command cmd], each command
  under a fixed id, so a pass repeated after a crash changes nothing twice."
  [state waiting]
  (let [router (get-in state [:router :router :conversation])
        rows (sort-by (comp id-order :id) (vals (:outbox state)))
        router-row? (fn [o] (and (= :pending (:state o)) (= router (:conversation o))))
        batch (filter router-row? rows)
        held (paused-conversations state)
        send (fn [{:keys [id conversation]} text kind]
               (let [m (message-id id)]
                 [[:mailbox/send conversation (cond-> {:message-id m :text text} kind (assoc :kind kind))]
                  [:command {:id (str "sent-" id) :command :outbox-sent! :args {:outbox id :message m}}]]))]
    (vec (concat
          (when (and (not (held router)) (some #(not= :summary (:delivery %)) batch))
            (mapcat (fn [{:keys [id text delivery] :as o}] (send o (str (when-not (= :summary delivery) (str id " ")) text) nil)) batch))
          (mapcat (fn [{:keys [id conversation text message] :as o}]
                    (cond (dead-letter? state o)
                          [[:command {:id (str "dropped-" id) :command :outbox-dropped! :args {:outbox id}}]
                           [:mailbox/delete conversation (or message (message-id id))]]
                          (and (= :pending (:state o)) (held conversation) (not= :cancel (:delivery o))) []
                          (= :pending (:state o)) (send o text (#{:steer :cancel} (:delivery o)))
                          (and (= :sent (:state o)) (not (contains? waiting id)))
                          [[:command {:id (str "acked-" id) :command :outbox-acked! :args {:outbox id}}]]))
                  (remove router-row? rows))))))

(defn decide
  "Authorize and decide COMMAND for PRINCIPAL on STATE. Returns {:events :result}
  without :seq or :at on the events; the store assigns them. Throws ex-info
  with :error on refusal."
  [state principal cmd]
  (decide* state (assoc (authorize state principal cmd) :principal principal)))

(defn- bump [state kind] (update-in state [:counters kind] (fnil inc 0)))

(defn- set-states [state kind ids st]
  (reduce #(assoc-in %1 [kind %2 :state] st) state ids))

(defmulti fold*
  "STATE after EVENT, which has :seq, :at, :kind, :thread and :data."
  (fn [_state event] (:kind event)))

(def retired-events
  "Event kinds no command emits any more. An old log still holds them, so they
  fold to nothing."
  #{:message-routed :router-triaged :lease-moved :lease-granted :restart-attempted :restart-failed :worker-restarted
    :thread-linked :worker-attached :effect-failed :cancel-blocked :job-abandoned})

(defmethod fold* :default [state {:keys [kind]}]
  (if (retired-events kind)
    state
    (throw (ex-info (str "unknown event " kind) {:error :unknown-event :kind kind}))))

(def ^:private versions
  "The format version of each event kind that has changed since version 1."
  {:snapshot 2})

(defn version-of "The format version events of KIND are written in." [kind] (get versions kind 1))

(def ^:private upcasts
  "{[kind version] f}: F turns an event of KIND in VERSION into the next
  version. Change an event's format by raising its entry in `versions` and
  adding the step here, so a log written before the change still folds."
  {[:snapshot 1] (fn [event]
                   (update-in event [:data :state :workers] update-vals
                              #(cond-> % (= :waiting (:state %)) (assoc :state :working))))})

(defn upcast
  "EVENT, as an old log holds it, in the format `fold` reads today."
  [{:keys [kind v] :as event}]
  (let [v (or v 1)]
    (if-let [f (get upcasts [kind v])]
      (recur (assoc (f event) :v (inc v)))
      event)))

(defmethod fold* :snapshot [_ {{:keys [state]} :data}] state)

(defn fold
  "STATE after EVENT, with the thread it concerns stamped :updated-at and the
  Worker it moved to another state stamped :state-at, which timers count from."
  [before {:keys [thread at data] :as event}]
  (let [state (fold* before event)
        w (or (:id data) (:worker data))
        moved? (and (not= :snapshot (:kind event)) (get-in state [:workers w])
                    (not= (get-in before [:workers w :state]) (get-in state [:workers w :state])))]
    (cond-> state
      moved? (assoc-in [:workers w :state-at] (event-ms at))
      (get-in state [:threads thread]) (assoc-in [:threads thread :updated-at] at))))

(defmethod fold* :machine-observed [state _] state)

(defmethod fold* :thread-created [state {{:keys [id title parent]} :data :keys [seq]}]
  (-> state (bump :threads)
      (assoc-in [:threads id] (cond-> {:id id :title title :resources #{} :worker nil :history []
                                       :asks-version seq :resolved-at nil :summary nil
                                       :milestone-seq seq}
                                parent (assoc :parent parent)))))

(defn- add-summary
  [state thread {:keys [outbox conversation text]}]
  (cond-> state
    outbox (-> (bump :outbox)
               (assoc-in [:outbox outbox] {:id outbox :thread thread :reply nil :conversation conversation
                                           :text text :state :pending :message nil :delivery :summary}))))

(defmethod fold* :worker-started [state {{:keys [id summary] :as worker} :data :keys [thread]}]
  (-> state (bump :workers)
      (add-summary thread summary)
      (assoc-in [:workers id] (assoc (dissoc worker :summary) :thread thread :conversation nil :wf-run nil :workspace nil :buffer nil))))

(defmethod fold* :worker-promoted [state {{:keys [id]} :data}]
  (-> state (update-in [:workers id] assoc :state :starting :queued-reason nil)))

(defmethod fold* :worker-prepared [state {{:keys [worker] :as args} :data}]
  (update-in state [:workers worker] merge (dissoc args :worker)))

(defmethod fold* :worker-running [state {{:keys [id outbox text conversation] :as running} :data :keys [thread]}]
  (let [w (get-in state [:workers id])]
    (-> state (bump :outbox)
        (update-in [:workers id] #(-> (merge % (dissoc running :id :outbox :text) {:state :working :queued-reason nil}) (dissoc :health)))
        (assoc-in [:threads thread :summary] nil)
        (assoc-in [:outbox outbox] {:id outbox :thread thread :reply nil :conversation conversation :text text
                                    :state :pending :message nil})
        (assoc-in [:threads thread :worker] id))))

(defn- finish-line
  [t w id outcome reason landed]
  (let [note (when (:conversation w) (:summary t))]
    (str id " " (name outcome)
         (when landed (str ", landed " (subs landed 0 (min 8 (count landed)))))
         (when-not (str/blank? reason) (str ": " reason))
         (when note (str ". Last note: " note)))))

(defmethod fold* :effect-done [state {{:keys [worker kind]} :data}]
  (assoc-in state [:workers worker :effects kind] {:done true}))

(defmethod fold* :worker-finished [state {{:keys [id reason landed owes] outcome :state} :data :keys [thread seq]}]
  (let [t (get-in state [:threads thread])
        w (get-in state [:workers id])]
    (-> state
        (update-in [:workers id] #(cond-> (dissoc (assoc % :state outcome :reason reason) :paused :landing) landed (assoc :landed landed) (not-empty owes) (assoc :owes owes)))
        (update :tokens #(into {} (map (fn [[h t]] [h (cond-> t (= [:worker id] (:principal t)) (assoc :revoked true))]) %)))
        (update :asks #(into {} (map (fn [[aid a]] [aid (cond-> a (and (= id (:worker a)) (= :open (:state a))) (assoc :state :superseded))]) %)))
        (update :replies update-vals #(cond-> % (and (= id (:worker %)) (= :sent (:state %))) (assoc :state :closed)))
        (cond-> (not-empty (:followups state))
          (update :followups update-vals #(cond-> % (and (= :deferred (:state %)) (= thread (:after %))) (assoc :due true))))
        (cond-> (contains? #{id nil} (:worker t))
          (-> (assoc-in [:threads thread :worker] nil)
              (update-in [:threads thread :history] conj id)
              (cond-> (and (:conversation w) (:summary t)) (assoc-in [:workers id :last-note] (:summary t)))
              (assoc-in [:threads thread :milestone-seq] seq)
              (assoc-in [:threads thread :summary] (finish-line t w id outcome reason landed)))))))

(defmethod fold* :landing-queued [state {{:keys [id] :as landing} :data :keys [seq]}]
  (assoc-in state [:workers id :landing] (-> landing (dissoc :id) (assoc :seq seq))))

(defmethod fold* :landing-failed [state {{:keys [id outbox conversation text]} :data :keys [thread]}]
  (cond-> (update-in state [:workers id] dissoc :landing)
    outbox (-> (bump :outbox)
               (assoc-in [:outbox outbox] {:id outbox :thread thread :reply nil :conversation conversation :text text
                                           :state :pending :message nil}))))

(defmethod fold* :cancel-requested [state {{:keys [id reason outbox conversation text]} :data :keys [thread]}]
  (cond-> (update-in state [:workers id] #(-> % (assoc :state :cancelling :cancel-reason reason) (dissoc :landing)))
    outbox (-> (bump :outbox)
               (assoc-in [:outbox outbox] {:id outbox :thread thread :reply nil :conversation conversation :text text
                                           :state :pending :message nil :delivery :cancel}))))

(defmethod fold* :timer-fired [state {{:keys [kind subject since]} :data}]
  (if (= :notify kind)
    (assoc-in state [:notified subject] since)
    state))

(defmethod fold* :health-observed [state {{:keys [worker health]} :data}]
  (cond-> state worker (assoc-in [:workers worker :health] health)))

(defmethod fold* :worker-resumed [state {{:keys [id outbox conversation text auto]} :data :keys [thread]}]
  (-> state (bump :outbox)
      (update-in [:workers id] dissoc :health)
      (update-in [:workers id] #(if auto (update % :auto-resumes (fnil inc 0)) (dissoc % :auto-resumes)))
      (update :tokens #(into {} (map (fn [[h t]] [h (cond-> t (= [:worker id] (:principal t)) (assoc :revoked true))]) %)))
      (assoc-in [:outbox outbox] {:id outbox :thread thread :reply nil :conversation conversation
                                  :text text :state :pending :message nil})))

(defmethod fold* :job-exited [state {{:keys [worker job exit log outbox conversation text]} :data :keys [thread]}]
  (cond-> (assoc-in state [:workers worker :jobs job] {:id job :exit exit :log log})
    outbox (-> (bump :outbox)
               (assoc-in [:outbox outbox] {:id outbox :thread thread :reply nil :conversation conversation
                                           :text text :state :pending :message nil}))))

(defmethod fold* :token-issued [state {{:keys [hash principal]} :data}]
  (assoc-in state [:tokens hash] {:id hash :principal principal :revoked false}))

(defmethod fold* :ask-opened [state {{:keys [id supersedes] :as ask} :data :keys [thread seq at]}]
  (-> state (bump :asks)
      (set-states :asks supersedes :superseded)
      (assoc-in [:asks id] (assoc ask :thread thread :seq seq :state :open :opened-at (event-ms at)))
      (assoc-in [:threads thread :asks-version] seq)
      (assoc-in [:threads thread :milestone-seq] seq)))

(defmethod fold* :asks-answered-in-chat [state {{:keys [asks]} :data :keys [thread] ev-seq :seq}]
  (cond-> (set-states state :asks asks :superseded)
    (and thread (seq asks) ev-seq) (assoc-in [:threads thread :asks-version] ev-seq)))

(defmethod fold* :reply-sent [state {{:keys [id picks dismiss outbox conversation text] :as reply} :data :keys [thread seq]}]
  (-> state (bump :outbox)
      (assoc-in [:replies id] (-> reply (dissoc :outbox :conversation :text) (assoc :state :sent :outbox outbox :seq seq)))
      (assoc-in [:outbox outbox] {:id outbox :thread thread :reply id :conversation conversation :text text
                                  :state :pending :message nil})
      (set-states :asks (concat (keys picks) (keys (:answers reply)) (keys (:approved reply))) :sent)
      (set-states :asks dismiss :dismissed)
      (assoc-in [:threads thread :asks-version] seq)
      (update-in [:threads thread] dissoc :draft)))

(def ^:private index-cache (atom nil))

(defn- state-indices
  "Pointer-cached derived indices for STATE. Because state maps are immutable,
  identical? guarantees exact reuse across :thread, :threads, :sections, and
  repeated linked lookups in O(1) instead of O(A*R log R)."
  [state]
  (let [c @index-cache]
    (if (and c (identical? (:state c) state))
      c
      (let [replies-sorted (sort-by :seq (vals (:replies state)))
            ask->reply (reduce (fn [m p]
                                 (let [pid (:id p)
                                       put (fn [acc aid] (if (contains? acc aid) acc (assoc acc aid pid)))]
                                   (as-> m acc
                                     (reduce put acc (keys (:picks p)))
                                     (reduce put acc (keys (:answers p)))
                                     (reduce put acc (keys (:approved p)))
                                     (reduce put acc (:dismiss p)))))
                               {}
                               replies-sorted)
            worker->asks (reduce-kv (fn [m w xs] (assoc m w (vec (sort (map :id xs)))))
                                    {}
                                    (group-by :worker (vals (:asks state))))
            worker->replies (reduce-kv (fn [m w xs] (assoc m w (vec (sort (map :id xs)))))
                                       {}
                                       (group-by :worker (vals (:replies state))))
            ix {:workers (group-by :thread (sort-by (comp - id-order :id) (vals (:workers state))))
                :asks (group-by :thread (vals (:asks state)))
                :replies (group-by :thread (vals (:replies state)))
                :followups (group-by :thread (vals (:followups state)))
                :worker-asks (group-by :worker (vals (:asks state)))}
            entry {:state state
                   :index ix
                   :ask->reply ask->reply
                   :worker->asks worker->asks
                   :worker->replies worker->replies}]
        (reset! index-cache entry)
        entry))))

(defn linked
  "The record KIND/ID of STATE with the ids it links, so a reader can hop from
  one to the next: an ask's :reply, a reply's :asks, a Worker's :asks and
  :replies. Nil when there is no such record."
  [state kind id]
  (when-let [r (get-in state [kind id])]
    (case kind
      :asks (assoc r :reply (get (:ask->reply (state-indices state)) id))
      :replies (assoc r :asks (vec (sort (distinct (concat (keys (:picks r)) (keys (:answers r)) (keys (:approved r)) (:dismiss r))))))
      :workers (let [{:keys [worker->asks worker->replies]} (state-indices state)]
                 (assoc r :state (shown-state state r)
                        :asks (get worker->asks id [])
                        :replies (get worker->replies id [])))
      r)))

(def section-order [:stopped :waiting :followups :needs-attention :sent :new :working :quiet :archived])

(def needs-you-sections
  "The sections whose threads wait on the person: the Needs you group."
  #{:stopped :waiting :followups})

(def section-titles
  {:stopped "Stopped on you" :waiting "Waiting on you" :followups "Follow-ups"
   :needs-attention "Needs attention" :sent "Sent" :new "New" :working "Working"
   :quiet "Quiet" :archived "Archived"})

(def ^:private execution-of
  {:queued :queued :starting :working :working :working :cancelling :working :waiting :waiting
   :done :done :failed :failed :cancelled :cancelled})

(defn- local-date [now]
  (.toLocalDate (.atZone (java.time.Instant/ofEpochMilli now) (java.time.ZoneId/systemDefault))))

(defn followup-due?
  "Whether deferred follow-up F is due at NOW (epoch ms): its date came, or
  the Worker of the thread it waited for finished."
  [f now]
  (boolean (and (= :deferred (:state f))
                (or (:due f)
                    (when-let [until (:until f)]
                      (not (.isAfter (java.time.LocalDate/parse until) (local-date now))))))))

(def needs-you-severities
  "Follow-up severities that surface in Needs you and the badge; :low items wait
  in the backlog without un-archiving threads or bumping the badge."
  #{:high :medium})

(defn untriaged?
  "Whether follow-up F waits on the person at NOW: proposed, or deferred and due."
  [f now]
  (or (= :proposed (:state f)) (followup-due? f now)))

(defn needs-triage?
  "Whether follow-up F surfaces in Needs you at NOW: untriaged and high or medium severity."
  [f now]
  (and (untriaged? f now) (boolean (needs-you-severities (:severity f)))))

(defn backlog?
  "Whether follow-up F waits in the low-severity backlog at NOW."
  [f now]
  (and (untriaged? f now) (= :low (:severity f))))

(def ^:private severity-rank (zipmap followup-severities (range)))

(defn- followup-order [f] [(severity-rank (:severity f) 9) (:seq f)])

(defn followups-view
  "STATE's follow-ups, oldest first, each with :due when it came back from a
  deferral; OPTS :thread keeps one thread's, :state one state (or :open, every
  untriaged item, or :backlog, untriaged :low items)."
  [state {:keys [thread now] st :state}]
  (let [now (or now (System/currentTimeMillis))
        st (some-> st name keyword)]
    (vec (for [f (sort-by :seq (vals (:followups state)))
               :when (or (nil? thread) (= thread (:thread f)))
               :when (case st
                       (nil :all) true
                       :open (untriaged? f now)
                       :backlog (backlog? f now)
                       (= st (:state f)))]
           (cond-> f (followup-due? f now) (assoc :due true))))))

(defn backlog-followups
  "Untriaged :low follow-ups across STATE at NOW, newest first, shaped like
  `needs-you` items so the Backlog tab renders them with the same card."
  ([state] (backlog-followups state (System/currentTimeMillis)))
  ([state now]
   (vec (for [f (sort-by (comp - :seq) (vals (:followups state)))
              :when (backlog? f now)
              :let [t (get-in state [:threads (:thread f)])]]
          {:kind :followup :id (:id f) :thread (:thread f) :thread-title (:title t)
           :text (:title f) :item (cond-> f (followup-due? f now) (assoc :due true))}))))

(defn- index
  [state]
  (:index (state-indices state)))

(defn- open-followups-in
  [ix thread-id now]
  (vec (sort-by followup-order (for [f (get-in ix [:followups thread-id]) :when (needs-triage? f now)]
                                 (cond-> f (followup-due? f now) (assoc :due true))))))

(defn- execution-in [state ix thread]
  (let [t (get-in state [:threads thread])
        w (first (get-in ix [:workers thread]))
        e (get execution-of (shown-state-in (get-in ix [:worker-asks (:id w)]) w) :none)]
    (if (and (:resolved-at t) (not (#{:queued :starting :working} (:state w)))) :none e)))

(defn execution
  "What THREAD's work is doing, from its latest Worker: :none without one,
  :queued, :working, :waiting, or how it finished. An archived thread shows
  :none unless its Worker is queued, starting, working or waiting."
  [state thread]
  (execution-in state (index state) thread))

(defn- thread-view-in [state ix t now]
  (assoc t :execution (execution-in state ix (:id t))
         :open-followups (mapv :id (open-followups-in ix (:id t) now))))

(defn thread-view
  "Thread record T as reads show it, with its derived :execution."
  ([state t] (thread-view state t (System/currentTimeMillis)))
  ([state t now] (thread-view-in state (index state) t now)))

(defn threads-view
  "Threads of STATE as reads show them, in id order. OPTS: :all (default true;
  false omits archived threads) and :limit (keep only the newest N threads)."
  ([state] (threads-view state nil))
  ([state {:keys [all limit now] :or {all true}}]
   (let [ix (index state)
         now (or now (System/currentTimeMillis))
         ts (->> (vals (:threads state))
                 (sort-by (comp id-order :id))
                 (filter #(or all (nil? (:resolved-at %)))))]
     (mapv #(thread-view-in state ix % now)
           (if (and (pos-int? limit) (> (count ts) limit))
             (take-last limit ts)
             ts)))))

(defn- section-in [state ix {:keys [id resolved-at] :as t} now]
  (let [execution (execution-in state ix id)
        open (filter #(= :open (:state %)) (get-in ix [:asks id]))
        replies (get-in ix [:replies id])]
    (cond (some :stopped open) :stopped
          (seq open) :waiting
          (seq (open-followups-in ix id now)) :followups
          resolved-at :archived
          (and (or (= :failed execution) (trouble (get-in state [:workers (:worker (get-in state [:threads id]))]))) (empty? open)) :needs-attention
          (some #(overdue % now) (get-in ix [:workers id])) :needs-attention
          (some #(= :sent (:state %)) replies) :sent
          (unread? t) :new
          (#{:working :queued} execution) :working
          :else :quiet)))

(defn section
  "THREAD's section in STATE, by the doc's rule, first match wins. Its
  :read-seq is the last milestone the owner has read."
  ([state t] (section state t (System/currentTimeMillis)))
  ([state t now] (section-in state (index state) t now)))

(defn status
  "The one status every view shows for a thread in SECTION whose work is
  EXECUTION: :on-you while it waits on the person, :stuck when it failed,
  :working while it works, :stuck when it needs attention otherwise, then
  :archived, :done or :quiet. A working thread shows :stuck only for TROUBLE
  of its current Worker, not for what an earlier one left (T395); TROUBLE
  defaults to whether the thread needs attention."
  ([section execution] (status section execution (= :needs-attention section)))
  ([section execution trouble]
   (cond (or (needs-you-sections section) (= :waiting execution)) :on-you
         (= :failed execution) :stuck
         (#{:working :queued} execution) (if trouble :stuck :working)
         (= :needs-attention section) :stuck
         (= :archived section) :archived
         (= :done execution) :done
         :else :quiet)))

(defn- current-trouble
  [w now]
  (boolean (and w (or (trouble w) (overdue w now)))))

(defn- open-asks-in
  [ix thread-id]
  (sort-by :seq (filter #(= :open (:state %)) (get-in ix [:asks thread-id]))))

(defn- section-in-fast [state ix {:keys [id resolved-at] :as t} execution open-asks open-fus now]
  (let [replies (get-in ix [:replies id])]
    (cond (some :stopped open-asks) :stopped
          (seq open-asks) :waiting
          (seq open-fus) :followups
          resolved-at :archived
          (and (or (= :failed execution) (trouble (get-in state [:workers (:worker (get-in state [:threads id]))]))) (empty? open-asks)) :needs-attention
          (some #(overdue % now) (get-in ix [:workers id])) :needs-attention
          (some #(= :sent (:state %)) replies) :sent
          (unread? t) :new
          (#{:working :queued} execution) :working
          :else :quiet)))

(defn sections
  "Threads of STATE grouped in the doc's order, newest (highest number) first
  within a section, each with its newest open ask,
  all its open :asks and whether an archived one came back."
  ([state] (sections state (System/currentTimeMillis)))
  ([state now]
   (let [ix (index state)
         workers-of (:workers ix)
         rows (for [t (sort-by (comp - id-order :id) (vals (:threads state)))
                    :let [id (:id t)
                          exec (execution-in state ix id)
                          fus (open-followups-in ix id now)
                          open (vec (open-asks-in ix id))
                          s (section-in-fast state ix t exec open fus now)
                          ask (peek open)
                          tws (workers-of id)
                          current-w (or (get-in state [:workers (:worker t)])
                                        (some #(when (active-states (:state %)) %) tws))]]
                (assoc t :execution exec :open-followups (mapv :id fus)
                       :section s :status (status s exec (current-trouble current-w now)) :unread (unread? t) :ask ask :asks open
                       :followups fus
                       :line (or (:text ask)
                                 (some->> (first fus) :title (str "follow-up: "))
                                 (some-> (get-in state [:workers (:worker t) :paused]) pause-line)
                                 (some-> (get-in state [:workers (:worker t)]) (#(when (trouble %) (get-in % [:health :problem]))))
                                 (when (= :failed exec) (get-in state [:workers (peek (:history t)) :reason]))
                                 (some #(overdue % now) tws)
                                 (:summary t))
                       :came-back (boolean (and (:resolved-at t) (> (:milestone-seq t) (:resolved-at t))))
                       :model (get-in state [:workers (or (:worker t) (peek (:history t))) :model])))
         by (group-by :section rows)]
     (vec (for [s section-order :when (seq (by s))]
            {:section s :title (section-titles s) :threads (vec (by s))})))))

(defn order
  "The display order of SECTIONS as [[thread-id section] ...]."
  [sections]
  (vec (for [{:keys [section threads]} sections t threads] [(:id t) section])))

(defn hold
  "SECTIONS as a client that last showed SHOWN ([[id section] ...]) should see
  them while you look: every shown thread keeps its section and place, with
  current data and :now naming the section it has moved to, and threads not
  shown yet wait, counted in :fresh."
  [shown sections]
  (let [current (into {} (for [{:keys [section threads]} sections t threads] [(:id t) (assoc t :section section)]))
        shown-ids (set (map first shown))
        held (group-by :section (for [[id section] shown :let [t (current id)] :when t]
                                  (cond-> (assoc t :section section) (not= section (:section t)) (assoc :now (:section t)))))]
    {:sections (vec (for [s section-order :when (seq (held s))]
                      {:section s :title (section-titles s) :threads (vec (held s))}))
     :fresh (count (remove shown-ids (keys current)))}))

(defn needs-you
  "What waits on the person in SECTIONS, as items, not threads: each open
  ask, stopped ones first, then each follow-up to triage, most severe first.
  Each item is {:kind :ask|:followup :id :thread :thread-title :text} with the
  ask or follow-up under :item."
  [sections]
  (let [rows (for [{:keys [threads]} sections t threads] t)
        item (fn [kind t x text] {:kind kind :id (:id x) :thread (:id t) :thread-title (:title t) :text text :item x})
        asks (for [t rows a (:asks t)] [(if (:stopped a) 0 1) (:seq a) (item :ask t a (:text a))])
        fus (for [t rows f (:followups t)] [(followup-order f) (item :followup t f (:title f))])]
    (vec (concat (map peek (sort-by (juxt first second) asks)) (map peek (sort-by first fus))))))

(defn badge
  "How many things need you: open asks and follow-ups to triage."
  [sections]
  (count (needs-you sections)))

(defmethod fold* :thread-resolved [state {:keys [thread seq]}]
  (update-in state [:threads thread] assoc :resolved-at seq))

(defmethod fold* :thread-reopened [state {:keys [thread]}]
  (update-in state [:threads thread] assoc :resolved-at nil))

(defmethod fold* :worker-steered [state {{:keys [summary outbox conversation mailbox-text]} :data :keys [thread] :as event}]
  (let [state (-> state (bump :outbox)
                  (assoc-in [:outbox outbox] {:id outbox :thread thread :reply nil :conversation conversation :text mailbox-text
                                              :state :pending :message nil}))]
    (add-summary (assoc-in state [:outbox (get-in event [:data :outbox]) :delivery] :steer) thread summary)))

(defmethod fold* :router-queued [state {{:keys [outbox conversation text origin]} :data :keys [thread]}]
  (-> state (bump :outbox)
      (assoc-in [:outbox outbox] {:id outbox :thread thread :reply nil :conversation conversation :text text
                                  :state :pending :message nil :origin origin})))

(defmethod fold* :router-registered [state {{:keys [conversation]} :data}]
  (-> state
      (update :tokens #(into {} (map (fn [[h t]] [h (cond-> t (= :router (:principal t)) (assoc :revoked true))]) %)))
      (update-in [:router :router] #(merge (when (= conversation (:conversation %)) (select-keys % [:paused :limit-seen]))
                                           {:id :router :conversation conversation}))))

(defmethod fold* :session-paused [state {{:keys [subject at] :as data} :data}]
  (update-in state (if (= "router" subject) [:router :router] [:workers subject])
             assoc :paused (dissoc data :subject) :limit-seen at))

(defmethod fold* :worker-failed-over [state {{:keys [subject at from to outbox conversation text]} :data :keys [thread]}]
  (-> state
      (bump :outbox)
      (update-in [:workers subject] assoc :model to :failover-from from :limit-seen at :paused nil)
      (assoc-in [:outbox outbox] {:id outbox :thread thread :reply nil :conversation conversation
                                  :text text :state :pending :message nil})))

(defmethod fold* :session-resumed [state {{:keys [subject outbox conversation text]} :data :keys [thread at]}]
  (cond-> (-> state
              (update-in (if (= "router" subject) [:router :router] [:workers subject]) dissoc :paused)
              (assoc :last-resume (event-ms at)))
    outbox (-> (bump :outbox)
               (assoc-in [:outbox outbox] {:id outbox :thread thread :reply nil :conversation conversation
                                           :text text :state :pending :message nil}))))

(defmethod fold* :note [state {{:keys [text]} :data :keys [thread]}]
  (assoc-in state [:threads thread :summary] text))

(defmethod fold* :milestone [state {{:keys [text news]} :data :keys [thread seq]}]
  (cond-> (assoc-in state [:threads thread :summary] text)
    news (assoc-in [:threads thread :milestone-seq] seq)))

(defmethod fold* :outbox-sent [state {{:keys [id message]} :data}]
  (cond-> state
    (= :pending (get-in state [:outbox id :state])) (update-in [:outbox id] assoc :state :sent :message message)))

(defmethod fold* :outbox-dropped [state {{:keys [id]} :data}]
  (cond-> state
    (#{:pending :sent} (get-in state [:outbox id :state])) (assoc-in [:outbox id :state] :dropped)))

(defmethod fold* :outbox-acked [state {{:keys [id]} :data}]
  (cond-> state
    (#{:pending :sent} (get-in state [:outbox id :state])) (assoc-in [:outbox id :state] :done)))

(defmethod fold* :thread-read [state {{:keys [thread seq]} :data}]
  (assoc-in state [:threads thread :read-seq] seq))

(defmethod fold* :draft-saved [state {{:keys [thread draft]} :data}]
  (assoc-in state [:threads thread :draft] draft))

(defmethod fold* :draft-discarded [state {{:keys [thread]} :data}]
  (update-in state [:threads thread] dissoc :draft))

(defmethod fold* :compacted [state {{:keys [outbox workers]} :data}]
  (-> state
      (update :outbox #(apply dissoc % outbox))
      (update :workers (fn [ws] (reduce (fn [ws id]
                                          (update ws id #(cond-> (dissoc % :jobs)
                                                           (:health %) (update :health select-keys [:classification :problem]))))
                                        ws workers)))))

(defmethod fold* :followup-filed [state {{:keys [id] :as f} :data :keys [thread seq at]}]
  (-> state (bump :followups)
      (assoc-in [:followups id] (assoc f :thread thread :seq seq :state :proposed :filed-at at))))

(defmethod fold* :followup-triaged [state {{:keys [ids to by for reason until after into-thread into-worker]} :data :keys [seq at]}]
  (reduce (fn [state id]
            (update-in state [:followups id]
                       #(-> (apply dissoc % :due :until :after :reason [:into])
                            (assoc :state to :triaged (cond-> {:by by :seq seq :at at} for (assoc :for for)))
                            (cond-> reason (assoc :reason reason)
                                    until (assoc :until until)
                                    after (assoc :after after)
                                    into-thread (assoc :into {:thread into-thread :worker into-worker})))))
          state ids))

(defmethod fold* :reply-answered [state {{:keys [id]} :data}]
  (let [reply (get-in state [:replies id])]
    (-> state (assoc-in [:replies id :state] :answered)
        (cond-> (get-in state [:outbox (:outbox reply)]) (assoc-in [:outbox (:outbox reply) :state] :done))
        (set-states :asks (concat (keys (:picks reply)) (keys (:answers reply)) (keys (:approved reply))) :answered))))
