#!/usr/bin/env snabb
(require '[babashka.classpath :as classpath] '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.string :as str])

(def here (str (fs/parent (fs/real-path *file*))))
(def repo (str (fs/normalize (fs/path here ".." ".." ".."))))
(classpath/add-classpath (str repo "/desktop/lib"))
(require '[test-env :as te])
(def guix (or (System/getenv "GUIX") (str (fs/home) "/.config/guix/current/bin/guix")))
(def dir (str (fs/create-temp-dir {:prefix "activate-test-"})))
(def sock (str dir "/socket"))
(def herd (fn [& args] (:out (apply p/shell {:out :string :err :string :continue true} "herd" "-s" sock args))))

(spit (str dir "/init.scm")
      "(use-modules (shepherd service))
(define (simple name . req) (service (list name) #:requirement req #:start (const #t) #:stop (const #f)))
(register-services (list (simple 'a) (simple 'b 'a) (simple 'c) (simple 'old)))
(for-each start-service (map lookup-service '(a b old)))")

(defn status
  []
  (let [out (herd "status")]
    (into {} (for [[_ mark name] (re-seq #"(?m)^ ([+-]) (\S+)" out)] [name (= "+" mark)]))))

(let [shepherd (p/process {:out (str dir "/out") :err (str dir "/err")}
                          "shepherd" "-I" "-s" sock "-c" (str dir "/init.scm") "-l" (str dir "/log"))]
  (try
    (let [before (te/eventually #(let [s (status)] (when (s "old") s)))
          program (str/trim (:out (p/shell {:dir repo :out :string} guix "repl" "-L" "modules" "--"
                                           "desktop/build/switch/activate-test.scm")))
          run (p/shell {:continue true :out :string :err :string :extra-env {"SHEPHERD_SOCKET" sock}} program)
          after (status)
          checks [["the throwaway shepherd starts with a, b and old running, c stopped"
                   (= {"root" true "a" true "b" true "c" false "old" true} before)]
                  ["the program exits 0" (zero? (:exit run))]
                  ["a stays running, d starts, e is loaded but stopped"
                   (and (after "a") (after "d") (false? (after "e")))]
                  ["services gone from the target are unloaded (old, c, and b, though it needs the kept a)"
                   (not-any? after ["b" "c" "old"])]
                  ["root is never unloaded" (contains? after "root")]]]
      (doseq [[label ok] checks] (println (if ok "ok  " "FAIL") label))
      (when-not (every? second checks)
        (println "before" before "after" after (:err run))
        (System/exit 1)))
    (finally
      (te/stop! shepherd)
      (fs/delete-tree dir))))
