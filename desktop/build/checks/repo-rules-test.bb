#!/usr/bin/env snabb
(require '[babashka.fs :as fs] '[clojure.string :as str]
         '[clojure.test :refer [deftest is run-tests]]
         '[clojure.test.check :as tc] '[clojure.test.check.generators :as gen]
         '[clojure.test.check.properties :as prop])
(load-file (str (fs/parent (fs/absolutize *file*)) "/repo_rules.clj"))
(alias 'rr 'checks.repo-rules)

(def seed (or (some-> (System/getenv "PBT_SEED") parse-long) (System/currentTimeMillis)))
(def trials (or (some-> (System/getenv "PBT_TRIALS") parse-long) 200))
(def reached (atom #{}))

(def path-cases
  {:docs-md {:path "docs/guide.md" :bad? true :word "must be HTML"}
   :docs-nested-md {:path "docs/sub/notes.markdown" :bad? true :word "must be HTML"}
   :docs-html {:path "docs/guide.html" :bad? false}
   :docs-asset {:path "docs/assets/tufte-fonts.css" :bad? false}
   :root-readme {:path "README.md" :bad? false}
   :skill-md {:path "desktop/pi/agent/skills/obs/SKILL.md" :bad? false}
   :cfg-font {:path "desktop/configs/app/font.woff2" :bad? true :word "build-time asset"}
   :cfg-wasm {:path "desktop/configs/app/mod.wasm" :bad? true :word "build-time asset"}
   :cfg-dist {:path "desktop/configs/app/dist/bundle.js" :bad? true :word "build-time asset"}
   :cfg-build {:path "desktop/configs/app/build/out.txt" :bad? true :word "build-time asset"}
   :cfg-edn {:path "desktop/configs/keybindings/bindings.edn" :bad? false}
   :cfg-md {:path "desktop/configs/keybindings/README.md" :bad? false}
   :cfg-wallpaper {:path "desktop/configs/segel/wallpaper.jpg" :bad? false}
   :build-font {:path "desktop/build/fonts/font.woff2" :bad? false}})

(deftest repo-rules-matches-every-violation-and-allows-clean-paths
  (let [r (tc/quick-check trials
            (prop/for-all [ks (gen/vector (gen/elements (sort (keys path-cases))) 1 10)]
              (let [ks (distinct ks)
                    _ (swap! reached into ks)
                    cases (mapv path-cases ks)
                    got (rr/problems (mapv :path cases))
                    want (filter :bad? cases)]
                (and (= (count want) (count got))
                     (every? (fn [{:keys [path word]}]
                               (some #(and (str/starts-with? % (str path ":"))
                                           (str/includes? % word))
                                     got))
                             want))))
            :seed seed)]
    (when-not (:pass? r) (println "repo-rules seed" seed (pr-str (:shrunk r))))
    (is (:pass? r))
    (is (= (count path-cases) (count @reached)) "every path class was exercised")))

(println "repo-rules PBT seed" seed)
(let [{:keys [fail error]} (run-tests)] (System/exit (if (pos? (+ fail error)) 1 0)))
