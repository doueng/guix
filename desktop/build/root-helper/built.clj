;; The root helper's binary for a test: ROOT_HELPER when set, else this
;; checkout's, built with the Guix Zig (desktop/build/root-helper/build.zig).
(ns root-helper.built
  (:require [babashka.fs :as fs]
            [babashka.process :as p]))

(def here (str (fs/canonicalize (fs/parent *file*))))

(defn binary []
  (or (System/getenv "ROOT_HELPER")
      (do (p/shell {:dir here :out *err*} "guix" "shell" "-L" (str here "/../../../modules")
                   "-e" "(@ (engstrand packages zig) zig-0.17)" "--" "zig" "build" "--release=safe")
          (str here "/zig-out/bin/root-helper"))))
