(ns varv.sim.controller
  "The controller half of the simulation in varv.sim.world: a tape of stimuli
  drives the real varv.super, opened with init-controller! :single-threaded?,
  through handle-request! and step-pass!, on a super.db under simvfs, with real
  mailboxes and agent.json files. Simulated are the sessions, the person, the
  clock and what launching a Worker does outside varv.

  A tape event may carry a :kill, which ends the process the nth time it is
  at one of the seams: inside a commit, after one, or around a launch step. A
  mailbox file is then written and its commit not, or the reverse. It may carry
  a :slow, a view reload that takes minutes while another request or the
  dispatcher runs, as threads do in the served controller. What the event does
  comes from its own :pick, so ddmin can drop its neighbours."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [varv.inbox :as inbox]
            [varv.sim.vfs :as vfs]
            [varv.sim.world :as world]
            [sqlite :as sq]
            [varv.super :as super]
            [varv.super.model :as model]
            [varv.super.store :as store])
  (:import [java.time Instant]))

(def ^:private start-ms 1765843200000)
(def ^:private health-ms 20000)
(def ^:private grace-ms 30000)
(def ^:private max-workers 2)

(defn- draw-kinds
  [pick]
  (vec (concat [:start :start] (repeat (+ 2 (mod (pick) 4)) :session) (repeat (+ 2 (mod (pick) 4)) :pass)
               (mapcat (fn [kind] (repeat (nth [0 1 3] (mod (pick) 3)) kind))
                       [:steer :reply :cancel :archive :session-dies :host-flips :restart]))))

(def ^:private beside
  "What may run while a view reload is slow. A cancel takes a lock the outer
  request may hold, which here would be the same thread's, so it is not one."
  [:start :session :session :steer :reply :pass])

(def ^:private seams
  "The places a :kill may name, by what the event does: only a start or a pass
  launches a Worker, and only a pass sends mail."
  (let [commits [:in-commit :after-commit]
        launch [:before-workspace :before-open :after-open]]
    {:start (into commits (concat launch [:before-open :after-open :after-open]))
     :pass (into commits (concat launch [:after-send :after-send]))
     :other commits}))

(def rates
  "Chance per event, in ppm, of a kill, a slow view and a mirror that throws."
  {:kill-ppm 300000 :slow-ppm 250000 :mirror-ppm 20000})

