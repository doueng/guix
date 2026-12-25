(ns varv.super.workspace
  "A Worker's jj workspace from creation to landing to removal. Everything
  that knows jj, its revsets, the workspace layout under DIR/workspaces, the
  [thread] description prefix and the wip placeholder lives here; the
  controller calls `workspace!`, `land!`, `advance!` and `retire!` through its
  :launch map, so tests can replace each, and asks `retirable?`, `landed-ids`,
  `kept-milestone` and `orphans` the questions that need its state."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [varv.sysenv :as sysenv]))

(defn jj-lock-error? [err]
  (let [s (str err)]
    (or (str/includes? s "Failed to lock")
        (str/includes? s "lock file")
        (str/includes? s "Resource temporarily unavailable"))))

(defn jj-shell
  "Run `jj ARGS` in DIR, retrying transient jj lock errors up to 5 times.
  Returns {:exit :out :err}."
  [dir & args]
  (loop [attempt 0]
    (let [{:keys [exit err] :as res} (apply p/shell {:dir dir :out :string :err :string :continue true} "jj" args)]
      (if (and (not (zero? exit)) (< attempt 5) (jj-lock-error? err))
        (do (Thread/sleep (+ 50 (* attempt 80) (rand-int 50)))
            (recur (inc attempt)))
        res))))

(defn jj-out [dir & args]
  (let [{:keys [exit out err]} (apply jj-shell dir args)]
    (if (zero? exit)
      (str/trim out)
      (throw (ex-info (str "jj " (str/join " " args) ": " (str/trim err)) {:error :jj})))))

(defn thread-prefix
  "What every description of a change a Worker of THREAD lands starts with."
  [thread]
  (str "[" thread "] "))

(defn op-user
  "What a Worker runs jj as (JJ_OP_USERNAME), so jj's operation log says whose
  each workspace is, one it added itself in /tmp too. desktop/lib/jjws.clj
  reads it back."
  [thread worker]
  (str thread "/" worker))

(defn wip
  "The description a new Worker workspace's working-copy change gets, so jj log
  and jjui show whose it is. The Worker replaces it when it commits; land!
  refuses to land it."
  [{:keys [thread id title]}]
  (str (thread-prefix thread) "wip(" id ")" (when-not (str/blank? title) (str ": " title))))

(def ^:private seed-dirs
  "Ignored build-cache and dependency directories cloned copy-on-write into fresh
  Worker workspaces so Zig builds start warm instead of recompiling from zero."
  [".zig-cache" "deps"])

(defn- sha8 [s]
  (let [md (java.security.MessageDigest/getInstance "SHA-256")]
    (.update md (.getBytes (str s) "UTF-8"))
    (subs (format "%064x" (BigInteger. 1 (.digest md))) 0 8)))

(defn warm-cache-dir
  "Per-repo rolling warm build-cache directory under ~/.cache/varv/zig-warm/.
  Updated from freshly landed Worker workspaces so fresh workspaces never clone
  empty or weeks-stale caches from the idle main checkout."
  [repo]
  (let [cache-home (or (System/getenv "XDG_CACHE_HOME") (str (fs/path (fs/home) ".cache")))
        real (try (str (fs/real-path repo)) (catch Exception _ (str (fs/normalize repo))))
        slug (str (fs/file-name real) "-" (sha8 real))]
    (str (fs/path cache-home "varv" "zig-warm" slug))))

(defn- non-empty-dir? [p]
  (and (fs/directory? p) (boolean (seq (fs/list-dir p)))))

(defonce ^:private warm-cache-locks (atom {}))

(defn- warm-cache-lock [pool-key]
  (or (get @warm-cache-locks pool-key)
      (do (swap! warm-cache-locks update pool-key #(or % (Object.)))
          (get @warm-cache-locks pool-key))))

(defn save-warm-cache!
  "Atomically promote WORKSPACE's warm .zig-cache into REPO's rolling Btrfs
  warm-cache pool via reflink copy before retirement. Serialized per pool with
  guaranteed cleanup so concurrent retirements never leak .zig-cache.tmp-* or
  .zig-cache.old-* directories. Best-effort."
  [repo workspace]
  (when (and repo workspace)
    (let [src (fs/path workspace ".zig-cache")]
      (when (non-empty-dir? src)
        (let [pool (fs/path (warm-cache-dir repo))
              dst (fs/path pool ".zig-cache")
              tmp (fs/path pool (str ".zig-cache.tmp-" (random-uuid)))
              old (fs/path pool (str ".zig-cache.old-" (random-uuid)))]
          (try
            (fs/create-dirs pool)
            (let [{:keys [exit]} (p/shell {:out :discard :err :discard :continue true}
                                          "cp" "--reflink=auto" "-a" (str src) (str tmp))]
              (when (zero? exit)
                (locking (warm-cache-lock (str pool))
                  (when (fs/exists? dst)
                    (try (fs/move dst old {:atomic-move true})
                         (catch Exception _ (fs/delete-tree dst))))
                  (fs/move tmp dst {:replace-existing true :atomic-move true}))))
            (catch Exception _ nil)
            (finally
              (try (when (fs/exists? tmp) (fs/delete-tree tmp)) (catch Exception _ nil))
              (try (when (fs/exists? old) (fs/delete-tree old)) (catch Exception _ nil)))))))))

(defn seed-caches!
  "Copy-on-write clone warm build caches into WORKSPACE when absent.
  Prefers the rolling warm cache pool (updated on every landing) over the main
  checkout's often-stale .zig-cache. Best-effort so a missing tool or
  cross-filesystem layout never blocks launch."
  [repo workspace]
  (doseq [sub seed-dirs
          :let [warm-src (when (= ".zig-cache" sub) (fs/path (warm-cache-dir repo) sub))
                repo-src (fs/path repo sub)
                src (cond
                      (and warm-src (non-empty-dir? warm-src)) warm-src
                      (non-empty-dir? repo-src) repo-src
                      :else nil)
                dst (fs/path workspace sub)]
          :when (and src (not (fs/exists? dst)))]
    (try
      (p/shell {:out :discard :err :discard :continue true}
               "cp" "--reflink=auto" "-a" (str src) (str dst))
      (catch Exception _ nil))))

(defn workspace!
  "A jj workspace of REPO for WORKER under DIR, named <thread>-<generation>,
  its working-copy change described with (wip WORKER). Returns its path; an
  existing one is reused. A REPO that does not exist yet is a new project, made
  with `jj git init`."
  [dir {:keys [repo thread generation] :as worker}]
  (let [name (str thread "-" generation)
        path (str (fs/path dir "workspaces" name))]
    (when-not (fs/exists? repo)
      (fs/create-dirs repo)
      (jj-out repo "git" "init"))
    (when-not (fs/exists? path)
      (fs/create-dirs (fs/parent path))
      ;; On the parents of the person's working copy: jj 0.48 otherwise starts it on revsets.workspace-add.
      (jj-out repo "workspace" "add" "--name" name "-r" "@-" path)
      (jj-out path "describe" "-m" (wip worker))
      (seed-caches! repo path))
    path))

(defn- revs
  "One line per revision of REVSET in DIR: commit id, then the first line of its description."
  [dir revset]
  (remove str/blank? (str/split-lines (jj-out dir "log" "--no-graph" "-r" revset "-T" "commit_id.short() ++ \" \" ++ description.first_line() ++ \"\\n\""))))

(def ^:private wip-description "description(regex:\"^.T[0-9]+. wip[(]\")")

(def ^:private placeholder (str "(empty() & (description(exact:\"\") | " wip-description "))"))

(defn- trunk-bookmark
  "[name revset] of the trunk bookmark of the repo DIR is in, local main, else
  master, or nil when it has neither."
  [dir]
  (some #(let [r (str "bookmarks(exact:\"" % "\")")] (when (seq (revs dir r)) [% r])) ["main" "master"]))

(defn- prefix!
  "Prefix the description of each commit of REVSET in WORKSPACE that does not
  start with (thread-prefix THREAD). Only a Worker's own unlanded commits are
  passed, so landed history is never rewritten."
  [workspace revset thread]
  (let [prefix (thread-prefix thread)
        ids (str/split-lines (jj-out workspace "log" "--no-graph" "-r" revset "-T" "change_id ++ \"\\n\""))]
    (doseq [id (remove str/blank? ids)
            :let [d (jj-out workspace "log" "--no-graph" "-r" id "-T" "description")]
            :when (not (str/starts-with? d prefix))]
      (jj-out workspace "describe" "-r" id "-m" (str prefix d)))))

(defn trunk-tip
  "The line a Worker in WORKSPACE lands on: {:trunk :tip :bookmark
  :bookmark-rev}, :trunk a revset of all of it and :tip its one head's commit
  id. LANDED and ONTO are as for land!. A repo with no commit has root() as its
  tip. Throws :unclear-tip when there is more than one head."
  [workspace landed onto]
  (let [[bookmark bookmark-rev] (trunk-bookmark workspace)
        trunk (str "(::default@-" (when bookmark-rev (str " | ::" bookmark-rev)) (apply str (for [id landed] (str " | ::present(" id ")"))) ")")
        ;; root() looks like a placeholder, but is an ancestor of every other head, so it is the tip only when there is none.
        heads (revs workspace (if onto (str "exactly(" onto ", 1)") (str "heads(" trunk " ~ (" placeholder " ~ root()))")))]
    (when (not= 1 (count heads))
      (throw (ex-info (str "the line has " (count heads) " heads, so its tip is unclear: " (str/join "; " heads)
                           ". Ask the person which one your revision goes on, then (super-done! {:onto \"<commit id>\"}).")
                      {:error :unclear-tip})))
    {:trunk trunk :tip (first (str/split (first heads) #" ")) :bookmark bookmark :bookmark-rev bookmark-rev}))

(defn unlanded
  "What the Worker in WORKSPACE has to land: trunk-tip's map with :mine, the
  revset of its commits, and :commits, their ids, empty when there are none.
  Throws, leaving the Worker to act, when its working copy has uncommitted
  changes, when the tip is unclear, when a commit still has the wip description
  and when commits built on its own are under no working copy."
  [{:keys [workspace landed onto]}]
  (let [refuse (fn [error message] (throw (ex-info message {:error error})))
        ;; Another Worker's landing may have rebased this one's commits, which leaves its working copy stale.
        _ (jj-shell workspace "workspace" "update-stale")
        _ (when (seq (revs workspace (str "@ & ~empty() & (description(exact:\"\") | " wip-description ")")))
            (refuse :in-progress "your working copy has uncommitted changes: commit them with a real description (jj commit -m), or discard them, before super-done!"))
        {:keys [trunk tip] :as line} (trunk-tip workspace landed onto)
        mine (str "(" tip "..@) ~ " trunk " ~ " placeholder)]
    (when-let [w (seq (revs workspace (str "(" mine ") & " wip-description)))]
      (refuse :wip (str "these commits still have the wip placeholder description: " (str/join "; " w)
                        ". Describe them (jj describe -r <id> -m ...), then (super-done!) again.")))
    ;; Commits under another workspace's working copy are that Worker's to land: jj rebases them along with these.
    (when-let [s (seq (revs workspace (str "((" mine ")::) ~ ::working_copies() ~ " placeholder)))]
      (refuse :off-stack (str "these commits build on yours but are not under your working copy, so they would not land: " (str/join "; " s)
                              ". Put your working copy on top of them (jj new <id>, or jj edit <id> for the newest), then (super-done!) again.")))
    (assoc line :mine mine
           :commits (vec (remove str/blank? (str/split-lines (jj-out workspace "log" "--no-graph" "-r" mine "-T" "commit_id ++ \"\\n\"")))))))

(defn land!
  "Rebase the revision of the Worker in WORKSPACE, the commits its workspace has
  that the line lacks, onto the tip of the line, so finished work forms one
  line. The line is the user's committed history, `::default@-` (their
  working-copy change stays in progress; advance! moves it after), the trunk
  bookmark (main, else master) and LANDED, the change ids finished Workers
  landed. A landing moves the trunk bookmark forward to what it landed, so
  finished work is on main even after the user's checkout moves to main;
  it never moves it backwards or sideways. ONTO names the tip when
  the line has more than one head. Runs jj in WORKSPACE, so the user's working
  copy is not even snapshotted. Throws, leaving the Worker to act, when its
  working copy has uncommitted changes, when the tip is unclear and when
  commits built on its own are not under its working copy. Returns
  {:onto tip :landed change-id}, the head of what it landed or nil, or, when
  the rebase leaves conflicts in its commits, {:onto tip :conflicts revs :todo
  text}: the rebase stands and the Worker resolves them, so a repeat once they
  are resolved lands."
  [{:keys [workspace thread] :as worker}]
  (let [{:keys [tip mine commits bookmark bookmark-rev]} (unlanded worker)]
    (if (empty? commits)
      {:onto tip :landed nil}
      (do (when thread (prefix! workspace mine thread))
          (jj-out workspace "rebase" "-s" (str "roots(" mine ")") "-d" tip)
          (if-let [c (seq (revs workspace (str "(" mine ") & conflicts()")))]
            {:onto tip :conflicts (vec c)
             :todo (str "Landing on " tip " left conflicts in " (str/join "; " c)
                        ". Resolve them now in your workspace (edit the files, or jj resolve), squash the fix into the conflicted commit, then call (super-done!) again.")}
            (let [head (jj-out workspace "log" "--no-graph" "-r" (str "heads(" mine ")") "-T" "change_id")]
              (when (and bookmark (seq (revs workspace (str bookmark-rev " & ::" head))))
                (jj-out workspace "bookmark" "set" bookmark "-r" head))
              {:onto tip :landed head}))))))

(defn- conflicts-onto?
  "Whether default@ of REPO, rebased onto TIP, would have conflicts. Tried on a
  duplicate so the user's files are never rewritten with conflict markers; the
  duplicate snapshots their latest edits first and is abandoned after."
  [repo tip]
  (let [{:keys [exit err]} (p/shell {:dir repo :out :string :err :string :continue true} "jj" "duplicate" "default@" "--onto" tip)
        dup (second (re-find #"(?m)^Duplicated \S+ as (\S+)" err))]
    (when-not (and (zero? exit) dup) (throw (ex-info (str "jj duplicate: " (str/trim err)) {:error :jj})))
    (try (not (str/blank? (jj-out repo "--ignore-working-copy" "log" "--no-graph" "-r" (str dup " & conflicts()") "-T" "commit_id")))
         (finally (jj-out repo "--ignore-working-copy" "abandon" dup)))))

(defn advance!
  "Move the user's working-copy change, default@ of REPO, onto TIP, the head a
  Worker just landed, so their checkout contains the new work. Only an empty
  change moves, unless MOVE is :always (policy :move-working-copy), which moves
  one with changes too when the move is conflict-free. Runs one
  `jj rebase` in REPO, the default workspace, so jj snapshots the user's edits
  first and the check and the move are a single operation under jj's
  working-copy lock; a concurrent jj of theirs merges as any concurrent
  operation does. A stale working copy or any jj failure moves nothing.
  Returns :moved, :current when default@ already has TIP (it is never moved down), :skipped when REPO
  is not the default workspace, or {:kept :not-empty}, {:kept :conflicts} when
  under :always its changes would conflict with TIP, {:kept :editing :at
  commit} when default@ is a commit the line already has, as after `jj edit`
  of a landed commit, so no move applies, {:kept :off-line :at commit} when
  default@ sits on a commit of the user's that TIP lacks, as when they
  committed while the Worker worked and its landing went :onto its own tip,
  where a move would take their commit out of their checkout, or {:kept :failed :message m},
  which the caller tells the user about."
  [{:keys [repo tip move]}]
  (try
    (let [q (fn [rev] (jj-out repo "--ignore-working-copy" "log" "--no-graph" "-r" rev "-T" "commit_id"))]
      (if (not= (q "present(@)") (q "present(default@)"))
        :skipped
        (let [_ (jj-out repo "log" "--no-graph" "-r" "@" "-T" "commit_id") ; snapshot, so dirty? sees edits jj has not recorded yet
              movable (str "default@ ~ ::" tip " ~ " tip ":: & children(::" tip ")")
              dirty? (and (= :always move) (not (str/blank? (q (str movable " & ~empty()")))))
              parents (when dirty? (remove str/blank? (str/split-lines (jj-out repo "--ignore-working-copy" "log" "--no-graph" "-r" "parents(default@)" "-T" "commit_id ++ \"\\n\""))))
              conflicts? (and dirty? (conflicts-onto? repo tip))
              {:keys [exit err]} (if conflicts?
                                   {:exit 0 :err ""}
                                   (p/shell {:dir repo :out :string :err :string :continue true}
                                            "jj" "rebase" "-r" (str movable (when-not (= :always move) " & empty()")) "-d" tip))
              moved? (and (zero? exit) (re-find #"(?m)^Rebased " err))]
          ;; Edits made between the probe and the move can still conflict; jj's conflict algebra makes moving back restore them exactly.
          (when (and moved? dirty? (not (str/blank? (q "default@ & conflicts()"))))
            (apply jj-out repo "rebase" "-r" "default@" (mapcat #(vector "-d" %) parents)))
          (cond (not (zero? exit)) {:kept :failed :message (str/trim err)}
                (or conflicts? (and moved? dirty? (str/blank? (q (str "default@- & " tip))))) {:kept :conflicts}
                moved? :moved
                (not (str/blank? (q (str "default@ & " tip "::")))) :current
                (not (str/blank? (q (str "default@ & ::" tip))))
                {:kept :editing :at (q "default@")}
                (str/blank? (q (str "default@ & children(::" tip ")")))
                {:kept :off-line :at (q "default@-")}
                :else {:kept :not-empty}))))
    (catch Exception e {:kept :failed :message (ex-message e)})))

(defn- bazel-root
  "Where Bazel keeps this user's output bases, as desktop/lib/bazel_bases.clj finds it."
  []
  (str (fs/path (or (sysenv/getenv "XDG_CACHE_HOME") (fs/path (fs/home) ".cache"))
                "bazel" (str "_bazel_" (System/getProperty "user.name")))))

(defn- output-base
  "The output base under ROOT that Bazel gives WORKSPACE: the MD5 of its physical
  path. Only the parent is resolved, so a WORKSPACE that is itself a symlink to
  another checkout never names that checkout's base."
  [root workspace]
  (let [path (str (fs/path (fs/canonicalize (fs/parent workspace)) (fs/file-name workspace)))
        md5 (.digest (java.security.MessageDigest/getInstance "MD5") (.getBytes path "UTF-8"))]
    (str (fs/path root (apply str (map #(format "%02x" (bit-and % 0xff)) md5))))))

(defn- delete-output-base!
  "Delete WORKSPACE's Bazel output base under ROOT, if it has one. A failure is
  logged, not thrown: a leaked cache must not keep a Worker from retiring."
  [root workspace]
  (try
    (let [base (output-base root workspace)]
      (when (fs/directory? base {:nofollow-links true})
        ;; Bazel makes output directories read-only. Files keep their mode, since they may be
        ;; hard links shared with the disk cache.
        (p/sh "find" base "-xdev" "-type" "d" "!" "-perm" "-u+rwx" "-exec" "chmod" "u+rwx" "{}" "+")
        (let [{:keys [exit err]} (p/sh "rm" "-rf" "--one-file-system" "--" base)]
          (when-not (zero? exit) (throw (ex-info (str/trim err) {:base base}))))))
    (catch Exception e
      (binding [*out* *err*] (println "varv super: deleting the Bazel output base of" (str workspace) "failed:" (ex-message e))))))

(defn- repo-of
  "The repository a jj workspace directory DIR belongs to, from its .jj/repo pointer."
  [dir]
  (let [ptr (fs/path dir ".jj" "repo")]
    (when (fs/regular-file? ptr)
      (str (fs/parent (fs/parent (fs/normalize (fs/path dir ".jj" (str/trim (slurp (str ptr)))))))))))

(defn- under? [path dir] (str/starts-with? (str path) (str dir "/")))

(defn scratch
  "The workspaces of REPO that Worker ID of THREAD added under a temporary
  directory, as {:name :workspace}. One elsewhere, such as the Bazel runner slot
  its build made first, is not scratch, and neither is a folder that now holds
  something else. A name used twice is its last user's. TMPS, the temporary
  directories, is for tests."
  [repo {:keys [id thread tmps] :or {tmps ["/tmp" (System/getProperty "java.io.tmpdir")]}}]
  (let [canon #(str (fs/canonicalize %))
        tmps (map canon tmps)
        listed (vec (for [line (str/split-lines (jj-out repo "--ignore-working-copy" "workspace" "list" "-T" "name ++ \"\\t\" ++ root ++ \"\\n\""))
                          :let [[name root] (str/split line #"\t")
                                dir (some-> root canon)]
                          :when (and dir (some #(under? dir %) tmps)
                                     (or (not (fs/exists? dir)) (= (canon repo) (some-> (repo-of dir) canon))))]
                      {:name name :workspace dir}))
        ;; Newest first in the log, so the reverse leaves the last addition of a name.
        added (when (seq listed)
                (reverse (str/split-lines (jj-out repo "--ignore-working-copy" "op" "log" "--no-graph" "-T"
                                                  "if(description.starts_with(\"add workspace '\"), user ++ \"\\t\" ++ description.first_line() ++ \"\\n\")"))))
        maker (into {} (keep #(when-let [[_ user name] (re-matches #"(.*)@[^@\t]*\tadd workspace '(.*)'" %)] [name user])) added)]
    (filterv #(= (op-user thread id) (maker (:name %))) listed)))

(defn- in-use?
  "Whether a process works in DIR."
  [dir]
  (boolean (some #(when (parse-long (str (fs/file-name %)))
                    (when-let [cwd (try (str (fs/read-link (fs/path % "cwd"))) (catch Exception _ nil))]
                      (or (= dir cwd) (under? cwd dir))))
                 (fs/list-dir "/proc"))))

(declare retire!)

(defn retire-scratch!
  "Retire what `scratch` says Worker W left in each of REPOS. Its unlanded work
  gets the bookmark super/<worker>-<workspace name>, unless a bookmark or another
  workspace already reaches it. One a process still works in is left and thrown
  about at the end, so the controller tries again on its next health pass."
  [w repos opts]
  (let [rows (vec (for [repo repos :when (fs/directory? (fs/path repo ".jj")) row (scratch repo w)] (assoc row :repo repo)))
        {busy true free false} (group-by (comp in-use? :workspace) rows)]
    (doseq [{:keys [name] :as row} free]
      (retire! (merge opts row {:keep? true :bookmark (str "super/" (:id w) "-" name)
                                :found (str "(default@ | bookmarks() | (working_copies() ~ " (pr-str name) "@))")})))
    (when (seq busy)
      (throw (ex-info (str "a process still works in " (str/join ", " (map :workspace busy))) {:error :scratch-in-use})))))

(defn retire!
  "Forget the jj workspace of a finished Worker, so its empty working-copy
  change does not dangle, and delete its directory and its Bazel output base. Idempotent: a workspace jj already
  forgot, a missing directory and a REPO that is gone are each skipped. With
  KEEP?, for work that did not land, the workspace is snapshotted first and its
  commits off the user's line get the bookmark super/<workspace name>, so they
  stay findable. A done finish was refused while the working copy had
  uncommitted changes, so it needs no KEEP?. Runs in REPO without a snapshot,
  so the user's working copy is untouched. NAME and BOOKMARK are for a workspace
  not named after its directory, and work that the revset FOUND reaches needs no
  bookmark. The Worker's `scratch` in SCRATCH-REPOS goes last. BAZEL and
  BAZEL-ROOT, the command and the directory of output bases, are for tests.
  Returns the bookmark, or nil."
  [{:keys [repo workspace keep? found scratch-repos bazel bazel-root] :as w :or {found "default@" bazel "bazel" bazel-root (bazel-root)}}]
  (let [name (or (:name w) (str (fs/file-name workspace)))
        at (str (pr-str name) "@")
        known? (and repo (fs/directory? (fs/path repo ".jj"))
                    (contains? (set (str/split-lines (jj-out repo "--ignore-working-copy" "workspace" "list" "-T" "name ++ \"\\n\""))) name))
        bookmark (when (and known? keep?)
                   ;; A landing may have rewritten the commit it sits on, and a stale workspace does not snapshot.
                   ;; jj then saves its edits in a second commit of the same change, beside the new working copy.
                   (when (fs/directory? workspace) (jj-out workspace "--config" "snapshot.auto-update-stale=true" "status"))
                   (let [change (jj-out repo "--ignore-working-copy" "log" "--no-graph" "-r" at "-T" "change_id")
                         work (str "heads((::change_id(" (str/trim change) ") ~ ::" found ") ~ " placeholder ")")]
                     (when-not (str/blank? (jj-out repo "--ignore-working-copy" "log" "--no-graph" "-r" work "-T" "commit_id"))
                       (let [b (or (:bookmark w) (str "super/" name))]
                         (jj-out repo "--ignore-working-copy" "bookmark" "set" "--allow-backwards" b "-r" (str "latest(" work ")"))
                         b))))]
    ;; Shut down any workspace-scoped Bazel JVM before deleting the workspace so retired Workers
    ;; do not leave 1.5 GB servers idling in memory.
    (when (and workspace (fs/exists? (fs/path workspace "MODULE.bazel")))
      (try (p/shell {:dir workspace :out :discard :err :discard :continue true} bazel "shutdown")
           (catch Exception _ nil)))
    ;; jj discards only an undescribed empty working copy on forget, so a wip one goes explicitly.
    (when known? (jj-out repo "--ignore-working-copy" "abandon" "-r" (str at " & " placeholder " & ~::default@")))
    (when known? (jj-out repo "--ignore-working-copy" "workspace" "forget" name))
    ;; Before the workspace, whose directory is what sweep! finds again after a crash.
    (delete-output-base! bazel-root workspace)
    (when (fs/exists? workspace) (fs/delete-tree workspace))
    (when (seq scratch-repos) (retire-scratch! w scratch-repos {:bazel bazel :bazel-root bazel-root}))
    bookmark))

(defn retirable?
  "Whether Worker W's workspace goes: a done Worker's at once, since its work
  landed; a failed or cancelled one's once its thread is resolved, so it can be
  inspected until then. No Worker, for a directory nothing owns, also goes."
  [st w]
  (or (nil? w)
      (= :done (:state w))
      (boolean (and (#{:failed :cancelled} (:state w)) (get-in st [:threads (:thread w) :resolved-at])))))

(defn landed-ids
  "The change ids that done Workers of REPO landed in ST, which land! adds to the line."
  [st repo]
  (keep #(when (and (= :done (:state %)) (= repo (:repo %))) (:landed %)) (vals (:workers st))))

(defn kept-milestone
  "The milestone that tells the person why WORKER's landing at TIP left their
  working copy in REPO where it was, from R, what advance! returned, or nil
  when it moved."
  [{:keys [worker repo tip]} r]
  (when (map? r)
    (let [short (subs tip 0 (min 8 (count tip)))
          how (str "To take it: jj rebase -r @ -d " short " in " repo ".")]
      (case (:kept r)
        :not-empty (str worker " landed " short ". Your working copy has changes, so it was left where it is. " how
                        " To always move it, set :move-working-copy :always in policy.edn.")
        :off-line (let [at (subs (:at r) 0 (min 8 (count (:at r))))]
                    (str worker " landed " short " beside your commit " at ", which it does not contain, so your working copy stays on your commit."
                         " To put yours on top: jj rebase -b @ -d " short " in " repo "."))
        :conflicts (str worker " landed " short ". Your working copy's changes would conflict with it, so it was left where it is. " how
                        " Then resolve the conflicts jj reports.")
        :editing (str worker " landed " short " on top of " (subs (:at r) 0 (min 8 (count (:at r))))
                      ", the commit your working copy edits (jj edit), so it stays there. To work on the tip: jj new "
                      short " in " repo ".")
        (str worker " landed " short ", but moving your working copy failed: " (:message r) " " how)))))

(defn orphans
  "The workspace directories under DIR/workspaces that no live Worker of ST
  owns, as {:workspace :worker :state :repo}, each with its Worker or nil."
  [dir st]
  (let [owner (into {} (keep #(when (:workspace %) [(str (:workspace %)) %]) (vals (:workers st))))]
    (vec (for [d (when (fs/directory? (fs/path dir "workspaces")) (sort (map str (fs/list-dir (fs/path dir "workspaces")))))
               :let [w (owner d)]
               :when (and (fs/directory? d) (retirable? st w))]
           {:workspace d :worker (:id w) :state (:state w) :repo (or (repo-of d) (:repo w))}))))

(def impl
  "The controller's default :launch steps for workspaces."
  {:workspace! workspace! :land! land! :advance! advance! :retire! retire!})
