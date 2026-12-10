#!/usr/bin/env snabb
;; Never copy your super.db here: its controller would reconcile your live Workers and reopen their sessions in your workspaces.
(require '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.string :as str])

;; varv's root, beside test/: desktop/build/varv in guix, or ~/projects/varv.
(def checkout (str (fs/canonicalize (fs/path (fs/parent *file*) ".."))))
(def root (str (fs/absolutize (or (System/getenv "VARV_STACK") "/tmp/varv-stack"))))
(def env
  {"XDG_DATA_HOME" (str root "/data") "XDG_STATE_HOME" (str root "/state")
   "VARV_STACK" root
   "PATH" (str root "/bin:" (System/getenv "PATH"))})

(defn- wrapper! [name ns]
  (let [f (fs/path root "bin" name)]
    (spit (str f) (str "#!/usr/bin/env bb\n"
                       "(require '[babashka.process :as p])\n"
                       "(apply p/exec {:extra-env " (pr-str (dissoc env "PATH")) "} \"bb\" \"--config\" "
                       (pr-str (str checkout "/bb.edn")) " \"-m\" " (pr-str ns) " *command-line-args*)\n"))
    (fs/set-posix-file-permissions f "rwxr-xr-x")))

(def ^:private worker-env
  "What a Worker running this script carries and the stack must not inherit."
  ["VARV_SUPER_TOKEN" "WF_RUN" "VARV_ROLE"])

(defn- spawn! [name cmd]
  (let [proc (apply p/process {:env (merge (apply dissoc (into {} (System/getenv)) worker-env) env) :out (str root "/" name ".log") :err :out} cmd)]
    (spit (str root "/" name ".pid") (str (.pid (:proc proc))))
    proc))

(defn- wait-for [what pred]
  (loop [n 0]
    (cond (pred) true
          (> n 300) (throw (ex-info (str "scratch stack: " what " did not come up; see " root) {}))
          :else (do (Thread/sleep 100) (recur (inc n))))))

(defn up []
  (fs/create-dirs (fs/path root "bin"))
  (fs/create-dirs (fs/path root "data" "varv" "super"))
  (wrapper! "varv" "varv.main")
  (wrapper! "wf" "varv.workflow")
  (spawn! "host" [(str root "/bin/varv") "super" "host"])
  (wait-for "the host" #(fs/exists? (fs/path root "data" "varv" "super" "host.edn")))
  (spawn! "controller" [(str root "/bin/varv") "super" "serve"])
  (wait-for "the controller" #(fs/exists? (fs/path root "data" "varv" "super" "port")))
  (println "scratch stack up in" root "on" checkout))

(defn down []
  (doseq [f (fs/glob root "*.pid")]
    (let [pid (parse-long (str/trim (slurp (str f))))]
      (some-> (java.lang.ProcessHandle/of pid) (.orElse nil)
              (#(do (doseq [d (iterator-seq (.iterator (.descendants %)))] (.destroy d)) (.destroy %))))
      (fs/delete f)))
  (println "scratch stack down;" (count (str/split-lines (:out (p/shell {:out :string :continue true} "pgrep" "-f" root)))) "pgrep lines (expect 1, pgrep's own shell)"))

(case (first *command-line-args*)
  "up" (up)
  "down" (down)
  "env" (do (doseq [[k v] env] (println (str k "=" v))) (doseq [k worker-env] (println (str k "="))))
  (do (println "usage: scratch-stack.bb up | env | down") (System/exit 2)))
