(ns varv.super.skill-review
  "The skill reviewer: now and then the controller starts one Worker on the
  Skill review thread that reads the open vents and the transcripts behind
  them, proposes at most four skill edits as asks (each with its evidence, the
  effect it expects and when to retire it), and lands only the ones the person
  accepts. Unlike autolith's background reviewer it is bounded: each run has a
  token and a wall-time budget, measured from its own transcript and enforced by
  cancelling it, and the runs of a calendar month share a token cap. Tokens are
  token-equivalents as T416 priced the 5-hour window: fresh input 1, cache reads
  0.05, cache writes 2, output 5; one window holds about 22 million.

  The decisions here are pure; varv.super runs them each pass and keeps a
  ledger of runs in <dir>/skill-review.jsonl."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def defaults
  "The budget and cadence, which policy.edn's :skill-review overrides key by
  key. A run may spend :run-tokens (about 3% of a 5-hour window) and
  :run-minutes of time in turns; the month's runs together :month-tokens
  (about a fifth of one window). A run is due when a vent arrived since the
  last one and either :every-hours passed or :after-vents new vents are open.
  {:enabled false} turns the reviewer off."
  {:enabled true :run-tokens 600000 :run-minutes 20 :month-tokens 4000000
   :every-hours 24 :after-vents 5 :max-proposals 4 :project "varv" :model nil})

(defn limits
  "DEFAULTS with POLICY's :skill-review over them."
  [policy]
  (merge defaults (:skill-review policy)))

(def thread-title "Skill review")

(defn ledger-file [dir] (str (fs/path dir "skill-review.jsonl")))

(defn record!
  "Append EVENT to DIR's ledger."
  [dir event]
  (locking record!
    (fs/create-dirs dir)
    (spit (ledger-file dir) (str (json/generate-string (assoc event :at (or (:at event) (str (java.time.Instant/now))))) "\n") :append true)))

(defn runs
  "DIR's review runs, oldest first: {:worker :thread :started} and, once over,
  :ended :tokens :active-ms :why."
  [dir]
  (let [f (ledger-file dir)
        events (if (fs/exists? f)
                 (keep #(try (json/parse-string % true) (catch Exception _ nil)) (remove str/blank? (str/split-lines (slurp f))))
                 [])]
    (reduce (fn [acc {:keys [event worker at] :as e}]
              (case event
                "started" (conj acc {:worker worker :thread (:thread e) :started at})
                "ended" (mapv #(if (and (= worker (:worker %)) (not (:ended %)))
                                 (assoc % :ended at :tokens (:tokens e) :active-ms (:active-ms e) :why (:why e))
                                 %)
                               acc)
                acc))
            [] events)))

