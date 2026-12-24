(ns checkouts
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]))

(def lock-name "checkouts.lock")

(def header
  ";; The sibling repos the modules build from, each pinned to a commit and the
;; nar sha256 of its tree (git archive COMMIT), so a commit of this repo names
;; every source it builds (T463). modules/engstrand/packages/assets.scm reads
;; it (or CHECKOUTS_LOCK on guix-builder). Don't edit by hand: builder-ci pushes
;; sibling updates straight to guix-builder without committing here, and make
;; switch batches the builder's green pins into one jj change.
;; SEGEL_DIR=~/projects/segel (TERN_DIR, SNABB_DIR, ...) builds a live checkout.
")

(defn parse [text]
  (vec (for [[_ name commit sha] (re-seq #"\(checkout \(name \"([^\"]+)\"\) \(commit \"([0-9a-f]{40})\"\) \(sha256 \"([0-9a-z]{52})\"\)\)" text)]
         {:name name :commit commit :sha256 sha})))

(defn render [pins]
  (str header
       (str/join (for [{:keys [name commit sha256]} (sort-by :name pins)]
                   (format "(checkout (name \"%s\") (commit \"%s\") (sha256 \"%s\"))\n" name commit sha256)))))

(defn read-lock [repo] (parse (slurp (str repo "/" lock-name))))

(defn store-script
  "Guile script that adds each [name commit sha256] of ENTRIES to the store and
prints its path, one per line. The entries form one quoted list."
  [entries]
  (str "(use-modules (engstrand packages assets) (ice-9 match))\n"
       "(for-each (lambda (pin) (match pin ((name commit hash) "
       "(format #t \"~a~%\" (pinned-checkout name commit hash))))) '("
       (str/join " " (for [[n c h] entries] (str "(" (pr-str n) " " (pr-str c) " " (pr-str h) ")")))
       "))\n"))

(defn names-in-modules [modules-dir]
  (let [repo-dir (fs/parent (fs/normalize modules-dir))]
    (->> (fs/glob modules-dir "**.scm")
         (mapcat #(re-seq #"\(checkout-dir\s+\"[A-Z_]+\"\s+\"([^\"]+)\"\)" (slurp (str %))))
         (map second)
         (remove #(fs/directory? (fs/path repo-dir "projects" %)))
         distinct sort vec)))

(defn- run [dir & args]
  (let [{:keys [exit out err]} @(apply p/process {:dir (str dir) :out :string :err :string} args)]
    (when-not (zero? exit)
      (throw (ex-info (str (str/join " " args) " in " dir ": " (str/trim err)) {:exit exit})))
    (str/trim out)))

(defn link-pinned!
  "Point LINK at checkout NAME, as a Zig test's deps/NAME: env VAR when set,
  else in-repo REPO/projects/NAME when folded into the monorepo, else the commit
  REPO's lock pins. A link to an external live ~/projects checkout made checks
  pass or fail with whatever another Worker last committed there."
  [repo var name link]
  (let [in-repo (str repo "/projects/" name)
        target (or (not-empty (System/getenv var))
                   (when (fs/directory? in-repo) in-repo)
                   (let [{:keys [commit sha256]} (first (filter #(= name (:name %)) (read-lock repo)))
                         script (fs/create-temp-file {:prefix "checkouts-" :suffix ".scm"})]
                     (try
                       (spit (str script) (store-script [[name commit sha256]]))
                       (run repo "guix" "repl" "-L" (str repo "/modules") "--" (str script))
                       (finally (fs/delete-if-exists script)))))
        fresh (str link "." (random-uuid))]
    (fs/create-dirs (fs/parent link))
    ;; Two checks can link at once; a rename never leaves the link missing.
    (fs/create-sym-link fresh target)
    (fs/move fresh link {:replace-existing true :atomic-move true})
    target))

(defn- jj [dir & args] (apply run dir "jj" "--no-pager" "--ignore-working-copy" args))

(def line-revset
  "heads(::@- | ::present(bookmarks(exact:\"main\")) | ::present(bookmarks(exact:\"master\")))")

(defn line-tip [dir]
  (let [heads (remove str/blank? (str/split-lines (jj dir "log" "--no-graph" "-r" line-revset "-T" "commit_id ++ \"\\n\"")))]
    (if (= 1 (count heads))
      (first heads)
      (throw (ex-info (str dir ": its line has " (count heads) " heads (" (str/join ", " (map #(subs % 0 12) heads))
                           "); pin one with checkouts bump NAME@COMMIT") {:heads heads})))))

(defn resolve-rev [dir rev]
  (jj dir "log" "--no-graph" "-r" (str "exactly(" rev ", 1)") "-T" "commit_id"))

(defn tree-hash [guix dir commit]
  (let [tmp (fs/create-temp-dir {:prefix "checkout-"})
        tar (str tmp ".tar")]
    (try
      (run dir "git" "archive" "--format=tar" "-o" tar commit)
      (run tmp "tar" "-xf" tar)
      (run tmp guix "hash" "-S" "nar" (str tmp))
      (finally (fs/delete-if-exists tar) (fs/delete-tree tmp)))))

(defn bump [pins targets hash-of]
  (reduce (fn [{:keys [pins] :as acc} [name commit]]
            (let [old (some #(when (= name (:name %)) %) pins)]
              (if (= commit (:commit old))
                acc
                {:pins (conj (vec (remove #(= name (:name %)) pins))
                             {:name name :commit commit :sha256 (hash-of name commit)})
                 :moved (conj (:moved acc) [name (:commit old) commit])})))
          {:pins pins :moved []}
          targets))

(def trunk
  "present(bookmarks(exact:\"main\")) | present(bookmarks(exact:\"master\"))")

(defn- advance-copy!
  "Move default@ of REPO onto C, the commit a bump just landed, when it sits on
  the line C extends, so the person's next make home builds the new pin. One
  with edits moves only when the move is conflict-free, tried on a
  duplicate so their files never get conflict markers. Returns :moved, :kept
  when its edits would conflict with C, or nil when it is not on C's line."
  [repo c]
  (let [q #(str/trim (jj repo "log" "--no-graph" "-r" % "-T" "commit_id ++ \"\\n\""))
        movable (str "default@ ~ ::" c " ~ " c ":: & children(::" c ")")]
    ;; Snapshot first so the latest edits are judged; jj here otherwise ignores the working copy.
    (run repo "jj" "--no-pager" "status")
    (when-not (str/blank? (q movable))
      (let [clash? (and (not (str/blank? (q (str movable " & ~empty()"))))
                        (let [{:keys [exit err]} @(p/process {:dir (str repo) :out :string :err :string}
                                                             "jj" "--no-pager" "--ignore-working-copy" "duplicate" "default@" "--onto" c)
                              dup (second (re-find #"(?m)^Duplicated \S+ as (\S+)" err))]
                          (when-not (and (zero? exit) dup) (throw (ex-info (str "jj duplicate in " repo ": " (str/trim err)) {})))
                          (try (not (str/blank? (q (str dup " & conflicts()"))))
                               (finally (jj repo "abandon" dup)))))]
        (if clash?
          :kept
          (do (run repo "jj" "--no-pager" "rebase" "-r" movable "-d" c) :moved))))))

(defn land! [repo edit!]
  (let [ws (str (fs/create-temp-dir {:prefix "checkouts-bump-"}))
        wname (str (fs/file-name ws))
        q #(jj repo "log" "--no-graph" "-r" % "-T" "commit_id ++ \"\\n\"")
        heads (remove str/blank? (str/split-lines (q (str "heads(::default@- | ::(" trunk "))"))))]
    (when (not= 1 (count heads))
      (throw (ex-info (str repo ": its line has " (count heads) " heads; land by hand") {:heads heads})))
    (fs/delete ws)
    (run repo "jj" "--no-pager" "workspace" "add" "--name" wname "-r" (first heads) ws)
    (try
      (when-let [message (edit! ws)]
        (run ws "jj" "--no-pager" "commit" "-m" message)
        (let [c (q (str wname "@-"))]
          (doseq [b ["main" "master"]]
            (when-not (str/blank? (q (str "present(bookmarks(exact:\"" b "\")) & ::" c)))
              (jj repo "bookmark" "set" b "-r" c)))
          (when (= :kept (advance-copy! repo c))
            (binding [*out* *err*]
              (println (str "checkouts: your working copy's edits would conflict with " (subs c 0 12)
                            ", so it stays where it is; to take it: jj rebase -r @ -d " (subs c 0 12)))))
          c))
      (finally
        (try (jj repo "abandon" "-r" (str wname "@ & empty() & ~::default@")) (catch Exception _ nil))
        (try (jj repo "workspace" "forget" wname) (catch Exception _ nil))
        (try (fs/delete-tree ws) (catch Exception _ nil))))))

(defn describe-moves [moved]
  (str "[checkouts] pin "
       (str/join ", " (for [[name from to] moved]
                         (str name " " (if from (str (subs from 0 8) "->") "") (subs to 0 8))))))

(defn git-dir [dir]
  (let [{:keys [exit out]} @(p/process {:dir (str dir) :out :string :err :string}
                                       "jj" "--no-pager" "--ignore-working-copy" "git" "root")]
    (if (zero? exit) (str/trim out) (str dir "/.git"))))

(defn ancestor? [dir from to]
  (if (= from to)
    true
    (let [gdir (git-dir dir)]
      (zero? (:exit @(p/process {:out :string :err :string}
                                "git" (str "--git-dir=" gdir) "merge-base" "--is-ancestor" from to))))))

(defn merge-built-pins [repo-pins built-pins ancestor-fn]
  (let [by-name (into {} (map (juxt :name identity)) built-pins)]
    (reduce (fn [{:keys [pins moved]} {:keys [name commit] :as cur}]
              (let [built (by-name name)]
                (if (and built
                         (not= commit (:commit built))
                         (ancestor-fn name commit (:commit built)))
                  {:pins (conj pins built)
                   :moved (conj moved [name commit (:commit built)])}
                  {:pins (conj pins cur)
                   :moved moved})))
            {:pins [] :moved []}
            repo-pins)))

(defn compute-live-pins [base-pins cached-pins sibling-dir-fn hash-of & [{:keys [on-skip]}]]
  (let [cached-by (into {} (map (juxt :name identity)) cached-pins)]
    (reduce (fn [{:keys [pins changed]} {:keys [name commit] :as cur}]
              (let [dir (sibling-dir-fn name)
                    tip (try (when (fs/exists? dir) (line-tip dir))
                             (catch Exception e
                               (when on-skip (on-skip name (ex-message e)))
                               nil))]
                (cond
                  (or (nil? tip) (= tip commit))
                  {:pins (conj pins cur) :changed changed}

                  (= tip (:commit (cached-by name)))
                  {:pins (conj pins (cached-by name))
                   :changed (conj changed [name commit tip])}

                  :else
                  (let [sha (hash-of name tip)]
                    {:pins (conj pins {:name name :commit tip :sha256 sha})
                     :changed (conj changed [name commit tip])}))))
            {:pins [] :changed []}
            base-pins)))

(defn lock-modified-in-wc? [repo]
  (let [{:keys [exit out]} @(p/process {:dir (str repo) :out :string :err :string}
                                       "jj" "--no-pager" "diff" "-r" "default@" "--name-only"
                                       (str "root-file:" lock-name))]
    (and (zero? exit) (not (str/blank? out)))))

(defn land-for-switch! [repo edit!]
  (if (lock-modified-in-wc? repo)
    {:status :local-edits}
    (let [q #(jj repo "log" "--no-graph" "-r" % "-T" "commit_id ++ \"\\n\"")
          heads (vec (remove str/blank? (str/split-lines (q (str "heads(::default@- | ::(" trunk "))")))))]
      (if (not= 1 (count heads))
        {:status :multi-head :heads heads}
        (let [h (first heads)
              ws (str (fs/create-temp-dir {:prefix "checkouts-switch-"}))
              wname (str (fs/file-name ws))]
          (fs/delete ws)
          (run repo "jj" "--no-pager" "workspace" "add" "--name" wname "-r" h ws)
          (try
            (if-let [message (edit! ws)]
              (do
                (run ws "jj" "--no-pager" "commit" "-m" message)
                (let [c (q (str wname "@-"))
                      wc-parent (q "default@-")]
                  (doseq [b ["main" "master"]]
                    (when-not (str/blank? (q (str "present(bookmarks(exact:\"" b "\")) & ::" c)))
                      (jj repo "bookmark" "set" b "-r" c)))
                  ;; Rebase default@ onto c when it sits directly on h (even if non-empty,
                  ;; since we already verified default@ did not modify checkouts.lock).
                  (when (= wc-parent h)
                    (run repo "jj" "--no-pager" "rebase" "-r" "default@" "-d" c))
                  {:status :landed :commit c :message message :rebased? (= wc-parent h)}))
              {:status :current})
            (finally
              (try (jj repo "abandon" "-r" (str wname "@ & empty() & ~::default@")) (catch Exception _ nil))
              (try (jj repo "workspace" "forget" wname) (catch Exception _ nil))
              (try (fs/delete-tree ws) (catch Exception _ nil)))))))))
