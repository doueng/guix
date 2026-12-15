;; beatdropd-ensure-config (modules/engstrand/asahi/beatdrop.scm) on a scratch
;; directory: it fetches AID4's tuning from Apple's CDN into an empty one, keeps
;; a config that verifies without fetching again, and replaces a tampered one.
;; Needs the network; makes no sound (nothing opens a sound card).
;;
;;   snabb desktop/build/beatdrop/config-test.bb
(ns beatdrop.config-test
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]))

;; Gravity's pinned AID4.json (beatdropd's EXPECTED_CONFIG_HASHES).
(def aid4-sha "10dbc79a6855bf0fdb0ffbb4e8d8a4a82197c84b3507a0aadfd8f0d80b157bd1")

(def failures (atom []))
(defn check [ok? what]
  (println (if ok? "ok  " "FAIL") what)
  (when-not ok? (swap! failures conj what)))

(defn guix-build [expr]
  (-> (p/shell {:out :string :dir (str (fs/parent (fs/parent (fs/parent (fs/parent *file*)))))}
               "guix" "build" "-L" "modules" "-e" expr)
      :out str/trim str/split-lines last))

(defn sha256 [f]
  (first (str/split (:out (p/shell {:out :string} "sha256sum" (str f))) #" ")))

(defn -main []
  (let [prog (guix-build "(@ (engstrand asahi beatdrop) %beatdropd-ensure-config)")
        dir (fs/create-temp-dir {:prefix "beatdrop-config-"})
        cfg (fs/file dir "AID4.json")
        run! #(:exit (p/shell {:continue true :out :string :err :string
                               :extra-env {"SSL_CERT_FILE" "/etc/ssl/certs/ca-certificates.crt"}}
                              prog (str dir)))]
    (try
      (check (zero? (run!)) "an empty directory gets a config")
      (check (= aid4-sha (sha256 cfg)) "the fetched AID4.json is Gravity's pinned one")
      (let [before (fs/last-modified-time cfg)]
        (check (zero? (run!)) "a verified config passes")
        (check (= before (fs/last-modified-time cfg)) "a verified config is kept, not fetched again"))
      (spit cfg "{\"tampered\": true}")
      (check (zero? (run!)) "a tampered config is replaced")
      (check (= aid4-sha (sha256 cfg)) "the replacement is the pinned one")
      (check (empty? (fs/list-dir (fs/file dir "stage"))) "nothing is left in staging")
      (finally (fs/delete-tree dir)))
    (if (seq @failures)
      (do (println (count @failures) "failed") (System/exit 1))
      (println "all passed"))))

(when (= *file* (System/getProperty "babashka.file"))
  (-main))
