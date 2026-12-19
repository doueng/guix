#!/usr/bin/env snabb
;; varv's checks. ./check.sh is what a Worker's land runs (policy :check);
;; ./check.sh --slow adds property runs and the
;; browser and terminal e2e suites, each of which needs a display or Chrome.
;; Timings are in neither: a machine loaded by other work fails them (T436).
;; ./check.sh --perf runs them alone, by hand, on a quiet machine: the ^:perf
;; tests (snabb test:perf) and the phone page's load budgets (snabb perf).
(require '[babashka.fs :as fs] '[babashka.process :as p])

(def root (str (fs/parent (fs/real-path *file*))))
(def guix (or (System/getenv "VARV_GUIX") (str (fs/home) "/guix")))
(def slow? (some #{"--slow"} *command-line-args*))
(def perf? (some #{"--perf"} *command-line-args*))

(def steps
  (if perf?
    [["perf tests" ["snabb" "test:perf"]]
     ["perf" ["snabb" "perf"]]]
  (concat
   ;; T404: no Python and no bb (snabb-only, from ~/guix's desktop/bin; skipped without it).
   (when (fs/which "snabb-only") [["snabb only" ["snabb-only"]]])
   [["parinfer" ["snabb" (str guix "/desktop/build/checks/parinfer.bb") "--root" "."]]
    ["test hygiene" ["snabb" "test/test_hygiene.bb"]]
    ["unit tests" ["snabb" "test"]]
    ["migrate" ["snabb" "test/migrate_test.bb"]]
    ["quint" ["snabb" "verify:quint"]]]
   (when slow?
     [["properties" ["snabb" "test:props"]]
      ["tern e2e" ["snabb" "test:tern-e2e"]]
      ["tern in rex" ["snabb" "test:tern-rex-e2e"]]
      ["popup e2e" ["snabb" "test:popup-e2e"]]
      ["jj tab e2e" ["snabb" "test:jj-e2e"]]
      ["router view e2e" ["snabb" "test:router-e2e"]]
      ["laptop view e2e" ["snabb" "test:laptop-e2e"]]
      ["needs you e2e" ["snabb" "test:needs-you-e2e"]]
      ["inbox keys e2e" ["snabb" "test:inbox-keys-e2e"]]
      ["reconnect e2e" ["snabb" "test:reconnect-e2e"]]]))))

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
