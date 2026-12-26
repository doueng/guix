#!/usr/bin/env snabb
(require '[babashka.classpath :as classpath]
         '[babashka.fs :as fs]
         '[clojure.string :as str])

(def root (str (fs/normalize (fs/path (fs/parent (fs/real-path *file*)) ".." ".." ".."))))
(classpath/add-classpath (str root "/desktop/lib"))
(load-file (str root "/desktop/build/checks/metadata_sync.clj"))
(require '[dedup-scan :as scan])

(def tmp (str (fs/create-temp-dir {:prefix "dedup-scan-test"})))
(defn put! [rel s]
  (let [p (str tmp "/" rel)]
    (fs/create-dirs (fs/parent p))
    (spit p s)
    p))

(try
  ;; Plant synthetic duplicates across L0-L5 in a real temp repo
  (put! "projects/foo/BUILD.bazel" "zig_binary(name = \"foo\")\n")
  (put! "projects/foo/zig.scm" "(define zig 1)\n")
  (put! "projects/foo/src/foo/sqlite.clj" "(ns foo.sqlite)\n")
  (let [body (str/join "\n" (for [i (range 50)] (str "(defn helper-" i " [x] (+ x " i " 12345))")))]
    (put! "projects/a/src/a/clone.clj" (str "(ns a.clone)\n" body "\n"))
    (put! "projects/b/src/b/clone.clj" (str "(ns b.clone)\n" body "\n")))
  (put! "desktop/lib/obs/reader.clj" "(ns obs.reader)\n(def p \"obs.db\")\n")
  (put! "desktop/configs/varv/policy.edn" "{:projects {\"a\" {} \"b\" {}}}\n")
  (put! "desktop/configs/utkik/policy.edn" "{:projects {\"a\" {}}}\n")
  (put! "modules/engstrand/features/second-brain.scm" "(define-module (engstrand features second-brain))\n")
  (put! "modules/engstrand/system/second-brain.scm" "(define-module (engstrand system second-brain))\n")

  (let [{:keys [counts findings]} (scan/scan-repo tmp)
        sigs (set (map :signature findings))]
    (assert (pos? (:L0 counts)) (str "L0 should catch missing snabb_only_test: " counts))
    (assert (pos? (:L1 counts)) (str "L1 should catch metadata-sync drift: " counts))
    (assert (pos? (:L2 counts)) (str "L2 should catch cloned clj files: " counts))
    (assert (pos? (:L3 counts)) (str "L3 should catch obs.db ref: " counts))
    (assert (pos? (:L4 counts)) (str "L4 should catch router-enabled & project drift: " counts))
    (assert (contains? sigs "dedup:L5:split-feature-second-brain") (str "L5 should catch split feature: " sigs))
    (let [argv (scan/finding->utkik-argv "/bin/utkik" (first findings))]
      (assert (= ["--source" "dedup" "--inferred"] (subvec argv 2 5)) (str "utkik argv shape: " argv))))

  ;; Smoke test against the live repo
  (let [{:keys [counts findings]} (scan/scan-repo root)]
    (assert (map? counts))
    (assert (every? #(and (:layer %) (:signature %) (:brief %) (:ratchet %)) findings)))

  (println "ok   dedup-scan synthetic L0-L5 + live repo invariants")
  (finally
    (fs/delete-tree tmp)))
