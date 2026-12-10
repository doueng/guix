#!/usr/bin/env snabb
;; resolve.bb's own test (T413): a script with T404's leftover, a def renamed
;; to snabb and a use still named bb, fails; the same script fixed passes, and
;; a top-level side effect never runs.
(require '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.string :as str])

(def resolve-bb (str (fs/path (fs/parent (fs/real-path *file*)) "resolve.bb")))
(def dir (str (fs/create-temp-dir {:prefix "resolve-test"})))
(def marker (str dir "/ran"))

(defn script [use]
  (str "#!/usr/bin/env snabb\n(require '[babashka.process :as p])\n"
       "(def snabb (or (System/getenv \"BB\") \"snabb\"))\n"
       "(spit \"" marker "\" \"ran\")\n"
       "(defn stow! [] (p/sh " use " \"desktop/stow-home\"))\n"))

(defn check [name text]
  (let [f (str dir "/" name)]
    (spit f text)
    (p/sh {:continue true} "snabb" resolve-bb f)))

(let [bad (check "bad.bb" (script "bb"))
      good (check "good.bb" (script "snabb"))
      fails (cond-> []
              (zero? (:exit bad)) (conj "a bare bb passed")
              (not (str/includes? (:out bad) "Unable to resolve symbol: bb")) (conj (str "no unresolved bb: " (:out bad) (:err bad)))
              (not (zero? (:exit good))) (conj (str "the fixed script failed: " (:out good) (:err good)))
              (fs/exists? marker) (conj "a top-level form ran"))]
  (fs/delete-tree dir)
  (if (seq fails)
    (do (run! println fails) (System/exit 1))
    (println "resolve-test: ok")))
