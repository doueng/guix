(require '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.string :as str])

(def snabb (or (first *command-line-args*) "build/snabb"))

(let [root (str (fs/create-temp-dir {:prefix "mkdirs-race"}))
      prog (str "(require '[babashka.fs :as fs]) (let [r " (pr-str root) "] (dotimes [i 40] (fs/create-dirs (str r \"/r\" i \"/a/b/c/d/e\"))))")
      kids (doall (for [_ (range 6)] (p/process [snabb "-e" prog] {:out :string :err :string})))
      errs (vec (keep (fn [k] (let [{:keys [exit err]} @k] (when-not (zero? exit) (str/join " " (filter #(re-find #"^(Type|Message):" %) (str/split-lines err)))))) kids))]
  (fs/delete-tree root)
  (let [ok? (empty? errs)]
    (println (if ok? "ok  " "FAIL") "fs/create-dirs races with itself across processes" (if ok? "" (pr-str (take 3 errs))))
    (System/exit (if ok? 0 1))))
