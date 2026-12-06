(ns varv.jj-fixture
  "Throwaway jj repos for the jj tab's tests (T260): jj_test.clj and the
  browser check jj_e2e.clj."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [varv.sysenv :as sysenv]
            [clojure.string :as str]))

(def jj-env
  "Who the repos' commits are by, so no test needs the person's jj config."
  {"JJ_USER" "Test Person" "JJ_EMAIL" "test@example.com"})

(defn with-jj-identity
  "Call F with `jj-env` in what varv reads as the environment."
  [f]
  (let [e (merge (sysenv/getenv) jj-env)]
    (with-redefs [sysenv/getenv (fn ([] e) ([k] (get e k)))]
      (f))))

(defn sh!
  "Run ARGS in DIR and return its output, or throw with jj's error."
  [dir & args]
  (let [{:keys [exit out err]} (apply p/shell {:dir (str dir) :out :string :err :string :continue true
                                               :extra-env (merge (sysenv/getenv) jj-env)} args)]
    (when-not (zero? exit) (throw (ex-info (str args ": " err) {})))
    out))

(defn commit-of [dir revset]
  (str/trim (sh! dir "jj" "log" "--no-graph" "-r" revset "-T" "commit_id")))

(defn description [dir revset]
  (str/trim (sh! dir "jj" "log" "--no-graph" "-r" revset "-T" "description")))

(defn repo!
  "A repo with three commits on a line, a bookmark on the second, a Worker's
  workspace T9-1 on a change of its own above the third, and the default
  workspace's working copy above the third too."
  []
  (let [root (fs/create-temp-dir {:prefix "varv-jj"})
        dir (str (fs/path root "repo"))]
    (sh! root "jj" "git" "init" dir)
    (spit (str (fs/path dir "a.clj")) "(ns a)\n(def x 1)\n")
    (sh! dir "jj" "commit" "-m" "first: add a")
    (spit (str (fs/path dir "file with \"quotes\" and spaces.txt")) "one\ntwo\n")
    (sh! dir "jj" "commit" "-m" "second: a file with an odd name\n\nThe body says why.")
    (sh! dir "jj" "bookmark" "create" "feature" "-r" "@-")
    (spit (str (fs/path dir "a.clj")) "(ns a)\n(def x 2)\n(def y 3)\n")
    (sh! dir "jj" "commit" "-m" "third: change a")
    (sh! dir "jj" "workspace" "add" "--name" "T9-1" "-r" "@-" (str (fs/path root "T9-1")))
    (spit (str (fs/path root "T9-1" "w.txt")) "worker\n")
    (sh! (fs/path root "T9-1") "jj" "describe" "-m" "[T9] wip(W9): a Worker's change")
    {:root (str root) :dir dir :worker (str (fs/path root "T9-1"))}))
