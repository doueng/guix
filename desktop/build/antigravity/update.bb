#!/usr/bin/env snabb
;; Bump modules/engstrand/packages/antigravity-cli.scm to the latest
;; Antigravity CLI for linux arm64.
;;
;;   bb desktop/build/antigravity/update.bb          bump if a newer release exists
;;   bb desktop/build/antigravity/update.bb --check  print current and latest, change nothing
;;
;; The manifest is the one the Antigravity updater itself reads. The tarball is
;; untrusted: it goes into a fresh empty directory, is checked against the
;; manifest's sha512 and is never run here.
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[cheshire.core :as json]
         '[clojure.string :as str])

(def manifest-url
  "https://antigravity-cli-auto-updater-974169037036.us-central1.run.app/manifests/linux_arm64.json")
(def url-re
  #"^https://storage\.googleapis\.com/antigravity-public/antigravity-cli/([0-9.]+)-([0-9]+)/linux-arm/cli_linux_arm64\.tar\.gz$")
(def repo (-> *file* fs/absolutize fs/parent fs/parent fs/parent fs/parent str))
(def package-file (str repo "/modules/engstrand/packages/antigravity-cli.scm"))

(defn curl [& args]
  (:out (apply p/shell {:out :string} "curl" "-fsSL" "--proto" "=https" "-m" "600" args)))

(defn latest []
  (let [{:keys [version url sha512]} (json/parse-string (curl manifest-url) true)
        [_ url-version build] (some->> url (re-find url-re))]
    (when-not (and url-version (= version url-version) (re-matches #"[0-9a-f]{128}" (str sha512)))
      (throw (ex-info "unexpected manifest" {:version version :url url})))
    {:version version :build build :url url :sha512 sha512}))

(defn current [text]
  {:version (second (re-find #"%antigravity-cli-version \"([^\"]+)\"" text))
   :build (second (re-find #"%antigravity-cli-build \"([^\"]+)\"" text))
   :hash (second (re-find #"\(base32 \"([0-9a-z]+)\"\)" text))})

(defn fetch-hash [{:keys [url sha512]}]
  (let [dir (str (fs/create-temp-dir {:prefix "antigravity-cli-"}))
        file (str dir "/cli_linux_arm64.tar.gz")]
    (try
      (curl "-o" file url)
      (let [got (first (str/split (:out (p/shell {:out :string} "sha512sum" file)) #"\s"))]
        (when (not= got sha512)
          (throw (ex-info "sha512 mismatch" {:want sha512 :got got}))))
      (str/trim (:out (p/shell {:out :string} "guix" "hash" file)))
      (finally (fs/delete-tree dir)))))

(let [text (slurp package-file)
      now (current text)
      new (latest)
      check? (some #{"--check"} *command-line-args*)]
  (println "antigravity-cli" (:version now) "->" (:version new))
  (cond
    (= [(:version now) (:build now)] [(:version new) (:build new)]) (println "up to date")
    check? (System/exit 1)
    :else
    (let [hash (fetch-hash new)]
      (spit package-file
            (-> text
                (str/replace (str "\"" (:version now) "\"") (str "\"" (:version new) "\""))
                (str/replace (str "\"" (:build now) "\"") (str "\"" (:build new) "\""))
                (str/replace (:hash now) hash)))
      (println "updated" package-file "; build with make build NAME=home"))))
