(ns snabb-only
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

(defn tracked [dir]
  (let [r (p/sh {:dir (str dir) :continue true} "jj" "--no-pager" "file" "list" ".")
        r (if (zero? (:exit r)) r (p/sh {:dir (str dir) :continue true} "git" "ls-files"))]
    (when-not (zero? (:exit r)) (throw (ex-info (str "not a jj or git repo: " dir) {:dir dir})))
    (vec (remove str/blank? (str/split-lines (:out r))))))

(defn- text [path]
  (when (and (fs/regular-file? path) (< (fs/size path) 2000000))
    (let [s (slurp (str path))]
      (when-not (str/includes? s "\u0000") s))))

(def ^:private bb-word "(?:bb|babashka)")
(def ^:private py-word "python[23]?(?:\\.\\d+)?")
(def ^:private word (str "(?:/[\\w./-]*/)?(" bb-word "|" py-word ")"))
(def ^:private end "(?=$|[\\s'\")`;|&])")

(def ^:private shell-cmd
  (re-pattern (str "(?:^|[;|&(`{]|\\$\\(|\\b(?:exec|if|while|until|then|do|else|time|env|xargs|nice|command|sudo|nohup|timeout\\s+\\S+|-a\\s+\\S+|--)|!)\\s*+(?:\\w+=\\S*+\\s++)*+"
                   word end)))

(def ^:private string-cmd
  (let [w (str "(" bb-word "|" py-word ")")]
    (re-pattern (str "[\"'](?:\\S*/)?" w "\\s+-?[\\w./$-][^\"']*[\"']"
                     "|(?:[\\[(]|\\}\\s|\\b(?:sh|shell|process|exec|execl|invoke|step!)\\s+)[\"'](?:\\S*/)?" w "[\"']\\s+[\"'(]"
                     "|[\"'][^\"'\\s]*/(?:bin|sbin)/" w "[\"']"
                     "|which\\s+[\"']" w "[\"']"))))

(def ^:private code-shell
  (re-pattern (str "(?:(?:^|(?<=\"))(?:\\w+=(?:\\$\\([^)]*\\)|\\S)*+\\s++)++|(?:&&|\\|\\||[|`]|\\$\\(|\\b(?:exec|env|xargs|then|do|nohup|(?i:usage|with|run|try):)\\s|\\s--\\s)\\s*+(?:\\w+=(?:\\$\\([^)]*\\)|\\S)*+\\s++)*+)" word "(?=\\s++[^|\\s]|\"|$)")))

(defn- string-spans [line]
  (loop [i 0 open nil out []]
    (if (>= i (count line))
      (if open (conj out [open i]) out)
      (let [c (.charAt ^String line i)]
        (cond (and open (= c \\)) (recur (+ i 2) open out)
              (= c \") (if open (recur (inc i) nil (conj out [open i])) (recur (inc i) (inc i) out))
              :else (recur (inc i) open out))))))

(defn- in-string-find [rx line]
  (when (< (count line) 2000)
    (let [spans (string-spans line) m (re-matcher rx line)]
     (loop []
       (when (.find m)
         (if (some (fn [[a b]] (and (<= a (.start m)) (< (.start m) b))) spans)
           (into [(.group m)] (map #(.group m (int %)) (range 1 (inc (.groupCount m)))))
           (recur)))))))

(def ^:private doc-exts #{"md" "markdown" "html" "htm" "txt" "org" "rst" "adoc"})

(def ^:private lisp-exts #{"clj" "cljs" "cljc" "bb" "edn" "scm"})

(defn kind [path s]
  (let [n (str (fs/file-name path)) ext (fs/extension path)
        shebang (re-find #"^#!.*" (or s ""))]
    (cond (and shebang (re-find #"^#!\S*(?:/|\s)(?:ba|da|z)?sh\b" shebang)) :shell
          (and shebang (re-find (re-pattern (str "[\\s/](?:snabb|guile|" bb-word ")" end)) shebang)) :lisp
          shebang :code
          (doc-exts ext) :doc
          (or (#{"sh" "bash" "mk" "yml" "yaml"} ext) (#{"Makefile" "makefile" "GNUmakefile" "Dockerfile" "Justfile" "justfile"} n)) :shell
          (lisp-exts ext) :lisp
          :else :code)))

(defn- comment? [k line]
  (let [t (str/triml line)]
    (case k
      :shell (str/starts-with? t "#")
      :lisp (or (str/starts-with? t ";") (str/starts-with? t "//") (str/starts-with? t "*"))
      :code (or (str/starts-with? t ";") (str/starts-with? t "//") (str/starts-with? t "*") (str/starts-with? t "#"))
      false)))

(defn- fix-line [k line rule]
  (case rule
    :bb-shebang (str/replace line (re-pattern (str "(?<=[\\s/])" bb-word end)) "snabb")
    :bb-call (let [rx (re-pattern (str "(?<=^|[\\s;|&(`{\"'/=>]|\\$\\()" bb-word end))]
               (if (#{:code :lisp} k)
                 (let [spans (string-spans line)]
                   (reduce (fn [l [a b]] (str (subs l 0 a) (str/replace (subs l a b) rx "snabb") (subs l b)))
                           line (reverse spans)))
                 (str/replace line rx "snabb")))
    line))

(defn- call-rule [w] (if (str/starts-with? w "python") :python-call :bb-call))

(defn file-findings [path s]
  (let [lines (str/split-lines s)
        k (kind path s)
        first-line (first lines)
        shebang (when (and first-line (str/starts-with? first-line "#!")) first-line)
        hit (fn [n rule line] {:path path :line n :rule rule :text (str/trim line)})]
    (concat
     (when (str/ends-with? path ".py") [{:path path :line 0 :rule :python-file :text ""}])
     (when shebang
       (cond (re-find (re-pattern (str "\\b" py-word end)) shebang) [(hit 1 :python-shebang shebang)]
             (re-find (re-pattern (str "[\\s/]" bb-word end)) shebang) [(hit 1 :bb-shebang shebang)]))
     (for [[i line] (when (not= k :doc) (map-indexed vector lines))
           :when (not (and shebang (zero? i)))
           :when (< (count line) 2000)
           :when (not (comment? k line))
           :let [m (case k
                     :shell (or (re-find shell-cmd line) (re-find string-cmd line))
                     (:code :lisp) (or (re-find string-cmd line) (in-string-find code-shell line)))]
           :when m]
       (hit (inc i) (call-rule (some identity (rest m))) line)))))

(defn allowlist [dir]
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

(defn findings-for-files
  "Check only FILES in DIR against the repo allowlist (skips whole-repo
  :unused-allow validation unless .snabb-only itself is in FILES)."
  [dir files]
  (let [all (vec (mapcat (fn [f] (if-let [s (text (fs/path dir f))]
                                   (file-findings f s)
                                   (when (str/ends-with? f ".py") [{:path f :line 0 :rule :python-file :text ""}])))
                         files))
        allow (allowlist dir)]
    (vec (concat
          (remove (fn [x] (some #(allows? % x) allow)) all)
          (when (some #{allow-file} files)
            (for [{:keys [line glob why] rs :rules} allow
                  :when (or (nil? why) (some #(not (contains? rules %)) rs))]
              {:path allow-file :line line :rule :bad-allow :text glob}))))))

(defn findings [dir]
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

(defn fix! [dir findings]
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
