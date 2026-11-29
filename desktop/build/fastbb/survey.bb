#!/usr/bin/env bb
;; Runs every check of desktop/build/checks/checks.edn that calls bb, once on
;; Babashka and once on fastbb, and compares their exits and times (T256).
;; fastbb gets the name bb through a directory of its own put first on PATH,
;; so shebang scripts and nested bb calls run on it too, and make gets
;; BB=that/bb. Usage:
;;   bb desktop/build/fastbb/survey.bb [--fbb PATH] [--only REGEX] [--slow]
;;                                     [--runtime fbb|both] [--out FILE.edn]
;; Prints one line per check and writes the results as EDN.
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.edn :as edn]
         '[clojure.string :as str])

(def root (str (fs/parent (fs/parent (fs/parent (fs/parent (fs/absolutize *file*)))))))

(defn arg [flag default]
  (or (second (drop-while #(not= flag %) *command-line-args*)) default))

(def fbb (arg "--fbb" (str (fs/which "fbb"))))
(def only (some-> (arg "--only" nil) re-pattern))
(def runtimes (if (= "fbb" (arg "--runtime" "both")) [:fbb] [:bb :fbb]))
(def out-file (arg "--out" "/tmp/fastbb-survey.edn"))

(def shim (str (fs/create-temp-dir {:prefix "fastbb-shim"})))
(fs/create-sym-link (fs/path shim "bb") fbb)

(defn uses-bb? [cmd] (re-find #"(^|[\s;&(])(bb|make lint)\b|\.bb\b|desktop/(bin|build)/" cmd))

(def commands
  (let [rules (:rules (edn/read-string (slurp (str root "/desktop/build/checks/checks.edn"))))]
    (->> rules
         (mapcat (fn [r] (concat (:checks r) (when (some #{"--slow"} *command-line-args*) (:slow r)))))
         distinct
         (filter uses-bb?)
         (remove #(str/starts-with? % "emacs "))
         (filter #(or (nil? only) (re-find only %))))))

(defn run [rt cmd]
  ;; FBB_ROUTE pins the runtime for everything the check starts through the
  ;; profile's bb-switch, so the Babashka column is Babashka even for
  ;; programs the route sends to fastbb.
  (let [env (if (= rt :fbb)
              {"PATH" (str shim ":" (System/getenv "PATH")) "FBB_ROUTE" "fastbb"}
              {"FBB_ROUTE" "bb"})
        cmd (cond-> cmd (= rt :fbb) (str/replace #"^make (\S+)" (str "make $1 BB=" shim "/bb")))
        t0 (System/nanoTime)
        r @(p/process {:dir root :extra-env env :out :string :err :out :in :string}
                      "timeout" "900" "bash" "-c" cmd)]
    {:exit (:exit r)
     :s (/ (Math/round (/ (- (System/nanoTime) t0) 1e7)) 100.0)
     :tail (let [o (:out r)] (subs o (max 0 (- (count o) 1500))))}))

(def results
  (vec (for [cmd commands]
         (let [rs (into {} (map (fn [rt] [rt (run rt cmd)]) runtimes))
               verdict (cond (= 1 (count rs)) (if (zero? (:exit (:fbb rs))) :pass :fail)
                             (= (:exit (:bb rs)) (:exit (:fbb rs))) (if (zero? (:exit (:fbb rs))) :pass :same-fail)
                             (zero? (:exit (:bb rs))) :fbb-fails
                             :else :bb-fails)]
           (println (format "%-10s %7s %7s  %s" (name verdict)
                            (some-> (:bb rs) :s) (:s (:fbb rs)) cmd))
           (flush)
           {:cmd cmd :verdict verdict :runs rs}))))

(spit out-file (with-out-str (clojure.pprint/pprint results)))
(println "wrote" out-file)
(System/exit (if (some #(= :fbb-fails (:verdict %)) results) 1 0))
