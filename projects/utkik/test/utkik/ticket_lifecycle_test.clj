(ns utkik.ticket-lifecycle-test
  "The ticket lifecycle from admission to :done, :failed or :stopped, against a
  twin of the executors: varv super (its Workers, over the connector's wire)
  and agy's sessions.

  Promises: a stopped ticket stops with everything under it, and every agent
  that ran for them is cancelled, even one still starting; no other agent is
  cancelled; a ticket is done once its Worker is, and a parent once its parts
  are; the accept-mode the owner set outlives restarts. Soak:
  UTKIK_PROPS_SCALE=20 snabb test/run.clj utkik.ticket-lifecycle-test."
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [utkik.conn.varv :as varv]
            [utkik.connector :as connector]
            [utkik.props :as props]
            [utkik.server :as server]))

(defn- u [ctx command args]
  (server/handle ctx {:token (:token ctx) :command command :args args}))

(defn- ok! [ctx command args]
  (let [r (u ctx command args)]
    (when-not (contains? r :ok) (throw (ex-info (str command " refused") {:args args :response r})))
    (:ok r)))

;; {:tickets {id {:parent :kids :status :design? :asgn}}, :asgns {id {:ticket
;; :ended? :outcome}}, :owed #{assignments whose agent must not run on},
;; :barred #{assignments no agent may start for}, :mode}

(defn- open? [t] (not (#{:done :stopped} (:status t))))

(defn- under [m id]
  (mapcat #(cons % (under m %)) (sort (keep (fn [[k t]] (when (= id (:parent t)) k)) (:tickets m)))))

(defn- lift
  "M once the state of ticket ID has reached the tickets above it."
  [m id]
  (let [pid (get-in m [:tickets id :parent])
        p (get-in m [:tickets pid])
        kids (map #(get-in m [:tickets % :status]) (:kids p))]
    (if (and (= :implementing (:status p)) (every? #{:done :stopped} kids) (some #{:done} kids))
      (do (props/reached! (if (:parent p) :part-of-part-rolled-up :rolled-up))
          (lift (assoc-in m [:tickets pid :status] :done) pid))
      m)))

(defn- m-stop
  "M after the owner stops ticket ID. SESSIONS are the twin's; STARTING is the
  assignment whose agent is being started right now, if any."
  [m id sessions starting]
  (let [ids (cons id (filter #(open? (get-in m [:tickets %])) (under m id)))
        live (for [[aid a] (:asgns m) :when (and (some #{(:ticket a)} ids) (not (:ended? a)))] aid)
        started (set (map :asgn (vals sessions)))
        m (reduce #(assoc-in %1 [:tickets %2 :status] :stopped) m ids)
        m (reduce #(assoc-in %1 [:asgns %2 :ended?] true) m live)]
    (when (and (next ids) (seq live)) (props/reached! :cascaded))
    (doseq [s (vals sessions) :when (and (= :working (:state s)) (some #{(:asgn s)} live))]
      (props/reached! (if (= :varv (:source s)) :stopped-running-worker :stopped-running-neon)))
    (when (some #(not (or (started %) (= starting %))) live) (props/reached! :stopped-before-start))
    (-> m
        (update :owed into live)
        (update :barred into (remove #(or (started %) (= starting %)) live))
        (lift id))))

(defn- m-end
  "M after assignment AID ended with OUTCOME, as far as VERIFYING, or beyond."
  [m aid outcome]
  (let [{id :ticket ended? :ended?} (get-in m [:asgns aid])
        t (get-in m [:tickets id])
        m (update-in m [:asgns aid] assoc :ended? true :outcome outcome)]
    (cond
      (or ended? (not= aid (:asgn t))
          (not= (:status t) (if (get-in m [:asgns aid :neon?]) :designing :implementing))) m
      (= :failed outcome) (do (when (:parent t) (props/reached! :part-failed))
                              (assoc-in m [:tickets id :status] :failed))
      (and (= :done outcome) (= :implementing (:status t))) (assoc-in m [:tickets id :status] :verifying)
      :else m)))

(defn- m-verified [m]
  (reduce (fn [m id] (lift (assoc-in m [:tickets id :status] :done) id))
          m (sort (keep (fn [[id t]] (when (= :verifying (:status t)) id)) (:tickets m)))))

(defn- m-queued
  "M with assignment AID (a neon architect's when NEON?) as the latest of ticket ID."
  [m id aid neon?]
  (-> m
      (assoc-in [:asgns aid] {:ticket id :neon? neon? :ended? false})
      (update-in [:tickets id] assoc :asgn aid :status (if neon? :designing :implementing))))

;; {:n, :sessions {id {:source :ticket :asgn :state :cancels :archived?}},
;; :titles, :fault, :stop-next, :starting}

(defn- naming-assignments
  "Connector CONN, noting on TWIN the assignment each delivery starts, since
  varv itself hears only the ticket."
  [conn twin]
  (update conn :dispatch (fn [dispatch]
                           (fn [ctx payload]
                             (swap! twin assoc :starting (when (= :assign (:action payload)) payload))
                             (dispatch ctx payload)))))

(defn- start-session! [{:keys [twin during-start]} sid source ticket asgn]
  (during-start ticket asgn)
  (swap! twin assoc-in [:sessions sid] {:source source :ticket ticket :asgn asgn :state :working :cancels 0}))

(defn- cancel-session! [twin sid]
  (if (= :working (get-in @twin [:sessions sid :state]))
    (do (swap! twin update-in [:sessions sid] #(-> % (assoc :state :cancelled) (update :cancels inc))) {:ok true})
    {:error :not-running :message "not running"}))

(defn- varv-row [[sid {:keys [state archived?]}]]
  {:id sid :title sid :execution (if archived? :none state) :section (if archived? :archived :quiet) :status :quiet
   :asks-version 0 :asks [] :followups [] :worker (str "W" sid) :line (name state) :final (str sid " " (name state))
   :resolved-at (when archived? 1)})

(defn- varv-call
  "varv super's wire on the twin of RUN."
  [{:keys [twin model] :as run}]
  (fn [command {:keys [thread id title]} & _]
    (let [workers (filter #(= :varv (:source (val %))) (:sessions @twin))]
      (case command
        :sections {:ok {:sections [{:section :quiet :threads (mapv varv-row (sort workers))}] :backlog []}}
        :thread {:ok (-> (varv-row [id (get-in @twin [:sessions id])])
                         (assoc :workers [{:id "W0" :state :failed} {:id "W1" :state (get-in @twin [:sessions id :state])}]))}
        (if (:fault @twin)
          (do (swap! twin assoc :fault false)
              (props/reached! :varv-away)
              (when-let [{:keys [ticket assignment]} (:starting @twin)]
                (when (not= assignment (get-in @model [:tickets ticket :asgn]))
                  (props/reached! :superseded-start-failed)))
              {:error :down :message "varv went away"})
          (case command
            :thread! (let [sid (str "T" (:n (swap! twin update :n inc)))]
                       (swap! twin assoc-in [:titles sid] (second (re-find #"^\[([^\]]+)\]" title)))
                       {:ok sid})
            :start-worker! (let [ticket (get-in @twin [:titles thread])]
                             (start-session! run thread :varv ticket (get-in @twin [:starting :assignment]))
                             {:ok {:thread thread}})
            :cancel! (cancel-session! twin thread)
            {:error :unknown-command :message (name command)}))))))

(defn- agy-dispatch
  "agy's end of the outbox on the twin of RUN: it reports the end of a turn it
  is told to cancel, as agy acp does."
  [{:keys [twin] :as run}]
  (fn [_ {:keys [action ticket assignment external-session thread]}]
    (case action
      :assign (let [sid (str "s" (:n (swap! twin update :n inc)))]
                (start-session! run sid :agy ticket assignment)
                [{:command :assignment-started! :args {:assignment assignment :external-session sid}}])
      :cancel (do (when-not (= thread (str "agy:" external-session))
                    (throw (ex-info "a cancel names no agy session" {:error :invalid})))
                  (cancel-session! twin external-session)
                  [{:command :assignment-ended! :args {:assignment assignment :outcome :cancelled}}])
      [])))

(defn- expect= [what expected actual data]
  (when-not (= expected actual)
    (throw (ex-info (str what ": expected " (pr-str expected) ", got " (pr-str actual)) data))))

(defn- check!
  "What holds after every step: each ticket's phase, and the accept-mode."
  [{:keys [ctx model]}]
  (let [m @model]
    (expect= "ticket phases" (update-vals (:tickets m) :status)
             (into {} (map (juxt :id :phase)) (ok! @ctx :tickets {})) {:model m})
    (expect= "stopped tickets with an assignment at work" []
             (filterv #(and (= :stopped (:phase %)) (:active-assignment %)) (ok! @ctx :tickets {})) {:model m})
    (expect= "accept-mode" (:mode m) (:accept-mode (ok! @ctx :policy {})) {})))

(defn- sync! [{:keys [ctx model twin varv-opts]} torn?]
  (let [cctx (:conn-ctx @ctx)
        cut (atom false)
        cctx (cond-> cctx
               torn? (update :call (fn [call] (fn [command args]
                                                (if (= :pass-verify! command)
                                                  (do (reset! cut true) {:error :down :message "utkik died here"})
                                                  (call command args))))))]
    (try (varv/sync! cctx varv-opts)
         (catch clojure.lang.ExceptionInfo e (when-not @cut (throw e))))
    (swap! model (fn [m]
                   (reduce (fn [m [_ s]]
                             (if (or (= :working (:state s)) (get-in m [:asgns (:asgn s) :ended?])) m
                                 (do (when (:archived? s) (props/reached! :archived-worker-settled))
                                     (m-end m (:asgn s) (:state s)))))
                           m (sort (filter #(= :varv (:source (val %))) (:sessions @twin))))))
    (if @cut (props/reached! :torn-before-verify) (swap! model m-verified))))

(defn- settle!
  "Lets the outbox drain and varv sync until nothing is owed, then checks what
  must hold of the agents, and that nothing more is written."
  [{:keys [ctx clock model twin] :as run}]
  (dotimes [_ 4]
    (swap! clock + 600000)
    (server/drain-outbox! @ctx)
    (sync! run false))
  (check! run)
  (let [m @model]
    (expect= "undelivered effects" [] (vec (remove #(= :done (:state %)) (ok! @ctx :outbox {}))) {})
    (doseq [[sid {:keys [asgn state cancels] :as s}] (:sessions @twin)]
      (when (and ((:owed m) asgn) (= :working state)) (throw (ex-info (str sid " runs on after its ticket stopped") {:session s :model m})))
      (when (and (pos? cancels) (not ((:owed m) asgn)) (not ((:barred m) asgn))) (throw (ex-info (str sid " was cancelled though nobody stopped its ticket") {:session s :model m})))
      (when (and ((:barred m) asgn) (zero? cancels)) (throw (ex-info (str sid " was started for a ticket already stopped and not cancelled") {:session s :model m}))))
    (doseq [[id {:keys [status kids]}] (:tickets m)
            :let [{:keys [work-state trouble]} (ok! @ctx :thread {:id (str "ticket:" id)})]]
      (when-let [ws ({:done :done :stopped :cancelled :failed :failed} status)] (expect= (str id " work state") ws work-state {:model m}))
      (when (and (= :implementing status) (seq kids))
        (expect= (str id " is in trouble") (boolean (some #(= :failed (get-in m [:tickets % :status])) kids)) (some? trouble) {:model m})))
    (let [before (:seq (ok! @ctx :ping {}))]
      (server/drain-outbox! @ctx)
      (sync! run false)
      (expect= "a settled utkik writes nothing" before (:seq (ok! @ctx :ping {})) {}))))

(defn- pick
  "The I-th (wrapping) ticket id of model M for which PRED holds, or nil."
  [m i pred]
  (let [ids (sort (keep (fn [[id t]] (when (pred t) id)) (:tickets m)))]
    (when (seq ids) (nth ids (mod i (count ids))))))

(defn- latest-asgn [ctx id]
  (last (sort-by #(parse-long (subs % 1)) (map :id (filter #(= id (:ticket %)) (ok! ctx :assignments {}))))))

(defn- stop! [{:keys [ctx model twin]} id starting]
  ;; Uncommitted effects stay in the outbox, so a stop during a drain does not start another.
  (ok! (assoc @ctx :drain-on-commit false) :stop-ticket! {:ticket id :reason "enough"})
  (swap! model m-stop id (:sessions @twin) starting))

(defn- step! [{:keys [ctx model twin restart! spec-dir k] :as run} [op i x]]
  (let [m @model
        k (swap! k inc)
        started (set (map :asgn (vals (:sessions @twin))))
        queued! (fn [id neon?] (swap! model m-queued id (latest-asgn @ctx id) neon?))]
    (case op
      (:small :big)
      (let [{:keys [ticket]} (ok! @ctx :ingest! {:id (str "i" k) :source :tern :project (if (= :big op) "utkik" "cv") :text (str "work " k)})]
        (queued! ticket (= :big op)))
      :propose (when-let [id (pick m i #(and (= :designing (:status %)) (started (:asgn %))))]
                 (ok! @ctx :propose-plan! {:ticket id :spec-path (str (fs/path spec-dir (str "d" k ".html"))) :spec-body (str "v" k) :summary "plan"
                                           :children (vec (for [n (range x)] {:title (str "part " n) :project "cv" :brief "do it"}))})
                 (swap! model update-in [:tickets id] assoc :status :awaiting-design-approval :parts (max 1 x)))
      :approve (when-let [id (pick m i #(= :awaiting-design-approval (:status %)))]
                 (let [{:keys [children]} (ok! @ctx :approve-design! {:ticket id})]
                   (expect= "parts" (get-in m [:tickets id :parts]) (count children) {})
                   (when (some #(contains? (:tickets m) %) children) (props/reached! :design-revised))
                   (swap! model update-in [:tickets id] assoc :status :implementing :kids children)
                   (doseq [c children]
                     (swap! model assoc-in [:tickets c] {:parent id})
                     (queued! c false))))
      :escalate (when-let [id (pick m i #(= :implementing (:status %)))]
                  (ok! @ctx :escalate-design! {:ticket id :reason "gap"})
                  (queued! id true))
      :retry (when-let [id (pick m i #(= :failed (:status %)))]
               (let [neon? (get-in m [:asgns (get-in m [:tickets id :asgn]) :neon?])]
                 (ok! @ctx :dispatch-assignment! {:ticket id :executor-role (if neon? :neon-architect :opus-implementer)
                                                  :spec-sha (get-in (ok! @ctx :ticket {:id id}) [:mandate :scope :spec-sha])})
                 (queued! id neon?)
                 (props/reached! :retried)))
      :stop (when-let [id (pick m i #(not= :stopped (:status %)))] (stop! run id nil))
      :stop-starting (swap! twin assoc :stop-next true)
      :finish (let [live (sort (keep (fn [[sid s]] (when (= :working (:state s)) sid)) (:sessions @twin)))
                    [outcome archived?] x]
                (when (seq live)
                  (let [sid (nth live (mod i (count live)))
                        {:keys [source asgn]} (get-in @twin [:sessions sid])]
                    (swap! twin update-in [:sessions sid] assoc :state outcome :archived? archived?)
                    (when (= :agy source)
                      (ok! @ctx :assignment-ended! {:assignment asgn :outcome outcome :summary "turn over"})
                      (swap! model m-end asgn outcome)))))
      :mode (do (ok! @ctx :set-accept-mode! {:mode i}) (swap! model assoc :mode i))
      :fault (swap! twin assoc :fault true)
      :drain (server/drain-outbox! @ctx)
      :sync (sync! run false)
      :sync-torn (sync! run true)
      :restart (do (restart!)
                   (when (not= :observe (:mode m)) (props/reached! :mode-outlived-restart)))
      :settle (settle! run))
    (check! run)))

(defn- run-case [steps]
  (let [dir (str (fs/create-temp-dir {:prefix "utkik-lifecycle"}))
        spec-dir (str (fs/path dir "docs"))
        clock (atom 1766140000000)
        ctx (atom nil)
        model (atom {:tickets {} :asgns {} :owed #{} :barred #{} :mode :observe})
        twin (atom {:n 0 :sessions {} :titles {} :fault false :stop-next false})
        run {:ctx ctx :clock clock :model model :twin twin :spec-dir spec-dir :k (atom 0)}
        run (assoc run :during-start (fn [ticket asgn]
                                       (when (and (:stop-next @twin) (open? (get-in @model [:tickets ticket])))
                                         (swap! twin assoc :stop-next false)
                                         (stop! run ticket asgn)
                                         (props/reached! :stopped-while-starting))))
        varv-opts {:call (varv-call run)}
        start! #(reset! ctx (server/start! {:dir dir :connectors [:agy :varv :local] :connectors? false :outbox-worker? false
                                            :drain-on-commit false :now (fn [] @clock) :policy {:spec-dir spec-dir}
                                            :connector-opts {:varv varv-opts}
                                            :jev-classify (fn [_ & _] {:available false :says-small false :confident false})}))
        run (assoc run :varv-opts varv-opts :restart! (fn [] (server/stop! @ctx) (start!)))
        agy (connector/connector :agy)
        varv (connector/connector :varv)]
    (connector/register! {:source :agy :dispatch (agy-dispatch run)})
    (connector/register! (naming-assignments varv twin))
    (start!)
    (try
      ;; :fault makes the daemon report each failed dispatch, thousands of lines a run.
      (binding [*err* (java.io.StringWriter.)]
        (doseq [s steps] (step! run s))
        (settle! run))
      true
      (finally
        (server/stop! @ctx)
        (if agy (connector/register! agy) (connector/unregister! :agy))
        (connector/register! varv)
        (fs/delete-tree dir)))))

(def ^:private g-i (gen/choose 0 5))

(def ^:private g-end
  (gen/tuple (gen/frequency [[4 (gen/return :done)] [2 (gen/return :failed)] [1 (gen/return :cancelled)]]) gen/boolean))

(def ^:private step-gens
  {:small (gen/return [:small])
   :big (gen/return [:big])
   :propose (gen/tuple (gen/return :propose) g-i (gen/choose 0 3))
   :approve (gen/tuple (gen/return :approve) g-i)
   :escalate (gen/tuple (gen/return :escalate) g-i)
   :retry (gen/tuple (gen/return :retry) g-i)
   :stop (gen/tuple (gen/return :stop) g-i)
   :stop-starting (gen/return [:stop-starting])
   :finish (gen/tuple (gen/return :finish) g-i g-end)
   :mode (gen/tuple (gen/return :mode) (gen/elements [:off :observe :auto]))
   :fault (gen/return [:fault])
   :drain (gen/return [:drain])
   :sync (gen/return [:sync])
   :sync-torn (gen/return [:sync-torn])
   :restart (gen/return [:restart])
   :settle (gen/return [:settle])})

(def ^:private g-prelude
  "Where a case starts: nothing, a small ticket at work, a design approved
  into parts at work, whose own parts may be under way too, or a small ticket
  redesigned while varv is away, so its first Worker is still to start."
  (gen/let [n (gen/choose 1 3)
            kind (gen/frequency [[1 (gen/return :empty)] [2 (gen/return :small)] [4 (gen/return :parts)] [6 (gen/return :parts-of-parts)] [2 (gen/return :late-worker)]])]
    (let [parts [[:big] [:drain] [:propose 0 n] [:approve 0] [:drain]]]
      (case kind
        :empty []
        :small [[:small] [:drain]]
        :parts parts
        :late-worker [[:small] [:escalate 0] [:fault] [:drain] [:propose 0 1] [:approve 0] [:fault]]
        ;; ticket 1 is the first part
        :parts-of-parts (into parts [[:escalate 1] [:drain] [:propose 0 n] [:approve 0] [:drain]])))))

(def ^:private g-episodes
  "Up to three turns of events that a uniform walk seldom completes, since each
  needs its steps in order."
  (gen/fmap #(vec (apply concat %))
            (gen/vector (gen/elements [[[:escalate 0] [:drain] [:propose 0 2] [:approve 0]]
                                       [[:finish 0 [:failed false]] [:sync] [:retry 0]]
                                       [[:finish 0 [:done false]] [:sync-torn]]
                                       [[:finish 0 [:done true]] [:sync]]
                                       [[:mode :auto] [:restart]]
                                       [[:stop 0]]])
                        0 3)))

(def ^:private g-ending
  "How a case ends: as it stands, or with every agent finishing its work."
  (gen/frequency [[1 (gen/return [])]
                  [2 (gen/return (vec (mapcat (fn [_] [[:drain] [:finish 0 [:done false]] [:sync]]) (range 8))))]]))

(def ^:private g-case
  "Swarm: each case draws which steps it uses, their weights and a length."
  (gen/let [prelude g-prelude
            episodes g-episodes
            active (gen/not-empty (gen/set (gen/elements (sort (keys step-gens)))))
            weights (gen/vector (gen/choose 1 10) (count active))
            steps (let [g (gen/frequency (mapv (fn [w a] [w (step-gens a)]) weights (sort active)))]
                    (gen/frequency [[3 (gen/vector g 0 8)] [2 (gen/vector g 0 25)] [1 (gen/vector g 0 60)]]))
            ending g-ending]
    (vec (concat prelude episodes steps ending))))

(deftest a-replaced-part-ends-without-its-forerunners-parts
  ;; Cut down from a generated case: a revised design reuses the ids of the
  ;; parts it replaces, and the old parts' own parts kept the new one open.
  (is (run-case [[:big] [:drain] [:propose 0 1] [:approve 0] [:drain]
                 [:escalate 1] [:drain] [:propose 0 1] [:approve 0] [:drain]
                 [:escalate 0] [:drain] [:propose 0 1] [:approve 0] [:drain]
                 [:finish 2 [:done false]] [:sync]])))

(deftest a-superseded-start-that-fails-leaves-its-ticket-alone
  ;; Cut down from a generated case: varv refused the first Worker's start
  ;; again after the ticket was redesigned, and its trouble never cleared.
  (is (run-case [[:small] [:escalate 0] [:fault] [:drain] [:propose 0 0] [:approve 0] [:fault]])))

(deftest tickets-end-as-their-agents-and-owner-say
  (props/check "ticket lifecycle" 100
               #{:stopped-running-worker :stopped-running-neon :stopped-before-start :stopped-while-starting :cascaded
                 :rolled-up :part-of-part-rolled-up :part-failed :retried :design-revised :archived-worker-settled
                 :torn-before-verify :varv-away :mode-outlived-restart :superseded-start-failed}
               (prop/for-all [steps g-case] (run-case steps))))
