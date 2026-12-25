(ns skal.guixenv
  (:require [babashka.process :as p]
            [clojure.string :as str]))

(def ^:private skip #{"SHLVL" "_" "PWD" "OLDPWD"})

(defn stripped?
  [env]
  (and (not (contains? env "SSL_CERT_FILE"))
       (.canRead (java.io.File. (str (get env "HOME") "/.guix-home/setup-environment")))))

(defn session-vars
  [env]
  (let [home (get env "HOME")
        r (p/sh {:env (assoc env "HOME_ENVIRONMENT" (str home "/.guix-home")) :err :string}
                "bash" "-c" "[ -r /etc/profile ] && . /etc/profile; . \"$HOME_ENVIRONMENT/setup-environment\"; env -0")]
    (into {} (for [kv (str/split (:out r) #"\u0000")
                   :let [[k v] (str/split kv #"=" 2)]
                   :when (and v (re-matches #"[A-Za-z_][A-Za-z0-9_]*" k) (not (skip k)) (not (contains? env k)))]
               [k v]))))

(defn load!
  [env-atom]
  (when (stripped? @env-atom)
    (let [vars (session-vars @env-atom)]
      (swap! env-atom #(merge vars %))
      (count vars))))
