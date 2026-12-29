(ns spejare.paths
  (:require [babashka.fs :as fs]))

(def project
  (str (nth (iterate fs/parent (fs/canonicalize *file*)) 3)))

(defn monorepo
  [project]
  (let [root (some-> (fs/parent project) fs/parent)]
    (when (and root (fs/exists? (fs/path root "MODULE.bazel"))) (str root))))

(defn- in-monorepo [project path]
  (when-let [root (monorepo project)]
    (let [file (fs/path root path)]
      (when (fs/exists? file) (str file)))))

(defn gate
  [env project]
  (let [local-build (str (fs/path project "build" "spejare-gate"))]
    (or (not-empty (get env "SPEJARE_GATE_BIN"))
        (in-monorepo project "bazel-bin/projects/spejare/spejare_gate")
        (when (fs/exists? local-build) local-build)
        (some-> (fs/which "spejare-gate" {:paths (fs/split-paths (get env "PATH" ""))}) str)
        local-build)))

(defn moonshine
  [env project]
  (or (not-empty (get env "SPEJARE_MOONSHINE_BIN"))
      (in-monorepo project "projects/moonshine-mini/bin/moonshine-mini")
      "moonshine-mini"))
