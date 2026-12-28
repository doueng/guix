(ns utkik.provider
  "Capability-declared ProviderAdapters (T3 Code pattern) and read-only Fleet Sensors (Jido pattern).
   Orchestration never branches on provider names; it reads honest capability flags."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [sqlite :as sq])
  (:import [java.io BufferedReader InputStreamReader]))

(defmulti run! (fn [req _cbs] (:provider req)))
(defmulti steer! (fn [req _cbs] (:provider req)))

;; --- 1. Replay Provider ---

(defonce ^:private replay-steers (atom {}))

(defmethod steer! :replay [{:keys [run-id text]} _cbs]
  (swap! replay-steers update run-id (fnil conj []) text)
  {:ok true})

(defmethod run! :replay
  [{:keys [run-id role prompt mission-title]}
   {:keys [on-started on-delta on-settled on-failed on-cancelled register-cancel!]}]
  (let [cancelled (atom false)
        low (str/lower-case (str prompt))]
    (register-cancel! #(reset! cancelled true))
    (on-started {:external-ref (str "replay:" run-id)})
    (let [sleep-ms (cond (str/includes? low "[slow]") 1600
                         (str/includes? low "[med]") 400
                         :else 60)
          chunks (cond
                   (= :architect role)
                   ["Analyzing constraints and invariants...\n"
                    "Drafting architecture spec and verification plan...\n"
                    "Ready for owner approval.\n"]
                   (str/includes? low "[fail]")
                   ["Connecting to remote host...\n"
                    "Error: network unreachable (wifi dropped).\n"]
                   (str/includes? low "[ask]")
                   ["Inspected target files.\n"
                    "Found two viable paths; asking owner before editing.\n"]
                   :else
                   [(str "Inspecting " (or mission-title "task") "...\n")
                    "Running checks & verifying invariants...\n"
                    (str "Completed: " (subs (str prompt) 0 (min 120 (count (str prompt)))) "\n")])]
      (loop [[c & more] chunks
             acc ""]
        (cond
          @cancelled (on-cancelled)

          (nil? c)
          (let [steers (get @replay-steers run-id)
                _ (swap! replay-steers dissoc run-id)
                extra (when (seq steers)
                        (str "\nApplied live steer(s): " (str/join "; " steers)))]
            (cond
              (str/includes? low "[fail]")
              (on-failed "Simulated transient failure (wifi dropped)")

              (= :architect role)
              (on-settled {:output (str acc extra)
                           :summary (str "Architecture plan ready for: " (or mission-title prompt))
                           :proposed-plan (str "## Plan for " (or mission-title prompt) "\n"
                                               "1. Enforce invariants in Malm/Z3 core.\n"
                                               "2. Implement adapter + isolated effect lane.\n"
                                               "3. Verify with DST + live dogfooding.")})

              (str/includes? low "[ask]")
              (on-settled {:output (str acc extra)
                           :summary "Needs one decision before continuing."
                           :question {:title (str "How should we proceed on " (or mission-title "this") "?")
                                      :details "Pick one approach so I can finish without guessing."
                                      :options ["Minimal patch (fast)" "Full refactor (cleanest)"]
                                      :recommended 1}})

              :else
              (on-settled {:output (str acc extra)
                           :summary (str "Done" (when (seq steers) (str " (with " (count steers) " live steer)"))
                                         ": " (subs (str prompt) 0 (min 90 (count (str prompt)))))})))

          :else
          (do
            (Thread/sleep (long sleep-ms))
            (if @cancelled
              (on-cancelled)
              (do (on-delta c) (recur more (str acc c))))))))))

;; --- 2. Claude Code CLI Provider ---

(defmethod steer! :claude [_ _] {:error :capability-missing})

(defmethod run! :claude
  [{:keys [run-id prompt cwd]}
   {:keys [on-started on-delta on-settled on-failed on-cancelled register-cancel!]}]
  (let [cancelled (atom false)
        proc (p/process ["claude" "-p" (str prompt) "--output-format" "stream-json" "--verbose"]
                        (cond-> {:out :pipe :err :pipe :in :pipe} cwd (assoc :dir cwd)))]
    (register-cancel! (fn [] (reset! cancelled true) (try (p/destroy-tree proc) (catch Throwable _))))
    (on-started {:external-ref (str "claude:" run-id)})
    (try
      (.close ^java.io.OutputStream (:in proc))
      (let [out-acc (StringBuilder.)
            final-result (atom nil)]
        (with-open [rdr (BufferedReader. (InputStreamReader. (:out proc) "UTF-8"))]
          (loop []
            (when-let [line (.readLine rdr)]
              (when-not @cancelled
                (try
                  (let [ev (json/parse-string line true)]
                    (case (:type ev)
                      "assistant" (doseq [blk (get-in ev [:message :content])]
                                    (when (and (= "text" (:type blk)) (:text blk))
                                      (.append out-acc (:text blk))
                                      (on-delta (:text blk))))
                      "result" (when (:result ev) (reset! final-result (:result ev)))
                      nil))
                  (catch Throwable _
                    (.append out-acc (str line "\n"))
                    (on-delta (str line "\n")))))
              (recur))))
        (let [res @proc
              err-txt (str/trim (try (slurp (:err proc)) (catch Throwable _ "")))
              out-txt (str/trim (str out-acc))]
          (cond
            @cancelled (on-cancelled)
            (zero? (:exit res))
            (let [txt (or @final-result out-txt)]
              (on-settled {:output txt :summary (subs (str/trim txt) 0 (min 180 (count (str/trim txt))))}))
            :else
            (let [detail (first (remove str/blank? [err-txt out-txt "unknown error"]))
                  detail (if (> (count detail) 180) (str (subs detail 0 179) "…") detail)]
              (on-failed (str "claude exited " (:exit res) ": " detail))))))
      (catch Throwable e
        (if @cancelled (on-cancelled) (on-failed (or (ex-message e) (str e))))))))

;; --- 3. Pi CLI Provider ---

(defmethod steer! :pi [_ _] {:error :capability-missing})

(defmethod run! :pi
  [{:keys [run-id prompt cwd]}
   {:keys [on-started on-delta on-settled on-failed on-cancelled register-cancel!]}]
  (let [cancelled (atom false)
        proc (p/process ["pi" "-p" (str prompt)]
                        (cond-> {:out :pipe :err :pipe :in :pipe} cwd (assoc :dir cwd)))]
    (register-cancel! (fn [] (reset! cancelled true) (try (p/destroy-tree proc) (catch Throwable _))))
    (on-started {:external-ref (str "pi:" run-id)})
    (try
      (.close ^java.io.OutputStream (:in proc))
      (let [acc (StringBuilder.)]
        (with-open [rdr (BufferedReader. (InputStreamReader. (:out proc) "UTF-8"))]
          (loop []
            (when-let [line (.readLine rdr)]
              (when-not @cancelled (.append acc (str line "\n")) (on-delta (str line "\n")))
              (recur))))
        (let [res @proc
              err-txt (str/trim (try (slurp (:err proc)) (catch Throwable _ "")))
              out-txt (str/trim (str acc))]
          (cond
            @cancelled (on-cancelled)
            (zero? (:exit res))
            (on-settled {:output out-txt :summary (subs out-txt 0 (min 180 (count out-txt)))})
            :else
            (on-failed (str "pi exited " (:exit res) ": " (first (remove str/blank? [err-txt out-txt "unknown error"])))))))
      (catch Throwable e
        (if @cancelled (on-cancelled) (on-failed (or (ex-message e) (str e))))))))

;; --- 4. Agy (Antigravity) Provider ---

(defmethod steer! :agy [_ _] {:error :capability-missing})

(defmethod run! :agy
  [{:keys [run-id role prompt cwd]}
   {:keys [on-started on-delta on-settled on-failed on-cancelled register-cancel!]}]
  (let [cancelled (atom false)
        proc (p/process ["agy" "run" "--model" "flash" (str prompt)]
                        (cond-> {:out :pipe :err :pipe :in :pipe} cwd (assoc :dir cwd)))]
    (register-cancel! (fn [] (reset! cancelled true) (try (p/destroy-tree proc) (catch Throwable _))))
    (on-started {:external-ref (str "agy:" run-id)})
    (try
      (.close ^java.io.OutputStream (:in proc))
      (let [acc (StringBuilder.)]
        (with-open [rdr (BufferedReader. (InputStreamReader. (:out proc) "UTF-8"))]
          (loop []
            (when-let [line (.readLine rdr)]
              (when-not @cancelled (.append acc (str line "\n")) (on-delta (str line "\n")))
              (recur))))
        (let [res @proc
              err-txt (str/trim (try (slurp (:err proc)) (catch Throwable _ "")))
              out-txt (str/trim (str acc))]
          (cond
            @cancelled (on-cancelled)
            (zero? (:exit res))
            (on-settled (cond-> {:output out-txt :summary (subs out-txt 0 (min 180 (count out-txt)))}
                          (= :architect role) (assoc :proposed-plan out-txt)))
            :else
            (on-failed (str "agy exited " (:exit res) ": " (first (remove str/blank? [err-txt out-txt "unknown error"])))))))
      (catch Throwable e
        (if @cancelled (on-cancelled) (on-failed (or (ex-message e) (str e))))))))

;; --- 5. Varv Super-Agent Worker Host Provider ---

(defmethod steer! :varv [{:keys [external-ref text]} _cbs]
  (if external-ref
    (let [r (p/sh ["varv" "super" "steer!" (pr-str {:thread external-ref :text text})])]
      (if (zero? (:exit r)) {:ok true} {:error (:err r)}))
    {:error :missing-ref}))

(defmethod run! :varv
  [{:keys [prompt mission-title]}
   {:keys [on-started on-delta on-settled on-failed on-cancelled register-cancel!]}]
  (let [cancelled (atom false)
        t-res (p/sh ["varv" "super" "thread!" (pr-str {:title (or mission-title (subs (str prompt) 0 (min 60 (count (str prompt)))))})])]
    (if-not (zero? (:exit t-res))
      (on-failed (str "varv thread! failed: " (str/trim (:err t-res))))
      (let [tid (:ok (edn/read-string (:out t-res)))]
        (register-cancel! (fn []
                            (reset! cancelled true)
                            (try (p/sh ["varv" "super" "cancel!" (pr-str {:thread tid :reason "Cancelled from utkik"})])
                                 (catch Throwable _))))
        (on-started {:external-ref tid})
        (on-delta (str "Dispatched varv thread " tid "\n"))
        (let [s-res (p/sh ["varv" "super" "start-worker!"
                           (pr-str {:thread tid :workflow :investigation :brief (str prompt)})])]
          (cond
            @cancelled (on-cancelled)
            (zero? (:exit s-res))
            (on-settled {:output (str "Varv worker started on " tid ": " (str/trim (:out s-res)))
                         :summary (str "Handed off to varv thread " tid)})
            :else
            (on-failed (str "varv start-worker! failed: " (str/trim (:err s-res))))))))))

;; --- Read-Only External Fleet Sensors (Jido Sensor Pattern) ---

(defn- sync-varv! []
  (try
    (let [r (p/sh ["varv" "super" "list" "--limit" "12"])]
      (if-not (zero? (:exit r))
        []
        (let [parsed (edn/read-string (:out r))
              ok (:ok parsed)
              rows (concat (:needs-you ok) (:active ok) (:recent ok) (:threads ok))]
          (->> rows
               (take 12)
               (mapv (fn [t]
                       {:handle (str (:id t))
                        :source "varv"
                        :status (name (or (:status t) (:execution t) :idle))
                        :title (str (or (:title t) (:id t)))}))))))
    (catch Throwable _ [])))

(defn- sync-agy! []
  (try
    (let [db-path (str (fs/path (System/getProperty "user.home") ".gemini" "antigravity-cli" "conversation_summaries.db"))]
      (if-not (fs/regular-file? db-path)
        []
        (let [db (sq/open db-path {:read-only true})]
          (try
            (let [tables (set (map :name (sq/query db "select name from sqlite_master where type='table'")))]
              (if (contains? tables "conversations")
                (mapv (fn [row]
                        (let [cid (str (or (:id row) (:conversation_id row) "?"))]
                          {:handle (subs cid 0 (min 8 (count cid)))
                           :source "agy"
                           :status (str (or (:status row) "idle"))
                           :title (str (or (:title row) cid))}))
                      (sq/query db "select * from conversations order by rowid desc limit 12"))
                []))
            (finally (sq/close! db))))))
    (catch Throwable _ [])))

(defn sync-fleet!
  "Read-only snapshot of live varv and agy sessions on this machine.
   NEVER mutates external databases."
  []
  {:agy (sync-agy!)
   :varv (sync-varv!)})
