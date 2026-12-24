(ns varv.hermetic
  "Run tests under the caller's environment minus the variables that tie a
  process to a varv session, a super-agent role or a workflow run, so the suite
  behaves the same in a clean shell and inside a Worker, and minus the ones
  that say which terminal it runs in (TERM_PROGRAM, REX_*, SEGEL_*),
  so it behaves the same in a Rex pane as in Ghostty. HOME and the XDG dirs
  point at a temp root, so no test writes the person's varv state, conversations,
  super.db or config."
  (:require [babashka.fs :as fs]
            [varv.sysenv :as sysenv]))

(def varv-dir
  "This varv's root, holding bb.edn, src and test: projects/varv inside
  ~/guix, or ~/projects/varv on its own (T359)."
  (str (fs/normalize (fs/path (fs/real-path *file*) ".." ".." ".."))))

(def guix-dir
  "The guix checkout holding the desktop pieces some tests drive (the popup,
  rexdrive, desktop/lib, the Guix modules): the one this varv sits in, else
  VARV_GUIX, else ~/guix."
  (let [up2 (fs/normalize (fs/path varv-dir ".." ".."))
        up3 (fs/normalize (fs/path varv-dir ".." ".." ".."))]
    (str (cond
           (fs/exists? (fs/path up2 "projects" "varv" "bb.edn")) up2
           (fs/exists? (fs/path up3 "desktop" "build" "varv" "bb.edn")) up3
           :else (or (System/getenv "VARV_GUIX") (fs/path (System/getProperty "user.home") "guix"))))))

(defn- first-existing [& paths] (some #(when (fs/exists? %) (str %)) paths))

(def init-file
  "The sessions' init.clj: config/init.clj in varv's own repo, else guix's
  desktop/configs/varv/init.clj."
  (first-existing (fs/path varv-dir "config" "init.clj")
                  (fs/path guix-dir "desktop" "configs" "varv" "init.clj")))

(def bin-dir
  "Where the varv and wf launchers are: bin in varv's own repo, else guix's desktop/bin."
  (first-existing (fs/path varv-dir "bin") (fs/path guix-dir "desktop" "bin")))

(def root-var
  "Names the temp root the test runner made for this suite, so every worker shares it."
  "BB_TEST_HOME")

(defn- session-var? [k]
  ;; BBH_ and VELA_ are varv's and segel's old prefixes: a session
  ;; started before the migration still carries them, and varv.sysenv reads a
  ;; BBH_ name when its VARV_ one is unset.
  (or (and (re-find #"^(VARV_|BBH_|WF_|PI_CODING_AGENT_)" k)
           (not (#{"VARV_SQLITE_LIB" "BBH_SQLITE_LIB"} k)))
      ;; As desktop/build/checks/common.clj terminal-var (T228).
      (re-matches #"TERM_PROGRAM|TERM_PROGRAM_VERSION|MUX|(REX|SEGEL|VELA|BRYGGA|GHOSTTY)_.*" k)))

(def ^:private own-root (delay (str (fs/create-temp-dir {:prefix "varv-test-home"}))))

(defn root
  "The suite's temp home: the runner's, or one made for this process."
  []
  (or (System/getenv root-var) @own-root))

(defn dirs
  "HOME and XDG dirs under ROOT, and VARV_GUIX pinned to this guix checkout:
  a suite re-run with -Duser.home=ROOT would otherwise look for it at ROOT/guix."
  [root]
  {"HOME" root
   "VARV_GUIX" guix-dir
   "XDG_STATE_HOME" (str (fs/path root ".local" "state"))
   "XDG_DATA_HOME" (str (fs/path root ".local" "share"))
   "XDG_CONFIG_HOME" (str (fs/path root ".config"))})

(defn env []
  (-> (into {} (remove (comp session-var? key)) (System/getenv))
      (into (dirs (root)))
      ;; A test session's turns stay out of the person's virke.facts ring (varv.facts).
      (assoc "VIRKE_FACTS_DISABLE" "1")))

(defn wait-for
  "Poll PRED every 10 ms for about three seconds; true once it holds."
  [pred]
  (loop [n 0]
    (cond (pred) true
          (> n 300) false
          :else (do (Thread/sleep 10) (recur (inc n))))))

(defn own-fixture
  "A :once fixture like `fixture`, but with a temp home of this namespace's
  own: the runner's workers share one home, and another namespace's cleanup
  there can delete files a test is still using."
  [f]
  (let [r (str (fs/create-temp-dir {:prefix "varv-test-own-home"}))
        e (merge (env) (dirs r))]
    (try
      (with-redefs [sysenv/getenv (fn ([] e) ([k] (get e k)))]
        (f))
      (finally (fs/delete-tree r)))))

(defn fixture
  "A :once fixture. with-redefs, not binding, so threads the code under test
  starts see it too; child REPLs inherit it through `(sysenv/getenv)`."
  [f]
  (let [e (env)]
    (with-redefs [sysenv/getenv (fn ([] e) ([k] (get e k)))]
      (f))))
