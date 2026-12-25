(ns skal.programs
  (:require [clojure.string :as str]
            [skal.state :as st])
  (:import [java.io File]))

(def ^:dynamic *recheck-ms* 500)

(defonce ^:private cache (atom nil))

(defn- dirs [path] (remove str/blank? (str/split path #":")))

(defn- stamp [path]
  (mapv (fn [^String d] (let [f (File. d)]
                          (when (.isDirectory f) [(.getCanonicalPath f) (.lastModified f)])))
        (dirs path)))

(defn- program? [^File f] (and (.canExecute f) (not (.isDirectory f))))

(defn scan
  [path n]
  (some (fn [^String d] (let [f (File. d ^String n)] (when (program? f) (str f)))) (dirs path)))

(defn scan-names
  [path]
  (into (sorted-set)
        (mapcat (fn [^String d] (for [^File f (.listFiles (File. d)) :when (program? f)] (.getName f))))
        (dirs path)))

(defn- current
  []
  (let [path (get @st/env "PATH" "")
        now (System/nanoTime)
        c @cache]
    (if (and c (= path (:path c)) (< (- now (:at c)) (* 1000000 *recheck-ms*)))
      c
      (let [s (stamp path)]
        (swap! cache (fn [c] (if (and c (= path (:path c)) (= s (:stamp c)))
                               (assoc c :at now)
                               {:path path :stamp s :at now :hits {}})))))))

(defn- remember!
  [c k v]
  (swap! cache (fn [x] (if (and (= (:path x) (:path c)) (= (:stamp x) (:stamp c))) (assoc-in x k v) x)))
  v)

(defn lookup
  "The path of the program named n on PATH, or nil. fresh, as running a
  command does, reads the disk even when n is remembered (about 20 us,
  against a fork of milliseconds): a chmod +x moves no folder's mtime, and
  the file it makes runnable may come before the one remembered."
  ([n] (lookup n false))
  ([n fresh]
   (let [c (current)]
     (if (and (not fresh) (contains? (:hits c) n))
       (get (:hits c) n)
       (remember! c [:hits n] (scan (:path c) n))))))

(defn names
  []
  (let [c (current)]
    (or (:names c) (remember! c [:names] (scan-names (:path c))))))

(defn hash-table
  "hash: the programs the shell has looked up, as {:name :path}, :path nil
  for a name that is not on PATH. hash -r forgets them and the names Tab
  offers, as bash's hash -r and zsh's rehash do."
  [& args]
  (if (some #{"-r"} args)
    (do (reset! cache nil) [])
    (for [[n p] (sort (:hits (current)))] {:name n :path p})))
