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

(defn- jj-out [dir & args]
  (let [{:keys [exit out err]} (apply p/shell {:dir dir :out :string :err :string :continue true} "jj" args)]
    (if (zero? exit) (str/trim out) (throw (ex-info (str "jj " (str/join " " args) ": " (str/trim err)) {:error :jj})))))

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

(defn- ensure-train-workspace!
  "Ensure a dedicated jj train workspace exists for REPO under SUPER-DIR/train,
  seeded with warm build caches."
  [super-dir repo tip]
  (let [slug (repo-slug repo)
        ws-name (str "train-" slug)
        ws-path (str (fs/path super-dir "train" slug))]
    (if (fs/exists? ws-path)
      (jj-out ws-path "new" tip)
      (do
        (fs/create-dirs (fs/parent ws-path))
        (jj-out repo "workspace" "add" "--name" ws-name "-r" tip ws-path)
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
                        (jj-out workspace "log" "--no-graph" "-r" revset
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

(defn- worker-commits
  "Validate Worker workspace and return {:roots :head :empty?}, without moving trunk."
  [{:keys [workspace landed onto thread]}]
  (let [{:keys [tip trunk placeholder] :as info} (trunk-info workspace landed onto)
        revs (fn [revset]
               (remove str/blank?
                       (str/split-lines
                        (jj-out workspace "log" "--no-graph" "-r" revset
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
        (throw (ex-info (str "these commits build on yours but are not under your working copy: " (str/join "; " s))
                        {:error :off-stack})))
      (if (empty? mine-revs)
        (assoc info :empty? true :mine mine)
        (let [roots (jj-out workspace "log" "--no-graph" "-r" (str "roots(" mine ")") "-T" "change_id ++ \"\\n\"")
              head (jj-out workspace "log" "--no-graph" "-r" (str "heads(" mine ")") "-T" "change_id")]
          (assoc info :empty? false :mine mine :roots (remove str/blank? (str/split-lines roots))
                 :head head :thread thread))))))

(defn- certify-subset!
  "Rebase SUBSET of ready Worker requests onto trunk inside a train workspace,
  run MERGE-CHECK once on the combined tip, and advance the trunk bookmark only
  when the check passes. On failure, trunk is untouched."
  [super-dir repo merge-check subset]
  (let [first-it (first subset)
        {:keys [bookmark tip]} (trunk-info (:workspace first-it) (:landed first-it) (:onto first-it))
        train-ws (ensure-train-workspace! super-dir repo tip)
        ;; Rebase each Worker's commits sequentially on top of cur-tip in a scratch duplicate
        ;; so failed batches never corrupt Worker workspaces or trunk.
        {:keys [cur-tip mapping conflicts]}
        (loop [xs subset cur-tip tip mapping {}]
          (if-let [it (first xs)]
            (let [workspace (:workspace it)
                  {:keys [mine head empty?]} (worker-commits it)]
              (if empty?
                (recur (rest xs) cur-tip (assoc mapping (:id it) {:onto tip :landed nil}))
                (do
                  ;; Duplicate the Worker's commit range onto cur-tip so the Worker's own
                  ;; workspace stays intact if the batch fails or bisects.
                  (let [{:keys [exit out err]} (p/shell {:dir workspace :out :string :err :string :continue true}
                                                        "jj" "duplicate" mine "--onto" cur-tip)]
                    (if-not (zero? exit)
                      {:conflicts {:item it :onto cur-tip :revs [(str/trim (str out err))]}}
                      (let [dups (mapv second (re-seq #"(?m)^Duplicated \S+ as (\S+)" err))
                            dup-head (last dups)
                            conf (when (seq dups)
                                   (jj-out workspace "--ignore-working-copy" "log" "--no-graph"
                                           "-r" (str "(" (str/join " | " dups) ") & conflicts()")
                                           "-T" "change_id ++ \" \" ++ description.first_line() ++ \"\\n\""))]
                        (if (not (str/blank? conf))
                          (do
                            (when (seq dups)
                              (try (apply jj-out workspace "--ignore-working-copy" "abandon" dups) (catch Exception _ nil)))
                            {:conflicts {:item it :revs (vec (remove str/blank? (str/split-lines conf))) :onto cur-tip}})
                          (recur (rest xs) dup-head (assoc mapping (:id it) {:onto tip :dups dups :dup-head dup-head :head head})))))))))
            {:cur-tip cur-tip :mapping mapping}))]
    (cond
      conflicts
      {:ok? false :conflicts conflicts}

      (= cur-tip tip)
      {:ok? true :results (into {} (for [it subset] [(:id it) {:onto tip :landed nil}]))}

      :else
      (do
        ;; Point train workspace at the combined batch tip and run Tier 2 merge-check ONCE.
        (jj-out train-ws "new" cur-tip)
        (let [chk (run-merge-check! train-ws merge-check)]
          ;; Promote the warm cache BEFORE switching train-ws away from cur-tip,
          ;; so untracked/ignored build caches created during merge-check are preserved.
          (when (:ok? chk)
            (ws/save-warm-cache! repo train-ws))
          ;; Clean up scratch duplicates regardless; on pass we land the real Worker commits cleanly.
          (let [all-dups (vec (mapcat :dups (vals mapping)))]
            (when (seq all-dups)
              (try (jj-out train-ws "new" tip)
                   (apply jj-out repo "--ignore-working-copy" "abandon" all-dups)
                   (catch Exception _ nil))))
          (if (:ok? chk)
            (do
              ;; Land each Worker's real commits onto trunk in order via workspace/land!.
              (let [results
                    (loop [xs subset acc {} extra-landed (vec (:landed first-it))]
                      (if-let [it (first xs)]
                        (let [r (ws/land! {:workspace (:workspace it)
                                           :onto (:onto it)
                                           :thread (:thread it)
                                           :landed extra-landed})]
                          (if (:conflicts r)
                            ;; Rare race: return conflict to this Worker.
                            (recur (rest xs) (assoc acc (:id it) r) extra-landed)
                            (recur (rest xs) (assoc acc (:id it) r)
                                   (cond-> extra-landed (:landed r) (conj (:landed r))))))
                        acc))]
                {:ok? true :results results}))
            (assoc chk :ok? false)))))))

(defonce ^:private repo-trains (atom {}))

(defn- train-for [repo]
  (let [k (repo-slug repo)]
    (or (get @repo-trains k)
        (let [q {:lock (Object.) :pending (atom []) :running? (atom false)}]
          (swap! repo-trains update k #(or % q))
          (get @repo-trains k)))))

(defn- drain!
  "Process all pending items in TRAIN sequentially in batches until empty."
  [train super-dir repo merge-check]
  (loop []
    (let [batch (locking (:lock train)
                  (if (seq @(:pending train))
                    (let [b @(:pending train)]
                      (reset! (:pending train) [])
                      b)
                    (do (reset! (:running? train) false) nil)))]
      (when (seq batch)
        (try
          (let [{:keys [landed failed]}
                (run-batch! batch #(try
                                     (certify-subset! super-dir repo merge-check %)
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
  [{:keys [super-dir repo workspace landed onto thread merge-check coalesce-ms]
    :or {coalesce-ms 250}}]
  ;; Fast-fail uncommitted/wip/off-stack errors before touching the train queue.
  (let [info (worker-commits {:workspace workspace :landed landed :onto onto :thread thread})]
    (if (:empty? info)
      {:onto (:tip info) :landed nil}
      (let [train (train-for repo)
            reply (promise)
            item {:id (str (random-uuid)) :workspace workspace :landed landed :onto onto :thread thread :reply reply}
            start-drainer? (locking (:lock train)
                             (swap! (:pending train) conj item)
                             (when-not @(:running? train)
                               (reset! (:running? train) true)
                               true))]
        (when start-drainer?
          ;; Brief coalesce window so simultaneous finishers share one Tier 2 run.
          (when (pos? coalesce-ms) (Thread/sleep coalesce-ms))
          (future (drain! train super-dir repo merge-check)))
        (let [res @reply]
          (if (:error res)
            (throw (ex-info (:message res) (dissoc res :message)))
            (:ok res)))))))
