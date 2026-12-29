(ns utkik.provider
  "Unified Provider Adapter contract for `utkik` (Super-Agent Desk).
   Supports:
   - :replay   (deterministic fast simulation provider for DST & E2E testing)
   - :claude   (headless Claude Code CLI, streaming NDJSON, auto-resolved ~/.local/bin)
   - :pi       (headless Pi CLI)
   - :agy      (Antigravity CLI, headless -p with explicit model selection)
   - :varv     (delegates to local `varv super` Worker host in isolated jj workspace)
   Plus read-only external fleet sensors (`sync-fleet!`) and startup health probing."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [sqlite :as sq]
            [utkik.prompt :as prompt])
  (:import [java.io BufferedReader InputStreamReader]))

;; --- Binary resolution & PATH hygiene (works even under minimal Shepherd PATH) ---

(defn- home-dir []
  (or (System/getenv "HOME") (System/getProperty "user.home") "/tmp"))

(def ^:dynamic *bin-dirs*
  "Optional override vector of directories searched exclusively by `resolve-bin`
   (used by real-boundary subprocess contract tests without `with-redefs`)."
  nil)

(defn- search-dirs []
  (if *bin-dirs*
    (vec *bin-dirs*)
    (let [h (home-dir)]
      [(str h "/.local/bin")
       (str h "/.guix-home/profile/bin")
       "/run/current-system/profile/bin"
       "/usr/local/bin"
       "/usr/bin"
       "/bin"])))

(defn resolve-bin
  "Resolves CLI executable NAME across PATH plus ~/.local/bin and Guix profiles."
  [name]
  (if *bin-dirs*
    (some (fn [d]
            (let [p (fs/path d name)]
              (when (and (fs/regular-file? p) (fs/executable? p))
                (str p))))
          *bin-dirs*)
    (or (some-> (fs/which name) str)
        (some (fn [d]
                (let [p (fs/path d name)]
                  (when (and (fs/regular-file? p) (fs/executable? p))
                    (str p))))
              (search-dirs)))))

