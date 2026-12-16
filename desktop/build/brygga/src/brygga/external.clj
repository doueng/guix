(ns brygga.external
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [brygga.names :as names]))

(def programs (set (keys names/own-window)))

(defn claims-dir []
  (or (System/getenv "REX_CHROME_CLAIMS")
      (str (or (System/getenv "XDG_RUNTIME_DIR") (System/getProperty "java.io.tmpdir")) "/rex-chrome")))

(defn- alive? [pid] (boolean (some-> pid long (java.lang.ProcessHandle/of) (.orElse nil) (.isAlive))))

(defn read-claims [dir]
  (if (fs/directory? dir)
    (into {} (for [f (fs/glob dir "*.edn")
                   :let [c (try (edn/read-string (slurp (str f))) (catch Exception _ nil))]
                   :when (and (map? c) (:block c) (:address c) (alive? (:pid c)))]
               [(:block c) (str (:address c))]))
    {}))

(defn own-window? [info]
  (let [fg (:fg info)]
    (boolean (some #(programs (some-> % str fs/file-name str (str/replace #"\.clj$" "")))
                   [(:argv0 fg) (:script fg) (:name fg)]))))

(defn undecided? [info]
  (let [fg (:fg info)
        prog (some-> (or (not-empty (:argv0 fg)) (:name fg)) str fs/file-name str)]
    (or (empty? fg) (and (#{"bb" "env"} prog) (nil? (:script fg))))))

(defn split-want [want claims own?]
  (let [ext? #(or (contains? claims %) (own? %))]
    [(vec (remove ext? want)) (vec (filter ext? want))]))
