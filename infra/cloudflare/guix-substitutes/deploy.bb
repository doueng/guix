#!/usr/bin/env snabb
;; Deploy the guix-substitutes Worker directly via the Cloudflare Workers v4 REST API
;; (replaces the 460 MiB npm/workerd cloudflare-cf CLI).
(ns guix-substitutes-deploy
  (:require [babashka.fs :as fs]
            [babashka.http-client :as http]
            [cheshire.core :as json]
            [clojure.string :as str])
  (:import (java.util UUID)))

(def here (fs/parent (fs/absolutize *file*)))
(def worker-name "guix-substitutes")
(def worker-script (fs/path here "src" "index.mjs"))

(def metadata
  {:main_module "index.mjs"
   :compatibility_date "2026-12-01"
   :bindings [{:type "r2_bucket"
               :name "GUIX_SUBSTITUTES"
               :bucket_name "guix-substitutes"}]})

(defn- read-secret [env-var rel-path]
  (or (not-empty (System/getenv env-var))
      (let [f (fs/path (fs/home) rel-path)]
        (when (fs/regular-file? f) (not-empty (str/trim (slurp (str f))))))))

(defn- multipart-body [boundary meta-json script-src]
  (str "--" boundary "\r\n"
       "Content-Disposition: form-data; name=\"metadata\"\r\n"
       "Content-Type: application/json\r\n\r\n"
       meta-json "\r\n"
       "--" boundary "\r\n"
       "Content-Disposition: form-data; name=\"index.mjs\"; filename=\"index.mjs\"\r\n"
       "Content-Type: application/javascript+module\r\n\r\n"
       script-src "\r\n"
       "--" boundary "--\r\n"))

(let [dry-run? (boolean (some #{"--dry-run"} *command-line-args*))
      script-src (slurp (str worker-script))
      meta-json (json/generate-string metadata)]
  (if dry-run?
    (do
      (println "dry-run: would deploy" worker-name "from" (str worker-script)
               (str "(" (count script-src) " bytes)"))
      (println "metadata:" meta-json))
    (let [token (or (read-secret "CLOUDFLARE_API_TOKEN" ".config/cloudflare/api-token")
                    (throw (ex-info "CLOUDFLARE_API_TOKEN not set and ~/.config/cloudflare/api-token missing" {})))
          account-id (or (read-secret "CLOUDFLARE_ACCOUNT_ID" ".config/cloudflare/account-id")
                         (throw (ex-info "CLOUDFLARE_ACCOUNT_ID not set and ~/.config/cloudflare/account-id missing" {})))
          boundary (str "snabb-cf-" (UUID/randomUUID))
          url (str "https://api.cloudflare.com/client/v4/accounts/" account-id
                   "/workers/scripts/" worker-name)
          {:keys [status body]}
          (http/request {:method :put
                         :uri url
                         :headers {"Authorization" (str "Bearer " token)
                                   "Content-Type" (str "multipart/form-data; boundary=" boundary)}
                         :body (multipart-body boundary meta-json script-src)
                         :throw false})]
      (when-not (and status (<= 200 status 299))
        (binding [*out* *err*]
          (println "cloudflare deploy failed (HTTP" status "):" body))
        (System/exit 1))
      (println "Deployed worker" worker-name "successfully."))))
