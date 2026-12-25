(ns builder
  (:require [babashka.fs :as fs]
            [clojure.string :as str]))

(def home (System/getProperty "user.home"))

(def host (or (System/getenv "BUILDER") "guix-builder.tailbf68ad.ts.net"))

(def ssh-port (or (System/getenv "BUILDER_SSH_PORT") "2222"))

(def deploy-key (or (System/getenv "BUILDER_SSH_KEY") (str home "/.config/guix-builder/deploy_ed25519")))

(def publish (or (System/getenv "BUILDER_PUBLISH") (str "http://" host ":8080")))

(defn- r2-substitute-url []
  (or (not-empty (System/getenv "R2_SUBSTITUTE_URL"))
      (when (and *file* (fs/exists? *file*))
        (let [f (fs/path (fs/parent (fs/parent (fs/parent (fs/real-path *file*)))) "local" "r2-substitutes-url")]
          (when (fs/exists? f)
            (not-empty (str/replace (str/trim (slurp (str f))) #"/+$" "")))))))

(def substitute-urls
  (str/join " "
            (remove str/blank?
                    [(r2-substitute-url) publish "https://bordeaux.guix.gnu.org" "https://ci.guix.gnu.org"])))

(defn- control-path [key]
  (let [dir (or (System/getenv "XDG_RUNTIME_DIR")
                (str (or (System/getenv "XDG_CACHE_HOME") (str home "/.cache")) "/varv/ssh"))
        kh (format "%08x" (bit-and (hash (str key)) 0xffffffff))]
    (when-not (fs/exists? dir)
      (fs/create-dirs dir)
      (try (fs/set-posix-file-permissions dir "rwx------") (catch Exception _)))
    (str dir "/varv-ssh-" kh "-%C")))

(defn ssh [key user & command]
  (into ["ssh" "-i" key "-p" ssh-port "-o" (str "HostKeyAlias=" host)
         "-o" "BatchMode=yes" "-o" "ConnectTimeout=10" "-o" "IdentitiesOnly=yes"
         "-o" "ControlMaster=auto" "-o" "ControlPersist=120"
         "-o" (str "ControlPath=" (control-path key))
         (str user "@" host)]
        command))

(defn ssh-command [key]
  (str/join " " (butlast (ssh key "x"))))
