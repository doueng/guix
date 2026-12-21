#!/usr/bin/env snabb
;; Planted faults, scored (after rattle's antt/tools/statement-faults).
;; dev/faults.edn lists faults in one varv core, each found by its line's text.
;; This copies the checkout to a scratch directory and plants every fault there,
;; each dormant until VARV_FAULTS (comma-separated) names it. It runs the listed
;; test namespaces once with none, which must pass, then once per fault, and
;; prints which tests catch each. A fault no test catches fails the run.
;;
;;   snabb dev/faults.bb              the full run (check.sh --slow)
;;   snabb dev/faults.bb --self-test  each fault's line, form and plant still match (check.sh)
;;   snabb dev/faults.bb NAME...      only these faults
(require '[babashka.classpath :as cp] '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.edn :as edn] '[clojure.string :as str])

(def root (str (fs/parent (fs/parent (fs/real-path *file*)))))
(cp/add-classpath (str (fs/path root "test")))
(require '[varv.faults :refer [guard plant! problems]])
(def spec (edn/read-string (slurp (str (fs/path root "dev" "faults.edn")))))
(def args *command-line-args*)

(defn- copy-tree [dst]
  (fs/copy-tree root dst {:replace-existing true})
  (doseq [d [".jj" ".git"]] (fs/delete-tree (fs/path dst d))))

(defn- runner-code [nss]
  (str "(require 'clojure.test " (str/join " " (map #(str "'" %) nss)) ")"
       "(def caught (atom (sorted-set)))"
       "(let [orig clojure.test/report]"
       "  (binding [clojure.test/report (fn [m] (when (#{:fail :error} (:type m))"
       "                                        (swap! caught conj (str (symbol (first clojure.test/*testing-vars*)))))"
       "                                      (orig m))]"
       "    (apply clojure.test/run-tests '" (pr-str (vec nss)) ")))"
       "(println \"CAUGHT\" (pr-str (vec @caught)))"))

(defn- run-tests
  "The tests that fail in DIR with VARV_FAULTS=NAME (nil: none), or :timeout."
  [dir name]
  (let [{:keys [exit out err]} (p/shell {:dir dir :out :string :err :string :continue true
                                         :extra-env {"VARV_FAULTS" (or name "")}}
                                        "timeout" "300" "bb" "-e" (runner-code (:tests spec)))
        line (some #(when (str/starts-with? % "CAUGHT ") %) (str/split-lines out))]
    (cond (= 124 exit) :timeout
          line (edn/read-string (subs line 7))
          :else [(str "no result (exit " exit "): " (subs (str err) 0 (min 400 (count (str err)))))])))

(defn- planted-problems
  "Why the planted copy under DIR is wrong: a fault whose guard is missing, or a
  file that no longer loads (src/ on the classpath, every fault dormant)."
  [dir faults]
  (for [file (distinct (map :file faults))
        :let [f (str (fs/path dir file))
              missing (remove #(str/includes? (slurp f) (guard %)) (filter #(= file (:file %)) faults))
              {:keys [exit err]} (p/shell {:dir dir :out :string :err :string :continue true :extra-env {"VARV_FAULTS" ""}}
                                          "bb" "-cp" (str (fs/path dir "src")) "-e" (str "(load-file " (pr-str f) ")"))]
        :when (or (seq missing) (not (zero? exit)))]
    (str file ": " (if (seq missing)
                      (str "not planted: " (str/join ", " (map :name missing)))
                      (str "does not load once planted: " (first (str/split-lines (str err))))))))

(defn self-test []
  (let [dir (str (fs/create-temp-dir {:prefix "varv-faults"}))
        faults (:faults spec)]
    (try
      (let [ps (problems root faults)
            ps (if (seq ps)
                 ps
                 (do (fs/copy-tree (fs/path root "src") (fs/path dir "src"))
                     (plant! dir faults)
                     (planted-problems dir faults)))]
        (if (seq ps)
          (do (run! #(println "faults:" %) ps) (System/exit 1))
          (println "faults: all" (count faults) "faults plant cleanly")))
      (finally (fs/delete-tree dir)))))

(defn full-run [names]
  (let [dir (str (fs/create-temp-dir {:prefix "varv-faults"}))
        faults (cond->> (:faults spec) (seq names) (filter #((set names) (:name %))))]
    (try
      (when-let [ps (seq (problems root faults))]
        (run! #(println "faults:" %) ps) (System/exit 1))
      (copy-tree dir)
      (plant! dir faults)
      (let [base (run-tests dir nil)]
        (when (seq base)
          (println "faults: the tests fail with no fault active:" (pr-str base))
          (System/exit 1)))
      (let [rows (doall (for [{:keys [name]} faults]
                          (let [t0 (System/currentTimeMillis)
                                caught (run-tests dir name)]
                            (println (format "%-28s %5.1f s  %s" name (/ (- (System/currentTimeMillis) t0) 1000.0)
                                             (cond (= :timeout caught) "caught (timed out)"
                                                   (seq caught) (str "caught by " (str/join ", " caught))
                                                   :else "SURVIVED")))
                            (flush)
                            [name caught])))
            survived (map first (filter #(and (not= :timeout (second %)) (empty? (second %))) rows))]
        (println (str "faults: " (- (count rows) (count survived)) "/" (count rows) " caught"
                      (when (seq survived) (str "; survived: " (str/join ", " survived)))))
        (when (seq survived) (System/exit 1)))
      (finally (fs/delete-tree dir)))))

(if (some #{"--self-test"} args)
  (self-test)
  (full-run args))
