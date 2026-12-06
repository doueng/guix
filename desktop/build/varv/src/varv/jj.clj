;; The phone's jj tab (T260): the jj log graph of a repo, a change and its
;; diff, the op log, and a few actions, each a jj argv run under the repo.
(ns varv.jj
  "jj for the phone. jj runs as an argv, never a shell string, under -R REPO
  with color and the pager off. Reads take --ignore-working-copy, so they
  neither snapshot nor wait on the working-copy lock; actions snapshot as jj
  does, under jj's own lock and one lock per repo here. A commit that is
  another workspace's working copy, a Worker's, is never rewritten or edited.
  Each node of the log carries one JSON object from a -T template after a
  \\x1f, so reading the log is a split and a JSON parse, not screen-scraping."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [varv.sysenv :as sysenv]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def ^:private timeout-ms 30000)
(def ^:private push-timeout-ms 120000)
(def page-size 60)
(def ^:private max-limit 1200)
(def diff-cap
  "The most of one file's diff the page is sent."
  (* 4 1024 1024))

;; Templates

(defn- field [k expr] (str "\"\\\"" k "\\\":\" ++ json(" expr ")"))
(defn- items [k expr] (str "\"\\\"" k "\\\":[\" ++ " expr ".join(\",\") ++ \"]\""))
(defn- object [& parts] (str "\"{\" ++ " (str/join " ++ \",\" ++ " parts) " ++ \"}\""))

(def ^:private commit-fields
  [(field "commit" "commit_id")
   (field "change" "change_id")
   (field "short" "change_id.shortest(8).prefix()")
   (field "rest" "change_id.shortest(8).rest()")
   (field "author" "author.name()")
   (field "email" "author.email()")
   (field "time" "author.timestamp()")
   (items "wc" "working_copies.map(|w| json(w.name()))")
   (items "bookmarks" (str "local_bookmarks.map(|b| " (object (field "name" "b.name()") (field "conflict" "b.conflict()")
                                                             (field "synced" "b.synced()")) ")"))
   (items "remote" (str "remote_bookmarks.map(|b| " (object (field "name" "b.name()") (field "remote" "b.remote()")) ")"))
   (items "tags" "tags.map(|t| json(t.name()))")
   (field "conflict" "conflict") (field "empty" "empty") (field "immutable" "immutable")
   (field "current" "current_working_copy") (field "divergent" "divergent")])

(def log-template
  "Two lines per node: \\x1f and the commit as JSON, then \\x1e, so that jj
  draws the graph's continuation for the page's second line."
  (str "\"\\x1f\" ++ " (apply object (conj commit-fields (field "title" "description.first_line()"))) " ++ \"\\n\\x1e\\n\""))

(def ^:private change-template
  (apply object (into commit-fields
                      [(field "description" "description")
                       (items "parents" "parents.map(|c| json(c.commit_id()))")
                       (items "conflicted" "self.conflicted_files().map(|f| json(f.path().display()))")
                       (items "files" (str "self.diff().stat().files().map(|f| "
                                           (object (field "path" "f.path().display()") (field "display" "f.display_diff_path()")
                                                   (field "status" "f.status()")
                                                   (field "added" "f.lines_added()") (field "removed" "f.lines_removed()"))
                                           ")"))])))

(def ^:private op-template
  "json(self) ++ \"\\n\"")

(def ^:private workspace-template
  (str (object (field "name" "name") (field "commit" "target.commit_id()")) " ++ \"\\n\""))

;; Running jj

(defonce ^:private locks (atom {}))

(defn- lock-of [repo]
  (get (swap! locks update repo #(or % (Object.))) repo))

(defn- env []
  ;; No editor or pager can open: every message is given on the command line.
  (assoc (sysenv/getenv) "JJ_EDITOR" "false" "EDITOR" "false" "VISUAL" "false" "PAGER" "cat"))

(defn argv
  "The jj command for ARGS under REPO; READ? adds --ignore-working-copy."
  [repo read? args]
  (into (cond-> ["jj" "-R" (str repo) "--color=never" "--no-pager"] read? (conj "--ignore-working-copy")) args))

(defn run
  "Run jj ARGS under REPO: {:exit :out :err}. A run past its time is killed."
  [repo args & [{:keys [read? timeout] :or {timeout timeout-ms}}]]
  (let [proc (p/process {:cmd (argv repo read? args) :dir (str repo) :env (env)
                         :in "" :out :string :err :string})
        result (deref proc timeout ::timeout)]
    (if (= ::timeout result)
      (do (p/destroy-tree proc)
          {:exit 124 :out "" :err (str "jj took longer than " (quot timeout 1000) " s")})
      (select-keys result [:exit :out :err]))))

(defn- run! [repo args & [opts]]
  (let [{:keys [exit out err]} (run repo args opts)]
    (if (zero? exit)
      out
      (throw (ex-info (str/trim (str err)) {:error :jj :exit exit})))))

;; Reading

(defn repo?
  "Whether DIR is the root of a jj repo."
  [dir]
  (boolean (and dir (fs/directory? (fs/path dir ".jj")))))

(defn thread-of
  "The super-agent thread a workspace NAME belongs to, as T260 for T260-1."
  [name]
  (second (re-matches #"(T\d+)-.*" (str name))))

(defn- node [line]
  (let [i (str/index-of line "\u001f")]
    (if (nil? i)
      {:graph line}
      (let [c (json/parse-string (subs line (inc i)) true)]
        (assoc c :graph (subs line 0 i)
               :threads (vec (distinct (keep thread-of (:wc c)))))))))

(defn parse-log
  "jj log output made with `log-template` as rows, each a node or a graph
  line. A node's :graph2 is the graph beside its second line."
  [out]
  (reduce (fn [rows line]
            (if-let [i (str/index-of line "\u001e")]
              (if (:commit (peek rows))
                (conj (pop rows) (assoc (peek rows) :graph2 (subs line 0 i)))
                rows)
              (conj rows (node line))))
          []
          (remove str/blank? (str/split-lines out))))

(defn- nodes-before
  "The rows from the FROM-th node on: a graph line goes with the node above it."
  [rows from]
  (loop [rows rows n 0]
    (cond (or (empty? rows) (>= n from)) (vec rows)
          :else (let [[_ & more] rows
                      graph-only (take-while #(nil? (:commit %)) more)]
                  (recur (drop (count graph-only) more) (inc n))))))

(defn log
  "Page of REPO's log: the nodes from FROM up to LIMIT of REVSET (jj's default
  when blank), with the graph lines between them. :more says there are more."
  [repo {:keys [revset from limit]}]
  (let [limit (min max-limit (max 1 (or limit page-size)))
        from (max 0 (min (or from 0) limit))
        out (run! repo (cond-> ["log" "-n" (str (inc limit)) "-T" log-template]
                         ;; As --revisions=, a revset that starts with - is still a value.
                         (not (str/blank? revset)) (conj (str "--revisions=" revset)))
                  {:read? true})
        rows (parse-log out)
        nodes (count (filter :commit rows))
        ;; The extra node only says there is more.
        rows (if (> nodes limit)
               (vec (take-while #(not= (:commit %) (:commit (last (filter :commit rows)))) rows))
               rows)]
    {:rows (nodes-before rows from) :from from :limit limit :more (> nodes limit)}))

(def ^:private hex #"[0-9a-f]{12,40}")

(defn commit-id? [s] (boolean (and (string? s) (re-matches hex s))))

(defn change
  "Commit COMMIT in REPO with its full description and its files."
  [repo commit]
  (when-not (commit-id? commit) (throw (ex-info "Not a commit id" {:error :bad-request})))
  (json/parse-string (run! repo ["log" "--no-graph" "-r" commit "-T" change-template] {:read? true}) true))

(defn op-log
  "REPO's newest LIMIT operations."
  [repo limit]
  (vec (for [line (str/split-lines (run! repo ["op" "log" "--no-graph" "-n" (str limit) "-T" op-template] {:read? true}))
             :when (not (str/blank? line))
             :let [{:keys [id time description workspace_name attributes is_snapshot user username]} (json/parse-string line true)]]
         {:id id :short (subs id 0 (min 12 (count id))) :time (:start time) :description description
          :workspace workspace_name :thread (thread-of workspace_name) :args (:args attributes)
          :snapshot (boolean is_snapshot)})))

(defn workspaces
  "REPO's workspaces: [{:name :commit :thread}]."
  [repo]
  (vec (for [line (str/split-lines (run! repo ["workspace" "list" "-T" workspace-template] {:read? true}))
             :when (not (str/blank? line))
             :let [w (json/parse-string line true)]]
         (assoc w :thread (thread-of (:name w))))))

(defn- path-ok? [path]
  (and (string? path) (seq path) (< (count path) 4096) (not (re-find #"[\x00-\x1f]" path))))

(defn- fileset
  "The fileset that is exactly PATH from the repo root."
  [path]
  (str "root-file:" (json/generate-string path)))

(defn diff-process
  "A running `jj diff --git` of PATH in COMMIT, for streaming its :out."
  [repo commit path]
  (when-not (and (commit-id? commit) (path-ok? path))
    (throw (ex-info "Not a commit id and path" {:error :bad-request})))
  (p/process {:cmd (argv repo true ["diff" "--git" "-r" commit "--" (fileset path)])
              :dir (str repo) :env (env) :in "" :out :stream :err :string}))

;; Actions

(def ^:private bookmark-name #"[A-Za-z0-9][A-Za-z0-9._/+-]{0,199}")

(def ops
  "Each action: what it needs from the page."
  {"describe" #{:rev :message}
   "new" #{:rev}
   "edit" #{:rev}
   "abandon" #{:rev}
   "squash" #{:rev}
   "rebase" #{:rev :onto :mode}
   "bookmark-set" #{:rev :name}
   "bookmark-move" #{:rev :name}
   "push" #{:name}
   "undo" #{}})

(defn- args-of
  "The jj arguments for ACTION, or an ex-info naming what is wrong."
  [{:keys [op rev onto mode name message]}]
  (let [need (get ops op)
        bad (fn [m] (throw (ex-info m {:error :bad-request})))]
    (when-not need (bad (str "No action " (pr-str op))))
    (when (and (:rev need) (not (commit-id? rev))) (bad "A commit id is needed"))
    (when (and (:onto need) (not (commit-id? onto))) (bad "A destination commit id is needed"))
    (when (and (:name need) (not (and (string? name) (re-matches bookmark-name name)))) (bad "Not a bookmark name"))
    (when (and (:message need) (not (and (string? message) (< (count message) 100000)))) (bad "A description is needed"))
    (when (and (:mode need) (not (#{"revision" "source" "branch"} mode))) (bad "Rebase mode is revision, source or branch"))
    (case op
      "describe" ["describe" (str "--message=" message) rev]
      "new" ["new" rev]
      "edit" ["edit" rev]
      "abandon" ["abandon" rev]
      "squash" ["squash" "-u" "-r" rev]
      "rebase" ["rebase" ({"revision" "-r" "source" "-s" "branch" "-b"} mode) rev "-o" onto]
      "bookmark-set" ["bookmark" "set" name "-r" rev]
      "bookmark-move" ["bookmark" "move" name "--to" rev]
      "push" ["git" "push" "-b" name]
      "undo" ["undo"])))

(defn- rewritten
  "The revset of commits ACTION rewrites in place: their ids change, and jj
  rebases what descends from them."
  [{:keys [op rev]}]
  (case op
    ("describe" "abandon" "rebase") rev
    "squash" (str rev " | " rev "-")
    nil))

(defn- ids [repo revset]
  (set (remove str/blank? (str/split-lines (run! repo ["log" "--no-graph" "-r" revset "-T" "commit_id ++ \"\\n\""] {:read? true})))))

(defn plan
  "What ACTION would run in REPO, from its default workspace: {:argv :refused
  :warnings}. It is refused when it would rewrite or edit a commit that is
  another workspace's working copy. A Worker whose change would be rebased
  is a warning."
  [repo action]
  (let [args (args-of action)
        others (remove #(= "default" (:name %)) (workspaces repo))
        by-commit (group-by :commit others)
        targets (if-let [r (rewritten action)]
                  (ids repo r)
                  (when (= "edit" (:op action)) #{(:rev action)}))
        hit (mapcat by-commit targets)
        moved (when-let [r (rewritten action)]
                (when (seq by-commit)
                  (mapcat by-commit (ids repo (str "(" r ")+:: & (" (str/join " | " (keys by-commit)) ")")))))
        who (fn [ws] (str/join ", " (distinct (map #(or (:thread %) (:name %)) ws))))]
    (cond-> {:argv (into ["jj"] args) :warnings []}
      (seq hit) (assoc :refused (str "That is the working copy of " (who hit)
                                     "; it is not changed from here."))
      (seq moved) (update :warnings conj (str "Rebases the working copy of " (who moved) ".")))))

(defn act!
  "Run ACTION in REPO when its plan is not refused: {:out :err}."
  [repo action]
  (locking (lock-of repo)
    (let [{:keys [refused]} (plan repo action)]
      (when refused (throw (ex-info refused {:error :refused})))
      (let [{:keys [exit out err]} (run repo (args-of action)
                                        {:timeout (if (= "push" (:op action)) push-timeout-ms timeout-ms)})]
        (if (zero? exit)
          {:out out :err err}
          (throw (ex-info (str/trim (str err)) {:error :jj :exit exit})))))))
