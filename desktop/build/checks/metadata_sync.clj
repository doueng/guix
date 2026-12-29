(ns checks.metadata-sync
  "lint step metadata-sync: #2861 Golden Principle ratchets preventing
  build/toolchain/library duplication and silent drift across Bazel, Zig, and Guix.
  Each failure message names the single canonical owner to use instead."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.set :as set]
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

(defn dendritic-feature-problems
  "Every non-helper file under modules/engstrand/features/*.scm must export its
  feature-familiar-<stem> constructor, and base OS files stay under their ratchets."
  [root all-files]
  (let [helpers #{"packages.scm" "shepherd.scm"}
        feature-probs
        (for [f (sort all-files)
              :when (and (str/starts-with? f "modules/engstrand/features/")
                         (str/ends-with? f ".scm"))
              :let [fname (str (fs/file-name f))]
              :when (not (helpers fname))
              :let [stem (subs fname 0 (- (count fname) 4))
                    ctor (str "feature-familiar-" stem)
                    txt (slurp-rel root f)]
              :when (and txt (not (str/includes? txt ctor)))]
          (str f ": dendritic feature file must export " ctor " so discover-features loads it"))
        asahi-lines (count (str/split-lines (or (slurp-rel root "modules/engstrand/system/asahi.scm") "")))
        builder-lines (count (str/split-lines (or (slurp-rel root "modules/engstrand/system/builder.scm") "")))]
    (cond-> (vec feature-probs)
      (> asahi-lines 310)
      (conj (str "modules/engstrand/system/asahi.scm: grew to " asahi-lines " lines (> 310 ratchet); place new features in modules/engstrand/features/<name>.scm"))
      (> builder-lines 330)
      (conj (str "modules/engstrand/system/builder.scm: grew to " builder-lines " lines (> 330 ratchet); place builder services in modules/engstrand/features/<name>.scm")))))

(defn control-plane-cutover-problems
  "Ratchets for varv -> utkik control-plane unification:
  1. Every project in desktop/configs/varv/policy.edn must exist in utkik/policy.edn.
  2. tern.mod.utkik must not depend on tern.mod.varv."
  [root]
  (let [vp (some-> (slurp-rel root "desktop/configs/varv/policy.edn") edn/read-string)
        up (some-> (slurp-rel root "desktop/configs/utkik/policy.edn") edn/read-string)
        missing (when (and vp up)
                  (sort (set/difference (set (keys (:projects vp)))
                                        (set (keys (:projects up))))))
        tern-utkik (slurp-rel root "projects/tern/src/clj/tern/mod/utkik.clj")]
    (cond-> []
      (seq missing)
      (conj (str "desktop/configs/utkik/policy.edn: missing :projects entries present in varv/policy.edn: "
                 (str/join ", " missing)))
      (and tern-utkik (str/includes? tern-utkik "tern.mod.varv/design-faces!"))
      (conj "projects/tern/src/clj/tern/mod/utkik.clj: must not call tern.mod.varv/design-faces!; use tern.design/design-faces! instead"))))

(defn malm-zig-wiring-problems
  "Every @import(\"malm_<name>\") (other than malm_rt) in a project with a
  build.zig must be exported by projects/malm/build.zig and wired in that
  project's build.zig + build.zig.zon."
  [root all-files]
  (when-let [malm-bz (slurp-rel root "projects/malm/build.zig")]
    (let [extract-list (fn [var-name]
                         (let [pat (re-pattern (str "(?s)" var-name "\\s*=\\s*\\[_\\]\\[\\]const u8\\{(.*?)\\};"))
                               blk (second (re-find pat malm-bz))]
                           (set (map second (re-seq #"\"([a-z0-9_]+)\"" (or blk ""))))))
          alg-mods (extract-list "alg_modules")
          ds-mods (extract-list "ds_modules")
          exported (set (map #(str "malm_" %) (set/union alg-mods ds-mods)))
          missing-ds (for [f (sort all-files)
                           :let [[_ stem] (re-matches #"^projects/malm/lib/ds/([a-z0-9_]+)\.zig$" f)]
                           :when (and stem (not (contains? ds-mods stem)))]
                       (str "projects/malm/build.zig: ds_modules missing " (pr-str stem) " for " f))
          missing-alg (for [f (sort all-files)
                            :let [[_ stem] (re-matches #"^projects/malm/lib/alg/([a-z0-9_]+)_malm\.zig$" f)]
                            :when (and stem (not (contains? alg-mods stem)))]
                        (str "projects/malm/build.zig: alg_modules missing " (pr-str stem) " for " f))
          projs (sort (distinct (keep #(second (re-matches #"^projects/([^/]+)/build\.zig$" %)) all-files)))
          proj-probs
          (mapcat
           (fn [p]
             (when-not (#{"malm" "virke"} p)
               (let [prefix-src (str "projects/" p "/src/")
                     prefix-nat (str "projects/" p "/native/")
                     imports (sort (distinct
                                    (for [f all-files
                                          :when (and (str/ends-with? f ".zig")
                                                     (or (str/starts-with? f prefix-src)
                                                         (str/starts-with? f prefix-nat)))
                                          :let [txt (slurp-rel root f)]
                                          :when txt
                                          [_ m] (re-seq #"@import\(\"(malm_[a-z0-9_]+)\"\)" txt)
                                          :when (not= m "malm_rt")]
                                      m)))]
                 (when (seq imports)
                   (let [bz (or (slurp-rel root (str "projects/" p "/build.zig")) "")
                         zon (or (slurp-rel root (str "projects/" p "/build.zig.zon")) "")]
                     (concat
                      (when-not (str/includes? zon "\"deps/malm\"")
                        [(str "projects/" p "/build.zig.zon: missing .malm = .{ .path = \"deps/malm\" } for " (str/join ", " imports))])
                      (for [m imports :when (not (contains? exported m))]
                        (str "projects/malm/build.zig: missing module " (pr-str m) " imported by projects/" p))
                      (for [m imports :when (not (str/includes? bz (str "\"" m "\"")))]
                        (str "projects/" p "/build.zig: missing import " (pr-str m)))))))))
           projs)]
      (vec (concat missing-ds missing-alg proj-probs)))))

(defn problems
  "All metadata-sync lint problems across ROOT and tracked ALL-FILES."
  [root all-files]
  (vec (concat (duplicate-zig-scm-problems all-files)
               (duplicate-sqlite-problems all-files)
               (duplicate-virke-helper-problems root all-files)
               (stale-external-virke-problems root all-files)
               (malm-rt-parity-problems root)
               (zig-version-parity-problems root)
               (segel-malm-verify-problems root)
               (dendritic-feature-problems root all-files)
               (control-plane-cutover-problems root)
               (malm-zig-wiring-problems root all-files))))
