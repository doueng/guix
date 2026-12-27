(ns checks.common
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [clojure.string :as str])
  (:import (java.nio.file FileSystems)))

(def root (str (fs/parent (fs/parent (fs/parent (fs/parent (fs/absolutize *file*)))))))

(defn sh [& args]
  (let [[opts args] (if (map? (first args)) [(first args) (rest args)] [{} args])]
    (apply p/shell (merge {:dir root :out :string :err :string :continue true} opts) args)))

(def terminal-var
  #"^(TERM_PROGRAM|TERM_PROGRAM_VERSION|MUX|KAJ_.*|SEGEL_.*|VELA_.*|GHOSTTY_.*)$")

(defn hermetic-env [& [extra]]
  (merge (into {} (remove (fn [[k _]] (re-matches terminal-var k))) (System/getenv)) extra))

(defn lines [s] (remove str/blank? (str/split-lines (or s ""))))

(defn tracked-files []
  (let [{:keys [exit out err]} (sh "jj" "file" "list")]
    (when-not (zero? exit) (throw (ex-info (str "jj file list failed: " err) {})))
    (lines out)))

(defn changed-files [rev]
  (let [{:keys [exit out err]} (sh "jj" "diff" "--name-only" "-r" rev)]
    (when-not (zero? exit) (throw (ex-info (str "jj diff failed: " err) {})))
    (lines out)))

(defn matcher [glob]
  (let [m (.getPathMatcher (FileSystems/getDefault) (str "glob:" glob))]
    (fn [path] (.matches m (fs/path path)))))

(defn rules []
  (:rules (edn/read-string (slurp (str root "/desktop/build/checks/checks.edn")))))

(defn matching-rules [rules path]
  (filter (fn [{:keys [paths]}] (some #((matcher %) path) paths)) rules))

(defn make-targets []
  (->> (str/split-lines (slurp (str root "/Makefile")))
       (keep #(second (re-find #"^([A-Za-z][A-Za-z0-9_-]*)\s*:(?!=)" %)))
       set))

(defn make-target-of [cmd]
  (second (re-find #"^make ([A-Za-z0-9_-]+)" cmd)))

(defn rule-commands [rule]
  (concat (:lint rule) (:checks rule) (:slow rule)))

(defn makefile-problems []
  (let [mk (slurp (str root "/Makefile"))
        phony (-> (re-find #"(?s)\.PHONY:(.*?)(?<!\\)\n" mk) second
                  (str/replace "\\" " ") str/trim (str/split #"\s+") set)
        help (set (map second (re-seq #"@echo '([a-z0-9-]+) " mk)))
        targets (make-targets)
        agents (slurp (str root "/AGENTS.md"))
        make-doc (let [p (str root "/docs/make-commands.html")]
                   (when (fs/regular-file? p) (slurp p)))
        cmds (concat (map second (re-seq #"`(make [a-z0-9-]+)" agents))
                     (mapcat rule-commands (rules)))]
    (concat
     (for [t (sort (disj phony "help")) :when (not (help t))]
       (str "Makefile: .PHONY target " t " has no line in make help"))
     (for [t (sort (remove phony (filter help targets)))]
       (str "Makefile: " t " is in make help but not .PHONY"))
     (for [t (sort (remove targets (into phony help)))]
       (str "Makefile: " t " is in .PHONY or make help but has no rule"))
     (when make-doc
       (for [t (sort (disj phony "help"))
             :when (not (or (str/includes? make-doc (str "<code>" t "</code>"))
                            (str/includes? make-doc (str "make " t))))]
         (str "docs/make-commands.html: missing Makefile target " t)))
     (for [cmd (distinct cmds)
           :let [t (make-target-of cmd)]
           :when (and t (not (targets t)))]
       (str "`" cmd "` names a missing Makefile target")))))

(defn rule-problems [files]
  (for [{:keys [name paths]} (rules)
        glob paths
        :when (not-any? (matcher glob) files)]
    (str "checks.edn rule " name ": " glob " matches no tracked file")))

(defn uncovered-code [files]
  (let [rs (remove #(= "lint" (:name %)) (rules))]
    (->> files
         (filter #(and (re-find #"^(modules|desktop/(bin|lib|build))/|^desktop/[^/]+\.scm$" %)
                       (not (re-find #"\.(md|html|txt|png|svg|jpg)$" %))))
         (remove #(seq (matching-rules rs %)))
         sort)))

(defn sha256 [& parts]
  (let [md (java.security.MessageDigest/getInstance "SHA-256")]
    (doseq [p parts] (.update md (if (string? p) (.getBytes ^String p "UTF-8") ^bytes p)))
    (format "%064x" (BigInteger. 1 (.digest md)))))

(defn cache-dir []
  (fs/path (or (System/getenv "XDG_CACHE_HOME") (str (fs/home) "/.cache")) "guix-lint"))

(defn stamp-path
  ([name] (stamp-path (cache-dir) name))
  ([dir name] (fs/path dir name)))

(defn files-key [seed own]
  (apply sha256 seed
         (mapcat (fn [f] [f (sha256 (fs/read-all-bytes (str root "/" f)))])
                 (sort (distinct own)))))

(defn command-files [rules files cmd]
  (let [matchers (map matcher (distinct (mapcat :paths (filter #(some #{cmd} (rule-commands %)) rules))))]
    (filter (fn [f] (some #(% f) matchers)) files)))

(defn toolchain
  "What the dirs of PATH resolve to: a profile's store path changes with any
  package in it. Without it in the key, tests broken by a new jj and a new snabb
  still read as passed, then failed the next Worker to touch their files."
  [path]
  (str/join ":" (map #(if (fs/exists? %) (str (fs/real-path %)) %) (str/split path #":"))))

(defn command-stamp
  ([rules files cmd] (command-stamp rules files cmd (str (System/getenv "PATH"))))
  ([rules files cmd path]
   (str "test-" (files-key (apply str cmd (toolchain path) (map pr-str (filter #(some #{cmd} (rule-commands %)) rules)))
                           (command-files rules files cmd)))))

(def ^:private uncacheable-cmd-rx
  #"(\$\{?(VARV_CHECKOUT|SEGEL_DIR|PI_SCI)|\$HOME/projects/|~/\.guix-home|--live\b|make builder\b|pq/check\.bb|second-brain-push\b|jobhunt scan\b|update\.bb --check|survive\.bb\b|desktop/bin/doctor\b)")

(defn cacheable? [rules cmd]
  (let [owners (filter #(some #{cmd} (rule-commands %)) rules)]
    (and (not= cmd "make lint")
         (not (re-find uncacheable-cmd-rx cmd))
         (every? #(not (false? (:cache %))) owners))))

(def ^:private stamp-lock (Object.))

(defn write-stamp!
  ([name prefix keep-n] (write-stamp! (cache-dir) name prefix keep-n))
  ([dir name prefix keep-n]
   (locking stamp-lock
     (let [p (stamp-path dir name)
           parent (fs/parent p)]
       (fs/create-dirs parent)
       (spit (str p) "")
       (when keep-n
         (let [matching (filter #(str/starts-with? (str (fs/file-name %)) prefix) (fs/list-dir parent))
               with-time (keep (fn [f] (try [f (.toMillis (fs/last-modified-time f))] (catch Exception _ nil))) matching)]
           (doseq [[old _] (drop keep-n (sort-by (comp - second) with-time))]
             (try (fs/delete-if-exists old) (catch Exception _ nil)))))))))
