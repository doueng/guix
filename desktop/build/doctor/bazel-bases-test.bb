#!/usr/bin/env snabb
;; Promise: doctor removes exactly the Bazel output bases whose workspace is gone,
;; keeps every other directory and everything outside the base, and removes nothing
;; while a base's server is busy. Runs on real directories; `true` and `false` stand in for the
;; exit status of `bazel shutdown`. PBT_SEED replays a run, PBT_TRIALS scales it.
(require '[babashka.classpath :as classpath] '[babashka.fs :as fs] '[babashka.process]
         '[clojure.test :refer [deftest is run-tests]]
         '[clojure.test.check :as tc] '[clojure.test.check.generators :as gen]
         '[clojure.test.check.properties :as prop])
(classpath/add-classpath (str (fs/path (fs/parent (fs/absolutize *file*)) "../../lib")))
(require '[bazel-bases :as bb])

(def seed (or (some-> (System/getenv "PBT_SEED") parse-long) (System/currentTimeMillis)))
(def trials (or (some-> (System/getenv "PBT_TRIALS") parse-long) 40))

(defn md5sum [s]
  (subs (:out (babashka.process/sh {:in s} "md5sum")) 0 32))

;; :custom and :damaged point at a missing workspace on purpose: only the name or
;; the README tells them apart from an orphan.
(def kinds [:live :orphan :custom :damaged :no-readme :shared])
(def gen-layout
  (gen/let [active (gen/not-empty (gen/set (gen/elements kinds)))
            n (gen/choose 0 6)
            entries (gen/vector (gen/tuple (gen/elements (vec active)) gen/boolean) n)
            orphan (gen/frequency [[1 (gen/return [])] [2 (gen/tuple (gen/tuple (gen/return :orphan) gen/boolean))]])
            busy? gen/boolean]
    {:entries (into orphan entries) :busy? busy?}))

(defn make-base! [root ws-root outside i [kind read-only?]]
  (let [ws (str ws-root "/w s" i)
        base (str root "/" (case kind
                             :custom (str "custom" i)
                             :shared (nth ["install" "cache"] (mod i 2))
                             (md5sum ws)))]
    (fs/create-dirs (str base "/execroot/out"))
    (spit (str base "/execroot/out/file") "x")
    (when-not (fs/exists? (str base "/external") {:nofollow-links true})
      (fs/create-sym-link (str base "/external") outside))
    (when (= kind :live) (fs/create-dirs ws))
    (case kind
      (:live :orphan :custom) (spit (str base "/README") (str "WORKSPACE: " ws "\n\nprose\n"))
      :damaged (spit (str base "/README") (str "WORKSPACE:" ws))
      nil)
    (when read-only? (fs/set-posix-file-permissions (str base "/execroot/out") "r-xr-xr-x"))
    {:kind kind :base base}))

(def seen (atom #{}))

(defn holds? [{:keys [entries busy?]}]
  (let [tmp (str (fs/create-temp-dir {:prefix "bazel-bases"}))
        [root ws-root outside] (map #(str tmp "/" %) ["root" "ws" "outside"])]
    (try
      (run! fs/create-dirs [root ws-root outside])
      (spit (str outside "/keep") "keep")
      (let [made (vec (map-indexed #(make-base! root ws-root outside %1 %2) entries))
            gone (set (map :base (filter #(= :orphan (:kind %)) made)))
            listed (set (map :path (bb/orphans root)))
            _ (doseq [{:keys [base]} made] (bb/remove! (if busy? "false" "true") base))
            left (set (map str (fs/list-dir root)))
            want (cond->> (set (map :base made)) (not busy?) (remove gone) true set)]
        (when (and busy? (seq gone)) (swap! seen conj :busy-orphan))
        (when (and (not busy?) (seq gone) (seq want)) (swap! seen conj :removed-beside-kept))
        (when (and (not busy?) (some (fn [[k ro]] (and ro (= k :orphan))) entries)) (swap! seen conj :read-only-orphan))
        (when (some #(= :custom (:kind %)) made) (swap! seen conj :custom))
        (when (some #(= :damaged (:kind %)) made) (swap! seen conj :damaged))
        (and (= gone listed) (= want left)
             (= "keep" (slurp (str outside "/keep")))))
      (finally
        (babashka.process/sh "chmod" "-R" "u+w" tmp)
        (fs/delete-tree tmp)))))

(deftest removes-exactly-the-orphans
  (let [r (tc/quick-check trials (prop/for-all [layout gen-layout] (holds? layout)) :seed seed)]
    (is (:pass? r) (pr-str {:seed seed :shrunk (:shrunk r)}))
    (when (:pass? r)
      (is (= #{:busy-orphan :removed-beside-kept :read-only-orphan :custom :damaged} @seen) (str "seed " seed)))))

(let [{:keys [fail error]} (run-tests)] (System/exit (if (pos? (+ fail error)) 1 0)))
