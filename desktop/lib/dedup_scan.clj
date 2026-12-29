(ns dedup-scan
  "Deterministic L0-L5 duplicate-mechanism scanner (#2861 Harness Engineering GC).
  Discovers parallel codepaths, build drift, library clones, dual state stores,
  and split OS feature ownership, emitting signature-keyed findings ready for
  `utkik ingest --source dedup --inferred`."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.set :as set]
            [clojure.string :as str]))

(defn- slurp-rel [root rel]
  (let [p (str root "/" rel)]
    (when (fs/regular-file? p) (slurp p))))

(defn- list-files [root]
  (->> (fs/glob root "**" {:follow-links false})
       (filter fs/regular-file?)
       (map #(str (fs/relativize root %)))
       (remove #(re-find #"(?:^|/)(?:\.git|\.jj|\.jj-workspaces|\.zig-cache|zig-out|bazel-[^/]+|node_modules|target)/" %))
       sort
       vec))

(defn- make-finding
  [{:keys [layer slug severity title files evidence ratchet]}]
  {:layer layer
   :signature (str "dedup:" (name layer) ":" slug)
   :severity (or severity :medium)
   :title title
   :files (vec (sort (distinct files)))
   :evidence evidence
   :ratchet ratchet
   :brief (str "Remove duplicate mechanism (" (name layer) "): " title "\n\n"
               "Evidence: " evidence "\n"
               "Files: " (str/join ", " (sort (distinct files))) "\n\n"
               "Contract (#2861):\n"
               "1. Collapse ONE duplicate mechanism in one jj change; delete the old path (no compat shims).\n"
               "2. Add or tighten the structural ratchet in the same change: " ratchet "\n"
               "3. Verify with `desktop/bin/monorepo-check` and `make lint`.")})

(defn scan-l0
  "L0: Linters & hygiene duplication or missing lint opt-ins."
  [root all-files]
  (let [builds (filter #(re-find #"^projects/[^/]+/BUILD\.bazel$" %) all-files)
        missing-snabb (for [b builds
                            :let [proj (second (re-find #"^projects/([^/]+)/BUILD\.bazel$" b))
                                  txt (slurp-rel root b)]
                            :when (and txt
                                       (not= proj "moonshine-mini")
                                       (not (str/includes? txt "snabb_only_test")))]
                        b)
        has-varv-hygiene? (some #{"projects/varv/test/test_hygiene.bb"} all-files)]
    (cond-> []
      has-varv-hygiene?
      (conj (make-finding
             {:layer :L0 :slug "test-hygiene" :severity :low
              :title "Collapse projects/varv/test/test_hygiene.bb into shared //tools/lint test_hygiene rule"
              :files ["projects/varv/test/test_hygiene.bb" "desktop/build/checks/test_hygiene.clj"]
              :evidence "varv maintains a separate test_hygiene.bb alongside desktop/build/checks/test_hygiene.clj"
              :ratchet "Promote test_hygiene into //tools/lint:defs.bzl and ban project-local test_hygiene.bb scripts."}))
      (seq missing-snabb)
      (conj (make-finding
             {:layer :L0 :slug "snabb-only-coverage" :severity :low
              :title (str "Add snabb_only_test() to " (count missing-snabb) " project BUILD.bazel files")
              :files missing-snabb
              :evidence (str (count missing-snabb) " projects lack snabb_only_test() in BUILD.bazel")
              :ratchet "Assert every non-Python projects/*/BUILD.bazel calls snabb_only_test() in metadata-sync."})))))

(defn scan-l1
  "L1: Build metadata drift, redundant built.clj wrappers, and overlapping checks.edn rules."
  [root all-files]
  (let [meta-probs (when-let [f (requiring-resolve 'checks.metadata-sync/problems)]
                     (f root all-files))
        built-cljs (for [f all-files
                         :when (re-find #"^desktop/build/[^/]+/built\.clj$" f)
                         :let [dir (str (fs/parent f))]
                         :when (some #{(str dir "/BUILD.bazel")} all-files)]
                     f)]
    (cond-> []
      (seq meta-probs)
      (conj (make-finding
             {:layer :L1 :slug "metadata-sync" :severity :high
              :title "Fix build/package metadata drift reported by metadata-sync"
              :files ["MODULE.bazel" "pins.lock"]
              :evidence (str/join "; " (take 5 meta-probs))
              :ratchet "metadata-sync lint step in desktop/build/checks/lint.bb."}))
      (seq built-cljs)
      (conj (make-finding
             {:layer :L1 :slug "desktop-built-clj" :severity :low
              :title (str "Replace " (count built-cljs) " desktop/build/*/built.clj wrappers with Bazel targets")
              :files built-cljs
              :evidence (str "Directories with BUILD.bazel also keep built.clj: " (str/join ", " built-cljs))
              :ratchet "Forbid desktop/build/*/built.clj when BUILD.bazel exists in metadata-sync."})))))

(defn- normalize-clj-lines [txt]
  (->> (str/split-lines (or txt ""))
       (map str/trim)
       (remove #(or (str/blank? %) (str/starts-with? % ";") (< (count %) 16)))
       set))

(defn scan-l2
  "L2: Cloned Clojure source files (>=50% overlap, >=40 non-trivial lines) and duplicate IPC helpers."
  [root all-files]
  (let [clj-files (filter #(or (re-find #"^projects/[^/]+/src/.+\.clj$" %)
                               (re-find #"^desktop/lib/.+\.clj$" %))
                          all-files)
        line-sets (into {} (for [f clj-files
                                 :let [ls (normalize-clj-lines (slurp-rel root f))]
                                 :when (>= (count ls) 40)]
                             [f ls]))
        fs-vec (vec (sort (keys line-sets)))
        ;; Inverted index line -> [file-idx ...] avoids O(F^2 * L) all-pairs set intersections.
        inv (reduce-kv (fn [m idx f]
                         (reduce (fn [acc ln] (assoc acc ln (conj (get acc ln []) idx)))
                                 m
                                 (get line-sets f)))
                       {}
                       fs-vec)
        pair-counts (reduce-kv (fn [counts _ fids]
                                 (let [k (count fids)]
                                   (if (< k 2)
                                     counts
                                     (loop [p 0 counts counts]
                                       (if (>= p (dec k))
                                         counts
                                         (let [fi (nth fids p)
                                               counts (loop [q (inc p) counts counts]
                                                        (if (>= q k)
                                                          counts
                                                          (let [fj (nth fids q)
                                                                key (+ (* fi 65536) fj)]
                                                            (recur (inc q) (assoc counts key (inc (get counts key 0)))))))]
                                           (recur (inc p) counts)))))))
                               {}
                               inv)
        clones (for [[pair-key shared] (sort-by key pair-counts)
                     :when (>= shared 40)
                     :let [i (quot pair-key 65536)
                           j (rem pair-key 65536)
                           a (nth fs-vec i)
                           b (nth fs-vec j)
                           denom (min (count (get line-sets a)) (count (get line-sets b)))
                           ratio (if (pos? denom) (/ (double shared) denom) 0.0)]
                     :when (>= ratio 0.50)]
                 [a b shared ratio])
        ipc-files (for [f clj-files
                        :when (not (#{"desktop/lib/segel_ipc.clj" "desktop/lib/dedup_scan.clj" "projects/varv/src/varv/kaj.clj"} f))
                        :let [txt (slurp-rel root f)]
                        :when (and txt (str/includes? txt "UnixDomainSocketAddress"))]
                    f)]
    (vec
     (concat
      (for [[a b shared ratio] clones]
        (make-finding
         {:layer :L2
          :slug (str "clone-" (str/replace (str a "--" b) #"[^a-zA-Z0-9]+" "-"))
          :severity :medium
          :title (str "Collapse cloned Clojure modules " a " and " b)
          :files [a b]
          :evidence (format "%d shared non-trivial lines (%.0f%% overlap)" shared (* 100.0 ratio))
          :ratchet "Extract shared library into desktop/lib/ (//desktop/lib:...) and keep L2 clone-guard clean."}))
      (when (seq ipc-files)
        [(make-finding
          {:layer :L2 :slug "unix-socket-ipc" :severity :low
           :title (str "Unify " (count ipc-files) " ad-hoc Unix-socket IPC clients with desktop/lib/segel_ipc.clj")
           :files ipc-files
           :evidence (str "Ad-hoc UnixDomainSocketAddress clients outside canonical libs: " (str/join ", " ipc-files))
           :ratchet "Restrict UnixDomainSocketAddress usage to canonical IPC libraries."})])))))

(defn scan-l3
  "L3: Dual obs.db vs virke.facts references."
  [root all-files]
  (let [obs-db-files (for [f all-files
                           :when (or (str/starts-with? f "desktop/bin/")
                                     (str/starts-with? f "desktop/lib/")
                                     (str/starts-with? f "desktop/build/obs-sampler/src/")
                                     (= f "modules/engstrand/features/obs.scm"))
                           :when (not (str/ends-with? f "dedup_scan.clj"))
                           :let [txt (slurp-rel root f)]
                           :when (and txt (str/includes? txt "obs.db"))]
                       f)]
    (if (seq obs-db-files)
      [(make-finding
        {:layer :L3 :slug "obs-db-split" :severity :medium
         :title (str "Retire remaining obs.db dual-store references (" (count obs-db-files) " files)")
         :files obs-db-files
         :evidence (str "obs.db still referenced by: " (str/join ", " obs-db-files))
         :ratchet "Forbid new obs.db references once all obs readers run on virke.facts."})]
      [])))

(defn scan-l4
  "L4: Dual varv Router/Inbox vs utkik control plane."
  [root all-files]
  (let [varv-pol (some-> (slurp-rel root "desktop/configs/varv/policy.edn") edn/read-string)
        utkik-pol (some-> (slurp-rel root "desktop/configs/utkik/policy.edn") edn/read-string)
        router-on? (and varv-pol (not (false? (:router-enabled varv-pol))))
        varv-projs (set (keys (:projects varv-pol)))
        utkik-projs (set (keys (:projects utkik-pol)))
        missing-in-utkik (sort (set/difference varv-projs utkik-projs))
        sim-intake (slurp-rel root "desktop/lib/sim/intake.clj")
        sim-to-varv? (and sim-intake (str/includes? sim-intake ":say!"))
        tern-utkik (slurp-rel root "projects/tern/src/clj/tern/mod/utkik.clj")
        tern-coupled? (and tern-utkik (str/includes? tern-utkik "tern.mod.varv/design-faces!"))]
    (cond-> []
      router-on?
      (conj (make-finding
             {:layer :L4 :slug "varv-router-enabled" :severity :medium
              :title "Complete varv Router -> utkik cutover (:router-enabled false)"
              :files ["desktop/configs/varv/policy.edn" "desktop/configs/utkik/policy.edn"]
              :evidence "desktop/configs/varv/policy.edn does not set :router-enabled false"
              :ratchet "Assert :router-enabled false in varv/policy.edn once notifications and intake move to utkik."}))
      (and (seq varv-projs) (seq utkik-projs) (seq missing-in-utkik))
      (conj (make-finding
             {:layer :L4 :slug "policy-projects-drift" :severity :medium
              :title (str "Unify duplicated :projects registry (" (count missing-in-utkik) " missing in utkik/policy.edn)")
              :files ["desktop/configs/varv/policy.edn" "desktop/configs/utkik/policy.edn"]
              :evidence (str "Projects in varv/policy.edn missing from utkik/policy.edn: " (str/join ", " (take 8 missing-in-utkik)))
              :ratchet "Load shared desktop/configs/projects.edn from both varv and utkik."}))
      sim-to-varv?
      (conj (make-finding
             {:layer :L4 :slug "sim-intake-varv" :severity :low
              :title "Repoint desktop/lib/sim/intake.clj from varv :say! to utkik ingest"
              :files ["desktop/lib/sim/intake.clj"]
              :evidence "sim/intake.clj still sends :say! to varv Router"
              :ratchet "Ban :say! intake outside varv's own tests."}))
      tern-coupled?
      (conj (make-finding
             {:layer :L4 :slug "tern-utkik-varv-coupling" :severity :low
              :title "Decouple tern.mod.utkik from tern.mod.varv/design-faces!"
              :files ["projects/tern/src/clj/tern/mod/utkik.clj" "projects/tern/src/clj/tern/mod/varv.clj"]
              :evidence "tern.mod.utkik calls tern.mod.varv/design-faces!"
              :ratchet "Move shared design-faces! into tern.ui/faces and ban tern.mod.utkik -> tern.mod.varv imports."})))))

(defn scan-l5
  "L5: Split feature ownership under modules/engstrand/ (dendritic invariant)."
  [root all-files]
  (let [stem (fn [f] (second (re-find #"/([^/]+)\.scm$" f)))
        by-dir (fn [prefix]
                 (into {} (for [f all-files
                                :when (and (str/starts-with? f prefix) (str/ends-with? f ".scm"))]
                            [(stem f) f])))
        feat (by-dir "modules/engstrand/features/")
        sys (by-dir "modules/engstrand/system/")
        asahi (by-dir "modules/engstrand/asahi/")
        svc (by-dir "modules/engstrand/services/")
        all-names (sort (distinct (concat (keys feat) (keys sys) (keys asahi) (keys svc))))
        splits (for [n all-names
                     :let [hits (keep #(get % n) [feat sys asahi svc])]
                     :when (> (count hits) 1)]
                 [n hits])
        asahi-lines (count (str/split-lines (or (slurp-rel root "modules/engstrand/system/asahi.scm") "")))
        builder-lines (count (str/split-lines (or (slurp-rel root "modules/engstrand/system/builder.scm") "")))]
    (cond-> (vec (for [[n hits] splits]
                   (make-finding
                    {:layer :L5 :slug (str "split-feature-" n) :severity :low
                     :title (str "Consolidate split Guix feature '" n "' into one dendritic file")
                     :files hits
                     :evidence (str "Feature '" n "' is split across " (count hits) " directories: " (str/join ", " hits))
                     :ratchet "Keep each cross-cutting feature in one modules/engstrand/features/<name>.scm file."})))
      (> asahi-lines 250)
      (conj (make-finding
             {:layer :L5 :slug "asahi-monolith" :severity :low
              :title (str "Extract features out of modules/engstrand/system/asahi.scm (" asahi-lines " lines)")
              :files ["modules/engstrand/system/asahi.scm"]
              :evidence (str "asahi.scm is " asahi-lines " lines (> 250 target)")
              :ratchet "Ratchet max line count of system/asahi.scm after extracting dendritic features."}))
      (> builder-lines 240)
      (conj (make-finding
             {:layer :L5 :slug "builder-monolith" :severity :low
              :title (str "Extract features out of modules/engstrand/system/builder.scm (" builder-lines " lines)")
              :files ["modules/engstrand/system/builder.scm"]
              :evidence (str "builder.scm is " builder-lines " lines (> 240 target)")
              :ratchet "Ratchet max line count of system/builder.scm after extracting dendritic features."})))))

(def layer-scanners
  {:L0 scan-l0
   :L1 scan-l1
   :L2 scan-l2
   :L3 scan-l3
   :L4 scan-l4
   :L5 scan-l5})

(defn scan-repo
  "Scan ROOT across LAYERS (default [:L0 :L1 :L2 :L3 :L4 :L5]) and return
  {:root :counts :findings}."
  ([root] (scan-repo root {}))
  ([root {:keys [layers]}]
   (let [all-files (list-files root)
         active (if (seq layers) (vec layers) [:L0 :L1 :L2 :L3 :L4 :L5])
         findings (vec (mapcat (fn [l] ((get layer-scanners l) root all-files)) active))
         sev-rank {:high 0 :medium 1 :low 2}
         sorted (vec (sort-by (juxt #(get sev-rank (:severity %) 9) :layer :signature) findings))]
     {:root (str root)
      :counts (into (sorted-map) (for [l active] [l (count (filter #(= l (:layer %)) sorted))]))
      :findings sorted})))

(defn finding->utkik-argv
  "Build the CLI argv to ingest FINDING into utkik as an inferred :dedup trigger."
  [utkik-bin {:keys [signature severity title brief]}]
  [utkik-bin "ingest"
   "--source" "dedup"
   "--inferred"
   "--severity" (name severity)
   "--signature" signature
   "--project" "guix"
   "--title" title
   "--text" brief])
