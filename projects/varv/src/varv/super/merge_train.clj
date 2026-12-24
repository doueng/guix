(ns varv.super.merge-train
  "Two-tier Merge Train for varv landings.

  Workers iterate and pass Tier 1 fast gates (:check, e.g. `./check.sh --fast`)
  in seconds. When one or more Workers finish :done on a repo whose policy
  defines :merge-check (Tier 2 full certification: ReleaseSafe, guix build,
  full tests/E2E/TLC), the Merge Train batches all ready Workers for that repo,
  rebases them onto trunk in a persistent Btrfs-warmed train workspace, and
  runs :merge-check ONCE for the whole batch before moving trunk.

  On a batch failure with N > 1 Workers, the train automatically bisects so
  passing Workers still land and only the offending Worker is bounced back
  with the exact failure output."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [varv.heavy :as heavy]
            [varv.super.workspace :as ws]))

(defn run-batch!
  "Pure/pluggable batch certification with automatic bisection.
  CERTIFY-FN takes a non-empty vector of items and returns
  {:ok? true :results {id landing-map}} or {:ok? false :exit int :tail str ...}.
  Returns {:landed {id landing-map} :failed {id failure-map} :runs int}."
  [items certify-fn]
  (let [runs (atom 0)]
    (letfn [(go [xs]
              (if (empty? xs)
                {:landed {} :failed {}}
                (let [_ (swap! runs inc)
                      r (certify-fn xs)]
                  (cond
                    (:ok? r)
                    {:landed (or (:results r)
                                 (into {} (for [it xs] [(:id it) (dissoc r :ok?)])))
                     :failed {}}

                    (= 1 (count xs))
                    {:landed {} :failed {(:id (first xs)) (dissoc r :ok?)}}

                    :else
                    (let [mid (quot (count xs) 2)
                          left (go (subvec xs 0 mid))
                          right (go (subvec xs mid))]
                      {:landed (merge (:landed left) (:landed right))
                       :failed (merge (:failed left) (:failed right))})))))]
      (assoc (go (vec items)) :runs @runs))))

(defonce ^:private default-land-lock (Object.))

(defn- tail-text [s max-lines max-chars]
  (let [joined (str/trim (str/join "\n" (take-last max-lines (str/split-lines (str s)))))]
    (if (> (count joined) max-chars)
      (str "…\n" (subs joined (- (count joined) max-chars)))
      joined)))

(defn- repo-slug [repo]
  (let [real (try (str (fs/real-path repo)) (catch Exception _ (str (fs/normalize repo))))
        md (java.security.MessageDigest/getInstance "SHA-256")]
    (.update md (.getBytes real "UTF-8"))
    (str (fs/file-name real) "-" (subs (format "%064x" (BigInteger. 1 (.digest md))) 0 8))))

(defn- stale-wc-error? [err]
  (str/includes? (str/lower-case (str err)) "stale"))

(defn- train-new!
  "Point TRAIN-WS at REV, recovering via `jj workspace update-stale` if its
  working copy became stale."
  [train-ws rev]
  (let [{:keys [exit err]} (ws/jj-shell train-ws "new" rev)]
    (when-not (zero? exit)
      (if (stale-wc-error? err)
        (do (ws/jj-out train-ws "workspace" "update-stale")
            (ws/jj-out train-ws "new" rev))
        (throw (ex-info (str "jj new " rev ": " (str/trim err)) {:error :jj}))))))

(defn- ensure-train-workspace!
  "Ensure a dedicated jj train workspace exists for REPO under SUPER-DIR/train,
  seeded with warm build caches and recovered from stale working copies."
  [super-dir repo tip]
  (let [slug (repo-slug repo)
        ws-name (str "train-" slug)
        ws-path (str (fs/path super-dir "train" slug))]
    (if (fs/exists? ws-path)
      (train-new! ws-path tip)
      (do
        (fs/create-dirs (fs/parent ws-path))
        (ws/jj-out repo "workspace" "add" "--name" ws-name "-r" tip ws-path)
        (ws/seed-caches! repo ws-path)))
    ws-path))

(defn- run-merge-check!
  "Run Tier 2 CHECK-CMD in TRAIN-WS, respecting varv.heavy slot wrapping unless
  the script is self-slotted or already inside a slot."
  [train-ws check-cmd]
  (let [wrapped (heavy/command check-cmd :dir train-ws :job? true)
        {:keys [exit out err]} (p/shell {:dir train-ws :out :string :err :string :continue true}
                                        "bash" "-c" wrapped)]
    {:ok? (zero? exit)
     :exit exit
     :tail (tail-text (str out "\n" err) 40 3500)}))

