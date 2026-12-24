(ns import-guide
  "Build a subject from a guide (socratic.guide says the format):
  snabb -cp src tools/import_guide.clj IN.guide META.edn OUT.edn"
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [socratic.guide :as guide]))

(defn render
  "The subject as EDN text, one line, unit and card per line, so diffs read."
  [s]
  (let [rows #(str "\n [" (str/join "\n  " (map pr-str %)) "]")]
    (str "{" (str/join "\n " (for [[k v] (dissoc s :lines :units :cards)] (str (pr-str k) " " (pr-str v))))
         "\n :units" (rows (:units s))
         "\n :cards" (rows (:cards s))
         "\n :lines" (rows (:lines s)) "}\n")))

(defn -main [in meta-file out]
  (let [s (guide/compile-guide (slurp in) (edn/read-string (slurp meta-file)))]
    (spit out (render s))
    (println (str out ": " (count (:units s)) " sections, " (count (:lines s)) " lines, "
                  (count (:cards s)) " cards"))))

(when (= *file* (System/getProperty "babashka.file"))
  (apply -main *command-line-args*))
