(ns varv.sim.world
  "Deterministic simulation harness (VOPR) for varv-super (Stage 1 of
  Antithesis-in-a-Box, docs/deterministic-sim-design.html).

  Runs a single-threaded discrete-event simulation over:
  - real varv.super.model (decide, fold, outbox-plan, next-due, answered-in-chat)
  - real varv.super.store on real SQLite (with fault-injecting crash-before-fsync,
    SQLITE_FULL and SQLITE_BUSY simulation + full store/replay verification)
  - real varv.limits (5-hour/Opus/weekly limit parsing and transient detection)
  - SimProvider (mock Claude/Codex/OpenRouter provider protocol)
  - SimRepo (concurrent Worker + person jj edit/conflict/off-stack landing model)
  - SimHost (in-process mailboxes, session transcripts and at-most-once delivery)
  - Slow/hung Inbox listener (notify-views! stall model)
  - Rolling state digest, double-run determinism check, mandatory reach tracking,
    and Zeller's ddmin delta-debugging shrinker."
  (:require [clojure.string :as str]
            [varv.limits :as limits]
            [varv.super.model :as model]
            [varv.super.store :as store])
  (:import [java.time Instant ZoneId]))

;;; ---- Deterministic SplitMix64 PRNG (matching virke.sim.RngTree) ----

(def ^:private splitmix-gamma (unchecked-long 0x9e3779b97f4a7c15))
(def ^:private splitmix-m1 (unchecked-long 0xbf58476d1ce4e5b9))
(def ^:private splitmix-m2 (unchecked-long 0x94d049bb133111eb))

(defn make-rng [seed]
  (atom (long seed)))

