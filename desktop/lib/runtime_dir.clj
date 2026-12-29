(ns runtime-dir
  (:require [babashka.fs :as fs]
            [session]
            [babashka.process :as p]
            [clojure.string :as str]))

(def idle-ms (* 30 60 1000))

(defn dir [] (session/runtime-dir))

(defn usage [dir]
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

(defn held [proc-root]
  (let [procs (try (filter #(re-matches #"\d+" (str (fs/file-name %))) (fs/list-dir proc-root)) (catch Exception _ []))
        link (fn [p] (try (str (fs/read-link p)) (catch Exception _ nil)))]
    (str/join "\n" (for [d procs]
                       (str (try (str/replace (slurp (str d "/cmdline")) "\u0000" " ") (catch Exception _ ""))
                            " " (link (str d "/cwd")) " "
                            (str/join " " (keep link (try (fs/list-dir (str d "/fd")) (catch Exception _ [])))))))))

(defn- singleton? [name]
  (boolean (or (re-matches #"com\.google\.Chrome\.[A-Za-z0-9]{6}" name)
              (re-matches #"\.X11-unix|\.ICE-unix" name))))

(defn- candidate-leftovers [dir now-ms]
  (let [cutoff (- now-ms idle-ms)]
    (vec (for [app (try (fs/list-dir (fs/path dir ".flatpak")) (catch Exception _ []))
               :let [tmp (fs/path app "tmp")]
               :when (fs/directory? tmp)
               e (try (fs/list-dir tmp) (catch Exception _ []))
               :let [name (str (fs/file-name e))]
               :when (and (not (singleton? name))
                          (< (mtime e) cutoff))]
           [e name]))))

(defn leftovers [dir held now-ms]
  (let [cands (candidate-leftovers dir now-ms)]
    (if (empty? cands)
      []
      (let [held-str (if (fn? held) (held) held)]
        (vec (for [[e name] cands
                   :when (not (str/includes? held-str name))]
               {:path (str e) :bytes (bytes-of e)}))))))

(defn facts
  ([] (facts (dir) "/proc"))
  ([dir proc-root]
   (when (fs/directory? dir)
     (let [l (leftovers dir #(held proc-root) (System/currentTimeMillis))]
       (merge {:dir dir :leftover-bytes (reduce + 0 (map :bytes l)) :leftover-count (count l)}
              (usage dir))))))
