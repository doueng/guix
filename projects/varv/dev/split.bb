#!/usr/bin/env snabb
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.string :as str])

(def guix (or (System/getenv "VARV_GUIX") (str (fs/home) "/guix")))
(def repo (or (System/getenv "VARV_REPO") (str (fs/home) "/projects/varv")))

(def renames
  [["desktop/build/bbh/" ""]
   ["desktop/build/varv/" ""]
   ["desktop/bin/varv" "bin/varv"]
   ["desktop/bin/wf" "bin/wf"]
   ["desktop/configs/bbh/init.clj" "config/init.clj"]
   ["desktop/configs/varv/init.clj" "config/init.clj"]
   [".agents/skills/verify-varv-state-machines/" ".agents/skills/verify-varv-state-machines/"]])

(defn sh! [opts & args]
  (let [r (apply p/shell (merge {:out :string :err :string :continue true} opts) args)]
    (when-not (zero? (:exit r))
      (throw (ex-info (str (str/join " " args) " failed: " (:err r) (:out r)) {})))
    (str/trim (:out r))))

(defn resolve-rev [rev]
  (sh! {:dir guix} "jj" "log" "--ignore-working-copy" "--no-graph" "-r" (or rev "@-") "-T" "commit_id"))

(defn export!
  [sha]
  (let [tmp (str (fs/create-temp-dir {:prefix "varv-split-"}))]
    (sh! {} "git" "init" "-q" "--bare" tmp)
    (sh! {:dir tmp} "git" "fetch" "-q" (str guix "/.git") (str sha ":refs/heads/main"))
    (apply sh! {:dir tmp} "guix" "shell" "git-filter-repo" "--" "git" "filter-repo" "--force" "--quiet" "--refs" "main"
           (concat (mapcat (fn [[from _]] ["--path" from]) renames)
                   (mapcat (fn [[from to]] ["--path-rename" (str from ":" to)]) (remove (fn [[a b]] (= a b)) renames))))
    tmp))

(defn tip [rev] (sh! {:dir repo} "jj" "log" "--no-graph" "-r" rev "-T" "commit_id"))

(defn -main [[cmd rev]]
  (let [sha (resolve-rev rev)
        _ (println "exporting guix" sha)
        tmp (export! sha)]
    (case cmd
      "init" (do (when-not (fs/exists? (fs/path repo ".git")) (sh! {:dir repo} "git" "init" "-q"))
                 (sh! {:dir repo} "git" "fetch" "-q" tmp "main:refs/heads/guix-export")
                 (when-not (fs/exists? (fs/path repo ".jj")) (sh! {:dir repo} "jj" "git" "init" "--colocate"))
                 (sh! {:dir repo} "jj" "git" "import")
                 (sh! {:dir repo} "jj" "bookmark" "set" "main" "-r" "guix-export")
                 (sh! {:dir repo} "jj" "new" "main"))
      "sync" (let [old (tip "guix-export")]
                 (sh! {:dir repo} "git" "fetch" "-q" "--force" tmp "main:refs/heads/guix-export")
                 (sh! {:dir repo} "jj" "git" "import")
                 (let [new (tip "guix-export")]
                   (if (= old new)
                     (println "no new varv commits in guix")
                     (do (println "guix-export" (subs old 0 12) "->" (subs new 0 12))
                         (println (sh! {:dir repo} "jj" "log" "--no-graph" "-r" (str old ".." new) "-T" "commit_id.short() ++ \" \" ++ description.first_line() ++ \"\\n\""))
                         (when (seq (sh! {:dir repo} "jj" "log" "--no-graph" "-r" (str old "..main") "-T" "commit_id"))
                           (println (sh! {:dir repo} "jj" "rebase" "-s" (str "roots(" old "..main)") "-d" "guix-export")))
                         (let [stale (sh! {:dir repo} "jj" "log" "--no-graph" "-r" (str "(::" old " ~ ::guix-export) ~ ::main") "-T" "commit_id ++ \"\\n\"")]
                           (when (seq stale)
                             (sh! {:dir repo} "jj" "abandon" (str "(::" old " ~ ::guix-export) ~ ::main"))
                             (println "abandoned" (count (str/split-lines stale)) "commits of the old export")))
                         (let [c (sh! {:dir repo} "jj" "log" "--no-graph" "-r" "conflicts() & ::main" "-T" "commit_id.short() ++ \" \"")]
                           (when (seq c)
                             (println "CONFLICTS after the rebase in" c "- resolve them before using this checkout")
                             (System/exit 1)))))))
      (do (println "usage: snabb dev/split.bb init|sync [REV]") (System/exit 2)))
    (fs/delete-tree tmp)))

(-main *command-line-args*)
