#!/usr/bin/env snabb
(load-file (str (babashka.fs/parent *file*) "/common.clj"))
(require '[checks.common :as c] '[babashka.fs :as fs] '[clojure.string :as str] '[babashka.process :as p])

(defn slug [name] (str/replace (str/lower-case name) #"\s+" "-"))

(defn named [rules names]
  (let [wanted (map slug (str/split names #","))]
    (filter (fn [r] (some #(str/starts-with? (slug (:name r)) %) wanted)) rules)))

(def command-stamp c/command-stamp)

(defn- heavy-serial-cmd? [cmd]
  (boolean (re-find #"\b(make\s+(build|home|system|switch|gc)|guix\s+(build|home|system)|bombadil)\b" (str cmd))))

(defn- run-one! [rules files no-cache? capture? cmd]
  (let [cacheable? (and (not no-cache?) (c/cacheable? rules cmd))
        stamp-name (when cacheable? (command-stamp rules files cmd))
        cached? (and stamp-name (fs/exists? (c/stamp-path stamp-name)))]
    (if cached?
      {:cmd cmd :ok? true :cached? true}
      (let [opts (cond-> {:dir c/root :env (c/hermetic-env) :continue true}
                   capture? (assoc :out :string :err :out))
            {:keys [exit out]} (p/shell opts "sh" "-c" cmd)]
        (when (and (zero? exit) stamp-name)
          (c/write-stamp! stamp-name "test-" 200))
        {:cmd cmd :ok? (zero? exit) :out out}))))

(defn run-checks! [rules cmds {:keys [no-cache?]}]
  (let [files (when-not no-cache?
                (filter #(fs/regular-file? (str c/root "/" %)) (c/tracked-files)))
        lint-cmds (filter #(= "make lint" %) cmds)
        rest-cmds (remove #(= "make lint" %) cmds)
        ;; Run make lint first (fail-fast), then parallelize independent light/medium
        ;; checks (up to 3 at once), then run heavy/build checks sequentially.
        lint-failed (doall
                     (for [cmd lint-cmds
                           :let [r (do (println (str "\n==> " cmd))
                                       (run-one! rules files no-cache? false cmd))]
                           :when (not (:ok? r))]
                       cmd))]
    (if (seq lint-failed)
      lint-failed
      (let [par-cmds (vec (remove heavy-serial-cmd? rest-cmds))
            ser-cmds (vec (filter heavy-serial-cmd? rest-cmds))
            sem (java.util.concurrent.Semaphore. 3)
            par-results (if (<= (count par-cmds) 1)
                          (mapv (fn [cmd]
                                  (let [r (run-one! rules files no-cache? false cmd)]
                                    (when (:cached? r) (println (str "\n==> " cmd " (cached)")))
                                    r))
                                par-cmds)
                          (mapv deref
                                (mapv (fn [cmd]
                                        (future
                                          (.acquire sem)
                                          (try
                                            (let [r (run-one! rules files no-cache? true cmd)]
                                              (locking *out*
                                                (println (str "\n==> " cmd (when (:cached? r) " (cached)")))
                                                (when (seq (:out r)) (print (:out r)) (flush)))
                                              r)
                                            (finally (.release sem)))))
                                      par-cmds)))
            par-failed (mapv :cmd (remove :ok? par-results))
            ser-failed (vec (for [cmd ser-cmds
                                  :let [_ (println (str "\n==> " cmd))
                                        r (run-one! rules files no-cache? false cmd)]
                                  :when (not (:ok? r))]
                              cmd))]
        (into par-failed ser-failed)))))

(when (= *file* (System/getProperty "babashka.file"))
  (let [args *command-line-args*
        flag (fn [f] (some #{f} args))
        run? (flag "--run")
        slow? (flag "--slow")
        no-cache? (or (flag "--no-cache") (some? (not-empty (System/getenv "NOCACHE"))))
        only (second (drop-while #(not= "--only" %) args))
        rev (or (last (remove #(or (str/starts-with? % "--") (= % only)) args)) "@")
        rules (c/rules)
        changed (when-not (or only (flag "--all")) (c/changed-files rev))
        hits (cond only (named rules only)
                   (flag "--all") rules
                   :else (distinct (mapcat #(c/matching-rules rules %) changed)))
        uncovered (remove #(seq (c/matching-rules rules %)) changed)
        checks (distinct (mapcat :checks hits))
        slow (remove (set checks) (distinct (mapcat :slow hits)))]
    (when (and only (empty? hits))
      (println (str "No checks.edn rule starts with " only ". Rules: " (str/join ", " (map (comp slug :name) rules))))
      (System/exit 2))
    (when (and (not only) (not (flag "--all")) (empty? changed))
      (println (str "No files changed in " rev ". Pass a revision, such as make test REV=@-."))
      (System/exit 0))
    (println (str (if changed (str (count changed) " file(s) changed in " rev "; rules: ") "Rules: ")
                  (str/join ", " (map (comp slug :name) hits))))
    (println "Checks:")
    (doseq [cmd (distinct (cons "make lint" checks))] (println "  " cmd))
    (when (seq slow)
      (println (if slow? "Slow checks:" "Slow checks (make verify):"))
      (doseq [cmd slow] (println "  " cmd)))
    (when (seq uncovered)
      (println "No rule covers these files; add one to desktop/build/checks/checks.edn if they can break:")
      (doseq [f uncovered] (println "  " f)))
    (when run?
      (let [cmds (distinct (concat ["make lint"] checks (when slow? slow)))
            failed (run-checks! rules cmds {:no-cache? no-cache?})]
        (println)
        (if (seq failed)
          (do (println "FAILED:") (doseq [cmd failed] (println "  " cmd)) (System/exit 1))
          (println "All checks passed."))))))
