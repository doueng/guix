(ns biogate.built
  (:require [babashka.fs :as fs]
            [babashka.process :as p]))

(def here (str (fs/canonicalize (fs/parent *file*))))

(defn binary []
  (or (System/getenv "BIOGATE")
      (do (p/shell {:dir here :out *err*} "guix" "shell" "-L" (str here "/../../../modules")
                   "-e" "(@ (engstrand packages zig) zig-0.17)" "--" "zig" "build" "--release=safe")
          (str here "/zig-out/bin/biogate"))))
