(ns varv.proofroom
  "Proofroom Stage 2 Walking Skeleton API over varv.super + jj + kaj.

  Projects super.db's threads, asks and workers onto the 3 canonical human
  nouns — Thread · Choice · Proof — with zero dual-DB sync and quiet jj
  change-id prefixes as the only technical handle."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [varv.super.client :as super]))

(def ^:private stat-cache
  "Bounded cache of [repo rev] -> {:adds :dels :blast} so SSE refreshes stay fast."
  (atom {}))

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
        assumptions (or (not-empty (:assumptions open-choice)) [])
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
     :updated_at (or (:updated-at detail) (:updated-at row))
     :model (:model latest-w)
     :workflow (name (or (:workflow latest-w) :change))
     :workspace (:workspace latest-w)
     :claim claim
     :summary summary
     :final final-text
     :adds (:adds stat)
     :dels (:dels stat)
     :blast (:blast stat)
     :assumptions assumptions
     ;; Only what is known: why it is flagged, or what it touches.
     :risk (cond
             (= "L3" tier) "Flagged L3: it asks to authorize an action, or its text names a system change."
             (seq (:blast stat)) (str "Touches " (count (:blast stat)) " file(s), starting at " (:file (first (:blast stat))) ".")
             :else nil)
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
                       vec)]
        {:ok {:generated_at (System/currentTimeMillis)
              :glyph (name (glyph-state (count (filter #(= "proof" (:kind %)) items))
                                        (count (filter #(= "choice" (:kind %)) items))
                                        0))
              :projects (vec (sort (map name (keys policy-projects))))
              :reentry {:ripe (count (filter #(= "proof" (:kind %)) items))
                        :choices (count (filter #(= "choice" (:kind %)) items))
                        :working (count (filter #(= "thread" (:kind %)) items))}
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

(defn capture!
  "A one-line capture: create a Thread and start a Worker on it with an
  inferred project, or, with :thread, steer that Thread's Worker. With
  :co_design the Worker proposes a brief and waits before it edits."
  [super-dir {:keys [text project workflow model thread context co_design]}]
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
              {:ok {:action "started" :thread tid :worker (:ok w-res) :project proj :slug (slugify title) :co_design (boolean co_design)}})))))))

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

(defn effective-tier
  "The tier a land is judged at, as a rank. The server's own reading of the
  thread is the floor: a caller may claim a higher tier, never a lower one."
  [claimed detected]
  (max (tier->code detected) (if (str/blank? (str claimed)) 0 (tier->code claimed))))

(defn land-plan
  "What a land request does to a thread with OPEN-ASKS: {:op :approve ...},
  {:op :archive} or {:error ...}.

  A caller that states its :action gets exactly that. \"archive\" never
  approves, even when a review has opened since the caller last looked, and
  \"approve\" approves only the open review ask it names, at the revision and
  evidence it names, so the controller can refuse it as stale. Without an
  :action the request is read as before: approve the named or newest open
  review at its own revision, else archive."
  [{:keys [action ask revision evidence-sha]} open-asks]
  (let [named (when ask (first (filter #(= ask (:id %)) open-asks)))]
    (case (some-> action str)
      "archive" {:op :archive}
      "approve" (cond
                  (not= :review (:kind named))
                  {:error :stale :message "no open review ask by that id"}
                  (or (str/blank? (str revision)) (str/blank? (str evidence-sha)))
                  {:error :deny-unbound :message "an approval names the revision and evidence it is of"}
                  :else {:op :approve :ask named :revision revision :evidence-sha evidence-sha})
      (let [review (or named (last (filter #(= :review (:kind %)) open-asks)))]
        (if (= :review (:kind review))
          {:op :approve :ask review
           :revision (or revision (:revision review))
           :evidence-sha (or evidence-sha (:evidence-sha review))}
          {:op :archive})))))

(defn land!
  "Land on a thread: approve its open review ask, or mark it read and archive
  it, as `land-plan` reads the request. An approval, and a request that does
  not say which it is, must pass the safety kernel (inferred L2 cap, L3+ bound
  seal) at `effective-tier`. A stated archive lands nothing, so nothing gates it."
  [super-dir {:keys [thread revision sealed tier origin id action] :as request}]
  (if-not (and (string? thread) (re-matches #"T\d+" thread))
    {:error :invalid :message "Missing thread id"}
    (let [cmd-id (or (not-empty (str id)) (str "pr-land-" (System/currentTimeMillis)))
          detail (:ok (super/call! super-dir {:command :thread :args {:id thread :events false}}))
          open-asks (filter #(= :open (:state %)) (seq-items (:asks detail)))
          {:keys [op ask] :as plan} (land-plan request open-asks)
          verdict (cond
                    (:error plan) nil
                    (= "archive" (some-> action str)) :allow
                    :else (safety-verdict
                           {:tier (effective-tier tier (detect-tier (:title detail) (:summary detail) ask))
                            :origin (or (some-> origin keyword) :owner)
                            :sealed? (boolean sealed)
                            :hash-bound? (boolean (or (not (str/blank? (str revision)))
                                                      (not (str/blank? (str (:revision ask))))
                                                      (boolean (extract-rev detail (:summary detail)))))
                            :frozen? false}))]
      (cond
        (:error plan) plan

        (not= :allow verdict)
        {:error verdict :message (str "Safety kernel refused land: " (name verdict))}

        (= :approve op)
        (super/call! super-dir {:command :approve! :id cmd-id
                                :args {:thread thread
                                       :ask (:id ask)
                                       :revision (:revision plan)
                                       :evidence-sha (:evidence-sha plan)}})

        :else
        (do
          (super/call! super-dir {:command :read! :args {:threads [thread] :read true}})
          (let [ar (super/call! super-dir {:command :archive! :id cmd-id :args {:thread thread}})]
            (if (:error ar)
              {:ok {:thread thread :action "read"}}
              {:ok {:thread thread :action "archived"}})))))))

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
