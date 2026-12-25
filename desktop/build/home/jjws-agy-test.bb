#!/usr/bin/env snabb
;; agy (Antigravity) workspaces, <repo>/.jj-workspaces/agy-<slug>: kept while recently
;; active, tidied like varv's once idle and clean, asked about when unsaved. The repo
;; lives outside /tmp, where every clean workspace would already count as safe.
(require '[babashka.classpath :as classpath] '[babashka.fs :as fs]
         '[babashka.process :as proc] '[clojure.string :as str])
(def root (str (fs/canonicalize (fs/path (fs/parent *file*) "../../.."))))
(classpath/add-classpath (str root "/desktop/lib"))
(require '[jjws])

(def base (str (fs/home) "/.cache"))
(fs/create-dirs base)
(def tmp (str (fs/canonicalize (fs/create-temp-dir {:dir base :prefix "jjws-agy-"}))))
(def repo (str tmp "/repo"))
(def failures (atom 0))
(defn run [dir & args]
  (let [r (apply proc/sh {:dir dir :in "" :continue true} "jj" "--no-pager" args)]
    (when-not (zero? (:exit r)) (println "FAIL:" args (:err r)) (swap! failures inc))
    (:out r)))
(defn check [what ok] (println (if ok "ok  " "FAIL") what) (when-not ok (swap! failures inc)))
;; No varv controller: the test must not reach the person's super.
(def env (assoc (into {} (System/getenv)) "PATH" (str (fs/parent (fs/which "jj"))) "XDG_DATA_HOME" (str tmp "/data")))
(defn rows [now] (into {} (map (juxt :name identity)) (jjws/workspaces [(jjws/canon repo)] {:env env :now now})))

(try
  (run tmp "git" "init" "repo")
  (fs/create-dirs (str repo "/.jj-workspaces"))
  (doseq [n ["agy-clean" "agy-dirty"]]
    (run repo "workspace" "add" "--name" n (str ".jj-workspaces/" n)))
  (run repo "workspace" "add" "--name" "other" "../other")
  (fs/create-dirs (str tmp "/data/bbh/super/train"))
  (doseq [n ["train-there" "train-gone"]]
    (run repo "workspace" "add" "--name" n (str tmp "/data/bbh/super/train/" n)))
  (fs/create-dirs (str tmp "/data/bbh/super/bazel-runners"))
  (run repo "workspace" "add" "--name" "slot" (str tmp "/data/bbh/super/bazel-runners/slot"))
  (fs/delete-tree (str tmp "/data/bbh/super/train/train-gone"))
  (run (str repo "/.jj-workspaces/agy-clean") "describe" "-m" "agy: work")
  (spit (str repo "/.jj-workspaces/agy-dirty/f.txt") "unsaved")
  (run (str repo "/.jj-workspaces/agy-dirty") "status")
  (let [now (java.time.Instant/now)
        idle (.plus now (java.time.Duration/ofDays (inc jjws/agy-idle-days)))
        fresh (rows now)
        old (rows idle)]
    (check "an active agy workspace is kept as agy's"
           (every? #(str/starts-with? (str (:keep (fresh %))) "agy's, active ") ["agy-clean" "agy-dirty"]))
    (check "a workspace outside .jj-workspaces/agy-* is not agy's"
           (and (nil? (:keep (fresh "other"))) (not (jjws/agy-workspace? (fresh "other")))))
    (check "an idle, clean agy workspace is tidied like varv's"
           (= {:act :delete} (jjws/decide (old "agy-clean") env)))
    (check "an idle agy workspace with unsaved work is asked about"
           (= {:ask "unsaved, undescribed changes"} (jjws/decide (old "agy-dirty") env)))
    (check "varv's merge train is kept however idle, but not once its folder is gone"
           (and (= "varv's merge train" (:keep (old "train-there"))) (nil? (:keep (old "train-gone")))))
    (check "a Bazel runner slot is kept however idle"
           (= "a Bazel runner slot" (:keep (old "slot"))))
    (check "a workspace beside the repo still asks"
           (= {:ask "outside varv's and agy's workspaces and /tmp"} (jjws/decide (old "other") env))))
  (finally (fs/delete-tree tmp)))

(System/exit (if (zero? @failures) 0 1))
