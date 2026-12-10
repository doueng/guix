#!/usr/bin/env snabb
;; The T416 token-diet eval, prepared but NOT run (the person chose doc only).
;; Replays real single-brief Workers in eval:replay's sandbox under two arms:
;;   baseline  the current init file
;;   diet      the same init with :rollover-at-tokens 150000
;; and grades each replay with the blinded pairwise judge (eval/replay-judge.md).
;; Expected cost: about 2M Opus-input-equivalent tokens per run (from the
;; originals); one 5-hour window is about 22M, so 3 tasks x 2 arms is about 60%.
;; Pre-registered rule: adopt the diet if, on every task, it uses at most 85% of
;; the baseline's tokens; the judge rates it worse than the baseline on at most
;; one task; and the wf outcomes match.  n is tiny: this is a smoke test for a
;; collapse in quality, not a precise effect size.
;; Usage: bb eval/token-diet/run-eval.bb OUT [CONVERSATION...]   (OUT under /var/tmp)
(require '[babashka.fs :as fs] '[babashka.process :refer [shell]] '[clojure.string :as str])

(def here (str (fs/parent (fs/parent (fs/parent (fs/absolutize *file*))))))
(def [out & convs] *command-line-args*)
(def convs (or (seq convs)
               (map #(str (fs/home) "/.local/share/bbh/conversations/" %) ["super-W182" "super-W194" "super-W544"])))
(when-not out (println "usage: run-eval.bb OUT [CONVERSATION...]") (System/exit 2))
(fs/create-dirs out)
(def base-init (str (fs/home) "/.config/varv/init.clj"))
(def diet-init (str out "/init-diet.clj"))
(spit diet-init
      (str (slurp base-init)
           "\n\n;; T416 diet arm: roll over at 150k tokens instead of 350k.\n"
           "(ns varv.env)\n"
           "(let [m manifest] (defn manifest [] (assoc (m) :rollover-at-tokens 150000)))\n"))
(apply shell {:dir here} "snabb" "eval:replay" out
       "--arm" (str "baseline=" base-init) "--arm" (str "diet=" diet-init) convs)