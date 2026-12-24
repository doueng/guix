#!/usr/bin/env snabb
(require '[babashka.fs :as fs]
         '[babashka.process :as proc]
         '[clojure.edn :as edn]
         '[clojure.string :as str]
         '[clojure.test.check :as tc]
         '[clojure.test.check.generators :as gen]
         '[clojure.test.check.properties :as prop])

(def root (str (fs/canonicalize (fs/path (fs/parent *file*) "../../.."))))
(def tidy-bin (str root "/desktop/bin/jj-tidy"))
(def tmp (str (fs/canonicalize (fs/create-temp-dir {:prefix "jj-tidy-test-"}))))
(def env {"HOME" (str tmp "/home") "XDG_CONFIG_HOME" (str tmp "/config")
          "XDG_DATA_HOME" (str tmp "/data") "XDG_STATE_HOME" (str tmp "/state")
          "JJ_CONFIG" (str tmp "/jj.toml") "JJ_USER" "Test" "JJ_EMAIL" "test@example.com"})
(def varv-ws (str tmp "/data/bbh/super/workspaces"))
(def failures (atom 0))

(defn check [what ok & [data]]
  (println (if ok "ok  " "FAIL") what)
  (when-not ok (swap! failures inc) (when data (prn data))))

(defn sh! [dir extra & args]
  (let [r (apply proc/sh {:dir (str dir) :extra-env (merge env extra) :in "" :continue true} args)]
    (when-not (zero? (:exit r)) (throw (ex-info (str "failed: " (str/join " " args) ": " (:err r)) r)))
    (:out r)))

(defn jj [dir & args] (apply sh! dir {} "jj" "--no-pager" "--color=never" args))
(defn tidy [dir & args] (apply sh! dir {} tidy-bin args))
(defn tidy-edn [dir] (first (edn/read-string (tidy dir "--edn"))))

(defn ids [dir revset tpl] (remove str/blank? (str/split-lines (jj dir "log" "--no-graph" "-r" revset "-T" (str tpl " ++ '\n'")))))
(defn change-of [dir rev] (first (ids dir rev "change_id")))
(defn commit! [dir file content msg] (spit (str dir "/" file) content) (jj dir "commit" "-m" msg) (change-of dir "@-"))
(defn visible? [dir change] (seq (ids dir (str "present(change_id(" change "))") "change_id")))
(defn trunk-change [dir name] (change-of dir (str "bookmarks(exact:'" name "')")))
(defn acts [plan k] (set (map k (:actions plan))))
(defn flags [plan] (set (map :flag (:flags plan))))

(defn remote! [d] (jj d "git" "remote" "add" "origin" (str tmp "/remote.git")) d)

(defn repo! [name check-exit]
  (let [d (str tmp "/" name)]
    (jj tmp "git" "init" name)
    (remote! d)
    (spit (str d "/check.sh") (str "#!/bin/sh\nexit " check-exit "\n"))
    (fs/set-posix-file-permissions (str d "/check.sh") "rwxr-xr-x")
    (commit! d "a" "a" "A")
    (jj d "bookmark" "create" "main" "-r" "@-")
    d))

(defmacro scenario
  "Runs BODY, counting an exception as a failure, so one broken case does not hide the rest."
  [& body]
  `(try ~@body (catch Exception e# (check (str "no error: " (ex-message e#)) false (ex-data e#)))))

(try
  (fs/create-dirs (str tmp "/config/skal"))
  (fs/create-dirs varv-ws)
  (fs/create-dirs (str tmp "/home"))
  (fs/create-sym-link (str tmp "/config/skal/init.clj") (str root "/desktop/configs/skal/init.clj"))
  (spit (str tmp "/jj.toml") "[user]\nname = 'Test'\nemail = 'test@example.com'\n[snapshot]\nmax-new-file-size = '20MiB'\n")

  (scenario
    (let [d (repo! "basic" 0)
          b (commit! d "b" "b" "B")
          _ (jj d "new" "-m" "C, empty but described")
          c (change-of d "@")
          _ (jj d "new")
          dd (commit! d "d" "d" "D")
          _ (jj d "new" "main" "-m" "E, an empty leaf")
          e (change-of d "@")
          _ (jj d "new" dd)
          plan (tidy-edn d)]
      (check "the plan abandons the empty C and E" (every? (set (keep #(when (= :abandon (:act %)) (:change %)) (:actions plan))) [c e])
             (:actions plan))
      (check "the plan moves main over B and D" (some #(and (= :move-trunk (:act %)) (= 2 (count (:changes %)))) (:actions plan)))
      (check "a dry run changes nothing" (and (visible? d c) (visible? d e)))
      (tidy d "--apply" "--yes")
      (check "apply abandoned C and E" (not (or (visible? d c) (visible? d e))))
      (check "main is at D now" (= (change-of d dd) (trunk-change d "main")))
      (check "B and D kept their content" (and (visible? d b) (str/includes? (jj d "diff" "--git" "-r" dd) "+d")))
      (check "the check's workspace is gone" (= 1 (count (ids d "working_copies()" "commit_id"))))
      (let [log (map edn/read-string (str/split-lines (slurp (str tmp "/state/jj-tidy/log.edn"))))
            ab (some #(when (and (= :abandon (:act %)) (:change %) (str/starts-with? c (:change %))) %) log)]
        (check "each action is logged with how to undo it" (and ab (:op ab) (str/includes? (:undo ab) "op revert")) log)
        (when ab (apply sh! tmp {} (str/split (:undo ab) #" ")))
        (check "its undo brings C back" (visible? d c)))))

  (scenario
    (let [d (repo! "diamond" 0)
          b (commit! d "b" "b" "B")
          _ (jj d "new" "main" b "-m" "M, merges B with its parent")
          m (change-of d "@")
          _ (commit! d "m" "m" "M, merges B with its parent")
          plan (tidy-edn d)]
      (check "the plan simplifies the merge's parents" (some #(and (= :simplify-parents (:act %)) (= m (:change %))) (:actions plan)) plan)
      (tidy d "--apply" "--yes")
      (check "after apply M has one parent, B" (= [b] (ids d (str "change_id(" m ")-") "change_id")))))

  (scenario
    (let [d (repo! "failing" 1)
          before (trunk-change d "main")]
      (commit! d "check.sh" "#!/bin/sh\necho x > built\nexit 1\n" "B, whose check writes a file and fails")
      (tidy d "--apply" "--yes")
      (check "a failing check.sh keeps main" (= before (trunk-change d "main")))
      (check "and leaves no check workspace" (= 1 (count (ids d "working_copies()" "commit_id"))))
      (check "nor the file its check wrote" (empty? (ids d "files('built')" "commit_id")))))

  (scenario
    (let [d (str tmp "/nomain")]
      (jj tmp "git" "init" "nomain")
      (remote! d)
      (commit! d "a" "a" "A")
      (let [b (commit! d "b" "b" "B")
            plan (tidy-edn d)]
        (check "without check.sh trunk is only flagged"
               (and (not (contains? (acts plan :act) :move-trunk)) (contains? (flags plan) :no-check)) plan)
        (spit (str d "/check.sh") "#!/bin/sh\nexit 0\n")
        (fs/set-posix-file-permissions (str d "/check.sh") "rwxr-xr-x")
        (let [c (commit! d "check.sh" "#!/bin/sh\nexit 0\n" "C, a check")]
          (tidy d "--apply" "--yes")
          (check "a repo without trunk gets main at its last described change" (= c (trunk-change d "main")))))))

  (scenario
    (let [d (repo! "python" 0)]
      (commit! d "tool.py" "print(1)\n" "P, a Python file")
      (commit! d "run" "#!/usr/bin/env bb\n(println 1)\n" "R, a bb script")
      (commit! d "ideas.html" "<li><code>python3 -m venv ft &amp;&amp; bb run x</code></li>\n" "H, a doc showing commands")
      (let [plan (tidy-edn d)
            not-snabb (set (keep #(when (= :not-snabb (:flag %)) (:path %)) (:flags plan)))]
        (check "a .py file and a bb shebang are flagged not snabb, a doc that shows commands is not"
               (= #{"tool.py" "run"} not-snabb) (:flags plan)))
      (commit! d ".snabb-only" "tool.py  # a fixture\nrun  # a fixture\n" "S, allow them")
      (check "allowed in .snabb-only, they are not" (not (contains? (flags (tidy-edn d)) :not-snabb)))))

  (scenario
    (let [d (repo! "ws" 0)
          vw (str varv-ws "/T1-1")
          _ (jj d "new" "main" "-m" "E0, empty, under the Worker's changes")
          e0 (change-of d "@")]
      (jj d "new")
      (jj d "workspace" "add" "--name" "T1-1" "-r" e0 vw)
      (let [w1 (commit! vw "w" "w" "[T1] worker change")
            _ (jj vw "new" "-m" "[T1] empty worker change")
            w2 (change-of vw "@")
            _ (jj vw "new")
            _ (jj d "workspace" "add" "--name" "clean" "-r" "main" (str tmp "/ws-clean"))
            _ (jj d "workspace" "add" "--name" "dirty" "-r" "main" (str tmp "/ws-dirty"))
            _ (spit (str tmp "/ws-dirty/unsaved") "x")
            _ (jj d "workspace" "add" "--name" "left" "-r" "main" (str tmp "/ws-left"))
            _ (jj d "workspace" "forget" "left")
            plan (tidy-edn d)]
        (check "a varv workspace's empty change is not abandoned" (not (contains? (acts plan :change) w2)) (:actions plan))
        (check "an empty change under a varv workspace's changes is not abandoned" (not (contains? (acts plan :change) e0)) (:actions plan))
        (check "trunk does not move into a varv workspace's change" (not (contains? (acts plan :act) :move-trunk)))
        (check "the clean workspace is forgotten and deleted" (some #(and (= "clean" (:name %)) (= :delete (:verdict %))) (:actions plan)))
        (check "the dirty one is flagged, not removed"
               (and (some #(and (= :workspace (:flag %)) (= "dirty" (:name %))) (:flags plan)) (not (contains? (acts plan :name) "dirty"))))
        (check "the forgotten workspace's folder is flagged" (some #(= :leftover-dir (:flag %)) (:flags plan)))
        (tidy d "--apply" "--yes")
        (check "after apply the varv changes are there" (and (visible? d w1) (visible? d w2)))
        (check "the clean folder is gone, the dirty one stays"
               (and (not (fs/exists? (str tmp "/ws-clean"))) (fs/exists? (str tmp "/ws-dirty/unsaved")))))))

  (scenario
    (let [d (repo! "flags" 0)
          _ (fs/create-dirs (str d "/out"))
          _ (spit (str d "/big") (apply str (repeat (* 6 1024 1024) "x")))
          _ (commit! d "out/build.o" "x" "build output and a big file")
          _ (commit! d ".gitignore" "out/\n" "out/ ignored, still tracked")
          top (change-of d "@-")
          _ (jj d "bookmark" "set" "main" "-r" top)
          _ (jj d "bookmark" "create" "merged" "-r" "main-")
          p1 (do (jj d "new" "main") (commit! d "f" "one" "P1"))
          p2 (do (jj d "new" "main") (commit! d "f" "two" "P2"))
          _ (jj d "rebase" "-r" p2 "-d" p1)
          _ (jj d "new" "main")
          u (commit! d "u" "u" "")
          _ (sh! d {"JJ_TIMESTAMP" "2020-01-01T00:00:00+00:00"} "jj" "new" "main" "-m" "old")
          _ (spit (str d "/o") "o")
          _ (sh! d {"JJ_TIMESTAMP" "2020-01-01T00:00:00+00:00"} "jj" "bookmark" "create" "old" "-r" "@")
          _ (jj d "new" "main")
          op (str/trim (jj d "op" "log" "-n1" "--no-graph" "-T" "id"))
          _ (jj d "describe" "-r" p1 "-m" "P1 one way")
          _ (jj d "--at-op" op "describe" "-r" p1 "-m" "P1 another way")
          plan (tidy-edn d)
          fl (flags plan)]
      (doseq [k [:conflict :divergent :undescribed :tracked-output :large-file :stale-bookmark :off-trunk]]
        (check (str "flags " (name k)) (contains? fl k) (:flags plan)))
      (check "the merged bookmark is deleted" (some #(and (= :delete-bookmark (:act %)) (= "merged" (:name %))) (:actions plan)))
      (check "undescribed work is flagged, not abandoned" (not (contains? (acts plan :change) u)))))

  (scenario
    (let [d (repo! "land" 0)
          b (commit! d "b" "b" "B")
          s (do (jj d "new" "main") (commit! d "s" "s" "S"))
          plan (tidy-edn d)]
      (check "two described lines off main are flagged, main stays"
             (and (not (contains? (acts plan :act) :move-trunk)) (= 2 (count (filter #(= :off-trunk (:flag %)) (:flags plan))))))
      (tidy d "land" s)
      (check "land S moves main to S" (= s (trunk-change d "main")))
      (tidy d "land" b)
      (check "land B rebases B onto S and moves main to it"
             (and (= b (trunk-change d "main")) (= s (change-of d (str "change_id(" b ")-")))))
      (jj d "new" (str "change_id(" b ")--"))
      (let [c (commit! d "b" "clash" "C")
            r (proc/sh {:dir d :extra-env env :continue true} tidy-bin "land" c)]
        (check "a conflicting land fails and reverts"
               (and (not (zero? (:exit r))) (= b (trunk-change d "main"))
                    (= (change-of d (str "change_id(" b ")--")) (change-of d (str "change_id(" c ")-")))) r))))

  (scenario
    (let [d (str tmp "/home/projects/local")]
      (fs/create-dirs (fs/parent d))
      (jj (fs/parent d) "git" "init" "local")
      (jj d "new" "-m" "empty")
      (let [e (change-of d "@")
            _ (jj d "new")
            out (tidy d "--apply" "--yes")
            edn (edn/read-string (tidy d "--edn"))
            all (tidy tmp "--all")]
        (check "a named repo without a remote is skipped, with why"
               (and (str/includes? out "skipped (no remote") (str/includes? out "--force") (visible? d e)) out)
        (check "--edn marks it skipped" (= [{:repo d :skipped :no-remote}] edn) edn)
        (check "--all lists it as skipped" (str/includes? all "skipped (no remote): local") all)
        (tidy d "--apply" "--yes" "--force")
        (check "--force tidies it anyway" (not (visible? d e))))
      (fs/delete-tree d)))

  (scenario
    (let [proj (str tmp "/home/projects")
          bin (str tmp "/bin")
          sent (str tmp "/notified")]
      (fs/create-dirs proj)
      (fs/create-dirs bin)
      (spit (str bin "/notify-replace") (str "#!/usr/bin/env bb\n(spit " (pr-str sent) " (str *command-line-args* \"\\n\") :append true)\n"))
      (fs/set-posix-file-permissions (str bin "/notify-replace") "rwxr-xr-x")
      (doseq [r ["one" "bare"]]
        (jj proj "git" "init" r)
        (jj (str proj "/" r) "new" "-m" "empty")
        (jj (str proj "/" r) "new"))
      (remote! (str proj "/one"))
      (let [path {"PATH" (str bin ":" (System/getenv "PATH"))}]
        (sh! tmp path tidy-bin "--notify")
        (check "--notify notifies about a new item" (and (fs/exists? sent) (str/includes? (slurp sent) "one")))
        (check "but not about a repo without a remote" (not (str/includes? (slurp sent) "bare")) (slurp sent))
        (fs/delete sent)
        (sh! tmp path tidy-bin "--notify")
        (check "and stays quiet when nothing is new" (not (fs/exists? sent))))))

  (scenario
    (let [n (atom 0)
          seen (atom #{})
          contents {:saved "on main" :hidden "in an abandoned change" :unsaved "nowhere else"}
          put! (fn [folder i kind]
                 (let [f (str folder "/" kind i)]
                   (case kind
                     (:saved :hidden :unsaved) (spit f (contents kind))
                     :edited-ignored (spit (str folder "/out/tracked") (contents :unsaved))
                     :ignored (do (fs/create-dirs (str folder "/out")) (spit (str folder "/out/" i) "built"))
                     :link (fs/create-sym-link f "a")
                     :odd-name (spit (str f "\n") "on main")
                     :nested (do (fs/create-dirs f) (jj f "git" "init") (spit (str f "/x") "on main"))
                     :nested-ignored (let [r (str folder "/out/repo" i)]
                                       (fs/create-dirs r) (jj r "git" "init") (spit (str r "/x") "work")))))
          safe? (fn [{:keys [kinds fresh]}] (and (not fresh) (every? #{:saved :hidden :ignored} kinds)))
          folder (gen/hash-map :fresh (gen/frequency [[5 (gen/return false)] [1 (gen/return true)]])
                               :kinds (gen/one-of [(gen/vector (gen/elements [:saved :hidden :ignored]) 0 5)
                                                   (gen/vector (gen/elements [:saved :hidden :ignored :unsaved :link :odd-name :nested :nested-ignored :edited-ignored]) 1 5)]))
          p (prop/for-all [folders (gen/vector folder 1 6)]
              (let [d (repo! (str "left-" (swap! n inc)) 0)
                    _ (fs/create-dirs (str d "/out"))
                    _ (commit! d "out/tracked" "tracked" "T")
                    _ (spit (str d "/.gitignore") "out/\n")
                    _ (commit! d "s" (:saved contents) "S")
                    _ (jj d "bookmark" "set" "main" "-r" "@-")
                    h (commit! d "h" (:hidden contents) "H")
                    _ (jj d "abandon" h)
                    paths (vec (for [[i {:keys [kinds fresh]}] (map-indexed vector folders)
                                     :let [w (str d "/.jj-workspaces/w" i)]]
                                 (do (fs/create-dirs (fs/parent w))
                                     (jj d "workspace" "add" "--name" (str "w" i) "-r" "main" w)
                                     (jj d "workspace" "forget" (str "w" i))
                                     (doseq [[j k] (map-indexed vector kinds)] (put! w j k))
                                     (sh! d {} "find" w "-exec" "touch" "-h" "-d" (if fresh "1 hour ago" "2 days ago") "{}" "+")
                                     w)))
                    files #(set (map str (fs/glob % "**" {:hidden true})))
                    before (mapv files paths)]
                (doseq [f folders] (swap! seen into (cons (if (safe? f) :deleted :kept) (:kinds f)))
                  (when (:fresh f) (swap! seen conj :fresh)))
                (tidy d "--apply" "--yes")
                (every? true? (map (fn [f path was] (if (safe? f) (not (fs/exists? path)) (= was (files path))))
                                   folders paths before))))
          trials (or (some-> (first *command-line-args*) parse-long) 15)
          replay (some-> (System/getenv "PROP_SEED") parse-long)
          r (tc/quick-check trials p :seed (or replay (System/currentTimeMillis)))]
      (check (str "a forgotten workspace's folder goes only when jj stores all of it (" trials " random sets)") (:pass? r)
             (select-keys r [:shrunk :fail :seed]))
      (when (and (:pass? r) (not replay) (>= trials 15))
        (check "property reached deleted and kept folders, and every kind of file"
               (every? @seen [:deleted :kept :fresh :saved :hidden :ignored :unsaved :link :odd-name :nested :nested-ignored :edited-ignored]) @seen))))

  (scenario
    (let [n (atom 0)
          seen (atom #{})
          op (gen/one-of [(gen/tuple (gen/return :commit) gen/nat gen/boolean gen/nat)
                          (gen/tuple (gen/return :empty) gen/boolean)
                          (gen/tuple (gen/return :jump) gen/nat)
                          (gen/tuple (gen/return :merge) gen/nat gen/nat)])
          run-ops (fn [d ops]
                    (doseq [[k a b v] ops
                            :let [heads (vec (ids d "all() ~ root()" "commit_id"))
                                  pick #(nth heads (mod % (count heads)))]]
                      (case k
                        :commit (do (spit (str d "/f" (mod a 5)) (str "v-" v)) (jj d "commit" "-m" (if b (str "c" a) "")))
                        :empty (do (swap! seen conj :empty) (jj d "new" "-m" (if a "described empty" "")))
                        :jump (jj d "new" (pick a))
                        :merge (when (not= (pick a) (pick b))
                                 (swap! seen conj :merge)
                                 (jj d "new" (pick a) (pick b))))))
          diffs (fn [d] (into {} (for [c (ids d "mutable() & ~empty()" "change_id")]
                                   [c (jj d "diff" "--git" "-r" (str "change_id(" c ")"))])))
          p (prop/for-all [ops (gen/vector op 1 12)
                           check-exit (gen/elements [0 1])]
              (let [d (repo! (str "prop-" (swap! n inc)) check-exit)]
                (run-ops d ops)
                (swap! seen conj (if (zero? check-exit) :check-pass :check-fail))
                (let [before (diffs d)
                      before-main (trunk-change d "main")]
                  (tidy d "--apply" "--yes")
                  (let [after (diffs d)
                        after-main (trunk-change d "main")
                        wcs (count (ids d "working_copies()" "commit_id"))]
                    (when (not= before-main after-main) (swap! seen conj :trunk-moved))
                    (and (every? #(= (before %) (after %)) (keys before))
                         (= 1 wcs)
                         (or (zero? check-exit) (= before-main after-main)))))))
          trials (or (some-> (first *command-line-args*) parse-long) 15)
          replay (some-> (System/getenv "PROP_SEED") parse-long)
          seed (or replay (System/currentTimeMillis))
          r (tc/quick-check trials p :seed seed)]
      (check (str "tidying never loses or alters a non-empty change (" trials " random histories)") (:pass? r)
             (select-keys r [:shrunk :fail :seed]))
      (when (and (:pass? r) (not replay) (>= trials 10))
        (check "property reached passing checks, failing checks, and empty changes"
               (every? @seen [:check-pass :check-fail :empty]) @seen))))
  (finally (fs/delete-tree tmp)))

(System/exit (if (zero? @failures) 0 1))
