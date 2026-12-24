#!/usr/bin/env snabb
;; T445: run a distilled Router-triage GGUF on the laptop (llama.cpp, CPU) over
;; the held-out split, and compare its picks with the Router's (Claude's).
;;   snabb eval/colab/router/local.bb MODEL.gguf DATASET.jsonl [--out FILE.json] [--threads 4] [--limit N]
;; A grammar limits each answer to that row's options (new, none, the candidate
;; thread ids), as the notebook's scoring does. Starts its own llama-server
;; through `guix shell llama-cpp` on a free port and stops it after.
(require '[babashka.fs :as fs]
         '[babashka.http-client :as http]
         '[babashka.process :as p]
         '[cheshire.core :as json]
         '[clojure.string :as str])

(def args (vec *command-line-args*))
(defn opt [k d] (or (second (drop-while #(not= k %) args)) d))
(def positional (remove #(str/starts-with? % "--") (remove #{(opt "--out" nil) (opt "--threads" nil) (opt "--limit" nil)} args)))
(def model (first positional))
(def dataset (second positional))
(when-not (and model dataset) (println "usage: local.bb MODEL.gguf DATASET.jsonl [--out FILE.json] [--threads 4] [--limit N]") (System/exit 2))
(def port (with-open [s (java.net.ServerSocket. 0)] (.getLocalPort s)))
(def url (str "http://127.0.0.1:" port))

(defn grammar [options]
  (str "root ::= \" \" (" (str/join " | " (map #(str "\"" % "\"") options)) ")"))

(defn ask [row]
  (let [t (System/nanoTime)
        r (http/post (str url "/completion")
                     {:body (json/generate-string {:prompt (:prompt row) :grammar (grammar (:options row))
                                                   :n_predict 8 :temperature 0 :cache_prompt true})
                      :headers {"content-type" "application/json"} :timeout 120000})]
    {:outbox (:outbox row) :label (:label row)
     :pred (str/trim (:content (json/parse-string (:body r) true)))
     :ms (quot (- (System/nanoTime) t) 1000000)}))

(def server (p/process {:out :string :err :string}
                       "guix" "shell" "llama-cpp" "--" "llama-server" "-m" model "--port" (str port)
                       "-c" "4096" "-t" (opt "--threads" "4") "-np" "1"))
(try
  (loop [n 0]
    (when-not (try (= 200 (:status (http/get (str url "/health") {:throw false}))) (catch Exception _ false))
      (when (> n 300) (throw (ex-info "llama-server did not come up" {})))
      (Thread/sleep 1000) (recur (inc n))))
  (let [rows (->> (str/split-lines (slurp dataset)) (map #(json/parse-string % true)) (filter #(= "test" (:split %)))
                  (take (parse-long (opt "--limit" "100000"))))
        res (vec (for [r rows] (let [a (ask r)] (print (if (= (:pred a) (:label a)) "." "x")) (flush) a)))
        kind #(if (str/starts-with? % "T") "thread" %)
        acc (fn [xs] (if (seq xs) (double (/ (count (filter #(= (:pred %) (:label %)) xs)) (count xs))) 0.0))
        ms (sort (map :ms res))
        summary {:model (str (fs/file-name model)) :n (count res) :acc (acc res)
                 :per-kind (into (sorted-map) (for [[k xs] (group-by (comp kind :label) res)] [k {:n (count xs) :acc (acc xs)}]))
                 :median-ms (nth ms (quot (count ms) 2)) :p90-ms (nth ms (long (* 0.9 (dec (count ms)))))
                 :preds res}]
    (println)
    (println (json/generate-string (dissoc summary :preds) {:pretty true}))
    (when-let [o (opt "--out" nil)] (spit o (json/generate-string summary {:pretty true}))))
  (finally (p/destroy-tree server)))
