#!/usr/bin/env snabb
;; survive: run a command and fail if it took down the work in progress (T292):
;; the varv super-agent, the Router and Workers, the session's Rex server, each
;; Tern the person edits in (not varv's views, T433) or roder
;; (desktop/lib/survivors.clj says which).
;;
;;   survive.bb -- CMD ARG...   run CMD, then check; exit 1 when CMD failed or
;;                              anything went down
;;   survive.bb snapshot FILE   save what runs now
;;   survive.bb check FILE      compare with FILE, waiting up to 30 s for a
;;                              controller, Router or roder that restarts
;;
;; make home snapshots before and checks after; make verify runs
;; survive.bb -- make home, a live check that needs no sudo.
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
