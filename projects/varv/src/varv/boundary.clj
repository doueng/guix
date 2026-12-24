(ns varv.boundary
  "Where a session crosses a boundary policy.edn's :capability-gates declares:
  a git or jj push (:vcs.push) and a path under local/ (:fs.local-access). The
  REPL's helpers call `command!` and `paths!` first, which ask biogate for the
  crossing and throw when it says no. A policy without the rule asks nothing.

  This reads the command an agent typed, so it stops what an agent does by
  habit or mistake. It is no sandbox: a script that pushes, Clojure that opens
  a file itself, or a command that reaches a guarded path by a shell glob or by
  walking down from a directory above it, does not come through here."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [varv.biogate :as biogate]
            [varv.heavy :as heavy]
            [varv.super.client :as client]))

(defn- policy
  "The person's policy.edn, nil without one. One that does not read throws, so
  a typo in it cannot open a gate."
  []
  (let [f (client/policy-file)]
    (when (fs/exists? f) (edn/read-string (slurp (str f))))))

(defn- refuse [message data]
  (throw (ex-info message (assoc data :error :capability-denied))))

(defn- program [ws] (str (fs/file-name (first ws))))

(def ^:private git-valued #{"-C" "-c" "--git-dir" "--work-tree" "--namespace" "--exec-path"})

(defn- git-subcommand [args]
  (loop [[a & more] args]
    (cond (nil? a) nil
          (git-valued a) (recur (rest more))
          (str/starts-with? a "-") (recur more)
          :else a)))

(defn- push-kind
  ":git or :jj when WS, one command's words, pushes, else nil."
  [ws]
  (when (seq ws)
    (let [args (rest ws)
          dry? (some #{"--dry-run" "--help"} args)]
      (case (program ws)
        "git" (when (and (= "push" (git-subcommand args)) (not dry?) (not-any? #{"-n"} args)) :git)
        "jj" (when (and (some #{["git" "push"]} (partition 2 1 args)) (not dry?)) :jj)
        nil))))

(defn- run-quietly!
  "{:out :err} of ARGV run in DIR. A failure refuses the push."
  [dir argv]
  (let [{:keys [exit out err]} (apply p/shell {:dir dir :continue true :in "" :out :string :err :string} argv)]
    (when-not (zero? exit)
      (refuse (str "cannot tell what this push would send, so it was not run: " (str/trim (str err out))) {:rule :vcs.push}))
    {:out out :err err}))

(defn- answer! [dir argv] (str/trim (:out (run-quietly! dir argv))))

(defn- jj-push
  "What a jj push with words WS would send from DIR, from jj's own dry run. A
  change jj words in a way this cannot read refuses the push."
  [dir ws]
  (let [{:keys [out err]} (run-quietly! dir (conj (vec ws) "--dry-run" "--color=never"))
        jj (vec (take-while #(not= "git" %) ws))
        lines (str/split-lines (str out "\n" err))
        moves (for [l (filter #(re-find #"^\s+\S" %) (rest (drop-while #(not (str/starts-with? % "Changes to push")) lines)))
                    :let [[_ name how to] (re-find #"^\s+bookmark: (\S+) \[(add|move|delete)\b.*?(?: to ([0-9a-f]+))?\]\s*$" l)]]
                (cond (= "delete" how) [name "deleted"]
                      to [name (answer! dir (into jj ["log" "--ignore-working-copy" "--no-graph" "--color=never" "-T" "commit_id" "-r" to]))]
                      :else (refuse (str "cannot read what this push would send, so it was not run: " (str/trim l)) {:rule :vcs.push})))]
    {:repo (answer! dir (conj jj "root"))
     :remote (some #(second (re-find #"^Changes to push to (.+):$" %)) lines) :moves (vec moves)}))

(defn- git-push
  "What a git push with words WS would send from DIR, from git's own dry run."
  [dir ws]
  (let [[before after] (split-with #(not= "push" %) ws)
        {:keys [out]} (run-quietly! dir (concat before ["push" "--dry-run" "--porcelain"] (rest after)))
        moves (for [l (str/split-lines out)
                    :let [[_ flag from to] (re-find #"^([ +\-*])\t([^:\t]*):([^\t]+)\t" l)]
                    :when flag]
                [(str/replace to #"^refs/heads/" "")
                 (if (= "-" flag) "deleted" (answer! dir (concat before ["rev-parse" from])))])]
    {:repo (answer! dir (concat before ["rev-parse" "--show-toplevel"]))
     :remote (second (re-find #"(?m)^To (\S+)" out)) :moves moves}))

(def ^:private beside-push
  "Commands that may share a line with a push, since they change nothing it sends."
  #{"cd" "echo" "tail" "head" "cat" "grep" "rg"})

(defn- redirect? [w] (re-find #"^\d*[<>]|^&" w))

(defn- redirect-tail?
  "Whether WS is only the descriptor of a redirect such as 2>&1, which the
  command splitter cuts at its &."
  [ws]
  (and (= 1 (count ws)) (re-matches #"\d+|-" (first ws))))

(defn- push-payload
  "The :vcs.push payload of the one push among PLACED, nil when it would send
  nothing. The approval covers what the repository holds now, so a line that
  also changes the repository, or whose words bash would still expand, is
  refused."
  [placed]
  (let [{:keys [ws dir]} (first (filter (comp push-kind :ws) placed))
        others (remove #(or (beside-push (program (:ws %))) (redirect-tail? (:ws %))) placed)
        ws (vec (remove redirect? ws))]
    (when (next others)
      (refuse "run the push as a command of its own, so the approval names exactly what it sends" {:rule :vcs.push}))
    (when-let [w (some #(when (re-find #"[$*?\[]" (str %)) %) (cons dir ws))]
      (refuse (str "spell out " w " in the push, so the approval names exactly what it sends") {:rule :vcs.push}))
    (let [{:keys [moves] :as push} ((case (push-kind ws) :jj jj-push :git git-push) (str dir) ws)]
      (when (seq moves)
        (assoc (select-keys push [:repo :remote])
               :bookmark (str/join "," (map first moves))
               :change-id (str/join "," (map second moves)))))))

(defn- local-roots
  "The directories RULE guards: its :paths, else ~/guix/local."
  [rule]
  (map #(str (fs/canonicalize (fs/expand-home %))) (or (seq (:paths rule)) ["~/guix/local"])))

(defn- under-local
  "PATH, taken from DIR, as an absolute path when a symlink or not it lies in
  one of ROOTS, else nil."
  [roots dir path]
  (when-not (str/blank? path)
    (when-let [full (try (str (fs/canonicalize (fs/path (fs/expand-home (str dir)) (fs/expand-home (str path)))))
                         (catch Exception _ nil))]
      (some #(when (or (= full %) (str/starts-with? full (str % "/"))) full) roots))))

(def ^:private text-options
  "Options whose value is a message or pattern, never a path."
  #{"-m" "--message" "-g" "--glob" "-e" "--regexp"})

(defn- path-words
  "The words of WS that may name a file."
  [ws]
  (let [prog (program ws)
        args (loop [acc [] [a & more] (rest ws)]
               (cond (nil? a) acc
                     (text-options a) (recur acc (rest more))
                     :else (recur (conj acc a) more)))
        [plain redirects] ((juxt remove filter) redirect? args)
        plain (cond (#{"echo" "printf"} prog) nil
                    (and (#{"rg" "grep"} prog) (not-any? #{"-e" "--regexp"} ws)) (let [[opts more] (split-with #(str/starts-with? % "-") plain)] (concat opts (rest more)))
                    :else plain)]
    (->> (concat [(first ws)] plain (map #(str/replace % #"^\d*[<>&|]+" "") redirects))
         (map #(str/replace % #"^--?[\w-]+=" ""))
         (map #(str/replace % #"^\$(HOME|\{HOME\})(?=/|$)" "~")))))

(defn- local-payload
  "The :fs.local-access payload of what CMD, whose commands are PLACED,
  touches in local/, or nil. A guarded path inside a longer word, such as a
  python -c script, counts too."
  [rule cmd placed]
  (let [roots (local-roots rule)
        hits (for [{:keys [ws dir]} placed
                   :when (seq ws)
                   path (cons (under-local roots dir ".") (map #(under-local roots dir %) (path-words ws)))
                   :when path]
               [path (program ws)])
        hits (or (seq hits) (for [r roots
                                    :when (re-find (re-pattern (str "\\Q" r "\\E(?![\\w.-])")) cmd)]
                                [r "bash"]))]
    (when (seq hits)
      {:path (str/join "," (distinct (map first hits)))
       :op (str/join "," (distinct (map second hits)))})))

(defn command!
  "Ask biogate for each declared boundary that shell command CMD crosses when
  run in DIR (default the current directory). Returns nil, or throws
  :capability-denied, and then CMD must not run."
  [cmd & {:keys [dir]}]
  (when (string? cmd)
    (let [pol (policy)
          push-rule (when (str/includes? cmd "push") (biogate/rule-of pol :vcs.push))
          local-rule (biogate/rule-of pol :fs.local-access)]
      (when (or push-rule local-rule)
        (let [placed (heavy/placed cmd dir)]
          (when-let [payload (and local-rule (local-payload local-rule cmd placed))]
            (biogate/gate! pol :fs.local-access payload (constantly nil)))
          (when (and push-rule (some (comp push-kind :ws) placed))
            (when-let [payload (push-payload placed)]
              (biogate/gate! pol :vcs.push payload (constantly nil)))))))
    nil))

(defn paths!
  "Ask biogate before OP (a string such as \"read\") touches those of PATHS
  that lie in local/. Returns nil, or throws :capability-denied."
  [op & paths]
  (let [pol (policy)]
    (when-let [rule (biogate/rule-of pol :fs.local-access)]
      (when-let [hits (seq (distinct (keep #(under-local (local-roots rule) (fs/cwd) (str %)) paths)))]
        (biogate/gate! pol :fs.local-access {:path (str/join "," hits) :op op} (constantly nil))))
    nil))