(defn proc-env
  "Returns extra-env ensuring ~/.local/bin and Guix profiles are on PATH."
  []
  (let [cur (or (System/getenv "PATH") "")
        parts (distinct (concat (search-dirs) (remove str/blank? (str/split cur #":"))))]
    {"PATH" (str/join ":" parts)}))

(defn- varv-alive? []
  (let [pf (fs/path (home-dir) ".local" "share" "bbh" "super" "port")]
    (boolean (and (resolve-bin "varv") (fs/regular-file? pf)))))

(defn probe-providers!
  "Checks real local availability of each CLI/daemon provider."
  []
  {:claude (boolean (resolve-bin "claude"))
   :agy    (boolean (resolve-bin "agy"))
   :pi     (boolean (resolve-bin "pi"))
   :varv   (varv-alive?)})

(defmulti run!
  "Starts a Run on the configured provider.
   Callbacks: {:on-started (fn [{:keys [external-ref]}])
               :on-delta   (fn [text])
               :on-settled (fn [{:keys [output summary proposed-plan question]}])
               :on-failed  (fn [error-str])
               :on-cancelled (fn [])
               :register-cancel! (fn [cancel-fn])}"
  (fn [opts _callbacks] (keyword (:provider opts))))

(defmulti steer!
  "Sends a live steer to an active Run. Returns {:ok true} or {:error :capability-missing}."
  (fn [opts _callbacks] (keyword (:provider opts))))

(defmethod steer! :default [_ _] {:error :capability-missing})

(defmulti reply-ask!
  "Sends a reply/approval/dismissal for an open ask on an existing provider thread.
   Returns {:ok true} or {:error ...}."
  (fn [opts _callbacks] (keyword (:provider opts))))

(defmethod reply-ask! :default [_ _] {:error :capability-missing})

;; --- 1. Replay Provider (Deterministic for DST / E2E / Offline Dogfooding) ---

(defonce ^:private replay-steers (atom {}))

(defmethod steer! :replay [{:keys [run-id text]} _cbs]
  (swap! replay-steers update run-id (fnil conj []) text)
  {:ok true})

(defmethod run! :replay
  [{:keys [run-id role prompt mission-title]}
   {:keys [on-started on-delta on-settled on-failed on-cancelled register-cancel!]}]
  (let [cancelled (atom false)
        low (str/lower-case (str prompt))
        slow? (str/includes? low "[slow]")
        sleep-ms (if slow? 120 15)]
    (register-cancel! (fn [] (reset! cancelled true)))
    (on-started {:external-ref (str "replay:" run-id)})
    (let [chunks (case (keyword (or role :worker))
                   :architect
                   ["Analyzing constraints and invariants...\n"
                    "Drafting architecture spec and verification plan...\n"
                    "Ready for owner approval.\n"]
                   :implementer
                   [(str "Inspecting " (or mission-title "workspace") "...\n")
                    "Applying minimal patch and running verification...\n"
                    "All checks green.\n"]
                   [(str "Working on: " (or mission-title prompt) "\n")
                    "Completed cleanly.\n"])]
      (loop [[c & more] chunks acc ""]
        (cond
          @cancelled
          (on-cancelled)

          (nil? c)
          (let [steers (get @replay-steers run-id)
                extra (when (seq steers)
                        (str "\nIncorporated live steer(s): " (str/join "; " steers) "\n"))]
            (swap! replay-steers dissoc run-id)
            (cond
              (str/includes? low "[fail]")
              (on-failed "Simulated provider failure ([fail] directive)")

              (= :architect (keyword role))
              (on-settled {:output (str acc extra)
                           :summary (str "Architecture plan ready for: " (or mission-title prompt))
                           :proposed-plan (str "## Plan for " (or mission-title prompt) "\n"
                                               "1. Enforce invariants in Malm/Z3 core.\n"
                                               "2. Implement adapter + isolated effect lane.\n"
                                               "3. Verify with DST + live dogfooding.")})

              (and (str/includes? low "[ask]") (not (str/includes? low "owner answer:")))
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
  [{:keys [run-id mission-id mission-title role model prompt cwd]}
   {:keys [on-started on-delta on-settled on-failed on-cancelled register-cancel!]}]
  (let [cancelled (atom false)]
    (try
      (let [bin (or (resolve-bin "claude")
                    (throw (ex-info "claude CLI not found on PATH or ~/.local/bin" {:error :missing-bin})))
            sys-ctx (prompt/worker-system-context {:mission-id mission-id :mission-title mission-title :role role})
            argv (cond-> [bin "-p" (str prompt)
                          "--output-format" "stream-json"
                          "--verbose"
                          "--dangerously-skip-permissions"
                          "--append-system-prompt" sys-ctx]
                   (not (str/blank? (str model))) (into ["--model" (str model)]))
            proc (p/process argv (cond-> {:out :pipe :err :pipe :in :pipe :extra-env (proc-env)}
                                   cwd (assoc :dir cwd)))]
        (register-cancel! (fn [] (reset! cancelled true) (try (p/destroy-tree proc) (catch Throwable _))))
        (on-started {:external-ref (str "claude:" run-id)})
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
                (on-failed (str "claude exited " (:exit res) ": " detail)))))))
      (catch Throwable e
        (if @cancelled (on-cancelled) (on-failed (or (ex-message e) (str e))))))))

;; --- 3. Pi CLI Provider ---

(defmethod steer! :pi [_ _] {:error :capability-missing})

(defmethod run! :pi
  [{:keys [run-id mission-id mission-title role model prompt cwd]}
   {:keys [on-started on-delta on-settled on-failed on-cancelled register-cancel!]}]
  (let [cancelled (atom false)]
    (try
      (let [bin (or (resolve-bin "pi")
                    (throw (ex-info "pi CLI not found on PATH or ~/.local/bin" {:error :missing-bin})))
            full-prompt (str (prompt/worker-system-context {:mission-id mission-id :mission-title mission-title :role role})
                             "\n\nTask:\n" (str prompt))
            argv (cond-> [bin "-p" full-prompt]
                   (not (str/blank? (str model))) (into ["--model" (str model)]))
            proc (p/process argv (cond-> {:out :pipe :err :pipe :in :pipe :extra-env (proc-env)}
                                   cwd (assoc :dir cwd)))]
        (register-cancel! (fn [] (reset! cancelled true) (try (p/destroy-tree proc) (catch Throwable _))))
        (on-started {:external-ref (str "pi:" run-id)})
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
              (on-failed (str "pi exited " (:exit res) ": " (first (remove str/blank? [err-txt out-txt "unknown error"]))))))))
      (catch Throwable e
        (if @cancelled (on-cancelled) (on-failed (or (ex-message e) (str e))))))))

;; --- 4. Agy (Antigravity) Provider ---

(defmethod steer! :agy [_ _] {:error :capability-missing})

(defmethod run! :agy
  [{:keys [run-id mission-id mission-title role model prompt cwd]}
   {:keys [on-started on-delta on-settled on-failed on-cancelled register-cancel!]}]
  (let [cancelled (atom false)]
    (try
      (let [bin (or (resolve-bin "agy")
                    (throw (ex-info "agy CLI not found on PATH" {:error :missing-bin})))
            m (or (not-empty (str model))
                  (if (= :architect (keyword role)) "gemini-4-neon-high" "gemini-4-neon-medium"))
            full-prompt (str (prompt/worker-system-context {:mission-id mission-id :mission-title mission-title :role role})
                             "\n\nTask:\n" (str prompt))
            argv [bin "-p" full-prompt
                  "--output-format" "text"
                  "--dangerously-skip-permissions"
                  "--model" m]
            proc (p/process argv (cond-> {:out :pipe :err :pipe :in :pipe :extra-env (proc-env)}
                                   cwd (assoc :dir cwd)))]
        (register-cancel! (fn [] (reset! cancelled true) (try (p/destroy-tree proc) (catch Throwable _))))
        (on-started {:external-ref (str "agy:" run-id)})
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
                            (= :architect (keyword role)) (assoc :proposed-plan out-txt)))
              :else
              (on-failed (str "agy exited " (:exit res) ": " (first (remove str/blank? [err-txt out-txt "unknown error"]))))))))
      (catch Throwable e
        (if @cancelled (on-cancelled) (on-failed (or (ex-message e) (str e))))))))

