(ns utkik.conn.varv
  "The :varv connector: varv super's threads, asks and follow-ups in utkik,
  and owner decisions carried back. It speaks varv super's loopback EDN wire
  format itself (one request map per line, {:command :args :token :id}), so
  utkik needs nothing of varv on its classpath.

  Inbound, one full sync projects varv's :sections read: each T<n> becomes
  thread varv:T<n>, each open ask a :choice or :approval card a<m>, each open
  follow-up a :triage card f<m>, and a live card varv no longer shows is
  resolved. A background loop syncs at start, then again after varv events
  ({:command :wait}, or polling :events where varv has no :wait), backing off
  while varv is down. Outbound, :dispatch maps a decision to varv's :reply!,
  :approve!, :steer!, :accept-followups!, :triage-followups!, :dismiss!,
  :cancel! or :archive!.

  Options (ctx :options :varv): :dir (default super-dir), :call (fn [command
  args & [id]] response) in place of the socket, :timeout-s for :wait (30),
  :poll-ms (2000), :min-sync-ms between full syncs (1000), :backoff-ms
  [first max] while varv is down ([1000 30000])."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [utkik.connector :as connector])
  (:import [java.net InetSocketAddress Socket]
           [java.time Instant LocalDate ZoneId]))

;; ---------------------------------------------------------------- wire

