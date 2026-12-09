;; jjui's workspace marks and X (T380) on a throwaway jj repo, in a jjui
;; driven through a throwaway Rex server (rex-sandbox): the log marks ws1 and
;; ws2 ⌂ name; X on the default workspace's @ refuses, X on ws2 (unsaved,
;; undescribed) asks and skip keeps it, X on ws1 (described, under /tmp)
;; offers delete and removes it.
;;
;;   bb desktop/build/home/jjui-workspaces-test.bb
;;
;; Runs this checkout's jj, jjui and skal config (JJ_CONFIG, XDG_CONFIG_HOME)
;; with the installed jjui and skal.
(require '[babashka.fs :as fs]
         '[babashka.process :as proc]
         '[clojure.string :as str])

(when-not (System/getenv "REX_SANDBOX_PANE")
  (System/exit (:exit @(proc/process {:inherit true} "rex-sandbox" "run" "--" "bb" *file*))))

(def root (str (fs/canonicalize (fs/path (fs/parent *file*) "../../.."))))
(def tmp (str (fs/canonicalize (fs/create-temp-dir {:prefix "jjui-ws-"}))))
(def pane (System/getenv "REX_SANDBOX_PANE"))
(def failures (atom 0))

(defn check [what ok] (println (if ok "ok  " "FAIL") what) (when-not ok (swap! failures inc)))

(defn sh! [dir & args]
  (let [r (apply proc/sh {:dir dir :in ""} args)]
    (when-not (zero? (:exit r)) (throw (ex-info (str/join " " args) r)))
    (:out r)))

(defn rexctl [& args] (apply proc/sh "rexctl" args))

(defn wait-for [re]
  (let [r (rexctl "wait" pane "--regex" re "--new" "--timeout" "20000")]
    (or (zero? (:exit r)) (do (println "  wait" re "->" (str/trim (:err r))) false))))

(defn press [& keys] (doseq [k keys] (rexctl "send" pane k)))

;; The packaged jjui, not desktop/bin's resume wrapper in ~/.local/bin.
(def jjui (->> (str/split (System/getenv "PATH") #":")
               (remove #(str/includes? % "/.local/bin"))
               (map #(str % "/jjui")) (filter fs/executable?) first))

(try
  (fs/create-dirs (str tmp "/cfg/skal"))
  (fs/create-sym-link (str tmp "/cfg/jjui") (str root "/desktop/configs/jjui"))
  (fs/create-sym-link (str tmp "/cfg/skal/init.clj") (str root "/desktop/configs/skal/init.clj"))
  (sh! tmp "jj" "git" "init" "repo")
  (let [repo (str tmp "/repo")]
    (spit (str repo "/a") "base")
    (sh! repo "jj" "commit" "-m" "base")
    (sh! repo "jj" "workspace" "add" "../ws1")
    (sh! repo "jj" "workspace" "add" "../ws2")
    (sh! (str tmp "/ws1") "jj" "describe" "-m" "ws1 work")
    (spit (str tmp "/ws2/b") "unsaved")
    (sh! (str tmp "/ws2") "jj" "status")
    (rexctl "run" pane (str "cd " repo " && PATH='" (System/getenv "PATH") "' XDG_CONFIG_HOME=" tmp "/cfg"
                            " JJ_CONFIG=" root "/desktop/configs/jj/config.toml " jjui " -r 'all()'"))
    (check "the log marks both workspaces" (and (wait-for "⌂ ws2") (str/includes? (:out (rexctl "read" pane "--visible")) "⌂ ws1")))
    (press "X")
    (check "X on the default workspace's @ refuses" (wait-for "no other workspace has its working copy here"))
    (press "j" "X")
    (check "X on ws2 asks why" (wait-for "Remove workspace ws2: unsaved, undescribed changes"))
    (rexctl "keys" pane "enter")
    (press "j" "X")
    (check "X on ws1 offers delete" (wait-for "Remove workspace ws1\\s*│"))
    (rexctl "keys" pane "enter")
    (check "X removes ws1" (wait-for "ws1: forgot\\+deleted"))
    (press "q")
    (check "ws1's folder is gone and ws2's work stays" (and (not (fs/exists? (str tmp "/ws1"))) (fs/exists? (str tmp "/ws2/b"))))
    (check "jj keeps default and ws2"
           (= ["default" "ws2"] (str/split-lines (sh! repo "jj" "--ignore-working-copy" "workspace" "list" "-T" "name ++ \"\\n\"")))))
  (finally (fs/delete-tree tmp)))

(System/exit (if (zero? @failures) 0 1))
