(ns snabb-only
  "snabb only (T404): every script in the person's repos runs on snabb.
  findings lists what is not: a tracked .py file, a python or bb shebang,
  and a bb, babashka or python invocation (in shell code, a string a program
  runs, or a command in docs). A repo's .snabb-only file allows a few, one
  per line, each with its reason:

    GLOB [RULE...]  # why

  GLOB matches repo-relative paths (babashka.fs glob syntax); with no RULE
  it allows every rule there. An entry that allows nothing is a finding too,
  so the file stays short."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]))

(def allow-file ".snabb-only")

(def rules
  {:python-file "a Python file"
   :python-shebang "a python shebang"
   :bb-shebang "a bb shebang"
   :python-call "runs python"
   :bb-call "runs bb or babashka"
   :unused-allow "an .snabb-only entry that allows nothing"
   :bad-allow "an .snabb-only entry without a reason or with an unknown rule"})

;; Files

(defn tracked
  "DIR's tracked files, repo-relative: jj's, else git's."
  [dir]
  (let [r (p/sh {:dir (str dir) :continue true} "jj" "--no-pager" "file" "list")
        r (if (zero? (:exit r)) r (p/sh {:dir (str dir) :continue true} "git" "ls-files"))]
    (when-not (zero? (:exit r)) (throw (ex-info (str "not a jj or git repo: " dir) {:dir dir})))
    (vec (remove str/blank? (str/split-lines (:out r))))))

(defn- text
  "The file's text, or nil when it is large or binary."
  [path]
  (when (and (fs/regular-file? path) (< (fs/size path) 2000000))
    (let [s (slurp (str path))]
      (when-not (str/includes? s "\u0000") s))))

;; Rules

(def ^:private bb-word "(?:bb|babashka|fbb|fastbb)")
(def ^:private py-word "python[23]?(?:\\.\\d+)?")
(def ^:private word (str "(?:/[\\w./-]*/)?(" bb-word "|" py-word ")"))
;; Ends the program's name: not .edn, not babashka.fs, not bb-foo.
(def ^:private end "(?=$|[\\s'\")`;|&])")

(def ^:private shell-cmd
  ;; In command position: the line's start, after a separator or $( or a
  ;; backquote, or after a word that runs the next (exec, env, then, ...),
  ;; and after VAR=value assignments.
  (re-pattern (str "(?:^|[;|&(`{]|\\$\\(|\\b(?:exec|if|while|until|then|do|else|time|env|xargs|nice|command|sudo|nohup|timeout\\s+\\S+|-a\\s+\\S+|--)|!)\\s*+(?:\\w+=\\S*+\\s++)*+"
                   word end)))

(def ^:private string-cmd
  ;; A string a program runs: a command line (\"bb -cp src ...\"), the
  ;; program of an argv (\"python3\" \"-I\" ..., \"bb\" \"x.clj\"), a path to one
  ;; (\"/bin/bb\", as Scheme's (file-append babashka \"/bin/bb\")), or one looked
  ;; up (fs/which \"bb\"). Data such as [\"aa\" \"bb\"] is none of these.
  (let [w (str "(" bb-word "|" py-word ")")]
    (re-pattern (str "[\"'](?:\\S*/)?" w "\\s+-?[\\w./$-][^\"']*[\"']"
                     "|(?:[\\[(]|\\}\\s|\\b(?:sh|shell|process|exec|execl|invoke)\\s+)[\"'](?:\\S*/)?" w "[\"']\\s+[\"'(]"
                     "|[\"'][^\"'\\s]*/(?:bin|sbin)/" w "[\"']"
                     "|which\\s+[\"']" w "[\"']"))))

(def ^:private code-shell
  ;; A shell command inside a string of code: after && or || or a pipe,
  ;; $( or a backquote, or a word that runs the next (\"cd x && bb test\",
  ;; \"test-display -- bb e2e.bb\").
  (re-pattern (str "(?:&&|\\|\\||[|`]|\\$\\(|\\b(?:exec|env|xargs|then|do|nohup|(?i:usage|with|run|try):)\\s|\\s--\\s)\\s*+(?:\\w+=\\S*+\\s++)*+" word "(?=\\s++[^|\\s]|\"|$)")))

(defn- string-spans
  "The [start end) spans of LINE inside double-quoted strings (a string
  open at the line's end runs to it)."
  [line]
  (loop [i 0 open nil out []]
    (if (>= i (count line))
      (if open (conj out [open i]) out)
      (let [c (.charAt ^String line i)]
        (cond (and open (= c \\)) (recur (+ i 2) open out)
              (= c \") (if open (recur (inc i) nil (conj out [open i])) (recur (inc i) (inc i) out))
              :else (recur (inc i) open out))))))

(defn- in-string-find
  "The first match of RX in LINE that starts inside a string, as re-find
  gives it."
  [rx line]
  ;; A line this long is generated or minified, not a command.
  (when (< (count line) 2000)
    (let [spans (string-spans line) m (re-matcher rx line)]
     (loop []
       (when (.find m)
         (if (some (fn [[a b]] (and (<= a (.start m)) (< (.start m) b))) spans)
           (into [(.group m)] (map #(.group m (int %)) (range 1 (inc (.groupCount m)))))
           (recur)))))))

(def ^:private doc-cmd
  ;; A command in docs: a code line or span that starts with it, $ or not.
  (re-pattern (str "(?:^\\s*(?:\\$\\s+)?|`(?:\\$\\s+)?|<code>(?:\\$\\s+)?|<pre><code>(?:\\$\\s+)?)(?:\\w+=\\S*+\\s++)*+" word end)))

(defn- kind
  "What PATH holds, :doc, :shell or :code, by its name, or for a script
  without an extension by its shebang (S is its text)."
  [path s]
  (let [n (str (fs/file-name path)) ext (fs/extension path)]
    (cond (#{"md" "html" "txt" "org"} ext) :doc
          (or (#{"sh" "bash" "mk" "yml" "yaml"} ext) (#{"Makefile" "makefile" "GNUmakefile" "Dockerfile" "Justfile" "justfile"} n)) :shell
          (and (str/blank? ext) (re-find #"^#!\S*(?:/|\s)(?:ba|da|z)?sh\b" (or s ""))) :shell
          :else :code)))

(def ^:private lisp-exts
  "Where # starts a form (#(...), #{...}, #_), not a comment."
  #{"clj" "cljs" "cljc" "bb" "edn" "scm"})

(defn- comment? [k path line]
  (let [t (str/triml line)]
    (case k
      :shell (str/starts-with? t "#")
      :code (or (str/starts-with? t ";") (str/starts-with? t "//") (str/starts-with? t "*")
                (and (str/starts-with? t "#") (not (lisp-exts (fs/extension path)))))
      false)))

(defn- in-fence
  "For each line of a doc, whether it is inside a ``` fence or <pre>."
  [lines]
  (second (reduce (fn [[in out] l]
                    (let [t (str/trim l)
                          open? (or (str/starts-with? t "```") (str/includes? t "<pre"))
                          close? (or (str/starts-with? t "```") (str/includes? t "</pre>"))]
                      (cond (and in close?) [false (conj out true)]
                            (and (not in) (str/starts-with? t "```")) [true (conj out false)]
                            (and (not in) open? (not (str/includes? t "</pre>"))) [true (conj out true)]
                            :else [in (conj out in)])))
                  [false []] lines)))

(defn- fix-line
  "LINE with each bb, babashka or fbb it runs named snabb instead, only
  within strings in code; python is left for a person to port."
  [k line rule]
  (case rule
    :bb-shebang (str/replace line (re-pattern (str "(?<=[\\s/])" bb-word end)) "snabb")
    :bb-call (let [rx (re-pattern (str "(?<=^|[\\s;|&(`{\"'/=>]|\\$\\()" bb-word end))]
               (if (= k :code)
                 (let [spans (string-spans line)]
                   (reduce (fn [l [a b]] (str (subs l 0 a) (str/replace (subs l a b) rx "snabb") (subs l b)))
                           line (reverse spans)))
                 (str/replace line rx "snabb")))
    line))

(defn- call-rule [w] (if (str/starts-with? w "python") :python-call :bb-call))

(defn file-findings
  "The findings in one file: [{:path :line :rule :text}]."
  [path s]
  (let [lines (str/split-lines s)
        k (kind path s)
        first-line (first lines)
        shebang (when (and first-line (str/starts-with? first-line "#!")) first-line)
        fences (when (= k :doc) (in-fence lines))
        hit (fn [n rule line] {:path path :line n :rule rule :text (str/trim line)})]
    (concat
     (when (str/ends-with? path ".py") [{:path path :line 0 :rule :python-file :text ""}])
     (when shebang
       (cond (re-find (re-pattern (str "\\b" py-word end)) shebang) [(hit 1 :python-shebang shebang)]
             (re-find (re-pattern (str "[\\s/]" bb-word end)) shebang) [(hit 1 :bb-shebang shebang)]))
     (for [[i line] (map-indexed vector lines)
           :when (not (and shebang (zero? i)))
           :when (not (comment? k path line))
           :let [m (case k
                     :shell (or (re-find shell-cmd line) (re-find string-cmd line))
                     :code (or (re-find string-cmd line) (in-string-find code-shell line))
                     :doc (when (or (nth fences i) (str/includes? line "`") (str/includes? line "<code>")
                                ;; Markdown's indented code block.
                                 (and (= "md" (fs/extension path)) (re-find #"^(?: {4}|\t)" line)))
                            (re-find doc-cmd line)))]
           :when m]
       (hit (inc i) (call-rule (some identity (rest m))) line)))))

;; Allowlist

(defn allowlist
  "DIR's .snabb-only as [{:line :glob :rules :why}]."
  [dir]
  (let [f (fs/path dir allow-file)]
    (when (fs/exists? f)
      (vec (for [[i l] (map-indexed vector (str/split-lines (slurp (str f))))
                 :let [[spec why] (str/split l #"#" 2)
                       [glob & rs] (str/split (str/trim spec) #"\s+")]
                 :when (not (str/blank? spec))]
             {:line (inc i) :glob glob :rules (set (map keyword rs)) :why (some-> why str/trim not-empty)})))))

(defn- allows? [{:keys [glob rules]} {:keys [path rule]}]
  (and (or (empty? rules) (rules rule))
       (or (= glob path)
           (.matches (.getPathMatcher (java.nio.file.FileSystems/getDefault) (str "glob:" glob))
                     (fs/path path)))))

(defn findings
  "DIR's findings, the allowed ones dropped, with the allowlist's own."
  [dir]
  (let [files (tracked dir)
        all (vec (mapcat (fn [f] (if-let [s (text (fs/path dir f))]
                                   (file-findings f s)
                                   (when (str/ends-with? f ".py") [{:path f :line 0 :rule :python-file :text ""}])))
                         files))
        allow (allowlist dir)]
    (vec (concat
          (remove (fn [x] (some #(allows? % x) allow)) all)
          (for [{:keys [line glob why] rs :rules} allow
                :when (or (nil? why) (some #(not (contains? rules %)) rs))]
            {:path allow-file :line line :rule :bad-allow :text glob})
          (for [{:keys [line glob] :as a} allow
                :when (not-any? #(allows? a %) all)]
            {:path allow-file :line line :rule :unused-allow :text glob})))))

(defn fix!
  "Rewrites DIR's bb shebangs and invocations to snabb, in the lines the
  findings name; returns the findings it fixed."
  [dir findings]
  (let [fixable (filter #(#{:bb-shebang :bb-call} (:rule %)) findings)]
    (doseq [[path fs] (group-by :path fixable)
            :let [f (str (fs/path dir path))
                  s (slurp f)
                  nl (if (str/ends-with? s "\n") "\n" "")
                  lines (vec (str/split-lines s))
                  lines (reduce (fn [ls {:keys [line rule]}] (update ls (dec line) #(fix-line (kind path s) % rule))) lines fs)]]
      (spit f (str (str/join "\n" lines) nl)))
    (vec fixable)))

(defn render [findings]
  (for [{:keys [path line rule text]} findings]
    (str path (when (pos? line) (str ":" line)) ": " (rules rule) (when (seq text) (str ": " text)))))