(defn super-dir
  "VARV_SUPER_DIR, else the first of ~/.local/share/varv/super and
  ~/.local/share/bbh/super that has a port file, else the first."
  []
  (or (System/getenv "VARV_SUPER_DIR")
      (let [share (fs/path (System/getProperty "user.home") ".local" "share")
            dirs (map #(str (fs/path share % "super")) ["varv" "bbh"])]
        (or (first (filter #(fs/exists? (fs/path % "port")) dirs)) (first dirs)))))

(defn- down! [dir msg] (throw (ex-info (str "varv super is down: " msg) {:error :down :dir dir})))

(defn socket-call
  "Sends {:command COMMAND :args ARGS} to varv super under DIR and returns its
  response map. The token is DIR's owner token, else VARV_SUPER_TOKEN. Throws
  {:error :down} when varv is not running or does not answer within
  TIMEOUT-MS. varv runs an ID once and answers a repeat with the first result."
  [dir command args & {:keys [timeout-ms id] :or {timeout-ms 10000}}]
  (let [pf (fs/path dir "port")
        tf (fs/path dir "token")
        _ (when-not (fs/exists? pf) (down! dir (str "no " pf)))
        port (parse-long (str/trim (slurp (str pf))))
        token (or (when (fs/exists? tf) (str/trim (slurp (str tf)))) (System/getenv "VARV_SUPER_TOKEN"))]
    (try
      (with-open [sock (doto (Socket.)
                         (.connect (InetSocketAddress. "127.0.0.1" (int port)) 2000)
                         (.setSoTimeout (int timeout-ms)))
                  out (io/writer (.getOutputStream sock))
                  in (io/reader (.getInputStream sock))]
        (.write out (pr-str {:command command :args args :token token
                             :id (or id (format "utkik-%d-%08x" (System/currentTimeMillis) (rand-int Integer/MAX_VALUE)))}))
        (.write out "\n")
        (.flush out)
        (if-let [line (.readLine in)]
          (edn/read-string line)
          (down! dir "it closed the connection")))
      (catch java.io.IOException e (down! dir (ex-message e))))))

(defn caller
  "The (fn [command args & [id]] response) OPTS name: its :call, else socket-call on
  its :dir (default super-dir)."
  [opts]
  (or (:call opts)
      (let [dir (or (:dir opts) (super-dir))]
        (fn [command args & [id]]
          (socket-call dir command args
                       :id id
                       :timeout-ms (if (= :wait command) (* 1000 (+ 10 (:timeout-s args 30))) 10000))))))

(defn- ok!
  "The :ok value of RESPONSE to COMMAND, or the varv refusal thrown as ex-info."
  [command response]
  (if (contains? response :ok)
    (:ok response)
    (throw (ex-info (str "varv " (name command) ": " (some-> (:error response) name) " " (or (:message response) ""))
                    (assoc response :varv-command command)))))

(defn- varv! [call command args & [id]] (ok! command (call command args id)))

;; ---------------------------------------------------------------- projection

(def work-state-of
  "varv's :execution as a utkik work state."
  {:none :idle :queued :queued :starting :working :working :working :cancelling :working
   :waiting :waiting :done :done :failed :failed :cancelled :cancelled})

(defn thread-id [varv-id] (str "varv:" varv-id))

(defn varv-id
  "The varv thread id (T12) of utkik thread id TID (varv:T12)."
  [tid]
  (second (re-matches #"varv:(.+)" (str tid))))

(defn- first-line [s]
  (when-let [l (some->> (str/split-lines (str s)) (map str/trim) (remove str/blank?) first)]
    (if (> (count l) 160) (str (subs l 0 159) "…") l)))

(defn- recommended-index
  "varv recommends an option by its :id; utkik by its 1-based position."
  [options recommended]
  (when (some? recommended)
    (or (some (fn [[i o]] (when (= (str recommended) (str (if (map? o) (:id o) o))) (inc i)))
              (map-indexed vector options))
        recommended)))

(defn ask-card
  "The utkik card for open ask ASK of varv thread ROW: :choice for a question
  or an ask with options, else :approval (a review or an action)."
  [row {:keys [id kind text options recommended details evidence revision evidence-sha]}]
  (let [options (vec options)]
    {:short-id id
     :kind (if (and (not= :review kind) (or (= :question kind) (seq options))) :choice :approval)
     :text text
     :options options
     :recommended (recommended-index options recommended)
     :details details
     :evidence evidence
     :blocking true
     :stale-meta {:asks-version (:asks-version row) :revision revision :evidence-sha evidence-sha
                  :varv-kind kind}}))

(defn followup-card
  "The utkik :triage card for open follow-up F."
  [{:keys [id title severity why brief evidence due]}]
  {:short-id id :kind :triage :text title :severity severity :why why :details brief :evidence evidence
   :due (boolean due) :blocking false})

(defn rows
  "Every thread row of a varv :sections response, with the open :low
  follow-ups of its :backlog added to their threads' :followups."
  [{:keys [sections backlog]}]
  (let [low (group-by :thread (map :item backlog))]
    (for [s sections t (:threads s)]
      (update t :followups #(vec (distinct (concat % (low (:id t)))))))))

(defn project-row
  "varv thread row ROW as utkik :upsert-thread! args with its open :cards."
  [row]
  (let [ws (work-state-of (:execution row) :idle)
        trouble (when (or (= :needs-attention (:section row)) (= :stuck (:status row)))
                  (or (first-line (:line row)) "needs attention"))
        worker (or (:worker row) (peek (:history row)))]
    {:id (thread-id (:id row))
     :handle (:id row)
     :title (or (:title row) (:id row))
     :preview (or (first-line (:line row)) (first-line (:final-preview row)))
     :project (or (:project row) (some-> (:repo row) str fs/file-name str))
     :work-state ws
     :trouble trouble
     :final (:final row)
     :final-from (:final-from row)
     :read (false? (:unread row))
     :updated-at (:updated-at row)
     :meta {:varv {:resolved-at (:resolved-at row) :section (:section row)}}
     :jump {:kind :varv-thread :thread (:id row) :worker worker}
     :cards (vec (concat (map #(ask-card row %) (filter #(= :open (:state % :open)) (:asks row)))
                         (map followup-card (:followups row))))}))

(def ^:private sent-fields [:handle :title :preview :project :work-state :trouble :final :final-from :updated-at :meta :jump])

;; utkik stamps :updated-at itself on every card change, so it is sent, not compared.
(def ^:private compared-fields (vec (remove #{:updated-at} sent-fields)))

(def ^:private compared-card-fields [:kind :text :options :recommended :details :evidence :severity :why :due :blocking :stale-meta])

(defn- same?
  "Whether A and B agree on KS, a nil value counting as absent."
  [ks a b]
  (let [norm #(into {} (remove (comp nil? val)) (select-keys % ks))]
    (= (norm a) (norm b))))

(defn plan
  "The utkik commands that bring CURRENT, the varv threads utkik has
  ({tid view with its live :cards}), to PROJECTED (project-row
  results). A projected card that utkik lacks or no longer has live is
  (re)opened; a live card varv no longer shows is resolved, except a
  :deferred one, which waits in utkik until its date. A thread new here that
  the owner has read in varv starts read. A thread varv newly
  archived is archived here too, marked :from-source so it is not sent back."
  [current projected]
  (let [by-id (into {} (map (juxt :id identity)) projected)]
    (vec
     (concat
      (for [{:keys [id cards] :as p} projected
            :let [cur (get current id)
                  live (into {} (map (juxt :short-id identity)) (:cards cur))
                  cards' (vec (for [c cards
                                    :let [l (live (:short-id c))]
                                    :when (or (nil? l) (not (same? compared-card-fields c l)))]
                                (cond-> c (nil? l) (assoc :state :open))))
                  fields (select-keys p sent-fields)
                  changed (or (nil? cur) (seq cards') (not (same? compared-fields p cur)))
                  resolved-at (get-in p [:meta :varv :resolved-at])
                  archive (and resolved-at (not= resolved-at (get-in cur [:meta :varv :resolved-at])))
                  new-final (and cur (:final p) (not= (:final-from p) (:final-from cur)))]
            c (concat (when changed
                        [{:command :upsert-thread!
                          :args (cond-> (assoc fields :id id :cards cards')
                                  new-final (assoc :message {:text (:final p) :from :them}))}])
                      (when (and (nil? cur) (:read p))
                        [{:command :read! :args {:thread id}}])
                      (when archive
                        [{:command :archive! :args {:thread id :from-source true}}]))]
        c)
      (for [[tid {:keys [cards]}] current
            :let [open (set (map :short-id (:cards (by-id tid))))]
            c cards
            :when (and (not (open (:short-id c))) (not= :deferred (:state c)))]
        {:command :resolve-card! :args {:thread tid :card (:short-id c) :state :resolved}})))))

;; ---------------------------------------------------------------- sync

(defonce ^:private lock (Object.))

(defn- ucall!
  "Runs COMMAND in utkik through CTX, returning :ok or throwing the refusal."
  [ctx command args]
  (let [r ((:call ctx) command args)]
    (if (contains? r :ok) (:ok r) (throw (ex-info (str "utkik " (name command) ": " (:message r)) r)))))

(defn current-threads
  "The varv threads utkik has, by id, each with its live cards: whole views,
  since plan compares fields that a list row leaves out."
  [ctx]
  (into {} (for [s (:sections (ucall! ctx :sections {:source :varv :include-archived true :full true}))
                 t (:threads s)]
             [(:id t) t])))

(defn- log! [& xs] (binding [*out* *err*] (apply println "utkik varv:" xs)))

(defn- ended-as
  "How the Worker on varv thread ROW ended, :done, :failed or :cancelled, or
  nil while it has not. varv shows no execution for an archived thread, so
  there its last Worker is asked for."
  [call {:keys [id execution resolved-at]}]
  (let [state (if (and resolved-at (= :none execution))
                (:state (last (:workers (varv! call :thread {:id id}))))
                execution)]
    (#{:done :failed :cancelled} state)))

(defn- settle-assignments!
  "Ends the varv assignments whose Worker ended on thread ROWS, and passes the
  tickets such a Worker finished: a varv Worker is done only once its own
  check and review gates passed. Both steps look at utkik's state rather than
  at each other, so a crash between them is made good by the next sync."
  [ctx call rows]
  (let [row-of (into {} (map (juxt :id identity)) rows)
        ours #(filter (fn [a] (= :varv (:executor a))) (ucall! ctx :assignments {}))]
    (doseq [{:keys [id external-session state]} (ours)
            :let [row (when (= :running state) (row-of external-session))
                  outcome (when row (ended-as call row))]
            :when outcome]
      (ucall! ctx :assignment-ended!
              {:assignment id :outcome outcome
               :summary (if (= :failed outcome) (or (:line row) (:final row)) (or (:final row) (:line row)))}))
    (let [done (set (map :id (filter #(= :done (:outcome %)) (ours))))]
      (doseq [t (ucall! ctx :tickets {})
              :when (and (= :verifying (:phase t)) (done (:active-assignment t)))]
        (ucall! ctx :pass-verify! {:ticket (:id t)})))))

(defn sync!
  "One full sync: varv's :sections projected into utkik through CTX, and the
  assignments varv finished ended here. Returns {:threads :commands :refused}.
  Throws {:error :down} when varv is down."
  [ctx opts]
  (locking lock
    (let [call (caller opts)
          snap (varv! call :sections {:final :full})
          rows (rows snap)
          projected (mapv project-row rows)
          cmds (plan (current-threads ctx) projected)
          refused (atom 0)]
      (doseq [{:keys [command args]} cmds]
        ;; One refused command (a card already gone, say) must not stop the rest.
        (let [r ((:call ctx) command args)]
          (when (:error r)
            (swap! refused inc)
            (log! command (or (:id args) (:thread args)) "refused:" (:message r)))))
      (settle-assignments! ctx call rows)
      {:threads (count projected) :commands (count cmds) :refused @refused})))

(defn- wait-events
  "Events after CURSOR: varv's :wait when it has one, else one :events poll
  (sleeping POLL-MS when there are none). Returns {:events :cursor}."
  [call {:keys [timeout-s poll-ms] :or {timeout-s 30 poll-ms 2000}} cursor stop?]
  (let [r (call :wait {:after cursor :timeout-s timeout-s})
        events (if (contains? r :ok)
                 (vec (:events (:ok r)))
                 (let [es (vec (varv! call :events {:after cursor}))]
                   (when (and (empty? es) (not (stop?))) (Thread/sleep (long poll-ms)))
                   es))]
    {:events events :cursor (reduce max cursor (keep :seq events))}))

(defn run-loop!
  "The background sync loop of HANDLE (from start): a full sync, then wait
  for varv events and sync again, until :stopped. While varv is down it backs
  off (doubling up to the max) and syncs in full when varv is back."
  [ctx opts {:keys [stopped status]}]
  (let [call (caller opts)
        [b0 bmax] (or (:backoff-ms opts) [1000 30000])
        min-sync (or (:min-sync-ms opts) 1000)
        stop? #(deref stopped)]
    (loop [cursor nil backoff b0]
      (when-not (stop?)
        (let [[cursor' backoff']
              (try
                (let [cursor (or cursor (varv! call :cursor {}))]
                  (when-not (= :up (:state @status))
                    (let [r (sync! ctx opts)]
                      (when (= :down (:state @status)) (log! "varv is back"))
                      (swap! status assoc :state :up :last-sync (System/currentTimeMillis) :last r :error nil
                             :syncs (inc (:syncs @status 0)))))
                  (let [{:keys [events] :as w} (wait-events call opts cursor stop?)]
                    (when (and (seq events) (not (stop?)))
                      (let [since (- (System/currentTimeMillis) (:last-sync @status 0))]
                        (when (< since min-sync) (Thread/sleep (long (- min-sync since)))))
                      (let [r (sync! ctx opts)]
                        (swap! status assoc :last-sync (System/currentTimeMillis) :last r :syncs (inc (:syncs @status 0)))))
                    [(:cursor w) b0]))
                (catch Exception e
                  (when (not= :down (:state @status))
                    (log! "sync failed, retrying with backoff:" (ex-message e)))
                  (swap! status assoc :state :down :error (ex-message e))
                  (let [deadline (+ (System/currentTimeMillis) backoff)]
                    (while (and (not (stop?)) (< (System/currentTimeMillis) deadline)) (Thread/sleep 50)))
                  ;; A restarted varv may have a new event log: start again from its cursor.
                  [nil (min bmax (* 2 backoff))]))]
          (recur cursor' backoff'))))))

(defn start
  "Starts the background sync loop. Returns its handle {:thread :stopped
  :status}."
  [ctx]
  (let [opts (get-in ctx [:options :varv])
        h {:stopped (atom false) :status (atom {:state :starting})}
        body (fn [] (try (run-loop! ctx opts h)
                         (catch Throwable e (log! "loop ended:" (ex-message e)))))
        t (doto (Thread. ^Runnable body "utkik-varv") (.setDaemon true) (.start))]
    (assoc h :thread t)))

(defn stop [{:keys [stopped ^Thread thread]}]
  (reset! stopped true)
  (when thread (.join thread 3000))
  nil)

;; ---------------------------------------------------------------- outbound

(defn- date-of [epoch-ms]
  (str (LocalDate/ofInstant (Instant/ofEpochMilli (long epoch-ms)) (ZoneId/systemDefault))))

(defn- option-id [card n]
  (let [o (nth (vec (:options card)) (dec n) nil)]
    (if (map? o) (:id o) o)))

(defn- message!
  "TEXT to varv thread T under request ID: a reply note when it has open asks,
  else :steer!."
  [call t text id]
  (let [vt (varv! call :thread {:id t})]
    (if (seq (filter #(= :open (:state %)) (:asks vt)))
      (varv! call :reply! {:thread t :asks-version (:asks-version vt) :picks {} :note text} id)
      (varv! call :steer! {:thread t :text text} id))))

(defn implementer-brief
  "Structured Worker brief for an Opus assignment dispatched to varv."
  [{:keys [ticket parent spec-path spec-sha text]}]
  (str "Utkik Implementer Assignment [" ticket "]"
       (when parent (str " (parent design: " parent ")"))
       "\n"
       (when spec-path
         (str "Approved Design Spec: " spec-path
              (when spec-sha (str " (sha256: " (subs spec-sha 0 (min 12 (count spec-sha))) ")"))
              "\n"))
       "\nTask:\n" text
       "\n\nStop-by-impact rule: Implement strictly within the approved design/mandate. "
       "If you hit an architectural contradiction or missing design invariant, do NOT improvise — "
       "escalate to Gemini Neon with: utkik escalate " (or parent ticket) " \"<reason>\""))

(defn- assign-varv! [call {:keys [ticket assignment project workflow model text request-id withdrawn] :as decision}]
  (let [title (str "[" ticket "] " (or (first-line text) ticket))
        vt (varv! call :thread! {:title title} (some-> request-id (str "/thread")))
        wf (or workflow :change)
        brief (implementer-brief decision)]
    (varv! call :start-worker! (cond-> {:thread vt :workflow wf :brief brief}
                                 project (assoc :project project)
                                 model (assoc :model model))
           (some-> request-id (str "/worker")))
    ;; The ticket was stopped while the answer to its start was lost: the repeat names the Worker, and it ends.
    (if withdrawn
      (let [r (call :cancel! {:thread vt :reason "Cancelled from utkik"} (some-> request-id (str "/cancel")))]
        (when-not (#{:not-running :no-worker} (:error r)) (ok! :cancel! r))
        [])
      [{:command :assignment-started!
        :args {:assignment assignment
               :external-session vt
               :jump {:kind :varv-thread :thread vt}}}])))

(defn outbound
  "Carries DECISION to varv with CALL. Returns the utkik commands that
  follow: the card it settled, resolved, or :assignment-started! for :assign.
  Each write goes under an id made from DECISION's :request-id, so sending the
  decision again does nothing twice."
  [call {:keys [action thread card text draft request-id] :as decision}]
  (if (= :assign action)
    (assign-varv! call decision)
    (let [t (or (varv-id thread) (throw (ex-info (str "not a varv thread: " thread) {:error :invalid})))
          sid (:short-id card)
          meta (:stale-meta card)
          triage? (= :triage (:kind card))
          resolved [{:command :resolve-card! :args {:thread thread :card sid :state :resolved}}]
          write! (fn [command args] (varv! call command args request-id))
          reply (fn [extra] (write! :reply! (merge {:thread t :asks-version (:asks-version meta) :picks {} :note ""} extra)))]
      (case action
        :send
        (if card
          (do (reply (cond (:option draft) {:picks {sid (option-id card (:option draft))}}
                           (not (str/blank? (:text draft))) {:answers {sid (:text draft)}}
                           :else (throw (ex-info (str sid " has nothing to send") {:error :invalid}))))
              resolved)
          (do (message! call t text request-id) []))

        :note (do (message! call t text request-id) [])

        :approve
        (do (if (:revision meta)
              (write! :approve! {:thread t :ask sid :revision (:revision meta) :evidence-sha (:evidence-sha meta)})
              (reply {:answers {sid "Approved"}}))
            resolved)

        :accept
        (do (when-not triage? (throw (ex-info "accept takes a follow-up" {:error :invalid})))
            (write! :accept-followups! {:ids [sid]})
            resolved)

        :defer
        (do (write! :triage-followups!
                   (merge {:ids [sid] :to :deferred}
                          (if (:after decision)
                            {:after (:after decision)}
                            {:until (date-of (or (:due-at card) (+ (System/currentTimeMillis) 86400000)))})))
            [])

        :dismiss
        ;; A reply would wake the Worker; varv's archive, which follows, closes the asks without one.
        (do (cond triage? (write! :triage-followups! {:ids [sid] :to :dismissed})
                  (:archiving decision) nil
                  card (reply {:dismiss [sid]})
                  :else (write! :dismiss! {:thread t}))
            [])

        :cancel
        (let [r (call :cancel! {:thread t :reason (or (:reason decision) "Cancelled from utkik")} request-id)]
          ;; A stopped ticket's Worker may have ended by itself, which is what the stop wants.
          (when-not (and (:ticket decision) (#{:not-running :no-worker} (:error r)))
            (ok! :cancel! r))
          [])

        :archive
        (let [vt (varv! call :thread {:id t})]
          (when (or (not (:resolved-at vt)) (some #(= :open (:state %)) (:asks vt)))
            (write! :archive! {:thread t}))
          [])

        []))))

(defn dispatch [ctx decision]
  (let [call (caller (get-in ctx [:options :varv]))]
    (locking lock (outbound call decision))))

(connector/register! {:source :varv :start start :stop stop :dispatch dispatch})
