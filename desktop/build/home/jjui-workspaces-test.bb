#!/usr/bin/env snabb
(require '[babashka.classpath :as cp]
         '[babashka.fs :as fs]
         '[babashka.process :as proc]
         '[cheshire.core :as json]
         '[clojure.string :as str])

(def root (str (fs/canonicalize (fs/path (fs/parent *file*) "../../.."))))
(cp/add-classpath (str root "/desktop/lib"))
(require '[mux] '[test-env :as te])

(def tmp (str (fs/canonicalize (fs/create-temp-dir {:prefix "jjui-ws-"}))))
(def rt (str tmp "/run"))
(def khome (str tmp "/home"))
(def ksock (str rt "/kaj/kaj.sock"))
(def failures (atom 0))

(defn check [what ok] (println (if ok "ok  " "FAIL") what) (when-not ok (swap! failures inc)))

(defn sh! [dir & args]
  ;; jjws reads a Worker's name in the op log as its workspace being in use.
  (let [r (apply proc/sh {:dir dir :in "" :env (dissoc (into {} (System/getenv)) "JJ_OP_USERNAME")} args)]
    (when-not (zero? (:exit r)) (throw (ex-info (str/join " " args) r)))
    (:out r)))

(def kenv
  (-> (into {} (remove (fn [[k _]] (re-matches #"^(JJ_.*|KAJ_.*|SEGEL_.*|SGTG2_.*|SWAYSOCK|WAYLAND_DISPLAY)$" k))) (System/getenv))
      (assoc "XDG_RUNTIME_DIR" rt
             "HOME" khome
             "KAJ_SOCKET" ksock
             "WAYLAND_DISPLAY" "" "SGTG2_SOCKET" "" "SEGEL_SOCKET" "")))

(defn kctl [& args]
  (let [r (apply proc/sh {:env kenv :continue true} "kaj" "ctl" args)]
    (when (zero? (:exit r))
      (if (= "read" (first args)) (:out r) (json/parse-string (:out r) true)))))

(defn screen [pane] (str (kctl "read" (str pane))))

(defn wait-for [pane re]
  (or (te/eventually #(re-find (re-pattern re) (screen pane)))
      (println "  wait" re "timed out; screen:" (screen pane))))

(defn wait-gone [pane re]
  (te/eventually #(let [s (screen pane)] (and (seq s) (not (re-find (re-pattern re) s))))))

(defn press [pane & keys]
  (doseq [k keys]
    (kctl "input" (str pane) (mux/b64 (case k "enter" "\r" k)))))

(def jjui (->> (str/split (System/getenv "PATH") #":")
               (remove #(str/includes? % "/.local/bin"))
               (map #(str % "/jjui")) (filter fs/executable?) first))

(doseq [d [rt khome (str tmp "/cfg/skal")]] (fs/create-dirs d))
(def kproc (proc/process ["kaj" "server"] {:env kenv :out :discard :err :discard}))

(try
  (te/eventually #(kctl "status"))
  (let [pane (:id (first (:tabs (kctl "status"))))]
    (fs/create-dirs (str tmp "/bin"))
    (fs/create-sym-link (str tmp "/bin/jj-rebase-all") (str root "/desktop/bin/jj-rebase-all"))
    (fs/create-sym-link (str tmp "/cfg/jjui") (str root "/desktop/configs/jjui"))
    (fs/create-sym-link (str tmp "/cfg/skal/init.clj") (str root "/desktop/configs/skal/init.clj"))
    (sh! tmp "jj" "git" "init" "repo")
    (let [repo (str tmp "/repo")
          selected (fn [ws] (str "Change ID: " (sh! repo "jj" "--ignore-working-copy" "log" "--no-graph" "-r" (str ws "@") "-T" "change_id")))]
      (spit (str repo "/a") "base")
      (sh! repo "jj" "commit" "-m" "base")
      ;; Without -r, jj 0.48 starts them at revsets.workspace-add, below base,
      ;; and the rows the keys walk move.
      (sh! repo "jj" "workspace" "add" "-r" "@-" "../ws1")
      (sh! repo "jj" "workspace" "add" "-r" "@-" "../ws2")
      (sh! (str tmp "/ws1") "jj" "describe" "-m" "ws1 work")
      (spit (str tmp "/ws2/b") "unsaved")
      (sh! (str tmp "/ws2") "jj" "status")
      (kctl "input" (str pane)
            (mux/b64 (str "cd " repo " && PATH=" tmp "/bin:$PATH XDG_CONFIG_HOME=" tmp "/cfg"
                          " JJ_CONFIG=" root "/desktop/configs/jj/config.toml " jjui " -r 'all()'\r")))
      (check "the log marks both workspaces" (and (wait-for pane "⌂ ws2") (str/includes? (screen pane) "⌂ ws1")))
      (press pane "X")
      (check "X on the default workspace's @ refuses" (wait-for pane "no other workspace has its working copy here"))
      (press pane "j")
      (check "j selects ws2" (wait-for pane (selected "ws2")))
      (press pane "X")
      (check "X on ws2 asks why" (wait-for pane "Remove workspace ws2: unsaved, undescribed changes"))
      (press pane "enter")
      (check "skip closes the question" (wait-gone pane "Remove workspace"))
      (press pane "j")
      (check "j selects ws1" (wait-for pane (selected "ws1")))
      (press pane "X")
      (check "X on ws1 offers delete" (wait-for pane "Remove workspace ws1\\s*│"))
      (press pane "enter")
      (check "X removes ws1" (wait-for pane "ws1: forgot\\+deleted"))
      (fs/create-dirs (str repo "/projects/alpha"))
      (fs/create-dirs (str repo "/projects/beta"))
      (spit (str repo "/projects/alpha/a.txt") "alpha")
      (sh! repo "jj" "commit" "-m" "alpha-only-change")
      (spit (str repo "/projects/beta/b.txt") "beta")
      (sh! repo "jj" "commit" "-m" "beta-only-change")
      (press pane "w")
      (check "w lists monorepo projects/ subfolders"
             (and (wait-for pane "Project \\(monorepo\\)")
                  (wait-for pane "projects/alpha")
                  (wait-for pane "projects/beta")))
      (press pane "j" "enter")
      (check "picking projects/alpha filters log to alpha changes"
             (and (wait-for pane "alpha-only-change")
                  (wait-gone pane "beta-only-change")))
      (press pane "w")
      (wait-for pane "guix \\(all\\)")
      (press pane "enter")
      (check "picking guix (all) resets revset to show both projects"
             (and (wait-for pane "beta-only-change")
                  (wait-for pane "alpha-only-change")))
      (sh! repo "jj" "bookmark" "create" "master" "-r" "@-")
      (sh! repo "jj" "new" "-m" "stray" "master-")
      (spit (str repo "/stray") "stray")
      (let [parent (fn [] (sh! repo "jj" "log" "--no-graph" "-r" "@-" "-T" "local_bookmarks"))]
        (press pane "\u001br")
        (check "alt+r asks before it rebases" (and (wait-for pane "would rebase \\d+ stack") (= "" (parent))))
        (press pane "enter")
        (check "alt+r rebases the stray stack onto master"
               (and (wait-for pane "rebased \\d+ stack") (= "master" (parent)))))
      (press pane "q")
      (check "ws1's folder is gone and ws2's work stays" (and (not (fs/exists? (str tmp "/ws1"))) (fs/exists? (str tmp "/ws2/b"))))
      (check "jj keeps default and ws2"
             (= ["default" "ws2"] (str/split-lines (sh! repo "jj" "--ignore-working-copy" "workspace" "list" "-T" "name ++ \"\\n\""))))))
  (finally
    (te/stop! kproc)
    (deref kproc 3000 nil)
    (fs/delete-tree tmp)))

(System/exit (if (zero? @failures) 0 1))
