#!/usr/bin/env snabb
;; A workspace a Worker made outside varv's folder, such as a scratch copy of trunk in /tmp,
;; is its Worker's: jjws, jj-tidy and doctor name the owner and leave it alone until that
;; Worker is done and no process works in it. Every maker is tried with and without a live
;; process, so the expected column is the whole contract. Also: a skal session that started
;; before jjws.clj changed uses the new one.
(require '[babashka.classpath :as classpath] '[babashka.fs :as fs]
         '[babashka.process :as proc] '[clojure.string :as str])
(def root (str (fs/canonicalize (fs/path (fs/parent *file*) "../../.."))))
(classpath/add-classpath (str root "/desktop/lib"))
(require '[jjws])

;; A program is looked up on this process's own PATH, so the test runs itself again with the
;; stand-in varv first on it. The test must not reach the person's super.
(when-not (System/getenv "JJWS_OWNER_TMP")
  (let [tmp (str (fs/canonicalize (fs/create-temp-dir {:dir "/tmp" :prefix "jjws-owner-"})))]
    (System/exit
     (try (fs/create-dirs (str tmp "/bin"))
          (:exit (proc/shell {:continue true :extra-env {"JJWS_OWNER_TMP" tmp "PATH" (str tmp "/bin:" (System/getenv "PATH"))}}
                             "snabb" *file*))
          (finally (fs/delete-tree tmp))))))

(def tmp (System/getenv "JJWS_OWNER_TMP"))
(def repo (str tmp "/repo"))
(def data (str tmp "/data"))
(def failures (atom 0))
(defn check [what ok & [got]] (println (if ok "ok  " "FAIL") what (if ok "" (pr-str got))) (when-not ok (swap! failures inc)))
(defn run [dir env & args]
  (let [r (apply proc/sh {:dir dir :in "" :extra-env env :continue true} args)]
    (when-not (zero? (:exit r)) (check args false (:err r)))
    (:out r)))

;; The controller is a process of its own, so a script on PATH answers for it.
(def threads [{:id "T1" :worker "W1" :execution :working}
              {:id "T2" :worker nil :execution :done}
              {:id "T3" :worker nil :execution :failed}
              {:id "T4" :worker nil :execution :none :resolved-at 9}])
(def env (assoc (into {} (System/getenv)) "XDG_DATA_HOME" data))

(def makers
  "[name op-user], whether a live Worker owns it, and what jjws says of an idle one."
  [["trunk" "T1/W1" "live Worker W1"]
   ["t1-unattributed" nil "live Worker W1"]
   ["done" "T2/W2" nil]
   ["failed" "T3/W3" "varv keeps it"]
   ["resolved" "T4/W4" nil]
   ["unknown" "T99/W99" nil]
   ["person" nil nil]])

(defn rows [env] (into {} (map (juxt :name identity)) (jjws/workspaces [(jjws/canon repo)] {:env env})))

(def holders (atom []))
(try
  (doseq [d ["/data/bbh/super/bazel-runners" "/scratch"]] (fs/create-dirs (str tmp d)))
  (spit (str data "/bbh/super/port") "1")
  (spit (str tmp "/bin/varv")
        (str "#!/bin/sh\n[ \"$XDG_DATA_HOME\" = '" data "' ] || exit 1\ncase $2 in\n  threads) echo '" (pr-str {:ok threads}) "' ;;\n  *) echo '{:ok []}' ;;\nesac\n"))
  (fs/set-posix-file-permissions (str tmp "/bin/varv") "rwxr-xr-x")
  (run tmp {} "jj" "git" "init" "repo")
  (doseq [[name user] makers busy [false true]
          :let [n (str name (when busy "-busy"))]]
    (run repo (if user {"JJ_OP_USERNAME" user} {"JJ_OP_USERNAME" "someone"}) "jj" "workspace" "add" "--name" n (str tmp "/scratch/" n))
    (when busy (swap! holders conj (proc/process {:dir (str tmp "/scratch/" n)} "sleep" "600"))))
  ;; Whichever Worker's run first needed the slot made it; the pool still owns it.
  (run repo {"JJ_OP_USERNAME" "T2/W2"} "jj" "workspace" "add" "--name" "slot" (str data "/bbh/super/bazel-runners/slot"))
  (let [got (rows env)
        mute (rows (assoc env "XDG_DATA_HOME" (str tmp "/none")))]
    (doseq [[name _ why] makers]
      (check (str name ", idle: " (or why "free to tidy"))
             (and (= why (:keep (got name))) (or why (= {:act :delete} (jjws/decide (got name) env)))) (got name))
      (check (str name ", in use: " (or why "kept for its process"))
             (if why (= why (:keep (got (str name "-busy"))))
                 (re-find #"^in use by sleep \(pid \d+\)$" (str (:keep (got (str name "-busy"))))))
             (got (str name "-busy"))))
    (check "a live Worker's name is in the worker column" (= "W1" (:worker (got "trunk"))) (got "trunk"))
    (check "a pool slot is the pool's, whoever made it" (= "a Bazel runner slot" (:keep (got "slot"))) (got "slot"))
    (check "without varv's answer a Worker's workspace stays"
           (every? #(= "varv super did not answer" (:keep (mute %))) ["trunk" "t1-unattributed" "done" "failed"]) mute)
    (check "without varv's answer the person's is still free" (nil? (:keep (mute "person"))) (mute "person")))

  ;; A copy of the config, so the session's jjws.clj can change under it.
  (doseq [d ["desktop/configs/skal" "desktop/lib"]]
    (fs/create-dirs (fs/parent (str tmp "/cfg/" d)))
    (fs/copy-tree (str root "/" d) (str tmp "/cfg/" d)))
  (fs/create-dirs (str tmp "/config/skal"))
  (fs/create-sym-link (str tmp "/config/skal/init.clj") (str tmp "/cfg/desktop/configs/skal/init.clj"))
  (let [lib (str tmp "/cfg/desktop/lib/jjws.clj")
        new (str tmp "/new.clj")
        _ (spit new (str (slurp lib) "\n(defn workspaces [& _] [{:name \"from-the-new-lib\"}])\n"))
        out (run repo {"XDG_CONFIG_HOME" (str tmp "/config") "XDG_DATA_HOME" (str tmp "/none")} "skal" "-c"
                 (str "jjws\ncp " new " " lib "\njjws"))]
    (check "a running skal session picks up a changed jjws.clj"
           (and (str/includes? out "person") (str/includes? out "from-the-new-lib")) out)
    (spit new "(broken")
    (let [out (run repo {"XDG_CONFIG_HOME" (str tmp "/config") "XDG_DATA_HOME" (str tmp "/none")} "skal" "-c"
                   (str "jjws\ncp " new " " lib "\njjws"))]
      (check "a jjws.clj that does not load leaves the session its old one"
             (= 2 (count (re-seq #"from-the-new-lib" out))) out)))
  (finally
    (doseq [h @holders] (proc/destroy-tree h))))

(System/exit (if (zero? @failures) 0 1))
