(ns jj-tidy
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [jjws]
            [repos]
            [snabb-only]))

(def ^:private sep (str (char 31)))

(defn- jj* [dir & args] (apply p/sh {:dir (str dir) :continue true} "jj" "--no-pager" "--color=never" args))

(defn jj [dir & args]
  (let [{:keys [exit out err]} (apply jj* dir args)]
    (if (zero? exit) out (throw (ex-info (str/trim err) {:dir dir :args args})))))

(defn- jjr [dir & args] (apply jj dir "--ignore-working-copy" args))

(defn- tpl [& fields]
  (str (str/join (str " ++ '" sep "' ++ ") fields) " ++ '" \newline "'"))

(defn- rows [out] (for [l (str/split-lines out) :when (seq l)] (str/split l (re-pattern sep) -1)))

(defn- ids [dir revset] (mapv first (rows (jjr dir "log" "--no-graph" "-r" revset "-T" (tpl "commit_id")))))

(defn- lit [s] (str "'" s "'"))

(defn op-id [dir] (str/trim (jjr dir "op" "log" "-n1" "--no-graph" "-T" "id.short(12)")))

(defn main-checkout [dir]
  (let [r (jj* dir "--ignore-working-copy" "workspace" "root")]
    (when (zero? (:exit r))
      (let [root (str/trim (:out r)) ptr (fs/path root ".jj" "repo")]
        (str (fs/real-path (if (fs/regular-file? ptr)
                             (fs/parent (fs/parent (fs/normalize (fs/path root ".jj" (str/trim (slurp (str ptr)))))))
                             root)))))))

