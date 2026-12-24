(ns varv.machine
  "The laptop varv runs on, as the phone sees it (T444): which boot it is in,
  since when, and a reboot it can ask for. A reboot is a request file that
  ~/guix's root helper (desktop/build/root-helper/root-helper.scm) acts on as
  root: it arms a one-shot auto-login and reboots, at most once per ten
  minutes, and logs each in its system log. varv answering again, in a new
  boot, means the laptop is back and logged in, since varv starts with the
  session."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]))

(def ^:dynamic *paths*
  "Where the machine says these things; tests point them at a fixture."
  {:boot-id "/proc/sys/kernel/random/boot_id"
   :stat "/proc/stat"
   :requests "/run/root-helper/requests"
   :log "/var/log/root-helper/system.log"})

(defn- read-file [f] (when (fs/readable? f) (slurp f)))

(defn- last-reboot-line
  "The root helper's last line about a reboot, which says whether it refused."
  []
  (some->> (read-file (:log *paths*)) str/split-lines (filter #(str/includes? % "root-helper: reboot")) last))

(defn state
  "{:boot-id :booted-at (epoch seconds) :can-reboot :reboot-log}."
  []
  {:boot-id (some-> (read-file (:boot-id *paths*)) str/trim)
   :booted-at (some->> (read-file (:stat *paths*)) (re-find #"(?m)^btime (\d+)") second parse-long)
   :can-reboot (fs/writable? (:requests *paths*))
   :reboot-log (last-reboot-line)})

(defn request-reboot!
  "Ask the root helper for a reboot. Returns (state) or throws, with :error
  :no-helper, when there is no root helper to ask."
  []
  (let [dir (:requests *paths*)]
    (when-not (fs/writable? dir)
      (throw (ex-info (str "No root helper here: " dir " is not writable") {:error :no-helper})))
    (spit (str (fs/path dir "reboot")) "")
    (state)))
