;; snabb-only (T404) on a throwaway git repo: what it finds, what
;; .snabb-only allows, and what --fix rewrites.
;;   snabb desktop/build/snabb-only/test.clj
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.string :as str])

(def root (str (fs/parent (fs/parent (fs/parent (fs/parent (fs/absolutize *file*)))))))
(def bin (str root "/desktop/bin/snabb-only"))
(def failures (atom 0))
(defn check [what ok detail]
  (if ok (println "ok  " what) (do (swap! failures inc) (println "FAIL" what (pr-str detail)))))

(def files
  {"a.py" "print(1)\n"
   "run" "#!/usr/bin/env bb\n(println 1)\n"
   "tool" "#!/usr/bin/env python3\nprint(1)\n"
   "ok-script" "#!/usr/bin/env snabb\n(println 1)\n"
   "wrapper" "#!/bin/sh\nexec bb -m x \"$@\"\n"
   "check.sh" "#!/usr/bin/env bash\nbb -cp src -m x\nout=$(python3 -I t.py)\n# bb in a comment\necho bb.edn babashka.fs\nenv X=1 bb test\nif bb diff x; then :; fi\nif ! bb y; then :; fi\n"
   "Makefile" "lint:\n\tbb lint.clj\n"
   "src/x.clj" "(p/sh \"bb\" \"-e\" \"1\")\n(def data [\"aa\" \"bb\"])\n(fs/which \"python3\")\n(shell \"bb run x\")\n(is (= \"| a | bb |\" row))\n(println \"usage: bb import-x FILE\")\n(println \"Fix with: bb x.bb --fix\")\n#(p/sh \"bb\" \"-e\" %)\n(require '[babashka.fs :as fs])\n(step! \"bb\" (str \"x.clj\"))\n\"X=1 Y=$(command -v segel) bb test.bb\"\n"
   "svc.scm" "(execl #$(file-append babashka \"/bin/bb\") \"bb\")\n"
   ;; Docs are prose: a command they show runs nowhere (T404 false positives).
   "README.md" "Run `bb test`. bb is fast.\n\n```\n$ bb run x\npython3 -m venv ft\n```\n\n    X=1 bb serve\n"
   "docs/x.html" "<pre><code>bb verify\n</code></pre><p>babashka is a runtime.</p>\n<li><code>python3 -m venv ft &amp;&amp; . ft/bin/activate</code></li>\n"
   "notes.txt" "$ python3 tool.py\n"
   ;; The shebang's interpreter decides, not the extension.
   "ok.bb" "#!/usr/bin/env snabb\n#(p/sh \"snabb\" %)\n"
   "py.bb" "#!/usr/bin/env python3\nprint(1)\n"
   "sh.bb" "#!/bin/sh\n# bb here is a comment\nexec bb run x\n"
   "page.html" "#!/bin/sh\nbb serve\n"})

(defn repo []
  (let [d (str (fs/create-temp-dir {:prefix "snabb-only."}))]
    (doseq [[f s] files] (fs/create-dirs (fs/parent (fs/path d f))) (spit (str (fs/path d f)) s))
    (p/sh {:dir d} "git" "init" "-q")
    (p/sh {:dir d} "git" "add" "-A")
    d))

(defn run [d & args] (apply p/sh {:dir d :continue true} bin args))
(defn found [d] (set (for [l (str/split-lines (:out (run d))) :when (seq l)] (first (str/split l #": " 3)))))

(let [d (repo)
      r (run d)
      hits (found d)]
  (check "exits 1 on findings" (= 1 (:exit r)) r)
  (check "finds the .py file, the shebangs and each call"
         (= hits #{"a.py" "run:1" "tool:1" "check.sh:2" "check.sh:3" "check.sh:6" "check.sh:7" "check.sh:8" "wrapper:2" "Makefile:2"
                   "src/x.clj:1" "src/x.clj:3" "src/x.clj:4" "src/x.clj:6" "src/x.clj:7" "src/x.clj:8" "src/x.clj:10" "src/x.clj:11" "svc.scm:1"
                   "py.bb:1" "sh.bb:3" "page.html:2"})
         hits)
  (spit (str (fs/path d ".snabb-only")) "a.py  # a fixture\nsrc/** python-call  # which python3, a fixture\nnone/** # matches nothing\ntool\n")
  (p/sh {:dir d} "git" "add" "-A")
  (let [hits (found d)]
    (check "an entry allows its paths, for its rules only"
           (and (not (hits "a.py")) (not (hits "src/x.clj:3")) (hits "src/x.clj:1")) hits)
    (check "an entry without a reason, and one that allows nothing, are findings"
           (and (hits ".snabb-only:4") (hits ".snabb-only:3") (not (hits "tool:1"))) hits))
  (let [r (run d "--fix")]
    (check "--fix rewrites bb to snabb, leaving python"
           (and (= "#!/usr/bin/env snabb" (first (str/split-lines (slurp (str d "/run")))))
                (str/includes? (slurp (str d "/check.sh")) "snabb -cp src -m x")
                (str/includes? (slurp (str d "/check.sh")) "env X=1 snabb test")
                (str/includes? (slurp (str d "/wrapper")) "exec snabb -m x")
                (str/includes? (slurp (str d "/check.sh")) "# bb in a comment")
                (str/includes? (slurp (str d "/check.sh")) "python3 -I t.py")
                (str/includes? (slurp (str d "/src/x.clj")) "(def data [\"aa\" \"bb\"])")
                (str/includes? (slurp (str d "/svc.scm")) "(file-append babashka \"/bin/snabb\") \"snabb\")")
                (str/includes? (slurp (str d "/sh.bb")) "exec snabb run x")
                (str/includes? (slurp (str d "/sh.bb")) "# bb here is a comment")
                (= (files "README.md") (slurp (str d "/README.md")))
                (= (files "docs/x.html") (slurp (str d "/docs/x.html"))))
           (:out r)))
  (let [hits (found d)]
    (check "after --fix only python and the allowlist's own remain"
           (= hits #{"check.sh:3" "py.bb:1" ".snabb-only:3" ".snabb-only:4"}) hits))
  (fs/delete-tree d))

(let [d (str (fs/create-temp-dir))]
  (p/sh {:dir d} "git" "init" "-q")
  (spit (str d "/ok.clj") "#!/usr/bin/env snabb\n(println 1)\n")
  (p/sh {:dir d} "git" "add" "-A")
  (check "a clean repo exits 0" (zero? (:exit (run d))) nil)
  (fs/delete-tree d))

(when (pos? @failures) (System/exit 1))
