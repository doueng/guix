(ns varv.runs
  "A conversation's run tree in runs.jsonl, after LangSmith. A trace is one
  user turn. Its turn run's id is the trace id, and the turn's llm and tool
  runs are its children. Runs point into messages.jsonl by index
  and tool_call_id instead of copying content."
  (:require [babashka.fs :as fs]
            [varv.conversation :as conversation]
            [varv.facts :as vfacts]
            [cheshire.core :as json]
            [clojure.string :as str]))

(defn- runs-file [dir] (conversation/file dir :runs))

(def ^:private lock
  "Claude Code's bridge runs tools on other threads, so appends take turns."
  (Object.))

(declare token-equivalents)

(defn append!
  "Append RUN, which started at START-MS, with its :start instant and :ms."
  [dir start-ms run]
  (let [now (System/currentTimeMillis)
        run (assoc run :start (str (java.time.Instant/ofEpochMilli start-ms)) :ms (- now start-ms))]
    (locking lock
      (fs/create-dirs dir)
      (spit (runs-file dir) (str (json/generate-string run) "\n") :append true))
    (vfacts/mirror-run! dir run (when (= "llm" (str (:kind run)))
                                  (when-let [u (:usage run)] (token-equivalents u))))
    run))

(defn load-runs [dir]
  (let [f (runs-file dir)]
    (if (fs/exists? f)
      (->> (fs/read-all-lines f) (remove str/blank?) (mapv #(json/parse-string % true)))
      [])))

(defn token-equivalents
  "What usage record U (:input :cached :written :output) costs in Opus
  input-token equivalents, matching Anthropic's list prices (T416): fresh input
  1, cache reads 0.05, 1h cache writes 2, output 5."
  [{:keys [input cached written output]}]
  (let [input (or input 0) cached (or cached 0) written (or written 0)]
    (+ (max 0 (- input cached written)) (* 0.05 cached) (* 2 written) (* 5 (or output 0)))))

(defn last-llm
  "The last llm run recorded in DIR as {:input n :at-ms epoch-ms}, or nil."
  [dir]
  (let [f (runs-file dir)]
    (when (fs/exists? f)
      (try
        (let [last-rec (reduce (fn [acc line]
                                 (if (str/includes? line "\"llm\"")
                                   (if-let [r (try (json/parse-string line true) (catch Exception _ nil))]
                                     (if (and (= "llm" (:kind r)) (get-in r [:usage :input])) r acc)
                                     acc)
                                   acc))
                               nil (fs/read-all-lines f))]
          (when last-rec
            (let [start-ms (try (.toEpochMilli (java.time.Instant/parse (:start last-rec))) (catch Exception _ nil))]
              {:input (get-in last-rec [:usage :input])
               :at-ms (when start-ms (+ start-ms (long (or (:ms last-rec) 0))))})))
        (catch Exception _ nil)))))

(defn chain-teq
  "Total token-equivalents across DIR's whole rollover chain."
  [dir]
  (if-not (and dir (fs/exists? dir))
    0.0
    (reduce (fn [acc d]
              (let [f (runs-file d)]
                (if-not (fs/exists? f)
                  acc
                  (try
                    (reduce (fn [sum line]
                              (if (str/includes? line "\"llm\"")
                                (if-let [r (try (json/parse-string line true) (catch Exception _ nil))]
                                  (if (and (= "llm" (:kind r)) (:usage r))
                                    (+ sum (token-equivalents (:usage r)))
                                    sum)
                                  sum)
                                sum))
                            acc (fs/read-all-lines f))
                    (catch Exception _ acc)))))
            0.0 (conversation/chain (conversation/root dir)))))
