(ns varv.super.skill-review
  "The skill reviewer: now and then the controller starts one Worker on the
  Skill review thread that reads the open vents and the transcripts behind
  them, proposes at most four skill edits as asks (each with its evidence, the
  effect it expects and when to retire it), and lands only the ones the person
  accepts. Unlike autolith's background reviewer it is bounded: each run has a
  token and a model-time budget, measured from its own transcript and enforced by
  cancelling it, and the runs of a calendar month share a token cap. Tokens are
  token-equivalents as T416 priced the 5-hour window: fresh input 1, cache reads
  0.05, cache writes 2, output 5; one window holds about 22 million.

  The decisions here are pure; varv.super runs them each pass and keeps a
  ledger of runs in <dir>/skill-review.jsonl."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [varv.runs :as runs]))

(def defaults
  "The budget and cadence, which policy.edn's :skill-review overrides key by
  key. A run may spend :run-tokens (about 3% of a 5-hour window) and
  :run-minutes of model time; the month's runs together :month-tokens
  (about a fifth of one window). A run is due when a vent arrived that the last
  one's brief could not list and, counted from that run's end, either
  :every-hours passed or :min-hours passed and :after-vents new vents are open.
  {:enabled false} turns the reviewer off."
  {:enabled true :run-tokens 600000 :run-minutes 20 :month-tokens 4000000
   :every-hours 24 :min-hours 12 :after-vents 5 :max-proposals 4 :project "varv" :model nil})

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
  "DIR's review runs, oldest first: {:worker :thread :started :last-vent} and,
  once over, :ended :tokens :active-ms :why. Runs recorded before the ledger
  kept :last-vent, the newest vent's id when they started, lack it."
  [dir]
  (let [f (ledger-file dir)
        events (if (fs/exists? f)
                 (keep #(try (json/parse-string % true) (catch Exception _ nil)) (remove str/blank? (str/split-lines (slurp f))))
                 [])]
    (reduce (fn [acc {:keys [event worker at] :as e}]
              (case event
                "started" (conj acc (cond-> {:worker worker :thread (:thread e) :started at}
                                       (:last-vent e) (assoc :last-vent (:last-vent e))))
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
  [u]
  (runs/token-equivalents u))

(defn spend
  "What the runs.jsonl records in conversation DIRS add up to: :tokens, in
  token-equivalents, and :active-ms, the time spent in model requests. Tool time
  stays out: a job-wait or wf attest can sit in the heavy-job queue behind other
  Workers for longer than the whole budget."
  [dirs]
  (reduce (fn [acc dir]
            (let [f (fs/path dir "runs.jsonl")]
              (if-not (fs/exists? f)
                acc
                (with-open [r (clojure.java.io/reader (str f))]
                  (reduce (fn [acc line]
                            (if-let [{:keys [kind usage ms]} (try (json/parse-string line true) (catch Exception _ nil))]
                              (cond-> acc
                                (= "llm" kind) (update :active-ms + (or ms 0))
                                (and (= "llm" kind) usage) (update :tokens + (token-equivalents usage)))
                              acc))
                          acc (line-seq r))))))
          {:tokens 0 :active-ms 0} dirs))

(defn over-budget
  "Why a run that has spent SPEND is over LIMITS, or nil. LANDING? says the
  person answered one of its asks: time then no longer counts, since cancelling
  would throw away an edit they accepted. The token budget always holds."
  [{:keys [run-tokens run-minutes]} {:keys [tokens active-ms]} landing?]
  (cond (> tokens run-tokens) (format "spent %d token-equivalents, over the run budget of %d" (long tokens) (long run-tokens))
        (and (not landing?) (> active-ms (* 60000 run-minutes))) (format "worked %d minutes, over the run budget of %d" (quot (long active-ms) 60000) (long run-minutes))))

(defn- month-of [instant] (subs (str instant) 0 7))

(defn month-spent
  "The tokens RUNS spent in the month of NOW (an Instant), with LIVE-TOKENS for
  the run still going."
  [runs now live-tokens]
  (reduce + 0 (for [r runs :when (= (month-of now) (some-> (:started r) month-of))]
                (if (:ended r) (or (:tokens r) 0) (or live-tokens 0)))))

(defn- vent-number [id] (some->> id str (re-matches #"v(\d{1,9})") second parse-long))

(defn last-vent
  "The id of the newest of VENTS, which a run's ledger entry keeps, or nil."
  [vents]
  (some->> (keep (comp vent-number :id) vents) seq (reduce max) (str "v")))

(defn- fresh-since
  [run vents]
  (let [mark (vent-number (:last-vent run))
        started (some-> (:started run) java.time.Instant/parse)]
    (filter (fn [{:keys [id at status]}]
              (and (= "open" status)
                   (cond (nil? run) true
                         mark (> (or (vent-number id) 0) mark)
                         :else (some-> at java.time.Instant/parse (.isAfter started)))))
            vents)))

(defn due
  "Whether to start a review at NOW (an Instant): {:start true :new n}, or
  {:blocked reason} when one would be due but the month's cap is spent, or nil.
  VENTS are every vent with its :status, RUNS the ledger's runs. The cadence
  counts from the last run's end, so a run that waited a day for the person is
  not followed by the next one a minute later."
  [{:keys [every-hours min-hours after-vents run-tokens month-tokens] :as limits} runs vents now]
  (when (and (:enabled limits) (not (live-run runs)))
    (let [run (last runs)
          ended (some-> (:ended run) java.time.Instant/parse)
          fresh (fresh-since run vents)
          hours (when ended (/ (- (.toEpochMilli ^java.time.Instant now) (.toEpochMilli ended)) 3600000.0))]
      (when (and (seq fresh)
                 (or (nil? hours)
                     (and (>= hours min-hours) (or (>= hours every-hours) (>= (count fresh) after-vents)))))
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

(defn all-skills
  "The skills in OWN, varv's skills directory, then the other skills of the
  monorepo OWN sits in, marked :read-only: the reviewer should know of them, but
  their edits belong to whoever keeps them."
  [own]
  (let [root (fs/path own ".." ".." "..")]
    (into (skills own)
          (for [dir [".agents/skills" "desktop/pi/agent/skills"]
                s (skills (str (fs/normalize (fs/path root dir))))]
            (assoc s :read-only true)))))

(defn prompt-clauses
  "The temporary clauses in init.clj's TEXT, each {:line :clause :retire-when}:
  a comment line `; retire-when: <condition>` covers the code line below it."
  [text]
  (loop [[[n line] & more] (map-indexed vector (str/split-lines (str text))) condition nil acc []]
    (let [[_ found] (some->> line (re-matches #"\s*;+\s*retire-when:\s*(.*\S)\s*"))]
      (cond (nil? line) acc
            found (recur more found acc)
            (and condition (not (re-matches #"\s*(;.*)?" line)))
            (recur more nil (conj acc {:line (inc n) :clause (str/trim line) :retire-when condition}))
            :else (recur more condition acc)))))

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
  "You are the skill reviewer (T497). Turn recurring friction from the open vents into maintained skills (`projects/varv/skills/<name>/SKILL.md`), small verified Clojure helpers (`projects/varv/src/varv/tools.clj`, referred in `projects/varv/config/init.clj`), or the Router and Worker prompts in `projects/varv/config/init.clj`. Edit them in your workspace; on master they live under `/home/engstrand/guix/projects/varv/`. Propose at most %d edits this run: new helpers, new or edited skills, or retiring a skill or prompt clause whose retirement condition is met or that went unused; fewer is fine and none is a valid outcome.

Budget: %d token-equivalents and %d minutes of model time; waiting for a check costs nothing. The controller cancels this run when it goes over, so read only the transcript parts you need (grep them; do not read whole files).

Steps:
1. Group the open vents below by cause and settle the ones that need no edit, so the next run does not read them again:
   - Already fixed: find the change in jj log and confirm in the current code that it covers the vent, then (super-close-vent! \"v3\" \"addressed\" :by \"T34 <jj change id>\" :note \"<what you checked>\"). A guess is not enough; leave it open when unsure.
   - The same problem as another vent: (super-close-vent! \"v9\" \"duplicate\" :of \"v3\"), keeping the one with the best evidence.
   - wontfix is the person's call.
   Read the transcripts named, only around the vent.
2. Decide what each remaining cause is:
   - **Prefer a small Clojure helper over prompt text** when recurring friction is mechanical (repeated shell/parsing boilerplate, structured inspection, polling, or ad-hoc helpers Workers already defined via `self/define!`). Prototype and verify it with `(self/define! ...)`, `(self/exercise! ...)` and `(self/probe!)` (or `(self/promote! id {:dry-run true})`) so it saves turns and tokens without growing prompts.
   - A skill or prompt edit is for judgment an agent lacks.
   - A bug in the harness's core code (controller, wf, the heavy slot, a flaky check) is never a skill or prompt workaround: when it recurs, file one :low or :medium follow-up per cause, whose :brief says what to fix and cites the vent ids (v3, v9), since the Worker that fixes it cannot land before it closes the vents its brief cites. Check (super-followups) first, so no bug is filed twice. Skip one-off outages. Say in proposals.md where each cause went.
3. For each proposal write the full new or changed text (or `self/promote! :dry-run` diff for a helper) to proposal-<n>.md in your evidence directory, and list them in proposals.md there. A new or edited SKILL.md carries in its header `created-because:` (the vents and sessions behind it, in a line) and `retire-when:` (an observable condition, such as \"no vent about X for 30 days\" or \"varv does Y itself\"). A temporary prompt clause gets a comment line `; retire-when: <condition>` above it. A code helper proposal includes its exercise/probe result and parinfer-clean source.
4. Raise one ask per proposal, not stopped except the last:
   (super-ask! {:kind :question :text \"Skill <name>: <one line>\" :options [{:id \"accept\" :label \"Accept\"} {:id \"defer\" :label \"Defer\"} {:id \"dismiss\" :label \"Dismiss\"}] :recommended \"accept\" :evidence \"<evidence dir>/proposal-<n>.md\" :details \"Evidence: vents v3, v9; sessions super-W685 ...\\nEffect: ...\\nRetire when: ...\"})
   Prefix code helper asks with `Helper <name>: ...` (or `Tool <name>: ...`). The controller refuses an ask without those three lines or options, and any past the %dth.
5. Land only what the person accepts: apply it (use `(self/promote! id)` for a verified helper, plus any test and `init.clj` export), run the check, commit, then close the vents it addresses with (super-close-vent! \"v3\" \"addressed\" :by \"skill <name>\" :link \"<commit>\") or `:by \"helper <name>\"`. Leave deferred ones' vents open. Then `wf attest` and (super-done! {:followups [...]}), with the harness bugs of step 2 and each change the person deferred (its :brief the change, its :why the vents), or []. If nothing was accepted, finish the same way with no change.")

(defn- vent-line [conversation-of {:keys [id at from thread text kind area sightings] n :count}]
  (let [conv (some-> from conversation-of)]
    (str "- " id " " (clip (subs (str at) 0 (min 10 (count (str at)))) 10) " " from (when thread (str " (" thread ")"))
         (when (or kind area) (str " [" (str/join " " (remove nil? [kind area])) "]"))
         (when (seq sightings) (str " seen " n " times, last " (:at (peek (vec sightings)))))
         ": " (clip text 500)
         (when conv (str "\n  transcript: " conv)))))

(defn- skill-line [{:keys [name path created-because retire-when uses read-only]}]
  (str "- " name " " path " uses: " (if uses uses "unknown")
       (when-not read-only
         (str "\n  created because: " (or created-because "not recorded")
              "\n  retire when: " (or retire-when "not recorded")))))

(defn- section [title lines]
  (str "\n\n" title ":\n" (if (seq lines) (str/join "\n" lines) "(none)")))

(defn proposal-kind
  "Classify a skill-review proposal title TEXT as :code (Clojure helper/tool)
  or :skill (skill/prompt edit)."
  [text]
  (let [s (str/lower-case (str/trim (str text)))]
    (if (or (re-find #"^(helper|tool|code)\b" s)
            (str/includes? s "varv.tools"))
      :code
      :skill)))

(defn summarize-self-activity
  "Aggregate recent varv.self telemetry events by target symbol, newest/busiest
  first, for the skill-review brief."
  [events]
  (->> events
       (filter :symbol)
       (group-by :symbol)
       (map (fn [[sym evts]]
              (let [by-ev (group-by :event evts)
                    vents (->> evts (keep :vent) distinct sort vec)]
                {:symbol sym
                 :defines (count (by-ev "define"))
                 :exercises (count (by-ev "exercise"))
                 :passed (count (filter :passed (by-ev "exercise")))
                 :discards (count (by-ev "discard"))
                 :promotes (count (by-ev "promote"))
                 :vents vents})))
       (filter #(pos? (:defines %)))
       (sort-by (juxt (comp - :defines) :symbol))
       vec))

(defn brief
  "The review Worker's brief: the budget, the open VENTS (newest MAX-VENTS),
  where their sessions' transcripts are (CONVERSATION-OF a Worker id, or nil),
  SKILLS with their usage, CLAUSES of the prompts that name when they can go
  (prompt-clauses), SELF-EVENTS from varv.self, and PAST proposals with the
  person's answers."
  [{:keys [max-proposals run-tokens run-minutes]} {:keys [vents skills clauses past self-events conversation-of max-vents usage-days]}]
  (let [open (take-last (or max-vents 40) (filter #(= "open" (:status %)) vents))
        self-summary (when (seq self-events) (summarize-self-activity self-events))]
    (str (format instructions max-proposals (long run-tokens) (long run-minutes) max-proposals)
         (section (str "Open vents (" (count open) ")") (map #(vent-line conversation-of %) open))
         (when (seq self-summary)
           (section "Recent live self-mod activity (unpromoted repeated defines are helper candidates)"
                    (for [{:keys [symbol defines exercises passed discards promotes vents]} self-summary]
                      (str "- " symbol ": " defines " defines, " passed "/" exercises " exercises passed, "
                           discards " discards, " promotes " promotes"
                           (when (seq vents) (str " (vents: " (str/join ", " vents) ")"))))))
         (section (str "varv's skills (uses: conversations in the last " (or usage-days 30) " days that read it)")
                  (map skill-line (remove :read-only skills)))
         (section "Other skills in the monorepo, read-only (do not edit them or repeat what they say; when one is wrong, file a follow-up)"
                  (map skill-line (filter :read-only skills)))
         (section "Temporary prompt clauses in projects/varv/config/init.clj"
                  (for [{:keys [line clause retire-when]} clauses]
                    (str "- line " line ": " (clip clause 160) "\n  retire when: " retire-when)))
         (when (seq past)
           (str "\n\nEarlier proposals and the person's answers (do not raise a dismissed one again without new evidence):\n"
                (str/join "\n" (for [{:keys [text answer]} past] (str "- " text " -> " (or answer "unanswered")))))))))
