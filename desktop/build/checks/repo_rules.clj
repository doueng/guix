(ns checks.repo-rules
  "lint step repo-rules: structural repo conventions encoded as lints instead of prose.
  - docs/: user docs must be HTML (markdown stays in READMEs, skills, and code docs)
  - desktop/configs/: mutable user configs only (no build-time assets)"
  (:require [clojure.string :as str]))

(def ^:private build-asset-ext-re
  #"(?i)\.(?:woff2?|ttf|otf|wasm|o|a|so|dylib|jar|class|pyc|zip|tar|gz|zst|map)$")

(def ^:private build-asset-dir-re
  #"(?:^|/)(?:dist|build|target|vendor)/")

(defn docs-format-problems
  "Reject markdown files under docs/."
  [files]
  (for [f (sort files)
        :when (and (str/starts-with? f "docs/")
                   (re-find #"(?i)\.(?:md|markdown)$" f))]
    (str f ": user docs in docs/ must be HTML (indexed in docs/index.html; use the explain skill for explainers); "
         "keep READMEs, skills, and code docs as markdown outside docs/")))

(defn config-asset-problems
  "Reject build-time assets under desktop/configs/."
  [files]
  (for [f (sort files)
        :when (and (str/starts-with? f "desktop/configs/")
                   (or (re-find build-asset-ext-re f)
                       (re-find build-asset-dir-re f)))]
    (str f ": build-time asset in desktop/configs/; desktop/configs/ holds mutable user configs only "
         "(put build-time assets under desktop/build/ or modules/)")))

(defn problems
  "All repo-rules lint problems for tracked file paths FILES."
  [files]
  (vec (concat (docs-format-problems files)
               (config-asset-problems files))))
