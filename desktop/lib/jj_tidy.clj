(ns jj-tidy
  "jj-tidy (T387): tidy a jj repo's history in three steps. gather reads a
  repo into facts, plan turns facts into actions (mechanical, applied after
  confirmation) and flags (for the person or the agent), and apply! runs the
  actions, logging each with the jj operation that undoes it.

  Trunk is the local main or master bookmark, else a main to be made. Which
  workspaces are a varv Worker's comes from skal's jjws (T362), which asks
  varv super: a change reachable only from a kept, non-default workspace's
  working copy belongs to that workspace, and jj-tidy never touches it."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [repos]
            [snabb-only]))

;; jj

(def ^:private sep (str (char 31)))

(defn- jj* [dir & args] (apply p/sh {:dir (str dir) :continue true} "jj" "--no-pager" "--color=never" args))

(defn jj
  "jj's output in DIR, throwing on failure."
  [dir & args]
  (let [{:keys [exit out err]} (apply jj* dir args)]
    (if (zero? exit) out (throw (ex-info (str/trim err) {:dir dir :args args})))))

(defn- jjr "jj without snapshotting." [dir & args] (apply jj dir "--ignore-working-copy" args))

(defn- tpl
  "A jj template printing FIELDS on one line, apart by the unit separator.
  jj's single-quoted strings take the characters as they are."
  [& fields]
  (str (str/join (str " ++ '" sep "' ++ ") fields) " ++ '" \newline "'"))

(defn- rows [out] (for [l (str/split-lines out) :when (seq l)] (str/split l (re-pattern sep) -1)))

(defn- ids [dir revset] (mapv first (rows (jjr dir "log" "--no-graph" "-r" revset "-T" (tpl "commit_id")))))

(defn- lit [s] (str "'" s "'"))

(defn op-id [dir] (str/trim (jjr dir "op" "log" "-n1" "--no-graph" "-T" "id.short(12)")))

;; Repos

(defn main-checkout
  "The main checkout of the repo whose workspace holds DIR, nil outside jj."
  [dir]
  (let [r (jj* dir "--ignore-working-copy" "workspace" "root")]
    (when (zero? (:exit r))
      (let [root (str/trim (:out r)) ptr (fs/path root ".jj" "repo")]
        (str (fs/real-path (if (fs/regular-file? ptr)
                             (fs/parent (fs/parent (fs/normalize (fs/path root ".jj" (str/trim (slurp (str ptr)))))))
                             root)))))))