(defn- trunk-info [workspace landed onto]
  (let [revs (fn [revset]
               (remove str/blank?
                       (str/split-lines
                        (ws/jj-out workspace "log" "--no-graph" "-r" revset
                                   "-T" "commit_id.short() ++ \" \" ++ description.first_line() ++ \"\\n\""))))
        bookmark (some #(let [r (str "bookmarks(exact:\"" % "\")")] (when (seq (revs r)) [% r])) ["main" "master"])
        [bname brev] bookmark
        placeholder "(empty() & (description(exact:\"\") | description(regex:\"^.T[0-9]+. wip[(]\")))"
        trunk (str "(::default@-" (when brev (str " | ::" brev))
                   (apply str (for [id landed] (str " | ::present(" id ")"))) ")")
        line (str trunk " ~ " placeholder)
        heads (if onto (revs (str "exactly(" onto ", 1)")) (revs (str "heads(" line ")")))
        _ (when (not= 1 (count heads))
            (throw (ex-info (str "the line has " (count heads) " heads, so its tip is unclear: " (str/join "; " heads))
                            {:error :unclear-tip})))
        tip (first (str/split (first heads) #" "))]
    {:bookmark bname :bookmark-rev brev :trunk trunk :tip tip :placeholder placeholder}))

(defn- item-landed
  "Current landed change IDs visible for IT, combining live :landed-fn (if any)
  with any IDs already landed earlier in this drain batch."
  [it batch-landed]
  (let [base (if-let [f (:landed-fn it)] (f) (:landed it))]
    (vec (distinct (concat base batch-landed)))))

(defn- worker-commits
  "Validate Worker workspace and return {:roots :head :empty?}, without moving trunk."
  [{:keys [workspace landed onto thread] :as it} & [batch-landed]]
  (let [{:keys [tip trunk placeholder] :as info} (trunk-info workspace (item-landed it batch-landed) onto)
        revs (fn [revset]
               (remove str/blank?
                       (str/split-lines
                        (ws/jj-out workspace "log" "--no-graph" "-r" revset
                                   "-T" "change_id ++ \" \" ++ description.first_line() ++ \"\\n\""))))
        wip-re "description(regex:\"^.T[0-9]+. wip[(]\")"]
    (when (seq (revs (str "@ & ~empty() & (description(exact:\"\") | " wip-re ")")))
      (throw (ex-info "your working copy has uncommitted changes: commit them with a real description (jj commit -m), or discard them, before super-done!"
                      {:error :in-progress})))
    (let [mine (str "(" tip "..@) ~ " trunk " ~ " placeholder)
          mine-revs (vec (revs mine))]
      (when-let [w (seq (revs (str "(" mine ") & " wip-re)))]
        (throw (ex-info (str "these commits still have the wip placeholder description: " (str/join "; " w))
                        {:error :wip})))
      (when-let [s (seq (revs (str "((" mine ")::) ~ ::@ ~ " placeholder)))]
        (throw (ex-info (str "these commits build on yours but are not under your working copy: " (str/join "; " s)
                             ". Put your working copy on top of them (jj new <id>, or jj edit <id> for the newest), then (super-done!) again.")
                        {:error :off-stack})))
      (if (empty? mine-revs)
        (assoc info :empty? true :mine mine)
        (let [roots (ws/jj-out workspace "log" "--no-graph" "-r" (str "roots(" mine ")") "-T" "change_id ++ \"\\n\"")
              head (ws/jj-out workspace "log" "--no-graph" "-r" (str "heads(" mine ")") "-T" "change_id")]
          (assoc info :empty? false :mine mine :roots (remove str/blank? (str/split-lines roots))
                 :head head :thread thread))))))

(defn- resolve-dup-head
  "Resolve the topological head change_id of scratch duplicate change IDs DUPS
  via jj revset `heads(...)` rather than assuming stderr line order."
  [workspace dups]
  (let [revset (str "heads(" (str/join " | " dups) ")")
        heads (vec (remove str/blank?
                           (str/split-lines
                            (ws/jj-out workspace "--ignore-working-copy" "log" "--no-graph"
                                       "-r" revset "-T" "change_id ++ \"\\n\""))))]
    (when (= 1 (count heads))
      (first heads))))

(defn- certify-subset-once!
  "One certification attempt for SUBSET on current trunk. Always abandons all
  scratch duplicates on conflict, error, or completion. Returns ::trunk-moved
  when trunk changed while MERGE-CHECK ran, otherwise {:ok? ...}."
  [super-dir repo merge-check land-lock batch-landed subset]
  (let [first-it (first subset)
        {:keys [tip]} (trunk-info (:workspace first-it) (item-landed first-it @batch-landed) (:onto first-it))
        train-ws (ensure-train-workspace! super-dir repo tip)
        created-dups (atom [])
        abandon-dups! (fn []
                        (let [dups @created-dups]
                          (when (seq dups)
                            (reset! created-dups [])
                            (try (train-new! train-ws tip) (catch Exception _ nil))
                            (try (apply ws/jj-out repo "--ignore-working-copy" "abandon" dups)
                                 (catch Exception _ nil)))))]
    (try
      ;; Duplicate each Worker's commits sequentially onto cur-tip so failed batches
      ;; never corrupt Worker workspaces or trunk, and ALL created dups are tracked
      ;; for unconditional cleanup in `finally`.
      (let [{:keys [cur-tip conflicts error]}
            (loop [xs subset cur-tip tip]
              (if-let [it (first xs)]
                (let [workspace (:workspace it)
                      {mine :mine wc-empty? :empty?} (worker-commits it @batch-landed)]
                  (if wc-empty?
                    (recur (rest xs) cur-tip)
                    (let [{:keys [exit out err]} (ws/jj-shell workspace "duplicate" mine "--onto" cur-tip)
                          dups (mapv second (re-seq #"(?m)^Duplicated \S+ as (\S+)" (str err)))]
                      (when (seq dups)
                        (swap! created-dups into dups))
                      (cond
                        (not (zero? exit))
                        {:conflicts {:item it :onto cur-tip :revs [(str/trim (str out err))]}}

                        (empty? dups)
                        {:error {:ok? false :exit 1
                                 :tail (str "jj duplicate produced no revisions for " (:id it) ": " (str/trim (str out err)))}}

                        :else
                        (let [conf (ws/jj-out workspace "--ignore-working-copy" "log" "--no-graph"
                                              "-r" (str "(" (str/join " | " dups) ") & conflicts()")
                                              "-T" "change_id ++ \" \" ++ description.first_line() ++ \"\\n\"")]
                          (if-not (str/blank? conf)
                            {:conflicts {:item it :revs (vec (remove str/blank? (str/split-lines conf))) :onto cur-tip}}
                            (if-let [dup-head (resolve-dup-head workspace dups)]
                              (recur (rest xs) dup-head)
                              {:error {:ok? false :exit 1
                                       :tail (str "could not resolve single head for duplicated revisions: " (str/join ", " dups))}})))))))
                {:cur-tip cur-tip}))]
        (cond
          conflicts
          {:ok? false :conflicts conflicts}

          error
          error

          (= cur-tip tip)
          {:ok? true :results (into {} (for [it subset] [(:id it) {:onto tip :landed nil}]))}

          :else
          (do
            ;; Point train workspace at the combined batch tip and run Tier 2 merge-check ONCE.
            (train-new! train-ws cur-tip)
            (let [chk (run-merge-check! train-ws merge-check)]
              ;; Promote the warm cache BEFORE switching train-ws away from cur-tip,
              ;; so untracked/ignored build caches created during merge-check are preserved.
              (when (:ok? chk)
                (ws/save-warm-cache! repo train-ws))
              ;; Clean up all scratch duplicates BEFORE acquiring land-lock and landing.
              (abandon-dups!)
              (if (:ok? chk)
                (locking land-lock
                  (let [cur-landed (item-landed first-it @batch-landed)
                        cur-tip-now (:tip (trunk-info (:workspace first-it) cur-landed (:onto first-it)))]
                    (if (not= cur-tip-now tip)
                      ::trunk-moved
                      (loop [xs subset acc {} extra-landed cur-landed]
                        (if-let [it (first xs)]
                          (let [r (ws/land! {:workspace (:workspace it)
                                             :onto (:onto it)
                                             :thread (:thread it)
                                             :landed extra-landed})]
                            (if (:conflicts r)
                              (recur (rest xs) (assoc acc (:id it) r) extra-landed)
                              (do
                                (when-let [lid (:landed r)]
                                  (swap! batch-landed conj lid))
                                (recur (rest xs) (assoc acc (:id it) r)
                                       (cond-> extra-landed (:landed r) (conj (:landed r)))))))
                          {:ok? true :results acc})))))
                (assoc chk :ok? false))))))
      (finally
        (abandon-dups!)))))

(defn- certify-subset!
  "Rebase SUBSET of ready Worker requests onto trunk inside a train workspace,
  run MERGE-CHECK once on the combined tip, and advance trunk under LAND-LOCK
  only when the check passes and trunk still equals the certified base tip.
  Re-certifies automatically if trunk moved while MERGE-CHECK ran."
  [super-dir repo merge-check land-lock batch-landed subset]
  (let [max-retries 3]
    (loop [attempt 0]
      (let [res (certify-subset-once! super-dir repo merge-check land-lock batch-landed subset)]
        (if (= ::trunk-moved res)
          (if (< attempt max-retries)
            (recur (inc attempt))
            {:ok? false :exit 1 :tail "trunk moved repeatedly while merge-check ran; retry (super-done!)"})
          res)))))

(defonce ^:private repo-trains (atom {}))

(defn- train-for [repo]
  (let [k (repo-slug repo)]
    (or (get @repo-trains k)
        (let [q {:lock (Object.) :pending (atom []) :running? (atom false)}]
          (swap! repo-trains update k #(or % q))
          (get @repo-trains k)))))

(defn- drain!
  "Process all pending items in TRAIN sequentially in batches until empty."
  [train super-dir repo merge-check fallback-land-lock]
  (loop []
    (let [batch (locking (:lock train)
                  (if (seq @(:pending train))
                    (let [b @(:pending train)]
                      (reset! (:pending train) [])
                      b)
                    (do (reset! (:running? train) false) nil)))]
      (when (seq batch)
        (try
          (let [lock (or (some :land-lock batch) fallback-land-lock default-land-lock)
                batch-landed (atom [])
                {:keys [landed failed]}
                (run-batch! batch #(try
                                     (certify-subset! super-dir repo merge-check lock batch-landed %)
                                     (catch Throwable e
                                       {:ok? false :exit 1 :tail (or (ex-message e) (str e))})))]
            (doseq [{:keys [id reply]} batch]
              (cond
                (contains? landed id)
                (deliver reply {:ok (get landed id)})

                (contains? failed id)
                (let [f (get failed id)]
                  (if-let [c (:conflicts f)]
                    (deliver reply {:ok {:onto (:onto c) :conflicts (:revs c)
                                         :todo (str "Merge train rebase onto " (:onto c) " left conflicts in "
                                                    (str/join "; " (:revs c)) ". Resolve conflicts and call (super-done!) again.")}})
                    (deliver reply {:error :merge-check-failed
                                    :message (str "Tier 2 merge-check (`" merge-check "`) failed with exit " (:exit f)
                                                  ". Fix the failure and call (super-done!) again.\n" (:tail f))
                                    :exit (:exit f) :tail (:tail f)})))

                :else
                (deliver reply {:error :merge-check-failed :message "merge train dropped item"}))))
          (catch Throwable e
            (doseq [{:keys [reply]} batch]
              (when-not (realized? reply)
                (deliver reply {:error :merge-check-failed :message (str "merge train error: " (ex-message e))})))))
        (recur)))))

(defn enqueue-and-land!
  "Enqueue a Worker landing onto REPO's Merge Train, coalescing concurrent
  arrivals into a single Tier 2 MERGE-CHECK run (with automatic bisection on
  failure). Blocks the calling `finish*` request until its batch certifies."
  [{:keys [super-dir repo workspace landed landed-fn onto thread merge-check land-lock coalesce-ms]
    :or {coalesce-ms 250}}]
  ;; Fast-fail uncommitted/wip/off-stack errors before touching the train queue.
  (let [info (worker-commits {:workspace workspace :landed landed :landed-fn landed-fn :onto onto :thread thread})]
    (if (:empty? info)
      {:onto (:tip info) :landed nil}
      (let [train (train-for repo)
            reply (promise)
            item {:id (str (random-uuid)) :workspace workspace :landed landed :landed-fn landed-fn
                  :onto onto :thread thread :land-lock land-lock :reply reply}
            start-drainer? (locking (:lock train)
                             (swap! (:pending train) conj item)
                             (when-not @(:running? train)
                               (reset! (:running? train) true)
                               true))]
        (when start-drainer?
          ;; Brief coalesce window so simultaneous finishers share one Tier 2 run.
          (when (pos? coalesce-ms) (Thread/sleep coalesce-ms))
          (future (drain! train super-dir repo merge-check (or land-lock default-land-lock))))
        (let [res @reply]
          (if (:error res)
            (throw (ex-info (:message res) (dissoc res :message)))
            (:ok res)))))))
