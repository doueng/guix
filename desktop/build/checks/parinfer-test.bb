#!/usr/bin/env snabb
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.string :as str])

(def parinfer-script (str (fs/parent (fs/absolutize *file*)) "/parinfer.bb"))

(defn run-parinfer [dir & args]
  (apply p/shell {:dir dir :out :string :err :string :continue true}
         "snabb" parinfer-script args))

(defn git-init! [dir]
  (p/shell {:dir dir :out :string :err :string} "git" "init" "-q")
  (p/shell {:dir dir :out :string :err :string} "git" "add" "-A"))

(let [tmp (str (fs/create-temp-dir {:prefix "parinfer-test-"}))]
  (try
    (let [bad-src "(defn f [x]\n(+ x 1))\n"
          ok-src "(defn g [x]\n  (+ x 1))\n"
          a (str tmp "/desktop/a.clj")
          p-file (str tmp "/projects/foo/b.clj")]
      (fs/create-dirs (fs/parent a))
      (fs/create-dirs (fs/parent p-file))
      (spit a bad-src)
      (spit p-file bad-src)
      (git-init! tmp)

      (let [{:keys [exit err]} (run-parinfer tmp "--root" tmp "--fix")]
        (assert (= 2 exit) (str "expected exit 2 for bare --fix, got " exit))
        (assert (str/includes? err "explicit FILE...") (str "unexpected stderr: " err))
        (assert (= bad-src (slurp a)) "bare --fix mutated desktop/a.clj")
        (assert (= bad-src (slurp p-file)) "bare --fix mutated projects/foo/b.clj"))

      (let [{:keys [exit out]} (run-parinfer tmp "--root" tmp "--exclude" "projects/")]
        (assert (= 1 exit) (str "expected exit 1, got " exit))
        (assert (str/includes? out "desktop/a.clj") (str "missing desktop/a.clj in: " out))
        (assert (not (str/includes? out "projects/foo/b.clj")) (str "excluded file leaked: " out))
        (assert (str/includes? out "--exclude projects/ desktop/a.clj")
                (str "hint missing scoped args: " out)))

      (let [{:keys [exit]} (run-parinfer tmp "--root" tmp "--fix" a)]
        (assert (= 0 exit) (str "expected exit 0 for scoped --fix, got " exit))
        (assert (not= bad-src (slurp a)) "scoped --fix did not reindent desktop/a.clj")
        (assert (= 0 (:exit (run-parinfer tmp "--root" tmp a))) "desktop/a.clj still fails parinfer after --fix")
        (assert (= bad-src (slurp p-file)) "scoped --fix touched unrelated projects/foo/b.clj"))

      (spit a bad-src)
      (let [{:keys [exit]} (run-parinfer tmp "--root" tmp "--fix" "--all" "--exclude" "projects/")]
        (assert (= 0 exit) (str "expected exit 0 for --fix --all --exclude, got " exit))
        (assert (= 0 (:exit (run-parinfer tmp "--root" tmp a))) "desktop/a.clj still fails parinfer after --fix --all")
        (assert (= bad-src (slurp p-file)) "--exclude was ignored by --fix --all"))

      (spit p-file ok-src)
      (let [{:keys [exit]} (run-parinfer tmp "--root" tmp)]
        (assert (= 0 exit) (str "expected exit 0 on clean repo, got " exit)))

      (println "ok parinfer-test (5 assertions)"))
    (finally
      (fs/delete-tree tmp))))
