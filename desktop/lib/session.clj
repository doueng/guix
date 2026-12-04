(ns session
  (:require [babashka.fs :as fs]
            [clojure.string :as str]))

(defn runtime-dir []
  (or (not-empty (System/getenv "XDG_RUNTIME_DIR"))
      (str "/run/user/" (.. (java.lang.ProcessHandle/current) info user (orElse "")))))

(defn- newest [paths]
  (some->> (seq paths) (sort-by #(fs/last-modified-time %)) last fs/file-name str))

(defn wayland-env
  "WAYLAND_DISPLAY and HYPRLAND_INSTANCE_SIGNATURE or VELA_SOCKET of the
  running session, as an env map, or nil while no compositor runs. A variable
  already set wins while its socket exists; a stale one from an earlier session
  does not."
  []
  (let [dir (runtime-dir)
        live-display? #(and % (fs/exists? (fs/path dir %)))
        live-path? #(and % (fs/exists? %))
        ;; A crashed or nested Hyprland leaves its socket behind; its lock names the pid.
        ;; hyprland.lock holds the pid, then the display it serves.
        lock-lines #(try (some->> (slurp (java.io.FileReader. (str (fs/path dir "hypr" % "hyprland.lock"))))
                                  str/split-lines (map str/trim))
                         (catch Exception _ nil))
        lock-pid #(some-> (lock-lines %) first not-empty)
        live-hypr? #(and % (fs/exists? (fs/path dir "hypr" % ".socket.sock"))
                         (some-> (lock-pid %) (->> (str "/proc/")) fs/exists?))
        hypr (some #(when (live-hypr? %) %)
                   [(not-empty (System/getenv "HYPRLAND_INSTANCE_SIGNATURE"))
                    (newest (filter #(live-hypr? (str (fs/file-name %))) (fs/glob dir "hypr/*")))])
        ;; A nested or test compositor can own a newer socket than the session's.
        display (some #(when (live-display? %) %)
                      [(not-empty (System/getenv "WAYLAND_DISPLAY"))
                       (some-> hypr lock-lines second not-empty)
                       (newest (remove #(re-find #"\.lock$" (str %))
                                       (fs/glob dir "wayland-[0-9]*")))])
        vela (some #(when (live-path? %) %)
                   [(not-empty (System/getenv "VELA_SOCKET"))
                    (when display (str (fs/path dir (str "vela-" display ".sock"))))])]
    (when display
      (cond-> {"WAYLAND_DISPLAY" display "XDG_RUNTIME_DIR" dir}
        (and hypr (not vela)) (assoc "HYPRLAND_INSTANCE_SIGNATURE" hypr)
        vela (assoc "VELA_SOCKET" vela)))))

(defn await-wayland-env
  "wayland-env, polling every few seconds until a compositor runs."
  []
  (loop []
    (or (wayland-env) (do (Thread/sleep 3000) (recur)))))
