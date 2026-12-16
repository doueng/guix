(ns checkouts
  "checkouts.lock (T463): the sibling repos this repo builds from, each
  pinned to a commit and the nar sha256 of its tree. modules/engstrand/packages/
  assets.scm reads it; this namespace reads, bumps and lands it."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]))

(def lock-name "checkouts.lock")

(def header
  ";; The sibling repos the modules build from, each pinned to a commit and the
;; nar sha256 of its tree (git archive COMMIT), so a commit of this repo names
;; every source it builds (T463). modules/engstrand/packages/assets.scm reads
;; it. Don't edit by hand: desktop/bin/checkouts bump moves a pin, and the
;; builder-ci timer lands one when a sibling's line moves. SEGEL_DIR=~/projects/segel
;; (TERN_DIR, SNABB_DIR, ...) builds a live checkout instead.
")

(defn parse
  "[{:name :commit :sha256}] of the (checkout (name) (commit) (sha256)) forms in TEXT."
  [text]
  (vec (for [[_ name commit sha] (re-seq #"\(checkout \(name \"([^\"]+)\"\) \(commit \"([0-9a-f]{40})\"\) \(sha256 \"([0-9a-z]{52})\"\)\)" text)]
         {:name name :commit commit :sha256 sha})))

(defn render
  "The lock file text of PINS, sorted by name."
  [pins]
  (str header
       (str/join (for [{:keys [name commit sha256]} (sort-by :name pins)]
                   (format "(checkout (name \"%s\") (commit \"%s\") (sha256 \"%s\"))\n" name commit sha256)))))

(defn read-lock [repo] (parse (slurp (str repo "/" lock-name))))

(defn names-in-modules
  "Names of each (checkout-dir \"VAR\" \"name\") in MODULES-DIR."
  [modules-dir]
  (->> (fs/glob modules-dir "**.scm")
       (mapcat #(re-seq #"\(checkout-dir\s+\"[A-Z_]+\"\s+\"([^\"]+)\"\)" (slurp (str %))))
       (map second) distinct sort vec))

;;; Sibling repos

(defn- run [dir & args]
  (let [{:keys [exit out err]} @(apply p/process {:dir (str dir) :out :string :err :string} args)]
    (when-not (zero? exit)
      (throw (ex-info (str (str/join " " args) " in " dir ": " (str/trim err)) {:exit exit})))
    (str/trim out)))

(defn- jj [dir & args] (apply run dir "jj" "--no-pager" "--ignore-working-copy" args))

(def line-revset
  "A sibling's line: what is committed under its working copy, and its trunk.
The working-copy change itself is never pinned: it holds whatever some task is
in the middle of. A Worker that lands from its own workspace moves the trunk,
so the trunk counts even when the working copy lags it."
  "heads(::@- | ::present(bookmarks(exact:\"main\")) | ::present(bookmarks(exact:\"master\")))")

(defn line-tip
  "The commit to pin of the sibling checkout DIR: the one head of its line.
Throws when the line has more than one head, naming them."
  [dir]
  (let [heads (remove str/blank? (str/split-lines (jj dir "log" "--no-graph" "-r" line-revset "-T" "commit_id ++ \"\\n\"")))]
    (if (= 1 (count heads))
      (first heads)
      (throw (ex-info (str dir ": its line has " (count heads) " heads (" (str/join ", " (map #(subs % 0 12) heads))
                           "); pin one with checkouts bump NAME@COMMIT") {:heads heads})))))

(defn resolve-rev [dir rev]
  (jj dir "log" "--no-graph" "-r" (str "exactly(" rev ", 1)") "-T" "commit_id"))

(defn tree-hash
  "The nar sha256 (nix-base32) of `git archive COMMIT` of the git repo DIR,
which is what assets.scm adds to the store."
  [guix dir commit]
  (let [tmp (fs/create-temp-dir {:prefix "checkout-"})
        tar (str tmp ".tar")]
    (try
      (run dir "git" "archive" "--format=tar" "-o" tar commit)
      (run tmp "tar" "-xf" tar)
      (run tmp guix "hash" "-S" "nar" (str tmp))
      (finally (fs/delete-if-exists tar) (fs/delete-tree tmp)))))

(defn bump
  "PINS with each of TARGETS ({name commit}) moved to its commit, hashed with
HASH-OF (fn [name commit] sha256). Returns {:pins :moved [[name from to]]}."
  [pins targets hash-of]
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
  "The trunk bookmark of a repo, main or master, whichever it has."
  "present(bookmarks(exact:\"main\")) | present(bookmarks(exact:\"master\"))")

(defn land!
  "Commit the lock that EDIT! (fn [dir] ...) writes on the tip of the line of
the jj repo REPO, as a Worker lands: in a workspace of its own, so the person's
working copy is never edited, then move its trunk (main or master) forward to it and move the
person's working-copy change onto it when it is empty, as varv's advance!
does. EDIT! returns the description, or nil for nothing to commit. Returns
the new commit id or nil."
  [repo edit!]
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
          ;; Whichever trunk the repo has: guix's is master (T474), the siblings' main.
          (doseq [b ["main" "master"]]
            (when-not (str/blank? (q (str "present(bookmarks(exact:\"" b "\")) & ::" c)))
              (jj repo "bookmark" "set" b "-r" c)))
          ;; In the default workspace, so jj snapshots the person's edits first.
          (run repo "jj" "--no-pager" "rebase" "-r"
               (str "default@ ~ ::" c " ~ " c ":: & children(::" c ") & empty()") "-d" c)
          c))
      (finally
        (try (jj repo "abandon" "-r" (str wname "@ & empty() & ~::default@")) (catch Exception _ nil))
        (try (jj repo "workspace" "forget" wname) (catch Exception _ nil))
        (try (fs/delete-tree ws) (catch Exception _ nil))))))

(defn describe-moves
  "The commit description of a bump that MOVED [[name from to]]."
  [moved]
  (str "[checkouts] pin "
       (str/join ", " (for [[name from to] moved]
                         (str name " " (if from (str (subs from 0 8) "->") "") (subs to 0 8))))))
