(require '[babashka.fs :as fs]
         '[clojure.string :as str])

(let [[libc-s & dirs] *command-line-args*
      libc (into #{} (map second) (re-seq #"(?m)^\.globl (\S+)" (slurp libc-s)))
      _ (when (< (count libc) 1000)
          (binding [*out* *err*] (println "libc_exports: too few symbols in" libc-s))
          (System/exit 2))
      patterns [#"\bexport\s+(?:fn|var|const)\s+@?\"?([A-Za-z_][A-Za-z0-9_]*)"
                #"@export\([^;]*?\.name\s*=\s*\"([^\"]+)\""]
      hits (for [dir dirs
                 f (sort (map str (fs/glob dir "**.zig")))
                 :let [lines (str/split-lines (slurp f))]
                 [i line] (map-indexed vector lines)
                 pat patterns
                 [_ sym] (re-seq pat line)
                 :when (libc sym)]
             (str f " line " (inc i) ": exports " sym ", a libc symbol; make it a namespaced Zig function"))]
  (doseq [h hits] (println h))
  (if (seq hits)
    (System/exit 1)
    (println "libc_exports: no libc names exported under" (str/join " " dirs))))