;; --- 5. Varv Super-Agent Worker Host Provider ---

(def ^:private varv-model-map
  {"opus"                 "claude/claude-opus-5-6"
   "opus-5-6"             "claude/claude-opus-5-6"
   "opus-5-5"             "claude/claude-opus-5-5"
   "claude-opus-5-6"      "claude/claude-opus-5-6"
   "claude-opus-5-5"      "claude/claude-opus-5-5"
   "sonnet"               "claude/claude-sonnet-5-5"
   "claude-sonnet-5-5"    "claude/claude-sonnet-5-5"
   "fable"                "claude/claude-fable-5-2"
   "claude-fable-5-2"     "claude/claude-fable-5-2"
   "neon-high"            "agy/gemini-4-neon-high"
   "neon-med"             "agy/gemini-4-neon-medium"
   "neon-medium"          "agy/gemini-4-neon-medium"
   "neon-low"             "agy/gemini-4-neon-low"
   "helium-high"          "agy/gemini-helium-high"
   "carbon-high"          "agy/gemini-4-carbon-high"
   "gemini-4-neon-high"   "agy/gemini-4-neon-high"
   "gemini-4-neon-medium" "agy/gemini-4-neon-medium"
   "gemini-4-neon-low"    "agy/gemini-4-neon-low"
   "gemini-helium-high"   "agy/gemini-helium-high"
   "gemini-4-carbon-high" "agy/gemini-4-carbon-high"})

(defn varv-model-id
  "Maps an utkik model name or alias to a varv policy.edn :worker-models PROVIDER/MODEL ID,
   or nil if blank."
  [model]
  (when-let [s (some-> model str str/trim not-empty)]
    (if (or (str/starts-with? s "agy/") (str/starts-with? s "claude/"))
      s
      (get varv-model-map (str/lower-case s) s))))

(defmethod steer! :varv [{:keys [external-ref text]} _cbs]
  (if-let [bin (and external-ref (resolve-bin "varv"))]
    (let [r (p/sh {:extra-env (proc-env) :continue true}
                  bin "super" "steer!" (pr-str {:thread external-ref :text text}))]
      (if (zero? (:exit r)) {:ok true} {:error (str/trim (first (remove str/blank? [(:err r) (:out r) "steer failed"])))}))
    {:error :missing-ref}))

