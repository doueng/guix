#!/usr/bin/env snabb
(require '[babashka.classpath :as cp]
         '[babashka.fs :as fs]
         '[babashka.process :as proc]
         '[cheshire.core :as json]
         '[clojure.string :as str])

(def root (str (fs/canonicalize (fs/path (fs/parent *file*) "../../.."))))
(cp/add-classpath (str root "/desktop/lib"))
(require '[mux])

(def tmp (str (fs/canonicalize (fs/create-temp-dir {:prefix "jjui-ws-"}))))
(def rt (str tmp "/run"))
(def khome (str tmp "/home"))
(def ksock (str rt "/kaj/kaj.sock"))
(def failures (atom 0))

(defn check [what ok] (println (if ok "ok  " "FAIL") what) (when-not ok (swap! failures inc)))

(defn sh! [dir & args]
  (let [r (apply proc/sh {:dir dir :in ""} args)]
    (when-not (zero? (:exit r)) (throw (ex-info (str/join " " args) r)))
    (:out r)))

(def kenv
  (-> (into {} (remove (fn [[k _]] (re-matches #"^(KAJ_.*|SEGEL_.*|SGTG2_.*|SWAYSOCK|WAYLAND_DISPLAY)$" k))) (System/getenv))
      (assoc "XDG_RUNTIME_DIR" rt
             "HOME" khome
             "KAJ_SOCKET" ksock
             "WAYLAND_DISPLAY" "" "SGTG2_SOCKET" "" "SEGEL_SOCKET" "")))

(defn kctl [& args]
  (let [r (apply proc/sh {:env kenv :continue true} "kaj" "ctl" args)]
    (when (zero? (:exit r))
      (if (= "read" (first args)) (:out r) (json/parse-string (:out r) true)))))

(defn wait-for [pane re]
  (let [pat (re-pattern re)
        end (+ (System/currentTimeMillis) 20000)]
    (loop []
      (let [s (str (kctl "read" (str pane)))]
        (cond (re-find pat s) true
              (< (System/currentTimeMillis) end) (do (Thread/sleep 50) (recur)) ; test-hygiene: ok, poll live jjui TUI output
              :else (do (println "  wait" re "timed out; screen tail:" (pr-str (take-last 5 (str/split-lines s)))) false))))))

(defn press [pane & keys]
  (doseq [k keys]
    (kctl "input" (str pane) (mux/b64 (case k "enter" "\r" k)))))

(def jjui (->> (str/split (System/getenv "PATH") #":")
               (remove #(str/includes? % "/.local/bin"))
               (map #(str % "/jjui")) (filter fs/executable?) first))

(doseq [d [rt khome (str tmp "/cfg/skal")]] (fs/create-dirs d))
(def kproc (proc/process ["kaj" "server"] {:env kenv :out :discard :err :discard}))

(try
  (loop [i 0]
    (when (and (< i 80) (not (kctl "status")))
      (Thread/sleep 50) ; test-hygiene: ok, wait for live jjui TUI input settle
      (recur (inc i))))
  (let [pane (:id (first (:tabs (kctl "status"))))]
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
      (kctl "input" (str pane)
            (mux/b64 (str "cd " repo " && XDG_CONFIG_HOME=" tmp "/cfg"
                          " JJ_CONFIG=" root "/desktop/configs/jj/config.toml " jjui " -r 'all()'\r")))
      (check "the log marks both workspaces" (and (wait-for pane "⌂ ws2") (str/includes? (str (kctl "read" (str pane))) "⌂ ws1")))
      (press pane "X")
      (check "X on the default workspace's @ refuses" (wait-for pane "no other workspace has its working copy here"))
      (press pane "j" "X")
      (check "X on ws2 asks why" (wait-for pane "Remove workspace ws2: unsaved, undescribed changes"))
      (press pane "enter")
      (press pane "j" "X")
      (check "X on ws1 offers delete" (wait-for pane "Remove workspace ws1\\s*│"))
      (press pane "enter")
      (check "X removes ws1" (wait-for pane "ws1: forgot\\+deleted"))
      (press pane "q")
      (check "ws1's folder is gone and ws2's work stays" (and (not (fs/exists? (str tmp "/ws1"))) (fs/exists? (str tmp "/ws2/b"))))
      (check "jj keeps default and ws2"
             (= ["default" "ws2"] (str/split-lines (sh! repo "jj" "--ignore-working-copy" "workspace" "list" "-T" "name ++ \"\\n\""))))))
  (finally
    (proc/destroy-tree kproc)
    (deref kproc 3000 nil)
    (fs/delete-tree tmp)))

(System/exit (if (zero? @failures) 0 1))
