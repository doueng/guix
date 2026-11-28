#!/usr/bin/env bb
;; Startup and memory of a rollout stage's commands on Babashka and on fastbb
;; (T256), through one bb, so both pay the router: median wall time and peak
;; RSS over RUNS runs (hyperfine), and for a stage with services the private
;; memory of each running process.
;;   bb desktop/build/fastbb/measure.bb STAGE [--bb PATH] [--runs N] [--out FILE]
;; STAGE is 1 (short scripts and make tasks), or `idle` (the private memory
;; of every bb process running now, by what it runs). Writes EDN to --out,
;; default /tmp/fastbb-measure-STAGE.edn, and prints a table.
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[cheshire.core :as json]
         '[clojure.string :as str])

(def root (str (fs/parent (fs/parent (fs/parent (fs/parent (fs/absolutize *file*)))))))
(defn arg [flag default] (or (second (drop-while #(not= flag %) *command-line-args*)) default))
(def stage (first *command-line-args*))
(def bb (arg "--bb" (str (fs/path (System/getenv "HOME") ".guix-home/profile/bin/bb"))))
(def runs (parse-long (arg "--runs" "10")))
(def out (arg "--out" (str "/tmp/fastbb-measure-" stage ".edn")))

(def stages
  ;; [label command], each run from the repo root with bb as the switch.
  {"1" [["bb -e nil" [bb "-e" "nil"]]
        ["wf status" [bb "desktop/bin/wf" "status"]]
        ["stale --help" [bb "desktop/bin/stale" "--help"]]
        ["rexctl --help" [bb "desktop/bin/rexctl" "--help"]]
        ["checks affected (list)" [bb "desktop/build/checks/affected.bb" "@"]]
        ["parinfer check, every file" [bb "desktop/build/checks/parinfer.bb"]]
        ["lint.bb (make lint)" [bb "desktop/build/checks/lint.bb"]]]})

(defn quote-cmd [argv] (str/join " " (map #(if (re-find #"[^\w/.:@=-]" %) (str "'" % "'") %) argv)))

(defn hyperfine [runtime argv n]
  (let [f (str (fs/create-temp-file {:suffix ".json"}))]
    (p/shell {:dir root :out :string :err :string :extra-env {"FBB_ROUTE" runtime}}
             "hyperfine" "-N" "-w" "1" "-r" (str n) "-i" "--export-json" f (quote-cmd argv))
    (let [r (first (:results (json/parse-string (slurp f) true)))
          ms (sort (map #(* 1000 (get-in % [:time_wall_clock :value])) (:measurements r)))
          rss (map #(/ (get-in % [:memory_peak_resident :value]) 1048576.0) (:measurements r))]
      (fs/delete f)
      {:median-ms (nth ms (quot (count ms) 2)) :peak-mb (apply max rss)
       :exit-codes (frequencies (:exit_codes r))})))

(defn private-mb [pid]
  (let [s (try (slurp (str "/proc/" pid "/smaps_rollup")) (catch Exception _ ""))
        kb (fn [k] (or (some-> (re-find (re-pattern (str "(?m)^" k ":\\s+(\\d+)")) s) second parse-long) 0))]
    (/ (+ (kb "Private_Clean") (kb "Private_Dirty")) 1024.0)))

(defn bb-procs []
  (for [d (fs/list-dir "/proc")
        :let [pid (str (fs/file-name d))]
        :when (re-matches #"\d+" pid)
        :let [comm (str/trim (try (slurp (str d "/comm")) (catch Exception _ "")))
              argv (try (remove str/blank? (str/split (slurp (str d "/cmdline")) #"\x00")) (catch Exception _ nil))
              exe (try (str (fs/read-link (str d "/exe"))) (catch Exception _ ""))]
        :when (= "bb" comm)]
    {:pid pid :runtime (if (str/includes? exe "fastbb") :fastbb :bb)
     :what (str/join " " (take 6 (rest argv))) :private-mb (private-mb pid)}))

(defn fmt [x] (if (number? x) (format "%.1f" (double x)) (str x)))

(cond
  (= stage "idle")
  (let [ps (sort-by :what (bb-procs))]
    (doseq [{:keys [pid runtime what private-mb]} ps]
      (println (format "%7s %-6s %7s MB  %s" pid (name runtime) (fmt private-mb) what)))
    (doseq [[rt xs] (group-by :runtime ps)]
      (println (format "%-6s %d processes, %s MB private" (name rt) (count xs) (fmt (reduce + (map :private-mb xs))))))
    (spit out (pr-str (vec ps))))

  (stages stage)
  (let [rows (vec (for [[label argv] (stages stage)]
                    (let [b (hyperfine "bb" argv runs) f (hyperfine "fastbb" argv runs)]
                      (println (format "%-28s bb %8s ms %6s MB   fastbb %8s ms %6s MB   %5sx faster, %5sx less"
                                       label (fmt (:median-ms b)) (fmt (:peak-mb b)) (fmt (:median-ms f)) (fmt (:peak-mb f))
                                       (fmt (/ (:median-ms b) (:median-ms f))) (fmt (/ (:peak-mb b) (:peak-mb f)))))
                      (flush)
                      {:label label :argv argv :bb b :fastbb f})))]
    (spit out (pr-str rows))
    (println "wrote" out))

  :else (do (println "usage: measure.bb 1|idle [--bb PATH] [--runs N] [--out FILE]") (System/exit 2)))
