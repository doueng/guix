(ns varv.sim.world
  "Deterministic simulation harness (VOPR) for varv-super (Stage 1 of
  Antithesis-in-a-Box, docs/deterministic-sim-design.html).

  Runs a single-threaded discrete-event simulation over:
  - real varv.super.model (decide, fold, outbox-plan, next-due, answered-in-chat)
  - real varv.super.store on a real SQLite file in WAL mode, through simvfs
    (varv.sim.vfs): torn and short writes, ENOSPC, failed fsyncs, a refused WAL
    write lock and power cuts mid-transaction, each followed by a reopen that
    runs SQLite's own recovery and must give back the acknowledged state, or
    that plus one command whose commit failed
  - real varv.limits (5-hour/Opus/weekly limit parsing and transient detection)
  - SimProvider (mock Claude/Codex/OpenRouter provider protocol)
  - SimRepo (concurrent Worker + person jj edit/conflict/off-stack landing model)
  - SimHost (in-process mailboxes, session transcripts and at-most-once delivery)
  - Rolling state digest, double-run determinism check, mandatory reach tracking,
    and Zeller's ddmin delta-debugging shrinker.

  It plants no bugs of its own: test/varv/sim/mutations.edn mutates the real
  model and store on a scratch copy, and sim_test shows run-tape catches each."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [varv.limits :as limits]
            [varv.sim.vfs :as vfs]
            [varv.sqlite :as sq]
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

;; The :disk-* rates are per call simvfs sees, not per commit: one commit makes
;; about six xWrites (a header and a page per WAL frame), one xSync and one
;; write-lock request.
(def clean-profile
  {:name "clean"
   :disk-crash-ppm 0
   :disk-short-write-ppm 0
   :disk-enospc-ppm 0
   :disk-fsync-ppm 0
   :disk-busy-ppm 0
   :actor-sigkill-ppm 0
   :llm-429-529-ppm 0
   :llm-5h-limit-ppm 0
   :jj-conflict-ppm 0})

(def default-profile
  {:name "default"
   :disk-crash-ppm 5000
   :disk-short-write-ppm 2000
   :disk-enospc-ppm 2000
   :disk-fsync-ppm 15000
   :disk-busy-ppm 35000
   :actor-sigkill-ppm 40000
   :llm-429-529-ppm 120000
   :llm-5h-limit-ppm 80000
   :jj-conflict-ppm 200000})

(def chaos-profile
  {:name "chaos"
   :disk-crash-ppm 12000
   :disk-short-write-ppm 6000
   :disk-enospc-ppm 6000
   :disk-fsync-ppm 40000
   :disk-busy-ppm 80000
   :actor-sigkill-ppm 100000
   :llm-429-529-ppm 220000
   :llm-5h-limit-ppm 140000
   :jj-conflict-ppm 350000})

(def profiles
  "The profiles by name, for data that names one (mutations.edn)."
  (into {} (map (juxt :name identity)) [clean-profile default-profile chaos-profile]))

(def ^:private disk-keys
  {:disk-crash-ppm :crash-ppm :disk-short-write-ppm :short-write-ppm
   :disk-enospc-ppm :enospc-ppm :disk-fsync-ppm :fsync-ppm :disk-busy-ppm :busy-ppm})

