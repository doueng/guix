(ns obs-sampler.built
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]))

(def here (str (fs/canonicalize (fs/parent *file*))))

(defn zig-build
  "Run zig build ARGS here, with SQLite's amalgamation unpacked from Guix's source."
  [& args]
  (let [deps-dir (str here "/deps")
        link (str deps-dir "/virke")]
    (when-not (fs/exists? link)
      (fs/create-dirs deps-dir)
      (fs/create-sym-link link (or (System/getenv "VIRKE_DIR")
                                   (str (System/getenv "HOME") "/projects/virke")))))
  (let [src (str/trim (:out (p/shell {:out :string} "guix" "build" "--source" "sqlite")))
        dir (str (fs/create-temp-dir {:prefix "obs-sampler-sqlite-"}))]
    (try
      (p/shell {:dir dir} "tar" "xf" src "--strip-components=1" "--wildcards" "*/sqlite3.c" "*/sqlite3.h")
      (apply p/shell {:dir here :out *err*} "guix" "shell" "-L" (str here "/../../../modules")
             "-e" "(@ (engstrand packages zig) zig-0.17)" "--" "zig" "build" (concat args [(str "-Dsqlite=" dir)]))
      (finally (fs/delete-tree dir)))))

(defn binary []
  (or (System/getenv "OBS_SAMPLER")
      (do (zig-build "--release=safe")
          (str here "/zig-out/bin/obs-sampler"))))

(when (= *file* (System/getProperty "babashka.file"))
  (case (first *command-line-args*)
    "test" (zig-build "test")
    (binding [*out* *err*] (println "usage: built.clj test") (System/exit 2))))
