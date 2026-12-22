#!/usr/bin/env snabb
(ns factd.test
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(def here (str (fs/canonicalize (fs/parent *file*))))
(def repo-root (str (fs/canonicalize (str here "/../../.."))))

(defn- ensure-virke-link! []
  (let [deps-dir (str here "/deps")
        link (str deps-dir "/virke")]
    (when-not (fs/exists? link)
      (fs/create-dirs deps-dir)
      (let [target (or (System/getenv "VIRKE_DIR")
                       (str (System/getenv "HOME") "/projects/virke"))]
        (fs/create-sym-link link target)))))

(defn- zig-build [& args]
  (ensure-virke-link!)
  (apply p/shell {:dir here :out *err*}
         "guix" "shell" "-L" (str repo-root "/modules")
         "-e" "(@ (engstrand packages zig) zig-0.17)" "--"
         "zig" "build" args))

(defn- test-live-daemon! [bin]
  (let [tmp (str (fs/create-temp-dir {:prefix "factd-live-"}))
        sdir (str tmp "/state")
        rdir (str tmp "/run")
        proc (p/process [bin "serve" "--dir" sdir "--runtime-dir" rdir] {:err :string})
        out (java.io.BufferedReader. (java.io.InputStreamReader. (:out proc)))]
    (try
      ;; serve prints one ready line once its socket listens; ping must answer right after it.
      (let [line (deref (future (.readLine out)) 5000 ::timeout)]
        (assert (= "factd: ready" line) (str "expected factd's ready line, got " (pr-str line)))
        (assert (zero? (:exit (p/sh [bin "ping" "--runtime-dir" rdir]))) "ping failed right after ready"))
      (let [st (p/sh [bin "status" "--runtime-dir" rdir])]
        (assert (zero? (:exit st)) (str "status failed: " st))
        (let [m (edn/read-string (:out st))]
          (assert (pos? (:manifest-gen m)) (str "expected positive manifest-gen: " m))
          (assert (zero? (:rejected-privacy m)))))
      (let [sl (p/sh [bin "seal" "--runtime-dir" rdir])]
        (assert (zero? (:exit sl)) (str "seal failed: " sl)))
      ;; A second writer on the same dirs must refuse before touching the
      ;; socket or the hot segment; `factd --help` once did exactly that.
      (let [gen-before (:manifest-gen (edn/read-string (:out (p/sh [bin "status" "--runtime-dir" rdir]))))
            second (let [pr (p/process [bin "serve" "--dir" sdir "--runtime-dir" rdir] {:out :string :err :string})
                         ;; Bounded: without the lock the second serve runs on, and the test must fail rather than hang.
                         r (deref pr 5000 nil)]
                     (or r (do (p/destroy-tree pr) {:exit :hung :err "second serve kept running"})))
            help (p/sh [bin "--help" "--dir" sdir "--runtime-dir" rdir])
            unknown (p/sh [bin "--bogus" "--dir" sdir "--runtime-dir" rdir])
            extra (p/sh [bin "status" "extra" "--runtime-dir" rdir])
            st (edn/read-string (:out (p/sh [bin "status" "--runtime-dir" rdir])))]
        (assert (= 1 (:exit second)) (str "second factd should refuse: " second))
        (assert (str/includes? (:err second) "another factd already serves") (:err second))
        (assert (and (zero? (:exit help)) (str/includes? (:out help) "usage: factd") (str/includes? (:out help) "factd: ready")) (str "--help: " help))
        (assert (= 2 (:exit unknown)) (str "unknown option: " unknown))
        (assert (= 2 (:exit extra)) (str "extra argument: " extra))
        (assert (= gen-before (:manifest-gen st)) (str "refused runs must not write the manifest: " st))
        (assert (zero? (:failed-ring-batches st)) (str "status lacks :failed-ring-batches: " st))
        (assert (zero? (:torn-bytes st)) (str "status lacks :torn-bytes: " st))
        (assert (pos? (:manifest-segs-max st)) (str "status lacks :manifest-segs-max: " st))
        (assert (zero? (:exit (p/sh [bin "ping" "--runtime-dir" rdir]))) "first factd stopped answering"))
      (println "factd live test passed")
      (finally
        (.destroy (:proc proc))
        (try (.waitFor (:proc proc)) (catch Exception _))
        (fs/delete-tree tmp)))))

(defn -main []
  (zig-build "test")
  (zig-build "--release=safe")
  (test-live-daemon! (str here "/zig-out/bin/factd")))

(-main)
