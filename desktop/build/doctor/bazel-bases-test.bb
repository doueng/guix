#!/usr/bin/env snabb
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

(def dl-kinds [:stale :fresh :non-hex :unknown-algo :symlink :contents-sibling])

(def gen-dl-layout
  (gen/let [entries (gen/vector (gen/tuple (gen/elements dl-kinds) gen/boolean) 1 8)
            stale-one (gen/tuple (gen/return :stale) gen/boolean)]
    (conj entries stale-one)))

(defn- set-times! [path ms]
  (let [ft (java.nio.file.attribute.FileTime/fromMillis ms)
        view (java.nio.file.Files/getFileAttributeView
              (fs/path path) java.nio.file.attribute.BasicFileAttributeView
              (into-array java.nio.file.LinkOption [java.nio.file.LinkOption/NOFOLLOW_LINKS]))]
    (.setTimes view ft ft nil)))

(deftest prunes-only-stale-download-cache-entries
  (let [dl-seen (atom #{})
        now-ms 1800000000000
        old-ms (- now-ms (* 35 86400000))
        new-ms (- now-ms (* 5 86400000))
        hex-of (fn [i] (str (md5sum (str "a" i)) (md5sum (str "b" i))))
        holds-dl?
        (fn [entries]
          (let [tmp (str (fs/create-temp-dir {:prefix "bazel-dl-gc"}))
                root (str tmp "/root")
                outside (str tmp "/outside")
                cas (bb/download-cache-dir root)
                contents (str root "/cache/repos/v1/contents")]
            (try
              (run! fs/create-dirs [cas contents outside])
              (spit (str outside "/keep") "keep")
              (let [made (vec
                          (map-indexed
                           (fn [i [kind ro?]]
                             (swap! dl-seen conj kind)
                             (case kind
                               (:stale :fresh)
                               (let [d (str cas "/sha256/" (hex-of i))
                                     f (str d "/file")
                                     ts (if (= kind :stale) old-ms new-ms)]
                                 (fs/create-dirs d)
                                 (spit f "payload")
                                 (set-times! f ts)
                                 (set-times! d ts)
                                 (when ro? (fs/set-posix-file-permissions d "r-xr-xr-x"))
                                 {:kind kind :path d})

                               :non-hex
                               (let [d (str cas "/sha256/not-a-digest-" i)]
                                 (fs/create-dirs d)
                                 (spit (str d "/file") "x")
                                 (set-times! (str d "/file") old-ms)
                                 (set-times! d old-ms)
                                 {:kind kind :path d})

                               :unknown-algo
                               (let [d (str cas "/md5/" (hex-of i))]
                                 (fs/create-dirs d)
                                 (spit (str d "/file") "x")
                                 (set-times! (str d "/file") old-ms)
                                 (set-times! d old-ms)
                                 {:kind kind :path d})

                               :symlink
                               (let [d (str cas "/sha256/" (hex-of (+ 1000 i)))]
                                 (fs/create-dirs (str cas "/sha256"))
                                 (fs/create-sym-link d outside)
                                 {:kind kind :path d})

                               :contents-sibling
                               (let [d (str contents "/entry-" i)]
                                 (fs/create-dirs d)
                                 (spit (str d "/file") "x")
                                 (set-times! (str d "/file") old-ms)
                                 (set-times! d old-ms)
                                 {:kind kind :path d})))
                           entries))
                    want-stale (set (map :path (filter #(= :stale (:kind %)) made)))
                    found (set (map :path (bb/stale-downloads root {:max-idle-days 30 :now-ms now-ms})))
                    res (bb/prune-downloads! root {:max-idle-days 30 :now-ms now-ms})]
                (and (= want-stale found)
                     (= (count want-stale) (:removed res))
                     (empty? (:errors res))
                     (every? #(not (fs/exists? % {:nofollow-links true})) want-stale)
                     (every? #(fs/exists? (:path %) {:nofollow-links true})
                             (remove #(= :stale (:kind %)) made))
                     (= "keep" (slurp (str outside "/keep")))))
              (finally
                (babashka.process/sh "chmod" "-R" "u+w" tmp)
                (fs/delete-tree tmp)))))
        r (tc/quick-check trials (prop/for-all [es gen-dl-layout] (holds-dl? es)) :seed seed)]
    (is (:pass? r) (pr-str {:seed seed :shrunk (:shrunk r)}))
    (when (:pass? r)
      (is (= (set dl-kinds) @dl-seen) (str "seed " seed)))))

(let [{:keys [fail error]} (run-tests)] (System/exit (if (pos? (+ fail error)) 1 0)))
