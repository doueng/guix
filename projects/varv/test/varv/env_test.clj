(ns varv.env-test
  (:require [varv.hermetic :as hermetic]
            [babashka.fs :as fs]
            [varv.repl :as repl]
            [clojure.string :as str]
            [clojure.test :refer [deftest is use-fixtures]]))

(use-fixtures :once hermetic/fixture)

(deftest documented-helper-examples-work-in-the-real-repl
  (let [dir (fs/create-temp-dir {:prefix "varv-env-test"})
        ws (fs/path dir "ws")
        init (str (fs/absolutize "../../configs/varv/init.clj"))
        _ (fs/create-dirs ws)
        _ (spit (str (fs/path ws "sample.txt")) "first\nsecond\n")
        conn (repl/start! {:dir (str (fs/path dir "runtime")) :cwd (str ws)})]
    (try
      (let [loaded (repl/eval! conn (str "(load-file " (pr-str init) ")") 10000)]
        (is (= false (:error? loaded))))
      (is (= {:value [{:exit 0 :out "ready" :err ""} 7 "it's ready" ["sample.txt"] ["sample.txt"] (str (fs/canonicalize ws))]}
             (repl/call conn
                        "[(sh \"printf ready\") (:exit (sh \"exit 7\"))
                          (:out (sh \"printf\" \"%s\" \"it's ready\"))
                          (mapv fs/file-name (fs/list-dir \".\"))
                          (mapv fs/file-name (fs/glob \".\" \"*.txt\"))
                          (str (fs/canonicalize (pwd)))]"
                        10000)))
      (is (= {:value [["nested/child.txt" "sample.txt"] ["nested/child.txt"]]}
             (repl/call conn
                        "(do (fs/create-dirs \"nested\") (spit \"nested/child.txt\" \"child\")
                             [(->> (fs/glob \".\" \"**\" {:hidden true})
                                   (filter fs/regular-file?) (map str) sort vec)
                              (mapv str (fs/glob \".\" \"**/*\"))])"
                        10000)))
      (let [printed (repl/eval! conn "(read-lines \"sample.txt\" 2 1)" 10000)]
        (is (= "nil" (:value printed)))
        (is (= "(2 lines total, showing lines 2-2)\n\n2: second\n" (:out printed))))
      (is (= ["File not found: sample.tx. Did you mean `sample.txt`?" "Cannot read binary file: image.png"]
             (:value (repl/call conn "(vec (for [f [\"sample.tx\" \"image.png\"]]
                                           (try (spit \"image.png\" \"x\") (read-lines f) (catch Exception e (ex-message e)))))" 10000))))
      (is (= ["OLD not found in 'sample.txt'.\nEnsure the exact text matches including whitespace and line endings. Tried exact match, line-trimmed match, whitespace-normalized match, and indentation-flexible match."
              "OLD matched 2 times in sample.txt:\n  Line 1: first\n  Line 2: second\n\nPass :all true to replace every occurrence, or include more surrounding context in OLD."]
             (:value (repl/call conn "(do (spit \"sample.txt\" \"first\\nsecond\\n\")
                                          (vec (for [old [\"third\" \"s\"]]
                                                 (try (edit! \"sample.txt\" old \"x\") (catch Exception e (ex-message e))))))" 10000))))
      (is (= {:value ["Applied edit (matched via line-trimmed fallback — exact text not found; whitespace/indent tolerated) (+1 lines)\n--- a/sample.txt\n+++ b/sample.txt\n@@ -1,2 +1,3 @@\n first\n-second\n+changed\n+more\n"
                      "\ufefffirst\r\nchanged\r\nmore\r\n"]}
             (repl/call conn "(do (spit \"sample.txt\" \"\\ufefffirst\\r\\nsecond\\r\\n\")
                                 [(edit! \"sample.txt\" \"  second\" \"changed\\nmore\") (slurp \"sample.txt\")])" 10000)))
      (is (= {:value ["Applied edit (2 replacements)\n--- a/sample.txt\n+++ b/sample.txt\n@@ -1,2 +1,2 @@\n-a\n+b\n a\n" "b\nb\n"]}
             (repl/call conn "(do (spit \"sample.txt\" \"a\\na\\n\") [(edit! \"sample.txt\" \"a\" \"b\" :all true) (slurp \"sample.txt\")])" 10000)))
      (is (= {:value ["x\ny\nc\n" "Edit 2 of 2 failed, so sample.txt is unchanged. OLD not found" "x\ny\nc\n"]}
             (repl/call conn "(do (spit \"sample.txt\" \"a\\nb\\nc\\n\")
                                 (edit! \"sample.txt\" [[\"a\" \"x\"] [\"b\" \"y\"]])
                                 [(slurp \"sample.txt\")
                                  (try (edit! \"sample.txt\" [[\"x\" \"z\"] [\"nope\" \"w\"]]) (catch Exception e (subs (ex-message e) 0 61)))
                                  (slurp \"sample.txt\")])" 10000))
          "a multi-edit writes every pair or none")
      (is (= {:value "Applied edit\n--- a/mid.txt\n+++ b/mid.txt\n@@ -1,2 +1,2 @@\n-alpha beta\n+alpha BETA\n gamma\n"}
             (repl/call conn (pr-str '(do (spit "mid.txt" "alpha beta\ngamma\n") (let [r (edit! "mid.txt" "beta" "BETA")] (fs/delete "mid.txt") r))) 10000))
          "a match inside a line shows the whole line in the diff")
      (let [{[refused kept forced broken] :value :as r}
            (repl/call conn (pr-str '(do (spit "a.clj" "(ns a)\n(defn f [] 1)\n")
                                         [(try (edit! "a.clj" "1)" "1") (catch Exception e (ex-message e)))
                                          (slurp "a.clj")
                                          (do (edit! "a.clj" "1)" "1" :force true) (slurp "a.clj"))
                                          (edit! "a.clj" "f []" "g []")
                                          (fs/delete "a.clj")])) 10000)]
        (is (str/starts-with? (str refused) "Refusing to write a.clj: the result would not read: EOF while reading") (pr-str r))
        (is (str/includes? refused "at [2,1]") refused)
        (is (= "(ns a)\n(defn f [] 1)\n" kept) "a refused edit leaves the file unchanged")
        (is (= "(ns a)\n(defn f [] 1\n" forced) ":force true writes it anyway")
        (is (str/starts-with? broken "Applied edit") "the gate stands down when the file already failed to read"))
      (let [{[created changed refused] :value}
            (repl/call conn (pr-str '[(write! "w/d/new.edn" "{:a 1}\n")
                                      (write! "w/d/new.edn" "{:a 2}\n")
                                      (try (write! "w/d/new.edn" "{:a") (catch Exception e (ex-message e)))
                                      (do (fs/delete-tree "w") nil)]) 10000)]
        (is (= "Wrote w/d/new.edn (1 lines, new file)" created))
        (is (str/includes? changed "Wrote w/d/new.edn (1 lines, was 1)\n--- a/w/d/new.edn\n+++ b/w/d/new.edn") changed)
        (is (str/includes? changed "-{:a 1}\n+{:a 2}") changed)
        (is (str/starts-with? refused "Refusing to write w/d/new.edn") refused))
      (let [printed (:out (repl/eval! conn "(do (spit \"long.txt\" (apply str (repeat 300 (str (apply str (repeat 99 \"x\")) \"\\n\")))) (read-lines \"long.txt\"))" 10000))]
        (is (< (count printed) 7200) "read-lines stays under the output cap")
        (is (str/includes? printed "showing lines 1-66)") printed)
        (is (str/ends-with? (str/trim printed) "next: (read-lines \"long.txt\" 67)") printed))
      (is (= {:value [true "0\n" "look needs existing png paths; not found: nil, \"missing.png\""]}
             (repl/call conn "[(:done? (job-wait (job \"true\") {:ms 10000 :lines 1}))
                               (with-out-str ($ \"echo $?\"))
                               (try (look \"q\" nil \"missing.png\") (catch Exception e (ex-message e)))]" 10000)))
      (is (= "oops\nstderr:\nbad\n[exit 3]\n" (:value (repl/call conn "(with-out-str ($ \"echo oops; echo bad >&2; exit 3\"))" 10000))))
      (is (= {:value ["2 matches in 2 files\nnested/child.txt:1:child\nsample.txt:2:child (x)\n"
                      "No matches for \"CHILD\" in .\n"
                      "1 match in 1 file\nsample.txt:2:child (x)\n"
                      "2 matches in 2 files\nnested/child.txt:1:child\n[1 more; narrow the pattern or paths, or pass {:max n}]\n"
                      "1 file\nnested/child.txt\n"
                      true]}
             (repl/call conn "(do (spit \"sample.txt\" \"first\\nchild (x)\\n\")
                                 [(with-out-str (grep \"child\"))
                                  (with-out-str (grep \"CHILD\"))
                                  (with-out-str (grep \"(x)\" {:fixed true}))
                                  (with-out-str (grep \"child\" {:max 1}))
                                  (with-out-str (grep \"child\" \"nested/*.txt\" {:files true}))
                                  (str/includes? (try (grep \"(x\") (catch Exception e (ex-message e))) \"{:fixed true}\")])" 10000))
          "grep searches with smart case, globs, caps and literal text")
      (is (= {:value ["nested/  (1 entry)\nimage.png  (1 byte)\nlong.txt  (300 lines)\nsample.txt  (2 lines)\n"
                      "long.txt  (300 lines)\nnested/child.txt  (1 line)\nsample.txt  (2 lines)\n"
                      "Not found: sample.tx. Did you mean `sample.txt`?"]}
             (repl/call conn "[(with-out-str (ls)) (with-out-str (ls \"**/*.txt\")) (try (ls \"sample.tx\") (catch Exception e (ex-message e)))]" 10000))
          "ls lists one level, a glob recursively, and suggests a near name")
      (let [{[cat-msg grep-msg cd-msg confirmed argv piped off] :value :as r}
            (repl/call conn (pr-str '(do (spit "sample.txt" "first\nchild (x)\n")
                                         [(try (sh "cat sample.txt") (catch Exception e (ex-message e)))
                                          (try ($ "grep -rn 'child\\|first' . | head -5; wc -l sample.txt") (catch Exception e (ex-message e)))
                                          (try (sh "cd nested && sed -n '1,1p' child.txt") (catch Exception e (ex-message e)))
                                          (:out (sh "cat sample.txt  # confirm"))
                                          (:out (sh "cat" "sample.txt"))
                                          (:out (sh "cat sample.txt | grep -c child"))
                                          (do (reset! sh-guard false) (let [o (:out (sh "cat sample.txt"))] (reset! sh-guard true) o))])) 10000)]
        (is (= "sh: use (read-lines \"sample.txt\") instead; the helpers cap output, number lines and need no quoting. Append # confirm to the command to run it in the shell anyway." cat-msg) (pr-str r))
        (is (str/starts-with? (str grep-msg) "sh: use (grep \"child|first\" \".\") (ls \"sample.txt\") instead") "$ is guarded too, a batch gets one call per command, and BRE alternation becomes rg's")
        (is (str/starts-with? (str cd-msg) "sh: use (read-lines \"nested/child.txt\" 1 1) instead") "a leading cd carries into the paths")
        (is (= ["first\nchild (x)\n" "first\nchild (x)\n" "1\n" "first\nchild (x)\n"] [confirmed argv piped off])
            "# confirm, the argv form, pipelines the helpers cannot replace, and a disabled guard all run"))
      (finally (repl/kill! conn)))))

(deftest instructions-load-from-the-repository-root-down-to-the-working-directory
  (let [dir (fs/create-temp-dir {:prefix "varv-env-test"})
        repo (fs/path dir "repo")
        sub (fs/path repo "a" "b")
        init (str (fs/absolutize "../../configs/varv/init.clj"))
        _ (fs/create-dirs (fs/path repo ".jj"))
        _ (fs/create-dirs sub)
        _ (spit (str (fs/path dir "AGENTS.md")) "outside the repo")
        _ (spit (str (fs/path repo "AGENTS.md")) "root rules")
        _ (spit (str (fs/path sub "CLAUDE.md")) "sub rules")
        conn (repl/start! {:dir (str (fs/path dir "runtime")) :cwd (str sub)})]
    (try
      (repl/eval! conn (str "(load-file " (pr-str init) ")") 10000)
      (let [text (:value (repl/call conn "(:system (varv.env/manifest))" 10000))]
        (is (< (str/index-of text "root rules") (str/index-of text "sub rules")))
        (is (str/includes? text (str "## " (fs/canonicalize (fs/path sub "CLAUDE.md")))))
        (is (not (str/includes? text "outside the repo"))))
      (finally (repl/kill! conn)))))
