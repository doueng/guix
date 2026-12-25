(ns utkik.sim.world
  "One deterministic run of the real daemon (utkik.server/start!, its
  utkik.db through simvfs, the :varv connector) against a twin of varv super,
  driven by a tape of stimuli and a seed that decides every storage fault.

  Safety is checked after every stimulus, and what must happen in the end after
  `settle!` has healed the disk and the wire. The oracle is kept outside
  utkik: what the client was acknowledged, what the twin carried out, and the
  log as it was when each commit returned.

  The harness runs the daemon without its background threads, so one thread
  does everything, in tape order."
  (:require [babashka.ffi :refer [defcfn]]
            [babashka.fs :as fs]
            [clojure.set :as set]
            [clojure.string :as str]
            [clojure.test.check.generators :as gen]
            [utkik.conn.varv :as varv]
            [utkik.model :as model]
            [utkik.server :as server]
            [utkik.sim.vfs :as vfs]
            [utkik.sqlite :as sq]
            [utkik.store :as store])
  (:import [java.util Random]))

(def ^:private epoch 1766140000000)

(def ^:private max-attempts 3)

(defn- violate! [kind msg data]
  (throw (ex-info msg (assoc data ::violation kind))))

(def ^:private empty-varv
  {:n 0 :threads {} :answered {} :carried-out [] :heard [] :wire []})

(defn- twin-write
  "[v' response] for write COMMAND on twin V, as varv super answers it."
  [v command {:keys [thread title text note]}]
  (let [did (fn [v what] (update v :carried-out conj what))]
    (case command
      :thread! (let [id (str "T" (inc (:n v)))]
                 [(-> v (update :n inc)
                      (assoc-in [:threads id] {:title title :state :none :asking? false})
                      (did [:thread title]))
                  {:ok id}])
      :start-worker! [(-> v (assoc-in [:threads thread :state] :working) (did [:worker thread])) {:ok {:thread thread}}]
      :steer! [(did v [:text text]) {:ok thread}]
      :reply! [(-> v (assoc-in [:threads thread :asking?] false) (did [:text note])) {:ok thread}]
      :cancel! (if (= :working (get-in v [:threads thread :state]))
                 [(-> v (assoc-in [:threads thread :state] :cancelled) (did [:cancel thread])) {:ok thread}]
                 [v {:error :not-running :message "not running"}])
      [v {:error :unknown-command :message (name command)}])))

(defn- twin-row [[id {:keys [title state asking?]}]]
  {:id id :title title :execution state :section :quiet :status :quiet :worker "W1" :line (name state)
   :final (when (= :done state) "finished") :asks-version 1 :followups []
   :asks (if asking? [{:id (str "a" id) :kind :question :text "which?" :options [] :state :open}] [])})