(defn remotes
  "The git remotes of DIR's repo, by name (jj git remote list). jj-tidy
  leaves a repo without one alone unless forced: nothing else holds its
  history."
  [dir]
  (vec (for [l (str/split-lines (jjr dir "git" "remote" "list")) :when (seq l)] (first (str/split l #" ")))))

(defn- git-dir [dir]
  (let [store (fs/path dir ".jj" "repo" "store")
        target (fs/path store "git_target")]
    (when (fs/exists? target) (str (fs/normalize (fs/path store (str/trim (slurp (str target)))))))))

(defn- check-cmds
  "How DIR proves a trunk: ./check.sh, plus guix build -f guix.scm for a Zig
  repo whose check.sh does not build its Guix recipe (T372); make test
  (with REV=@- when the Makefile defaults REV to @, since the check workspace's
  @ is an empty change on top of TO) without check.sh; nil when it has neither."
  [dir]
  (let [has #(fs/exists? (fs/path dir %))
        check (when (has "check.sh") (slurp (str (fs/path dir "check.sh"))))
        mk (when (and (not check) (has "Makefile")) (slurp (str (fs/path dir "Makefile"))))]
    (cond check (cond-> ["./check.sh"]
                  (and (has "build.zig") (has "guix.scm") (not (str/includes? check "guix build")))
                  (conj "guix build -f guix.scm"))
          (and mk (re-find #"(?m)^test:" mk))
          [(if (re-find #"(?m)^REV\s*\?=\s*@" mk) "make test REV=@-" "make test")])))

;; Gather

(def ^:private commit-tpl
  (tpl "change_id" "commit_id" "parents.map(|c| c.commit_id()).join(',')" "empty" "conflict"
       "divergent" "description.first_line()" "if(description, 'd', '')"
       "local_bookmarks.map(|b| b.name()).join(',')" "committer.timestamp().format('%s')"))

(def ^:private bookmark-tpl
  (tpl "name" "remote" "present" "conflict" "tracked" "if(normal_target, normal_target.commit_id())"))

(defn- skal
  "skal -c CMD's output in DIR, nil when skal fails."
  [dir cmd]
  (try (let [r (p/sh {:dir (str dir) :continue true :in ""} "skal" "-c" cmd)]
         (when (zero? (:exit r)) (:out r)))
       (catch Exception _ nil)))

(defn- shq [s] (str "'" (str/replace (str s) "'" "'\\''") "'"))

(defn- jjws-rows
  "skal's jjws rows for DIR's workspaces (all but default and the main
  checkout), each with :verdict and :why from jjws plan; nil without skal."
  [dir]
  (when-let [out (skal dir "jjws | to edn")]
    (vec (for [row (edn/read-string {:default (fn [_ v] v)} out)]
           (if (:keep row)
             (assoc row :verdict :keep :why (:keep row))
             (let [[v why] (str/split (str/trim (or (skal dir (str "jjws plan " (shq (:name row)))) "ask")) #"\t" 2)]
               (assoc row :verdict (keyword v) :why (or why ""))))))))

(defn- workspace-facts
  "Every workspace of DIR as {:name :commit :path :verdict :why}, :person on
  the ones jjws leaves out (default, the main checkout). Without skal every
  other workspace is kept as if a Worker owned it."
  [dir]
  (let [ws (rows (jjr dir "workspace" "list" "-T" (tpl "name" "target.commit_id()" "root")))
        jjws (jjws-rows dir)
        by-name (into {} (map (juxt :name identity)) jjws)]
    (vec (for [[name commit root] ws
               :let [row (by-name name)]]
           (cond row (merge {:name name :commit commit :path root} (select-keys row [:verdict :why :worker]))
                 (or (= "default" name) (and (fs/exists? root) (= (str (fs/real-path root)) dir)))
                 {:name name :commit commit :path root :verdict :keep :person true :why "the person's"}
                 :else {:name name :commit commit :path root :verdict :keep
                        :why (if jjws "not listed by jjws" "skal jjws unavailable")})))))

(defn- leftover-dirs
  "Folders holding a jj workspace of DIR's repo that jj no longer lists:
  beside the repo, in its .jj-workspaces, in varv's workspaces dirs and /tmp."
  [dir roots]
  (let [store (str (fs/real-path (fs/path dir ".jj" "repo")))
        home (or (System/getenv "HOME") (str (fs/home)))
        data (remove nil? [(System/getenv "XDG_DATA_HOME") (str home "/.local/share")])
        scan (concat [(fs/parent dir) (fs/path dir ".jj-workspaces") "/tmp"]
                     (for [d data app ["bbh" "varv"]] (str d "/" app "/super/workspaces")))
        listed (set (map #(str (fs/real-path %)) (filter fs/exists? roots)))]
    (vec (distinct
          (for [s scan :when (fs/directory? s)
                d (try (fs/list-dir s) (catch Exception _ []))
                :let [ptr (fs/path d ".jj" "repo")]
                :when (and (fs/regular-file? ptr)
                           (= store (try (str (fs/real-path (fs/path d ".jj" (str/trim (slurp (str ptr))))))
                                         (catch Exception _ nil)))
                           (not (listed (str (fs/real-path d)))))]
            (str (fs/real-path d)))))))

(defn- tracked-output
  "Files in COMMIT that the repo's and the global ignore rules
  (desktop/configs/git/ignore, T354) call build output."
  [dir commit]
  (when-let [g (git-dir dir)]
    (let [files (jjr dir "file" "list" "-r" commit)
          r (p/sh {:in files :continue true} "git" (str "--git-dir=" g) (str "--work-tree=" dir)
                  "check-ignore" "--no-index" "--stdin")]
      (vec (remove str/blank? (str/split-lines (:out r)))))))

(def large-bytes (* 5 1024 1024))

(defn- large-files [dir commit]
  (when-let [g (git-dir dir)]
    (vec (for [l (str/split-lines (:out (p/sh {:continue true} "git" (str "--git-dir=" g) "ls-tree" "-r" "-l" commit)))
               :let [[_ size path] (re-find #"^\S+ blob \S+\s+(\d+)\t(.*)$" l)]
               :when (and size (> (parse-long size) large-bytes))]
           {:path path :bytes (parse-long size)}))))

(defn- split-list [s] (vec (remove str/blank? (str/split s #","))))

(defn trunk-revset [tname] (if tname (str "bookmarks(exact:" (lit tname) ")") "root()"))

(defn gather
  "The facts plan reads about the repo whose main checkout is DIR. Snapshots
  DIR's own working copy only."
  [dir]
  (let [dir (str (fs/real-path dir))
        _ (jj dir "log" "--no-graph" "-r" "@" "-T" "''")
        op (op-id dir)
        bms (vec (for [[name remote present conflict tracked target]
                       (rows (jjr dir "bookmark" "list" "--all-remotes" "-T" bookmark-tpl))
                       :when (not= "git" remote)]
                   {:name name :remote (not-empty remote) :present (= "true" present)
                    :conflict (= "true" conflict) :tracked (= "true" tracked) :target (not-empty target)}))
        tname (some (fn [n] (when (some #(and (= n (:name %)) (nil? (:remote %)) (:present %)) bms) n)) ["main" "master"])
        trev (trunk-revset tname)
        tcs (ids dir trev)
        changes (vec (for [[ch c ps e cf dv line d bm ts]
                           (rows (jjr dir "log" "--no-graph" "-r" (str "(mutable() ~ ::(" trev ")) | " trev) "-T" commit-tpl))]
                       {:change ch :commit c :parents (split-list ps)
                        :empty (= "true" e) :conflict (= "true" cf) :divergent (= "true" dv)
                        :desc line :described (= "d" d) :bookmarks (split-list bm) :time (parse-long ts)}))
        changes (mapv (fn [{:keys [commit parents] :as c}]
                        (cond-> c
                          (next parents) (assoc :redundant (< (count (ids dir (str "heads(parents(" commit "))")))
                                                              (count parents)))))
                      changes)
        merged (set (mapcat (comp split-list first)
                            (rows (jjr dir "log" "--no-graph" "-r" (str "::(" trev ") & bookmarks()")
                                       "-T" (tpl "local_bookmarks.map(|b| b.name()).join(',')")))))
        origin (some #{"origin"} (remotes dir))
        unpushed (when (and origin tname (some #(and (= tname (:name %)) (= "origin" (:remote %))) bms))
                   (count (ids dir (str "::(" trev ") ~ ::remote_bookmarks(exact:" (lit tname) ", exact:'origin')"))))
        tc (when (= 1 (count tcs)) (first tcs))
        ws (workspace-facts dir)]
    {:repo dir :name (str (fs/file-name dir)) :op op :now (quot (System/currentTimeMillis) 1000)
     :trunk {:name tname :commit tc}
     :changes changes :workspaces ws
     :bookmarks (mapv #(cond-> % (and (nil? (:remote %)) (merged (:name %))) (assoc :merged true)) bms)
     :unpushed unpushed
     :check (check-cmds dir)
     :tracked-output (when (and tc tname) (tracked-output dir tc))
     :large (when (and tc tname) (large-files dir tc))
     :leftover-dirs (leftover-dirs dir (map :path ws))
     ;; T404: scripts that are not snabb's (snabb-only), by path.
     :not-snabb (try (vec (distinct (map :path (snabb-only/findings dir)))) (catch Exception _ []))
     :status (repos/status (repos/repo dir))}))

;; Plan

(defn- ancestors-in
  "The commits of BY (commit -> change) reachable from STARTS through parents."
  [by starts]
  (loop [seen #{} todo (vec (filter by starts))]
    (if-let [c (peek todo)]
      (recur (conj seen c) (into (pop todo) (remove seen (filter by (:parents (by c))))))
      seen)))

(def stale-days 30)

(defn owned
  "commit -> workspace name for the changes reachable only from a kept
  workspace that is not the person's."
  [{:keys [changes workspaces]}]
  (let [by (into {} (map (juxt :commit identity)) changes)
        kept (remove #(#{:delete :forget} (:verdict %)) workspaces)
        person (ancestors-in by (map :commit (filter :person kept)))]
    (into {} (for [w (remove :person kept) c (ancestors-in by [(:commit w)]) :when (not (person c))]
               [c (:name w)]))))

(defn plan
  "FACTS from gather as {:actions [...] :flags [...]}. An action only removes
  an empty change, forgets a workspace jjws would remove, drops a merge's
  redundant parent, deletes a merged local bookmark or moves trunk forward
  along a line of described changes, in a repo with a check; everything else
  is a flag."
  [{:keys [trunk changes workspaces bookmarks unpushed check now] :as facts}]
  (let [by (into {} (map (juxt :commit identity)) changes)
        tc (:commit trunk)
        tname (or (:name trunk) "main")
        forgets (filter #(#{:delete :forget} (:verdict %)) workspaces)
        owned (owned facts)
        wc (set (map :commit (remove (set forgets) workspaces)))
        forgot-wc (set (map :commit forgets))
        children (reduce (fn [m {:keys [commit parents]}] (reduce #(update %1 %2 (fnil conj []) commit) m parents))
                         {} changes)
        off (vals (dissoc by tc))
        ;; Rewriting a commit rebases what sits on it, so nothing under a
        ;; Worker's changes is rewritten either.
        under-owned (ancestors-in by (keys owned))
        abandon? (fn [{:keys [commit empty conflict bookmarks parents]}]
                   (and empty (not conflict) (not (wc commit)) (not (under-owned commit)) (empty? bookmarks)
                        (not (and (next parents) (seq (children commit))))))
        abandons (filter abandon? off)
        gone (set (map :commit abandons))
        kids (fn kids [c] (mapcat #(if (gone %) (kids %) [%]) (children c)))
        landable? (fn [c] (let [{:keys [empty conflict divergent described parents]} (by c)]
                            (and (not empty) (not conflict) (not divergent) described (= 1 (count parents))
                                 (not (wc c)) (not (owned c)))))
        chain (when tc (loop [c tc path []]
                         (let [ks (filter landable? (kids c))]
                           (if (= 1 (count ks)) (recur (first ks) (conj path (first ks))) path))))
        rest (set (remove (some-fn gone (set chain) owned wc) (map :commit off)))
        ch #(select-keys (by %) [:change :commit :desc])
        local (into {} (for [b bookmarks :when (nil? (:remote b))] [(:name b) b]))
        tracked (set (for [b bookmarks :when (and (:remote b) (:tracked b))] (:name b)))]
    {:owned (vec (for [[c w] owned] {:change (:change (by c)) :workspace w}))
     :actions
     (vec (concat
           (for [w forgets] {:act :forget-workspace :name (:name w) :path (:path w) :verdict (:verdict w) :why (:why w)})
           (for [{:keys [commit]} abandons]
             (assoc (ch commit) :act :abandon :why (if (forgot-wc commit) "empty working copy of a forgotten workspace" "empty")))
           (for [{:keys [commit redundant]} off :when (and redundant (not (gone commit)) (not (under-owned commit)))]
             (assoc (ch commit) :act :simplify-parents :why "a merge parent is an ancestor of another parent"))
           (for [{:keys [name present merged conflict]} (vals local)
                 :when (and present merged (not conflict) (not= name tname) (not (tracked name)))]
             {:act :delete-bookmark :name name :why (str "merged into " tname)})
           (when (and (seq chain) check)
             [{:act :move-trunk :bookmark tname :create (nil? (:name trunk)) :from tc :to (last chain)
               :changes (mapv (comp :change by) chain) :check check}])))
     :flags
     (vec (concat
           (for [{:keys [commit conflict divergent described empty]} off
                 :when (not (owned commit))
                 kind [(when conflict :conflict) (when divergent :divergent)
                       (when (and (not described) (not empty) (not (wc commit))) :undescribed)]
                 :when kind]
             (assoc (ch commit) :flag kind))
           (for [c rest :when (not-any? rest (kids c))]
             (assoc (ch c) :flag :off-trunk :count (count (filter rest (ancestors-in by [c])))))
           (for [w workspaces :when (= :ask (:verdict w))] {:flag :workspace :name (:name w) :path (:path w) :why (:why w)})
           (for [{:keys [name remote present conflict tracked target]} bookmarks
                 :let [l (local name) t (by target)
                       kind (cond conflict :conflicted-bookmark
                                  (and remote tracked present (not (:present l))) :deleted-bookmark
                                  (and remote tracked (:merged l) (not= name tname)) :merged-bookmark
                                  (and (nil? remote) present (not (:merged l)) t (not= name tname)
                                       (> (- now (:time t)) (* stale-days 86400))) :stale-bookmark)]
                 :when kind]
             {:flag kind :name (if remote (str name "@" remote) name)})
           (when (and (seq chain) (nil? check))
             [(assoc (ch (last chain)) :flag :no-check :name tname :count (count chain))])
           (when (pos? (or unpushed 0)) [{:flag :unpushed :count unpushed :name tname}])
           (for [path (:tracked-output facts)] {:flag :tracked-output :path path})
           (for [{:keys [path bytes]} (:large facts)] {:flag :large-file :path path :bytes bytes})
           (for [d (:leftover-dirs facts)] {:flag :leftover-dir :path d})
           (for [p (:not-snabb facts)] {:flag :not-snabb :path p})))}))

;; Words

(defn- short [c] (some-> c (subs 0 (min 8 (count c)))))

(defn describe-action [{:keys [act name path verdict why change commit desc bookmark create from to changes check]}]
  (case act
    :forget-workspace (str "forget workspace " name (when (= :delete verdict) (str " and delete " path)) (when (seq why) (str " (" why ")")))
    :abandon (str "abandon " (short change) " " (short commit) " (" why ")" (when (seq desc) (str ": " desc)))
    :simplify-parents (str "simplify parents of " (short change) " (" why ")")
    :delete-bookmark (str "delete bookmark " name " (" why ")")
    :move-trunk (str (if create "create " "move ") bookmark (when-not create (str " " (short from))) " -> " (short to)
                     " (+" (count changes) ", check: " (if check (str/join " && " check) "none") ")")))

(def flag-words
  {:conflict "conflicted change: resolve it"
   :not-snabb "not snabb (Python or bb; snabb-only): port it, or allow it in .snabb-only"
   :divergent "divergent change id: keep one"
   :undescribed "non-empty change with no description: describe it"
   :off-trunk "off trunk: land it (jj-tidy land) or leave it"
   :workspace "workspace jjws would ask about"
   :conflicted-bookmark "conflicted bookmark"
   :deleted-bookmark "deleted here, still on the remote: jj git push --deleted, which needs you"
   :merged-bookmark "merged into trunk but tracked on a remote: delete it and push, which needs you"
   :stale-bookmark (str "bookmark untouched for " stale-days "+ days and not merged")
   :no-check "no check.sh, so trunk stays: move it by hand once you trust it"
   :unpushed "trunk changes origin lacks: jj git push, which needs you"
   :tracked-output "tracked build output (ignored by the git ignore rules)"
   :large-file "tracked file over 5 MB"
   :leftover-dir "folder of a forgotten workspace: jj never saw what is in it"})

(defn describe-flag [{:keys [flag change desc count name path why bytes]}]
  (str (flag-words flag) ": "
       (str/join " " (remove nil? [(short change) (when count (str "(" count ")")) name path
                                     (when bytes (str (quot bytes 1048576) " MB")) (not-empty why) (not-empty desc)]))))

(defn render
  "The plan of FACTS as lines for the person."
  [facts {:keys [actions flags]}]
  (let [row (:status facts)]
    (str/join "\n"
              (concat [(repos/line row)]
                      (when (seq actions) (cons "  plan:" (map #(str "    " (describe-action %)) actions)))
                      (when (seq flags) (cons "  needs a look:" (map #(str "    " (describe-flag %)) flags)))))))

;; Apply

(defn state-dir []
  (str (or (System/getenv "XDG_STATE_HOME") (str (or (System/getenv "HOME") (fs/home)) "/.local/state")) "/jj-tidy"))

(defn- log!
  "Appends ENTRY to the undo log, with how to undo its operation."
  [repo entry]
  (let [f (str (state-dir) "/log.edn")
        e (cond-> (assoc entry :at (str (java.time.Instant/now)) :repo repo)
            (:op entry) (assoc :undo (str "jj -R " repo " op revert " (:op entry))))]
    (fs/create-dirs (state-dir))
    (spit f (str (pr-str e) "\n") :append true)
    e))

(defn- jj-op!
  "Runs a mutating jj command in REPO, snapshotting first: one that ignored
  the working copy would leave it stale, and its next snapshot would make
  its change divergent; {:op new-op} when it made one, {:op nil}
  when it changed nothing, {:error msg} when jj failed."
  [repo & args]
  (let [before (op-id repo)
        {:keys [exit err]} (apply jj* repo args)
        after (op-id repo)]
    (cond (not (zero? exit)) {:error (str/trim err)}
          (= before after) {:op nil}
          :else {:op after})))

(defn- revset-of [commits] (str "(" (str/join " | " (map #(str "present(" % ")") commits)) ")"))

(defn run-checks!
  "Runs CMDS in a throwaway workspace at commit TO; true when all pass.
  Output goes to a log file in state-dir."
  [repo to cmds]
  (let [name (str "jj-tidy-check-" (System/currentTimeMillis))
        path (str (fs/create-temp-dir {:prefix "jj-tidy-check-"}))
        log (str (state-dir) "/" name ".log")]
    (fs/create-dirs (state-dir))
    (try
      (fs/delete path)
      (jj repo "workspace" "add" "--name" name "-r" to path)
      (println "  checking" (short to) "with" (str/join " && " cmds) "- log:" log)
      (every? (fn [cmd] (zero? (:exit @(p/process {:dir path :out :append :err :append :out-file (fs/file log) :err-file (fs/file log)} cmd))))
              cmds)
      (finally
        (let [wc (ids repo (str "present(" name "@)"))]
          (jj* repo "workspace" "forget" name)
          ;; The check's own scratch commit, even when the check wrote into it.
          (when (seq wc) (jj* repo "abandon" (revset-of wc))))
        (fs/delete-tree path)))))

(defn- move-trunk! [repo {:keys [bookmark create from to check]}]
  (let [now (ids repo (trunk-revset (when-not create bookmark)))]
    (cond (not= (if create (ids repo "root()") [from]) now) {:error (str bookmark " moved meanwhile")}
          (and check (not (run-checks! repo to check))) {:error "check failed"}
          create (jj-op! repo "bookmark" "create" bookmark "-r" to)
          :else (jj-op! repo "bookmark" "set" bookmark "-r" to))))

(defn- run-action!
  "Runs one action of REPO's plan. A change is named by change id and found
  again now, as an earlier action may have rewritten it (naming a hidden
  commit would bring it back), with its plan's conditions in the revset, so
  one that gained content meanwhile is left alone. Trunk moves only when a
  fresh plan still moves it over the same changes."
  [repo {:keys [act name change] :as a}]
  (case act
    :forget-workspace (let [out (str/trim (or (skal repo (str "jjws rm " (shq name) " safe")) "no\tskal failed"))
                            [removed why] (str/split out #"\t" 2)]
                        (if (= "no" removed) {:error why} {:op (op-id repo) :removed removed}))
    :abandon (jj-op! repo "abandon" (str "change_id(" change ") & empty() & mutable() ~ working_copies() ~ bookmarks()"))
    :simplify-parents (jj-op! repo "simplify-parents" "-r" (str "change_id(" change ") & mutable()"))
    :delete-bookmark (jj-op! repo "bookmark" "delete" (str "exact:" (lit name)))
    :move-trunk (let [fresh (some #(when (= :move-trunk (:act %)) %) (:actions (plan (gather repo))))]
                  (if (= (:changes fresh) (:changes a))
                    (move-trunk! repo fresh)
                    {:error "trunk's line changed since the plan"}))))

(defn- log-result! [repo {:keys [act] :as a} r]
  (log! repo (merge (select-keys a [:act :name :change :commit :bookmark :from :to :changes :path :verdict])
                    (select-keys r [:op :error :removed])
                    (when (and (= :forget-workspace act) (= "forgot+deleted" (:removed r)))
                      {:note "folder deleted: not undoable by jj"})
                    (when (and (contains? r :op) (nil? (:op r)) (not (:error r))) {:error "nothing to do: it changed meanwhile"}))))

(defn apply-action!
  "Runs one action of REPO's plan and logs it; the log entry."
  [repo a]
  (log-result! repo a (run-action! repo a)))

(defn apply!
  "Applies PLAN's actions to REPO in order; the log entries."
  [repo {:keys [actions]}]
  (mapv #(apply-action! repo %) actions))

;; Land

(defn land!
  "Rebases REV's changes off trunk onto trunk and moves trunk to REV after
  its check passes; the rebase is reverted when anything fails. Refuses
  owned, conflicted, empty or undescribed changes."
  [repo rev]
  (let [facts (gather repo)
        {:keys [name commit]} (:trunk facts)
        tname (or name "main")
        trev (trunk-revset name)
        owned (owned facts)
        [to & more] (ids repo rev)
        stack (when to (ids repo (str "::" to " ~ ::(" trev ")")))
        moved (when to (ids repo (str "roots(::" to " ~ ::(" trev "))::")))
        by (into {} (map (juxt :commit identity)) (:changes facts))
        bad (for [c stack :let [x (by c)]
                  :when (or (nil? x) (owned c) (:conflict x) (:empty x) (not (:described x)))]
              (str (short c) (cond (nil? x) " immutable" (owned c) (str " owned by " (owned c)) (:conflict x) " conflicted"
                                   (:empty x) " empty" :else " undescribed")))
        theirs (keep owned moved)]
    (cond (nil? (:check facts)) {:error "no check.sh to prove the land: land it by hand"}
          (or (nil? to) more) {:error (str rev " is not one commit")}
          (empty? stack) {:error (str rev " is already on " tname)}
          (seq bad) {:error (str "will not land: " (str/join ", " bad))}
          (seq theirs) {:error (str "rebasing would move a Worker's changes: " (str/join ", " (distinct theirs)))}
          :else
          (let [rb (if (some #(= commit %) (:parents (by (last stack))))
                     {:op nil}
                     (jj-op! repo "rebase" "-b" to "-d" (or commit "root()")))
                undo! #(when-let [op (:op rb)] (jj* repo "op" "revert" op))]
            (if (:error rb)
              rb
              (let [_ (when (:op rb) (log! repo {:act :rebase :changes (mapv (comp :change by) stack) :op (:op rb)}))
                    head (first (ids repo (str "change_id(" (:change (by to)) ")")))
                    conflicted (ids repo (str "(::" head " ~ ::(" trev ")) & conflicts()"))]
                (if (seq conflicted)
                  (do (undo!) {:error (str "rebase conflicts in " (str/join ", " (map short conflicted)) "; reverted")})
                  (let [a {:act :move-trunk :bookmark tname :create (nil? name) :from (or commit (first (ids repo "root()")))
                           :to head :changes (mapv (comp :change by) stack) :check (:check facts)}
                        r (log-result! repo a (move-trunk! repo a))]
                    (when (:error r) (undo!))
                    r))))))))
