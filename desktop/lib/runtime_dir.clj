;; The user's runtime dir, /run/user/UID, is a tmpfs of a tenth of RAM. Flatpak
;; puts each app's private /tmp in it (.flatpak/APP/tmp), so a Chrome profile a
;; test passes as --user-data-dir=/tmp/... without the host directory existing
;; yet lands there and outlives the test's cleanup (T259). make status reads
;; usage and leftovers here; desktop/bin/runtime-clean removes the leftovers.
(ns runtime-dir
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]))

(def idle-ms
  "How long an entry nothing holds must sit unchanged before it counts as left over."
  (* 30 60 1000))

(defn dir [] (or (System/getenv "XDG_RUNTIME_DIR") (str "/run/user/" (str/trim (:out (p/sh "id" "-u"))))))

(defn usage
  "{:size :used} in bytes of the filesystem holding DIR, or nil."
  [dir]
  (try (let [[size used] (->> (:out (p/sh "df" "-B1" "--output=size,used" (str dir)))
                              str/split-lines second str/trim (#(str/split % #"\s+")) (map parse-long))]
         (when (and size used) {:size size :used used}))
       (catch Exception _ nil)))

(defn- mtime [p] (try (.toMillis (fs/last-modified-time p {:nofollow-links true})) (catch Exception _ 0)))

(defn bytes-of [p]
  (if (fs/directory? p {:nofollow-links true})
    (try (reduce + 0 (for [f (fs/glob p "**" {:hidden true :follow-links false})
                           :when (fs/regular-file? f {:nofollow-links true})]
                       (try (fs/size f) (catch Exception _ 0))))
         (catch Exception _ 0))
    (try (fs/size p) (catch Exception _ 0))))

(defn held
  "One string of every process's argv, cwd and open file paths: an entry whose
  name occurs in it is in use. Processes in a sandbox name it under /tmp."
  [proc-root]
  (let [procs (try (filter #(re-matches #"\d+" (str (fs/file-name %))) (fs/list-dir proc-root)) (catch Exception _ []))
        link (fn [p] (try (str (fs/read-link p)) (catch Exception _ nil)))]
    (str/join "\n" (for [d procs]
                       (str (try (str/replace (slurp (str d "/cmdline")) "\u0000" " ") (catch Exception _ ""))
                            " " (link (str d "/cwd")) " "
                            (str/join " " (keep link (try (fs/list-dir (str d "/fd")) (catch Exception _ [])))))))))

(defn- singleton?
  "Entries that stay: Chrome's per-instance socket dir, com.google.Chrome.XXXXXX,
  where a live browser's profile links its SingletonSocket, and the X socket dirs."
  [name]
  (boolean (or (re-matches #"com\.google\.Chrome\.[A-Za-z0-9]{6}" name)
              (re-matches #"\.X11-unix|\.ICE-unix" name))))

(defn leftovers
  "Entries in each Flatpak app's private /tmp and dead Hyprland instance dirs
  (left from before segel) under DIR that nothing in HELD names, unchanged for idle-ms before NOW-MS,
  as [{:path :bytes}]."
  [dir held now-ms]
  (let [cutoff (- now-ms idle-ms)
        flatpak-leftovers
        (for [;; Listing beats fs/glob, which walks the whole runtime dir (6 s, T288).
              app (try (fs/list-dir (fs/path dir ".flatpak")) (catch Exception _ []))
              :let [tmp (fs/path app "tmp")]
              :when (fs/directory? tmp)
              e (try (fs/list-dir tmp) (catch Exception _ []))
              :let [name (str (fs/file-name e))]
              :when (and (not (singleton? name))
                         (< (mtime e) cutoff)
                         (not (str/includes? held name)))]
          {:path (str e) :bytes (bytes-of e)})
        hypr-leftovers
        (for [e (try (fs/list-dir (fs/path dir "hypr")) (catch Exception _ []))
              :when (fs/directory? e {:nofollow-links true})
              :let [name (str (fs/file-name e))]
              :when (and (not (fs/exists? (fs/path e "hyprland.lock")))
                         (< (mtime e) cutoff)
                         (not (str/includes? held name)))]
          {:path (str e) :bytes (bytes-of e)})]
    (vec (concat flatpak-leftovers hypr-leftovers))))

(defn facts
  "What make status judges: {:dir :size :used :leftover-bytes :leftover-count}."
  ([] (facts (dir) "/proc"))
  ([dir proc-root]
   (when (fs/directory? dir)
     (let [l (leftovers dir (held proc-root) (System/currentTimeMillis))]
       (merge {:dir dir :leftover-bytes (reduce + 0 (map :bytes l)) :leftover-count (count l)}
              (usage dir))))))