(defn- varv-call
  "The wire to the twin. A write is carried out once per request id, and the
  answer to a repeat is the first one, which is what varv super's commands
  table does. The head of :wire says how the next write goes wrong."
  [{:keys [varv root reach!]}]
  (fn [command {:keys [id] :as args} & [request-id]]
    (case command
      :sections {:ok {:sections [{:section :quiet :threads (mapv twin-row (sort (:threads @varv)))}] :backlog []}}
      :thread {:ok (twin-row [id (get-in @varv [:threads id])])}
      (let [fault (first (:wire @varv))
            down {:error :down :message "varv went away"}
            carry-out! (fn []
                         (or (when-let [r (get-in @varv [:answered request-id])]
                               (reach! :varv-answered-a-repeat)
                               r)
                             (let [[v r] (twin-write @varv command args)]
                               (reset! varv (cond-> v (and request-id (:ok r)) (assoc-in [:answered request-id] r)))
                               r)))]
        (swap! varv #(-> % (update :wire (comp vec rest)) (update :heard conj request-id)))
        (case fault
          :down down
          :answer-lost (do (carry-out!) (reach! :answer-lost) down)
          :power-cut-before (do (vfs/cut-power! root) down)
          :power-cut-after (do (carry-out!) (vfs/cut-power! root) (reach! :power-cut-after-delivery) down)
          (carry-out!))))))

(defn- rows [ctx] (store/outbox-rows (:db ctx) {:limit 100000}))

(defn- command-ids [ctx] (into #{} (map :id) (sq/query (:db ctx) "select id from commands")))

(defn- log-of [ctx] {:events (store/events (:db ctx) {:limit 100000}) :commands (command-ids ctx)})

(defcfn ^:private autocommit
  "0 while DB is inside a transaction."
  "sqlite3_get_autocommit" [:pointer] :int)

(defn- note-returned!
  "utkik asks the time before each commit, so all commits before have
  returned, also those that wrote no event and so notified nobody."
  [{:keys [ctx root durable]}]
  (when-let [c @ctx]
    (when-not (or (vfs/crashed? root) (zero? (autocommit (:db (:db c)))))
      (swap! durable assoc :commands (command-ids c)))))

(defn- start! [{:keys [ctx dir clock opts durable ids] :as run}]
  (reset! ctx (server/start! {:dir dir :connectors [:varv] :connectors? false :outbox-worker? false
                              :outbox-backoff-ms 1000 :outbox-max-attempts max-attempts
                              :now (fn [] (note-returned! run) @clock) :new-id (fn [] (str "in-" (swap! ids inc)))
                              ;; Called once per commit that wrote events, before anything else runs.
                              :notify (fn [_] (when @ctx (reset! durable (log-of @ctx))))
                              :policy {:spec-dir "/nonexistent/docs"}
                              :connector-opts {:varv opts}
                              :sqlite-opts {:vfs vfs/vfs-name :busy-timeout-ms 0}
                              :jev-classify (fn [_ & _] {:available false :says-small false :confident false})})))

(defn- request! [{:keys [ctx]} id command args]
  (server/handle @ctx {:token (:token @ctx) :id id :command command :args args}))

(defn- check-log!
  "The log holds everything that was there, in place, and at most one commit
  more than ACKED when one was under way."
  [{:keys [durable]} {:keys [events commands]} recovered?]
  (let [{acked :events acked-ids :commands} @durable]
    (when-not (= acked (vec (take (count acked) events)))
      (violate! :lost-commit "an acknowledged event is gone or changed"
                {:acked (count acked) :found (count events)}))
    (when-not (set/subset? acked-ids commands)
      (violate! :lost-commit "an acknowledged command is gone" {:gone (set/difference acked-ids commands)}))
    (when-not (= (map :seq events) (range 1 (inc (count events))))
      (violate! :event-order "event numbers have a gap or a repeat" {:seqs (mapv :seq events)}))
    (when (and (< (count acked) (count events)) (= acked-ids commands))
      (violate! :torn-commit "events are in the log without their command" {:acked (count acked) :found (count events)}))
    (when (and recovered? (< 1 (count (set/difference commands acked-ids))))
      (violate! :torn-commit "more than the commit under way appeared" {:new (set/difference commands acked-ids)}))))

(defn- check-client!
  "Each text the client sent is in the log at most once, and once if utkik
  said so."
  [{:keys [client]} events]
  (let [seen (frequencies (keep #(get-in % [:data :message :text]) events))]
    (doseq [[_ {:keys [text acked?]}] @client :when text]
      (when (< 1 (seen text 0)) (violate! :command-ran-twice "a command sent again ran again" {:text text}))
      (when (and acked? (zero? (seen text 0))) (violate! :lost-commit "an acknowledged message is gone" {:text text})))))

(defn- check-outbox!
  "No row vanishes or goes back from :done or :dead, first deliveries go out in
  commit order, no row is there without the command that enqueued it, and varv carried nothing out twice."
  [{:keys [outbox varv]} rows commands]
  (let [now (into {} (map (juxt :id identity)) rows)]
    (doseq [id (keys now)]
      (when-not (commands (str/replace id #"/dispatch-\d+$" ""))
        (violate! :torn-commit "an outbox row is there without its command" {:row id})))
    (doseq [[id was] @outbox]
      (when-not (now id) (violate! :lost-commit "an outbox row is gone" {:row id}))
      (when (and (not= :pending (:state was)) (not= (:state was) (:state (now id))))
        (violate! :outbox-went-back "a settled outbox row changed" {:row id :was (:state was) :now (:state (now id))})))
    (reset! outbox now)
    (let [firsts (->> (:heard @varv)
                      (keep #(when % (now (str/replace % #"/(thread|worker)$" ""))))
                      (map (juxt :seq :id))
                      distinct)]
      (when-not (= firsts (sort firsts))
        (violate! :out-of-order "rows were first sent out of commit order" {:sent (vec firsts)})))
    (when-let [twice (seq (keep (fn [[what n]] (when (< 1 n) what)) (frequencies (:carried-out @varv))))]
      (violate! :carried-out-twice "varv carried an outbox row out twice" {:what (vec twice)}))))

(defn- check!
  [{:keys [ctx durable] :as run} recovered?]
  (let [{:keys [events commands] :as log} (log-of @ctx)]
    (check-log! run log recovered?)
    (reset! durable log)
    (check-client! run events)
    (check-outbox! run (rows @ctx) commands)
    (when-not (= @(:state @ctx) (reduce model/fold model/empty-state events))
      (violate! :state-left-log "the state in memory is not the fold of the log" {}))))

(defn- recover!
  "The power comes back: what xSync did not cover may be gone, and the daemon
  starts again on what is left."
  [{:keys [ctx root reach!] :as run}]
  (try (server/stop! @ctx) (catch Exception _ nil))
  (reset! ctx nil)
  (vfs/arm! root false)
  (vfs/recover! root)
  (try (start! run)
       (catch Exception e (violate! :unrecoverable "utkik does not start after a power cut" {:cause (ex-message e)})))
  (let [ok (:integrity_check (first (sq/query (:db @ctx) "pragma integrity_check")))]
    (when-not (= "ok" ok) (violate! :corrupt "SQLite finds the file damaged" {:integrity ok})))
  (check! run true)
  (vfs/arm! root true)
  (reach! :recovered))

(defn- send!
  "The client sends COMMAND under ID, and remembers the answer."
  [{:keys [client last-sent root reach!] :as run} id command args]
  (let [r (request! run id command args)
        repeat? (contains? @client id)]
    (when (and repeat? (:ok r)) (reach! :client-resent))
    (when (and (:ok r) (vfs/crashed? root)) (reach! :acknowledged-then-power-cut))
    (reset! last-sent [id command args])
    (swap! client update id #(-> (merge {:text (:text args) :command command} %)
                                 (update :acked? (fn [a] (boolean (or a (contains? r :ok)))))))
    (if (:error r) [:error (:error r)] :ok)))

(defn- pick [xs i] (when (seq xs) (nth (vec xs) (mod i (count xs)))))

(defn- drain! [{:keys [ctx]}]
  (try (server/drain-outbox! @ctx)
       (catch Exception e [:drain-failed (ex-message e)])))

(defn- sync! [{:keys [ctx opts]}]
  (try (varv/sync! (:conn-ctx @ctx) opts)
       (catch Exception e [:sync-failed (ex-message e)])))

(defn- step!
  "Applies one stimulus and returns what is seen of it, for the trace."
  [{:keys [ctx clock varv root last-sent reach! k] :as run} [op i]]
  (let [id (str "c" (swap! k inc))
        state @(:state @ctx)]
    (swap! clock + 1000)
    (case op
      :ticket (send! run id :ingest! {:id id :source :tern :project "cv" :text (str "work " id)})
      :note (when-let [t (pick (sort (filter #(str/starts-with? % "varv:") (keys (:threads state)))) i)]
              (send! run id :note! {:thread t :text (str "note " id)}))
      :stop (when-let [t (pick (sort (keep (fn [[tid t]] (when-not (#{:done :stopped} (:phase t)) tid)) (:tickets state))) i)]
              (send! run id :stop-ticket! {:ticket t :reason "enough"}))
      :resend (when-let [[id command args] @last-sent] (send! run id command args))
      :finish (when-let [t (pick (sort (keep (fn [[id t]] (when (= :working (:state t)) id)) (:threads @varv))) i)]
                (swap! varv assoc-in [:threads t :state] (if (= 0 (mod i 3)) :failed :done)))
      :ask (when-let [t (pick (sort (keys (:threads @varv))) i)]
             (swap! varv assoc-in [:threads t :asking?] true)
             nil)
      :sync (sync! run)
      :tick (do (swap! clock + (nth [0 1000 8000 60000] (mod i 4)))
                (drain! run))
      :wire (do (swap! varv update :wire conj (nth [:down :answer-lost :power-cut-before :power-cut-after :fine] (mod i 5)))
                nil)
      :outage (do (swap! varv update :wire into (repeat (inc (mod i 8)) :down))
                  nil)
      :kill (vfs/cut-power! root)
      :restart (do (server/stop! @ctx) (reset! ctx nil)
                   (when-not (vfs/crashed? root)
                     (vfs/arm! root false)
                     (start! run)
                     (vfs/arm! root true)
                     (reach! :restarted))))))

(defn- check-settled!
  [{:keys [ctx varv reach!]}]
  (let [all (rows @ctx)
        state @(:state @ctx)
        done (frequencies (:carried-out @varv))
        ids (command-ids @ctx)
        by-title (into {} (map (fn [[id t]] [(second (re-find #"^\[([^\]]+)\]" (:title t))) [id t]])) (:threads @varv))]
    (when-let [due (seq (filter #(= :pending (:state %)) all))]
      (violate! :never-delivered "rows are due though varv is up" {:rows (mapv :id due)}))
    (doseq [{:keys [id payload attempts] row-state :state} all]
      (when (pos? attempts) (reach! :retried))
      (when (and (= :note (:action payload)) (= :done row-state) (not= 1 (done [:text (:text payload)])))
        (violate! :never-delivered "a row is :done but varv never heard of it" {:row id}))
      (when (and (#{:note :cancel} (:action payload)) (= :dead row-state))
        (reach! :dead)
        (when-not (ids (str id "/failed-" attempts))
          (violate! :failure-untold "a row died and the owner was not told" {:row id}))))
    (doseq [a (vals (:assignments state))
            :let [[t thread] (by-title (:ticket a))]
            ;; An assignment stopped before varv's answer arrived has no Worker utkik knows of.
            :when (and t (not= :none (:state thread)))]
      (when-not (or (= t (:external-session a)) (= :cancelled (:outcome a))
                    (some #(and (= :dead (:state %)) (<= max-attempts (:attempts %)) (= (:id a) (get-in % [:payload :assignment]))) all))
        (violate! :reply-lost "varv started a Worker utkik does not know of" {:assignment a :thread t}))
      (when (and (= t (:external-session a)) (= :cancelled (:outcome a)))
        (reach! :stopped-worker)
        (when (and (= :working (:state thread))
                   ;; varv was down for every attempt, and the owner was told.
                   (not-any? #(and (= :dead (:state %)) (= :cancel (get-in % [:payload :action]))
                                   (= (:id a) (get-in % [:payload :assignment])))
                             all))
          (violate! :never-delivered "a stopped ticket's Worker runs on" {:assignment a}))))
    (when (some #(= :done (:phase %)) (vals (:tickets state))) (reach! :ticket-done))))

(defn- settle! [{:keys [ctx varv clock root] :as run}]
  (when (vfs/crashed? root) (recover! run))
  (vfs/arm! root false)
  (swap! varv assoc :wire [])
  (dotimes [_ 3]
    (swap! clock + 600000)
    (server/drain-outbox! @ctx)
    (varv/sync! (:conn-ctx @ctx) (:opts run)))
  (check! run false)
  (check-settled! run))

(defn run-tape
  "Runs TAPE, a vector of stimuli, under SEED with the fault rates PPM (see
  utkik.sim.vfs). Returns {:violation nil-or-{:kind :message :at :data}, :reach
  set, :faults counts, :trace, :log, :varv}. Everything but the violation's
  data is a function of the arguments, which `same-run?` compares."
  [{:keys [seed ppm tape]}]
  (let [dir (str (fs/create-temp-dir {:prefix "utkik-sim"}))
        rng (Random. (long seed))
        reached (atom #{})
        reach! (fn [l] (swap! reached conj l) nil)
        varv (atom empty-varv)
        run {:dir dir :root dir :clock (atom epoch) :ctx (atom nil) :varv varv :k (atom 0) :ids (atom 0)
             :client (atom (sorted-map)) :last-sent (atom nil) :outbox (atom {}) :reach! reach!
             :durable (atom {:events [] :commands #{}})}
        run (assoc run :opts {:call (varv-call run)})
        trace (atom [])]
    (vfs/register! dir (fn [lo hi] (+ lo (.nextInt rng (int (- hi lo))))) ppm)
    (try
      (binding [*err* (java.io.StringWriter.)]
        (start! run)
        (vfs/arm! dir true)
        (let [violation
              (try
                (doseq [s tape]
                  (let [seen (step! run s)]
                    (swap! trace conj [s seen (:last-seq (some-> @(:ctx run) :state deref))])
                    (if (or (vfs/crashed? dir) (nil? @(:ctx run)))
                      (if (vfs/crashed? dir) (recover! run) (start! run))
                      (check! run false))))
                (settle! run)
                nil
                (catch Exception e
                  {:kind (::violation (ex-data e) :harness-threw) :message (ex-message e)
                   :at (count @trace) :data (dissoc (ex-data e) ::violation)}))]
          {:violation violation
           :reach (into @reached (keys (vfs/stats dir)))
           :faults (vfs/stats dir)
           :trace @trace
           :log (when (and @(:ctx run) (not (vfs/crashed? dir))) [(log-of @(:ctx run)) (rows @(:ctx run))])
           :varv @varv}))
      (finally
        (when-let [ctx @(:ctx run)] (try (server/stop! ctx) (catch Exception _ nil)))
        (vfs/unregister! dir)
        (fs/delete-tree dir)))))

(def ^:private g-ppm
  ;; A commit is some ten writes, so at 60000 about half of them fail, and past
  ;; that a run stays empty.
  (gen/let [rates (gen/vector (gen/elements [0 0 3000 20000 60000]) 5)]
    (zipmap [:crash-ppm :short-write-ppm :enospc-ppm :fsync-ppm :busy-ppm]
            (update rates 0 min 20000))))

(def ^:private g-tape
  ;; Without a ticket there is no Worker, no varv thread and nothing to deliver.
  ;; Shrinking the mix would draw another tape, so only the tape itself shrinks.
  (gen/let [others (gen/no-shrink (gen/set (gen/elements [:note :stop :resend :finish :ask :sync :tick :wire :outage :kill :restart]) {:min-elements 3}))
            weights (gen/no-shrink (gen/fmap #(update % 0 + 4) (gen/vector (gen/choose 1 8) (inc (count others)))))]
    (gen/vector (gen/frequency (mapv (fn [w op] [w (gen/tuple (gen/return op) (gen/choose 0 59))])
                                     weights (cons :ticket (sort others))))
                1 60)))

(def g-case
  "A case for run-tape. The swarm draws which stimuli and faults a case has, and
  how often."
  (gen/hash-map :seed (gen/choose 0 Integer/MAX_VALUE) :ppm g-ppm :tape g-tape))

(defn same-run? [a b]
  (apply = (map #(select-keys (update % :violation dissoc :data) [:violation :reach :faults :trace :log :varv]) [a b])))
