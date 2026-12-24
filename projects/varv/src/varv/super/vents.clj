(ns varv.super.vents
  "The vents log: harness problems Workers and the Router report with
  super-vent!, one JSON object a line in <dir>/vents.jsonl, and whether each is
  still open. A vent's id is v<n>, its line number, so entries written before
  ids existed keep theirs. Closing one appends to <dir>/vent-status.jsonl, and
  the latest record for an id wins, so a closed vent can be reopened. Both files
  sit outside the event log, so an older controller still folds the log."
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def statuses
  "What a vent can be: open, addressed (by a skill, a prompt or a fix, named in
  :by), wontfix, or a duplicate (of another vent, named in :of)."
  #{"open" "addressed" "wontfix" "duplicate"})

(defn log-file [dir] (str (fs/path dir "vents.jsonl")))
(defn status-file [dir] (str (fs/path dir "vent-status.jsonl")))

(def ^:private lock (Object.))

(defn- read-jsonl [f]
  (if (fs/exists? f)
    (->> (str/split-lines (slurp f)) (remove str/blank?)
         (keep #(try (json/parse-string % true) (catch Exception _ nil))))
    []))

(defn- line-count [f]
  (if (fs/exists? f) (count (remove str/blank? (str/split-lines (slurp f)))) 0))

(defn all
  "Every vent under DIR, oldest first, each with its :id and :status, and the
  :by, :of, :link, :note, :closed-at and :closed-by of its latest status record."
  [dir]
  (let [closes (reduce (fn [m r] (assoc m (:id r) r)) {} (read-jsonl (status-file dir)))]
    ;; Ids count every line, so one that does not parse still keeps its number.
    (vec (keep-indexed (fn [i line]
                         (when-let [v (try (json/parse-string line true) (catch Exception _ nil))]
                           (let [id (or (:id v) (str "v" (inc i)))
                                 c (get closes id)]
                             (cond-> (assoc v :id id :status (or (:status c) "open"))
                               c (merge (select-keys c [:by :of :link :note]) {:closed-at (:at c) :closed-by (:from c)})))))
                       (let [f (log-file dir)] (if (fs/exists? f) (remove str/blank? (str/split-lines (slurp f))) []))))))

(defn listing
  "The last LIMIT (default 20) vents under DIR, oldest first; with STATUS, only
  those with that status."
  [dir {:keys [limit status]}]
  (let [status (some-> status name)]
    (vec (take-last (or limit 20) (cond->> (all dir) status (filter #(= status (:status %))))))))

(defn append!
  "Append ENTRY to DIR's vents log with the next id, and return it."
  [dir entry]
  (locking lock
    (fs/create-dirs dir)
    (let [f (log-file dir)
          entry (assoc entry :id (str "v" (inc (line-count f))))]
      (spit f (str (json/generate-string entry) "\n") :append true)
      entry)))

(defn- refuse [message field]
  (throw (ex-info message {:error :invalid :field field})))

(defn close!
  "Record that vent ID now has STATUS, said by FROM, and return the vent.
  addressed needs :by, what resolved it (\"skill property-tests\", a commit);
  duplicate needs :of, another vent's id; :link and :note are optional."
  [dir from {:keys [id status by of link note]}]
  (let [status (some-> status name)
        vents (all dir)
        known (set (map :id vents))]
    (when-not (known id) (refuse (str "no vent " (pr-str id)) :id))
    (when-not (statuses status) (refuse (str "status is one of " (str/join ", " (sort statuses))) :status))
    (when (and (= "addressed" status) (str/blank? by))
      (refuse "an addressed vent names what resolved it in :by, such as \"skill property-tests\" or a commit" :by))
    (when (= "duplicate" status)
      (when-not (and (known of) (not= of id)) (refuse "a duplicate names the other vent's id in :of" :of)))
    (locking lock
      (spit (status-file dir)
            (str (json/generate-string (cond-> {:id id :status status :at (str (java.time.Instant/now)) :from from}
                                         (not (str/blank? by)) (assoc :by (str/trim by))
                                         (= "duplicate" status) (assoc :of of)
                                         (not (str/blank? link)) (assoc :link (str/trim link))
                                         (not (str/blank? note)) (assoc :note (str/trim note))))
                 "\n")
            :append true))
    (some #(when (= id (:id %)) %) (all dir))))

(def fix-workflows
  "The workflows whose Worker lands a fix, so must settle the vents its brief
  cites. An investigation or a skill review reads vents it does not fix."
  #{:change :bug-fix :quick})

(defn- cites
  "The vents TEXT names, as [from to] numbers: v12 is [12 12] and v72-v78 or
  v72 to v78 is [72 78]. A version such as v1.2 names none."
  [text]
  (for [[_ a b] (re-seq #"(?<![\w.-])v(\d{1,9})(?:(?:\s*[-–]\s*|\s+(?:to|through)\s+)v(\d{1,9}))?(?!\w|\.\d)" (str text))]
    [(parse-long a) (parse-long (or b a))]))

(defn unsettled
  "The ids of DIR's vents that TEXT cites and WORKER has not settled: still open,
  with no :note of WORKER's saying why its change leaves them so."
  [dir worker text]
  (let [ranges (cites text)]
    (when (seq ranges)
      (vec (for [{:keys [id status note closed-by]} (all dir)
                 :let [n (some-> (re-matches #"v(\d+)" id) second parse-long)]
                 :when (and n (= "open" status) (some (fn [[a b]] (<= a n b)) ranges)
                            (not (and (= worker closed-by) (not (str/blank? note)))))]
             id)))))

(defn landing-gate!
  "Refuse a :done finish by Worker W, on a fix workflow, while vents its brief
  cites are unsettled in DIR. The person or the controller finishing a Worker
  is not asked."
  [dir principal w {:keys [state-after]}]
  (when (and (vector? principal) (= :worker (first principal)) (= :done (keyword state-after))
             (fix-workflows (:workflow w)))
    (when-let [ids (seq (unsettled dir (:id w) (:brief w)))]
      (throw (ex-info (str "your brief cites open vents: " (str/join ", " ids) ". Before super-done!, close each one your change fixes with "
                           "(super-close-vent! \"" (first ids) "\" \"addressed\" :by \"" (:thread w) " <jj change id>\" :link \"<evidence path>\"), and for one it "
                           "does not fix say why with (super-close-vent! \"" (first ids) "\" \"open\" :note \"...\")")
                      {:error :vents-open :vents (vec ids)})))))
