#!/usr/bin/env snabb
(require '[babashka.classpath :as cp]
         '[babashka.fs :as fs])

(def root (str (fs/canonicalize (fs/path (fs/parent *file*) "../../.."))))
(cp/add-classpath (str root "/desktop/build/rexdrive/src"))
(require '[rexdrive :as rd])

(def fragment (str root "/desktop/build/home/rex-skal.bash_profile"))
(def live? (some #{"--live"} *command-line-args*))
(def live-profile (or (second (drop-while #(not= "--live" %) *command-line-args*))
                      (str (fs/path (fs/home) ".bash_profile"))))
(def skal-dir (str (fs/parent (fs/which "skal"))))

(defn home! [home {:keys [stubs without-skal]}]
  ;; Home's ~/.profile (--live) would start a Home Shepherd and its services
  ;; for this HOME, which hold the tab's terminal open.
  (fs/create-dirs (str home "/run"))
  (spit (str home "/run/on-first-login-executed") "")
  (if live?
    (do (fs/create-sym-link (fs/path home ".bash_profile") (fs/absolutize live-profile))
        (doseq [f [".profile" ".bashrc" ".guix-home"]]
          (fs/create-sym-link (fs/path home f) (fs/path (fs/home) f))))
    (spit (str home "/.bash_profile")
          (str "export PATH=" (when stubs (str stubs ":"))
               (if without-skal "/run/current-system/profile/bin" (str skal-dir ":$PATH")) "\n"
               (slurp fragment)))))

(defn with-server [opts scenarios]
  (let [srv (rd/server!)]
    (try (home! (:root srv) opts)
         (rd/run-all! srv scenarios :parallel (count scenarios))
         (finally (rd/stop! srv)))))

(def skal-tab
  {:name "a tab that names no shell runs skal, and exiting skal closes it, with no bash left over"
   :close-on-exit true :timeout 15
   :steps [[:fg "skal"] [:raw] [:type "exit"] [:key "enter"] [:closed]]})

(def bash-l
  {:name "a bash Rex runs a program through stays bash" :cmd ["bash" "-l"] :shell :default
   :steps [[:fg "bash"] [:raw] [:screen-re "[$#] *$"] [:fg "bash" 0]]})

(defn says-bash [n msg]
  {:name n :steps [[:screen msg] [:fg "bash"] [:raw]]})

(println (str "rex-skal: " (if live? live-profile fragment)))

(def stubs (str (fs/create-temp-dir {:prefix "rex-skal-stub-"})))
(spit (str stubs "/skal") "#!/bin/sh\necho skal stand-in failed >&2\nexit 3\n")
(fs/set-posix-file-permissions (str stubs "/skal") "rwxr-xr-x")

(def results
  (try
    (->> (cond-> [(future (with-server {} [skal-tab bash-l]))]
           (not live?) (conj (future (with-server {:stubs stubs}
                                       [(says-bash "a skal that fails as it starts leaves bash and says why"
                                                   "skal exited 3 as it started, so this tab runs bash")]))
                             (future (with-server {:without-skal true}
                                       [(says-bash "a missing skal leaves bash and says why"
                                                   "skal is not on PATH, so this tab runs bash")]))))
         (mapcat deref) vec)
    (finally (fs/delete-tree stubs))))

(def failures (count (remove rd/report results)))
(println (str "rex-skal: " (if (zero? failures) "all passed" (str failures " failed"))))
(System/exit (if (zero? failures) 0 1))
