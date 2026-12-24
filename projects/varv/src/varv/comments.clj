(ns varv.comments
  "The comment gate: reads a unified diff and lists the comments it adds that
  cost a reader time and tell them nothing the code does not. A comment that
  names a thread or task, narrates the edit, holds dead code, draws a banner
  or repeats the next line's names fails the gate; one that says why passes.
  Rules that need judgment, such as a stale comment or a workaround sermon, are
  left to the review's comment checklist."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]))

(def ^:private ext->lang
  (merge (zipmap ["clj" "cljs" "cljc" "bb" "edn" "scm" "el" "lisp" "fnl"] (repeat :semi))
         (zipmap ["sh" "bash" "zsh" "fish" "py" "rb" "nix" "yml" "yaml" "toml" "conf"] (repeat :hash))
         (zipmap ["js" "mjs" "cjs" "ts" "tsx" "jsx" "go" "rs" "java" "c" "h" "cc" "cpp"
                  "zig" "qnt" "kt" "swift" "scss"] (repeat :slash))))

(defn lang
  "The comment syntax of PATH: :semi, :hash or :slash, or nil for a file the
  gate does not read, such as prose or HTML."
  [path]
  (let [base (str (fs/file-name path))]
    (if (#{"Makefile" "Dockerfile" "makefile"} base)
      :hash
      (ext->lang (str/lower-case (or (fs/extension base) ""))))))

(defn- scan
  "Where LINE's comment starts in LANG as [index quote]: the index outside
  string literals, or nil, and the string still open at the line's end, or nil.
  QUOTE is the string open at its start, as a Clojure docstring spans lines."
  [lang ^String line quote]
  (let [n (count line)
        quotes (case lang :semi #{\"} #{\" \' \`})
        opens? (fn [i]
                 (let [prev-blank? (or (zero? i) (Character/isWhitespace (.charAt line (dec i))))]
                   (case lang
                     :semi (= \; (.charAt line i))
                     :hash (and (= \# (.charAt line i)) prev-blank?)
                     :slash (and prev-blank? (< (inc i) n) (= \/ (.charAt line i))
                                 (#{\/ \*} (.charAt line (inc i)))))))]
    (loop [i 0 quote quote]
      (if (>= i n)
        [nil quote]
        (let [ch (.charAt line i)]
          (cond
            (= ch \\) (recur (+ i 2) quote)
            quote (recur (inc i) (when-not (= ch quote) quote))
            (quotes ch) (recur (inc i) ch)
            (opens? i) [i nil]
            :else (recur (inc i) quote)))))))

(defn parse-line
  "LINE's comment in LANG as {:text :code}, where :text is the comment without
  its markers and :code what comes before it (blank for a whole-line comment),
  or nil when the line has no comment. QUOTE is the string open at its start."
  [lang line quote]
  (when-let [i (first (scan lang line quote))]
    (let [raw (subs line i)
          text (case lang
                 :semi (str/replace raw #"^;+" "")
                 :hash (str/replace raw #"^#+" "")
                 :slash (if (str/starts-with? raw "/*")
                          (-> raw (subs 2) (str/replace #"\*/\s*$" "") (str/replace #"^\*+" ""))
                          (str/replace raw #"^/+" "")))]
      {:text (str/trim text) :code (str/trimr (subs line 0 i))})))

(defn parse-diff
  "The new-side lines of git-format DIFF, grouped by hunk: a vector of
  {:file :line :text :added?} vectors, plus :removed, the text of every line
  the diff removes, so a comment that only moved can be told from a new one."
  [diff]
  (loop [lines (str/split-lines (or diff "")) file nil n 0 hunk nil hunks [] removed #{}]
    (let [close (fn [] (cond-> hunks (seq hunk) (conj hunk)))]
      (if-let [l (first lines)]
        (cond
          (str/starts-with? l "diff --git ") (recur (rest lines) nil 0 nil (close) removed)
          (and (nil? hunk) (str/starts-with? l "+++ ")) (recur (rest lines) (when-not (= l "+++ /dev/null") (str/replace l #"^\+\+\+ (b/)?" "")) n hunk hunks removed)
          (and (nil? hunk) (str/starts-with? l "--- ")) (recur (rest lines) file n hunk hunks removed)
          (str/starts-with? l "@@") (let [start (some-> (re-find #"^@@ -\S+ \+(\d+)" l) second parse-long)]
                                       (recur (rest lines) file (or start 1) [] (close) removed))
          (nil? hunk) (recur (rest lines) file n hunk hunks removed)
          (str/starts-with? l "+") (recur (rest lines) file (inc n) (conj hunk {:file file :line n :text (subs l 1) :added? true}) hunks removed)
          (str/starts-with? l "-") (recur (rest lines) file n hunk hunks (conj removed (str/trim (subs l 1))))
          (str/starts-with? l " ") (recur (rest lines) file (inc n) (conj hunk {:file file :line n :text (subs l 1) :added? false}) hunks removed)
          :else (recur (rest lines) file n hunk hunks removed))
        {:hunks (close) :removed removed}))))

(def ^:private keep-re
  "Comments the gate never judges: shebangs, editor and lint pragmas, licences."
  #"(?i)^(!|-\*-|copyright|spdx-|licen[cs]e|clj-kondo|eslint|prettier-ignore|@ts-|noqa|type:\s*ignore|shellcheck|nolint|pylint|rubocop|test-hygiene:|fmt:|zig fmt)")

(def ^:private task-ref-re #"\bT\d{2,5}\b|\bW\d{3,5}\b|\(f\d+\)")

(def ^:private narration-res
  [#"(?i)\b(used to be|was (changed|renamed|moved|removed|added|replaced)|this (change|commit|patch|pr)|instead of the old)\b"
   #"(?i)^(it |this )?now (uses?|returns?|takes?|calls?|handles?|does|checks?|reads?|writes?|runs?|keeps?|passes)\b"
   #"(?i)^(added|removed|changed|updated|replaced|renamed|refactored|moved) (a|an|the|this|that|support|logic|code|handling)\b"])

(def ^:private banner-re #"^[-=*#;/~_+<>|.]{4,}.*|.*[-=*#;/~_+<>|]{4,}$")

(def ^:private dead-code-re
  {:semi #"^\((def\w*|let|when|when-not|if|if-let|when-let|do|println|prn|require|ns|swap!|reset!|->>?|cond->?|fn|loop|recur|assoc|update|apply|map|for|doseq|try)\b.*\)$"
   :hash #"^(\w+=\S*|if \[.*|for \w+ in .*|echo \S.*|export \w+=\S*|import [\w.]+( as \w+)?|from [\w.]+ import [\w, ]+|def \w+\(.*\):|return( \S+)?|print\(.*\)|[\w.]+\(.*\))$"
   :slash #"^((const|let|var) [\w$]+ ?=.*;|return\b[^;]*;|import .*;|export .*[;{]|[\w.$]+\(.*\);|(if|for|while) ?\(.*\) ?\{|\})$"})

(def ^:private prose-re
  "Four plain words in a row: prose that happens to start like code, as in
  `return early so the lock is released`."
  #"\b[a-z]{2,} [a-z]{2,} [a-z]{2,} [a-z]{2,}\b")

(def ^:private stopwords
  #{"the" "and" "for" "this" "that" "with" "from" "into" "its" "are" "was" "get" "set"
    "then" "when" "all" "each" "new" "our" "out" "one" "any" "here" "now" "just" "value" "values"})

(defn- words [s] (re-seq #"[a-z][a-z0-9]*" (str/lower-case s)))

(defn- code-words
  "The words in CODE's names, split at kebab, snake and camel case."
  [code]
  (set (words (str/replace code #"([a-z0-9])([A-Z])" "$1 $2"))))

(defn restates?
  "Whether comment TEXT only repeats the names in CODE: it has at most six
  words, and each word of three letters or more that is not filler starts
  with, or is the start of, a word of CODE."
  [text code]
  (let [ws (words text)
        content (remove #(or (< (count %) 3) (stopwords %)) ws)
        cws (code-words code)
        covered? (fn [w] (some #(and (>= (count %) 3)
                                     (or (str/starts-with? w %) (str/starts-with? % w)))
                               cws))]
    (boolean (and (seq content) (<= (count ws) 6) (every? covered? content)))))

(def rules
  "Why each rule's comments go, as the gate prints it."
  {:task-ref "names a thread or task; the commit message carries that, and the comment outlives its meaning"
   :narration "narrates the edit (what changed, what it used to do); say what holds now, or put it in the commit message"
   :dead-code "is commented-out code; delete it, the history keeps it"
   :banner "is a banner; let names and structure divide the file"
   :restates "repeats the code's own names; delete it, or say why the code is this way"})

(defn judge
  "The rule comment TEXT in LANG breaks, or nil. CODE is the line it explains:
  the code before a trailing comment, else the line after a lone comment line,
  else nil (a longer block is not checked for restating)."
  [lang text code]
  (cond
    (or (str/blank? text) (re-find keep-re text)) nil
    (re-find task-ref-re text) :task-ref
    (some #(re-find % text) narration-res) :narration
    (re-matches banner-re text) :banner
    (and (re-matches (dead-code-re lang) text) (not (re-find prose-re text))) :dead-code
    (and code (restates? text code)) :restates))

(defn- hunk-findings [hunk removed]
  (let [lang (lang (:file (first hunk)))
        quotes (when lang (reductions #(second (scan lang (:text %2) %1)) nil hunk))
        parsed (mapv #(assoc %1 :comment (when lang (parse-line lang (:text %1) (when (= :semi lang) %2)))) hunk quotes)
        whole? (fn [i] (let [c (:comment (get parsed i))] (and c (str/blank? (:code c)))))]
    (when lang
      (keep-indexed
       (fn [i {:keys [comment added? text] :as l}]
         (when (and comment added? (not (removed (str/trim text))))
           (let [code (cond (not (str/blank? (:code comment))) (:code comment)
                            (or (whole? (dec i)) (whole? (inc i))) nil
                            :else (some-> (get parsed (inc i)) :text str/trim not-empty))
                 rule (judge lang (:text comment) code)]
             (when rule
               {:file (:file l) :line (:line l) :rule rule :text (:text comment)}))))
       parsed))))

(def ^:private generated-re
  "Line 1 of a file malm emit-module writes. Its comments are the emitter's, and a
  freshness check forbids editing them, so the gate does not charge them to the diff."
  #"^//! Generated by malm emit-module\b")

(defn- generated-files [hunks]
  (set (for [h hunks {:keys [file line text]} h
             :when (and (= 1 line) (re-find generated-re text))]
         file)))

(defn findings
  "The comments git-format DIFF adds that break a rule, in diff order, as
  {:file :line :rule :text}. A comment line the diff also removes only moved,
  so it is not judged; nor is a file whose line 1 is malm's generated header."
  [diff]
  (let [{:keys [hunks removed]} (parse-diff diff)
        generated (generated-files hunks)]
    (vec (mapcat #(hunk-findings % removed) (remove #(generated (:file (first %))) hunks)))))

(def landed-heads
  "The revset of what counts as landed: trunk, and a local main or master, which
  a repo with no remote has instead and which runs ahead of trunk between
  pushes. Only the root commit when there is none of them."
  "(trunk() | bookmarks(exact:main) | bookmarks(exact:master))")

(defn repo-diff
  "The diff of DIR's working copy against the newest commit under it that has
  landed (landed-heads), as
  {:diff text}, or {:skipped reason} when DIR is no jj repo or has no trunk.
  Each hunk holds its whole file, so a string open where an edit starts, such
  as a docstring, is seen from its first line."
  [dir]
  (let [jj (fn [& args] (apply p/shell {:dir (str dir) :out :string :err :string :continue true} "jj" "--no-pager" args))
        base (jj "log" "--no-graph" "-r" (str "latest(heads(::@ & ::" landed-heads "))") "-T" "if(root, \"root\", commit_id)")]
    (cond
      (not (zero? (:exit base))) {:skipped (str "no jj repo at " dir)}
      (= "root" (str/trim (:out base))) {:skipped "no trunk to diff against"}
      :else (let [d (jj "diff" "--git" "--context" "1000000" "--from" (str/trim (:out base)) "--to" "@")]
              (if (zero? (:exit d))
                {:diff (:out d)}
                {:skipped (str "jj diff failed: " (str/trim (:err d)))})))))

(defn report
  "FINDINGS as the text the gate's evidence holds and `wf comments` prints."
  [findings]
  (if (empty? findings)
    "No added comment breaks a rule.\n"
    (str (count findings) " added comment(s) to delete or rewrite. Keep a comment only when it says why: a constraint, a non-obvious consequence, a contract.\n\n"
         (str/join (for [{:keys [file line rule text]} findings]
                     (str file ":" line "  " (name rule) "\n    " text "\n    " (rules rule) "\n"))))))