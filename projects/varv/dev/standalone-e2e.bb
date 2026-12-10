#!/usr/bin/env snabb
;; A whole varv from this checkout on a throwaway instance (T359): its own
;; XDG data, state, config and cache under ROOT, its own policy with one scratch
;; jj project, and this repo's config/init.clj. It starts the host and the
;; controller, which starts the Router; says one thing to the Router; and waits
;; until a Worker has landed a commit adding hello.txt in the scratch project.
;; Spends Claude quota (the Router and one Worker).
;;
;;   bb dev/standalone-e2e.bb [--keep] [--minutes N]
;;
;; ROOT is /tmp/varv-standalone-e2e, or VARV_E2E_ROOT. Never your live state:
;; the variables a Worker carries (VARV_SUPER_TOKEN, WF_RUN, VARV_ROLE) are
;; dropped, and the website, whose port the live controller holds, stays off.
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.string :as str])

(def repo (str (fs/parent (fs/parent (fs/real-path *file*)))))
(def root (str (fs/absolutize (or (System/getenv "VARV_E2E_ROOT") "/tmp/varv-standalone-e2e"))))
(def project (str root "/project"))
(def args (set *command-line-args*))
(def minutes (or (some-> (second (drop-while #(not= "--minutes" %) *command-line-args*)) parse-long) 20))

(def env
  (merge (apply dissoc (into {} (System/getenv)) ["VARV_SUPER_TOKEN" "WF_RUN" "VARV_ROLE" "BBH_SUPER_TOKEN" "BBH_ROLE"])
         {"XDG_DATA_HOME" (str root "/data") "XDG_STATE_HOME" (str root "/state")
          "XDG_CONFIG_HOME" (str root "/config") "XDG_CACHE_HOME" (str root "/cache")
          "VARV_INIT" (str repo "/config/init.clj")
          "PATH" (str root "/bin:" (System/getenv "PATH"))}))

(defn run [dir & argv]
  (let [r (apply p/shell {:dir dir :env env :out :string :err :string :continue true} argv)]
    (when-not (zero? (:exit r)) (throw (ex-info (str (str/join " " argv) ": " (:err r) (:out r)) {})))
    (str/trim (:out r))))

(defn varv [& argv] (apply run root (str root "/bin/varv") argv))

(def procs (atom []))

(defn spawn! [name & argv]
  (let [proc (apply p/process {:env env :dir root :out (str root "/" name ".log") :err :out} argv)]
    (swap! procs conj proc)
    proc))

(defn down! []
  (doseq [proc @procs
          :let [h (:proc proc)]]
    (doseq [d (iterator-seq (.iterator (.descendants (.toHandle h))))] (.destroy d))
    (.destroy h)))

(defn wait-for [what ms pred]
  (let [end (+ (System/currentTimeMillis) ms)]
    (loop []
      (cond (pred) true
            (> (System/currentTimeMillis) end) (throw (ex-info (str what " did not happen in " (quot ms 1000) " s; logs in " root) {}))
            :else (do (Thread/sleep 2000) (recur))))))

(defn setup! []
  (fs/delete-tree root)
  (doseq [d ["bin" "data" "state" "cache" "config/varv" "project"]] (fs/create-dirs (fs/path root d)))
  (fs/create-sym-link (fs/path root "bin" "varv") (fs/path repo "bin" "varv"))
  (fs/create-sym-link (fs/path root "bin" "wf") (fs/path repo "bin" "wf"))
  (spit (str root "/config/varv/policy.edn")
        (pr-str {:workers 1 :worker-models [(or (System/getenv "VARV_E2E_MODEL") "claude/claude-fable-5-2")]
                 :projects {"scratch" {:repo project :check "true" :about "a throwaway repo for varv's standalone e2e"}}
                 :do-not-disturb true :docs []}))
  (run project "jj" "git" "init")
  (spit (str project "/README.md") "A scratch project.\n")
  (run project "jj" "commit" "-m" "init"))

(defn hello-commits
  "The commits on the line (::default@) that touch hello.txt: landed work."
  []
  (run project "jj" "log" "--ignore-working-copy" "--no-graph" "-r" "files(\"hello.txt\") & ::default@" "-T" "commit_id.short() ++ \" \" ++ description.first_line() ++ \"\\n\""))

(defn -main []
  (setup!)
  (println "root" root "code" repo)
  (try
    (spawn! "host" (str root "/bin/varv") "super" "host")
    (wait-for "the host" 60000 #(seq (fs/glob (str root "/data") "*/super/host.edn")))
    (spawn! "controller" (str root "/bin/varv") "super" "serve")
    (wait-for "the controller" 60000 #(seq (fs/glob (str root "/data") "*/super/port")))
    (println "host and controller up")
    (println (varv "super" "say!" (pr-str {:origin :popup :text "In the scratch project, add a file hello.txt containing the line hi, and land it. Nothing else."})))
    (wait-for "a landed hello.txt" (* minutes 60000) #(seq (hello-commits)))
    (wait-for "the Worker to finish" 300000 #(not (str/includes? (varv "super" "list") "working")))
    (println "hello.txt commits:" (hello-commits))
    (println (run project "jj" "file" "show" "--ignore-working-copy" "-r" "heads(files(\"hello.txt\") & ::default@)" "hello.txt"))
    (println (varv "super" "list"))
    (println "standalone e2e: ok")
    (finally
      (when-not (args "--keep") (down!)))))

(-main)