(defn disk-faults? [profile] (some #(pos? (get profile % 0)) (keys disk-keys)))

(defn disk-ppm
  "PROFILE's :disk-* rates under the names simvfs takes."
  [profile]
  (into {} (map (fn [[k v]] [v (get profile k 0)])) disk-keys))

(defn swarm-draw-profile! [rng]
  (if (zero? (rand-range! rng 0 2))
    (case (int (rand-range! rng 0 4))
      0 (assoc clean-profile :name "sparse-disk"
               :disk-crash-ppm (rand-range! rng 4000 20000)
               :disk-short-write-ppm (rand-range! rng 2000 10000)
               :disk-enospc-ppm (rand-range! rng 2000 10000)
               :disk-fsync-ppm (rand-range! rng 20000 80000)
               :disk-busy-ppm (rand-range! rng 40000 150000))
      1 (assoc clean-profile :name "sparse-outbox"
               :actor-sigkill-ppm (rand-range! rng 60000 200000))
      2 (assoc clean-profile :name "sparse-llm"
               :llm-429-529-ppm (rand-range! rng 120000 350000)
               :llm-5h-limit-ppm (rand-range! rng 80000 240000))
      (assoc clean-profile :name "sparse-jj"
             :jj-conflict-ppm (rand-range! rng 180000 450000)))
    (assoc chaos-profile
           :name "swarm-chaos"
           :disk-crash-ppm (rand-range! rng 1000 15000)
           :disk-short-write-ppm (rand-range! rng 1000 8000)
           :disk-enospc-ppm (rand-range! rng 1000 8000)
           :disk-fsync-ppm (rand-range! rng 5000 60000)
           :disk-busy-ppm (rand-range! rng 10000 100000)
           :actor-sigkill-ppm (rand-range! rng 20000 120000)
           :llm-429-529-ppm (rand-range! rng 40000 220000)
           :llm-5h-limit-ppm (rand-range! rng 30000 160000)
           :jj-conflict-ppm (rand-range! rng 80000 350000))))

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

(defrecord MockJJRepo [state-atom profile]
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

(defn make-repo [profile]
  (->MockJJRepo
   (atom {:main-rev 1
          :main-files {"README" "init"}
          :person-files {}
          :landed []
          :workspaces {}})
   profile))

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

(defn- open-sim-db [dir clock-atom]
  (store/open (str (fs/path dir "super.db"))
              {:now-inst #(Instant/ofEpochMilli @clock-atom)
               :sqlite-opts {:vfs vfs/vfs-name :busy-timeout-ms 0}}))

;;; ---- World Initialization ----

(def ^:private epoch-start-ms 1765843200000)

(defn init-world
  "Create a fresh deterministic simulation world, its super.db in a scratch
  directory under simvfs.
  OPTS:
    :seed      root u64 seed
    :profile   FaultProfile map (default default-profile)
    :max-workers policy max concurrent workers (default 3)"
  [{:keys [seed profile max-workers]
    :or {seed 1 profile default-profile max-workers 3}}]
  (let [rng (make-rng seed)
        clock (atom epoch-start-ms)
        dir (str (fs/create-temp-dir {:prefix "varv-sim-"}))
        ;; The disk draws from its own stream, so a change in how often SQLite
        ;; calls the VFS moves no other fault.
        disk-rng (fork-rng rng "disk")
        _ (vfs/register! dir #(rand-range! disk-rng %1 %2)
                         (disk-ppm profile))
        db (open-sim-db dir clock)
        policy (assoc model/default-policy :workers max-workers)
        ;; Register Router so outbox-plan routes Router batches realistically.
        r0 (store/commit! db model/empty-state :controller
                          {:id "boot-router"
                           :command :register-router!
                           :token-hash "sim-router-hash"
                           :args {:conversation "router"}})]
    {:seed seed
     :profile profile
     :policy policy
     :rng rng
     :fault-rng (fork-rng rng "faults")
     :actor-rng (fork-rng rng "actors")
     :clock clock
     :now-ms @clock
     :start-ms @clock
     :dir dir
     :db db
     ;; Shared by every later version of this world: the connection open now,
     ;; which a crash replaces, so close-world! closes that one and only once.
     :conn (volatile! db)
     :db-dirty? true
     :state (:state r0)
     :cmd-seq 1
     :provider (->MockLLMProvider profile)
     :repo (make-repo profile)
     ;; SimHost: mailboxes + transcripts + delivery counts
     :files #{}
     :seen {"router" #{}}
     :delivered {}
     :sent-to-finished []
     :in-doubt []
     ;; Crash & telemetry
     :crashes 0
     :recoveries 0
     :reach {}
     :trace []
     :hash (unchecked-long 0xcbf29ce484222325)
     :violations []}))

(defn close-world! [world]
  (when-let [db @(:conn world)]
    (try (store/close! db) (catch Exception _)))
  (vfs/unregister! (:dir world))
  (fs/delete-tree (:dir world))
  nil)

(defn- hit-reach [world tag]
  (update-in world [:reach tag] (fnil inc 0)))

(defn- add-violation [world kind detail]
  (update world :violations conj {:kind kind :at (:now-ms world) :detail detail}))

(defn- next-cmd-id [world prefix]
  [(update world :cmd-seq inc) (str prefix "-" (:cmd-seq world))])

(defn- shape [st]
  {:threads (count (:threads st)) :workers (count (:workers st))
   :outbox (count (:outbox st)) :asks (count (:asks st))})

(defn- recover-from-crash!
  "The controller died mid-I/O: close what is left, cut the power (simvfs
  keeps only what reached xSync, plus whichever unsynced sectors it lets
  through), reopen, and require SQLite's recovery to hand back a sound
  database holding the acknowledged state, or that plus exactly one command
  whose commit failed since: its frames may have reached the disk though the
  caller was never told. The world goes on from whichever was recovered."
  [world command]
  (try (store/close! (:db world)) (catch Exception _))
  (vreset! (:conn world) nil)
  (vfs/recover! (:dir world))
  (let [w (-> world (update :crashes inc) (update :recoveries inc) (hit-reach :disk-crash-recovered))]
    (try
      (let [db (vreset! (:conn w) (open-sim-db (:dir w) (:clock w)))
            ic (:integrity_check (first (sq/query db "pragma integrity_check")))
            replayed (store/replay db)
            acked? (= replayed (:state w))
            survived? (and (not acked?) (some #(= replayed %) (:in-doubt w)))]
        (cond-> (assoc w :db db :db-dirty? false :in-doubt [])
          (and (= "ok" ic) survived?)
          (-> (assoc :state replayed) (hit-reach :disk-in-doubt-survived))

          (not= "ok" ic)
          (add-violation :disk-corruption {:command (:id command) :integrity-check ic})

          (and (= "ok" ic) (not acked?) (not survived?))
          (add-violation :crash-recovery-mismatch {:command (:id command)
                                                   :acknowledged (shape (:state w))
                                                   :recovered (shape replayed)})))
      (catch clojure.lang.ExceptionInfo e
        (-> w (assoc :db nil) (add-violation :disk-corruption {:command (:id command) :error (ex-message e)}))))))

(defn- state-if-durable
  "The state after COMMAND if its failed commit turns out to be on disk, its
  events numbered from LAST-SEQ, or nil when the model refuses it."
  [{:keys [state clock]} principal command last-seq]
  (when-let [events (try (:events (model/decide state principal command))
                         (catch clojure.lang.ExceptionInfo _ nil))]
    (reduce model/fold state
            (map-indexed (fn [i e] (assoc e :seq (+ last-seq i 1) :at (str (Instant/ofEpochMilli @clock))
                                          :v (model/version-of (:kind e))))
                         events))))

(defn- commit-with-faults!
  "Commit COMMAND to super.db with the profile's disk faults armed. Returns
  [world result-or-nil]: nil when an injected fault failed the commit, which
  leaves the state as it was. A crash, even one after the commit was
  acknowledged, is recovered from at once and checked."
  [world principal command & {:keys [allow-faults?] :or {allow-faults? true}}]
  (if-not (:db world)
    [world nil]
    (let [dir (:dir world)
          before (vfs/stats dir)
          _ (reset! (:clock world) (:now-ms world))
          last-seq (store/last-seq (:db world))
          _ (vfs/arm! dir (and allow-faults? (disk-faults? (:profile world))))
          r (try (store/commit! (:db world) (:state world) principal command)
                 (catch clojure.lang.ExceptionInfo e
                   ;; A refusal is the model's answer and must not pass for a disk fault.
                   (if (or (vfs/crashed? dir) (not= before (vfs/stats dir))) nil (throw e)))
                 (finally (vfs/arm! dir false)))
          injected (merge-with - (vfs/stats dir) before)
          w (reduce (fn [w [kind n]] (cond-> w (pos? n) (hit-reach (keyword (str "disk-" (name kind))))))
                    world injected)
          w (if r
              (assoc w :state (:state r) :db-dirty? true :in-doubt [])
              (update w :in-doubt into (some-> (state-if-durable w principal command last-seq) vector)))]
      [(if (vfs/crashed? dir) (recover-from-crash! w command) w) r])))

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
  behavior)."
  [world]
  (reduce
   (fn [w [conv msg-id :as f]]
     (if (contains? (get-in w [:seen conv] #{}) msg-id)
       (update w :files disj f)
       (-> w
           (update-in [:seen conv] (fnil conj #{}) msg-id)
           (update-in [:delivered msg-id] (fnil inc 0))
           (update :files disj f))))
   world
   (sort (:files world))))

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
                answered (model/answered-in-chat (:state w) w-with-ask prompted-at)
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
        replayed (if (and (:db world) (:db-dirty? world)) (store/replay (:db world)) st)
        dup-mail (filter (fn [[_ cnt]] (> cnt 1)) (:delivered world))]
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

      (vfs/last-error)
      (add-violation :vfs-callback-error (ex-message (vfs/last-error))))))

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
  [{:keys [seed profile max-workers tape active-indices check-liveness?]
    :or {profile default-profile max-workers 3 check-liveness? true}}]
  (let [w0 (init-world {:seed seed :profile profile :max-workers max-workers})]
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
         :sim-hours (/ (double (- (:now-ms w2) (:start-ms w2))) 3600000.0)
         :events (count (:trace w2))
         :hash (:hash w2)
         :violations (:violations w2)
         :violation-kind (some-> (:violations w2) first :kind)
         :reach (:reach w2)
         :trace (:trace w2)
         :crashes (:crashes w2)
         :recoveries (:recoveries w2)
         :disk (vfs/stats (:dir w2))})
      (finally
        (close-world! w0)))))

