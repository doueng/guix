#!/usr/bin/env snabb
;; Deploys src/index.mjs with its R2 binding, passing its arguments on to
;; `cf deploy` (such as --dry-run).
;;
;; `cf deploy` alone hands the build to wrangler or Vite from node_modules. The
;; Worker is one ES module with nothing to bundle, so this writes the Build Output
;; Specification tree a build would produce and deploys that with --prebuilt.
;; The tree is generated because cf refuses symlinks in it.
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[cheshire.core :as json])

(def here (fs/parent (fs/absolutize *file*)))

(def worker
  {:name "guix-substitutes"
   :compatibilityDate "2026-12-01"
   :workersDev true
   :env {:GUIX_SUBSTITUTES {:type "r2" :name "guix-substitutes"}}
   :manifest {:type "complete"
              :mainModule "index.mjs"
              :modules {"index.mjs" {:type "esm"}}}})

(defn write-output! [root]
  (let [v1 (fs/path root ".cloudflare" "output" "v1")
        worker-dir (fs/path v1 "workers" "default")]
    (fs/create-dirs (fs/path worker-dir "bundle"))
    (spit (str (fs/path v1 "config.json"))
          (json/generate-string {:buildContext {:isPreview false}}))
    (spit (str (fs/path worker-dir "worker.config.json")) (json/generate-string worker))
    (fs/copy (fs/path here "src" "index.mjs") (fs/path worker-dir "bundle" "index.mjs"))))

(fs/with-temp-dir [root {:prefix "guix-substitutes-"}]
  (write-output! root)
  (let [{:keys [exit]} (apply p/shell {:dir (str root) :continue true}
                              "cf" "deploy" "--prebuilt" *command-line-args*)]
    (when-not (zero? exit)
      (throw (ex-info "cf deploy failed" {:babashka/exit exit})))))
