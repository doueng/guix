(ns utkik.lanes
  "Isolated EffectWorker lanes (T3 Code pattern) + live Utkik Engine coordinator.
   Separates :control (cancel), :provider (start/steer), and :sensor lanes so a slow
   provider call NEVER blocks Stop, UI updates, or Desk replies."
  (:require [utkik.loop :as loop-runner]
            [utkik.model :as model]
            [utkik.provider :as provider]
            [utkik.signal :as sig]
            [utkik.store :as store])
  (:import [java.util.concurrent Executors ExecutorService]))

(defn create-engine
  [{:keys [db-path initial-provider]}]
  (let [db (store/open db-path)
        replayed (reduce model/fold model/empty-state (store/all-events db))
        st (cond-> replayed
             (and initial-provider (zero? (:seq replayed)))
             (assoc-in [:policy :default-provider] (keyword initial-provider)))]
    {:db db
     :state (atom st)
     :cmd-lock (Object.)
     :listeners (atom {})
     :cancels (atom {})
     :running-dirs (atom #{})
     :lanes {:control (Executors/newFixedThreadPool 2)
             :provider (Executors/newFixedThreadPool 4)
             :sensor (Executors/newFixedThreadPool 2)}
     :stopped (atom false)}))

(defn subscribe! [engine id f]
  (swap! (:listeners engine) assoc id f))

(defn unsubscribe! [engine id]
  (swap! (:listeners engine) dissoc id))

(defn- notify-listeners! [engine payload]
  (doseq [[_ f] @(:listeners engine)]
    (try (f payload) (catch Throwable _))))

(declare dispatch-signal! drain-lane!)

(defn- execute-directive! [engine {:keys [id kind subject payload]}]
  (let [now (System/currentTimeMillis)
        parent-sig {:id (:signal-id payload)
                    :correlation-id (:correlation-id payload)
                    :subject subject}]
    (try
      (case kind
        :provider/start
        (let [{:keys [run-id provider]} payload]
          (provider/run!
           payload
           {:register-cancel! (fn [cf] (swap! (:cancels engine) assoc run-id cf))
            :on-started (fn [info]
                          (dispatch-signal!
                           engine
                           (sig/child-signal parent-sig
                                             {:type :run/started :source :desk :actor :owner :subject subject
                                              :data (merge {:run-id run-id :provider provider} info)})))
            :on-delta (fn [chunk]
                        (dispatch-signal!
                         engine
                         (sig/child-signal parent-sig
                                           {:type :run/delta :source :desk :actor :owner :subject subject
                                            :data {:run-id run-id :provider provider :chunk chunk}})))
            :on-ask (fn [q]
                      (dispatch-signal!
                       engine
                       (sig/child-signal parent-sig
                                         {:type :gate/open :source :desk :actor :owner :subject subject
                                          :data (assoc q :kind :question)})))
            :on-settled (fn [res]
                          (swap! (:cancels engine) dissoc run-id)
                          (dispatch-signal!
                           engine
                           (sig/child-signal parent-sig
                                             {:type :run/settled :source :desk :actor :owner :subject subject
                                              :data (merge {:run-id run-id :provider provider} res)})))
            :on-failed (fn [err]
                         (swap! (:cancels engine) dissoc run-id)
                         (dispatch-signal!
                          engine
                          (sig/child-signal parent-sig
                                            {:type :run/failed :source :desk :actor :owner :subject subject
                                             :data {:run-id run-id :provider provider :error (str err)}})))
            :on-cancelled (fn []
                            (swap! (:cancels engine) dissoc run-id)
                            (dispatch-signal!
                             engine
                             (sig/child-signal parent-sig
                                               {:type :run/cancelled :source :desk :actor :owner :subject subject
                                                :data {:run-id run-id :provider provider}})))})
          (store/mark-directive-done! (:db engine) id (System/currentTimeMillis)))

        :provider/steer
        (let [{:keys [run-id provider text]} payload
              m (get-in @(:state engine) [:missions subject])
              r (some #(when (= run-id (:id %)) %) (:runs m))]
          (provider/steer! {:run-id run-id :provider provider :text text :external-ref (:external-ref r)} {})
          (store/mark-directive-done! (:db engine) id (System/currentTimeMillis)))

        :provider/reply-ask
        (let [{:keys [run-id provider external-ref ask-id action answer text]} payload
              m (get-in @(:state engine) [:missions subject])
              r (when run-id (some #(when (= run-id (:id %)) %) (:runs m)))
              ref (or external-ref (:external-ref r))
              res (provider/reply-ask! {:provider provider :external-ref ref
                                        :ask-id ask-id :action action :answer answer :text text} {})]
          (when (:error res)
            (dispatch-signal!
             engine
             (sig/child-signal parent-sig
                               {:type :desk/reply :source :desk :actor :owner
                                :data {:text (str "⚠ Failed to deliver answer to " (or ref subject) ": " (:error res))}})))
          (store/mark-directive-done! (:db engine) id (System/currentTimeMillis)))

        :provider/cancel
        (let [{:keys [run-id]} payload]
          (when-let [cf (get @(:cancels engine) run-id)]
            (try (cf) (catch Throwable _)))
          (store/mark-directive-done! (:db engine) id (System/currentTimeMillis)))

        :desk/chat
        (let [{:keys [provider text cwd]} payload
              snap (let [st @(:state engine)
                         ms (model/sorted-missions st)
                         active-varv (into {}
                                           (for [m ms
                                                 :let [ar (model/active-run m)]
                                                 :when (and ar (= :varv (:provider ar)) (:external-ref ar))
                                                 :let [th (when (not= :replay (keyword (or provider :auto)))
                                                            (provider/varv-thread-detail (:external-ref ar)))]
                                                 :when th]
                                             [(:external-ref ar) th]))]
                     {:counts (model/fleet-counts st)
                      :policy (:policy st)
                      :providers (:providers st)
                      :missions ms
                      :active-varv active-varv
                      :fleet-snapshot (:fleet-snapshot st)
                      :desk (:desk st)})]
          (provider/desk-chat!
           {:provider provider :text text :state snap :cwd cwd}
           {:on-reply (fn [reply]
                        (dispatch-signal!
                         engine
                         (sig/child-signal parent-sig
                                           {:type :desk/reply :source :desk :actor :owner
                                            :data {:text reply}})))})
          (store/mark-directive-done! (:db engine) id (System/currentTimeMillis)))

        :loop/run-idea-forge
        (let [lid (:loop-id payload)
              backend (loop-runner/choose-backend @(:state engine) (:backend payload))]
          (loop-runner/run-idea-forge!
           (assoc payload :backend backend)
           {:frozen? #(boolean (get-in @(:state engine) [:policy :frozen]))
            :on-artifact (fn [art] (store/save-loop-artifact! (:db engine) art))
            :on-step (fn [step]
                       (dispatch-signal!
                        engine
                        (sig/child-signal parent-sig
                                          {:type :loop/step :source :desk :actor :owner :subject lid
                                           :data step})))
            :on-complete (fn [res]
                           (dispatch-signal!
                            engine
                            (sig/child-signal parent-sig
                                              {:type :loop/complete :source :desk :actor :owner :subject lid
                                               :data res})))})
          (store/mark-directive-done! (:db engine) id (System/currentTimeMillis)))

        :sensor/sync-fleet
        (let [snap (provider/sync-fleet!)]
          (dispatch-signal!
           engine
           (sig/child-signal parent-sig
                             {:type :sensor/fleet-sync :source :desk :actor :owner :data snap}))
          (store/mark-directive-done! (:db engine) id (System/currentTimeMillis)))

        (store/mark-directive-done! (:db engine) id now))
      (catch Throwable e
        (let [err-msg (or (ex-message e) (str e))]
          (store/mark-directive-dead! (:db engine) id err-msg (System/currentTimeMillis))
          (try
            (case kind
              :provider/start
              (let [{:keys [run-id provider]} payload]
                (swap! (:cancels engine) dissoc run-id)
                (dispatch-signal!
                 engine
                 (sig/child-signal parent-sig
                                   {:type :run/failed :source :desk :actor :owner :subject subject
                                    :data {:run-id run-id :provider provider :error err-msg}})))

              :desk/chat
              (dispatch-signal!
               engine
               (sig/child-signal parent-sig
                                 {:type :desk/reply :source :desk :actor :owner
                                  :data {:text (str "Desk assistant error: " err-msg)}}))

              :loop/run-idea-forge
              (dispatch-signal!
               engine
               (sig/child-signal parent-sig
                                 {:type :loop/complete :source :desk :actor :owner :subject subject
                                  :data {:outcome :failed :verdict :error :reason err-msg}}))

              nil)
            (catch Throwable _))))
      (finally
        (swap! (:running-dirs engine) disj id)))))

(defn startup-reconcile!
  "On daemon boot:
   1. Probe real provider availability (unless :replay test mode).
   2. Fail any orphaned :starting/:running runs whose directive died or whose process
      cannot exist across a restart, so Missions honestly surface as :stuck."
  [engine & [{:keys [initial-provider]}]]
  (when (not= :replay (some-> initial-provider keyword))
    (doseq [[pid ok?] (provider/probe-providers!)]
      (try
        (dispatch-signal! engine
                          (sig/make-signal {:type :provider/health :source :desk :actor :owner
                                            :data {:provider pid :healthy (boolean ok?)}}))
        (catch Throwable _))))
  (let [st @(:state engine)
        dead-by-run (into {}
                          (for [d (store/directives-by-state (:db engine) :dead)
                                :when (= :provider/start (:kind d))
                                :let [rid (get-in d [:payload :run-id])]]
                            [rid (:last-error d)]))]
    (doseq [[mid m] (:missions st)
            :let [r (model/active-run m)]
            :when (and r (contains? #{:starting :running} (:status r)))]
      (let [rid (:id r)
            reason (or (get dead-by-run rid)
                       "Run interrupted or failed to launch before daemon restart")]
        (try
          (dispatch-signal! engine
                            (sig/make-signal {:type :run/failed :source :desk :actor :owner :subject mid
                                              :data {:run-id rid :provider (:provider r) :error reason}}))
          (catch Throwable _))))
    (doseq [[lid l] (:loops st)
            :when (= :running (:status l))]
      (try
        (dispatch-signal! engine
                          (sig/make-signal {:type :loop/complete :source :desk :actor :owner :subject lid
                                            :data {:outcome :failed :verdict :interrupted
                                                   :reason "Loop interrupted by daemon restart"}}))
        (catch Throwable _)))))

(defn drain-lane! [engine lane]
  (when-not @(:stopped engine)
    (let [due (store/due-directives (:db engine) {:lane lane :now-ms (System/currentTimeMillis) :limit 32})
          ^ExecutorService exec (get-in engine [:lanes lane] (get-in engine [:lanes :provider]))]
      (doseq [d due]
        (when-not (contains? @(:running-dirs engine) (:id d))
          (swap! (:running-dirs engine) conj (:id d))
          (.submit exec ^Runnable #(execute-directive! engine d)))))))

(defn dispatch-signal!
  [engine signal & [{:keys [receipt-id]}]]
  (let [committed
        (locking (:cmd-lock engine)
          (if-let [cached (and receipt-id (store/receipt (:db engine) receipt-id))]
            {:cached true :result cached}
            (let [s0 @(:state engine)
                  res (model/cmd s0 signal)
                  {:keys [seq events]} (store/commit! (:db engine)
                                                      {:events (:events res)
                                                       :directives (:directives res)
                                                       :receipt-id receipt-id
                                                       :receipt-result {:reply (:reply res)
                                                                        :mission-id (:mission-id res)
                                                                        :run-id (:run-id res)
                                                                        :loop-id (:loop-id res)
                                                                        :verdict (:verdict res)}
                                                       :now-ms (:at signal)})
                  s1 (assoc (:state res) :seq seq)]
              (reset! (:state engine) s1)
              {:seq seq
               :events events
               :directives (:directives res)
               :reply (:reply res)
               :mission-id (:mission-id res)
               :run-id (:run-id res)
               :loop-id (:loop-id res)
               :verdict (:verdict res)})))]
    (when-not (:cached committed)
      (notify-listeners! engine {:seq (:seq committed)
                                 :signal-type (:type signal)
                                 :subject (:subject signal)
                                 :reply (:reply committed)})
      (doseq [lane (distinct (map :lane (:directives committed)))]
        (drain-lane! engine lane)))
    committed))

(defn shutdown! [engine]
  (reset! (:stopped engine) true)
  (doseq [[_ cf] @(:cancels engine)]
    (try (cf) (catch Throwable _)))
  (doseq [[_ ^ExecutorService exec] (:lanes engine)]
    (.shutdownNow exec))
  (store/close! (:db engine)))
