#!/usr/bin/env snabb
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