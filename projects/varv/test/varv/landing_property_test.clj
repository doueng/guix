(ns varv.landing-property-test
  "Random interleavings of Workers committing in their jj workspaces, the
  person committing and editing in theirs, and Workers landing, run on a
  scratch repository through the controller's own land!, advance! and retire!.
  Landing must keep history free of merges, keep everything landed before on
  the line unrewritten, land every change a Worker committed under its thread
  prefix, leave out what another Worker stacked on it, and lose none of the
  person's work (T56, T57, T131, v95, v99)."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [varv.hermetic :as hermetic]
            [varv.props :as props]
            [varv.super.workspace :as workspace]
            [clojure.string :as str]
            [clojure.test :refer [deftest is use-fixtures]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

(use-fixtures :once hermetic/fixture)

(defn- jj [dir & args]
  (when-not (str/starts-with? (str dir) (System/getProperty "java.io.tmpdir"))
    (throw (ex-info (str "jj outside the temporary directory: " dir) {})))
  ;; A jj that never returns (v140 hung the whole test to Bazel's 300 s) fails here, naming the command.
  (let [proc (apply p/process {:dir (str dir) :out :string :err :string} "jj" args)
        {:keys [exit out err]} (deref proc 60000 nil)]
    (when-not exit
      (p/destroy-tree proc)
      (throw (ex-info (str "jj " (str/join " " args) " timed out after 60 s in " dir) {:jj args})))
    (when-not (zero? exit) (throw (ex-info (str "jj " (str/join " " args) ": " err) {:jj args})))
    (str/trim out)))

(defn- lines [dir revset template]
  (remove str/blank? (str/split-lines (jj dir "log" "--no-graph" "--ignore-working-copy" "-r" revset "-T" (str template " ++ \"\\n\"")))))

(defn- file-at [dir rev file]
  (try (jj dir "file" "show" "--ignore-working-copy" "-r" rev file) (catch clojure.lang.ExceptionInfo _ nil)))

(defn- write! [dir file text] (spit (str (fs/path dir file)) (str text "\n")))

(defn- start
  "A world on a new repository: one commit, with BOOKMARK on it unless nil, or
  no commit at all when BOOKMARK is :no-commits."
  [root bookmark]
  (let [repo (str (fs/create-dirs (fs/path root "repo")))
        bare? (= :no-commits bookmark)
        bookmark (when-not bare? bookmark)]
    (jj repo "git" "init")
    (when-not bare?
      (write! repo "README" "hello")
      (jj repo "commit" "-m" "start"))
    (when bookmark (jj repo "bookmark" "create" bookmark "-r" "@-"))
    {:root root :repo repo :bookmark bookmark :next 1 :workers {} :landed [] :person {}}))

(defn- active [world] (vec (sort (keep (fn [[i w]] (when-not (:landed? w) i)) (:workers world)))))

(defn- pick [coll n] (when (seq coll) (nth coll (mod n (count coll)))))

(defn- problem [world & what] (update world :problems (fnil conj []) (vec what)))

(defn- resolve-conflicts!
  "Settle each conflicted commit of MINE, oldest first, as a Worker might:
  edit it and write the file whole, then start a new change on what MINE
  now reaches, which can leave the rest of its stack above the working copy."
  [ws mine]
  (loop [n 0]
    (when-let [c (last (lines ws (str "(" mine ") & conflicts()") "change_id"))]
      (when (> n 20) (throw (ex-info "conflicts do not settle" {})))
      (jj ws "edit" c)
      (write! ws "shared.txt" (str "resolved " c))
      (jj ws "status")
      (recur (inc n))))
  (jj ws "new" (str "heads(" mine ")")))

(defn- check-landing
  "What breaks the landing rules after Worker W landed at TIP, given WORLD before."
  [world w tip before-line]
  (let [repo (:repo world)
        line (set (lines repo (str "::" tip) "commit_id"))
        mine (lines repo (str "::" tip " ~ ::" (str/join " ~ ::" (or (seq (:landed world)) ["root()"]))) "description.first_line()")]
    (cond-> world
      (seq (lines repo "merges()" "commit_id")) (problem :merge-in-history)
      (seq (lines repo "description(regex:\"^.T[0-9]+. person\")" "commit_id")) (problem :person-commit-taken-as-a-workers)
      (seq (lines repo (str "::" tip " & conflicts()") "commit_id")) (problem :conflict-on-the-line)
      (not-every? line before-line) (problem :landed-history-rewritten)
      (some line (mapcat #(lines repo (str "present(" % ")") "commit_id") (mapcat :stacked (remove :landed? (vals (dissoc (:workers world) (:n w)))))))
      (problem :landed-what-another-worker-stacked-on-it (:thread w))
      (not-every? #(seq (lines repo (str % " & ::" tip) "change_id")) (:landed world)) (problem :earlier-landing-left-the-line)
      ;; jj trims the space after a prefix on an empty description.
      (not-every? #(str/starts-with? % (str/trim (workspace/thread-prefix (:thread w)))) (remove #{"start" "person"} mine))
      (problem :unprefixed (vec mine))
      true (as-> wd (reduce (fn [wd [file text]] (if (= text (file-at repo tip file)) wd (problem wd :change-lost (:thread w) file)))
                            wd (:files w))))))

(defn- land
  "Land Worker I as the controller does on a done finish: land!, then
  advance! the person's working copy (MOVE as policy says), then retire!."
  [world i move]
  (let [{:keys [ws thread dirty?] :as w} (get-in world [:workers i])
        repo (:repo world)
        landed (:landed world)
        before-line (if (seq landed) (set (lines repo (str "::(" (str/join "|" landed) ")") "commit_id")) #{})
        onto (atom nil)
        attempt (fn [opts] (reset! onto (:onto opts))
                  (try (workspace/land! (merge {:workspace ws :landed landed :thread thread} opts))
                       (catch clojure.lang.ExceptionInfo e {:refused (:error (ex-data e))})))
        r (attempt {})
        world (cond-> world
                (and dirty? (not= :in-progress (:refused r))) (problem :dirty-copy-landed thread r)
                (and (not dirty?) (= :in-progress (:refused r))) (problem :clean-copy-refused thread))
        _ (props/reached! :dirty-copy-refused (= :in-progress (:refused r)))
        r (if (= :in-progress (:refused r)) (do (jj ws "commit" "-m" "last") (attempt {})) r)
        heads (lines repo (str "heads(::default@-" (when (:bookmark world) (str " | ::" (:bookmark world)))
                               " | ::(" (str/join "|" (cons "root()" landed)) "))") "commit_id")
        world (cond-> world
                (and (= :unclear-tip (:refused r)) (= 1 (count heads))) (problem :one-tip-called-unclear)
                (and (not= :unclear-tip (:refused r)) (> (count heads) 1)) (problem :two-tips-not-refused r))
        _ (props/reached! :unclear-tip (= :unclear-tip (:refused r)))
        r (if (= :unclear-tip (:refused r))
            (attempt {:onto (first (lines repo (str "latest(" (last landed) ")") "commit_id"))})
            r)
        conflicted? (atom false)
        r (loop [r r n 0]
            (cond (> n 8) r
                  (:conflicts r) (do (reset! conflicted? true)
                                     (props/reached! :conflicts-resolved)
                                     (resolve-conflicts! ws (str (:onto r) ".." thread "-1@ ~ ::default@-"))
                                     (recur (attempt {:onto (:onto r)}) (inc n)))
                  (= :off-stack (:refused r)) (let [o @onto]
                                                (props/reached! :off-stack)
                                                (jj ws "new" (str "latest(heads((roots(" (:onto r o) "..@ ~ ::default@-)::) ~ ::working_copies() ~ (empty() & description(exact:\"\"))))"))
                                                (recur (attempt {:onto o}) (inc n)))
                  :else r))]
    (cond
      (:refused r) (problem world :refused thread r)
      (:conflicts r) (problem world :conflicts-after-resolving thread r)
      (nil? (:landed r)) (do (workspace/retire! {:repo repo :workspace ws}) (assoc-in world [:workers i :landed?] true))
      :else
      (let [tip (first (lines repo (:landed r) "commit_id"))
            ;; Only skip shared.txt content check when conflict resolution rewrote shared.txt
            w-check (if @conflicted? (update w :files #(dissoc % "shared.txt")) w)
            world (check-landing world w-check tip before-line)
            _ (jj repo "status")
            copy (first (lines repo "default@" "commit_id"))
            parent (first (lines repo "default@-" "commit_id"))
            movable? (and (empty? (lines repo (str "default@ & (::" tip " | " tip "::)") "commit_id"))
                          (empty? (lines repo (str "parents(default@) ~ ::" tip) "commit_id")))
            dirty? (seq (lines repo "default@ & ~empty()" "commit_id"))
            ;; Both sides append to shared.txt, so they conflict exactly when the person's draft has a line and the tip changed the file.
            clash? (and (:shared-draft world) (not= (file-at repo parent "shared.txt") (file-at repo tip "shared.txt")))
            moved (workspace/advance! {:repo repo :tip tip :move move})
            valid-moved? (or (#{:moved :current :skipped} moved)
                             (and (map? moved) (#{:not-empty :off-line :editing :conflicts} (:kept moved))))
            drafts (assoc (:person world) "shared.txt" (:shared-draft world))
            _ (props/reached! :dirty-copy-moved (and dirty? (= :moved moved)))
            _ (props/reached! :conflicting-copy-kept (= :conflicts (:kept moved)))
            world (cond-> world
                    (seq (lines repo "default@ & conflicts()" "commit_id")) (problem :conflicts-in-the-persons-copy moved)
                    (and (= :always move) movable? dirty? (not clash?) (not= :moved moved)) (problem :clean-copy-left-behind moved)
                    (and clash? (= :moved moved)) (problem :clashing-copy-moved)
                    (and (= :conflicts (:kept moved)) (not clash?)) (problem :conflict-claimed-without-one)
                    (and (= :conflicts (:kept moved)) (not= copy (first (lines repo "default@" "commit_id")))) (problem :kept-copy-rewritten)
                    (and (= :moved moved) (not= [tip] (lines repo "default@-" "commit_id"))) (problem :moved-elsewhere)
                    (and (= :moved moved) (some (fn [[f text]] (and text (not= text (file-at repo "default@" f)))) drafts))
                    (problem :draft-changed-by-the-move))
            _ (props/reached! :landed-under-anothers-stack (some #(and (= i (:on %)) (seq (:stacked %)) (not (:landed? %))) (vals (:workers world))))
            _ (props/reached! :landed-on-no-commits (empty? (lines repo (str "::" tip " & description(regex:\"^(start|person)\")") "commit_id")))
            _ (props/reached! :landed-after-an-earlier-landing (seq landed))
            _ (props/reached! :landed-past-the-persons-commit (seq (:person world)))
            _ (props/reached! :bookmark-advanced (boolean (:bookmark world)))]
        (workspace/retire! {:repo repo :workspace ws})
        (cond-> (-> world
                    (assoc-in [:workers i :landed?] true)
                    (update :landed conj (:landed r)))
          (not valid-moved?) (problem :advance-unexpected moved))))))

(defn- base-of
  "The Worker whose commits come first when I lands: the lowest one, not
  landed yet, that I is stacked on, or I itself."
  [world i]
  (let [on (get-in world [:workers i :on])]
    (if (and on (not (get-in world [:workers on :landed?]))) (recur world on) i)))

(defn- stack
  "Rebase Worker I's commits onto those of Worker J, as one that needs the
  other's work does, unless either has nothing or they are stacked already."
  [world i j]
  (let [{:keys [ws dirty?]} (get-in world [:workers i])
        base (first (lines (:repo world) (str "heads(::T" j "-1@ ~ (empty() & description(exact:\"\")) ~ T" j "-1@)") "commit_id"))
        own (fn [n] (lines (:repo world) (str "::T" n "-1@- ~ ::default@- ~ ::(" (str/join "|" (cons "root()" (:landed world))) ")") "change_id"))]
    (if (or (= i j) dirty? (get-in world [:workers j :dirty?]) (some :on (vals (:workers world))) (empty? (own i)) (empty? (own j)))
      world
      (let [mine (own i)]
        (jj ws "rebase" "-b" "@" "-d" base)
        (update-in world [:workers i] assoc :on j :stacked mine)))))

(defn- step [world [kind a b]]
  (let [repo (:repo world)
        i (pick (active world) a)
        w (get-in world [:workers i])]
    ;; Another Worker's landing or stacking may have moved this one's commits.
    (when w (jj (:ws w) "workspace" "update-stale"))
    (case kind
      :start (if (>= (count (active world)) 3)
               world
               (let [n (:next world)
                     ws (workspace/workspace! (:root world) {:repo repo :thread (str "T" n) :id (str "W" n) :title "t" :generation 1})]
                 (-> world (assoc-in [:workers n] {:n n :ws ws :thread (str "T" n) :files {}}) (update :next inc))))
      :commit (if-not w
                world
                (let [shared? (zero? (mod b 4))
                      file (if shared? "shared.txt" (str (:thread w) "-" (mod b 3) ".txt"))
                      text (str (:thread w) " " b)]
                  (if shared?
                    (spit (str (fs/path (:ws w) file)) (str text "\n") :append true)
                    (write! (:ws w) file text))
                  (jj (:ws w) "commit" "-m" (if (even? b) (str "change " b) ""))
                  (-> world (assoc-in [:workers i :files file] (str/trim (slurp (str (fs/path (:ws w) file)))))
                      (assoc-in [:workers i :dirty?] false))))
      :edit (if-not w
              world
              (let [file (str (:thread w) "-" (mod b 3) ".txt") text (str (:thread w) " draft " b)]
                (write! (:ws w) file text)
                (-> world (assoc-in [:workers i :files file] text) (assoc-in [:workers i :dirty?] true))))
      :person-commit (let [file (str "p-" (mod b 3) ".txt")]
                       (write! repo file (str "person " b))
                       (jj repo "commit" "-m" "person")
                       (-> world (assoc-in [:person file] (str "person " b)) (dissoc :shared-draft)))
      :person-share (let [line (str "person share " b)
                          f (str (fs/path repo "shared.txt"))]
                      (spit f (str line "\n") :append true)
                      (assoc world :shared-draft (str/trim (slurp f))))
      :person-edit (let [file (str "p-" (mod b 3) ".txt")]
                     (write! repo file (str "person draft " b))
                     (assoc-in world [:person file] (str "person draft " b)))
      :stack (if-not w world (stack world i (pick (active world) b)))
      :land (if-not w world (land world (base-of world i) (if (odd? b) :always nil))))))

(defn- run-world
  "Run OPS on a scratch repository (BOOKMARK as start takes it). Returns the problems found, or nil."
  ([ops] (run-world ops nil))
  ([ops bookmark]
   (let [root (str (fs/create-temp-dir {:prefix "varv-landing-property"}))]
     (try
       (let [world (reduce (fn [world op] (let [w (step world op)] (if (:problems w) (reduced w) w)))
                           (start root bookmark) ops)
             repo (:repo world)
             lost (for [[file text] (:person world)
                        :let [f (fs/path repo file)]
                        :when (not= text (when (fs/exists? f) (str/trim (slurp (str f)))))]
                    [:person-work-lost file])]
         ;; Read before the repository is deleted, or every file counts as lost.
         (seq (doall (concat (:problems world) lost))))
       (finally (fs/delete-tree root))))))

(def ^:private op-weights
  {:start 2 :commit 5 :edit 1 :person-commit 2 :person-edit 2 :person-share 1 :stack 1 :land 3})

(def ^:private gen-ops
  "One case's operations. Each case draws its own mix: the balanced
  op-weights or a random weight per kind, and how often a commit touches the
  shared file (b a multiple of 4), from never to most of the time, and half
  the cases a fragment where two Workers commit to it and land, so landing's
  conflict loop runs in the gate's few trials. Two in five cases
  open with one Worker stacking on another."
  (gen/let [weights (gen/one-of [(gen/return op-weights)
                                 (gen/fmap #(zipmap (keys op-weights) %) (gen/vector (gen/choose 0 6) (count op-weights)))])
            share (gen/elements [0 1 4])
            n (gen/choose 4 18)
            a (gen/choose 0 100)
            fragment (gen/frequency [[1 (gen/return [])]
                                     [1 (gen/return [[:commit 0 0] [:commit 1 4] [:land 0 1] [:land 1 1]])]
                                     [1 (gen/return [[:commit 0 2] [:person-edit 0 1] [:land 0 0] [:person-commit 0 2] [:commit 1 3] [:land 1 0]])]
                                     [1 (gen/return [[:commit 0 0] [:person-share 0 0] [:land 0 1] [:person-edit 0 1] [:commit 1 1] [:land 1 1]])]])
            at (gen/choose 0 18)
            ;; First, while two Workers are sure to be there, and with a draft of the person's for the landing to move.
            stacked (gen/frequency [[3 (gen/return [])]
                                    [2 (gen/elements [[[:commit 0 1] [:commit 1 2] [:stack 1 0] [:person-edit 0 1] [:land 0 1]]
                                                      [[:commit 0 1] [:commit 0 2] [:commit 1 4] [:stack 0 1] [:person-edit 0 1] [:land 0 1]]])]])]
    (let [b (gen/frequency [[share (gen/fmap #(* 4 %) (gen/choose 0 25))] [3 (gen/choose 0 100)]])
          kinds (for [[k w] (sort weights) :when (pos? w)] [w (gen/return k)])]
      (gen/fmap (fn [ops]
                  ;; Some cases carry a conflict pair or a diverged-head pair (unclear-tip), somewhere in the run.
                  (let [[pre post] (split-at (min at (count ops)) ops)]
                    (vec (concat stacked pre (map (fn [[k x y]] [k (+ a x) (if (= :land k) y (* 4 (+ a y)))]) fragment) post))))
                (gen/vector (gen/tuple (if (seq kinds) (gen/frequency kinds) (gen/return :land)) (gen/choose 0 100) b) 4 n)))))

(defn- make-base!
  "A fake output base under BAZEL-ROOT for the workspace path WS, named by
  md5sum so the test does not share the code's digest. READ-ONLY? locks a
  directory in it as Bazel does."
  [bazel-root ws read-only?]
  (let [base (str (fs/path bazel-root (subs (:out (p/sh {:in ws} "md5sum")) 0 32)))
        out (str (fs/create-dirs (fs/path base "execroot" "out")))]
    (spit (str base "/README") (str "WORKSPACE: " ws "\n"))
    (spit (str out "/lib.a") "built")
    (when read-only? (fs/set-posix-file-permissions out "r-xr-xr-x"))
    base))

(defn- retire-problems
  "What retiring workspace T1-1 breaks about Bazel output bases, or nil. Its base
  must go and every other entry of the root stay: the main checkout's, those of
  workspaces with similar names, and Bazel's own install and cache."
  [{:keys [workspace base? read-only? bazel others]}]
  (let [root (str (fs/canonicalize (fs/create-temp-dir {:prefix "varv-retire-bazel"})))
        [repo spaces bazel-root] (map #(str (fs/create-dirs (fs/path root %))) ["guix" "workspaces" "bazel"])
        ws (str (fs/path spaces "T1-1"))]
    (try
      (spit (str repo "/MODULE.bazel") "")
      (case workspace
        :present (do (fs/create-dirs ws) (spit (str ws "/MODULE.bazel") ""))
        :symlink-to-main (fs/create-sym-link ws repo)
        :gone nil)
      (let [own (when base? (make-base! bazel-root ws read-only?))
            _ (make-base! bazel-root repo read-only?)
            _ (doseq [o others]
                (if (#{"install" "cache"} o)
                  (fs/create-dirs (fs/path bazel-root o))
                  (make-base! bazel-root (str (fs/path spaces o)) read-only?)))
            files (fn [] (set (map str (fs/glob bazel-root "**" {:hidden true}))))
            kept (set (remove #(and own (str/starts-with? % own)) (files)))]
        (workspace/retire! {:repo repo :workspace ws :bazel bazel :bazel-root bazel-root})
        (props/reached! :read-only-base (and own read-only?))
        (props/reached! :no-base (not own))
        (props/reached! :base-outlived-its-workspace (and own (= :gone workspace)))
        (props/reached! :symlink-to-main (= :symlink-to-main workspace))
        (props/reached! :bazel-missing (and own (= :present workspace) (= "no-such-bazel" bazel)))
        (seq (cond-> []
               (not= kept (files)) (conj [:output-bases {:leaked (remove kept (files)) :lost (remove (files) kept)}])
               (fs/exists? ws {:nofollow-links true}) (conj [:workspace-left])
               (not (fs/exists? (str repo "/MODULE.bazel"))) (conj [:main-checkout-damaged]))))
      (finally
        (p/sh "chmod" "-R" "u+w" root)
        (fs/delete-tree root)))))

(deftest property-retiring-deletes-only-the-workspaces-own-output-base
  (props/check "retire output base" 40
               (prop/for-all [layout (gen/hash-map
                                      :workspace (gen/elements [:present :present :symlink-to-main :gone])
                                      :base? (gen/frequency [[3 (gen/return true)] [1 (gen/return false)]])
                                      :read-only? gen/boolean
                                      :bazel (gen/elements ["true" "false" "no-such-bazel" "no-such-bazel"])
                                      :others (gen/set (gen/elements ["T1-2" "T1-11" "T1" "t1-1" "install" "cache"])))]
                 (nil? (retire-problems layout)))
               :explain retire-problems
               :fast 40
               :reach #{:read-only-base :no-base :base-outlived-its-workspace :symlink-to-main :bazel-missing}))

(defn- add-scratch!
  "Workspace N of REPO at PATH on REV, added by WHO as varv runs a Worker's jj, holding WORK."
  [repo path n rev who work]
  (p/shell {:dir repo :out :string :err :string :extra-env {"JJ_OP_USERNAME" (case who :mine "T1/W1" :other "T1/W11" :person "someone")}}
           "jj" "workspace" "add" "--name" n "-r" rev path)
  (when (not= :none work) (write! path (str n ".txt") n))
  (case work
    :commit (jj path "commit" "-m" (str "try " n))
    :empty-after (do (jj path "status") (fs/delete (fs/path path (str n ".txt"))))
    nil))

(defn- scratch-problems
  "What retiring Worker W1 of T1 does wrong with the workspaces SPECS that it,
  another Worker and the person added to two repositories, or nil. Its own in the
  temporary directory go, one a process works in only once that ended; every other
  stays; and no file written in one is lost."
  [{:keys [specs rewrite?]}]
  (let [root (str (fs/canonicalize (fs/create-temp-dir {:prefix "varv-scratch"})))
        dir #(str (fs/create-dirs (fs/path root %)))
        repos (vec (for [r ["a" "b"]] (:repo (start (dir r) "main"))))
        [tmp pool super] (map dir ["tmp" "pool" "super"])
        w {:id "W1" :thread "T1" :title "t" :generation 1 :repo (repos 0)}
        ws (workspace/workspace! super w)
        holders (atom [])
        spaces (doall (for [[i s] (map-indexed vector specs)
                            :let [n (str "s" i)]]
                        (assoc s :n n :repo (repos (:repo s)) :path (str (fs/path (if (= :tmp (:where s)) tmp pool) n)))))
        listed (fn [{:keys [repo n]}] (contains? (set (str/split-lines (jj repo "--ignore-working-copy" "workspace" "list" "-T" "name ++ \"\\n\""))) n))
        there? (fn [s] (and (listed s) (fs/exists? (:path s))))
        safe? (fn [{:keys [repo n work]}]
                (or (#{:none :empty-after} work) (seq (lines repo (str "bookmarks() & files(\"" n ".txt\")") "commit_id"))))
        mine? #(and (= :mine (:who %)) (= :tmp (:where %)))
        retire! #(try (workspace/retire! (assoc w :workspace ws :scratch-repos repos :tmps [tmp] :bazel "true" :bazel-root (str root "/bazel")))
                      nil
                      (catch clojure.lang.ExceptionInfo e (or (:error (ex-data e)) (ex-message e))))]
    (try
      (write! ws "mine" "1")
      (jj ws "commit" "-m" "[T1] mine")
      (doseq [{:keys [n repo path who work busy? reused?]} spaces
              :let [rev (if (= repo (repos 0)) "T1-1@-" "main")]]
        (when reused?
          (add-scratch! repo path n rev (if (= :mine who) :person :mine) :none)
          (jj repo "--ignore-working-copy" "workspace" "forget" n)
          (fs/delete-tree path))
        (add-scratch! repo path n rev who work)
        (when busy? (swap! holders conj (p/process {:dir path} "sleep" "600"))))
      ;; A landing that rebases the Worker's commit gives the scratch workspaces on it other files, which leaves them stale.
      (when rewrite? (write! ws "mine" "2") (jj ws "squash"))
      (jj (repos 0) "--ignore-working-copy" "bookmark" "set" "main" "-r" "T1-1@-")
      (let [others (remove mine? spaces)
            held (filter #(and (mine? %) (:busy? %)) spaces)
            free (filter #(and (mine? %) (not (:busy? %))) spaces)
            first-try (retire!)
            after (fn [label ss pred] (when-let [bad (seq (remove pred ss))] [label (mapv :n bad)]))
            first-problems [(after :left-behind free (complement #(or (listed %) (fs/exists? (:path %)))))
                            (after :removed-under-a-process held there?)
                            (after :removed-anothers others there?)
                            (when (not= first-try (when (seq held) :scratch-in-use)) [:first-try first-try])]]
        (doseq [h @holders] (p/destroy h) (deref h))
        (let [again (retire!)
              marks (set (mapcat #(lines % "bookmarks()" "local_bookmarks.map(|b| b.name()).join(',')") repos))]
          (props/reached! :busy (seq held))
          (props/reached! :stale-edit (and rewrite? (some #(and (mine? %) (= :edit (:work %)) (= (repos 0) (:repo %))) spaces)))
          (props/reached! :second-repo (some #(and (mine? %) (= (repos 1) (:repo %))) spaces))
          (props/reached! :pool (some #(and (= :mine (:who %)) (= :pool (:where %))) spaces))
          (props/reached! :name-reused (some #(and (:reused? %) (not= :mine (:who %)) (= :tmp (:where %))) spaces))
          (seq (keep identity
                     (concat first-problems
                             [(when again [:second-try again])
                              (after :never-removed (filter mine? spaces) (complement #(or (listed %) (fs/exists? (:path %)))))
                              (after :removed-anothers-later others there?)
                              (after :lost-work (filter mine? spaces) safe?)
                              (let [want (into #{"main"} (keep #(when (and (mine? %) (#{:edit :commit} (:work %))) (str "super/W1-" (:n %)))) spaces)]
                                ;; jj may keep a stale workspace's last snapshot, so a file deleted since can still get a bookmark.
                                (let [spare (set (keep #(when (and rewrite? (mine? %) (= :empty-after (:work %)) (= (repos 0) (:repo %))) (str "super/W1-" (:n %))) spaces))]
                                  (when (not= want (reduce disj marks spare)) [:bookmarks marks :not want])))
                              (when (fs/exists? ws) [:workspace-left])])))))
      (finally
        (doseq [h @holders] (p/destroy h))
        (fs/delete-tree root)))))

(def ^:private gen-scratch
  (gen/hash-map
   :who (gen/frequency [[3 (gen/return :mine)] [1 (gen/return :other)] [1 (gen/return :person)]])
   :repo (gen/elements [0 0 1])
   :where (gen/frequency [[3 (gen/return :tmp)] [1 (gen/return :pool)]])
   :work (gen/elements [:none :edit :edit :commit :empty-after])
   :busy? (gen/frequency [[3 (gen/return false)] [1 (gen/return true)]])
   :reused? (gen/frequency [[2 (gen/return false)] [1 (gen/return true)]])))

(def ^:private gen-scratch-world
  "Free worlds, aimed ones that hold each case the reach claims name, and ones where
  only a bookmark reaches the landed commit under the Worker's untouched workspaces."
  (gen/frequency
   [[3 (gen/hash-map :rewrite? gen/boolean :specs (gen/vector gen-scratch 2 6))]
    [2 (gen/hash-map :rewrite? gen/boolean :specs (gen/vector (gen/return {:who :mine :repo 0 :where :tmp :work :none}) 1 2))]
    [4 (gen/let [specs (gen/vector gen-scratch 4)
              others (gen/elements [:other :person])
              order (gen/shuffle [{:who :mine :repo 0 :where :tmp :work :edit}
                                  {:who :mine :repo 1 :where :tmp :busy? true}
                                  {:who :mine :where :pool}
                                  {:who others :where :tmp :reused? true}])]
      {:rewrite? true :specs (mapv merge specs order)})]]))

(deftest property-retiring-takes-the-workers-scratch-workspaces-and-only-those
  (props/check "retire scratch" 12
               (prop/for-all [world gen-scratch-world]
                 (nil? (scratch-problems world)))
               :explain scratch-problems
               :fast 12
               :reach #{:busy :stale-edit :second-repo :pool :name-reused}))

(deftest landing-regressions-the-property-found
  (doseq [[why ops] {:stack-left-behind [[:commit 0 0] [:edit 0 0] [:start 0 0] [:commit 46 0] [:land 16 0] [:land 0 0]]
                     :checkout-left-the-persons-commit [[:commit 0 0] [:person-edit 0 0] [:start 0 0] [:commit 46 0] [:land 0 0] [:person-commit 0 0] [:land 0 0]]
                     :persons-commits-taken [[:person-edit 0 0] [:commit 3 0] [:land 31 0] [:person-commit 0 0] [:start 0 0] [:person-commit 0 0] [:land 7 0]]}]
    (is (nil? (run-world (concat [[:start 0 0] [:start 0 0]] ops))) (str why))))

(deftest landing-on-a-new-repository-and-under-anothers-stack
  ;; v95: a repository with no commit has no tip. v99: another Worker rebased onto this one's commits.
  (is (nil? (run-world [[:start 0 0] [:commit 0 1] [:land 0 1] [:start 0 0] [:commit 0 2] [:land 0 0]] :no-commits)))
  (is (nil? (run-world [[:start 0 0] [:start 0 0] [:commit 0 1] [:commit 1 2] [:stack 1 0] [:land 0 0] [:commit 0 3] [:land 0 0]]))))

(deftest property-landing-random-stacks-keeps-the-line-and-loses-nothing
  (props/check "landing" 4
               (prop/for-all [bookmark (gen/elements [nil "main" "master" :no-commits])
                              ops gen-ops]
                 (nil? (run-world (concat [[:start 0 0] [:start 0 0]] ops) bookmark)))
               :explain #(run-world (concat [[:start 0 0] [:start 0 0]] %2) %1)
               :max-size 30 :full 30 :fast 2
               ;; The gate's 4 trials can miss any stochastic branch by chance, so the full run (30 trials) claims all 11.
               :reach (when (> (props/scale) 1)
                        #{:conflicts-resolved :off-stack :landed-after-an-earlier-landing :dirty-copy-refused
                          :unclear-tip :landed-past-the-persons-commit :bookmark-advanced
                          :dirty-copy-moved :conflicting-copy-kept
                          :landed-under-anothers-stack :landed-on-no-commits})))
