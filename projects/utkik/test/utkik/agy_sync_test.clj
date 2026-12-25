(ns utkik.agy-sync-test
  "What the agy connector takes from and gives to the shared agy server, over
  loopback HTTP against agy-server-test's stub and with agy-conn-test's fake
  `agy acp`; and what the live quota does to the budget governor. No agy runs
  and ~/.gemini is not read."
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [utkik.agy-conn-test :as act]
            [utkik.agy-server-test :as ast]
            [utkik.conn.agy :as agy]
            [utkik.main :as main]
            [utkik.props :as props]
            [utkik.server :as server]))

(defn- temp-dir [] (str (fs/create-temp-dir {:prefix "utkik-agy-sync"})))

(defn- u
  "COMMAND in the daemon CTX, in process: {:ok v} or {:error kw}."
  [ctx command args]
  (server/handle ctx {:token (:token ctx) :command command :args args}))

(defn- thread [ctx id] (:ok (u ctx :thread {:id (str "agy:" id)})))

(defn- seq-now [ctx] (:seq (:ok (u ctx :ping {}))))

(defn- fail! [why data] (throw (ex-info (str why " " (pr-str data)) data)))

(def ^:private ids [act/id-a act/id-b])

(def ^:private child act/id-old)

(def ^:private unlisted
  "One utkik knows from agy's hook, which session/list no longer gives."
  "9d1f3c58-5d0e-4a55-9a53-6f0c8f0f7a11")

(def ^:private archivable (conj ids unlisted))

(defn- conversation [n id parent]
  {"id" id "n" n
   "metadata" (cond-> {} parent (assoc "parentConversationId" parent))
   "annotations" {} "state" {"runState" "RUN_STATE_IDLE"}})

