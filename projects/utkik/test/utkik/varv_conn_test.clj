(ns utkik.varv-conn-test
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [utkik.conn.varv :as varv]
            [utkik.model :as model]
            [utkik.props :as props]
            [utkik.server :as server])
  (:import [java.net InetAddress ServerSocket SocketException]))

(defn- temp-dir [] (str (fs/create-temp-dir {:prefix "utkik-varv-test"})))

(defn- u
  [ctx command args]
  (server/handle ctx {:token (:token ctx) :command command :args args}))

(defn- open-asks [v t]
  (sort-by :seq (filter #(= :open (:state %)) (vals (get-in v [:threads t :asks])))))

(defn- visible-followups
  [v t]
  (sort-by :seq (filter #(and (= t (:thread %)) (or (= :proposed (:state %)) (and (= :deferred (:state %)) (:due %))))
                        (vals (:followups v)))))

(defn- twin-sections
  [v]
  {:sections [{:section :quiet
               :threads (vec (for [[t th] (sort (:threads v))]
                               {:id t :title (:title th) :execution (:execution th) :section (if (:resolved-at th) :archived :quiet)
                                :status :quiet :unread (:unread th) :asks-version (:asks-version th) :worker "W1" :resolved-at (:resolved-at th)
                                :asks (vec (open-asks v t))
                                :followups (vec (remove #(= :low (:severity %)) (visible-followups v t)))}))}]
   :backlog (vec (for [t (keys (:threads v)) f (visible-followups v t) :when (= :low (:severity f))]
                   {:kind :followup :id (:id f) :thread t :item f}))})

(defn- tick [v] (update v :n inc))

(defn- close-asks [v t ids] (reduce #(assoc-in %1 [:threads t :asks %2 :state] :closed) v ids))

(defn- new-version [v t] (let [v (tick v)] (assoc-in v [:threads t :asks-version] (:n v))))

(defn- refuse [v e] [v {:error e :message (name e)}])

(defn- open-followup? [v id] (contains? #{:proposed :deferred} (get-in v [:followups id :state])))

(defn- twin-write
  [v command {:keys [thread] :as args}]
  (let [th (get-in v [:threads thread])
        open (into {} (map (juxt :id identity)) (open-asks v thread))
        ok [nil {:ok "done"}]]
    (case command
      :reply!
      (let [{:keys [asks-version picks answers dismiss note]} args]
        (cond (nil? th) (refuse v :no-such-thread)
              (not= asks-version (:asks-version th)) (refuse v :stale)
              (some (fn [[a o]] (not (some #(= o (:id %)) (:options (open a))))) picks) (refuse v :no-such-option)
              (some (fn [[a s]] (or (not (open a)) (str/blank? s))) answers) (refuse v :no-such-ask)
              (some #(not (open %)) dismiss) (refuse v :no-such-ask)
              (and (empty? picks) (empty? answers) (empty? dismiss) (str/blank? note)) (refuse v :invalid)
              :else [(-> v (close-asks thread (concat (keys picks) (keys answers) dismiss)) (new-version thread)) (second ok)]))
      :approve!
      (let [a (open (:ask args))]
        (cond (not= :review (:kind a)) (refuse v :stale)
              (not= (:revision args) (:revision a)) (refuse v :stale)
              (not= (:evidence-sha args) (:evidence-sha a)) (refuse v :stale)
              :else [(-> v (close-asks thread [(:ask args)]) (new-version thread)) (second ok)]))
      :steer! (if (and th (not (str/blank? (:text args)))) [v (second ok)] (refuse v :invalid))
      :dismiss! (if th [(close-asks v thread (keys open)) (second ok)] (refuse v :no-such-thread))
      :accept-followups!
      (if (every? #(open-followup? v %) (:ids args))
        [(reduce #(assoc-in %1 [:followups %2 :state] :accepted) v (:ids args)) (second ok)]
        (refuse v :already-triaged))
      :triage-followups!
      (cond (not (every? #(open-followup? v %) (:ids args))) (refuse v :already-triaged)
            (= :dismissed (:to args)) [(reduce #(assoc-in %1 [:followups %2 :state] :dismissed) v (:ids args)) (second ok)]
            (and (= :deferred (:to args)) (re-matches #"\d{4}-\d{2}-\d{2}" (str (:until args))))
            [(reduce #(update-in %1 [:followups %2] assoc :state :deferred :due false) v (:ids args)) (second ok)]
            :else (refuse v :invalid))
      :cancel! (cond (nil? th) (refuse v :no-such-thread)
                     (= :cancelled (:execution th)) (refuse v :not-running)
                     (:resolved-at th) (refuse v :no-worker)
                     :else [(assoc-in v [:threads thread :execution] :cancelled) (second ok)])
      :archive! (if th
                  [(let [v (tick (close-asks v thread (keys open)))] (assoc-in v [:threads thread :resolved-at] (:n v))) (second ok)]
                  (refuse v :no-such-thread))
      (refuse v :unknown-command))))

(defn- twin-call
  [varv]
  (fn [command args & _]
    (let [v @varv]
      (case command
        :sections {:ok (twin-sections v)}
        :thread {:ok (when-let [th (get-in v [:threads (:id args)])]
                       {:id (:id args) :asks-version (:asks-version th) :asks (vec (vals (:asks th))) :resolved-at (:resolved-at th)})}
        (if (:fault v)
          (let [r {:error :down :message "varv went away"}]
            (swap! varv #(-> % (assoc :fault false) (update :requests conj [command args r])))
            r)
          (let [[v' r] (twin-write v command args)]
            (reset! varv (update v' :requests conj [command args r]))
            r))))))

(defn- varv-event
  [v [op t x y]]
  (let [ensure (fn [v t] (if (get-in v [:threads t]) v (assoc-in v [:threads t] {:title (str "Thread " t) :execution :working :unread false :asks-version 0 :asks {}})))
        news (fn [v t] (assoc-in v [:threads t :unread] true))]
    (case op
      :new-thread (ensure v t)
      :open-ask (let [v (tick (ensure v t))
                      id (str "a" (:n v))
                      options (vec (for [i (range y)] {:id (str "o" i) :label (str "Option " i)}))
                      ask (cond-> {:id id :kind x :text (str "Ask " id) :options options :state :open :seq (:n v)}
                            (and (seq options) (odd? (:n v))) (assoc :recommended (:id (peek options)))
                            (= :review x) (assoc :revision (str "rev" (:n v)) :evidence-sha (str "sha" (:n v))))]
                  (-> v (assoc-in [:threads t :asks id] ask) (new-version t) (news t)))
      :close-ask (if-let [as (seq (open-asks v t))] (close-asks v t [(:id (nth as (mod x (count as))))]) v)
      :file-fu (let [v (tick (ensure v t)) id (str "f" (:n v))]
                 (assoc-in (news v t) [:followups id] {:id id :thread t :title (str "Follow-up " id) :severity x :why "why"
                                                       :brief "brief" :state :proposed :seq (:n v)}))
      :due-fu (if-let [fs (seq (sort-by :seq (filter #(= :deferred (:state %)) (vals (:followups v)))))]
                (assoc-in v [:followups (:id (nth fs (mod t (count fs)))) :due] true)
                v)
      :drop-fu (if-let [fs (seq (sort-by :seq (filter #(open-followup? v (:id %)) (vals (:followups v)))))]
                 (assoc-in v [:followups (:id (nth fs (mod t (count fs)))) :state] :dismissed)
                 v)
      :archive-varv (if (get-in v [:threads t])
                      (let [v (tick (close-asks v t (map :id (open-asks v t))))] (assoc-in v [:threads t :resolved-at] (:n v)))
                      v)
      :read-varv (if (get-in v [:threads t]) (assoc-in v [:threads t :unread] false) v)
      :fault (assoc v :fault true))))

(defn- view [ctx tid] (:ok (u ctx :thread {:id tid})))

(defn- live-cards [ctx tid] (filterv model/live? (:cards (view ctx tid))))

(defn- nth-card [ctx t i pred]
  (let [cs (filterv pred (live-cards ctx (str "varv:" t)))]
    (when (seq cs) (nth cs (mod i (count cs))))))

(defn- fail! [msg data] (throw (ex-info msg data)))

(defn- expect= [what expected actual data]
  (when-not (= expected actual) (fail! (str what ": expected " (pr-str expected) ", got " (pr-str actual)) data)))

(defn- card-kind
  [{:keys [kind options]}]
  (if (and (not= :review kind) (or (= :question kind) (seq options))) :choice :approval))

(defn- check-synced!
  [ctx v deferred]
  (doseq [[t th] (:threads v)
          :let [tid (str "varv:" t)
                tv (view ctx tid)
                by-id (into {} (map (juxt :short-id identity)) (:cards tv))
                live (set (map :short-id (filter model/live? (:cards tv))))
                asks (open-asks v t)
                fus (visible-followups v t)
                mine (set (keep (fn [[tt s]] (when (= tt tid) s)) deferred))
                data {:thread t :varv th :cards (:cards tv)}]]
    (when-not tv (fail! (str tid " is missing") data))
    (expect= (str tid " title") (:title th) (:title tv) data)
    (when (= :cancelled (:execution th))
      (expect= (str tid " work state") :cancelled (:work-state tv) data))
    (expect= (str tid " live cards") (set (concat (map :id asks) (map :id fus) mine)) live data)
    (doseq [a asks :let [c (by-id (:id a))]]
      (expect= (str (:id a) " kind") (card-kind a) (:kind c) data)
      (expect= (str (:id a) " text and options") [(:text a) (:options a)] [(:text c) (:options c)] data)
      (when (= :review (:kind a))
        (expect= (str (:id a) " stale guard") [(:revision a) (:evidence-sha a)]
                 [(get-in c [:stale-meta :revision]) (get-in c [:stale-meta :evidence-sha])] data))
      (when-not (#{:open :drafted} (:state c)) (fail! (str (:id a) " is open in varv but " (:state c) " here") data)))
    (doseq [f fus :let [c (by-id (:id f))]]
      (expect= (str (:id f) " triage") [:triage (:severity f) (:title f)] [(:kind c) (:severity c) (:text c)] data)
      (expect= (str (:id f) " state") (if (mine (:id f)) :deferred :open) (:state c) data))
    (when (:resolved-at th)
      (when-not (:archived-at tv) (fail! (str tid " is archived in varv, not here") data))
      (props/reached! :archived-inbound))))

(defn- check-unread!
  [ctx v before]
  (doseq [[tid old] before
          :let [now (view ctx tid)
                gained (remove (set (map :short-id (:cards old))) (map :short-id (:cards now)))]]
    (cond (nil? old)
          (let [unread (get-in v [:threads (varv/varv-id tid) :unread])]
            (props/reached! (if unread :imported-unread :imported-read))
            (expect= (str tid " unread on import") unread (:unread now) {}))
          (seq gained)
          (do (props/reached! :news-after-import)
              (expect= (str tid " unread after " (vec gained)) true (:unread now) {})))))

(defn- owner!
  [ctx varv deferred [op t i k]]
  (let [tid (str "varv:" t)
        before (count (:requests @varv))
        last-req #(when (> (count (:requests @varv)) before) (peek (:requests @varv)))
        ok? #(contains? % :ok)]
    (case op
      :pick-send
      (if-let [c (nth-card ctx t i #(and (= :choice (:kind %)) (seq (:options %))))]
        (let [n (inc (mod k (count (:options c))))]
          (when (ok? (u ctx :pick! {:thread tid :card (:short-id c) :option n}))
            (u ctx :send! {:thread tid :card (:short-id c)})
            (when-let [[command args r] (last-req)]
              (expect= "the picked option reaches varv" [:reply! {(:short-id c) (:id (nth (:options c) (dec n)))}]
                       [command (:picks args)] {:card c :request args})
              (when (ok? r) (props/reached! :pick-accepted))))
          deferred)
        deferred)
      :answer-send
      (when-let [c (nth-card ctx t i #(#{:choice :approval} (:kind %)))]
        (when (ok? (u ctx :answer! {:thread tid :card (:short-id c) :text "my answer"}))
          (u ctx :send! {:thread tid :card (:short-id c)})))
      :approve
      (when-let [c (nth-card ctx t i #(= :approval (:kind %)))]
        (u ctx :approve! {:thread tid :card (:short-id c)})
        (when-let [[command _ r] (last-req)]
          (when (and (= :approve! command) (ok? r)) (props/reached! :approve-accepted))))
      (:accept :defer)
      (when-let [c (nth-card ctx t i #(= :triage (:kind %)))]
        (u ctx :triage! {:thread tid :card (:short-id c) :decision op :until "2030-01-07"}))
      :dismiss
      (when-let [c (nth-card ctx t i any?)]
        (u ctx :dismiss! {:thread tid :card (:short-id c)}))
      :note
      (do (u ctx :note! {:thread tid :text "a note"})
          (when (= :steer! (first (last-req))) (props/reached! :steer)))
      (:cancel :archive)
      (let [archived-before (get-in @varv [:threads t :resolved-at])
            trouble-before (:trouble (view ctx tid))
            asked (seq (open-asks @varv t))
            dismiss (and (= :archive op) (odd? i))
            r (u ctx (if (= :cancel op) :cancel! :archive!) (cond-> {:thread tid} dismiss (assoc :dismiss true)))
            command (if (= :cancel op) :cancel! :archive!)]
        (when (and (contains? r :ok) (not (and (= :archive op) archived-before)))
          (let [[c args resp] (last-req)]
            (expect= (str "the owner's " (name op) " reaches varv") [command t] [c (:thread args)] {:result r})
            (when (and (= :cancel op) (#{:not-running :no-worker} (:error resp)))
              (props/reached! :cancel-already-stopped)
              (expect= "cancel on stopped worker adds no trouble" trouble-before (:trouble (view ctx tid)) {:result r :resp resp})
              (expect= "cancel on stopped worker leaves no dead cancel outbox" []
                       (filterv #(and (= :dead (:state %)) (= :cancel (get-in % [:payload :action])))
                                (:ok (u ctx :outbox {:thread tid})))
                       {:result r :resp resp}))
            (when (contains? resp :ok)
              (props/reached! (if (= :cancel op) :cancel-sent :archive-sent))
              (when (and dismiss asked)
                (props/reached! :archive-dismissed)
                (expect= "what the dismissing archive sends varv" [0 []]
                         [(count (filter #(= :reply! (first %)) (drop before (:requests @varv)))) (vec (open-asks @varv t))] {}))
              (expect= (str "varv after " (name op)) true
                       (boolean (if (= :cancel op)
                                  (= :cancelled (get-in @varv [:threads t :execution]))
                                  (get-in @varv [:threads t :resolved-at])))
                       {}))))))
    (when (= :stale (:error (nth (last-req) 2 nil))) (props/reached! :stale-refused))
    (case op
      :pick-send deferred
      (into #{} (for [[tid' s] (concat deferred (for [c (live-cards ctx tid) :when (= :deferred (:state c))] [tid (:short-id c)]))
                      :let [c (first (filter #(= s (:short-id %)) (:cards (view ctx tid'))))]
                      :when (= :deferred (:state c))]
                  [tid' s])))))

(def ^:private varv-ops #{:new-thread :open-ask :close-ask :file-fu :due-fu :drop-fu :archive-varv :read-varv :fault})

(defn- run-case
  [[seeded commands]]
  (let [varv (atom {:threads {} :followups {} :n 0 :requests [] :fault false})
        opts {:call (twin-call varv)}
        ctx (server/start! {:dir (temp-dir) :connectors [:varv] :connectors? false :connector-opts {:varv opts}})
        cctx (:conn-ctx ctx)
        sync-check! (fn [deferred]
                      (let [views (into {} (for [t (keys (:threads @varv)) :let [tid (str "varv:" t)]]
                                             [tid (view ctx tid)]))
                            before (update-vals views :cards)]
                        (varv/sync! cctx opts)
                        (check-unread! ctx @varv views)
                        (doseq [[tid cards] before
                                :let [live-after (set (map :short-id (live-cards ctx tid)))]
                                c cards]
                          (cond (and (model/live? c) (not (live-after (:short-id c)))) (props/reached! :dropped-resolved)
                                (and (not (model/live? c)) (live-after (:short-id c))) (props/reached! :reopened)))
                        (when (some (fn [[tid s]] (not (some #(= s (:id %)) (visible-followups @varv (varv/varv-id tid))))) deferred)
                          (props/reached! :deferred-hidden))
                        (check-synced! ctx @varv deferred)
                        (let [seq-before (:seq (:ok (u ctx :ping {})))]
                          (varv/sync! cctx opts)
                          (expect= "a second sync writes nothing" seq-before (:seq (:ok (u ctx :ping {}))) {}))))
        prelude (when seeded [[:open-ask "T1" :question 2] [:file-fu "T1" :medium] [:open-ask "T2" :review 0] [:read-varv "T2"] [:sync]])]
    (try
      (let [deferred (reduce (fn [deferred [op :as cmd]]
                               (cond (= :sync op) (do (sync-check! deferred) deferred)
                                     (varv-ops op) (do (swap! varv varv-event cmd) deferred)
                                     :else (or (owner! ctx varv deferred cmd) deferred)))
                             #{}
                             (concat prelude commands))]
        (sync-check! deferred)
        true)
      (finally (server/stop! ctx)))))

(def ^:private g-thread (gen/elements ["T1" "T2" "T3"]))
(def ^:private g-idx (gen/choose 0 3))

(def ^:private command-gens
  {:new-thread (gen/tuple (gen/return :new-thread) g-thread)
   :open-ask (gen/tuple (gen/return :open-ask) g-thread (gen/elements [:question :action :review]) (gen/elements [0 1 2 3]))
   :close-ask (gen/tuple (gen/return :close-ask) g-thread g-idx)
   :file-fu (gen/tuple (gen/return :file-fu) g-thread (gen/elements [:high :medium :low]))
   :due-fu (gen/tuple (gen/return :due-fu) g-idx)
   :drop-fu (gen/tuple (gen/return :drop-fu) g-idx)
   :archive-varv (gen/tuple (gen/return :archive-varv) g-thread)
   :read-varv (gen/tuple (gen/return :read-varv) g-thread)
   :fault (gen/return [:fault])
   :pick-send (gen/tuple (gen/return :pick-send) g-thread g-idx g-idx)
   :answer-send (gen/tuple (gen/return :answer-send) g-thread g-idx)
   :approve (gen/tuple (gen/return :approve) g-thread g-idx)
   :accept (gen/tuple (gen/return :accept) g-thread g-idx)
   :defer (gen/tuple (gen/return :defer) g-thread g-idx)
   :dismiss (gen/tuple (gen/return :dismiss) g-thread g-idx)
   :note (gen/tuple (gen/return :note) g-thread)
   :cancel (gen/tuple (gen/return :cancel) g-thread)
   :archive (gen/tuple (gen/return :archive) g-thread g-idx)
   :sync (gen/return [:sync])})

(def ^:private g-case
  (gen/let [active (gen/such-that seq (gen/set (gen/elements (sort (keys command-gens)))))
            weights (gen/vector (gen/choose 1 10) (count active))
            seeded gen/boolean
            commands (let [g (gen/frequency (mapv (fn [w a] [w (command-gens a)]) weights (vec active)))]
                       (gen/frequency [[3 (gen/vector g 0 8)] [2 (gen/vector g 0 30)] [1 (gen/vector g 0 80)]]))]
    [seeded commands]))

(deftest sync-and-dispatch-agree-with-varv
  (props/check "varv sync model" 200
               #{:dropped-resolved :reopened :deferred-hidden :pick-accepted :stale-refused :approve-accepted
                 :steer :archived-inbound :cancel-sent :cancel-already-stopped :archive-sent :archive-dismissed
                 :imported-read :imported-unread :news-after-import}
               (prop/for-all [c g-case] (run-case c))))

(deftest projection-of-varv-rows
  (let [yes-no [{:id "yes" :label "Yes"} {:id "no" :label "No"}]
        row {:id "T1" :title "Pick" :execution :working :status :on-you :section :waiting :asks-version 7 :worker "W1"
             :line "Blue or red?" :updated-at "2026-12-19T10:00:00Z"
             :asks [{:id "a1" :kind :question :state :open :text "Ship it?" :options yes-no :recommended "no"}]}]
    (doseq [[in out] [[(:execution row) :working] [:none :idle] [:starting :working] [:cancelling :working]
                      [:waiting :waiting] [:failed :failed] [:cancelled :cancelled] [:queued :queued]]]
      (is (= out (varv/work-state-of in))))
    (is (= {:id "varv:T1" :handle "T1" :title "Pick" :work-state :working :preview "Blue or red?" :trouble nil
            :jump {:kind :varv-thread :thread "T1" :worker "W1"}}
           (select-keys (varv/project-row row) [:id :handle :title :work-state :preview :trouble :jump])))
    (is (= {:jump {:kind :varv-thread :thread "T3" :worker "W3"} :trouble "worker died"}
           (select-keys (varv/project-row {:id "T3" :execution :failed :section :needs-attention :history ["W2" "W3"]
                                           :line "worker died"})
                        [:jump :trouble])))
    (is (= {:recommended 2 :stale-meta {:asks-version 7 :revision nil :evidence-sha nil :varv-kind :question}}
           (select-keys (first (:cards (varv/project-row row))) [:recommended :stale-meta])))
    (is (= ["f4"] (map :id (:followups (first (varv/rows {:sections [{:threads [(assoc row :followups [])]}]
                                                            :backlog [{:item {:id "f4" :thread "T1" :severity :low}}]}))))))))

(defn- fake-varv!
  [dir state]
  (let [ss (ServerSocket. 0 50 (InetAddress/getByName "127.0.0.1"))
        answer (fn [{:keys [command args token]}]
                 (let [{:keys [snapshot events cursor]} @state]
                   (cond (not= "fake-token" token) {:error :unauthorized}
                         (= :sections command) {:ok snapshot}
                         (= :cursor command) {:ok cursor}
                         (= :events command) {:ok (vec (filter #(> (:seq %) (:after args 0)) events))}
                         :else {:error :unknown-command})))]
    (spit (str (fs/path dir "token")) "fake-token")
    (spit (str (fs/path dir "port")) (str (.getLocalPort ss)))
    (future
      (while (not (.isClosed ss))
        (try (let [s (.accept ss)]
               (future (with-open [s s
                                   in (io/reader (.getInputStream s))
                                   out (io/writer (.getOutputStream s))]
                         (.write out (str (pr-str (answer (edn/read-string (.readLine in)))) "\n"))
                         (.flush out))))
             (catch SocketException _ nil))))
    #(.close ss)))

(defn- await!
  [ref ms pred]
  (let [p (promise)
        k (gensym "await")]
    (add-watch ref k (fn [_ _ _ _] (when (try (pred) (catch Exception _ false)) (deliver p true))))
    (try (or (try (pred) (catch Exception _ false)) (deref p ms false))
         (finally (remove-watch ref k)))))

(defn- push! [state f]
  (swap! state (fn [s] (let [n (inc (:cursor s 0))]
                         (-> (f s) (assoc :cursor n) (update :events (fnil conj []) {:seq n :kind :ask-opened}))))))

(deftest loop-rides-out-varv-down-and-restarts
  (let [share (temp-dir)
        vdir (str (fs/path share "bbh" "super"))
        state (atom {:cursor 0 :events []
                     :snapshot {:sections [{:threads [{:id "T1" :title "One" :execution :working :asks-version 1
                                                       :asks [{:id "a1" :kind :question :state :open :text "Go?" :options []}]}]}]}})
        opts {:dir-fn #(varv/super-dir share) :poll-ms 50 :timeout-s 1 :backoff-ms [50 200] :min-sync-ms 0}
        ctx (server/start! {:dir (temp-dir) :connectors [:varv] :connector-opts {:varv opts}})
        status (get-in ctx [:connectors :varv :status])
        card #(:state (first (:cards (view ctx "varv:T1"))))]
    (try
      (testing "no port file (and bbh/super not yet created): down, backing off, and utkik still answers"
        (is (= (str (fs/path share "varv" "super")) (varv/super-dir share)))
        (is (await! status 10000 #(= :down (:state @status))))
        (is (:pong (:ok (u ctx :ping {})))))
      (fs/create-dirs vdir)
      (testing "existing bbh/super wins over nonexistent varv/super even before port file is written"
        (is (= vdir (varv/super-dir share))))
      (let [stop! (fake-varv! vdir state)]
        (testing "varv up in bbh/super after starting down: super-dir re-resolves and performs a full sync"
          (is (await! (:state ctx) 10000 #(= :open (card))))
          (is (= :up (:state @status))))
        (testing "a varv event wakes the loop (through the :events fallback), which resolves the dropped ask"
          (push! state #(assoc-in % [:snapshot :sections 0 :threads 0 :asks] []))
          (is (await! (:state ctx) 10000 #(= :resolved (card)))))
        (stop!))
      (testing "the port refuses: down again, utkik unharmed"
        (is (await! status 10000 #(= :down (:state @status))))
        (is (:pong (:ok (u ctx :ping {})))))
      (testing "varv restarts on a new port with a new log: synced again"
        (swap! state #(-> % (assoc :cursor 0 :events []) (assoc-in [:snapshot :sections 0 :threads 0 :title] "Renamed")))
        (let [stop! (fake-varv! vdir state)]
          (try (is (await! (:state ctx) 10000 #(= "Renamed" (:title (view ctx "varv:T1")))))
               (finally (stop!)))))
      (finally (server/stop! ctx)))))

(deftest incremental-sync-threads-filters-requests
  (let [seen-args (atom [])
        v (atom {:n 0 :requests []
                 :threads {"T1" {:title "One" :execution :working :unread false :asks-version 1 :asks {}}
                           "T2" {:title "Two" :execution :working :unread false :asks-version 1 :asks {}}}})
        call (fn [command args & rest]
               (when (= :sections command) (swap! seen-args conj args))
               (apply (twin-call v) command args rest))
        ctx (server/start! {:dir (temp-dir) :connectors []})
        cctx (:conn-ctx ctx)]
    (try
      (varv/sync! cctx {:call call})
      (swap! v assoc-in [:threads "T2" :title] "Two updated")
      (let [r (varv/sync-threads! cctx {:call call} ["T2"])]
        (is (true? (:incremental r)))
        (is (= 1 (:threads r)))
        (is (= ["T2"] (:threads (last @seen-args))))
        (is (= "One" (:title (view ctx "varv:T1"))))
        (is (= "Two updated" (:title (view ctx "varv:T2")))))
      (finally (server/stop! ctx)))))

(deftest ticket-owned-varv-thread-merges-asks-without-duplicate-thread
  (let [v (atom {:n 0 :requests [] :threads {}})
        call (fn [command args & rest]
               (case command
                 :thread! (let [id (str "T" (inc (count (:threads @v))))]
                            (swap! v assoc-in [:threads id] {:title (:title args) :execution :working :unread false :asks-version 1 :asks {}})
                            {:ok id})
                 :start-worker! {:ok {:worker "W1" :thread (:thread args)}}
                 (apply (twin-call v) command args rest)))
        ctx (server/start! {:dir (temp-dir)
                            :connectors [:varv]
                            :connectors? true
                            :connector-opts {:varv {:call call :poll-ms 60000}}
                            :jev-classify (fn [_ & _] {:available false :says-small false :confident false})})
        cctx (:conn-ctx ctx)]
    (try
      (let [ing (:ok (u ctx :ingest! {:id "merge-1" :source :popup :text "#small Fix widget"}))
            uid (:ticket ing)
            tid (str "ticket:" uid)]
        (is (= :small-project (:tier ing)))
        (is (= "T1" (get-in (view ctx tid) [:jump :thread])))
        (swap! v assoc-in [:threads "T1" :asks "a1"]
               {:id "a1" :kind :question :text "Pick one?" :options [{:id "o1" :label "Alpha"}] :state :open :seq 1})
        (varv/sync-threads! cctx {:call call} ["T1"])
        (is (nil? (view ctx "varv:T1")) "ticket-owned varv thread must not create a duplicate varv:T1 thread")
        (let [cards (live-cards ctx tid)]
          (is (= 1 (count cards)) "varv ask lands directly on ticket:U1")
          (is (= "T1" (get-in (first cards) [:stale-meta :varv-thread])))
          (is (:ok (u ctx :pick! {:thread tid :card "a1" :option 1})))
          (is (:ok (u ctx :send! {:thread tid :card "a1"})))
          (is (some (fn [[cmd args]] (and (= :reply! cmd) (= "T1" (:thread args)) (= {"a1" "o1"} (:picks args))))
                    (:requests @v))
              "replying on ticket:U1 dispatches to varv thread T1")))
      (finally (server/stop! ctx)))))

(deftest active-final-sync-preserves-quiet-final-and-timestamp
  (let [old-ts "2026-11-26T12:40:10.000Z"
        call (fn [command _args & _]
               (case command
                 :sections {:ok {:sections [{:section :quiet
                                             :threads [{:id "T15" :title "Old project" :execution :done
                                                        :section :quiet :status :quiet :unread false
                                                        :updated-at old-ts :final-from "W15" :worker "W15"
                                                        :asks-version 1 :asks [] :followups []}]}]
                                 :backlog []}}
                 {:ok true}))
        ctx (server/start! {:dir (temp-dir) :connectors []})
        cctx (:conn-ctx ctx)]
    (try
      (u ctx :upsert-thread! {:id "varv:T15" :handle "T15" :title "Old project" :work-state :done
                              :updated-at old-ts :final "Original summary" :final-from "W15"
                              :meta {:varv {:resolved-at nil :section :quiet}}
                              :jump {:kind :varv-thread :thread "T15" :worker "W15"}})
      (let [r (varv/sync! cctx {:call call})
            th (view ctx "varv:T15")]
        (is (= 0 (:commands r)) "omitted :final under {:final :active} must not trigger spurious upserts")
        (is (= "Original summary" (:final th)) "stored :final must be preserved when :active omits it")
        (is (= old-ts (:updated-at th)) "quiet thread :updated-at must not be stomped to now"))
      (finally (server/stop! ctx)))))
