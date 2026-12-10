#!/usr/bin/env snabb
;; rex-jjui from skal in a Rex pane (T378): in a throwaway Rex server, skal
;; inherits the pane's REX_* variables and rex-jjui, run from it, finds its
;; pane, opens the jjui layer and closes it again. Rex sets REX_BLOCK in a
;; pane, never REX_SESSION.
(require '[babashka.fs :as fs] '[babashka.process :as p] '[cheshire.core :as json] '[clojure.string :as str])
(def bin (str (fs/normalize (fs/path (fs/parent (fs/real-path *file*)) ".." ".." "bin"))))
(def fails (atom 0))
(defn check [what ok? & [detail]]
  (println (if ok? "ok  " "FAIL") what) (when-not ok? (swap! fails inc) (some-> detail println)))

(def sbx (json/parse-string (:out (p/sh (str bin "/rex-sandbox") "start" "--session" "jjui")) true))
(def env (assoc (into {} (System/getenv)) "REX_SERVER" (:address sbx) "REX_AUTOSTART" "false"))
(defn rexctl [& args] (let [r (apply p/sh {:env env} (str bin "/rexctl") args)]
                        (try (json/parse-string (:out r) true) (catch Exception _ (:out r)))))
(defn screen [pane] (:out (p/sh {:env env} (str bin "/rexctl") "read" pane "--lines" "60")))
(defn wait-for [ms f] (loop [t 0] (or (f) (when (< t ms) (Thread/sleep 200) (recur (+ t 200))))))
(defn jjui-layer? [] (some #(and (= "jjui" (:label %)) (:floating %)) (rexctl "ls")))

(def repo (str (fs/create-temp-dir {:prefix "rex-jjui-test"})))
(try
  (let [pane (:pane sbx)
        skal (str (fs/which "skal"))
        ;; The sandbox's home has no profile: give skal this PATH, with jjui.
        path (str bin ":" (System/getenv "PATH"))]
    (p/sh {:dir repo} "jj" "git" "init")
    (rexctl "run" pane (str "export PATH='" path "'; exec " skal))
    (check "skal starts in the pane" (wait-for 30000 #(re-find #"λ" (str (screen pane)))) (screen pane))
    (rexctl "send" pane "env | grep REX_BLOCK\n")
    (check "skal's children see the pane's REX_BLOCK"
           (wait-for 10000 #(str/includes? (str (screen pane)) pane)) (screen pane))
    (let [session (:session (first (rexctl "ls")))]
      (rexctl "send" pane "rexctl whoami\n")
      (check "rexctl whoami from skal names the pane's session"
             (wait-for 10000 #(str/includes? (str (screen pane)) (str "\"session\" : \"" session))) (screen pane)))
    (rexctl "send" pane (str "rex-jjui " repo "\n"))
    (check "rex-jjui from skal opens the jjui layer" (wait-for 15000 jjui-layer?) (screen pane))
    (check "rex-jjui does not say it is outside Rex" (not (str/includes? (str (screen pane)) "not in a Rex pane")) (screen pane))
    (rexctl "send" pane "rex-jjui --close\n")
    (check "rex-jjui --close closes it" (wait-for 15000 #(not (jjui-layer?))) (screen pane)))
  (finally (p/sh (str bin "/rex-sandbox") "stop" (:root sbx)) (fs/delete-tree repo)))
(System/exit (if (zero? @fails) 0 1))
