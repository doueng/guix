(ns import-guide
  (:require [clojure.edn :as edn]
            [clojure.string :as str]
            [socratic.guide :as guide]))

(defn render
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