(defn- varv-thread-state [bin env tid]
  (let [r (p/sh {:extra-env env :continue true} bin "super" "thread" (pr-str {:id tid}))]
    (when (zero? (:exit r))
      (:ok (edn/read-string (:out r))))))

(defn varv-thread-detail
  "Best-effort read-only snapshot of a single varv thread for Desk visibility."
  [tid]
  (try
    (when-let [bin (and (not (str/blank? (str tid))) (resolve-bin "varv"))]
      (varv-thread-state bin (proc-env) tid))
    (catch Throwable _ nil)))

(defn- varv-open-ask [th ask-id]
  (let [opens (filter #(= :open (keyword (or (:state %) :open))) (:asks th))]
    (or (when ask-id (first (filter #(= ask-id (:id %)) opens)))
        (first opens))))

(defn- match-varv-option
  "Matches owner ANSWER against a varv ask's :options by 1-based index, :id, or :label."
  [options answer]
  (let [s (str/trim (str (or answer "")))
        low (str/lower-case s)
        opts (vec options)]
    (when (and (seq opts) (not (str/blank? s)))
      (or (when-let [n (when (re-matches #"\d+" s) (parse-long s))]
            (when (and (<= 1 n) (<= n (count opts)))
              (let [o (nth opts (dec n))]
                (if (map? o) (:id o) (str o)))))
          (some (fn [o]
                  (when (map? o)
                    (let [oid (some-> (:id o) str)
                          lbl (some-> (or (:label o) (:text o)) str)]
                      (when (or (and oid (= low (str/lower-case oid)))
                                (and lbl (= low (str/lower-case lbl))))
                        oid))))
                opts)))))

(defn- varv-ask->question [tid th open-ask]
  {:title (or (:text open-ask) (:title open-ask) (str "Question on " tid))
   :details (:details open-ask)
   :options (vec (map #(if (map? %) (or (:label %) (:text %) (pr-str %)) (str %))
                      (:options open-ask)))
   :recommended (:recommended open-ask)
   :varv-thread tid
   :varv-ask-id (:id open-ask)
   :varv-asks-version (:asks-version th)
   :varv-options (vec (:options open-ask))})

(defn- send-varv-reply!
  [bin env tid {:keys [ask-id action answer text]}]
  (let [body (str/trim (str (or answer text "")))
        act (keyword (or action :reply))]
    (loop [attempt 0]
      (let [th (varv-thread-state bin env tid)
            open-ask (varv-open-ask th ask-id)]
        (cond
          (nil? th)
          {:error (str "varv thread " tid " not found")}

          (nil? open-ask)
          ;; Ask was already answered/cleared externally; steer if we have text, else ok.
          (if (not (str/blank? body))
            (let [r (p/sh {:extra-env env :continue true}
                          bin "super" "steer!" (pr-str {:thread tid :text body}))]
              (if (zero? (:exit r))
                {:ok true :steered true}
                {:error (str/trim (first (remove str/blank? [(:err r) (:out r) "steer failed"])))}))
            {:ok true :already-answered true})

          (and (= :approve act) (:revision open-ask) (:evidence-sha open-ask))
          (let [r (p/sh {:extra-env env :continue true}
                        bin "super" "approve!"
                        (pr-str {:thread tid :ask (:id open-ask)
                                 :revision (:revision open-ask)
                                 :evidence-sha (:evidence-sha open-ask)}))]
            (if (zero? (:exit r))
              {:ok true}
              {:error (str/trim (first (remove str/blank? [(:err r) (:out r) "approve failed"])))}))

          :else
          (let [aid (:id open-ask)
                ver (:asks-version th)
                opt-id (when (not= :dismiss act)
                         (match-varv-option (:options open-ask) body))
                payload (cond
                          (= :dismiss act)
                          (cond-> {:thread tid :asks-version ver :dismiss [aid]}
                            (not (str/blank? body)) (assoc :note body))

                          opt-id
                          {:thread tid :asks-version ver :picks {aid opt-id}}

                          (not (str/blank? body))
                          {:thread tid :asks-version ver :answers {aid body}}

                          (:recommended open-ask)
                          {:thread tid :asks-version ver :picks {aid (:recommended open-ask)}}

                          :else
                          {:thread tid :asks-version ver :note "Proceed"})
                r (p/sh {:extra-env env :continue true}
                        bin "super" "reply!" (pr-str payload))]
            (if (zero? (:exit r))
              {:ok true}
              (let [err (str/trim (first (remove str/blank? [(:err r) (:out r) "reply failed"])))]
                (if (and (< attempt 2) (str/includes? err ":stale"))
                  (recur (inc attempt))
                  {:error err})))))))))

(defmethod reply-ask! :varv
  [{:keys [external-ref ask-id action answer text]} _cbs]
  (if-let [bin (and external-ref (resolve-bin "varv"))]
    (send-varv-reply! bin (proc-env) external-ref {:ask-id ask-id :action action :answer answer :text text})
    {:error :missing-ref}))

(defn- varv-thread-written
  "The thread's state once its finished Worker has written its report, which it
   does after it marks the thread done. varv ends a session that writes for too
   long, so :writing always clears."
  [bin env tid cancelled]
  (loop []
    (let [th (varv-thread-state bin env tid)]
      (if (and (:writing th) (not= :cancelled (keyword (:execution th))) (not @cancelled))
        (do (Thread/sleep 1000) (recur))
        th))))

(defn- varv-wait-loop!
  [bin env tid role cancelled wait-proc {:keys [on-delta on-settled on-failed on-cancelled on-ask]}]
  (loop [cursor nil
         idle-polls 0
         surfaced-asks #{}
         last-summary nil]
    (if @cancelled
      (on-cancelled)
      (let [w-arg (cond-> {:threads [tid] :timeout-s 120}
                    cursor (assoc :after cursor))
            wp (p/process [bin "super" "wait" (pr-str w-arg)]
                          {:out :pipe :err :pipe :in :pipe :extra-env env})
            _ (reset! wait-proc wp)
            _ (try (.close ^java.io.OutputStream (:in wp)) (catch Throwable _))
            w-out (try (slurp (:out wp)) (catch Throwable _ ""))
            w-res @wp
            _ (reset! wait-proc nil)
            parsed (when (zero? (:exit w-res))
                     (try (:ok (edn/read-string w-out)) (catch Throwable _ nil)))
            next-cur (or (:cursor parsed) cursor)]
        (doseq [ev (:events parsed)]
          (when-let [msg (or (:text ev) (:summary ev) (:title ev) (some-> (:kind ev) name))]
            (on-delta (str "• " msg "\n"))))
        (if @cancelled
          (on-cancelled)
          (let [th (varv-thread-written bin env tid cancelled)
                exec (keyword (or (:execution th) :working))
                final-txt (first (remove str/blank? [(:final th) (:summary th)]))
                cur-summary (some-> (:summary th) str str/trim not-empty)
                _ (when (and cur-summary (not= cur-summary last-summary) (= :working exec))
                    (on-delta (str "… " cur-summary "\n")))
                open-ask (varv-open-ask th nil)
                aid (:id open-ask)
                already-surfaced? (and aid (contains? surfaced-asks aid))]
            (cond
              @cancelled
              (on-cancelled)

              (= :done exec)
              (on-settled (cond-> {:output (or final-txt (str "Completed " tid))
                                   :summary (or (:final-preview th) final-txt (str "Completed " tid))}
                            (= :architect (keyword role))
                            (assoc :proposed-plan (or final-txt (str "Completed " tid)))))

              (= :failed exec)
              (on-failed (or final-txt (str "Varv worker failed on " tid)))

              (= :cancelled exec)
              (on-cancelled)

              (and open-ask (contains? #{:waiting :needs-you :stopped} exec))
              (let [q (varv-ask->question tid th open-ask)]
                (if already-surfaced?
                  (on-settled {:output (or final-txt (str "Worker on " tid " waiting for answer"))
                               :summary (:title q)
                               :keep-open-gate true})
                  (on-settled {:output (or final-txt (str "Worker on " tid " asked a question"))
                               :summary (:title q)
                               :question q})))

              (and open-ask on-ask (not already-surfaced?))
              (do
                (on-ask (varv-ask->question tid th open-ask))
                (recur next-cur 0 (conj surfaced-asks aid) (or cur-summary last-summary)))

              (> idle-polls 60)
              (on-failed (str "Timed out waiting for varv worker on " tid))

              :else
              (recur next-cur
                     (if (:timeout parsed) (inc idle-polls) 0)
                     surfaced-asks
                     (or cur-summary last-summary)))))))))

(defmethod run! :varv
  [{:keys [role model prompt cwd mission-title resume-thread reply-ask]}
   {:keys [on-started on-delta on-settled on-failed on-cancelled on-ask register-cancel!] :as cbs}]
  (let [cancelled (atom false)
        wait-proc (atom nil)]
    (try
      (let [bin (or (resolve-bin "varv")
                    (throw (ex-info "varv CLI not found on PATH or ~/.local/bin" {:error :missing-bin})))
            env (proc-env)]
        (if (not (str/blank? (str resume-thread)))
          (let [tid (str resume-thread)]
            (register-cancel! (fn []
                                (reset! cancelled true)
                                (when-let [wp @wait-proc]
                                  (try (p/destroy-tree wp) (catch Throwable _)))
                                (try (p/sh {:extra-env env :continue true}
                                           bin "super" "cancel!" (pr-str {:thread tid :reason "Cancelled from utkik"}))
                                     (catch Throwable _))))
            (on-started {:external-ref tid})
            (let [r-res (if reply-ask
                          (send-varv-reply! bin env tid reply-ask)
                          {:ok true})]
              (cond
                @cancelled (on-cancelled)
                (:error r-res) (on-failed (str "varv reply! failed on " tid ": " (:error r-res)))
                :else
                (do
                  (on-delta (str "Replied on varv thread " tid " — waiting for completion...\n"))
                  (varv-wait-loop! bin env tid role cancelled wait-proc cbs)))))
          (let [title (or mission-title (subs (str prompt) 0 (min 80 (count (str prompt)))))
                repo (or (not-empty (str cwd)) (str (home-dir) "/guix"))
                vm (varv-model-id model)
                wf (cond
                     (= :architect (keyword role)) :investigation
                     (re-find #"(?i)\b(?:fix|bug|doctor|broken|error|fail|warning|warnings)\b" (str prompt)) :bug-fix
                     :else :change)
                t-res (p/sh {:extra-env env :continue true}
                            bin "super" "thread!" (pr-str {:title title}))]
            (if-not (zero? (:exit t-res))
              (on-failed (str "varv thread! failed: " (str/trim (first (remove str/blank? [(:err t-res) (:out t-res) "unknown"])))))
              (let [tid (:ok (edn/read-string (:out t-res)))]
                (register-cancel! (fn []
                                    (reset! cancelled true)
                                    (when-let [wp @wait-proc]
                                      (try (p/destroy-tree wp) (catch Throwable _)))
                                    (try (p/sh {:extra-env env :continue true}
                                               bin "super" "cancel!" (pr-str {:thread tid :reason "Cancelled from utkik"}))
                                         (catch Throwable _))))
                (on-started {:external-ref tid})
                (on-delta (str "Dispatched varv thread " tid " (repo=" repo ", workflow=" (name wf)
                               (when vm (str ", model=" vm)) ")\n"))
                (let [start-args (cond-> {:thread tid :workflow wf :repo repo :brief (str prompt)}
                                   vm (assoc :model vm))
                      s-res (p/sh {:extra-env env :continue true}
                                  bin "super" "start-worker!"
                                  (pr-str start-args))]
                  (cond
                    @cancelled (on-cancelled)
                    (not (zero? (:exit s-res)))
                    (on-failed (str "varv start-worker! failed: " (str/trim (first (remove str/blank? [(:err s-res) (:out s-res) "unknown"])))))
                    :else
                    (do
                      (on-delta (str "Worker live on " tid " — waiting for completion...\n"))
                      (varv-wait-loop! bin env tid role cancelled wait-proc cbs)))))))))
      (catch Throwable e
        (if @cancelled (on-cancelled) (on-failed (or (ex-message e) (str e))))))))

;; --- Read-Only External Fleet Sensors (Jido Sensor Pattern) ---

(defn- sync-varv! []
  (try
    (if-let [bin (resolve-bin "varv")]
      (let [r (p/sh {:extra-env (proc-env) :continue true}
                    bin "super" "threads" "{:limit 24}")]
        (if-not (zero? (:exit r))
          []
          (let [parsed (edn/read-string (:out r))
                rows (let [ok (:ok parsed)]
                       (if (sequential? ok) ok (concat (:needs-you ok) (:active ok) (:recent ok) (:threads ok))))]
            (->> rows
                 (take 24)
                 (mapv (fn [t]
                         {:handle (str (:id t))
                          :source "varv"
                          :status (name (or (:status t) (:execution t) :idle))
                          :title (str (or (:title t) (:id t)))}))))))
      [])
    (catch Throwable _ [])))

(defn- sync-agy! []
  (try
    (let [db-path (str (fs/path (home-dir) ".gemini" "antigravity-cli" "conversation_summaries.db"))]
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

;; --- Conversational Super-Agent Desk Turn (read-only Chief of Staff) ---

(defn desk-chat!
  "Runs a conversational read-only Super-Agent Desk turn without spawning a Mission."
  [{:keys [provider text state cwd]} {:keys [on-reply]}]
  (let [p (keyword (or provider :auto))]
    (if (= :replay p)
      (let [c (:counts state)
            ms (:missions state)
            reply (str "Desk summary: " (:needs-you c 0) " need you, "
                       (:stuck c 0) " stuck, " (:working c 0) " working, "
                       (:quiet c 0) " quiet"
                       (when (seq ms)
                         (str " (missions: " (str/join ", " (map :id (take 5 ms))) ")"))
                       ". Re: " (subs (str/trim (str text)) 0 (min 80 (count (str/trim (str text))))))]
        (on-reply reply))
      (let [sys-prompt (prompt/orchestrator-system-prompt)
            turn-prompt (prompt/desk-turn-prompt state text)
            combined-prompt (str sys-prompt "\n\n" turn-prompt)
            claude-bin (resolve-bin "claude")
            pi-bin (resolve-bin "pi")
            agy-bin (resolve-bin "agy")
            cmd (cond
                  claude-bin [claude-bin "-p" turn-prompt
                              "--system-prompt" sys-prompt
                              "--model" "sonnet"
                              "--output-format" "stream-json"
                              "--verbose"
                              "--permission-mode" "plan"]
                  pi-bin [pi-bin "-p" combined-prompt]
                  agy-bin [agy-bin "-p" combined-prompt
                           "--output-format" "text"
                           "--mode" "plan"
                           "--model" "gemini-4-neon-low"]
                  :else nil)]
        (if-not cmd
          (on-reply "No conversational LLM CLI (claude/pi/agy) found on PATH or ~/.local/bin.")
          (try
            (let [proc (p/process cmd (cond-> {:out :pipe :err :pipe :in :pipe :extra-env (proc-env)}
                                        cwd (assoc :dir cwd)))]
              (.close ^java.io.OutputStream (:in proc))
              (let [out-acc (StringBuilder.)
                    final-result (atom nil)
                    is-claude? (= claude-bin (first cmd))]
                (with-open [rdr (BufferedReader. (InputStreamReader. (:out proc) "UTF-8"))]
                  (loop []
                    (when-let [line (.readLine rdr)]
                      (if is-claude?
                        (try
                          (let [ev (json/parse-string line true)]
                            (case (:type ev)
                              "assistant" (doseq [blk (get-in ev [:message :content])]
                                            (when (and (= "text" (:type blk)) (:text blk))
                                              (.append out-acc (:text blk))))
                              "result" (when (:result ev) (reset! final-result (:result ev)))
                              nil))
                          (catch Throwable _ (.append out-acc (str line "\n"))))
                        (.append out-acc (str line "\n")))
                      (recur))))
                (let [res @proc
                      err-txt (str/trim (try (slurp (:err proc)) (catch Throwable _ "")))
                      txt (str/trim (str (or @final-result (str out-acc))))]
                  (if (and (zero? (:exit res)) (not (str/blank? txt)))
                    (on-reply txt)
                    (on-reply (str "Desk assistant error: " (first (remove str/blank? [err-txt txt (str "exit " (:exit res))]))))))))
            (catch Throwable e
              (on-reply (str "Desk assistant error: " (or (ex-message e) e))))))))))
