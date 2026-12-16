(ns rexmux.testserver
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]))

(def repo (str (fs/canonicalize (fs/path (fs/parent *file*) ".." ".." ".." ".." ".."))))

(defn rex-bin []
  (or (System/getenv "REXMUX_REX")
      (let [{:keys [exit out err]} (p/sh {:dir repo} "guix" "build" "-L" "modules" "-e" "(@ (engstrand packages rex) rex)")]
        (when-not (zero? exit) (throw (ex-info (str "building rex failed: " err) {})))
        (str (last (str/split-lines (str/trim out))) "/bin/rex"))))

(defn env [{:keys [root address bin path-prepend]}]
  {"HOME" root "XDG_RUNTIME_DIR" (str root "/run") "XDG_CONFIG_HOME" (str root "/config")
   "XDG_STATE_HOME" (str root "/state") "XDG_DATA_HOME" (str root "/data")
   "PATH" (str (when path-prepend (str path-prepend ":")) (System/getenv "PATH"))
   "TERM" "xterm-256color" "REX_SERVER" address "REXMUX_REX" bin})

;; -S required: rex server status/stop ignore REX_SERVER and target /run/user/UID/rex/servers.
(defn rex! [s & args]
  (apply p/sh {:env (env s)} (:bin s) "--autostart=false" "-S" (:address s) args))

(defn- wait-up [s]
  (loop [n 0]
    (cond (zero? (:exit (rex! s "server" "status"))) s
          (> n 100) (throw (ex-info "rex server did not start" {:log (slurp (str (:root s) "/server.log"))}))
          :else (do (Thread/sleep 100) (recur (inc n))))))

(defn start!
  ([] (start! {}))
  ([{:keys [root restore path-prepend bin config]}]
   (let [root (str (or root (fs/create-temp-dir {:prefix "rexmux-test-"})))
         bin (or bin (rex-bin))
         s (cond-> {:root root :address (str "unix://" root "/run/rex.sock") :bin bin}
             path-prepend (assoc :path-prepend path-prepend))
         log (str root "/server.log")]
     (fs/create-dirs (str root "/run"))
     (fs/create-dirs (str root "/config/rex"))
     (spit (str root "/config/rex/init.lua") (or config ""))
     (wait-up (assoc s :proc (p/process {:env (env s) :out log :err log}
                                        bin "server" "run" "--listen" (:address s) "--state-dir" (str root "/state/srv")
                                        (str "--restore=" (boolean restore)) "--config" (str root "/config/rex/init.lua")))))))

(defn kill! [{:keys [proc]}]
  (when proc
    ;; Kill server before descendants so Rex cannot save empty sessions as blocks close.
    (let [handle (.toHandle ^Process (:proc proc))
          kids (vec (.toArray (.descendants handle)))]
      (.destroyForcibly handle)
      (deref proc 5000 nil)
      (doseq [^java.lang.ProcessHandle k kids] (.destroyForcibly k)))))

(defn stop! [{:keys [proc root] :as s}]
  (when (fs/exists? root)
    (when (or (nil? proc) (.isAlive ^Process (:proc proc)))
      (rex! s "server" "stop"))
    (when proc (p/destroy-tree proc) (deref proc 5000 nil))
    (fs/delete-tree root)))

(defn stubs! [dir]
  (fs/create-dirs dir)
  (let [f (str (fs/path dir "tern"))
        root (str (fs/parent dir))]
    (spit f (str "#!" (fs/which "snabb") "\n(spit \"" root "/editor-args\" (pr-str *command-line-args*))\n"
                 "(spit \"" root "/editor-file\" (slurp (last *command-line-args*)))\n"))
    (fs/set-posix-file-permissions f "rwxr-xr-x"))
  (doseq [n ["varv" "emacs-varv" "pi" "jjui"]]
    (let [f (str (fs/path dir n))]
      (spit f (str "#!" (fs/which "snabb") "\n(println \"STUB " n "\" (clojure.string/join \" \" *command-line-args*))\n(println \"see https://example.com/" n " and /tmp/stub-" n "\")\n(flush)\n(Thread/sleep 100000000)\n"))
      (fs/set-posix-file-permissions f "rwxr-xr-x")))
  dir)

;; Rex starts blocks in a login env that drops PATH stubs; restore via .bash_profile.
(defn home! [s]
  (let [profile (str (fs/path (:root s) ".bash_profile"))]
    (spit profile (str "export PATH=" (:path-prepend s) ":$PATH\nexport EDITOR=tern\n"))
    (fs/create-dirs (fs/path (:root s) "projects" "demo"))))
