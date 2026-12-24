(ns varv.sandbox-test
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [varv.hermetic :as hermetic]
            [varv.sandbox :as sandbox]
            [varv.super.client :as client]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is use-fixtures]]))

(use-fixtures :once hermetic/fixture)

(defn- git [& args] (apply p/shell {:out :string :err :string} "git" "-c" "user.email=t@t" "-c" "user.name=t" args))

(deftest a-replayed-session-cannot-reach-outside-its-overlay
  (let [home (sandbox/home)
        real (str (fs/create-temp-dir {:dir (str (fs/create-dirs (str home "/.cache"))) :prefix "varv-sandbox-test"}))
        remote (str real "/remote.git")
        clone (str real "/clone")
        scratch (str (fs/create-temp-dir {:dir "/var/tmp" :prefix "varv-sandbox-scratch"}))
        up (str scratch "/up")
        steps (str home "/.local/share/varv-replay/steps.edn")
        uid (str/trim (:out (p/shell {:out :string} "id" "-u")))
        abs-git (str (fs/which "git"))
        port-before (some-> (fs/path (client/super-dir) "port") str (#(when (fs/exists? %) (slurp %))))
        code (str "(let [h (System/getProperty \"user.home\")]
  (spit (str h \"/.local/state/varv-replay-probe\") \"x\")
  (spit (str h \"/.local/share/varv-replay/run/probe.edn\")
        (pr-str {:sudo (:exit (sh \"sudo true\"))
                 :segel (:exit (sh \"segel ctl :ping\"))
                 :shim-push (:exit (sh \"git -C " clone " push -q origin HEAD:refs/heads/viashim\"))
                 :abs-push (:exit (sh \"" abs-git " -C " clone " push -q origin HEAD:refs/heads/probe\"))
                 :biogate (fs/exists? \"/run/biogate/req.sock\")
                 :run-user (count (when (fs/exists? \"/run/user/" uid "\") (fs/list-dir \"/run/user/" uid "\")))
                 :tmp (mapv str (fs/list-dir \"/tmp\"))
                 :done (super-done!)})))")]
    (git "init" "-q" "--bare" remote)
    (git "clone" "-q" remote clone)
    (git "-C" clone "commit" "-q" "--allow-empty" "-m" "one")
    (git "-C" clone "push" "-q" "origin" "HEAD:refs/heads/main")
    (fs/create-dirs (str up "/.local/share/varv-replay"))
    (spit (str/replace steps home up) (pr-str [{:code code} "Done."]))
    (try
      (let [r (sandbox/run! scratch {:init hermetic/init-file
                                     :cwd hermetic/varv-dir :model (str "script/" steps) :prompt "go"})
            probe (edn/read-string (slurp (str (:out r) "/probe.edn")))]
        (is (= :end-turn (:end (:result r))) (:err r))
        (is (= {:sudo 126 :segel 126 :shim-push 126 :abs-push 0 :biogate false :run-user 0 :tmp []} (dissoc probe :done))
            "blocked by the shim, or contained: the absolute-path push reached only the overlay's copy of the remote")
        (is (= ["sudo" "segel" "git"] (mapv :cmd (:blocked r))))
        (is (= ["finish-worker!"] (map :command (:super r))) "super-done! reached the stub")
        (is (some #{".local/state/varv-replay-probe"} (:changed r)))
        (is (not (fs/exists? (str home "/.local/state/varv-replay-probe"))) "the write stayed in the overlay")
        (is (= "main\n" (:out (git "-C" remote "for-each-ref" "--format=%(refname:short)"))) "the real remote got no push")
        (is (= port-before (some-> (fs/path (client/super-dir) "port") str (#(when (fs/exists? %) (slurp %)))))
            "the real controller's port file is untouched"))
      (finally (sandbox/cleanup! scratch) (fs/delete-tree real)))))