(defn next-u64! [rng]
  (let [s (swap! rng #(unchecked-add % splitmix-gamma))
        z (unchecked-multiply (bit-xor s (unsigned-bit-shift-right s 30)) splitmix-m1)
        z (unchecked-multiply (bit-xor z (unsigned-bit-shift-right z 27)) splitmix-m2)]
    (bit-xor z (unsigned-bit-shift-right z 31))))

(defn fork-rng [rng domain]
  (let [h (reduce (fn [acc b]
                    (unchecked-multiply (bit-xor acc (long b)) (unchecked-long 0x100000001b3)))
                  (bit-xor @rng (unchecked-long 0xcbf29ce484222325))
                  (.getBytes (str domain) "UTF-8"))]
    (make-rng h)))

(defn rand-range!
  "Deterministic integer in [lo, hi-excl)."
  [rng lo hi-excl]
  (assert (< lo hi-excl) "rand-range! requires lo < hi-excl")
  (let [span (- hi-excl lo)
        u (unsigned-bit-shift-right (next-u64! rng) 1)]
    (+ lo (mod u span))))

(defn chance?! [rng ppm]
  (cond
    (<= ppm 0) false
    (>= ppm 1000000) true
    :else (< (rand-range! rng 0 1000000) ppm)))

;;; ---- Fault Profiles (Swarm Testing) ----

(def clean-profile
  {:name "clean"
   :sqlite-enospc-ppm 0
   :sqlite-busy-ppm 0
   :crash-before-fsync-ppm 0
   :actor-sigkill-ppm 0
   :llm-429-529-ppm 0
   :llm-5h-limit-ppm 0
   :jj-conflict-ppm 0
   :inbox-stall-ppm 0
   :inbox-stall-ms 0})

(def default-profile
  {:name "default"
   :sqlite-enospc-ppm 15000
   :sqlite-busy-ppm 35000
   :crash-before-fsync-ppm 35000
   :actor-sigkill-ppm 40000
   :llm-429-529-ppm 120000
   :llm-5h-limit-ppm 80000
   :jj-conflict-ppm 200000
   :inbox-stall-ppm 80000
   :inbox-stall-ms 120000})

(def chaos-profile
  {:name "chaos"
   :sqlite-enospc-ppm 40000
   :sqlite-busy-ppm 80000
   :crash-before-fsync-ppm 80000
   :actor-sigkill-ppm 100000
   :llm-429-529-ppm 220000
   :llm-5h-limit-ppm 140000
   :jj-conflict-ppm 350000
   :inbox-stall-ppm 150000
   :inbox-stall-ms 120000})

(defn swarm-draw-profile! [rng]
  (if (zero? (rand-range! rng 0 2))
    (case (int (rand-range! rng 0 4))
      0 (assoc clean-profile :name "sparse-sqlite"
               :sqlite-enospc-ppm (rand-range! rng 20000 80000)
               :sqlite-busy-ppm (rand-range! rng 40000 150000)
               :crash-before-fsync-ppm (rand-range! rng 40000 140000))
      1 (assoc clean-profile :name "sparse-outbox"
               :actor-sigkill-ppm (rand-range! rng 60000 200000))
      2 (assoc clean-profile :name "sparse-llm"
               :llm-429-529-ppm (rand-range! rng 120000 350000)
               :llm-5h-limit-ppm (rand-range! rng 80000 240000))
      (assoc clean-profile :name "sparse-jj-inbox"
             :jj-conflict-ppm (rand-range! rng 180000 450000)
             :inbox-stall-ppm (rand-range! rng 80000 250000)
             :inbox-stall-ms 120000))
    (assoc chaos-profile
           :name "swarm-chaos"
           :sqlite-enospc-ppm (rand-range! rng 5000 50000)
           :sqlite-busy-ppm (rand-range! rng 10000 100000)
           :crash-before-fsync-ppm (rand-range! rng 10000 100000)
           :actor-sigkill-ppm (rand-range! rng 20000 120000)
           :llm-429-529-ppm (rand-range! rng 40000 220000)
           :llm-5h-limit-ppm (rand-range! rng 30000 160000)
           :jj-conflict-ppm (rand-range! rng 80000 350000)
           :inbox-stall-ppm (rand-range! rng 40000 180000))))

;;; ---- Protocols (exact Stage 1 design) ----

(defprotocol SimProvider
  (request-turn [this rng clock model req]
    "Returns {:delay-ms N :outcome (:ok | :truncated | :transient | :limit | :drop)
              :status 200|429|529 :error-text str :actions [...] :usage {:teq N}}"))

(defprotocol SimRepo
  (create-workspace! [this worker-id base-rev])
  (edit-files! [this worker-id files rng])
  (land! [this worker-id] "Returns :ok | {:conflict [files]} | :off-stack | :io-error"))

;;; ---- Default Mock Provider (exercises real varv.limits) ----

(def ^:private london-zone (ZoneId/of "Europe/London"))

(defrecord MockLLMProvider [profile]
  SimProvider
  (request-turn [_ rng clock model req]
    (let [delay-ms (rand-range! rng 2000 45000)
          teq (rand-range! rng 50000 400000)]
      (cond
        (chance?! rng (:llm-5h-limit-ppm profile))
        (let [hours (rand-range! rng 1 6)
              err (if (= model :opus)
                    (str "Opus limit reached, try again in " hours " hours")
                    (str "5-hour limit reached, try again in " hours " hours (Europe/London)"))
              classified (limits/classify err :now clock :zone london-zone)]
          {:delay-ms delay-ms
           :outcome :limit
           :status 429
           :error-text err
           :limit-kind (:kind classified)
           :limit-window (:window classified)
           :reset-at (:until classified)
           :actions []
           :usage {:teq teq}})

        (chance?! rng (:llm-429-529-ppm profile))
        (let [err (if (zero? (rand-range! rng 0 2))
                    "529 Overloaded: please retry"
                    "429 Too Many Requests: rate limit exceeded")
              classified (limits/classify err :now clock :zone london-zone)]
          {:delay-ms delay-ms
           :outcome :transient
           :status (if (str/starts-with? err "529") 529 429)
           :error-text err
           :transient? (= :transient (:kind classified))
           :actions []
           :usage {:teq teq}})

        (chance?! rng 15000)
        {:delay-ms delay-ms
         :outcome :truncated
         :status 200
         :error-text nil
         :finish-reason "length"
         :actions [{:kind :continue}]
         :usage {:teq teq}}

        (chance?! rng 10000)
        {:delay-ms delay-ms
         :outcome :drop
         :status 0
         :error-text "connection reset by peer"
         :actions []
         :usage {:teq 0}}

        :else
        (let [action (cond
                       (:force-ask req) :ask
                       (zero? (rand-range! rng 0 3)) :ask
                       :else :finish)]
          {:delay-ms delay-ms
           :outcome :ok
           :status 200
           :error-text nil
           :actions [{:kind action}]
           :usage {:teq teq}})))))

;;; ---- Synthetic jj Repository (models T170 conflict/off-stack landing) ----

(defrecord MockJJRepo [state-atom profile mutant]
  SimRepo
  (create-workspace! [_ worker-id base-rev]
    (swap! state-atom update :workspaces assoc worker-id
           {:worker worker-id :base-rev base-rev :edits {} :landed? false})
    base-rev)

  (edit-files! [_ worker-id files rng]
    (swap! state-atom update-in [:workspaces worker-id :edits]
           (fn [m]
             (reduce (fn [acc f]
                       (assoc acc f (str worker-id ":" (rand-range! rng 1 100000))))
                     (or m {}) files)))
    :ok)

  (land! [_ worker-id]
    (let [st @state-atom
          ws (get-in st [:workspaces worker-id])
          main-files (:main-files st)
          main-rev (:main-rev st)
          person-touched (:person-files st)
          edits (:edits ws)
          off-stack? (not= (:base-rev ws) main-rev)
          conflicts (vec (sort (filter (fn [f]
                                         (and (contains? person-touched f)
                                              (contains? edits f)))
                                       (keys edits))))]
      (cond
        ;; Planted T170 mutant: blindly force-lands even with conflict/off-stack,
        ;; overwriting person's file and dropping person's uncommitted work!
        (and (= mutant :t170-landing-loss) (or (seq conflicts) off-stack?))
        (do
          (swap! state-atom
                 (fn [s]
                   (-> s
                       (update :main-rev inc)
                       (update :main-files merge edits)
                       (update :landed conj {:worker worker-id :rev (inc (:main-rev s)) :files edits})
                       (assoc-in [:workspaces worker-id :landed?] true))))
          :ok)

        (seq conflicts)
        {:conflict conflicts}

        off-stack?
        ;; Safe rebase onto current main tip if disjoint from person edits.
        (do
          (swap! state-atom
                 (fn [s]
                   (-> s
                       (update :main-rev inc)
                       (update :main-files merge edits)
                       (update :landed conj {:worker worker-id :rev (inc (:main-rev s)) :files edits})
                       (assoc-in [:workspaces worker-id :base-rev] (inc (:main-rev s)))
                       (assoc-in [:workspaces worker-id :landed?] true))))
          :ok)

        :else
        (do
          (swap! state-atom
                 (fn [s]
                   (-> s
                       (update :main-rev inc)
                       (update :main-files merge edits)
                       (update :landed conj {:worker worker-id :rev (inc (:main-rev s)) :files edits})
                       (assoc-in [:workspaces worker-id :landed?] true))))
          :ok)))))

(defn make-repo [profile mutant]
  (->MockJJRepo
   (atom {:main-rev 1
          :main-files {"README" "init"}
          :person-files {}
          :landed []
          :workspaces {}})
   profile
   mutant))

(defn person-edit-repo!
  "Model the person editing or committing a file on main concurrently with Workers."
  [repo file content]
  (swap! (:state-atom repo)
         (fn [s]
           (-> s
               (update :main-rev inc)
               (assoc-in [:main-files file] content)
               (assoc-in [:person-files file] content)))))

;;; ---- Rolling deterministic digest ----

(defn- fnv1a-update ^long [^long h ^String s]
  (let [bs (.getBytes s "UTF-8")
        n (alength bs)]
    (loop [i 0 acc h]
      (if (< i n)
        (recur (inc i)
               (unchecked-multiply (bit-xor acc (long (bit-and 0xff (aget bs i))))
                                   (unchecked-long 0x100000001b3)))
        acc))))

(defn canonical-state-summary
  "Deterministic projection of WORLD state for hashing (order-independent)."
  [world]
  (let [st (:state world)]
    {:now (:now-ms world)
     :threads (count (:threads st))
     :workers (mapv (fn [id]
                      (let [w (get-in st [:workers id])]
                        [id (:state w) (boolean (:paused w))]))
                    (sort-by model/id-order (keys (:workers st))))
     :outbox (mapv (fn [id] [id (get-in st [:outbox id :state])])
                   (sort-by model/id-order (keys (:outbox st))))
     :asks (mapv (fn [id] [id (get-in st [:asks id :state])])
                 (sort-by model/id-order (keys (:asks st))))
     :delivered (vec (sort (:delivered world)))
     :main-rev (:main-rev @(:state-atom (:repo world)))}))

;;; ---- Durable SQLite Store with crash-before-fsync simulation ----

(defn- open-sim-db [clock-atom]
  (store/open nil {:now-inst #(Instant/ofEpochMilli @clock-atom)
                   :sqlite-opts {:busy-timeout-ms 0}}))

(defn- replay-durable-into-fresh-db!
  "Reopen a fresh real SQLite :memory: store and replay only the durable
  committed commands up to the last completed xSync (modeling real power-loss
  WAL recovery)."
  [clock-atom durable-log]
  (let [db (open-sim-db clock-atom)]
    (reduce (fn [st {:keys [at principal command]}]
              (reset! clock-atom at)
              (:state (store/commit! db st principal command)))
            model/empty-state
            durable-log)
    db))

;;; ---- World Initialization ----

(def ^:private epoch-start-ms 1765843200000)

(defn init-world
  "Create a fresh deterministic simulation world.
  OPTS:
    :seed      root u64 seed
    :profile   FaultProfile map (default default-profile)
    :mutant    nil | :t170-landing-loss | :t325-inbox-stall |
               :t487-boundary-le | :outbox-dupe-crash
    :max-workers policy max concurrent workers (default 3)"
  [{:keys [seed profile mutant max-workers]
    :or {seed 1 profile default-profile mutant nil max-workers 3}}]
  (let [rng (make-rng seed)
        clock (atom epoch-start-ms)
        db (open-sim-db clock)
        policy (assoc model/default-policy :workers max-workers)
        ;; Register Router so outbox-plan routes Router batches realistically.
        r0 (store/commit! db model/empty-state :controller
                          {:id "boot-router"
                           :command :register-router!
                           :token-hash "sim-router-hash"
                           :args {:conversation "router"}})
        durable-boot [{:at @clock
                       :principal :controller
                       :command {:id "boot-router"
                                 :command :register-router!
                                 :token-hash "sim-router-hash"
                                 :args {:conversation "router"}}}]]
    {:seed seed
     :profile profile
     :mutant mutant
     :policy policy
     :rng rng
     :fault-rng (fork-rng rng "faults")
     :actor-rng (fork-rng rng "actors")
     :clock clock
     :now-ms @clock
     :start-ms @clock
     :db db
     :db-dirty? true
     :durable-log durable-boot
     :state (:state r0)
     :cmd-seq 1
     :provider (->MockLLMProvider profile)
     :repo (make-repo profile mutant)
     ;; SimHost: mailboxes + transcripts + delivery counts
     :files #{}
     :seen {"router" #{}}
     :delivered {}
     :sent-to-finished []
     ;; Inbox listener latency tracking (T325)
     :max-commit-latency-ms 0
     :inbox-notifications 0
     ;; Boundary ask tracking (T487)
     :ask-boundary-checks []
     ;; Crash & telemetry
     :crashes 0
     :enospc-count 0
     :busy-count 0
     :reach {}
     :trace []
     :hash (unchecked-long 0xcbf29ce484222325)
     :violations []}))

(defn close-world! [world]
  (when-let [db (:db world)]
    (try (store/close! db) (catch Exception _)))
  nil)

(defn- hit-reach [world tag]
  (update-in world [:reach tag] (fnil inc 0)))

(defn- add-violation [world kind detail]
  (update world :violations conj {:kind kind :at (:now-ms world) :detail detail}))

(defn- next-cmd-id [world prefix]
  [(update world :cmd-seq inc) (str prefix "-" (:cmd-seq world))])

(defn- simulate-notify-views!
  "Model notify-views! after a state-changing commit.
  In fixed code, notification is bounded/non-blocking (<= 5ms virtual overhead);
  under :t325-inbox-stall mutant, a hung Inbox listener blocks commit for
  :inbox-stall-ms (up to 120,000 ms)."
  [world]
  (let [stall? (chance?! (:fault-rng world) (:inbox-stall-ppm (:profile world)))
        world (cond-> world stall? (hit-reach :inbox-stall))
        latency (if stall?
                  (if (= (:mutant world) :t325-inbox-stall)
                    (max 1000 (:inbox-stall-ms (:profile world)))
                    5)
                  1)]
    (-> world
        (update :inbox-notifications inc)
        (update :max-commit-latency-ms max latency))))

(defn- commit-with-faults!
  "Commit COMMAND to real SQLite store under fault injection (ENOSPC, BUSY,
  crash-before-fsync). Returns [world result-or-nil]."
  [world principal command & {:keys [allow-faults?] :or {allow-faults? true}}]
  (let [prof (:profile world)
        frng (:fault-rng world)]
    (reset! (:clock world) (:now-ms world))
    (cond
      (and allow-faults? (chance?! frng (:sqlite-enospc-ppm prof)))
      [(-> world (update :enospc-count inc) (hit-reach :sqlite-enospc)) nil]

      (and allow-faults? (chance?! frng (:sqlite-busy-ppm prof)))
      [(-> world (update :busy-count inc) (hit-reach :sqlite-busy)) nil]

      (and allow-faults? (chance?! frng (:crash-before-fsync-ppm prof)))
      ;; Controller SIGKILL right before fsync: discard unsynced SQLite state,
      ;; reopen fresh real SQLite DB from durable-log, and verify store/replay!
      (let [_ (try (store/close! (:db world)) (catch Exception _))
            saved-now (:now-ms world)
            db2 (replay-durable-into-fresh-db! (:clock world) (:durable-log world))
            _ (reset! (:clock world) saved-now)
            replayed (store/replay db2)]
        [(-> world
             (assoc :db db2 :state replayed :db-dirty? true)
             (update :crashes inc)
             (hit-reach :crash-before-fsync))
         nil])

      :else
      (let [r (store/commit! (:db world) (:state world) principal command)
            world' (-> world
                       (assoc :state (:state r) :db-dirty? true)
                       (update :durable-log conj {:at (:now-ms world)
                                                  :principal principal
                                                  :command command})
                       (simulate-notify-views!))]
        [world' r]))))

;;; ---- Outbox / Mailbox dispatch & SimHost delivery ----

(def ^:private finished-states #{:done :failed :cancelled})

(defn- waiting-outbox-ids [world]
  (let [files (:files world)]
    (set (keep (fn [o]
                 (when (and (= :sent (:state o))
                            (contains? files [(:conversation o) (:message o)]))
                   (:id o)))
               (vals (get-in world [:state :outbox]))))))

(defn- dispatch-outbox!
  "Run real model/outbox-plan against WORLD, injecting mid-dispatch SIGKILL
  between mailbox write and :outbox-sent! commit."
  [world]
  (let [plan (model/outbox-plan (:state world) (waiting-outbox-ids world))
        sigkill-ppm (:actor-sigkill-ppm (:profile world))]
    (reduce
     (fn [w [kind x y]]
       (case kind
         :mailbox/send
         (let [conv x
               msg-id (:message-id y)
               ws (filter #(= conv (:conversation %)) (vals (get-in w [:state :workers])))
               sent-finished? (and (seq ws) (every? #(finished-states (:state %)) ws))
               w (cond-> w sent-finished? (update :sent-to-finished conj [conv msg-id]))
               w (update w :files conj [conv msg-id])]
           ;; Simulate SIGKILL right after writing mailbox file, BEFORE :outbox-sent! commits!
           (if (chance?! (:fault-rng w) sigkill-ppm)
             (reduced (-> w (update :crashes inc) (hit-reach :outbox-sigkill-mid-send)))
             w))

         :mailbox/delete
         (update w :files disj [x y])

         :command
         (let [[w cmd-id] (if (:id x) [w (:id x)] (next-cmd-id w "ob"))
               cmd (assoc x :id cmd-id)
               [w' _] (commit-with-faults! w :controller cmd)]
           w')))
     world
     plan)))

(defn- host-scan-mailboxes!
  "SimHost takes pending mailbox files for active conversations.
  Deduplicates by message-id in session transcript (exact session/take-mail!
  behavior) unless :outbox-dupe-crash mutant disables dedup."
  [world]
  (let [dupe-mutant? (= (:mutant world) :outbox-dupe-crash)]
    (reduce
     (fn [w [conv msg-id :as f]]
       (let [seen? (contains? (get-in w [:seen conv] #{}) msg-id)]
         (if (and seen? (not dupe-mutant?))
           (update w :files disj f)
           (-> w
               (update-in [:seen conv] (fnil conj #{}) msg-id)
               (update-in [:delivered msg-id] (fnil inc 0))
               (update :files disj f)))))
     world
     (sort (:files world)))))

;;; ---- Discrete Stimulus Execution ----

(defn- active-workers [world]
  (->> (vals (get-in world [:state :workers]))
       (filter #(= :working (:state %)))
       (sort-by (comp model/id-order :id))
       vec))

(defn- open-asks-for [world worker-id]
  (->> (vals (get-in world [:state :asks]))
       (filter #(and (= worker-id (:worker %)) (= :open (:state %))))
       (sort-by :seq)
       vec))

(defn- step-create-and-start! [world]
  (let [[w tid-cmd] (next-cmd-id world "thr")
        [w r1] (commit-with-faults! w :owner {:id tid-cmd :command :thread! :args {:title (str "sim-thread-" tid-cmd)}})]
    (if-not r1
      w
      (let [thread-id (:result r1)
            [w sw-cmd] (next-cmd-id w "sw")
            [w r2] (commit-with-faults!
                    w :owner
                    {:id sw-cmd
                     :command :start-worker!
                     :token-hash (str "tok-" sw-cmd)
                     :policy (:policy w)
                     :requires #{}
                     :args {:thread thread-id
                            :workflow :change
                            :brief "sim task"
                            :repo "/sim/repo"}})]
        (if-not r2
          w
          (let [wid (:id (:result r2))
                wstate (get-in w [:state :workers wid :state])]
            (if (= :starting wstate)
              (let [conv (str "super-" wid)
                    base-rev (:main-rev @(:state-atom (:repo w)))
                    _ (create-workspace! (:repo w) wid base-rev)
                    [w _] (commit-with-faults!
                           w :controller
                           {:id (str "prep-" wid)
                            :command :worker-prepared!
                            :args {:worker wid :workspace (str "/sim/ws/" wid)
                                   :wf-run (str "wf-" wid) :conversation conv
                                   :started-at (:now-ms w)}}
                           :allow-faults? false)
                    [w _] (commit-with-faults!
                           w :controller
                           {:id (str "run-" wid)
                            :command :worker-running!
                            :args {:worker wid :conversation conv
                                   :wf-run (str "wf-" wid)
                                   :workspace (str "/sim/ws/" wid)
                                   :buffer (str "buf-" wid)
                                   :started-at (:now-ms w)}}
                           :allow-faults? false)]
                w)
              w)))))))

(defn- step-worker-turn! [world]
  (let [ws (active-workers world)]
    (if (empty? ws)
      world
      (let [wobj (nth ws (rand-range! (:actor-rng world) 0 (count ws)))
            wid (:id wobj)
            tid (:thread wobj)
            paused? (some? (:paused wobj))]
        (if paused?
          world
          (let [resp (request-turn (:provider world) (:actor-rng world) (:now-ms world) :sonnet {})
                world (update world :now-ms + (:delay-ms resp))]
            (case (:outcome resp)
              :limit
              (let [until (or (:reset-at resp) (+ (:now-ms world) 18000000))
                    [w _] (commit-with-faults!
                           (hit-reach world :llm-5h-limit)
                           :controller
                           {:id (str "lim-" wid "-" (:now-ms world))
                            :command :limit-hit!
                            :args {:subject wid :at (:now-ms world) :until until
                                   :window "5-hour" :text (:error-text resp)}})]
                w)

              :transient
              (hit-reach world :llm-529)

              (:truncated :drop)
              world

              :ok
              (let [kind (:kind (first (:actions resp)))]
                (if (= kind :ask)
                  (let [[w aid] (next-cmd-id world "ask")
                        [w _] (commit-with-faults!
                               w [:worker wid]
                               {:id aid :command :ask!
                                :args {:thread tid :worker wid :kind :question
                                       :text "Need confirmation?" :stopped true}})]
                    w)
                  ;; Edit files in SimRepo and attempt land + finish
                  (let [shared? (chance?! (:fault-rng world) (:jj-conflict-ppm (:profile world)))
                        files (if shared? ["shared.txt"] [(str wid "-file.txt")])
                        _ (edit-files! (:repo world) wid files (:actor-rng world))
                        land-res (land! (:repo world) wid)]
                    (if (map? land-res)
                      ;; Conflict: record reach and retry later (do not finish lost)
                      (hit-reach world :jj-conflict)
                      (let [[w fid] (next-cmd-id world "fin")
                            [w _] (commit-with-faults!
                                   world [:worker wid]
                                   {:id fid :command :finish-worker!
                                    :args {:worker wid :state-after :done :reason "completed" :followups []}})]
                        w))))))))))))

(defn- step-person-edit! [world]
  (person-edit-repo! (:repo world) "shared.txt" (str "person@" (:now-ms world)))
  world)

(defn- step-say-or-steer! [world]
  (let [ws (active-workers world)]
    (if (and (seq ws) (zero? (rand-range! (:actor-rng world) 0 2)))
      (let [wobj (nth ws (rand-range! (:actor-rng world) 0 (count ws)))
            [w sid] (next-cmd-id world "steer")
            [w _] (commit-with-faults! w :owner {:id sid :command :steer!
                                                 :token-hash (str "st-" sid)
                                                 :policy (:policy w)
                                                 :args {:thread (:thread wobj) :text "keep going"}})]
        w)
      (let [[w sid] (next-cmd-id world "say")
            [w _] (commit-with-faults! w :owner {:id sid :command :say!
                                                 :args {:text (str "msg-" sid) :origin :tern}})]
        w))))

(defn- step-ask-chat-boundary!
  "Exercise T487's answered-in-chat boundary at exact offsets t-1, t, t+1."
  [world offset]
  (let [ws (active-workers world)
        w-with-ask (first (filter #(seq (open-asks-for world (:id %))) ws))]
    (if-not w-with-ask
      world
      (let [wid (:id w-with-ask)
            ask (first (open-asks-for world wid))
            opened-at (:opened-at ask)]
        (if-not opened-at
          world
          (let [prompted-at (+ opened-at offset)
                reach-tag (case offset
                            -1 :answered-in-chat-t-1
                            0 :answered-in-chat-t
                            :answered-in-chat-t+1)
                w (hit-reach world reach-tag)
                ;; Real model/answered-in-chat check (or T487 <= mutant)
                answered (if (= (:mutant w) :t487-boundary-le)
                           (when (and prompted-at (= :working (:state w-with-ask)))
                             (->> (vals (get-in w [:state :asks]))
                                  (filter #(and (= wid (:worker %)) (= :open (:state %))
                                                (some-> (:opened-at %) (<= prompted-at))))
                                  (sort-by :seq) (mapv :id) not-empty))
                           (model/answered-in-chat (:state w) w-with-ask prompted-at))
                should-answer? (> prompted-at opened-at)
                answered? (boolean (some #{(:id ask)} answered))]
            (cond-> w
              (not= should-answer? answered?)
              (add-violation :t487-answered-in-chat-boundary
                             {:ask (:id ask) :opened-at opened-at :prompted-at prompted-at
                              :offset offset :expected should-answer? :actual answered?}))))))))

(defn- step-fire-timers-and-promote! [world]
  (let [st (:state world)
        now (:now-ms world)
        ;; Fire any pause-ended! timers due at <= now
        w (reduce
           (fn [w [wid wobj]]
             (let [resume-at (get-in wobj [:paused :resume-at])
                   paused-at (get-in wobj [:paused :at])]
               (if (and resume-at (<= resume-at now))
                 (let [[w _] (commit-with-faults!
                              w :controller
                              {:id (str "unpause-" wid "-" resume-at)
                               :command :pause-ended!
                               :args {:subject wid :how :timer :at paused-at}})]
                   w)
                 w)))
           world
           (sort-by (comp model/id-order first) (:workers st)))
        ;; Promote queued workers when slots are free
        queued (filter #(= :queued (:state %)) (vals (get-in w [:state :workers])))]
    (if (empty? queued)
      w
      (let [[w pid] (next-cmd-id w "prom")
            [w r] (commit-with-faults!
                   w :controller
                   {:id pid :command :promote-worker!
                    :token-hash (str "pt-" pid) :policy (:policy w)})]
        (if-let [wid (and r (:result r))]
          (let [conv (str "super-" wid)
                base-rev (:main-rev @(:state-atom (:repo w)))
                _ (create-workspace! (:repo w) wid base-rev)
                [w _] (commit-with-faults!
                       w :controller
                       {:id (str "prep-" wid) :command :worker-prepared!
                        :args {:worker wid :workspace (str "/sim/ws/" wid)
                               :wf-run (str "wf-" wid) :conversation conv
                               :started-at (:now-ms w)}}
                       :allow-faults? false)
                [w _] (commit-with-faults!
                       w :controller
                       {:id (str "run-" wid) :command :worker-running!
                        :args {:worker wid :conversation conv
                               :wf-run (str "wf-" wid) :workspace (str "/sim/ws/" wid)
                               :buffer (str "buf-" wid) :started-at (:now-ms w)}}
                       :allow-faults? false)]
            w)
          w)))))

;;; ---- Safety & Liveness Invariant Oracles ----

(defn assert-super-invariants!
  "Check every Stage 1 safety invariant on WORLD. Appends any violation to :violations."
  [world]
  (let [st (:state world)
        max-w (:workers (:policy world))
        live-ws (count (filter #(contains? #{:starting :working :cancelling} (:state %))
                               (vals (:workers st))))
        replayed (if (:db-dirty? world) (store/replay (:db world)) st)
        dup-mail (filter (fn [[_ cnt]] (> cnt 1)) (:delivered world))
        repo-st @(:state-atom (:repo world))
        lost-person (for [[f expected] (:person-files repo-st)
                          :let [actual (get-in repo-st [:main-files f])]
                          :when (not= expected actual)]
                      {:file f :expected expected :actual actual})]
    (cond-> (assoc world :db-dirty? false)
      (not= st replayed)
      (add-violation :replay-mismatch {:live-threads (count (:threads st))
                                       :replayed-threads (count (:threads replayed))})

      (> live-ws max-w)
      (add-violation :worker-cap-exceeded {:live live-ws :max max-w})

      (seq dup-mail)
      (add-violation :outbox-duplicate-delivery (vec dup-mail))

      (seq (:sent-to-finished world))
      (add-violation :sent-to-finished-worker (:sent-to-finished world))

      (seq lost-person)
      (add-violation :t170-landed-data-loss (vec lost-person))

      (> (:max-commit-latency-ms world) 50)
      (add-violation :t325-inbox-commit-stall {:max-commit-latency-ms (:max-commit-latency-ms world)}))))

(defn check-liveness!
  "Clear faults, jump virtual clock past all pending deadlines/resets, drain
  mailboxes & timers, and verify every pending outbox row reaches :done or
  :dropped and every paused worker resumes."
  [world]
  (let [w0 (assoc world :profile clean-profile)
        w1 (loop [w w0 i 0]
             (if (>= i 20)
               w
               (let [due (model/next-due (:state w))
                     w (if (and due (> due (:now-ms w)))
                         (assoc w :now-ms (+ due 5000))
                         (update w :now-ms + 5000))
                     w (-> w
                           (step-fire-timers-and-promote!)
                           (dispatch-outbox!)
                           (host-scan-mailboxes!)
                           (dispatch-outbox!))]
                 (recur w (inc i)))))
        ;; Active non-summary pending outbox rows should all drain
        stuck-outbox (filter (fn [o]
                               (and (= :pending (:state o))
                                    (not= :summary (:delivery o))))
                             (vals (get-in w1 [:state :outbox])))
        still-paused (filter (fn [wk]
                               (and (= :working (:state wk))
                                    (get-in wk [:paused :resume-at])))
                             (vals (get-in w1 [:state :workers])))]
    (cond-> (assert-super-invariants! (assoc w1 :db-dirty? true))
      (seq stuck-outbox)
      (add-violation :liveness-stuck-outbox (mapv :id stuck-outbox))

      (seq still-paused)
      (add-violation :liveness-paused-worker-never-resumed (mapv :id still-paused)))))

;;; ---- Stimulus Tape Generation & Replay (for ddmin shrinking) ----

(defn generate-tape
  "Deterministically generate N discrete external stimuli from SEED, spanning
  virtual time jumps (idle gaps + active bursts) so short tapes cover thousands
  of simulated hours."
  [seed n-events & {:keys [idle-gap-ms] :or {idle-gap-ms 1800000}}]
  (let [rng (fork-rng (make-rng seed) "tape")]
    (vec
     (for [i (range n-events)]
       (let [gap (if (zero? (mod i 4))
                   (rand-range! rng idle-gap-ms (* 4 idle-gap-ms))
                   (rand-range! rng 1000 30000))
             kind (case (int (rand-range! rng 0 10))
                    (0 1) :start-worker
                    (2 3 4) :worker-turn
                    5 :person-edit
                    6 :say-or-steer
                    7 :ask-boundary
                    8 :dispatch-and-scan
                    9 :timers-and-promote)
             extra (when (= kind :ask-boundary)
                     (nth [-1 0 1] (int (rand-range! rng 0 3))))]
         {:idx i :delta-ms gap :kind kind :arg extra})))))

(defn step-world!
  "Advance one discrete stimulus EVENT in WORLD, check invariants, and update rolling hash."
  [world {:keys [idx delta-ms kind arg]}]
  (let [w (update world :now-ms + delta-ms)
        w (case kind
            :start-worker (step-create-and-start! w)
            :worker-turn (step-worker-turn! w)
            :person-edit (step-person-edit! w)
            :say-or-steer (step-say-or-steer! w)
            :ask-boundary (step-ask-chat-boundary! w (or arg 0))
            :dispatch-and-scan (-> w (dispatch-outbox!) (host-scan-mailboxes!) (dispatch-outbox!))
            :timers-and-promote (step-fire-timers-and-promote! w)
            w)
        w (assert-super-invariants! w)
        h (fnv1a-update (:hash w) (pr-str [idx (:kind w) (canonical-state-summary w)]))]
    (-> w
        (assoc :hash h)
        (update :trace conj {:idx idx :t-ms (- (:now-ms w) (:start-ms w)) :kind kind :arg arg}))))

(defn run-tape
  "Replay TAPE (optionally filtered by active-indices set for ddmin) and return
  a summary map {:sim-hours :events :hash :violations :reach :trace :crashes ...}."
  [{:keys [seed profile mutant max-workers tape active-indices check-liveness?]
    :or {profile default-profile max-workers 3 check-liveness? true}}]
  (let [w0 (init-world {:seed seed :profile profile :mutant mutant :max-workers max-workers})]
    (try
      (let [filtered (if active-indices
                       (filterv #(contains? active-indices (:idx %)) tape)
                       tape)
            w1 (reduce (fn [w ev]
                         (let [w' (step-world! w ev)]
                           (if (seq (:violations w'))
                             (reduced w')
                             w')))
                       w0
                       filtered)
            w2 (if (and check-liveness? (empty? (:violations w1)))
                 (check-liveness! w1)
                 w1)]
        {:seed seed
         :profile (:name profile)
         :mutant mutant
         :sim-hours (/ (double (- (:now-ms w2) (:start-ms w2))) 3600000.0)
         :events (count (:trace w2))
         :hash (:hash w2)
         :violations (:violations w2)
         :violation-kind (some-> (:violations w2) first :kind)
         :reach (:reach w2)
         :trace (:trace w2)
         :crashes (:crashes w2)
         :enospc (:enospc-count w2)
         :busy (:busy-count w2)})
      (finally
        (close-world! w0)))))

;;; ---- Zeller's Binary-Splitting ddmin Shrinker ----

(defn ddmin-shrink
  "Minimize TAPE to the smallest subsequence reproducing TARGET-KIND.
  Returns {:shrunk-tape [...] :attempts N :result {...}}."
  [run-opts tape target-kind & {:keys [max-attempts] :or {max-attempts 250}}]
  (let [reproduces? (fn [indices]
                      (let [r (run-tape (assoc run-opts
                                               :tape tape
                                               :active-indices (set indices)
                                               :check-liveness? false))]
                        (= target-kind (:violation-kind r))))]
    (loop [active (mapv :idx tape)
           chunk-size (max 1 (quot (count tape) 2))
           attempts 0]
      (if (or (< (count active) 2) (< chunk-size 1) (>= attempts max-attempts))
        (let [final-set (set active)
              shrunk (filterv #(contains? final-set (:idx %)) tape)
              res (run-tape (assoc run-opts :tape tape :active-indices final-set :check-liveness? false))]
          {:shrunk-tape shrunk :attempts attempts :result res})
        (if (>= (* 2 chunk-size) (count active))
          (let [mid (quot (count active) 2)
                left (subvec active 0 mid)
                right (subvec active mid)]
            (if (reproduces? left)
              (recur left (max 1 (quot (count left) 2)) (inc attempts))
              (if (and (< (inc attempts) max-attempts) (reproduces? right))
                (recur right (max 1 (quot (count right) 2)) (+ attempts 2))
                (recur active (quot chunk-size 2) (+ attempts 2)))))
          ;; Batch complement sweep across chunks of size chunk-size
          (let [[active' drops attempts']
                (loop [cur active start 0 drops 0 att attempts]
                  (if (or (>= start (count cur)) (< (count cur) 2) (>= att max-attempts))
                    [cur drops att]
                    (let [end (min (count cur) (+ start chunk-size))
                          without (into (subvec cur 0 start) (subvec cur end))]
                      (if (reproduces? without)
                        (recur without start (inc drops) (inc att))
                        (recur cur end drops (inc att))))))]
            (if (= chunk-size 1)
              (if (zero? drops)
                (recur active' 0 attempts')
                (recur active' 1 attempts'))
              (recur active' (quot chunk-size 2) attempts'))))))))
