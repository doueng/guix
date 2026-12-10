#!/usr/bin/env snabb
;; skal's jjws (desktop/configs/skal/init.clj, T362) on a throwaway jj repo
;; with a default workspace and two more: the listing and jjws rm's fzf leave
;; the default workspace out, and jjws rm (fzf --filter picks every row it is
;; shown) forgets and deletes the others while the default stays.
;;
;;   bb desktop/build/home/skal-jjws-test.bb
;;
;; Runs the installed skal with this checkout's init.clj via XDG_CONFIG_HOME.
(require '[babashka.fs :as fs]
         '[babashka.process :as proc]
         '[clojure.string :as str])

(def root (str (fs/canonicalize (fs/path (fs/parent *file*) "../../.."))))
(def tmp (str (fs/canonicalize (fs/create-temp-dir {:prefix "skal-jjws-"}))))
(def cfg (str tmp "/config"))
(def repo (str tmp "/repo"))
(def failures (atom 0))

(defn run [dir env & args]
  (let [r (apply proc/sh {:dir dir :extra-env env :in ""} args)]
    (when-not (zero? (:exit r)) (println "FAIL:" args (:err r)) (swap! failures inc))
    (:out r)))

(defn check [what ok] (println (if ok "ok  " "FAIL") what) (when-not ok (swap! failures inc)))

(defn skal [cmd & [env dir]] (run (or dir repo) (merge {"XDG_CONFIG_HOME" cfg} env) "skal" "-c" cmd))

(defn ws-names [] (set (map #(first (str/split % #":")) (str/split-lines (run repo {} "jj" "workspace" "list")))))

(try
  (fs/create-dirs (str cfg "/skal"))
  (fs/create-sym-link (str cfg "/skal/init.clj") (str root "/desktop/configs/skal/init.clj"))
  (run tmp {} "jj" "git" "init" "repo")
  (run repo {} "jj" "workspace" "add" "../ws1")
  (run repo {} "jj" "workspace" "add" "../ws2")
  ;; jjws plan NAME and jjws rm NAME ANSWER, which jjui's X drives (T380).
  (run repo {} "jj" "workspace" "add" "../ws3")
  (run repo {} "jj" "workspace" "add" "../ws4")
  (spit (str tmp "/ws3/work.txt") "unsaved")
  (check "plan keeps the default workspace" (str/starts-with? (skal "jjws plan default") "keep	"))
  (check "plan keeps the workspace you are in"
         (= "keep	the workspace you are in" (str/trim (skal "jjws plan ws1" {} (str tmp "/ws1")))))
  (check "plan asks before unsaved, undescribed work" (= "ask	unsaved, undescribed changes" (str/trim (skal "jjws plan ws3"))))
  (check "rm ws3 safe skips unsaved, undescribed work"
         (= "no	skipped: unsaved, undescribed changes" (str/trim (skal "jjws rm ws3 safe"))))
  (check "rm ws3 forget keeps its folder"
         (and (= "forgot	folder kept" (str/trim (skal "jjws rm ws3 forget"))) (fs/exists? (str tmp "/ws3/work.txt"))))
  (check "plan deletes a clean workspace under /tmp" (= "delete" (str/trim (skal "jjws plan ws4"))))
  (check "rm ws4 delete deletes its folder"
         (and (= "forgot+deleted" (str/trim (skal "jjws rm ws4 delete"))) (not (fs/exists? (str tmp "/ws4")))))
  (check "rm default removes nothing" (str/starts-with? (skal "jjws rm default delete") "no	"))
  (let [listed (skal "jjws")]
    (check "jjws lists ws1 and ws2" (and (re-find #"\bws1\b" listed) (re-find #"\bws2\b" listed)))
    (check "jjws leaves the default workspace out" (not (re-find #"\bdefault\b" listed))))
  (let [removed (skal "jjws rm" {"FZF_DEFAULT_OPTS" "--filter="})]
    (check "jjws rm was never offered the default workspace" (not (re-find #"\bdefault\b" removed)))
    (check "jjws rm removed ws1 and ws2" (= 2 (count (re-seq #"forgot\+deleted" removed)))))
  (check "only the default workspace is left" (= #{"default (current)"} (ws-names)))
  (check "their folders are gone" (not (or (fs/exists? (str tmp "/ws1")) (fs/exists? (str tmp "/ws2")))))
  (finally (fs/delete-tree tmp)))

(System/exit (if (zero? @failures) 0 1))
