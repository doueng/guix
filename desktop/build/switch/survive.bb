#!/usr/bin/env snabb
(require '[babashka.classpath :as classpath]
         '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.edn :as edn])
(classpath/add-classpath (str (fs/normalize (fs/path (fs/parent (fs/real-path *file*)) ".." ".." "lib"))))
(require '[survivors])

(let [[cmd & args] *command-line-args*]
  (case cmd
    "snapshot" (spit (first args) (pr-str (survivors/snapshot)))
    "check" (let [before (edn/read-string (slurp (first args)))]
              (System/exit (if (survivors/report! before (survivors/await-problems before)) 0 1)))
    "--" (let [before (survivors/snapshot)
               {:keys [exit]} @(p/process (vec args) {:inherit true})
               ok? (survivors/report! before (survivors/await-problems before))]
           (System/exit (if (and ok? (zero? exit)) 0 1)))
    (do (binding [*out* *err*] (println "usage: survive.bb -- CMD ARG... | snapshot FILE | check FILE"))
        (System/exit 2))))
