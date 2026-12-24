#!/usr/bin/env snabb
;; T445: distil the Router's triage into a small model on a Colab GPU, end to end.
;;   snabb eval/colab/router/run.bb [--gpu L4,T4] [--models Qwen/Qwen3-0.6B,...]
;;                                 [--export Qwen/Qwen3-1.7B] [--limit N] [--out DIR] [--wait 45] [--keep]
;; Builds the dataset (dataset.bb), opens a Colab session, uploads it with
;; router-distill.ipynb, runs the notebook there as a detached process (a long
;; `colab exec` loses its websocket), tails its progress.txt with short execs,
;; brings back results.json, the executed notebook and the exported GGUF,
;; records the compute units used in spend.edn, and releases the VM unless --keep.
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[cheshire.core :as json]
         '[clojure.string :as str])

(def here (str (fs/parent (fs/real-path *file*))))
(def args (vec *command-line-args*))
(defn opt [k d] (or (second (drop-while #(not= k %) args)) d))
(def gpus (str/split (opt "--gpu" "L4,T4") #",")) ; tried in turn until --wait minutes pass
(def wait-ms (* 60000 (parse-long (opt "--wait" "45"))))
(def gpu (atom nil))
(def out (str (fs/absolutize (opt "--out" "router-run"))))
(def session-name (atom nil))
(def endpoint (atom nil)) ; the VM's name on the server, which outlives a lost local session
(defn session [] @session-name)
(def env {"ROUTER_MODELS" (opt "--models" "Qwen/Qwen3-0.6B,Qwen/Qwen3-1.7B,Qwen/Qwen3-4B")
          "ROUTER_EXPORT" (opt "--export" "Qwen/Qwen3-1.7B")
          "ROUTER_LIMIT" (opt "--limit" "0")
          "PYTHONUNBUFFERED" "1"})

(defn colab [& xs] (apply p/shell {:continue true :out :string :err :out} "colab" xs))
(defn colab-within
  "colab with a deadline: `colab new` can wait forever on a busy backend."
  [ms & xs]
  (let [pr (apply p/process {:out :string :err :out} "colab" xs)
        r (deref pr ms nil)]
    (or r (do (p/destroy-tree pr) {:exit 124 :out (str "colab " (first xs) " timed out\n")}))))
(defn colab! [& xs]
  (let [r (apply colab xs)]
    (print (:out r)) (flush)
    (when-not (zero? (:exit r)) (throw (ex-info (str "colab " (first xs) " failed") {})))
    (:out r)))
(defn remote
  "Runs Python on the VM's kernel; nil when the connection drops or hangs."
  [code]
  (let [f (str (fs/create-temp-file {:suffix ".py"}))]
    (spit f code)
    ;; After "Connection was lost" an exec can hang for good: give it two minutes.
    (let [r (colab-within 120000 "exec" "-s" (session) "--timeout" "60" "-f" f)]
      (fs/delete f)
      (when (and (zero? (:exit r)) (not (str/includes? (:out r) "Connection was lost"))) (:out r)))))
(defn balance []
  (some->> (:out (colab "usage")) (re-find #"balance: ([\d.]+)") second parse-double))

(def launch
  (str "import os, subprocess, json\n"
       "env = dict(os.environ, **json.loads(" (json/generate-string (json/generate-string env)) "))\n"
       "os.makedirs('/content/out', exist_ok=True)\n"
       ;; A retry after a dropped connection must not start a second run.
       "if not os.path.exists('/content/out/log.txt'): subprocess.Popen('jupyter nbconvert --to notebook --execute --ExecutePreprocessor.timeout=-1 '"
       "'/content/router-distill.ipynb --output /content/out/router-distill.ipynb > /content/out/log.txt 2>&1; '"
       "'echo EXIT $? >> /content/out/progress.txt', shell=True, env=env, start_new_session=True)\n"
       "print('launched')\n"))

(defn progress []
  (remote "print(open('/content/out/progress.txt').read() if __import__('os').path.exists('/content/out/progress.txt') else '')"))

(fs/create-dirs out)
(p/shell "snabb" (str here "/dataset.bb") (str out "/router-dataset.jsonl"))
(def before (balance))
(def t0 (System/currentTimeMillis))
(println "balance before:" before "units")

(defn open!
  "A session whose file API answers. Colab often has no capacity (503), and some
  VMs come up READY but answer every request with 404 (asia-east1 L4s, T445):
  release those and try the next GPU, pausing a minute after each round."
  []
  (loop [[g & more] (cycle gpus) n 1]
    (when (and (> n 1) (= g (first gpus))) (Thread/sleep 60000))
    (let [s (str "router-" (System/currentTimeMillis))]
      (reset! gpu g)
      (reset! session-name s)
      (println "opening a" g "session" s)
      (let [made (colab-within 180000 "new" "-s" s "--gpu" g)
            _ (print (:out made))
            _ (reset! endpoint (some->> (:out (colab "sessions")) (re-find (re-pattern (str "\\[" s "\\] (\\S+)"))) second))
            up (and (zero? (:exit made))
                    (some #(do (when (pos? %) (Thread/sleep 10000)) (zero? (:exit (colab "ls" "-s" s "content")))) (range 4)))]
        (cond up s
              (< (- (System/currentTimeMillis) t0) wait-ms)
              (do (println "no working" g "VM; releasing it")
                  (when @endpoint (colab "stop" "-s" @endpoint))
                  (reset! endpoint nil)
                  (recur more (inc n)))
              :else (throw (ex-info (str "no working VM among " (str/join "," gpus)) {})))))))

(try
  (open!)
  (colab! "upload" "-s" (session) (str out "/router-dataset.jsonl") "content/router-dataset.jsonl")
  (colab! "upload" "-s" (session) (str here "/router-distill.ipynb") "content/router-distill.ipynb")
  (loop [n 0] (when-not (remote launch) (if (< n 3) (recur (inc n)) (throw (ex-info "could not launch" {})))))
  ;; Poll; a short exec each minute also keeps the session from idling out.
  (loop [shown 0]
    (Thread/sleep 60000)
    (let [lines (some-> (progress) str/split-lines)
          lines (when lines (vec (filter #(re-find #"^\s*\d+s |^EXIT" %) lines)))]
      (doseq [l (drop shown lines)] (println l))
      (flush)
      (when-not (some #(str/starts-with? % "EXIT") lines)
        (recur (max shown (count lines))))))
  (doseq [f ["results.json" "router-distill.ipynb" "log.txt"]]
    (colab "download" "-s" (session) (str "content/out/" f) (str out "/" f)))
  (doseq [g (distinct (re-seq #"[\w.-]+\.gguf" (:out (colab "ls" "-s" (session) "content/out"))))]
    (colab! "download" "-s" (session) (str "content/out/" g) (str out "/" g)))
  (finally
    (when-not (some #{"--keep"} args) (colab "stop" "-s" (or @endpoint (session))))
    (let [after (balance) mins (/ (- (System/currentTimeMillis) t0) 60000.0)]
      (spit (str out "/spend.edn") (pr-str {:gpu @gpu :minutes (Math/round mins) :before before :after after
                                             :units (when (and before after) (- before after))}))
      (println (format "%.0f min on %s; balance %s -> %s units" mins @gpu before after)))))
