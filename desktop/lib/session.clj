(ns session
  (:require [babashka.fs :as fs]))

(defn runtime-dir []
  (or (not-empty (System/getenv "XDG_RUNTIME_DIR"))
      (str "/run/user/" (.. (java.lang.ProcessHandle/current) info user (orElse "")))))

(defn- newest [paths]
  (some->> (seq paths) (sort-by #(fs/last-modified-time %)) last fs/file-name str))

(defn wayland-env []
  (let [dir (runtime-dir)
        live-display? #(and % (fs/exists? (fs/path dir %)))
        live-path? #(and % (fs/exists? %))
        display (some #(when (live-display? %) %)
                      [(not-empty (System/getenv "WAYLAND_DISPLAY"))
                       (newest (remove #(re-find #"\.lock$" (str %))
                                       (fs/glob dir "wayland-[0-9]*")))])
        segel (some #(when (live-path? %) %)
                   [(not-empty (System/getenv "SEGEL_SOCKET"))
                    (when display (str (fs/path dir (str "segel-" display ".sock"))))])]
    (when display
      (cond-> {"WAYLAND_DISPLAY" display "XDG_RUNTIME_DIR" dir}
        segel (assoc "SEGEL_SOCKET" segel)))))

(defn await-wayland-env []
  (loop []
    (or (wayland-env) (do (Thread/sleep 3000) (recur)))))
