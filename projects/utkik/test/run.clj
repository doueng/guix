#!/usr/bin/env snabb
(require '[babashka.fs :as fs] '[clojure.string :as str] '[clojure.test :as t])
(def root (-> (java.io.File. *file*) .getAbsoluteFile .getParentFile .getParentFile))
(doseq [d ["src" "test"]]
  (babashka.classpath/add-classpath (str (java.io.File. root d))))
(def namespaces
  (or (seq (map symbol *command-line-args*))
      (for [f (sort (map str (fs/glob (fs/path root "test" "utkik") "*_test.clj")))]
        (symbol (str "utkik." (str/replace (fs/strip-ext (fs/file-name f)) "_" "-"))))))
(apply require namespaces)
(let [{:keys [fail error]} (apply t/run-tests namespaces)]
  (shutdown-agents)
  (System/exit (if (zero? (+ fail error)) 0 1)))
