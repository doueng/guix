#!/usr/bin/env snabb
(require '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.string :as str])

(def here (str (fs/parent (fs/absolutize *file*))))
(def repo (str (fs/normalize (fs/path here ".." ".." ".."))))
(def diff "diff --git a/x.clj b/x.clj
index 1111111..2222222 100644
--- a/x.clj
+++ b/x.clj
@@ -1,2 +1,2 @@
 (ns x)
-(def a 1)
+(def a 2)
")

(defn fail [msg] (binding [*out* *err*] (println "pierre-diff-ansi:" msg)) (System/exit 1))

(p/shell {:dir repo} "bazel" "test" "--config=fast" "//desktop/build/pierre-diff-ansi:pierre_diff_ansi_test")

(when-let [bin (some #(when (and % (fs/executable? %)) %)
                     [(System/getenv "PIERRE_DIFF_BIN")
                      (str here "/pierre-diff-ansi-native")
                      (str repo "/bazel-bin/desktop/build/pierre-diff-ansi/pierre_diff_ansi")])]
  (let [out (:out (p/shell {:dir here :in diff :out :string} bin "--width" "60"))
        plain (str/replace out #"\x1b\[[0-9;]*m" "")]
    (when-not (str/includes? plain "x.clj") (fail (str "no file header in " (pr-str plain))))
    (when-not (re-find #"(?m)^\+.*\(def a 2\)" plain) (fail (str "no added line in " (pr-str plain))))
    (when-not (re-find #"\x1b\[38;2;" out) (fail "no colour in the output"))))

(println "pierre-diff-ansi: native highlighted diff ok")
