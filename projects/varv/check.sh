#!/usr/bin/env bb
;; varv's checks. ./check.sh is what a Worker's land runs (policy :check);
;; ./check.sh --slow adds property runs and the
;; browser and terminal e2e suites, each of which needs a display or Chrome.
(require '[babashka.fs :as fs] '[babashka.process :as p])

(def root (str (fs/parent (fs/real-path *file*))))
(def guix (or (System/getenv "VARV_GUIX") (str (fs/home) "/guix")))
(def slow? (some #{"--slow"} *command-line-args*))

(def steps
  (concat
   [["parinfer" ["bb" (str guix "/desktop/build/checks/parinfer.bb") "--root" "."]]
    ["unit tests" ["bb" "test"]]
    ["migrate" ["bb" "test/migrate_test.bb"]]
    ["quint" ["bb" "verify:quint"]]]
   (when slow?
     [["properties" ["bb" "test:props"]]
      ["tern e2e" ["bb" "test:tern-e2e"]]
      ["tern in rex" ["bb" "test:tern-rex-e2e"]]
      ["popup e2e" ["bb" "test:popup-e2e"]]
      ["jj tab e2e" ["bb" "test:jj-e2e"]]
      ["router view e2e" ["bb" "test:router-e2e"]]
      ["perf" ["bb" "perf"]]])))

(def failed
  (doall
   (for [[label argv] steps
         :let [_ (println "==>" label)
               {:keys [exit]} (apply p/shell {:dir root :continue true} argv)]
         :when (not (zero? exit))]
     label)))

(if (seq failed)
  (do (println "check.sh: failed:" (clojure.string/join ", " failed)) (System/exit 1))
  (println "check.sh: ok"))
