#!/usr/bin/env bb
;; make switch's snapshot and skip rule (desktop/build/switch/switch.bb) on a
;; made-up repo and checkouts; nothing here runs guix or sudo.
(require '[babashka.fs :as fs] '[clojure.string :as str])
(load-file (str (fs/parent (fs/real-path *file*)) "/switch.bb"))

(defn mk [root rel text] (let [p (fs/path root rel)] (fs/create-dirs (fs/parent p)) (spit (str p) text) (str p)))

(def results
  (let [d (str (fs/create-temp-dir {:prefix "switch-test"}))
        src (str d "/editor") other (str d "/fastbb") dst (str d "/snap/editor")]
    (mk src "src/main.zig" "x")
    (mk src ".jj/repo/store" "vcs")
    (mk src "zig-out/bin/tern" "built")
    (mk src "local/secret" "top-level only")
    (fs/create-dirs (fs/path src "empty/inner"))
    (let [exe (mk src "run.sh" "#!/bin/sh")] (fs/set-posix-file-permissions exe "rwxr-xr-x"))
    (mk other "build.zig" "y")
    (fs/create-dirs (fs/path src "deps"))
    (fs/create-sym-link (fs/path src "deps/fastbb") other)
    (fs/create-sym-link (fs/path src "rel-link") "src/main.zig")
    (copy-tree! src dst #{})
    (retarget-links! dst [[src dst] [other (str d "/snap/fastbb")]])
    (let [r [["checkout-dir calls in the modules name the checkouts to snapshot"
              (= [["FASTBB_DIR" "fastbb"] ["TERN_DIR" "editor"]]
                 (do (mk d "modules/a.scm" "(define %checkout (checkout-dir \"TERN_DIR\" \"editor\"))")
                     (mk d "modules/b/c.scm" "(define x (checkout-dir \"FASTBB_DIR\"  \"fastbb\"))")
                     (checkouts (str d "/modules"))))]
             ["the snapshot keeps sources, empty dirs and modes, and drops VCS state and build outputs"
              (and (= "x" (slurp (str dst "/src/main.zig")))
                   (fs/directory? (str dst "/empty/inner"))
                   (fs/executable? (str dst "/run.sh"))
                   (fs/exists? (str dst "/local/secret"))
                   (not (fs/exists? (str dst "/.jj")))
                   (not (fs/exists? (str dst "/zig-out"))))]
             ["TOP-SKIP drops a top-level entry only"
              (let [d2 (str d "/snap2")] (copy-tree! src d2 #{"local" "main.zig"})
                (and (not (fs/exists? (str d2 "/local"))) (fs/exists? (str d2 "/src/main.zig"))))]
             ["an absolute link into another snapshotted checkout points at its snapshot; a relative one stays"
              (and (= (str d "/snap/fastbb") (str (fs/read-link (str dst "/deps/fastbb"))))
                   (= "src/main.zig" (str (fs/read-link (str dst "/rel-link")))))]
             ["a build that is the running system and the newest generation needs no activation"
              (and (not (activate? "/gnu/store/a-system" "/gnu/store/a-system" "/gnu/store/a-system"))
                   (activate? "/gnu/store/b-system" "/gnu/store/a-system" "/gnu/store/a-system")
                   ;; rolled back: running a but the newest generation is b
                   (activate? "/gnu/store/a-system" "/gnu/store/a-system" "/gnu/store/b-system")
                   (activate? "/gnu/store/a-system" nil nil))]]]
      (fs/delete-tree d)
      r)))

(doseq [[name ok?] results] (println (if ok? "ok  " "FAIL") name))
(System/exit (if (every? second results) 0 1))
