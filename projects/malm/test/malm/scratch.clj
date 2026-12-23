;; The one place tests write files. Loading this namespace points
;; java.io.tmpdir, and so every fs/create-temp-dir and every default cache
;; path in malm itself, at a directory of this process's own, deleted when it
;; exits: a fixed file name in a test cannot meet another Worker's run of the
;; same test, which used to fail one of the two. Load it
;; before the malm namespaces, whose load may read the property.
(ns malm.scratch
  (:require [babashka.fs :as fs]))

(def shared-root
  "What runs do share: MALM_WORK, else <tmpdir>/malm-work. It holds Zig's
  cache, whose entries Zig locks, so unchanged sources rebuild fast."
  (str (doto (or (System/getenv "MALM_WORK") (str (System/getProperty "java.io.tmpdir") "/malm-work"))
         fs/create-dirs)))

(def dir
  "This process's own directory."
  (let [d (str (fs/create-temp-dir {:dir shared-root :prefix "run-"}))]
    (System/setProperty "java.io.tmpdir" d)
    (.addShutdownHook (Runtime/getRuntime) (Thread. #(fs/delete-tree d)))
    d))