(defn- conversations
  "The stub's, by id. CROWDED puts the ones utkik knows past the first page."
  [crowded]
  (into {} (map (juxt #(get % "id") identity))
        (concat [(conversation 0 act/id-a nil) (conversation 1 act/id-b nil) (conversation 2 child act/id-a)
                 (conversation 3 unlisted nil)]
                (when crowded (for [n (range 4 60)] (conversation n (str "filler-" n) nil))))))

(defn- write-record! [brain id record]
  (let [f (agy/transcript-file brain id)]
    (fs/create-dirs (fs/parent f))
    (spit (str f) (str (json/generate-string record) "\n") :append true)))

(defn- expected-state
  "The work state a poll must leave on a conversation whose turns went as T, or
  nil when nothing agy says can tell. With the server away the transcript
  decides, which shows a turn cut short as one still running."
  [up {:keys [live last seen on-disk hidden]}]
  (cond (not up) (if on-disk :working :idle)
        (= :server live) :working
        (= :elsewhere live) (when-not hidden :working)
        (not on-disk) :idle
        (and (= :server last) seen) :idle))

(defn- sync-case
  "Runs COMMANDS of the owner, of agy and of its server against a daemon, and
  checks after every poll that both archives are what the model says, that
  each work state is the truth about the turn, that no subagent is a thread
  though agy is MUTE about it, and that the poll neither
  wrote to agy nor, the second time, to the log. The model archives what the
  owner or agy archived last, but an owner's change made while the server is
  away stays utkik's own."
  [{:keys [crowded scan-ms up mute commands]}]
  (let [stub (atom {:n 100 :convs (conversations crowded)})
        updates (atom 0)
        m (atom {:up up :mute mute :child-known false
                 :arch (zipmap archivable (repeat {:owner false :remote false :agreed false}))
                 :turn (zipmap ids (repeat {}))})
        dir (temp-dir)
        fake (temp-dir)
        brain (temp-dir)
        handler (ast/stub-agy stub)]
    (spit (str (fs/path fake "sessions.json"))
          (json/generate-string (for [id (conj ids child)] {:sessionId id :updatedAt "2026-12-19T11:00:00Z" :title id})))
    (ast/with-stub
      (fn [req]
        (when (str/ends-with? (:uri req) "/UpdateConversation") (swap! updates inc))
        (let [body (slurp (:body req))]
          (if (and (:mute @m) (str/ends-with? (:uri req) "/GetConversation") (str/includes? body child))
            {:status 503 :headers {"Content-Type" "application/json"} :body "{\"code\":\"unavailable\",\"message\":\"busy\"}"}
            (handler (assoc req :body (java.io.StringReader. body))))))
      (fn [endpoint]
        (let [opts (merge (act/fake-acp-opts fake)
                          {:brain-dir brain :background false :scan-ms scan-ms
                           :server #(if (:up @m) {:ok endpoint} {:error :no-server})})
              start! #(server/start! {:dir dir :connectors [:agy] :connector-opts {:agy opts}})
              ctx (atom (start!))
              run-state! (fn [id s] (swap! stub assoc-in [:convs id "state" "runState"] s))
              check-archives!
              (fn []
                (doseq [id archivable
                        :let [{:keys [owner remote]} (get-in @m [:arch id])
                              actual {:owner (some? (:archived-at (thread @ctx id)))
                                      :remote (boolean (get-in @stub [:convs id "annotations" "archived"]))}]]
                  (when-not (= {:owner owner :remote remote} actual)
                    (fail! "the archives disagree with the model" {:id id :model (get-in @m [:arch id]) :actual actual}))))
              poll!
              (fn []
                (let [{:keys [up child-known]} @m
                      before @updates]
                  (doseq [id archivable
                          :let [{:keys [owner remote agreed]} (get-in @m [:arch id])]]
                    (when up
                      (when (and (not= remote agreed) (not= remote owner))
                        (props/reached! (if remote :agy-archived :agy-reopened))
                        (when (and crowded (= unlisted id)) (props/reached! :past-the-first-page)))
                      (when (and (= remote agreed) (not= remote owner)) (props/reached! :own-change-kept)))
                    (swap! m #(cond-> %
                                (and up (not= remote agreed)) (update-in [:arch id] assoc :owner remote :agreed remote)
                                (and up ((set ids) id) (= :server (get-in % [:turn id :live]))) (update-in [:turn id] assoc :seen true :owed true)
                                (and up ((set ids) id) (nil? (get-in % [:turn id :live]))) (update-in [:turn id] dissoc :owed))))
                  (agy/poll-once! (get-in @ctx [:connectors :agy]))
                  (let [seq (seq-now @ctx)]
                    (agy/poll-once! (get-in @ctx [:connectors :agy]))
                    (when-not (= seq (seq-now @ctx)) (fail! "a poll with nothing new wrote" @m)))
                  (when-not (and (= before @updates) (every? #(= :done (:state %)) (:ok (u @ctx :outbox {}))))
                    (fail! "a poll wrote to agy" @m))
                  (check-archives!)
                  (doseq [id ids
                          :let [t (get-in @m [:turn id])
                                want (expected-state up t)
                                got (:work-state (thread @ctx id))]]
                    (when-not (contains? #{nil got} want) (fail! "a work state is untrue" {:id id :want want :got got :turn t}))
                    (when up
                      (when (and (= :working want) (not (:on-disk t))) (props/reached! :running-before-transcript))
                      (when (and (= :working want) (= :elsewhere (:live t))) (props/reached! :idle-not-believed))
                      (when (and (= :idle want) (:on-disk t)) (props/reached! :cut-turn-settled))))
                  (if (or up child-known)
                    (do (if (or child-known (not (:mute @m)))
                          (swap! m assoc :child-known true)
                          (props/reached! :subagent-undecided))
                        (when-not (:child-shown @m)
                          (when (thread @ctx child) (fail! "a subagent became a thread" {:id child}))
                          (props/reached! :subagent-left-out)))
                    (swap! m assoc :child-shown true))))]
          (try
            (u @ctx :upsert-thread! {:id (str "agy:" unlisted) :title "unlisted"})
            (poll!)
            (doseq [[op id x] commands
                    :let [{:keys [owner]} (get-in @m [:arch id])
                          {:keys [live owed]} (get-in @m [:turn id])]]
              (case op
                :owner (do (u @ctx (if x :archive! :reopen!) {:thread (str "agy:" id)})
                           (swap! m assoc-in [:arch id :owner] x)
                           (when (and (:up @m) (or x owner))
                             (swap! m update-in [:arch id] assoc :remote x :agreed x)
                             (props/reached! (if x :owner-archived :owner-reopened)))
                           (check-archives!))
                ;; Between two scans of the whole list this one cannot be seen to change.
                :agy (when-not (and crowded (pos? scan-ms) (= unlisted id))
                       (swap! stub assoc-in [:convs id "annotations" "archived"] x)
                       (swap! m assoc-in [:arch id :remote] x))
                :server (swap! m assoc :up id)
                :mute (swap! m assoc :mute id)
                :start (when-not live
                         (let [late (= :server-late x)
                               who (if (= :elsewhere x) :elsewhere :server)]
                           (when-not late (write-record! brain id {:type "USER_INPUT" :status "DONE" :content "go"}))
                           (when (= :server who) (run-state! id "RUN_STATE_RUNNING"))
                           (swap! m update-in [:turn id]
                                  #(-> % (dissoc :seen)
                                       (assoc :live who :last who :on-disk (or (:on-disk %) (not late))
                                              ;; The idle still owed to a server turn polls saw is taken for this one's.
                                              :hidden (and (= :elsewhere who) (boolean owed)))))))
                :end (when live
                       (run-state! id "RUN_STATE_IDLE")
                       (when (= :done x) (write-record! brain id {:type "PLANNER_RESPONSE" :status "DONE" :content "ok"}))
                       (swap! m update-in [:turn id] #(cond-> (dissoc % :live) (= :done x) (assoc :on-disk false))))
                :poll (poll!)
                :restart (do (server/stop! @ctx)
                             (reset! ctx (start!))
                             (swap! m (fn [m] (-> m (assoc :child-known false)
                                                  (update :turn update-vals #(dissoc % :seen :owed :hidden)))))
                             (props/reached! :restarted))))
            (poll!)
            true
            (finally (server/stop! @ctx))))))))

(def ^:private g-id (gen/elements ids))

(def ^:private command-gens
  {:poll (gen/return [:poll])
   :owner (gen/tuple (gen/return :owner) (gen/elements archivable) gen/boolean)
   :agy (gen/tuple (gen/return :agy) (gen/elements archivable) gen/boolean)
   :start (gen/tuple (gen/return :start) g-id (gen/elements [:server :server :server-late :elsewhere]))
   :end (gen/tuple (gen/return :end) g-id (gen/elements [:done :cut]))
   :server (gen/tuple (gen/return :server) gen/boolean)
   :mute (gen/tuple (gen/return :mute) gen/boolean)
   :restart (gen/return [:restart])})

(def ^:private g-cut-turn
  "A turn on the server that is cut short after a poll saw it: a uniform walk
  gets there in about one case in forty."
  (gen/fmap (fn [id] [[:server true] [:end id :done] [:poll] [:start id :server] [:poll] [:end id :cut] [:poll]]) g-id))

(def ^:private unlisted-archived
  [[:server true] [:owner unlisted false] [:poll] [:agy unlisted true] [:poll]])

(def ^:private g-sync-case
  "Swarm: each case draws which commands it uses and their weights. Restarts
  are rare, since each waits for a new fake agy acp. Some end in a state a walk
  seldom reaches."
  (gen/let [active (gen/set (gen/elements [:owner :agy :start :end :server :mute]) {:min-elements 2})
            restarts (gen/frequency [[3 (gen/return false)] [1 (gen/return true)]])
            weights (gen/vector (gen/choose 2 9) 7)
            [crowded scan-ms] (gen/elements [[false 0] [false 3600000] [true 0] [true 3600000]])
            up (gen/frequency [[3 (gen/return true)] [1 (gen/return false)]])
            mute (gen/frequency [[3 (gen/return false)] [1 (gen/return true)]])
            ending (gen/frequency [[5 (gen/return [])] [1 g-cut-turn] [(if (and crowded (zero? scan-ms)) 5 0) (gen/return unlisted-archived)]])
            commands (gen/vector (gen/frequency (cond-> (mapv (fn [w k] [w (command-gens k)]) weights (cons :poll (sort active)))
                                                  restarts (conj [1 (command-gens :restart)])))
                                 0 30)]
    {:crowded crowded :scan-ms scan-ms :up up :mute mute :commands (into commands ending)}))

(deftest agy-server-and-utkik-agree
  (props/check "agy server sync" 120 #{:owner-archived :owner-reopened :agy-archived :agy-reopened :own-change-kept
                                       :running-before-transcript :idle-not-believed :cut-turn-settled
                                       :subagent-left-out :subagent-undecided :past-the-first-page :restarted}
               (prop/for-all [c g-sync-case] (sync-case c))))

(def ^:private hour-ms 3600000)

(def ^:private g-bucket
  "[:left percent hours-until-its-reset], :off, or nil for one agy left out."
  (gen/frequency [[6 (gen/tuple (gen/return :left)
                                (gen/one-of [(gen/choose 0 100) (gen/elements [14 15 16 29 30 31])])
                                (gen/frequency [[5 (gen/elements [1 100])] [1 (gen/return -1)]]))]
                  [1 (gen/return :off)]
                  [1 (gen/return nil)]]))

(def ^:private g-reading
  (gen/frequency [[8 (gen/hash-map :gemini (gen/hash-map :five-hour g-bucket :weekly g-bucket)
                                   :claude-gpt (gen/hash-map :five-hour g-bucket :weekly g-bucket))]
                  [1 (gen/return :refused)]
                  [1 (gen/return :threw)]]))

(defn- usage
  "What agy-server/usage! answers for READING."
  [reading]
  (case reading
    :refused {:error :usage-failed :message "not signed in"}
    :threw (throw (ex-info "agy broke" {}))
    {:ok (update-vals reading
                      (fn [pool]
                        (into {} (for [[window b] pool :when b]
                                   [window (if (= :off b)
                                             {:disabled true}
                                             {:disabled false :remaining-pct (double (nth b 1))
                                              :resets-at (+ (System/currentTimeMillis) (* hour-ms (nth b 2)))})]))))}))

(defn- quota-case
  "With no tokens counted, only a Gemini window that agy says is nearly spent,
  and that has not reset since, may throttle agy or pause inferred work."
  [ctx reading-now n reading]
  (reset! reading-now reading)
  (agy/poll-usage! (get-in ctx [:connectors :agy]))
  (let [b (:ok (u ctx :budget {}))
        left (when (map? reading) (for [[kind pct hours] (filter vector? (vals (:gemini reading))) :when (and (= :left kind) (pos? hours))] pct))
        least (when (seq left) (apply min left))
        want {:downgrade-varv? false
              :downgrade-agy? (boolean (and least (<= least 30)))
              :pause-inferred? (boolean (and least (<= least 15)))}
        text (main/budget-text b (System/currentTimeMillis))]
    (when-not (= want (select-keys b (keys want))) (fail! "the governor disagrees with the quota" {:want want :got b}))
    (doseq [pool (when (map? reading) (vals reading)) [kind pct] (filter vector? (vals pool))]
      (when-not (str/includes? text (str " " pct "% left")) (fail! "a known quota is not shown" {kind pct :text text})))
    (when (keyword? reading)
      (when-not (str/includes? text ({:refused "not signed in" :threw "agy broke"} reading)) (fail! "the error is not shown" {:text text}))
      (props/reached! :unknown-fails-open))
    (when (:downgrade-agy? want) (props/reached! :downgraded))
    (when (and (map? reading) (not (:downgrade-agy? want)) (some #(and (vector? %) (<= (nth % 1) 15)) (mapcat vals (vals reading))))
      (props/reached! :others-quota-ignored))
    (when (:pause-inferred? want)
      (let [r (:ok (u ctx :ingest! {:id (str "obs-" n) :source :obs :actor :obs :kind :inferred :severity :high
                                    :signature (str "disk:" n) :text "disk 95%"}))]
        (when-not (and (= :observe-only (:verdict r)) (:budget-paused r)) (fail! "inferred work was not paused" {:answer r}))
        (props/reached! :paused)))
    true))

(deftest live-quota-governs
  (let [reading-now (atom :refused)
        n (atom 0)
        ctx (server/start! {:dir (temp-dir) :connectors [:agy] :policy {:accept-mode :auto}
                            :connector-opts {:agy (merge (act/fake-acp-opts (temp-dir))
                                                         {:background false :usage #(usage @reading-now)})}})]
    (try
      (props/check "live quota" 200 #{:downgraded :paused :others-quota-ignored :unknown-fails-open}
                   (prop/for-all [reading g-reading] (quota-case ctx reading-now (swap! n inc) reading)))
      (finally (server/stop! ctx)))))
