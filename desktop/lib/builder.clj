(ns builder
  (:require [clojure.string :as str]))

(def home (System/getProperty "user.home"))

(def host (or (System/getenv "BUILDER") "guix-builder.tailbf68ad.ts.net"))

(def ssh-port (or (System/getenv "BUILDER_SSH_PORT") "2222"))

(def deploy-key (or (System/getenv "BUILDER_SSH_KEY") (str home "/.config/guix-builder/deploy_ed25519")))

(def publish (or (System/getenv "BUILDER_PUBLISH") (str "http://" host ":8080")))

(def substitute-urls
  (str publish " https://bordeaux.guix.gnu.org https://ci.guix.gnu.org"))

(defn ssh [key user & command]
  (into ["ssh" "-i" key "-p" ssh-port "-o" (str "HostKeyAlias=" host)
         "-o" "BatchMode=yes" "-o" "ConnectTimeout=10" "-o" "IdentitiesOnly=yes"
         "-o" "ControlMaster=auto" "-o" "ControlPersist=120"
         "-o" "ControlPath=/tmp/varv-ssh-%C"
         (str user "@" host)]
        command))

(defn ssh-command [key]
  (str/join " " (butlast (ssh key "x"))))
