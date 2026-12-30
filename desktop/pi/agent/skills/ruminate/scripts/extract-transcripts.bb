#!/usr/bin/env snabb
;; Extract recent user messages and error signals from Claude Code and Antigravity
;; transcripts into bounded batch files for /ruminate analysis.

(ns ruminate.extract
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]))

(defn usage []
  (println "Usage: extract-transcripts.bb [--days N] [--batches K] [--claude-dir DIR] [--agy-dir DIR] --out DIR")
  (println "  Extracts recent user turns from Claude Code (~/.claude/projects) and")
  (println "  Antigravity (~/.gemini/antigravity-cli/brain) into K batch markdown files."))

(defn parse-args [args]
  (loop [[a & more] args opts {:days 14 :batches 4
                               :claude-dir (str (fs/home) "/.claude/projects")
                               :agy-dir (str (fs/home) "/.gemini/antigravity-cli/brain")}]
    (cond
      (nil? a) opts
      (or (= "-h" a) (= "--help" a)) (assoc opts :help? true)
      (= "--days" a) (recur (rest more) (assoc opts :days (parse-long (first more))))
      (= "--batches" a) (recur (rest more) (assoc opts :batches (max 1 (parse-long (first more)))))
      (= "--claude-dir" a) (recur (rest more) (assoc opts :claude-dir (first more)))
      (= "--agy-dir" a) (recur (rest more) (assoc opts :agy-dir (first more)))
      (= "--out" a) (recur (rest more) (assoc opts :out (first more)))
      :else (recur more opts))))

(defn- clip [s n]
  (let [s (-> (str s) (str/replace #"\s+" " ") str/trim)]
    (if (> (count s) n) (str (subs s 0 n) "...") s)))

(defn- extract-text [content]
  (cond
    (string? content) content
    (sequential? content)
    (->> content
         (keep (fn [b]
                 (cond
                   (string? b) b
                   (and (map? b) (= "text" (:type b))) (:text b)
                   (and (map? b) (:text b)) (:text b)
                   :else nil)))
         (str/join "\n"))
    :else ""))

(defn parse-claude-jsonl
  "Extract concise user turns from a Claude Code session JSONL file."
  [path]
  (let [lines (try (str/split-lines (slurp (str path))) (catch Exception _ []))]
    (vec
     (keep (fn [line]
             (when-let [obj (try (json/parse-string line true) (catch Exception _ nil))]
               (let [role (or (get-in obj [:message :role]) (:type obj))
                     txt (extract-text (or (get-in obj [:message :content]) (:content obj)))]
                 (when (and (= "user" role) (not (str/blank? txt))
                            (not (str/starts-with? (str/triml txt) "<command-")))
                   {:source :claude :text (clip txt 400)}))))
           lines))))

(defn parse-agy-jsonl
  "Extract concise user turns from an Antigravity compact transcript.jsonl file."
  [path]
  (let [lines (try (str/split-lines (slurp (str path))) (catch Exception _ []))]
    (vec
     (keep (fn [line]
             (when-let [obj (try (json/parse-string line true) (catch Exception _ nil))]
               (let [txt (or (get-in obj [:userInput :userResponse])
                             (get-in obj [:user_input :user_response])
                             (when (= "user" (:role obj)) (extract-text (:content obj))))]
                 (when (and (string? txt) (not (str/blank? txt)))
                   {:source :agy :text (clip txt 400)}))))
           lines))))

(defn recent-files [dir glob-pat cutoff-ms]
  (if (and dir (fs/directory? dir))
    (->> (fs/glob dir glob-pat)
         (filter fs/regular-file?)
         (filter #(>= (fs/file-time->millis (fs/last-modified-time %)) cutoff-ms))
         (sort-by #(fs/file-time->millis (fs/last-modified-time %)))
         reverse
         vec)
    []))

(defn extract-all!
  [{:keys [days batches claude-dir agy-dir out]}]
  (when-not out
    (binding [*out* *err*] (println "extract-transcripts: --out DIR is required"))
    (System/exit 2))
  (let [cutoff (- (System/currentTimeMillis) (* (long days) 86400000))
        claude-files (recent-files claude-dir "**/*.jsonl" cutoff)
        agy-files (recent-files agy-dir "*/.system_generated/logs/transcript.jsonl" cutoff)
        sessions (vec
                  (concat
                   (for [f claude-files
                         :let [turns (parse-claude-jsonl f)]
                         :when (seq turns)]
                     {:kind :claude :id (str (fs/file-name f)) :turns turns})
                   (for [f agy-files
                         :let [turns (parse-agy-jsonl f)]
                         :when (seq turns)]
                     {:kind :agy :id (str (fs/file-name (fs/parent (fs/parent (fs/parent f))))) :turns turns})))
        batch-dir (fs/path out "batches")
        _ (fs/create-dirs batch-dir)
        buckets (if (empty? sessions)
                  []
                  (partition-all (max 1 (long (Math/ceil (/ (count sessions) (double batches))))) sessions))]
    (doseq [[idx grp] (map-indexed vector buckets)
            :let [f (str (fs/path batch-dir (format "batch_%02d.md" (inc idx))))
                  body (str/join
                        "\n\n"
                        (for [{:keys [kind id turns]} grp]
                          (str "## [" (name kind) "] " id "\n"
                               (str/join "\n" (map-indexed (fn [i t] (str (inc i) ". " (:text t))) turns)))))]]
      (spit f (str body "\n")))
    (println (format "extracted %d sessions (%d claude, %d agy) into %d batch(es) under %s"
                     (count sessions) (count claude-files) (count agy-files) (count buckets) (str batch-dir)))))

(when (= *file* (System/getProperty "babashka.file"))
  (let [opts (parse-args *command-line-args*)]
    (if (:help? opts)
      (do (usage) (System/exit 0))
      (extract-all! opts))))
