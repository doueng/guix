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
  "The cost and tool use of a conversation and those it rolled over into:
  {:calls :sh :shell-share [n d] :errors :input :output :minutes :final}."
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
  "\"done\", \"abandoned\" or \"<phase> (active)\" from a wf journal."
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

(defn judge
  "Blinded pairwise comparison of ORIGINAL and REPLAY for BRIEF. Randomizes
  Candidate A / Candidate B order (unless :order is passed) so the judge never
  knows which run is original vs replay. VARV_REPLAY_JUDGE_MODEL (or
  VARV_JUDGE_MODEL) selects the judge model, default opus."
  ([brief original replay] (judge brief original replay {}))
  ([brief original replay {:keys [order model]}]
   (let [order (or order (if (zero? (rand-int 2)) :original-first :replay-first))
         [cand-a cand-b] (if (= :original-first order) [original replay] [replay original])
         model (or model (sysenv/getenv "VARV_REPLAY_JUDGE_MODEL") (sysenv/getenv "VARV_JUDGE_MODEL") "opus")
         system (slurp judge-prompt)
         r (p/shell {:in (str "# Brief\n\n" brief "\n\n" (show "Candidate A" cand-a) "\n" (show "Candidate B" cand-b))
                     :out :string :err :string :continue true}
                    "claude" "-p" "--output-format" "json" "--tools" "" "--setting-sources" ""
                    "--system-prompt" system "--model" model)
         parsed (parse-verdict (:result (try (json/parse-string (:out r) true) (catch Exception _ {}))))]
     (assoc parsed
            :verdict (unblind (:verdict parsed) order)
            :order order
            :labeler (str "replay-judge:" model ":" (labels/sha8 system))))))

(defn- replay-journal [out scratch run]
  (let [copied (fs/file out "wf-journal.edn")]
    (if (fs/exists? copied)
      copied
      (some #(let [jf (fs/file scratch "up" ".local/state" % "workflows" run "journal.edn")]
               (when (fs/exists? jf) jf))
            ["varv" "bbh"]))))

(defn grade
  "Grade a finished item's DATA against its recorded original. {:judge false} skips the judge."
  [{:keys [out scratch result trace prompt old-run blocked super]} {judge? :judge :or {judge? true} :as opts}]
  (let [replay (metrics (str out "/conversation"))
        original (metrics trace)
        orig-wf-dir (fs/path (sysenv/app-dir (str (System/getProperty "user.home") "/.local/state")) "workflows")]
    {:replay replay
     :original original
     :wf (some->> (:run result) (replay-journal out scratch) wf-outcome)
     :original-wf (some->> old-run (fs/path orig-wf-dir) (#(fs/file % "journal.edn")) wf-outcome)
     :blocked (count blocked)
     :super (frequencies (map :command super))
     :judge (when (and judge? replay original) (judge prompt original replay opts))}))

(defn- share [[n d]] (if (and d (pos? d)) (format "%d%% (%d/%d)" (Math/round (* 100.0 (/ n d))) n d) "-"))

(defn- row [item arm state wf m blocked verdict]
  (str "| " (str/join " | " [item arm (some-> state name) wf (:calls m) (:sh m) (share (:shell-share m)) (:errors m)
                               (some-> (:input m) (quot 1000) (str "k")) (some-> (:output m) (quot 1000) (str "k")) (:minutes m) blocked (some-> verdict name)])
       " |\n"))

(defn report
  "Markdown: a row per original and per replay item, then a per-arm summary."
  [states]
  (let [items (sort-by key states)
        originals (distinct (keep (fn [[_ {:keys [data]}]] (when-let [g (:original data)] [(fs/file-name (:trace data)) g (:original-wf data)])) items))
        graded (filter #(= :graded (:state (val %))) items)]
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
                          (pr-str (frequencies (keep #(get-in (val %) [:data :judge :verdict]) xs))) " |\n"))))))
