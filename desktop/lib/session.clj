(ns session
  (:require [babashka.fs :as fs] [clojure.string :as str]))

(defn login-runtime-dir
  "logind's runtime dir for this uid. The one place that spells /run/user, so a
  test that must not reach the live session has one function to keep away from."
  []
  (str "/run/user/" (fs/get-attribute "/proc/self" "unix:uid")))

(defn runtime-dir []
  (or (not-empty (System/getenv "XDG_RUNTIME_DIR")) (login-runtime-dir)))

(defn- newest [paths]
  (some->> (seq paths) (sort-by #(fs/last-modified-time %)) last fs/file-name str))

(defn- login-segel-displays
  "Names of the wayland-N displays whose lock the login segel holds: the
  holder's parent is the segel-session wrapper. Test segels have other parents."
  [dir]
  (try
    (let [held (into {} (keep (fn [l]
                                (let [[_ pid ino] (re-find #"(?:FLOCK|POSIX)\s+\S+\s+\S+\s+(\d+)\s+\S+:\S+:(\d+)" l)]
                                  (when pid [(parse-long ino) pid]))))
                     (str/split-lines (slurp "/proc/locks")))
          login? (fn [pid]
                   (let [stat (slurp (str "/proc/" pid "/stat"))
                         ppid (second (re-find #"\) \S+ (\d+)" stat))]
                     (str/includes? (slurp (str "/proc/" ppid "/cmdline")) "segel-session")))]
      (set (for [f (fs/glob dir "wayland-[0-9]*.lock")
                 :let [pid (get held (:ino (fs/read-attributes f "unix:ino" {:nofollow-links true})))]
                 :when (and pid (try (login? pid) (catch Exception _ false)))]
             (str/replace (fs/file-name f) #"\.lock$" ""))))
    (catch Exception _ #{})))

(defn pick-display
  "The display to use when WAYLAND_DISPLAY does not name a live one: the newest
  of the login segel's displays, else the newest wayland-N at all."
  [dir login]
  (let [all (remove #(re-find #"\.lock$" (str %)) (fs/glob dir "wayland-[0-9]*"))]
    (or (newest (filter #(login (str (fs/file-name %))) all))
        (newest all))))

(defn wayland-env []
  (let [dir (runtime-dir)
        live-display? #(and % (fs/exists? (fs/path dir %)))
        live-path? #(and % (fs/exists? %))
        display (some #(when (live-display? %) %)
                      [(not-empty (System/getenv "WAYLAND_DISPLAY"))
                       (pick-display dir (login-segel-displays dir))])
        segel (some #(when (live-path? %) %)
                   [(not-empty (System/getenv "SEGEL_SOCKET"))
                    (when display (str (fs/path dir (str "segel-" display ".sock"))))])]
    (when display
      (cond-> {"WAYLAND_DISPLAY" display "XDG_RUNTIME_DIR" dir}
        segel (assoc "SEGEL_SOCKET" segel)))))

(defn await-wayland-env []
  (loop []
    (or (wayland-env) (do (Thread/sleep 3000) (recur)))))
