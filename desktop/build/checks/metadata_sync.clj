(ns checks.metadata-sync
  "lint step metadata-sync: #2861 Golden Principle ratchets preventing
  build/toolchain/library duplication and silent drift across Bazel, Zig, and Guix.
  Each failure message names the single canonical owner to use instead."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]))

(defn- slurp-rel [root rel]
  (let [p (str root "/" rel)]
    (when (fs/regular-file? p) (slurp p))))

(defn duplicate-zig-scm-problems
  "Only projects/snabb/zig.scm may define the Guix Zig 0.17 package."
  [all-files]
  (for [f (sort all-files)
        :when (and (re-find #"^projects/[^/]+/zig\.scm$" f)
                   (not= f "projects/snabb/zig.scm"))]
    (str f ": duplicate zig.scm; load projects/snabb/zig.scm via %snabb-dir instead")))

(defn duplicate-sqlite-problems
  "Only desktop/lib/sqlite.clj may vendor babashka.sqlite."
  [all-files]
  (for [f (sort all-files)
        :when (re-find #"^projects/[^/]+/src/.+/sqlite\.clj$" f)]
    (str f ": duplicate babashka.sqlite vendoring; depend on desktop/lib/sqlite.clj (//desktop/lib:sqlite) and require [sqlite :as sq]")))

(defn duplicate-virke-helper-problems
  "Package recipes under modules/engstrand/packages/ must reuse virke-source / add-virke-phase."
  [root all-files]
  (for [f (sort all-files)
        :when (and (str/starts-with? f "modules/engstrand/packages/")
                   (str/ends-with? f ".scm")
                   (not= f "modules/engstrand/packages/zig-helpers.scm"))
        :let [txt (slurp-rel root f)]
        :when (and txt (str/includes? txt "keep-virke-file?"))]
    (str f ": duplicate keep-virke-file? boilerplate; use virke-source / add-virke-phase from (engstrand packages zig-helpers)")))

(defn stale-external-virke-problems
  "No build.zig.zon or guix.scm may pin an external github.com/doueng/virke commit."
  [root all-files]
  (for [f (sort all-files)
        :when (and (or (str/ends-with? f "/build.zig.zon")
                       (str/ends-with? f "/guix.scm"))
                   (not (str/starts-with? f "projects/virke/")))
        :let [txt (slurp-rel root f)]
        :when (and txt (str/includes? txt "github.com/doueng/virke"))]
    (str f ": stale external github.com/doueng/virke pin; use in-repo deps/virke instead")))

(defn malm-rt-parity-problems
  "Keep utkik's standalone zig/malm_rt.zig byte-identical to projects/virke/src/malm_rt.zig."
  [root]
  (let [canonical (slurp-rel root "projects/virke/src/malm_rt.zig")
        copy (slurp-rel root "projects/utkik/zig/malm_rt.zig")]
    (when (and canonical copy (not= canonical copy))
      ["projects/utkik/zig/malm_rt.zig: drifted from canonical projects/virke/src/malm_rt.zig; sync them"])))

(defn zig-version-parity-problems
  "MODULE.bazel zig_version must match pins.lock's zig version."
  [root]
  (let [pins (slurp-rel root "pins.lock")
        mod (slurp-rel root "MODULE.bazel")
        pin-ver (second (re-find #"(?s)\(zig\s.*?\(version\s+\"([^\"]+)\"\)" (or pins "")))
        mod-vers (distinct (map second (re-seq #"zig_version\s*=\s*\"([^\"]+)\"" (or mod ""))))]
    (for [mv mod-vers
          :when (and pin-ver (not= mv pin-ver))]
      (str "MODULE.bazel: zig_version " (pr-str mv) " differs from pins.lock zig " (pr-str pin-ver) "; keep them in sync"))))

(defn segel-malm-verify-problems
  "Every path in projects/segel/build.zig verified_malm_modules must have a manifest in specs/malm/."
  [root]
  (let [bz (slurp-rel root "projects/segel/build.zig")
        block (second (re-find #"(?s)verified_malm_modules\s*=\s*\[_\]\[\]const u8\{(.*?)\};" (or bz "")))
        mods (map second (re-seq #"\"(src/[^\"]+\.malm)\"" (or block "")))]
    (for [m mods
          :let [rel (str/replace m #"^src/" "")
                spec (str "projects/segel/specs/malm/" (str/replace rel #"\.malm$" ".edn"))]
          :when (not (fs/regular-file? (str root "/" spec)))]
      (str "projects/segel/build.zig: verified_malm_modules lists " m " but " spec " does not exist"))))

(defn problems
  "All metadata-sync lint problems across ROOT and tracked ALL-FILES."
  [root all-files]
  (vec (concat (duplicate-zig-scm-problems all-files)
               (duplicate-sqlite-problems all-files)
               (duplicate-virke-helper-problems root all-files)
               (stale-external-virke-problems root all-files)
               (malm-rt-parity-problems root)
               (zig-version-parity-problems root)
               (segel-malm-verify-problems root))))
