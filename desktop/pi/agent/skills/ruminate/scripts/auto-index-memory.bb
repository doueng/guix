#!/usr/bin/env snabb
;; Deterministic bare-wikilink index builder adapted from brainmaxxing's auto-index-brain.sh.
;; Usage: auto-index-memory.bb <DIR>
;; Rebuilds <DIR>/index.md from all *.md files under <DIR> (excluding index.md)
;; with zero LLM-generated prose; exits fast when nothing drifted.

(ns ruminate.auto-index
  (:require [babashka.fs :as fs]
            [clojure.string :as str]))

(defn disk-links [root]
  (->> (fs/glob root "**.md")
       (filter fs/regular-file?)
       (map #(str (fs/relativize root %)))
       (remove #(= "index.md" %))
       (map #(str/replace % #"\.md$" ""))
       sort
       vec))

(defn indexed-links [index-path]
  (if (fs/exists? index-path)
    (->> (re-seq #"\[\[([^\]]+)\]\]" (slurp (str index-path)))
         (map second)
         sort
         vec)
    []))

(defn render-index [links]
  (let [grouped (group-by #(let [parts (str/split % #"/" 2)]
                             (if (= 2 (count parts)) (first parts) "root"))
                          links)
        sections (concat (when (seq (get grouped "root")) [["General" (get grouped "root")]])
                         (for [[k vs] (sort-by key (dissoc grouped "root"))]
                           [(str/capitalize k) vs]))]
    (str "# Memory Index\n"
         (str/join
          (for [[title vs] sections]
            (str "\n## " title "\n"
                 (str/join (for [v vs] (str "- [[" v "]]\n")))))))))

(defn sync-index! [root]
  (let [idx (fs/path root "index.md")
        disk (disk-links root)
        cur (indexed-links idx)]
    (if (and (fs/exists? idx) (= disk cur))
      {:changed? false :count (count disk)}
      (do (spit (str idx) (render-index disk))
          {:changed? true :count (count disk)}))))

(when (= *file* (System/getProperty "babashka.file"))
  (let [[arg] *command-line-args*]
    (cond
      (or (nil? arg) (= "-h" arg) (= "--help" arg))
      (do (println "Usage: auto-index-memory.bb <DIR>")
          (System/exit (if arg 0 2)))

      (not (fs/directory? arg))
      (do (binding [*out* *err*] (println "auto-index-memory: not a directory:" arg))
          (System/exit 1))

      :else
      (let [{:keys [changed? count]} (sync-index! arg)]
        (println (str "auto-index-memory: " (if changed? "updated" "up-to-date") " (" count " links)"))))))
