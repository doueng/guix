;; Spans from three places, read in place into one shape:
;;   obs's spans file (Make, stale refresh, brygga, the collector),
;;   varv's per-conversation runs.jsonl (turn, llm and tool: a Router turn and its sandbox calls),
;;   varv super's event log (a Worker from prepared to finished).
;; Shape: {:name :start :ms :status :trace :id :parent :attrs}, :start an ISO instant.
(ns obs.trace
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [obs.span :as span]))

(defn- ms-of [iso] (try (.toEpochMilli (java.time.Instant/parse iso)) (catch Exception _ nil)))

(defn- read-jsonl [f]
  (when (fs/exists? f)
    (with-open [rd (clojure.java.io/reader (str f))]
      (vec (keep #(try (json/parse-string % true) (catch Exception _ nil)) (line-seq rd))))))

(defn obs-spans
  "Spans our code wrote, from the spans file and its rotated copy."
  [dir]
  (for [f [(str dir "/spans.jsonl.1") (str dir "/spans.jsonl")]
        s (read-jsonl f)]
    {:name (:name s) :start (:start s) :ms (:ms s) :status (:status s) :trace (:traceId s) :id (:spanId s)
     :parent (:parentSpanId s) :attrs (:attributes s)}))

(defn conversation-names
  "{dir-name shown-name}: a conversation another continues keeps its first
  name, so the Router's later conversations read as router."
  [conv-dir]
  (let [links (into {} (for [d (fs/list-dir conv-dir)
                             :let [f (fs/path d "continued-in")]
                             :when (fs/exists? f)]
                         [(str/trim (slurp (str f))) (str (fs/file-name d))]))
        root (fn root [n seen] (if-let [from (and (not (seen n)) (links n))] (root from (conj seen n)) n))]
    (fn [n] (root n #{}))))

(defn varv-runs
  "Spans from runs.jsonl of conversations modified since SINCE-MS, named
  varv.turn, varv.llm and varv.tool."
  [conv-dir since-ms]
  (when (fs/exists? conv-dir)
    (let [named (conversation-names conv-dir)]
      (for [d (fs/list-dir conv-dir)
            :let [f (fs/path d "runs.jsonl")]
            :when (and (fs/exists? f) (>= (fs/file-time->millis (fs/last-modified-time f)) since-ms))
            r (read-jsonl f)
            :when (some-> (:start r) ms-of (>= since-ms))]
        {:name (str "varv." (:kind r)) :start (:start r) :ms (:ms r) :status (:status r)
         :trace (:trace r) :id (:id r) :parent (:parent r)
         :attrs (cond-> {:conversation (named (str (fs/file-name d)))}
                  (:model r) (assoc :model (:model r))
                  (:tool-calls r) (assoc :tool-calls (:tool-calls r))
                  (:chars r) (assoc :chars (:chars r)))}))))

(defn worker-spans
  "varv.worker spans from super event rows {:at :kind :thread :data}: prepared to
  finished, or still running."
  [events]
  (let [rows (map #(update % :data (fn [d] (try (edn/read-string d) (catch Exception _ {})))) events)
        finished (into {} (for [{:keys [at kind data]} rows :when (= kind "worker-finished")] [(:id data) [at data]]))]
    (for [{:keys [at kind thread data]} rows
          :when (= kind "worker-prepared")
          :let [w (:worker data)
                [end fin] (finished w)
                start (ms-of at)]]
      {:name "varv.worker" :start at :ms (when end (- (ms-of end) start))
       :status (if fin (name (or (:state fin) :done)) "running") :trace w :id w
       :attrs (cond-> {:worker w :thread thread :wf-run (:wf-run data)}
                (:landed fin) (assoc :landed (:landed fin))
                (:reason fin) (assoc :reason (str (:reason fin))))})))

(def incomplete?
  "Statuses of runs that never recorded their end: incomplete, or unfinished
  as older Make spans say. Their ms says nothing."
  #{"incomplete" "unfinished"})

(defn select
  "Spans matching NAME (a regex string), since SINCE-MS, at least SLOW-MS long,
  newest last, at most N."
  [spans {:keys [name since-ms slow-ms n] :or {n 20}}]
  (let [re (some-> name re-pattern)]
    (->> spans
         (filter #(and (or (nil? re) (re-find re (str (:name %))))
                       (or (nil? since-ms) (some-> (:start %) ms-of (>= since-ms)))
                       (or (nil? slow-ms) (and (not (incomplete? (:status %))) (>= (or (:ms %) 0) slow-ms)))))
         (sort-by :start)
         (take-last n)
         vec)))

(defn tree
  "Every span of TRACE, each with its :depth under its parent, in start order."
  [spans trace]
  (let [mine (sort-by :start (filter #(= trace (:trace %)) spans))
        kids (group-by :parent mine)
        ids (set (map :id mine))
        walk (fn walk [s d] (cons (assoc s :depth d) (mapcat #(walk % (inc d)) (remove #{s} (kids (:id s))))))]
    (vec (mapcat #(walk % 0) (filter #(or (nil? (:parent %)) (not (ids (:parent %))) (= (:parent %) (:id %))) mine)))))

(defn summarize
  "Per span name: count, p50, p90 and max ms of the runs that ended, and how
  many never did."
  [spans]
  (->> (group-by :name spans)
       (map (fn [[n ss]]
              (let [v (vec (sort (keep :ms (remove (comp incomplete? :status) ss))))
                    at (fn [q] (when (seq v) (v (min (dec (count v)) (int (* q (count v)))))))]
                (cond-> {:name n :count (count ss) :p50-ms (at 0.5) :p90-ms (at 0.9) :max-ms (peek v)
                         :errors (count (remove #(or (#{"ok" "done" "running" nil} (:status %)) (incomplete? (:status %))) ss))}
                  (some (comp incomplete? :status) ss) (assoc :incomplete (count (filter (comp incomplete? :status) ss)))))))
       (sort-by (comp - :count))
       vec))

(defn default-dir [] (span/state-dir))
