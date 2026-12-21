(ns varv.prereview
  "The lint `wf review` runs before it starts a reviewer. The review's
  checklists make some mechanical rules blocking, and a model review takes
  minutes to fail on one, so a script checks them first: the comment rules
  (varv.comments) and the testing policy's bans on a new Thread/sleep in a
  test, ok marker or not, and on a new with-redefs without one. It reads the
  run's repo diff and every git-format diff in the evidence directory, as a
  change to a second repo reaches the reviewer that way."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [varv.comments :as comments]))

(def rules
  "Why each test rule's lines go, as the lint prints it."
  {:thread-sleep "adds Thread/sleep to a test; the testing policy bans it, ok marker or not: wait on an event or use a virtual clock"
   :with-redefs "adds with-redefs to a test; mock only an external-transport seam, marked `; test-hygiene: ok, <reason>`"})

(defn test-file?
  "Whether PATH is a Clojure or babashka test: it sits under a test/ directory
  or its name ends in _test or _e2e, or is test.bb."
  [path]
  (boolean (and (= :semi (comments/lang path))
                (re-find #"(^|/)tests?/|_(test|e2e)\.\w+$|(^|/)test\.bb$" path))))

(defn- code-of
  "LINE's code with its string literals and comment removed, and the string
  still open at its end. QUOTE is the string open at its start."
  [^String line quote]
  (let [n (count line) sb (StringBuilder.)]
    (loop [i 0 quote quote]
      (if (>= i n)
        [(str sb) quote]
        (let [ch (.charAt line i)]
          (cond
            quote (cond (= ch \\) (recur (+ i 2) quote)
                        (= ch \") (recur (inc i) nil)
                        :else (recur (inc i) quote))
            (= ch \\) (do (.append sb ch) (when (< (inc i) n) (.append sb (.charAt line (inc i)))) (recur (+ i 2) nil))
            (= ch \") (recur (inc i) ch)
            (= ch \;) [(str sb) nil]
            :else (do (.append sb ch) (recur (inc i) nil))))))))

(def ^:private ok-marker-re #";\s*test-hygiene:\s*ok,\s*\S+")
(def ^:private sleep-re #"\((?:java\.lang\.)?Thread/sleep(?=[\s\(]|$)")
(def ^:private redefs-re #"\((?:[a-zA-Z0-9._-]+/)?with-redefs(?:-fn)?(?=[\s\[\{]|$)")

(defn- hunk-test-findings [hunk removed]
  (let [file (:file (first hunk))]
    (when (and file (test-file? file))
      (let [codes (rest (reductions (fn [[_ q] l] (code-of (:text l) q)) [nil nil] hunk))]
        (for [[i [l [code]]] (map-indexed vector (map vector hunk codes))
              :when (and (:added? l) (not (removed (str/trim (:text l)))))
              :let [marked? (or (re-find ok-marker-re (:text l))
                                (some->> (get hunk (dec i)) :text (re-find ok-marker-re)))]
              rule [(when (re-find sleep-re code) :thread-sleep)
                    (when (and (re-find redefs-re code) (not marked?)) :with-redefs)]
              :when rule]
          {:file file :line (:line l) :rule rule :text (str/trim (:text l))})))))

(defn test-findings
  "The test lines git-format DIFF adds that the testing policy bans, as
  {:file :line :rule :text}. A line the diff also removes only moved."
  [diff]
  (let [{:keys [hunks removed]} (comments/parse-diff diff)]
    (vec (mapcat #(hunk-test-findings % removed) hunks))))

(defn findings
  "What git-format DIFF adds that breaks a comment or test rule."
  [diff]
  (into (comments/findings diff) (test-findings diff)))

(defn sources
  "The diffs a review judges, as [name text] pairs: the repo at CWD against
  its trunk, and each .diff or .patch file under EVIDENCE."
  [cwd evidence]
  (let [{:keys [diff]} (comments/repo-diff cwd)]
    (cond-> []
      diff (conj ["repo diff" diff])
      (and evidence (fs/exists? evidence))
      (into (for [f (sort (map str (fs/glob evidence "**.{diff,patch}")))]
              [(str (fs/relativize evidence f)) (slurp f)])))))

(defn lint
  "The findings of the diffs in SOURCES, each tagged with its :source, and the
  report that names them, as {:findings :report}."
  [sources]
  (let [found (vec (for [[src d] sources f (findings d)] (assoc f :source src)))]
    {:findings found
     :report (str/join
              (for [{:keys [source file line rule text]} found]
                (str source "  " file ":" line "  " (name rule) "\n    " text "\n    "
                     (or (comments/rules rule) (rules rule)) "\n")))}))
