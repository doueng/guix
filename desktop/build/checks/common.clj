(ns checks.common
  "Shared by lint.bb and affected.bb. Paths are relative to the repo root."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [clojure.string :as str])
  (:import (java.nio.file FileSystems)))

(def root (str (fs/parent (fs/parent (fs/parent (fs/parent (fs/absolutize *file*)))))))

(defn sh
  "Runs ARGS in the repo root, or with an options map first, in its :dir."
  [& args]
  (let [[opts args] (if (map? (first args)) [(first args) (rest args)] [{} args])]
    (apply p/shell (merge {:dir root :out :string :err :string :continue true} opts) args)))

(def terminal-var
  "Variables that say which terminal, multiplexer or segel session a process
  runs in. A test run from a Rex pane would inherit them (T228)."
  #"^(TERM_PROGRAM|TERM_PROGRAM_VERSION|MUX|REX_.*|SEGEL_.*|VELA_.*|BRYGGA_.*|GHOSTTY_.*)$")

(defn hermetic-env
  "The process environment without terminal-var, plus EXTRA: what a test sees
  in a plain shell, wherever make test runs. Tests that need a context set it."
  [& [extra]]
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

(defn make-targets
  "Targets defined in the Makefile, explicit rules only."
  []
  (->> (str/split-lines (slurp (str root "/Makefile")))
       (keep #(second (re-find #"^([A-Za-z][A-Za-z0-9_-]*)\s*:(?!=)" %)))
       set))

(defn make-target-of
  "The target in a check command such as `make lint`, or nil."
  [cmd]
  (second (re-find #"^make ([A-Za-z0-9_-]+)" cmd)))

(defn rule-commands
  "Every command RULE lists: the ones make lint runs (:lint), make test (:checks)
  and make verify (:slow)."
  [rule]
  (concat (:lint rule) (:checks rule) (:slow rule)))

(defn makefile-problems
  "Where the Makefile's .PHONY, make help, AGENTS.md and checks.edn disagree
  about targets (lint's makefile step; make doctor shows them too)."
  []
  (let [mk (slurp (str root "/Makefile"))
        phony (-> (re-find #"(?s)\.PHONY:(.*?)(?<!\\)\n" mk) second
                  (str/replace "\\" " ") str/trim (str/split #"\s+") set)
        help (set (map second (re-seq #"@echo '([a-z0-9-]+) " mk)))
        targets (make-targets)
        agents (slurp (str root "/AGENTS.md"))
        cmds (concat (map second (re-seq #"`(make [a-z0-9-]+)" agents))
                     (mapcat rule-commands (rules)))]
    (concat
     (for [t (sort (disj phony "help")) :when (not (help t))]
       (str "Makefile: .PHONY target " t " has no line in make help"))
     (for [t (sort (remove phony (filter help targets)))]
       (str "Makefile: " t " is in make help but not .PHONY"))
     (for [t (sort (remove targets (into phony help)))]
       (str "Makefile: " t " is in .PHONY or make help but has no rule"))
     (for [cmd (distinct cmds)
           :let [t (make-target-of cmd)]
           :when (and t (not (targets t)))]
       (str "`" cmd "` names a missing Makefile target")))))

(defn rule-problems
  "checks.edn globs that match none of FILES (tracked paths)."
  [files]
  (for [{:keys [name paths]} (rules)
        glob paths
        :when (not-any? (matcher glob) files)]
    (str "checks.edn rule " name ": " glob " matches no tracked file")))

(defn uncovered-code
  "Code among FILES (scripts, libraries, tests and Scheme) that no behavioral
  checks.edn rule covers (excluding the catch-all `lint` rule), so make test
  never runs a check for a change to it."
  [files]
  (let [rs (remove #(= "lint" (:name %)) (rules))]
    (->> files
         (filter #(and (re-find #"^(modules|desktop/(bin|lib|build))/|^desktop/[^/]+\.scm$" %)
                       (not (re-find #"\.(md|html|txt|png|svg|jpg)$" %))))
         (remove #(seq (matching-rules rs %)))
         sort)))

(defn sha256
  "Hex SHA-256 of PARTS (strings or byte arrays)."
  [& parts]
  (let [md (java.security.MessageDigest/getInstance "SHA-256")]
    (doseq [p parts] (.update md (if (string? p) (.getBytes ^String p "UTF-8") ^bytes p)))
    (format "%064x" (BigInteger. 1 (.digest md)))))

(defn cache-dir []
  (fs/path (or (System/getenv "XDG_CACHE_HOME") (str (fs/home) "/.cache")) "guix-lint"))

(defn stamp-path [name]
  (fs/path (cache-dir) name))

(defn files-key
  "Content-addressed SHA-256 of SEED and every tracked file in OWN."
  [seed own]
  (apply sha256 seed
         (mapcat (fn [f] [f (sha256 (fs/read-all-bytes (str root "/" f)))])
                 (sort (distinct own)))))

(defn command-files
  "All tracked FILES covered by any rule in RULES that lists CMD."
  [rules files cmd]
  (let [matchers (map matcher (distinct (mapcat :paths (filter #(some #{cmd} (rule-commands %)) rules))))]
    (filter (fn [f] (some #(% f) matchers)) files)))

(defn command-stamp
  "Content-addressed stamp name for check CMD: the command, the rules that list
  it and its covering tracked files. make lint and make test share it, so a
  command passes once for a given tree."
  [rules files cmd]
  (str "test-" (files-key (apply str cmd (map pr-str (filter #(some #{cmd} (rule-commands %)) rules)))
                          (command-files rules files cmd))))

(def ^:private uncacheable-cmd-rx
  "Commands that depend on external checkouts, live machine state or network
  answers not captured by tracked files in this repo."
  #"(\$\{?(VARV_CHECKOUT|SEGEL_DIR|PI_SCI)|\$HOME/projects/|~/\.guix-home|--live\b|make builder\b|pq/check\.bb|second-brain-push\b|jobhunt scan\b|update\.bb --check|survive\.bb\b|desktop/bin/doctor\b)")

(defn cacheable?
  "Whether CMD's pass can be content-addressed cached from tracked repo files."
  [rules cmd]
  (let [owners (filter #(some #{cmd} (rule-commands %)) rules)]
    (and (not= cmd "make lint")
         (not (re-find uncacheable-cmd-rx cmd))
         (every? #(not (false? (:cache %))) owners))))

(def ^:private stamp-lock (Object.))

(defn write-stamp!
  "Record stamp NAME under cache-dir and prune older entries matching PREFIX past KEEP."
  [name prefix keep-n]
  (locking stamp-lock
    (let [p (stamp-path name)
          dir (fs/parent p)]
      (fs/create-dirs dir)
      (spit (str p) "")
      (when keep-n
        (let [matching (filter #(str/starts-with? (str (fs/file-name %)) prefix) (fs/list-dir dir))
              with-time (keep (fn [f] (try [f (.toMillis (fs/last-modified-time f))] (catch Exception _ nil))) matching)]
          (doseq [[old _] (drop keep-n (sort-by (comp - second) with-time))]
            (try (fs/delete-if-exists old) (catch Exception _ nil))))))))