;;; ---- Zeller's Binary-Splitting ddmin Shrinker ----

(defn ddmin-shrink
  "Minimize TAPE to the smallest subsequence reproducing TARGET-KIND.
  Returns {:shrunk-tape [...] :attempts N :result {...}}. RUN-OPTS go to
  run-tape, or to the :run they name."
  [run-opts tape target-kind & {:keys [max-attempts] :or {max-attempts 250}}]
  (let [run-tape (:run run-opts run-tape)
        reproduces? (fn [indices]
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

(defn hunt
  "Run the tape of EVENTS stimuli for each seed in SEEDS under PROFILE until one
  ends in a violation, and shrink that tape with ddmin. Returns {:seed
  :violation :tape (the shrunk tape's event indices) :shrunk-violation}, or nil
  when every seed's run is clean. :sim names another namespace whose generate-tape
  and run-tape to use, such as varv.sim.controller."
  [{:keys [seeds profile events sim] :or {events 90 sim 'varv.sim.world}}]
  (some (fn [seed]
          (let [run (requiring-resolve (symbol (str sim) "run-tape"))
                tape ((requiring-resolve (symbol (str sim) "generate-tape")) seed events)
                r (run {:seed seed :profile profile :tape tape :check-liveness? false})]
            (when-let [kind (:violation-kind r)]
              (let [{:keys [shrunk-tape result]} (ddmin-shrink {:seed seed :profile profile :run run} tape kind)]
                {:seed seed :violation kind :tape (mapv :idx shrunk-tape)
                 :shrunk-violation (:violation-kind result)}))))
        seeds))
