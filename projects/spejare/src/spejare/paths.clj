(ns spejare.paths
  "Where the programs spejare runs are: an environment variable wins, then what
  the monorepo around this project holds, then a fallback."
  (:require [babashka.fs :as fs]))

(def project
  "This project's directory."
  (str (nth (iterate fs/parent (fs/canonicalize *file*)) 3)))

(defn monorepo
  "The Bazel workspace that holds PROJECT as projects/NAME, or nil."
  [project]
  (let [root (some-> (fs/parent project) fs/parent)]
    (when (and root (fs/exists? (fs/path root "MODULE.bazel"))) (str root))))

(defn- in-monorepo [project path]
  (when-let [root (monorepo project)]
    (let [file (fs/path root path)]
      (when (fs/exists? file) (str file)))))

(defn gate
  "The spejare-gate to run; the fallback is where zig build puts it."
  [env project]
  (or (not-empty (get env "SPEJARE_GATE_BIN"))
      (in-monorepo project "bazel-bin/projects/spejare/spejare_gate")
      (str (fs/path project "build" "spejare-gate"))))

(defn moonshine
  "The moonshine-mini to run; the fallback is a bare name, looked up on PATH."
  [env project]
  (or (not-empty (get env "SPEJARE_MOONSHINE_BIN"))
      (in-monorepo project "projects/moonshine-mini/bin/moonshine-mini")
      "moonshine-mini"))
