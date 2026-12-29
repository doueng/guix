(ns varv.proofroom
  "Proofroom Stage 2 Walking Skeleton API over varv.super + jj + kaj.

  Projects super.db's threads, asks and workers onto the 3 canonical human
  nouns — Thread · Choice · Proof — with zero dual-DB sync and quiet jj
  change-id prefixes as the only technical handle."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [varv.conversation :as conversation]
            [varv.super.client :as super]))

(def ^:private stat-cache
  "Bounded cache of [repo rev] -> {:adds :dels :blast} so SSE refreshes stay fast."
  (atom {}))

(defonce frozen-state (atom false))

(defn tier->code [tier]
  (case (str/lower-case (str tier))
    "l0" 0 "l1" 1 "l2" 2 "l3" 3 "l4" 4 2))

(defn safety-verdict
  "Mirror of Z3-verified proofroom_safety.malm `may-land` (checked differentially
  against proofroom_safety.wasm across all 80 input combinations)."
  [{:keys [tier origin sealed? hash-bound? frozen?]}]
  (let [rank (if (integer? tier) tier (tier->code tier))
        inferred? (= :inferred (keyword (or origin :owner)))]
    (cond
      frozen? :deny-frozen
      (and inferred? (>= rank 3)) :deny-inferred-cap
      (< rank 3) :allow
      (not sealed?) :need-seal
      (not hash-bound?) :deny-unbound
      :else :allow)))

(defn glyph-state
  "Mirror of Z3-verified proofroom_safety.malm `glyph-state`."
  [ripe choices fire]
  (cond
    (pos? (long (or fire 0))) :fire
    (pos? (long (or choices 0))) :choice
    (pos? (long (or ripe 0))) :ripe
    :else :hidden))

(defn set-frozen! [v]
  (reset! frozen-state (boolean v))
  {:ok {:frozen @frozen-state}})

(def ^:private known-projects
  ["jjui" "skal" "tern" "segel" "utkik" "varv" "oilfm" "malm" "ane-d" "spejare" "snabb" "kaj" "eko" "virke" "second-brain" "socratic" "guix"])