(defn live-run
  "The run of RUNS still going, or nil."
  [runs]
  (some #(when-not (:ended %) %) (rseq (vec runs))))

(defn token-equivalents
  "What usage record U (varv's :input :cached :written :output) costs in
  token-equivalents."
  [{:keys [input cached written output]}]
  (let [input (or input 0) cached (or cached 0) written (or written 0)]
    (+ (max 0 (- input cached written)) (* 0.05 cached) (* 2 written) (* 5 (or output 0)))))

(defn spend
  "What the runs.jsonl records in conversation DIRS add up to: :tokens, in
  token-equivalents, and :active-ms, the time spent in model requests and tool
  calls, which leaves out the time waiting for the person."
  [dirs]
  (reduce (fn [acc dir]
            (let [f (fs/path dir "runs.jsonl")]
              (if-not (fs/exists? f)
                acc
                (with-open [r (clojure.java.io/reader (str f))]
                  (reduce (fn [acc line]
                            (if-let [{:keys [kind usage ms]} (try (json/parse-string line true) (catch Exception _ nil))]
                              (cond-> (update acc :active-ms + (if (#{"llm" "tool"} kind) (or ms 0) 0))
                                (and (= "llm" kind) usage) (update :tokens + (token-equivalents usage)))
                              acc))
                          acc (line-seq r))))))
          {:tokens 0 :active-ms 0} dirs))

(defn over-budget
  "Why a run that has spent SPEND is over LIMITS, or nil."
  [{:keys [run-tokens run-minutes]} {:keys [tokens active-ms]}]
  (cond (> tokens run-tokens) (format "spent %d token-equivalents, over the run budget of %d" (long tokens) (long run-tokens))
        (> active-ms (* 60000 run-minutes)) (format "worked %d minutes, over the run budget of %d" (quot (long active-ms) 60000) (long run-minutes))))

(defn- month-of [instant] (subs (str instant) 0 7))

(defn month-spent
  "The tokens RUNS spent in the month of NOW (an Instant), with LIVE-TOKENS for
  the run still going."
  [runs now live-tokens]
  (reduce + 0 (for [r runs :when (= (month-of now) (some-> (:started r) month-of))]
                (if (:ended r) (or (:tokens r) 0) (or live-tokens 0)))))

(defn due
  "Whether to start a review at NOW (an Instant): {:start true :new n}, or
  {:blocked reason} when one would be due but the month's cap is spent, or nil.
  VENTS are every vent with its :status, RUNS the ledger's runs."
  [{:keys [every-hours after-vents run-tokens month-tokens] :as limits} runs vents now]
  (when (and (:enabled limits) (not (live-run runs)))
    (let [last-start (some-> (last runs) :started java.time.Instant/parse)
          fresh (filter #(and (= "open" (:status %))
                              (or (nil? last-start) (some-> (:at %) java.time.Instant/parse (.isAfter last-start))))
                        vents)
          hours (when last-start (/ (- (.toEpochMilli ^java.time.Instant now) (.toEpochMilli last-start)) 3600000.0))]
      (when (and (seq fresh) (or (nil? hours) (>= hours every-hours) (>= (count fresh) after-vents)))
        (if (> (+ (month-spent runs now nil) run-tokens) month-tokens)
          {:blocked (format "the month's runs spent %d of %d token-equivalents" (long (month-spent runs now nil)) (long month-tokens))}
          {:start true :new (count fresh)})))))

(def answer-options
  "The options every proposal ask offers, after T495's follow-up items."
  [{:id "accept" :label "Accept"} {:id "defer" :label "Defer"} {:id "dismiss" :label "Dismiss"}])

(def ^:private details-fields
  [["Evidence:" "which vents and sessions it comes from"]
   ["Effect:" "what it should change"]
   ["Retire when:" "the condition that makes it unneeded"]])

(defn ask-refusal
  "Why the review run's Worker may not open ask ARGS, or nil: it already opened
  OPENED asks, and a run proposes at most :max-proposals edits, each offering
  accept, defer and dismiss with an Evidence:, an Effect: and a Retire when:
  line in its :details."
  [{:keys [max-proposals]} opened {:keys [options details]}]
  (cond (>= opened max-proposals)
        (str "a skill review proposes at most " max-proposals " edits per run; it has raised " opened)
        (not= (set (map :id answer-options)) (set (map :id options)))
        "a skill review's ask offers exactly the options accept, defer and dismiss"
        :else
        (when-let [missing (seq (remove (fn [[k]] (str/includes? (str/lower-case (str details)) (str/lower-case k))) details-fields))]
          (str "a skill review's :details needs " (str/join ", " (map (fn [[k why]] (str k " (" why ")")) missing))))))

(defn frontmatter
  "The top-level keys of a SKILL.md header, folded values joined."
  [text]
  (let [[_ header] (re-find #"(?s)\A---\n(.*?)\n---" text)]
    (loop [[line & more] (some-> header str/split-lines) k nil acc {}]
      (cond (nil? line) acc
            (re-find #"^\s" line) (recur more k (if k (update acc k #(str/trim (str % " " (str/trim line)))) acc))
            :else (let [[_ key value] (re-matches #"([\w-]+):\s*(.*)" line)
                        value (str/replace (str/trim (or value "")) #"^[>|]-?$|^\"|\"$" "")]
                    (if key (recur more (keyword key) (assoc acc (keyword key) value)) (recur more k acc)))))))

(defn skills
  "Each SKILL.md under ROOT: :name :path :description, and the :created-because
  and :retire-when every varv skill records."
  [root]
  (vec (for [f (sort (map str (fs/glob root "*/SKILL.md")))
             :let [fm (frontmatter (slurp f))]]
         (assoc (select-keys fm [:name :description :created-because :retire-when]) :path f))))

(defn usage-pattern
  "What a transcript that read SKILL contains: its path from skills/ on, so a
  read of any checkout's copy counts."
  [{:keys [name]}]
  (str "skills/" name "/SKILL.md"))

(defn usage
  "How many conversations under BASE whose transcript changed in the last DAYS
  mention each of PATHS (fixed strings), a {path count} map, or nil without rg."
  [base paths days]
  (let [cutoff (- (System/currentTimeMillis) (* days 86400000))
        files (when (fs/exists? base)
                (->> (fs/list-dir base)
                     (map #(fs/path % "messages.jsonl"))
                     (filter #(and (fs/exists? %) (> (.toMillis (fs/last-modified-time %)) cutoff)))
                     (map str)))]
    (when (fs/which "rg")
      (into {} (for [path paths]
                 [path (if (empty? files)
                         0
                         (let [r (try @(p/process (concat ["rg" "-l" "-F" "-e" path] files) {:out :string :err :string}) (catch Exception _ nil))]
                           (count (remove str/blank? (str/split-lines (str (:out r)))))))])))))

(defn- clip [s n] (let [s (str s)] (if (> (count s) n) (str (subs s 0 n) "…") s)))

(def ^:private instructions
  "What the review Worker does, as a format string: the cap, the token and
  minute budgets, and the cap again."
  "You are the skill reviewer (T497). Turn recurring friction from the open vents into maintained skills in this repository: skills/<name>/SKILL.md, or the Router and Worker prompts in config/init.clj. Propose at most %d edits this run, new skills, edits to existing ones, or retiring a skill whose retirement condition is met or that went unused; fewer is fine and none is a valid outcome.

Budget: %d token-equivalents and %d minutes of work. The controller cancels this run when it goes over, so read only the transcript parts you need (grep them; do not read whole files).

Steps:
1. Group the open vents below by cause. Read the transcripts named, only around the vent. Skip one-off outages and things a code fix should solve; say so in proposals.md.
2. For each proposal write the full new or changed text to proposal-<n>.md in your evidence directory, and list them in proposals.md there. A new or edited SKILL.md carries in its header `created-because:` (the vents and sessions behind it, in a line) and `retire-when:` (an observable condition, such as \"no vent about X for 30 days\" or \"varv does Y itself\").
3. Raise one ask per proposal, not stopped except the last:
   (super-ask! {:kind :question :text \"Skill <name>: <one line>\" :options [{:id \"accept\" :label \"Accept\"} {:id \"defer\" :label \"Defer\"} {:id \"dismiss\" :label \"Dismiss\"}] :recommended \"accept\" :evidence \"<evidence dir>/proposal-<n>.md\" :details \"Evidence: vents v3, v9; sessions super-W685 ...\\nEffect: ...\\nRetire when: ...\"})
   The controller refuses an ask without those three lines or options, and any past the %dth.
4. Land only what the person accepts: apply it, run the check, commit, then close the vents it addresses with (super-close-vent! \"v3\" \"addressed\" :by \"skill <name>\" :link \"<commit>\"). Leave deferred ones' vents open. Close a vent as wontfix or duplicate only when the person's reply says so. Then `wf attest` and (super-done! {:followups [...]}), with a follow-up for each change the person deferred (its :brief the change, its :why the vents), or []. If nothing was accepted, finish the same way with no change.")

(defn- vent-line [conversation-of {:keys [id at from thread text]}]
  (let [conv (some-> from conversation-of)]
    (str "- " id " " (clip (subs (str at) 0 (min 10 (count (str at)))) 10) " " from (when thread (str " (" thread ")")) ": " (clip text 500)
         (when conv (str "\n  transcript: " conv)))))

(defn- skill-line [{:keys [name path created-because retire-when uses]}]
  (str "- " name " " path " uses: " (if uses uses "unknown")
       "\n  created because: " (or created-because "not recorded")
       "\n  retire when: " (or retire-when "not recorded")))

(defn brief
  "The review Worker's brief: the budget, the open VENTS (newest MAX-VENTS),
  where their sessions' transcripts are (CONVERSATION-OF a Worker id, or nil),
  SKILLS with their usage, and PAST proposals with the person's answers."
  [{:keys [max-proposals run-tokens run-minutes]} {:keys [vents skills past conversation-of max-vents usage-days]}]
  (let [open (take-last (or max-vents 40) (filter #(= "open" (:status %)) vents))]
    (str (format instructions max-proposals (long run-tokens) (long run-minutes) max-proposals)
         "\n\nOpen vents (" (count open) "):\n"
         (str/join "\n" (map #(vent-line conversation-of %) open))
         "\n\nSkills in this repository (uses: conversations in the last " (or usage-days 30) " days that read it):\n"
         (if (seq skills) (str/join "\n" (map skill-line skills)) "(none)")
         (when (seq past)
           (str "\n\nEarlier proposals and the person's answers (do not raise a dismissed one again without new evidence):\n"
                (str/join "\n" (for [{:keys [text answer]} past] (str "- " text " -> " (or answer "unanswered")))))))))
