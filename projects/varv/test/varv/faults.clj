(ns varv.faults
  "Planted faults: a fault names a line of a source file by its text and a
  form on it to replace, and `plant!` rewrites the copy of that file under a
  scratch directory so the replacement runs only while the VARV_FAULTS
  environment variable (comma-separated) names the fault. One planted copy so
  serves every fault and, with VARV_FAULTS empty, the unchanged code.
  dev/faults.bb scores wf's gates with it, and sim_test the simulation."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]))

(defn- one-form?
  "Whether S reads as exactly one form."
  [s]
  (try (= 1 (count (read-string (str "[" s "]"))))
       (catch Exception _ false)))

(defn- occurrences [s sub]
  (loop [i 0 n 0]
    (let [j (str/index-of s sub i)]
      (if j (recur (inc j) (inc n)) n))))

(defn guard
  "The form FAULT's :from becomes: its :to while VARV_FAULTS names it."
  [{:keys [name from to]}]
  (str "(if (contains? (set (.split (str (System/getenv \"VARV_FAULTS\")) \",\")) " (pr-str name) ") " to " " from ")"))

(defn problems
  "Why each fault in FAULTS no longer plants cleanly into the files under DIR: its
  line must match exactly one line, its :from occur once on it and both forms read."
  [dir faults]
  (concat
   (for [[n c] (frequencies (map :name faults)) :when (> c 1)] (str n ": named twice"))
   (for [{:keys [name file line from to]} faults
         :let [f (fs/path dir file)
               hits (when (fs/exists? f) (filter #(str/includes? % line) (str/split-lines (slurp (str f)))))
               why (cond (not (fs/exists? f)) (str file " is gone")
                         (not= 1 (count hits)) (str "its line matches " (count hits) " lines of " file)
                         (not= 1 (occurrences (first hits) from)) (str ":from occurs " (occurrences (first hits) from) " times on its line")
                         (not (one-form? from)) ":from is not one form"
                         (not (one-form? to)) ":to is not one form")]
         :when why]
     (str name ": " why))))

(defn plant!
  "Rewrite each fault's line under DIR so its :from runs as :to while VARV_FAULTS names it."
  [dir faults]
  (doseq [[file fs*] (group-by :file faults)
          :let [f (str (fs/path dir file))]]
    (spit f (str (str/join "\n" (for [l (str/split-lines (slurp f))]
                                   (reduce (fn [l {:keys [line from] :as fault}]
                                             (if (str/includes? l line) (str/replace-first l from (guard fault)) l))
                                           l fs*)))
                 "\n"))))