(defn remotes [dir]
  (vec (for [l (str/split-lines (jjr dir "git" "remote" "list")) :when (seq l)] (first (str/split l #" ")))))

(defn- git-dir [dir]
  (let [store (fs/path dir ".jj" "repo" "store")
        target (fs/path store "git_target")]
    (when (fs/exists? target) (str (fs/normalize (fs/path store (str/trim (slurp (str target)))))))))

(defn- check-cmds [dir]
  (let [has #(fs/exists? (fs/path dir %))
        check (when (has "check.sh") (slurp (str (fs/path dir "check.sh"))))
        mk (when (and (not check) (has "Makefile")) (slurp (str (fs/path dir "Makefile"))))]
    (cond check (cond-> ["./check.sh"]
                  (and (has "build.zig") (has "guix.scm") (not (str/includes? check "guix build")))
                  (conj "guix build -f guix.scm"))
          (and mk (re-find #"(?m)^test:" mk))
          [(if (re-find #"(?m)^REV\s*\?=\s*@" mk) "make test REV=@-" "make test")])))

(def ^:private commit-tpl
  (tpl "change_id" "commit_id" "parents.map(|c| c.commit_id()).join(',')" "empty" "conflict"
       "divergent" "description.first_line()" "if(description, 'd', '')"
       "local_bookmarks.map(|b| b.name()).join(',')" "committer.timestamp().format('%s')"))

(def ^:private bookmark-tpl
  (tpl "name" "remote" "present" "conflict" "tracked" "if(normal_target, normal_target.commit_id())"))

(defn- jjws-rows [dir]
  (vec (for [row (jjws/workspaces [dir] {:cwd dir})]
         (if (:keep row)
           (assoc row :verdict :keep :why (:keep row))
           (let [{:keys [keep act why ask]} (jjws/decide row)]
             (cond keep (assoc row :verdict :keep :why keep)
                   act (assoc row :verdict act :why (or why ""))
                   :else (assoc row :verdict :ask :why (or ask ""))))))))

(defn- workspace-facts [dir]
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

(def leftover-idle-hours 24)

(defn- stdin-lines [in & argv]
  (let [{:keys [exit out]} (apply p/sh {:in in :continue true} argv)]
    ;; git check-ignore exits 1 when it matches nothing.
    (when (#{0 1} exit) (remove str/blank? (str/split-lines out)))))

(defn leftover-keep
  "Why the forgotten workspace folder PATH of the repo at DIR must stay, nil when
  deleting it loses nothing: every file has its content in a commit jj still stores,
  hidden ones included, or is ignored output no such commit ever tracked. Anything
  unreadable keeps it."
  [dir path]
  (let [find-in (fn [& args] (let [{:keys [exit out]} (apply p/sh {:continue true} "find" path args)]
                               (when (zero? exit) (vec (remove str/blank? (str/split out #"\x00"))))))
        g (git-dir dir)
        repos (find-in "-mindepth" "1" "(" "-name" ".git" "-o" "-name" ".jj" ")" "!" "-path" (str path "/.jj") "-prune" "-print0")
        fresh (find-in "-newermt" (str "@" (- (quot (System/currentTimeMillis) 1000) (* leftover-idle-hours 3600))) "-print0" "-quit")
        files (find-in "-path" (str path "/.jj") "-prune" "-o" "!" "-type" "d" "-print0")]
    (cond
      (not (and g repos fresh files)) "could not be read"
      (seq repos) (str "holds a repository of its own: " (first repos))
      (seq fresh) (str "changed in the last " leftover-idle-hours " h")
      (some #(re-find #"[\n\"\\]" %) files) "has a file name git would quote"
      :else
      (let [rel (map #(subs % (inc (count path))) files)
            git ["git" (str "--git-dir=" g) (str "--work-tree=" path)]
            ignored (apply stdin-lines (str/join "\n" rel) (concat git ["-c" "core.quotePath=false" "check-ignore" "--no-index" "--stdin"]))
            ;; jj keeps snapshotting a tracked file that an ignore rule matches.
            {:keys [exit out]} (p/sh {:continue true} "git" (str "--git-dir=" g) "log" "--all" "-m" "--no-renames"
                                     "--diff-filter=A" "--format=" "--name-only" "-z")
            tracked (when (zero? exit) (set (str/split out #"[\x00\n]+")))
            left (remove (set (remove tracked ignored)) rel)
            full #(str path "/" %)
            {odd true plain false} (group-by #(not (fs/regular-file? (full %) {:nofollow-links true})) left)
            hashes (when (seq plain)
                     (stdin-lines (str/join "\n" (map full plain)) "git" "hash-object" "--no-filters" "--stdin-paths"))
            stored (when (seq plain)
                     (into #{} (map #(first (str/split % #" "))) (stdin-lines "" "git" (str "--git-dir=" g) "rev-list" "--objects" "--all")))
            unsaved (concat odd (keep (fn [[f h]] (when-not (contains? stored h) f)) (map vector plain hashes)))]
        (cond
          (or (nil? ignored) (nil? tracked) (not= (count hashes) (count plain))) "could not be read"
          (seq unsaved) (str "no commit has " (first unsaved)
                             (when (next unsaved) (str " and " (dec (count unsaved)) " more"))))))))

(defn- leftover-dirs [dir roots]
  (let [store (str (fs/real-path (fs/path dir ".jj" "repo")))
        home (or (System/getenv "HOME") (str (fs/home)))
        data (remove nil? [(System/getenv "XDG_DATA_HOME") (str home "/.local/share")])
        scan (concat [(fs/parent dir) (fs/path dir ".jj-workspaces") "/tmp"]
                     (for [d data app ["bbh" "varv"]] (str d "/" app "/super/workspaces")))
        listed (set (map #(str (fs/real-path %)) (filter fs/exists? roots)))
        ours? (fn [d]
                (let [ptr (fs/path d ".jj" "repo")]
                  (and (fs/regular-file? ptr)
                       (= store (try (str (fs/real-path (fs/path d ".jj" (str/trim (slurp (str ptr))))))
                                     (catch Exception _ nil))))))]
    (vec (for [path (distinct (for [s scan :when (fs/directory? s)
                                    d (try (fs/list-dir s) (catch Exception _ []))
                                    :when (ours? d)]
                                (str (fs/real-path d))))
               :when (not (listed path))]
           {:path path :keep (leftover-keep dir path)}))))

(defn- tracked-output [dir commit]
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
  ([dir] (gather dir {}))
  ([dir {:keys [skip-snabb-only?]}]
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
     :not-snabb (if skip-snabb-only? [] (try (vec (distinct (map :path (snabb-only/findings dir)))) (catch Exception _ [])))
     :status (repos/status (repos/repo dir))})))

(defn- ancestors-in [by starts]
  (loop [seen #{} todo (vec (filter by starts))]
    (if-let [c (peek todo)]
      (recur (conj seen c) (into (pop todo) (remove seen (filter by (:parents (by c))))))
      seen)))

(def stale-days 30)

(defn owned [{:keys [changes workspaces]}]
  (let [by (into {} (map (juxt :commit identity)) changes)
        kept (remove #(#{:delete :forget} (:verdict %)) workspaces)
        person (ancestors-in by (map :commit (filter :person kept)))]
    (into {} (for [w (remove :person kept) c (ancestors-in by [(:commit w)]) :when (not (person c))]
               [c (:name w)]))))

(defn plan [{:keys [trunk changes workspaces bookmarks unpushed check now] :as facts}]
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
           (for [{:keys [path keep]} (:leftover-dirs facts) :when (nil? keep)]
             {:act :delete-leftover :path path :why "idle, and every file in it is in jj's store or ignored"})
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
           (for [{:keys [path keep]} (:leftover-dirs facts) :when keep] {:flag :leftover-dir :path path :why keep})
           (for [p (:not-snabb facts)] {:flag :not-snabb :path p})))}))

(defn- short [c] (some-> c (subs 0 (min 8 (count c)))))

(defn describe-action [{:keys [act name path verdict why change commit desc bookmark create from to changes check]}]
  (case act
    :forget-workspace (str "forget workspace " name (when (= :delete verdict) (str " and delete " path)) (when (seq why) (str " (" why ")")))
    :delete-leftover (str "delete " path ", left by a forgotten workspace (" why ")")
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
   :leftover-dir "folder of a forgotten workspace, not safe to delete"})

(defn describe-flag [{:keys [flag change desc count name path why bytes]}]
  (str (flag-words flag) ": "
       (str/join " " (remove nil? [(short change) (when count (str "(" count ")")) name path
                                     (when bytes (str (quot bytes 1048576) " MB")) (not-empty why) (not-empty desc)]))))

(defn render [facts {:keys [actions flags]}]
  (let [row (:status facts)]
    (str/join "\n"
              (concat [(repos/line row)]
                      (when (seq actions) (cons "  plan:" (map #(str "    " (describe-action %)) actions)))
                      (when (seq flags) (cons "  needs a look:" (map #(str "    " (describe-flag %)) flags)))))))

(defn state-dir []
  (str (or (System/getenv "XDG_STATE_HOME") (str (or (System/getenv "HOME") (fs/home)) "/.local/state")) "/jj-tidy"))

(defn- log! [repo entry]
  (let [f (str (state-dir) "/log.edn")
        e (cond-> (assoc entry :at (str (java.time.Instant/now)) :repo repo)
            (:op entry) (assoc :undo (str "jj -R " repo " op revert " (:op entry))))]
    (fs/create-dirs (state-dir))
    (spit f (str (pr-str e) "\n") :append true)
    e))

;; Mutating jj commands must snapshot; --ignore-working-copy leaves wc stale and causes divergence.
(defn- jj-op! [repo & args]
  (let [before (op-id repo)
        {:keys [exit err]} (apply jj* repo args)
        after (op-id repo)]
    (cond (not (zero? exit)) {:error (str/trim err)}
          (= before after) {:op nil}
          :else {:op after})))

(defn- revset-of [commits] (str "(" (str/join " | " (map #(str "present(" % ")") commits)) ")"))

(defn run-checks! [repo to cmds]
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
          (when (seq wc) (jj* repo "abandon" (revset-of wc))))
        (fs/delete-tree path)))))

(defn- move-trunk! [repo {:keys [bookmark create from to check]}]
  (let [now (ids repo (trunk-revset (when-not create bookmark)))]
    (cond (not= (if create (ids repo "root()") [from]) now) {:error (str bookmark " moved meanwhile")}
          (and check (not (run-checks! repo to check))) {:error "check failed"}
          create (jj-op! repo "bookmark" "create" bookmark "-r" to)
          :else (jj-op! repo "bookmark" "set" bookmark "-r" to))))

;; Address changes by change_id, not commit_id: jj resurrects hidden commits if named directly.
(defn- run-action! [repo {:keys [act name change] :as a}]
  (case act
    :forget-workspace (let [ws (jjws/named repo name {:cwd repo})
                            {:keys [removed why]} (jjws/apply-decision! ws (jjws/settle (jjws/decide ws) :skip))]
                        (if (= :no removed) {:error why} {:op (op-id repo) :removed (clojure.core/name removed)}))
    :delete-leftover (if-let [why (leftover-keep repo (:path a))]
                       {:error why}
                       (do (fs/delete-tree (:path a)) {:removed "deleted"}))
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
                    (when (#{"forgot+deleted" "deleted"} (:removed r))
                      {:note "folder deleted: not undoable by jj"})
                    (when (and (contains? r :op) (nil? (:op r)) (not (:error r))) {:error "nothing to do: it changed meanwhile"}))))

(defn apply-action! [repo a]
  (log-result! repo a (run-action! repo a)))

(defn apply! [repo {:keys [actions]}]
  (mapv #(apply-action! repo %) actions))

(defn land! [repo rev]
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
