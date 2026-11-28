#!/usr/bin/env bb
;; The bb router (bb.sh, T256): which runtime each command line gets. Runs
;; the router under SHELL (default: dash from PATH, else /bin/sh) with two
;; fake runtimes that print their name and arguments.
;;   bb desktop/build/fastbb/route-test.bb [SHELL]
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.string :as str])

(def here (fs/parent (fs/absolutize *file*)))
(def sh (or (first *command-line-args*) (some-> (fs/which "dash") str) "/bin/sh"))
(def tmp (str (fs/create-temp-dir {:prefix "bb-route-test"})))
(def failures (atom 0))

(defn fake [name]
  (let [f (str tmp "/" name)]
    (spit f (str "#!/bin/sh\nprintf '%s' '" name "'; for a in \"$@\"; do printf ' [%s]' \"$a\"; done; echo\n"))
    (fs/set-posix-file-permissions f "rwxr-xr-x")
    f))

(def router (str (fs/create-dirs (str tmp "/switch")) "/bb"))
(defn make-router! [fast]
  (spit router (-> (slurp (str (fs/path here "bb.sh")))
                   (str/replace "@DASH@" sh)
                   (str/replace "@BABASHKA@" (fake "bb"))
                   (str/replace "@FASTBB@" fast)))
  (fs/set-posix-file-permissions router "rwxr-xr-x"))

(def route (str tmp "/route"))
(def proj (str tmp "/proj"))
(fs/create-dirs (str proj "/sub"))
(spit (str proj "/bb.edn") "{:tasks {t (println 1)}}")
(spit (str proj "/s.clj") "")
(fs/create-dirs (str tmp "/other"))
(spit (str tmp "/other/o.clj") "")

(defn run [{:keys [dir env]} & args]
  (str/trim (:out (apply p/sh {:dir (or dir tmp) :extra-env (merge {"FBB_ROUTE_FILE" route "FBB_ROUTE" ""} env)}
                         router args))))

(defn check [what expected actual]
  (if (= expected actual)
    (println "ok  " what)
    (do (swap! failures inc) (println "FAIL" what "\n  expected" (pr-str expected) "\n  got     " (pr-str actual)))))

(make-router! (fake "fastbb"))

(check "no route file: Babashka" "bb [x.clj]" (run {} "x.clj"))

(spit route (str "# comment\n\nbb     */proj/sub/*\nfastbb " proj "/*\ndefault bb\n"))
(check "a script under a fastbb pattern, arguments kept" "fastbb [s.clj] [a b] []" (run {:dir proj} "s.clj" "a b" ""))
(check "an absolute script, as a shebang passes it" "fastbb [/x]" (str/replace (run {} (str proj "/s.clj")) (str proj "/s.clj") "/x"))
(check "options before the script" (str "fastbb [-cp] [lib] [-Xmx32m] [" proj "/s.clj]") (run {} "-cp" "lib" "-Xmx32m" (str proj "/s.clj")))
(check "-f FILE" (str "fastbb [-f] [" proj "/s.clj]") (run {} "-f" (str proj "/s.clj")))
(check "a task: the working directory's bb.edn" "fastbb [t]" (run {:dir proj} "t"))
(spit route (str "bb " proj "/bb.edn:t\nfastbb " proj "/bb.edn:*\nfastbb " proj "/s.clj\ndefault bb\n"))
(check "PATH:WHAT tells a bb.edn's tasks and namespaces apart"
       ["bb [t]" "fastbb [u]" "bb [run] [t]" "fastbb [-m] [a.b] [x]" "bb [--config] [bb.edn] [-m] [x.y]" "fastbb [-e] [1]" "fastbb [tasks]" "fastbb [-cp] [src] [-m] [a.b]"]
       [(run {:dir proj} "t") (run {:dir proj} "u") (run {:dir proj} "run" "t") (run {:dir proj} "-m" "a.b" "x")
        (run {} "--config" "bb.edn" "-m" "x.y") (run {:dir proj} "-e" "1") (run {:dir proj} "tasks") (run {:dir proj} "-cp" "src" "-m" "a.b")])
(spit route (str "# comment\n\nbb     */proj/sub/*\nfastbb " proj "/*\ndefault bb\n"))
(check "bb tasks and -e there too" ["fastbb [tasks]" "fastbb [-e] [1]"] [(run {:dir proj} "tasks") (run {:dir proj} "-e" "1")])
(check "--config names the bb.edn" (str "fastbb [--config] [" proj "/bb.edn] [t]") (run {} "--config" (str proj "/bb.edn") "t"))
(check "--config, -m: as wf and bbh call bb" (str "fastbb [--config] [" proj "/bb.edn] [-m] [bbh.workflow] [status]") (run {} "--config" (str proj "/bb.edn") "-m" "bbh.workflow" "status"))
(check "an earlier bb line wins" "bb [x]" (run {:dir (str proj "/sub")} "x"))
(check "no match: the default" "bb [o.clj]" (run {:dir (str tmp "/other")} "o.clj"))
(check "FBB_ROUTE=bb beats the file" "bb [s.clj]" (run {:dir proj :env {"FBB_ROUTE" "bb"}} "s.clj"))
(check "FBB_ROUTE=fastbb beats the file" "fastbb [o.clj]" (run {:dir (str tmp "/other") :env {"FBB_ROUTE" "fastbb"}} "o.clj"))

(check "FBB_ROUTE_PRINT names the runtime and runs nothing"
       [(str tmp "/fastbb") (str tmp "/bb")]
       [(run {:dir proj :env {"FBB_ROUTE_PRINT" "1"}} "-cp" "src" "-m" "a.b")
        (run {:dir (str tmp "/other") :env {"FBB_ROUTE_PRINT" "1"}} "o.clj")])

(spit route "default fastbb\n")
(check "default fastbb" "fastbb [-e] [1]" (run {} "-e" "1"))
(check "no arguments" "fastbb" (run {}))

(make-router! (str tmp "/missing-fbb"))
(check "fastbb missing: Babashka" "bb [-e] [1]" (run {} "-e" "1"))

(fs/delete-tree tmp)
(println (if (zero? @failures) "route-test: all ok" (str "route-test: " @failures " failed")))
(System/exit (if (zero? @failures) 0 1))
