(ns varv.grade
  "Grade a full replay against its original: metrics from both transcripts, the wf outcome, and a pairwise judge."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [varv.conversation :as conversation]
            [varv.labels :as labels]
            [varv.sysenv :as sysenv]
            [varv.tool-use :as tool-use]
            [varv.traces :as traces]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(defn- jsonl [f] (if (fs/exists? f) (keep #(try (json/parse-string % true) (catch Exception _ nil)) (str/split-lines (slurp (str f)))) []))

(defn metrics
  [dir]
  (when (fs/exists? (fs/file dir "messages.jsonl"))
    (let [dirs (conversation/chain (str dir))
          chain (mapv traces/load-trace dirs)
          sums (map tool-use/summarize chain)
          runs (mapcat #(jsonl (fs/file % "runs.jsonl")) dirs)
          llm (filter #(= "llm" (:kind %)) runs)]
      {:calls (reduce + (map :calls sums))
       :sh (reduce + (map :shell-commands sums))
       :shell-share (reduce #(mapv + %1 %2) (map (comp :with-search tool-use/shares) sums))
       :errors (count (filter #(and (:tool-call-id %) (= "error" (:status %))) runs))
       :input (reduce + (map #(get-in % [:usage :input] 0) llm))
       :output (reduce + (map #(get-in % [:usage :output] 0) llm))
       :minutes (/ (Math/round (/ (reduce + (keep #(when (or (:tool-call-id %) (= "llm" (:kind %))) (:ms %)) runs)) 6000.0)) 10.0)
       :final (some #(when (and (= "assistant" (:role %)) (seq (:content %))) (:content %)) (reverse (mapcat :messages chain)))})))

(defn wf-outcome
  [journal]
  (when (fs/exists? journal)
    (let [forms (map edn/read-string (remove str/blank? (str/split-lines (slurp (str journal)))))]
      (cond (some #(= :done (:type %)) forms) "done"
            (some #(= :abandon (:type %)) forms) "abandoned"
            :else (str (some-> (last (keep :phase forms)) name) " (active)")))))

(def judge-prompt (str (fs/path (fs/parent *file*) ".." "replay-judge.md")))

(defn parse-verdict [text]
  {:verdict (some-> (re-find #"(?m)^VERDICT:\s*(A|B|tie|better|same|worse)\s*$" (str text)) second keyword)
   :critique (str/trim (str/replace (str text) #"(?m)^VERDICT:.*$" ""))})

(defn- show [label m]
  (str "## " label "\n\nMetrics: " (pr-str (dissoc m :final)) "\n\nFinal report:\n\n" (or (:final m) "(none)") "\n"))

(defn- unblind [raw order]
  (case raw
    :A (if (= :replay-first order) :better :worse)
    :B (if (= :replay-first order) :worse :better)
    :tie :same
    raw))

(def ^:private leak-term-re
  #"(?i)(?:^|[^a-z0-9])(eval|judge|rubric|candidate|benchmark|experiment|arena)(?:$|[^a-z0-9])")

(defn blinding-leaks
  "Scan candidate-visible strings (brief, arm name, init path, cwd) for eval
  meta words that could tip a candidate off that it is being evaluated."
  [fields]
  (vec
   (for [[k v] (sort-by key (select-keys fields [:prompt :arm :init :cwd]))
         :when (string? v)
         term (distinct (map (comp str/lower-case second) (re-seq leak-term-re v)))]
     {:field k :term term})))

(defn verbosity-stats
  "Compare final-report length between original and replay and report whether
  the judge picked the longer report (nil on ties or missing verdicts)."
  [original replay verdict]
  (let [orig-chars (count (or (:final original) ""))
        replay-chars (count (or (:final replay) ""))]
    {:original-chars orig-chars
     :replay-chars replay-chars
     :winner-longer? (case verdict
                       :better (> replay-chars orig-chars)
                       :worse (> orig-chars replay-chars)
                       nil)}))

(defn- default-ask
  [model system input]
  (let [r (p/shell {:in input :out :string :err :string :continue true}
                   "claude" "-p" "--output-format" "json" "--tools" "" "--setting-sources" ""
                   "--system-prompt" system "--model" model)]
    (:result (try (json/parse-string (:out r) true) (catch Exception _ {})))))

(defn- judge-once
  [brief original replay order model system ask]
  (let [[cand-a cand-b] (if (= :original-first order) [original replay] [replay original])
        input (str "# Brief\n\n" brief "\n\n" (show "Candidate A" cand-a) "\n" (show "Candidate B" cand-b))
        parsed (parse-verdict (ask model system input))
        verdict (unblind (:verdict parsed) order)]
    (assoc parsed
           :verdict verdict
           :order order
           :verbosity (verbosity-stats original replay verdict)
           :labeler (str "replay-judge:" model ":" (labels/sha8 system)))))

(defn combine-swapped
  "Combine two order-swapped pairwise passes. Agreement keeps the verdict; any
  disagreement (position-bias flip) collapses to :same with :order-flip? true."
  [p1 p2 original replay]
  (let [v1 (:verdict p1)
        v2 (:verdict p2)
        agree? (= v1 v2)
        verdict (if agree? v1 :same)]
    {:verdict verdict
     :order :swapped
     :order-flip? (not agree?)
     :critique (str "pass1 (" (name (:order p1)) "): " (:critique p1)
                    "\npass2 (" (name (:order p2)) "): " (:critique p2))
     :passes [(select-keys p1 [:order :verdict :critique])
              (select-keys p2 [:order :verdict :critique])]
     :verbosity (verbosity-stats original replay verdict)
     :labeler (:labeler p1)}))

(defn judge
  ([brief original replay] (judge brief original replay {}))
  ([brief original replay {:keys [order model swap? ask] :or {swap? true}}]
   (let [model (or model (sysenv/getenv "VARV_REPLAY_JUDGE_MODEL") (sysenv/getenv "VARV_JUDGE_MODEL") "opus")
         system (slurp judge-prompt)
         ask (or ask default-ask)]
     (if (or order (not swap?))
       (let [ord (or order (if (zero? (rand-int 2)) :original-first :replay-first))]
         (judge-once brief original replay ord model system ask))
       (let [p1 (judge-once brief original replay :original-first model system ask)
             p2 (judge-once brief original replay :replay-first model system ask)]
         (combine-swapped p1 p2 original replay))))))

(defn- replay-journal [out scratch run]
  (let [copied (fs/file out "wf-journal.edn")]
    (if (fs/exists? copied)
      copied
      (some #(let [jf (fs/file scratch "up" ".local/state" % "workflows" run "journal.edn")]
               (when (fs/exists? jf) jf))
            ["varv" "bbh"]))))

(defn grade
  [{:keys [out scratch result trace prompt old-run blocked super arm init cwd negative-control?] :as item}
   {judge? :judge :or {judge? true} :as opts}]
  (let [replay (metrics (str out "/conversation"))
        original (metrics trace)
        orig-wf-dir (fs/path (sysenv/app-dir (str (System/getProperty "user.home") "/.local/state")) "workflows")]
    (cond-> {:replay replay
             :original original
             :wf (some->> (:run result) (replay-journal out scratch) wf-outcome)
             :original-wf (some->> old-run (fs/path orig-wf-dir) (#(fs/file % "journal.edn")) wf-outcome)
             :blocked (count blocked)
             :super (frequencies (map :command super))
             :blinding-leaks (blinding-leaks {:prompt prompt :arm arm :init init :cwd cwd})
             :judge (when (and judge? replay original) (judge prompt original replay opts))}
      (or negative-control? (:negative-control? opts)) (assoc :negative-control? true))))

(defn- share [[n d]] (if (and d (pos? d)) (format "%d%% (%d/%d)" (Math/round (* 100.0 (/ n d))) n d) "-"))

(defn- row [item arm state wf m blocked verdict]
  (str "| " (str/join " | " [item arm (some-> state name) wf (:calls m) (:sh m) (share (:shell-share m)) (:errors m)
                               (some-> (:input m) (quot 1000) (str "k")) (some-> (:output m) (quot 1000) (str "k")) (:minutes m) blocked (some-> verdict name)])
       " |\n"))

(defn report
  [states]
  (let [items (sort-by key states)
        originals (distinct (keep (fn [[_ {:keys [data]}]] (when-let [g (:original data)] [(fs/file-name (:trace data)) g (:original-wf data)])) items))
        graded (filter #(= :graded (:state (val %))) items)
        arm-of (fn [[item {:keys [data]}]]
                 (or (:arm data) (second (str/split item #"/" 2)) "unknown"))]
    (str "| item | arm | state | wf | calls | sh | shell share | errors | input | output | min | blocked | verdict |\n|"
         (str/join (repeat 13 "---|")) "\n"
         (str/join (for [[t g wf] originals] (row t "original" nil wf g nil nil)))
         (str/join (for [[item {:keys [state data]}] items]
                     (row item (:arm data) state (:wf data) (:replay data) (:blocked data) (get-in data [:judge :verdict]))))
         "\n| arm | graded | shell share | calls | input | verdicts |\n|---|---|---|---|---|---|\n"
         (str/join (for [[arm xs] (sort-by key (group-by #(get-in (val %) [:data :arm]) graded))
                         :let [ms (keep #(get-in (val %) [:data :replay]) xs)
                               [n d] (reduce (fn [[a b] m] (let [[x y] (:shell-share m)] [(+ a (or x 0)) (+ b (or y 0))])) [0 0] ms)]]
                     (str "| " arm " | " (count xs) " | " (share [n d]) " | " (reduce + (keep :calls ms)) " | "
                          (quot (reduce + (keep :input ms)) 1000) "k | "
                          (pr-str (frequencies (keep #(get-in (val %) [:data :judge :verdict]) xs))) " |\n")))
         "\n| arm | assigned | graded | non-graded | order flips | winner longer | neg-ctrl | leaks |\n|---|---|---|---|---|---|---|---|\n"
         (str/join (for [[arm xs] (sort-by key (group-by arm-of items))
                         :let [assigned (count xs)
                               n-graded (count (filter #(= :graded (:state (val %))) xs))
                               non-graded (- assigned n-graded)
                               flips (count (filter #(get-in (val %) [:data :judge :order-flip?]) xs))
                               decided (filter #(some? (get-in (val %) [:data :judge :verbosity :winner-longer?])) xs)
                               longer (count (filter #(true? (get-in (val %) [:data :judge :verbosity :winner-longer?])) decided))
                               neg-ctrl (count (filter #(get-in (val %) [:data :negative-control?]) xs))
                               leaks (reduce + 0 (map #(count (get-in (val %) [:data :blinding-leaks])) xs))]]
                     (str "| " arm " | " assigned " | " n-graded " | " non-graded " | "
                          flips " | " (share [longer (count decided)]) " | " neg-ctrl " | " leaks " |\n"))))))
