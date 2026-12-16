(ns checkouts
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

(defn parse [text]
  (vec (for [[_ name commit sha] (re-seq #"\(checkout \(name \"([^\"]+)\"\) \(commit \"([0-9a-f]{40})\"\) \(sha256 \"([0-9a-z]{52})\"\)\)" text)]
         {:name name :commit commit :sha256 sha})))

(defn render [pins]
  (str header
       (str/join (for [{:keys [name commit sha256]} (sort-by :name pins)]
                   (format "(checkout (name \"%s\") (commit \"%s\") (sha256 \"%s\"))\n" name commit sha256)))))

(defn read-lock [repo] (parse (slurp (str repo "/" lock-name))))

(defn names-in-modules [modules-dir]
  (->> (fs/glob modules-dir "**.scm")
       (mapcat #(re-seq #"\(checkout-dir\s+\"[A-Z_]+\"\s+\"([^\"]+)\"\)" (slurp (str %))))
       (map second) distinct sort vec))

(defn- run [dir & args]
  (let [{:keys [exit out err]} @(apply p/process {:dir (str dir) :out :string :err :string} args)]
    (when-not (zero? exit)
      (throw (ex-info (str (str/join " " args) " in " dir ": " (str/trim err)) {:exit exit})))
    (str/trim out)))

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
          ;; Omit --ignore-working-copy so jj snapshots default@ before rebasing it.
          (run repo "jj" "--no-pager" "rebase" "-r"
               (str "default@ ~ ::" c " ~ " c ":: & children(::" c ") & empty()") "-d" c)
          c))
      (finally
        (try (jj repo "abandon" "-r" (str wname "@ & empty() & ~::default@")) (catch Exception _ nil))
        (try (jj repo "workspace" "forget" wname) (catch Exception _ nil))
        (try (fs/delete-tree ws) (catch Exception _ nil))))))

(defn describe-moves [moved]
  (str "[checkouts] pin "
       (str/join ", " (for [[name from to] moved]
                         (str name " " (if from (str (subs from 0 8) "->") "") (subs to 0 8))))))
