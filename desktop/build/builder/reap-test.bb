#!/usr/bin/env snabb
(ns builder.reap-test
  "What Workers leave on guix-builder goes once it is idle, and nothing in use,
  recent or outside the named places ever does. The real builder-reap and the real
  prune script of builder-run work on scratch trees; the model is the case itself.

  PBT_SEED replays a failure, PBT_TRIALS=800 is the soak."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest is run-tests]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

(def ^:private bin (str (fs/path (fs/parent (fs/real-path *file*)) "../../bin")))
(load-file (str bin "/builder-run"))

(def ^:private seed (or (some-> (System/getenv "PBT_SEED") parse-long) (System/currentTimeMillis)))
(def ^:private trials (or (some-> (System/getenv "PBT_TRIALS") parse-long) 40))

(defn- check
  "Run PROP; each label of REACH must come up in some case, by LABELS of the case."
  [name g labels reach holds?]
  (let [seen (atom #{})
        r (tc/quick-check trials (prop/for-all [c g] (swap! seen into (labels c)) (holds? c)) :seed seed)]
    (is (:pass? r) (str name " PBT_SEED=" seed " " (pr-str (:shrunk r) (:result r))))
    (is (empty? (remove @seen reach)) (str name " PBT_SEED=" seed " never reached " (vec (remove @seen reach))))))

(defn- ctime [f] (str/trim (:out (p/shell {:out :string} "stat" "-c" "%.9Z" (str f)))))

(defn- cutoff!
  "A time no file made so far is newer than, and every later one is."
  [tmp]
  (let [mark (str tmp "/mark")
        t (do (spit mark "") (ctime mark))]
    (loop [] (spit mark "x") (when (= t (ctime mark)) (recur)))
    t))

(defn- with-tmp [f]
  (let [tmp (str (fs/real-path (fs/create-temp-dir {:prefix "builder-reap-test"})))]
    (try (f tmp) (finally (fs/delete-tree tmp {:force true})))))

(def ^:private home "/home/engstrand")
(def ^:private scratch "/var/lib/prebuild/builder-run")

(def ^:private places
  (concat (for [n ["t8" "t88" "w450" "t821-reach-14123" "t9.old"]] [home n true])
          (for [n ["work" "t" "tmp" "t8x" ".cache" "guix"]] [home n false])
          (for [n ["cache" "zig-global" "run-1-2" "proto w1"]] [scratch n true])
          (for [n ["t8" "utkik-agy-test123" "zig-cache"]] ["/tmp" n true])
          [["/tmp" ".X11-unix" false] ["/var/lib/prebuild" "t8" false]]))

(def ^:private gen-entry
  (gen/hash-map :type (gen/frequency [[6 (gen/return :dir)] [1 (gen/elements [:file :link])]])
                :fresh? (gen/frequency [[2 (gen/return false)] [1 (gen/return true)]])
                :depth (gen/choose 0 4)
                :use (gen/frequency [[3 (gen/return nil)] [2 (gen/elements [:cwd :fd :arg])]])))

(def ^:private gen-tree
  (gen/let [picked (gen/vector (gen/frequency [[2 (gen/return true)] [1 (gen/return false)]]) (count places))
            entries (gen/vector gen-entry (count places))]
    (vec (for [[[dir name ours?] in? e] (map vector places picked entries) :when in?]
           (assoc e :dir dir :name name :ours? ours?)))))

(defn- goes? [{:keys [dir ours? type fresh? use]}]
  (and ours? (if (= :dir type) (not (or fresh? use)) (= "/tmp" dir))))

(defn- entry-path [tmp {:keys [dir name]}] (str tmp dir "/" name))
(defn- deep [tmp e] (str (entry-path tmp e) (str/join (repeat (:depth e) "/d"))))

(defn- make! [tmp e]
  (fs/create-dirs (str tmp (:dir e)))
  (case (:type e)
    :file (spit (entry-path tmp e) "")
    :link (fs/create-sym-link (entry-path tmp e) (str tmp "/keep"))
    :dir (do (fs/create-dirs (deep tmp e))
             (spit (str (deep tmp e) "/f") "")
             (fs/create-sym-link (str (deep tmp e) "/out") (str tmp "/keep")))))

(defn- hold!
  "A process that uses E in its own way until its stdin closes."
  [tmp {:keys [use] :as e}]
  (let [proc (p/process (cond-> {:out :stream :err :inherit :dir (if (= :cwd use) (deep tmp e) "/")}
                          (= :fd use) (assoc :extra-env {"F" (str (deep tmp e) "/f")}))
                        "sh" "-c" (str (when (= :fd use) "exec 9<\"$F\"; ") "echo ready; read x")
                        "sh" (if (= :arg use) (str "--out=" (deep tmp e)) "-"))]
    (.readLine (io/reader (:out proc)))
    proc))

(defn- reap-agrees? [entries]
  (with-tmp
    (fn [tmp]
      (fs/create-dirs (str tmp "/keep"))
      (spit (str tmp "/keep/f") "")
      (run! #(make! tmp %) entries)
      (let [t (cutoff! tmp)
            dirs (filter #(= :dir (:type %)) entries)
            _ (doseq [e dirs :when (:fresh? e)] (spit (str (deep tmp e) "/f") "new"))
            procs (mapv #(hold! tmp %) (filter :use dirs))
            reap #(apply p/shell {:out :string :err :string :continue true} (str bin "/builder-reap") "--root" tmp "--before" t %&)
            left #(set (for [e entries :when (fs/exists? (entry-path tmp e) {:nofollow-links true})] (entry-path tmp e)))]
        (try
          (let [all (left)
                dry (reap "--dry-run")
                after-dry (left)
                r (reap)]
            (and (zero? (:exit dry)) (= all after-dry)
                 (zero? (:exit r))
                 (= (left) (set (map #(entry-path tmp %) (remove goes? entries))))
                 (fs/exists? (str tmp "/keep/f"))))
          (finally (run! p/destroy-tree procs)))))))

(defn- tree-labels [entries]
  (set (for [{:keys [ours? type fresh? use depth] :as e} entries :when (and ours? (= :dir type))]
         (cond (goes? e) (if (= "/tmp" (:dir e)) :deleted-in-tmp :deleted)
               (and fresh? (nil? use) (> depth 1)) :only-a-deep-change
               (not fresh?) use))))

(deftest only-idle-worker-dirs-go
  (check "reap" gen-tree tree-labels [:deleted :deleted-in-tmp :only-a-deep-change :cwd :fd :arg] reap-agrees?))

(def ^:private gen-aged
  (gen/hash-map :hours (gen/elements [0 11 12 13 47 48 49 72])
                :entries (gen/fmap (fn [es] (mapv #(assoc % :fresh? false :use nil) es)) gen-tree)))

(defn- old-enough? [hours {:keys [dir]}] (>= hours (if (= "/tmp" dir) 12 48)))

(defn- age-labels [{:keys [hours entries]}]
  (set (for [e entries :when (goes? e)] [(:dir e) (old-enough? hours e)])))

(defn- age-agrees? [{:keys [hours entries]}]
  (with-tmp
    (fn [tmp]
      (fs/create-dirs (str tmp "/keep"))
      (run! #(make! tmp %) entries)
      (let [made (inc (long (parse-double (cutoff! tmp))))
            r (p/shell {:out :string :err :string :continue true}
                       (str bin "/builder-reap") "--root" tmp "--now" (str (+ made (* 3600 hours))))]
        (and (zero? (:exit r))
             (every? (fn [e] (= (not (and (goes? e) (old-enough? hours e)))
                                (fs/exists? (entry-path tmp e) {:nofollow-links true})))
                     entries))))))

(deftest each-place-keeps-its-own-hours
  (check "age" gen-aged age-labels (for [d [home scratch "/tmp"] old? [true false]] [d old?]) age-agrees?))

(def ^:private gen-runs
  (gen/vector (gen/hash-map :dir (gen/elements [:old :new nil]) :cgroup (gen/elements [:live :empty nil])) 0 12))

(defn- run-labels [runs] (set (map (juxt :dir :cgroup) runs)))

(defn- prune-agrees? [runs]
  (with-tmp
    (fn [tmp]
      (let [root (str tmp "/root") cg (str tmp "/cg")
            runs (map-indexed #(assoc %2 :id (str "17" %1 "-4")) runs)
            run-dir #(str root "/run-" (:id %))
            group #(str cg "/builder-run-" (:id %))
            make-dirs! (fn [age] (doseq [r runs :when (= age (:dir r))] (fs/create-dirs (str (run-dir r) "/home"))))]
        (run! fs/create-dirs [root cg (str root "/cache") (str cg "/other")])
        (make-dirs! :old)
        (doseq [r runs :when (:cgroup r)]
          (fs/create-dirs (group r))
          (when (= :live (:cgroup r)) (spit (str (group r) "/cgroup.procs") "42\n")))
        (let [t (cutoff! tmp)]
          (make-dirs! :new)
          (p/shell {:in (str "set -u\n" (builder-run/prune-script root cg (str "@" t)) ":\n")} "bash" "-s"))
        (and (every? fs/exists? [(str root "/cache") (str cg "/other")])
             (every? (fn [{:keys [dir cgroup] :as r}]
                       (let [dir-stays? (or (= :new dir) (and (= :old dir) (= :live cgroup)))]
                         (and (= dir-stays? (fs/exists? (run-dir r)))
                              (= (or (= :live cgroup) (and (= :empty cgroup) dir-stays?)) (fs/exists? (group r))))))
                     runs))))))

(deftest only-dead-runs-are-pruned
  (check "prune" gen-runs run-labels
         (for [d [:old :new nil] c [:live :empty nil] :when (or d c)] [d c])
         prune-agrees?))

(deftest download-cache-rule-prunes-only-old-hex-entries-while-cache-is-active
  (with-tmp
    (fn [tmp]
      (let [cas (str tmp "/var/lib/prebuild/.cache/bazel/_bazel_prebuild/cache/repos/v1/content_addressable/sha256")
            contents (str tmp "/var/lib/prebuild/.cache/bazel/_bazel_prebuild/cache/repos/v1/contents")
            old-hex (apply str (repeat 64 "a"))
            fresh-hex (apply str (repeat 64 "b"))
            bad-name "not-hex"]
        (run! fs/create-dirs [(str cas "/" old-hex) (str cas "/" bad-name) contents])
        (spit (str cas "/" old-hex "/file") "old")
        (spit (str cas "/" bad-name "/file") "bad")
        (let [t (cutoff! tmp)
              made (inc (long (parse-double t)))]
          ;; Keep cache/ active via contents/ and a fresh sha256 entry so the 24h cache rule leaves cache/ alone.
          (fs/create-dirs (str cas "/" fresh-hex))
          (spit (str cas "/" fresh-hex "/file") "fresh")
          (spit (str contents "/active") "now")
          ;; Hold contents/ open so cache/ is in-use while testing the 30-day (720h) boundary on old-hex.
          (let [holder (p/process {:out :stream :err :inherit :dir contents}
                                  "sh" "-c" "echo ready; read x")]
            (.readLine (io/reader (:out holder)))
            (try
              (let [r29 (p/shell {:out :string :err :string :continue true}
                                 (str bin "/builder-reap") "--root" tmp "--now" (str (+ made (* 3600 24 29))))]
                (is (zero? (:exit r29)) (:err r29))
                (is (fs/exists? (str cas "/" old-hex)) "kept at 29 days"))
              (let [r31 (p/shell {:out :string :err :string :continue true}
                                 (str bin "/builder-reap") "--root" tmp "--before" t)]
                (is (zero? (:exit r31)) (:err r31))
                (is (not (fs/exists? (str cas "/" old-hex))) "old hex entry pruned")
                (is (fs/exists? (str cas "/" fresh-hex)) "fresh hex entry kept")
                (is (fs/exists? (str cas "/" bad-name)) "non-hex dir kept")
                (is (fs/exists? (str contents "/active")) "contents sibling kept"))
              ;; Also verify --now at 31 days prunes fresh-hex (which was created right after made).
              (let [r-now31 (p/shell {:out :string :err :string :continue true}
                                     (str bin "/builder-reap") "--root" tmp "--now" (str (+ made (* 3600 24 31))))]
                (is (zero? (:exit r-now31)) (:err r-now31))
                (is (not (fs/exists? (str cas "/" fresh-hex))) "pruned at 31 days")
                (is (fs/exists? (str cas "/" bad-name)) "non-hex dir still kept"))
              (finally (p/destroy-tree holder)))))))))

(when (= *file* (System/getProperty "babashka.file"))
  (let [{:keys [fail error]} (run-tests 'builder.reap-test)]
    (System/exit (if (zero? (+ fail error)) 0 1))))