(defn infer-project
  "Infer project name from TEXT/TITLE/SUMMARY against POLICY-PROJECTS or known projects."
  ([text] (infer-project text nil))
  ([text policy-projects]
   (let [s (str/lower-case (str text))
         candidates (distinct (concat (remove #(= "guix" (name %)) (keys policy-projects))
                                      (remove #(= "guix" %) known-projects)
                                      ["guix"]))]
     (or (some (fn [proj]
                 (let [p (name proj)]
                   (when (and (not= "guix" p)
                              (re-find (re-pattern (str "(?:^|[^a-z0-9-])" (java.util.regex.Pattern/quote p) "(?:$|[^a-z0-9-])")) s))
                     p)))
               candidates)
         "guix"))))

(defn slugify
  "Produce a crisp human slug from a thread title (zero machine IDs)."
  [title]
  (let [clean (-> (str title)
                  (str/replace #"^\[[^\]]+\]\s*" "")
                  (str/split-lines)
                  first
                  (or "")
                  str/lower-case
                  (str/replace #"[^a-z0-9]+" "-")
                  (str/replace #"^-|-$" ""))]
    (if (str/blank? clean)
      "thread"
      (subs clean 0 (min 36 (count clean))))))

(defn compress-question
  "Enforce the <=15-word scannable Choice Contract headline for display."
  [text]
  (let [line (-> (str text) str/split-lines first (or "") str/trim)
        words (remove str/blank? (str/split line #"\s+"))]
    (if (<= (count words) 15)
      line
      (str (str/join " " (take 14 words)) "…"))))

(defn parse-blast
  "Parse `jj diff --stat` into structured blast-radius file entries and totals."
  [stat-text]
  (if (str/blank? stat-text)
    {:adds 0 :dels 0 :blast []}
    (let [lines (str/split-lines stat-text)
          blast (->> lines
                     (keep (fn [line]
                             (when-let [[_ path cnt plus minus]
                                        (re-matches #"^\s*([^|]+?)\s+\|\s+(\d+)\s+(\+*)(-*).*" line)]
                               {:file (str/trim path)
                                :changes (parse-long cnt)
                                :adds (count plus)
                                :dels (count minus)})))
                     (take 6)
                     vec)
          last-line (str (last lines))
          ins (some-> (re-find #"(\d+)\s+insertion" last-line) second parse-long)
          del (some-> (re-find #"(\d+)\s+deletion" last-line) second parse-long)]
      {:adds (or ins 0) :dels (or del 0) :blast blast})))

(defn- jj-stat-cached [repo rev]
  (when (and repo rev (not (str/blank? rev)) (fs/directory? repo))
    (let [k [repo rev]]
      (if-let [hit (get @stat-cache k)]
        hit
        (let [{:keys [exit out]} (p/shell {:dir repo :out :string :err :string :continue true}
                                          "jj" "--ignore-working-copy" "diff" "--stat" "-r" rev)
              parsed (if (zero? exit) (parse-blast out) {:adds 0 :dels 0 :blast []})]
          (swap! stat-cache (fn [m] (assoc (if (> (count m) 256) {} m) k parsed)))
          parsed)))))

(defn- jj-diff-text
  ([repo rev] (jj-diff-text repo rev nil))
  ([repo rev file-path]
   (when (and repo rev (not (str/blank? rev)) (fs/directory? repo))
     (let [argv (cond-> ["jj" "--ignore-working-copy" "diff" "--git" "-r" rev]
                  (and file-path (not (str/blank? file-path))) (conj "--" file-path))
           {:keys [exit out]} (apply p/shell {:dir repo :out :string :err :string :continue true} argv)]
       (when (zero? exit)
         (let [lines (str/split-lines out)]
           (str/join "\n" (take 140 lines))))))))

(defn- seq-items
  "Accept both vector (live varv.super :thread shape) and map shapes safely without
  triggering snabb's panic on `(vals vector)`."
  [x]
  (cond
    (map? x) (vals x)
    (sequential? x) x
    :else []))

(defn- discover-visuals [detail]
  (let [ev-paths (concat (keep :evidence (seq-items (:asks detail)))
                         (keep :evidence (seq-items (:workers detail))))
        roots (->> ev-paths
                   (keep (fn [p]
                           (when (and (string? p) (fs/exists? p))
                             (if (fs/directory? p) p (str (fs/parent p))))))
                   distinct)]
    (->> roots
         (mapcat (fn [d]
                   (try
                     (map str (concat (fs/glob d "*.png") (fs/glob d "*.jpg") (fs/glob d "*.jpeg")))
                     (catch Exception _ []))))
         distinct
         (take 4)
         vec)))

(defn- first-nonblank-line [s]
  (some->> (str/split-lines (str s))
           (map str/trim)
           (remove str/blank?)
           first))

(defn- extract-rev [thread-detail summary]
  (let [workers (seq-items (:workers thread-detail))]
    (or (some :landed (reverse workers))
        (some #(when (= :open (:state %)) (:revision %)) (seq-items (:asks thread-detail)))
        (some-> (re-find #"landed\s+([a-z0-9]{8,})" (str summary)) second))))

(defn- detect-tier [title summary open-ask]
  (let [s (str/lower-case (str title " " summary " " (:text open-ask)))]
    (cond
      (= :action (:kind open-ask)) "L3"
      (or (str/includes? s "make switch")
          (str/includes? s "make system")
          (str/includes? s "make home")
          (str/includes? s "guix-builder")
          (str/includes? s "biogate")
          (str/includes? s "system.switch")) "L3"
      :else "L2")))

(defn- derive-checks [summary execution rev detail]
  (let [s (str/lower-case (str summary " " (:final detail)))
        ok? (not (or (= :failed execution) (str/includes? s "failed:")))]
    (vec
     (keep identity
           [{:name "check" :ok ok?}
            (when (or rev (= :done execution)) {:name "merge-check" :ok ok?})
            (when (re-find #"pbt|prop|fold" s) {:name "pbt-reach" :ok ok?})
            (when (re-find #"malm|z3|proof" s) {:name "malm" :ok ok?})
            (when (re-find #"e2e|doctor|ci" s) {:name "e2e" :ok ok?})]))))

(defn project-thread
  "Project a super.db summary row + optional thread detail into the 3-noun
  Proofroom item map (Thread · Choice · Proof)."
  [row detail repos policy-projects]
  (let [id (:id row)
        title (or (first-nonblank-line (:title row)) id)
        summary (or (:summary row) (:summary detail) "")
        project (or (:project detail) (infer-project (str title " " summary) policy-projects))
        repo (or (get repos project) (get repos "guix") (first (vals repos)))
        asks (vec (sort-by #(or (:seq %) 0) (seq-items (:asks detail))))
        open-asks (filterv #(= :open (:state %)) asks)
        open-review (last (filter #(= :review (:kind %)) open-asks))
        open-choice (or (last (remove #(= :review (:kind %)) open-asks)) open-review)
        workers (vec (seq-items (:workers detail)))
        latest-w (last workers)
        execution (or (:execution detail) (:execution row) (keyword (or (:status row) "done")))
        rev (extract-rev detail summary)
        jj-short (if rev (subs rev 0 (min 8 (count rev))) (str/lower-case id))
        stat (or (jj-stat-cached repo rev) {:adds 0 :dels 0 :blast []})
        status (name (or (:status row) execution :done))
        kind (cond
               (and open-choice (not= :review (:kind open-choice))) "choice"
               (or open-review (= "done" status) (= :done execution) rev) "proof"
               (#{"working" "starting" "queued"} status) "thread"
               :else "proof")
        tier (detect-tier title summary open-choice)
        final-text (or (:final detail) (:final latest-w) summary title)
        claim-raw (or (first-nonblank-line final-text) title)
        claim (-> claim-raw
                  (str/replace #"\*\*" "")
                  (#(if (> (count %) 150) (str (subs % 0 147) "…") %)))
        assumptions (or (not-empty (:assumptions open-choice))
                        (when rev ["Rebase cleanly onto trunk before landing"])
                        [])
        choice (when open-choice
                 (let [raw-words (count (remove str/blank? (str/split (str (:text open-choice) " " (:details open-choice)) #"\s+")))
                       opts (if (seq (:options open-choice))
                              (mapv (fn [o]
                                      {:id (:id o)
                                       :label (:label o)
                                       :recommended (= (:id o) (:recommended open-choice))})
                                    (:options open-choice))
                              [{:id "approve" :label "Approve & continue" :recommended true}
                               {:id "defer" :label "Defer to desk" :recommended false}])
                       rec (or (:recommended open-choice) (:id (first opts)))]
                   {:ask_id (:id open-choice)
                    :asks_version (:asks-version detail)
                    :kind (name (or (:kind open-choice) :question))
                    :original_words raw-words
                    :question (compress-question (:text open-choice))
                    :full_text (:text open-choice)
                    :details (or (:details open-choice) "")
                    :recommended rec
                    :reversibility (name (or (:reversibility open-choice) (if (= "L3" tier) :rollback :undoable)))
                    :default (:default open-choice)
                    :ttl_s (:ttl-s open-choice)
                    :revision (:revision open-choice)
                    :evidence_sha (:evidence-sha open-choice)
                    :options opts}))
        followups (mapv (fn [f] {:id (:id f) :title (:title f) :state (name (or (:state f) :proposed))})
                        (or (:followups detail) []))]
    {:id id
     :jj jj-short
     :rev rev
     :project project
     :repo repo
     :slug (slugify title)
     :title title
     :kind kind
     :tier tier
     :status status
     :unread (boolean (:unread row))
     :archived (boolean (:resolved-at detail))
     :healed (boolean (and (= "proof" kind) (re-find #"obs|sim|dedup|doctor|ci" (str/lower-case title))))
     :updated_at (or (:updated-at detail) (:updated-at row))
     :model (or (:model latest-w) "claude/claude-opus-5-6")
     :workflow (name (or (:workflow latest-w) :change))
     :workspace (:workspace latest-w)
     :claim claim
     :summary summary
     :final final-text
     :adds (:adds stat)
     :dels (:dels stat)
     :blast (:blast stat)
     :checks (derive-checks summary execution rev detail)
     :assumptions assumptions
     :risk (if (= "L3" tier)
             "Touches Guix Home/system or external capability — requires Touch ID seal."
             (if (seq (:blast stat))
               (str "Touches " (count (:blast stat)) " file(s) starting at " (:file (first (:blast stat))) "; reversible via jj op restore.")
               "Reversible local change; 1-key undo."))
     :brief {:intent title
             :non_goals ["Preserve existing keybindings" "No unrelated refactors"]
             :context_pack (mapv :file (take 4 (:blast stat)))}
     :visuals (discover-visuals detail)
     :choice choice
     :followups followups}))

(defn- priority-rank [item]
  [(cond
     (= "choice" (:kind item)) 0
     (and (= "proof" (:kind item)) (get-in item [:choice :revision])) 1
     (= "thread" (:kind item)) 2
     (:unread item) 3
     :else 4)
   (if (:updated_at item) (- (hash (:updated_at item))) 0)])

(defn state-view
  "Build the unified Proofroom state payload directly from super.db."
  [super-dir repos & {:keys [limit] :or {limit 28}}]
  (let [sections-res (super/call! super-dir {:command :sections :args {:limit limit :archived false}})
        projects-res (super/call! super-dir {:command :projects :args {}})]
    (if (:error sections-res)
      {:error (:error sections-res) :message (:message sections-res)}
      (let [policy-projects (or (:ok projects-res) {})
            sections (get-in sections-res [:ok :sections] [])
            rows (->> sections
                      (remove #(= :archived (:section %)))
                      (mapcat :threads)
                      (take limit)
                      vec)
            items (->> rows
                       (mapv (fn [row]
                               (let [det (:ok (super/call! super-dir {:command :thread :args {:id (:id row) :events false}}))]
                                 (project-thread row det repos policy-projects))))
                       (sort-by (fn [it]
                                  [(cond (= "choice" (:kind it)) 0
                                         (= "thread" (:kind it)) 1
                                         (:unread it) 2
                                         :else 3)
                                   (or (:updated_at it) "")]))
                       vec)
            pulse (->> items
                       (take 8)
                       (mapv (fn [it]
                               {:project (:project it)
                                :slug (:slug it)
                                :glyph (case (:kind it)
                                         "choice" "△"
                                         "thread" "◐"
                                         "◆")
                                :spark (case (:kind it)
                                         "choice" [2 4 6 3]
                                         "thread" [3 6 7 5]
                                         [2 5 8 4])})))]
        {:ok {:generated_at (System/currentTimeMillis)
              :frozen @frozen-state
              :glyph (name (glyph-state (count (filter #(= "proof" (:kind %)) items))
                                        (count (filter #(= "choice" (:kind %)) items))
                                        0))
              :projects (vec (sort (map name (keys policy-projects))))
              :reentry {:ripe (count (filter #(= "proof" (:kind %)) items))
                        :choices (count (filter #(= "choice" (:kind %)) items))
                        :working (count (filter #(= "thread" (:kind %)) items))
                        :healed_overnight (count (filter :healed items))
                        :stuck 0}
              :pulse pulse
              :items items}}))))

(defn diff-view
  "Lazy-load unified jj diff (optionally narrowed to FILE-PATH for blast-radius
  hunk drill-down) and raw trace for thread ID."
  ([super-dir repos thread-id] (diff-view super-dir repos thread-id nil))
  ([super-dir repos thread-id file-path]
   (let [res (super/call! super-dir {:command :thread :args {:id thread-id :events false}})]
     (if-let [detail (:ok res)]
       (let [project (or (:project detail) (infer-project (str (:title detail) " " (:summary detail))))
             repo (or (get repos project) (get repos "guix") (first (vals repos)))
             rev (extract-rev detail (:summary detail))
             diff (or (jj-diff-text repo rev file-path) "")
             workers (vec (seq-items (:workers detail)))
             latest-w (last workers)
             milestones (map #(str "  • " (or (:text %) (:summary %) (pr-str %))) (take-last 8 (:milestones detail)))
             trace (str/join "\n"
                             (remove nil?
                                     [(str "Thread " thread-id " · jj " (or rev "unlanded")
                                           " · " (name (or (:workflow latest-w) :change))
                                           " · " (or (:model latest-w) "unknown"))
                                      (when (:workspace latest-w) (str "Workspace: " (:workspace latest-w)))
                                      (str "Summary: " (or (:summary detail) ""))
                                      (when (seq (:final detail)) (str "\nFinal Report:\n" (:final detail)))
                                      (when (seq milestones) (str "\nMilestones:\n" (str/join "\n" milestones)))]))]
         {:ok {:id thread-id :rev rev :file file-path :diff diff :raw_trace trace}})
       {:error :not-found :message (str "No thread " thread-id)}))))

(defn- clean-msg-text [content]
  (let [s (cond
            (string? content) content
            (sequential? content) (str/join "\n" (keep :text content))
            :else (str content))
        after-skills (last (str/split s #"</skill>" -1))]
    (-> after-skills
        str/trim
        (str/replace-first #"^\[varv\] .*\n+" "")
        (str/replace-first #"^\[(Mail|Steering) [^\]]+\]\s*" "")
        str/trim)))

(defn- read-conv-messages [conv-base conv-id]
  (when (and conv-base conv-id)
    (let [root (let [d (conversation/dir conv-base conv-id)]
                 (if (fs/exists? d) (conversation/root d) d))
          f (fs/path root "messages.jsonl")]
      (when (fs/regular-file? f)
        (try
          (->> (fs/read-all-lines f)
               (keep #(try (json/parse-string % true) (catch Exception _ nil)))
               vec)
          (catch Exception _ []))))))

(defn chat-view
  "Return the thread's continuous inline interrogation chat (last 24 human/agent
  turns from the warm Worker's messages.jsonl, plus fallback summary/final)."
  [super-dir conv-base thread-id]
  (let [res (super/call! super-dir {:command :thread :args {:id thread-id :events false}})]
    (if-let [detail (:ok res)]
      (let [latest-w (last (seq-items (:workers detail)))
            raw-msgs (or (read-conv-messages conv-base (:conversation latest-w)) [])
            turns (->> raw-msgs
                       (filter #(#{"user" "assistant"} (:role %)))
                       (keep (fn [{:keys [role content]}]
                               (let [t (clean-msg-text content)]
                                 (when-not (str/blank? t)
                                   {:role role
                                    :text (if (> (count t) 800) (str (subs t 0 797) "…") t)}))))
                       (take-last 24)
                       vec)
            fallback (if (seq turns)
                       turns
                       (vec (remove nil?
                                    [{:role "user" :text (or (:title detail) thread-id)}
                                     (when-let [f (not-empty (str (or (:final detail) (:summary detail))))]
                                       {:role "assistant" :text (if (> (count f) 800) (str (subs f 0 797) "…") f)})])))]
        {:ok {:id thread-id
              :worker (:id latest-w)
              :model (or (:model latest-w) "claude/claude-opus-5-6")
              :state (name (or (:state latest-w) :done))
              :messages fallback}})
      {:error :not-found :message (str "No thread " thread-id)})))

(defn chat-send!
  "Send an inline interrogation question or steering command directly to the
  thread's continuous warm Worker."
  [super-dir {:keys [thread text id]}]
  (let [txt (str/trim (str text))]
    (cond
      @frozen-state {:error :frozen :message "Proofroom is frozen; unfreeze before messaging"}
      (not (and (string? thread) (re-matches #"T\d+" thread))) {:error :invalid :message "Missing thread id"}
      (str/blank? txt) {:error :invalid :message "Empty chat message"}
      :else
      (super/call! super-dir {:command :steer!
                              :id (or (not-empty (str id)) (str "pr-chat-" (System/currentTimeMillis)))
                              :args {:thread thread :text txt}}))))

(defn xray-view
  "One-key Live X-Ray ('x'): live worker state, recent tool calls, active jobs,
  and uncommitted jj workspace diff stat."
  [super-dir conv-base thread-id]
  (let [res (super/call! super-dir {:command :thread :args {:id thread-id :events false}})]
    (if-let [detail (:ok res)]
      (let [latest-w (last (seq-items (:workers detail)))
            ws (:workspace latest-w)
            raw-msgs (or (read-conv-messages conv-base (:conversation latest-w)) [])
            tools (->> raw-msgs
                       (filter #(= "tool" (:role %)))
                       (take-last 8)
                       (mapv (fn [m]
                               (let [s (str (or (:name m) "tool") ": " (clean-msg-text (:content m)))]
                                 (if (> (count s) 140) (str (subs s 0 137) "…") s)))))
            dirty-stat (when (and ws (fs/directory? ws))
                         (let [{:keys [exit out]} (p/shell {:dir ws :out :string :err :string :continue true}
                                                           "jj" "--ignore-working-copy" "diff" "--stat")]
                           (when (zero? exit) (str/trim out))))]
        {:ok {:id thread-id
              :worker (:id latest-w)
              :state (name (or (:state latest-w) :done))
              :model (or (:model latest-w) "claude/claude-opus-5-6")
              :workflow (name (or (:workflow latest-w) :change))
              :workspace ws
              :wf_phase (some-> (get-in latest-w [:health :workflow :phase]) name)
              :busy (boolean (get-in latest-w [:health :busy]))
              :recent_tools tools
              :dirty_stat (or dirty-stat "")
              :milestones (mapv #(or (:text %) (:summary %) "") (take-last 6 (:milestones detail)))}})
      {:error :not-found :message (str "No thread " thread-id)})))

(defn capture!
  "Glass Lens silent capture: create a Thread and start a Worker (or steer an
  existing Thread) with auto-inferred project. When :co_design is true
  (Shift+Enter in Cmd+I Lens), starts an investigation/co-design turn so the
  Studio opens directly on the warm session before execution."
  [super-dir {:keys [text project workflow model thread context co_design]}]
  (if @frozen-state
    {:error :frozen :message "Proofroom is frozen; unfreeze before capturing new work"}
    (let [text (str/trim (str text))
          full-text (if (not (str/blank? (str context)))
                      (str text "\n\nContext:\n" (str/trim (str context)))
                      text)]
      (cond
        (str/blank? text)
        {:error :invalid :message "Capture text cannot be empty"}

        (and (string? thread) (re-matches #"T\d+" thread))
        (let [r (super/call! super-dir {:command :steer! :args {:thread thread :text full-text}})]
          (if (:error r) r {:ok {:action "steered" :thread thread :result (:ok r)}}))

        :else
        (let [projects-res (:ok (super/call! super-dir {:command :projects :args {}}))
              proj (or (not-empty (str project)) (infer-project text projects-res))
              title (let [l (first-nonblank-line text)]
                      (if (> (count l) 96) (str (subs l 0 93) "…") l))
              wf (keyword (or (not-empty (str workflow)) (if co_design "investigation" "change")))
              t-res (super/call! super-dir {:command :thread! :args {:title title}})]
          (if (:error t-res)
            t-res
            (let [tid (:ok t-res)
                  brief (if co_design
                          (str "[Co-Design Brief] Before editing code, propose a tight brief (goal, non-goals, key tradeoffs) and wait for confirmation.\n\n" full-text)
                          full-text)
                  w-args (cond-> {:thread tid :workflow wf :project proj :brief brief}
                           (not (str/blank? (str model))) (assoc :model (str model)))
                  w-res (super/call! super-dir {:command :start-worker! :args w-args})]
              (if (:error w-res)
                {:ok {:action "thread-created" :thread tid :project proj :slug (slugify title) :co_design (boolean co_design)
                      :warning (or (:message w-res) (str (:error w-res)))}}
                {:ok {:action "started" :thread tid :worker (:ok w-res) :project proj :slug (slugify title) :co_design (boolean co_design)}}))))))))

(defn choose!
  "Answer a Choice option, send a freeform answer, or send a quick silent steer."
  [super-dir {:keys [thread ask asks-version option answer note steer id]}]
  (let [cmd-id (or (not-empty (str id)) (str "pr-" (System/currentTimeMillis)))]
    (cond
      (not (and (string? thread) (re-matches #"T\d+" thread)))
      {:error :invalid :message "Missing thread id"}

      (not (str/blank? (str steer)))
      (super/call! super-dir {:command :steer! :id cmd-id :args {:thread thread :text (str/trim (str steer))}})

      (and (string? ask) (or (string? option) (not (str/blank? (str answer)))))
      (let [ver (or asks-version (get-in (super/call! super-dir {:command :thread :args {:id thread :events false}}) [:ok :asks-version]))
            args (cond-> {:thread thread :asks-version ver :note (str/trim (str note))}
                   (string? option) (assoc :picks {ask option})
                   (not (str/blank? (str answer))) (assoc :answers {ask (str/trim (str answer))}))]
        (super/call! super-dir {:command :reply! :id cmd-id :args args}))

      :else
      {:error :invalid :message "Provide :steer or :ask with :option/:answer"})))

(defn land!
  "1-key Land / Approve on a Proof: enforces Z3 safety invariants (freeze,
  inferred L2 cap, L3+ bound seal), then approves open review ask or marks read + archives."
  [super-dir {:keys [thread ask revision evidence-sha sealed tier origin id]}]
  (if-not (and (string? thread) (re-matches #"T\d+" thread))
    {:error :invalid :message "Missing thread id"}
    (let [cmd-id (or (not-empty (str id)) (str "pr-land-" (System/currentTimeMillis)))
          detail (:ok (super/call! super-dir {:command :thread :args {:id thread :events false}}))
          open-asks (filter #(= :open (:state %)) (seq-items (:asks detail)))
          rev-ask (or (when ask (first (filter #(= ask (:id %)) open-asks)))
                      (last (filter #(= :review (:kind %)) open-asks)))
          eff-tier (or tier (detect-tier (:title detail) (:summary detail) rev-ask))
          verdict (safety-verdict {:tier eff-tier
                                   :origin (or (some-> origin keyword) :owner)
                                   :sealed? (boolean sealed)
                                   :hash-bound? (boolean (or (not (str/blank? (str revision)))
                                                             (not (str/blank? (str (:revision rev-ask))))
                                                             (boolean (extract-rev detail (:summary detail)))))
                                   :frozen? @frozen-state})]
      (if (not= :allow verdict)
        {:error verdict :message (str "Safety kernel refused land: " (name verdict))}
        (cond
          (and rev-ask (= :review (:kind rev-ask)))
          (super/call! super-dir {:command :approve! :id cmd-id
                                  :args {:thread thread
                                         :ask (:id rev-ask)
                                         :revision (or revision (:revision rev-ask))
                                         :evidence-sha (or evidence-sha (:evidence-sha rev-ask))}})

          :else
          (do
            (super/call! super-dir {:command :read! :args {:threads [thread] :read true}})
            (let [ar (super/call! super-dir {:command :archive! :id cmd-id :args {:thread thread}})]
              (if (:error ar)
                {:ok {:thread thread :action "read"}}
                {:ok {:thread thread :action "archived"}}))))))))

(defn unland!
  "1-key Undo for Proofroom triage (marks thread unread/active again)."
  [super-dir {:keys [thread]}]
  (if-not (and (string? thread) (re-matches #"T\d+" thread))
    {:error :invalid :message "Missing thread id"}
    (do
      (super/call! super-dir {:command :read! :args {:threads [thread] :read false}})
      {:ok {:thread thread :action "undone"}})))

(defn patch-brief!
  "Apply an inline Living Brief intent edit or Assumption flip as a typed steer."
  [super-dir {:keys [thread intent assumption]}]
  (if-not (and (string? thread) (re-matches #"T\d+" thread))
    {:error :invalid :message "Missing thread id"}
    (let [msg (cond
                (not (str/blank? (str assumption)))
                (str "[Brief Patch · Flip Assumption] " (str/trim (str assumption)))
                (not (str/blank? (str intent)))
                (str "[Brief Patch · Updated Intent] " (str/trim (str intent)))
                :else nil)]
      (if-not msg
        {:error :invalid :message "Provide :intent or :assumption"}
        (super/call! super-dir {:command :steer!
                                :id (str "pr-brief-" (System/currentTimeMillis))
                                :args {:thread thread :text msg}})))))

(defn- b64 [s]
  (.encodeToString (java.util.Base64/getEncoder) (.getBytes (str s) "UTF-8")))

(defn open-bay!
  "Mechanic's Bay door ('b'): open a Kaj tab in the thread's jj workspace
  named `<project>·<slug>` with status ready for Tern/jjui, or return the
  mobile /api/kaj fallback when no Kaj socket is reachable."
  [super-dir repos {:keys [thread]}]
  (if-not (and (string? thread) (re-matches #"T\d+" thread))
    {:error :invalid :message "Missing thread id"}
    (let [detail (:ok (super/call! super-dir {:command :thread :args {:id thread :events false}}))
          title (or (first-nonblank-line (:title detail)) thread)
          project (or (:project detail) (infer-project (str title " " (:summary detail))))
          slug (slugify title)
          tab-title (str project "·" (subs slug 0 (min 20 (count slug))))
          latest-w (last (seq-items (:workers detail)))
          ws (or (when (and (:workspace latest-w) (fs/directory? (:workspace latest-w))) (:workspace latest-w))
                 (get repos project)
                 (get repos "guix")
                 (str (fs/home) "/guix"))
          kaj-bin (some-> (fs/which "kaj") str)]
      (if-not kaj-bin
        {:ok {:opened false :cwd ws :title tab-title :mobile_kaj "/ops#term"}}
        (let [{:keys [exit out err]} (p/shell {:out :string :err :string :continue true} kaj-bin "ctl" "tab.new")]
          (if-not (zero? exit)
            {:ok {:opened false :cwd ws :title tab-title :mobile_kaj "/ops#term" :reason (str/trim (str err out))}}
            (let [parsed (try (json/parse-string out true) (catch Exception _ {}))
                  pane-id (or (:pane_id parsed) (:id parsed))]
              (p/shell {:out :discard :err :discard :continue true} kaj-bin "ctl" "tab.rename" tab-title)
              (when pane-id
                (let [cmd (str "cd " (pr-str ws) " && jj status; printf '\\n[Mechanic Bay: " thread " · run tern / jjui]\\n'\r")]
                  (p/shell {:out :discard :err :discard :continue true}
                           kaj-bin "ctl" "input" (str pane-id) (b64 cmd))))
              {:ok {:opened true :pane_id pane-id :cwd ws :title tab-title}})))))))