(defn generate-tape
  [seed n]
  (let [swarm (world/fork-rng (world/make-rng seed) "controller-kinds")
        kinds (draw-kinds #(world/rand-range! swarm 0 1000000))]
    (vec (for [idx (range n)
               :let [rng (world/fork-rng (world/make-rng seed) (str "controller-" idx))
                     pick #(world/rand-range! rng 0 1000000)
                     one-of #(nth % (mod (pick) (count %)))
                     kind (one-of kinds)]]
           (cond-> {:idx idx :kind kind :pick (pick)
                    :delta-ms (case (int (mod (pick) 4))
                                (0 1) (world/rand-range! rng 100 15000)
                                2 (world/rand-range! rng 15000 900000)
                                (world/rand-range! rng 900000 86400000))}
             (world/chance?! rng (:kill-ppm rates)) (assoc :kill (let [seam (one-of (seams kind (:other seams)))]
                                                                      [seam (if (#{:in-commit :after-commit :after-send} seam) (inc (mod (pick) 3)) 1)]))
             (world/chance?! rng (:slow-ppm rates)) (assoc :slow {:nth (inc (mod (pick) 3)) :ms (world/rand-range! rng 100 120000)
                                                                   :kind (one-of beside) :pick (pick)})
             (world/chance?! rng (:mirror-ppm rates)) (assoc :mirror-fails true))))))

(defn- reach! [w tag] (swap! (:reach w) update tag (fnil inc 0)))

(defn- violate! [w kind detail]
  (swap! (:violations w) conj {:kind kind :at (- @(:clock w) start-ms) :detail detail}))

(defn- seam!
  [w tag]
  (when-let [[_ left] (some-> (:kill @(:event w)) (as-> k (when (= tag (first k)) k)))]
    (if (= 1 left)
      (do (reach! w (keyword (str "killed-" (name tag))))
          (swap! (:event w) assoc :kill nil :killed? true)
          (throw (Error. "sim: killed")))
      (swap! (:event w) update-in [:kill 1] dec))))

(defn- state-of [w] @(:state @(:controller w)))

(defn- root-of [w conversation] (str (fs/path (:convs w) conversation)))

(defn- agent-gone! [w conversation]
  (fs/delete-if-exists (fs/path (root-of w conversation) "agent.json")))

(defn- open-session!
  [w {:keys [conversation token]}]
  (when-not @(:host-up? w) (throw (ex-info "no host" {:error :no-host})))
  (seam! w :before-open)
  (swap! (:sessions w) update conversation assoc :token token :limit nil)
  (inbox/announce! {:root (root-of w conversation) :project "p"} false)
  (seam! w :after-open)
  (str "buf-" conversation))

(defn- shown-to-views
  [c]
  (let [st @(:state c)]
    (mapv (fn [{:keys [id title resolved-at summary]}]
            [id title (some? resolved-at) summary
             (sort (keep #(when (= id (:thread %)) [(:id %) (:state %) (some? (:paused %))]) (vals (:workers st))))
             (sort (keep #(when (= id (:thread %)) [(:id %) (:state %)]) (vals (:asks st))))])
          (:ok (super/handle-request! c {:token (:owner-token c) :command :threads})))))

(declare act!)

(defn- reload-views!
  [w]
  (seam! w :after-commit)
  (when-let [{n :nth :as slow} (:slow @(:event w))]
    (if (< 1 n)
      (swap! (:event w) update-in [:slow :nth] dec)
      (do (swap! (:event w) assoc :slow nil)
          (swap! (:clock w) + (:ms slow))
          (when-not (and (= :pass (:kind slow)) (#{:pass :drain} (:kind @(:event w))))
            (reach! w (keyword (str "slow-view-beside-" (name (:kind slow)))))
            (act! w slow)))))
  (when-let [c @(:controller w)] (reset! (:view w) (shown-to-views c))))

(defn- mirror!
  [w {:keys [thread-id open-threads] :as change}]
  (when (:mirror-fails @(:event w))
    (reset! (:facts-behind? w) true)
    (reach! w :mirror-failed)
    (throw (ex-info "factd is gone" {})))
  (swap! (:facts w) (fn [facts]
                      (cond-> facts
                        thread-id (update-in [:threads thread-id] merge (into {} (remove (comp nil? val)) (dissoc change :thread-id)))
                        open-threads (assoc :open-threads open-threads)))))

(defn- open-controller! [w]
  (reset! (:facts-behind? w) false)
  (let [c (super/init-controller!
           {:dir (:dir w) :conversations (:convs w) :single-threaded? true :skip-lock? true
            :scan-ms 5000 :health-ms health-ms :restart-grace-ms grace-ms
            :now #(deref (:clock w))
            :store-opts {:now-inst #(do (when @(:controller w) (seam! w :in-commit)) (Instant/ofEpochMilli @(:clock w)))
                         :sqlite-opts {:vfs vfs/vfs-name :busy-timeout-ms 0}}
            :rng (fn [n] (byte-array (repeatedly n #(unchecked-byte (world/rand-range! (:token-rng w) 0 256)))))
            :new-id #(str "sim-" (swap! (:ids w) inc))
            :policy {:workers max-workers}
            :notify-views! (fn [_] (reload-views! w))
            :mirror! #(mirror! w %)
            :sessions {:machine (constantly {:mem-total-mb 16384 :mem-available-mb 8192 :swap-used-mb 0})
                       :sweep! (constantly {:shells-ended 0 :timers-swept 0 :mail-timers 0})}
            :launch {:workspace! (fn [_ worker]
                                   (seam! w :before-workspace)
                                   (str (fs/create-dirs (fs/path (:root w) "ws" (:id worker)))))
                     :wf-start! (fn [_ worker] (str "wf-" (:id worker)))
                     :wf-close! (constantly nil) :wf-status (constantly :done)
                     :open! #(open-session! w %)
                     :land! (constantly {:landed nil}) :advance! (constantly :moved)
                     :retire! (constantly nil) :release! (constantly nil)
                     :host-up? #(deref (:host-up? w)) :wake-host! #(seam! w :after-send)}})
        c (assoc c :owner-token (str/trim (slurp (str (fs/path (:dir w) "token")))))]
    (reset! (:view w) (shown-to-views c))
    (reset! (:controller w) c)))

(defn- new-root!
  []
  (let [dir (fs/path (fs/canonicalize (fs/temp-dir)) (format "varv-sim-controller-%010d" (rand-int Integer/MAX_VALUE)))]
    (if (fs/exists? dir) (recur) (str (fs/create-dir dir)))))

(defn- init-world [{:keys [seed profile]}]
  (let [rng (world/make-rng seed)
        root (new-root!)
        dir (str (fs/create-dirs (fs/path root "ctrl")))
        disk-rng (world/fork-rng rng "disk")
        w {:root root :dir dir :convs (str (fs/path root "convs")) :profile profile
           :clock (atom start-ms) :token-rng (world/fork-rng rng "tokens") :ids (atom 0)
           :controller (atom nil) :sessions (atom {}) :host-up? (atom true) :event (atom nil)
           :view (atom nil) :facts (atom {}) :facts-behind? (atom false)
           :requests (atom 0) :unanswered (atom []) :threads-made (atom #{})
           :reach (atom {}) :violations (atom [])}]
    (vfs/register! dir #(world/rand-range! disk-rng %1 %2) (world/disk-ppm profile))
    (open-controller! w)
    w))

(defn- close-db! [w]
  (when-let [c @(:controller w)]
    (reset! (:controller w) nil)
    (try (store/close! (:db c)) (catch Exception _ nil))))

(defn- close-world! [w]
  (close-db! w)
  (vfs/unregister! (:dir w))
  (fs/delete-tree (:root w)))

(defn- one-command-past?
  [db state]
  (let [rows (map @#'store/read-event
                  (sq/query db "select * from events where seq >= (select coalesce(max(seq), 0) from events where kind = 'snapshot') order by seq"))
        past (->> (map vector (reductions model/fold model/empty-state rows) (range))
                  (keep (fn [[s n]] (when (= s state) n))) last)]
    (and past (= 1 (count (distinct (map :at (drop past rows))))))))

(defn- restart!
  [w]
  (let [acknowledged (state-of w)
        power-cut? (vfs/crashed? (:dir w))]
    (close-db! w)
    (when power-cut? (vfs/recover! (:dir w)) (reach! w :power-cut))
    (swap! (:clock w) + 1000)
    (open-controller! w)
    (let [c @(:controller w) recovered @(:state c)]
      (cond (= recovered acknowledged) nil
            (one-command-past? (:db c) acknowledged) (reach! w :in-doubt-survived)
            :else (violate! w :crash-recovery-mismatch
                            {:acknowledged (update-vals (select-keys acknowledged [:threads :workers :asks :outbox]) count)
                             :recovered (update-vals (select-keys recovered [:threads :workers :asks :outbox]) count)})))))

(defn- faults-so-far [w] (vfs/stats (:dir w)))

(defn- request!
  [w req]
  (let [before (faults-so-far w)
        req (cond-> req (not (:id req)) (assoc :id (str "req-" (swap! (:requests w) inc))))
        _ (swap! (:unanswered w) conj req)
        r (super/handle-request! @(:controller w) (cond-> req (not (:token req)) (assoc :token (:owner-token @(:controller w)))))]
    (when (or (:ok r) (= before (faults-so-far w)))
      (swap! (:unanswered w) (partial filterv #(not= (:id req) (:id %)))))
    (when (and (:ok r) (= :thread! (:command req)))
      (when (contains? @(:threads-made w) (:ok r)) (violate! w :two-requests-one-thread r))
      (swap! (:threads-made w) conj (:ok r)))
    r))

(defn- pick-of [pick coll] (when (seq coll) (nth (vec coll) (mod pick (count coll)))))

(defn- workers-in [w states]
  (sort-by (comp model/id-order :id) (filter (comp states :state) (vals (:workers (state-of w))))))

(defn- live-sessions
  [w]
  (filter #(some->> (:conversation %) (root-of w) inbox/agent) (workers-in w #{:starting :working :cancelling})))

(defn- take-mail!
  [w conversation dies?]
  (doseq [{:keys [id text]} (inbox/pending (root-of w conversation))]
    (if (get-in @(:sessions w) [conversation :transcript id])
      (reach! w :mail-seen-again)
      (swap! (:sessions w) assoc-in [conversation :transcript id] text))
    (when-not dies? (inbox/ack! {:root (root-of w conversation)} id)))
  (when dies? (agent-gone! w conversation)))

(defn- session-turn! [w pick]
  (when-let [{:keys [id thread conversation]} (pick-of pick (live-sessions w))]
    (take-mail! w conversation false)
    (let [token (get-in @(:sessions w) [conversation :token])
          ask! (fn [stopped] (request! w {:token token :command :ask!
                                          :args {:kind :question :text (str "Which, " pick "?") :stopped stopped
                                                 :options [{:id "a" :label "A"} {:id "b" :label "B"}]}}))]
      (case (int (mod (quot pick 7) 7))
        (0 1) (ask! true)
        2 (ask! false)
        3 (request! w {:token token :command :note! :args {:thread thread :text (str "note " pick)}})
        4 (request! w {:token token :command :finish-worker! :args {:worker id :state-after :done :followups []}})
        5 (request! w {:token token :command :finish-worker! :args {:worker id :state-after :failed :reason "gave up" :followups []}})
        6 (do (inbox/announce! {:root (root-of w conversation) :project "p"
                                :limit {:at @(:clock w) :until (+ @(:clock w) 3600000) :window "5-hour" :text "limit reached"}} false)
              (reach! w :usage-limit))))))

(defn- reply! [w pick]
  (when-let [{:keys [id thread]} (pick-of pick (sort-by :seq (filter #(= :open (:state %)) (vals (:asks (state-of w))))))]
    (let [version (:asks-version (:ok (super/handle-request! @(:controller w) {:token (:owner-token @(:controller w)) :command :thread :args {:id thread}})))]
      (request! w {:command :reply! :args {:thread thread :asks-version version :picks {id "a"}}}))))

(defn- pass! [w]
  (try (super/step-pass! @(:controller w))
       (catch Exception e
         (when-not (seq (faults-so-far w))
           (violate! w :pass-died (merge {:message (ex-message e)} (select-keys (ex-data e) [:error :worker])))))))

(defn- act! [w {:keys [kind pick]}]
  (let [threads (remove :resolved-at (sort-by (comp model/id-order :id) (vals (:threads (state-of w)))))
        thread (:id (pick-of pick threads))]
    (case kind
      :start (when-let [t (if (or (nil? thread) (< (mod pick 10) 6))
                            (:ok (request! w {:command :thread! :args {:title (str "thread " pick)}}))
                            thread)]
               (request! w {:command :start-worker! :args {:thread t :workflow :investigation :brief "look" :repo (:root w)}}))
      :session (session-turn! w pick)
      :steer (when thread (request! w {:command :steer! :args {:thread thread :text (str "steer " pick)}}))
      :reply (reply! w pick)
      :cancel (when-let [{t :thread} (pick-of pick (workers-in w #{:queued :starting :working}))]
                (request! w {:command :cancel! :args {:thread t :reason "stop"}}))
      :archive (when thread (request! w {:command :archive! :args {:thread thread}}))
      :session-dies (when-let [{:keys [conversation]} (pick-of pick (live-sessions w))]
                      (reach! w :session-died)
                      (take-mail! w conversation true))
      :host-flips (swap! (:host-up? w) not)
      :pass (pass! w)
      :restart (restart! w))))

(defn- facts-of
  [state]
  (let [open (sort-by model/id-order (keep #(when-not (:resolved-at %) (:id %)) (vals (:threads state))))
        of (fn [kind t] (filter #(= t (:thread %)) (vals (kind state))))]
    {:open-threads (vec open)
     :threads (into {} (for [t open :let [worker (last (sort-by (comp model/id-order :id) (of :workers t)))]]
                         [t (cond-> {:ask-open? (boolean (some #(= :open (:state %)) (of :asks t)))}
                              worker (assoc :worker-state (:state worker)))]))}))

(defn- running
  [w]
  (let [st (state-of w)]
    (filter #(and (model/active-states (:state %)) (not (get-in st [:threads (:thread %) :resolved-at]))
                  (or (= :starting (:state %)) (some->> (:conversation %) (root-of w) inbox/agent)))
            (vals (:workers st)))))

(defn- check! [w]
  (let [c @(:controller w) st @(:state c)
        facts @(:facts w) due (facts-of st)
        seen (fn [o] (get-in @(:sessions w) [(:conversation o) :transcript (:message o)]))]
    (when (not= st (store/replay (:db c))) (violate! w :replay-mismatch nil))
    (when (< max-workers (count (running w))) (violate! w :worker-cap-exceeded (map (juxt :id :state) (running w))))
    (when (not= @(:view w) (shown-to-views c)) (violate! w :view-left-behind {:view @(:view w) :now (shown-to-views c)}))
    (when-not @(:facts-behind? w)
      (when (not= due {:open-threads (:open-threads facts []) :threads (select-keys (:threads facts) (:open-threads due))})
        (violate! w :facts-left-behind {:facts facts :due due})))
    (doseq [o (vals (:outbox st)) :when (= :done (:state o))]
      (when-not (some-> (seen o) (str/includes? (:text o)))
        (violate! w :mail-lost (select-keys o [:id :conversation :delivery :text]))))
    (when-let [e (vfs/last-error)] (violate! w :vfs-callback-error (ex-message e)))))

(defn- event!
  [w event f]
  (reset! (:event w) event)
  (vfs/arm! (:dir w) (:disk? event))
  (let [died? (try (f) (:killed? @(:event w)) (catch Error e (or (:killed? @(:event w)) (throw e))))]
    (vfs/arm! (:dir w) false)
    (reset! (:event w) (select-keys event [:kind]))
    (when (or died? (vfs/crashed? (:dir w))) (restart! w))
    (check! w)))

(defn- ask-again!
  [w]
  (when-let [req (first @(:unanswered w))]
    (swap! (:unanswered w) subvec 1)
    (reach! w :asked-again)
    (request! w req)))

(defn- settle!
  [w]
  (reset! (:host-up? w) true)
  (dotimes [_ 24]
    (swap! (:clock w) #(max (+ % grace-ms 5000) (or (model/next-due (state-of w)) 0)))
    (event! w {:kind :drain}
            #(do (ask-again! w)
                 (pass! w)
                 (doseq [{:keys [conversation]} (live-sessions w)] (take-mail! w conversation false)))))
  (let [st (state-of w)
        live (set (map :conversation (live-sessions w)))
        free? (< (count (filter #(model/holds-slot? st %) (vals (:workers st)))) max-workers)
        stuck (cond-> (into {} (for [s [:starting :cancelling] :let [ids (map :id (workers-in w #{s}))] :when (seq ids)] [s ids]))
                (seq @(:unanswered w)) (assoc :unanswered @(:unanswered w))
                (and free? (seq (workers-in w #{:queued}))) (assoc :queued (map :id (workers-in w #{:queued})))
                (some :paused (workers-in w #{:working})) (assoc :paused (map :id (filter :paused (workers-in w #{:working})))))
        mail (keep #(when (and (#{:pending :sent} (:state %)) (live (:conversation %))) (:id %)) (vals (:outbox st)))]
    (when (or (seq stuck) (seq mail)) (violate! w :never-settles (cond-> stuck (seq mail) (assoc :mail mail))))
    (when (not= @(:threads-made w) (set (keys (:threads st))))
      (violate! w :thread-nobody-was-told-of {:told @(:threads-made w) :are (keys (:threads st))}))))

(defn run-tape
  [{:keys [seed profile tape active-indices check-liveness?] :or {profile world/clean-profile check-liveness? true}}]
  (binding [*err* (java.io.StringWriter.)]
    (let [w (init-world {:seed seed :profile profile})
          disk? (world/disk-faults? profile)]
      (try
        (doseq [{:keys [delta-ms] :as ev} tape
                :while (empty? @(:violations w))
                :when (or (nil? active-indices) (contains? active-indices (:idx ev)))]
          (swap! (:clock w) + delta-ms)
          (event! w (assoc ev :disk? disk?) #(do (ask-again! w) (act! w ev))))
        (when (and check-liveness? (empty? @(:violations w))) (settle! w))
        (let [events (store/events (:db @(:controller w)))]
          {:events (count events) :violations @(:violations w) :violation-kind (:kind (first @(:violations w)))
           :reach (merge @(:reach w) (update-keys (faults-so-far w) #(keyword (str "disk-" (name %)))))
           :hash (hash (str/replace (pr-str [events (into (sorted-map) (update-vals @(:sessions w) #(into (sorted-map) (:transcript %))))])
                                    (:root w) "ROOT"))})
        (finally (close-world! w))))))
