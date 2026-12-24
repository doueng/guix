#!/usr/bin/env snabb
;; T445: the Router's past decisions as a dataset for distilling a small triage
;; model on Colab (see README.md here). Each row is one message the person sent
;; to the Router, the threads it could have gone to, and what the Router (Claude)
;; did with it: "new" (super-thread!), "none" (answered or acted without a
;; thread), or an existing thread id (super-start!, super-steer!, ...).
;;   snabb eval/colab/router/dataset.bb [OUT.jsonl] [--state DIR]
;; DIR defaults to ~/.local/share/bbh (conversations/ and super/super.db).
;; The last fifth, by time, is the test split; nothing in it is trained on.
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[cheshire.core :as json]
         '[clojure.set :as set]
         '[clojure.string :as str])

(def args *command-line-args*)
(def state (or (second (drop-while #(not= "--state" %) args))
               (str (fs/home) "/.local/share/bbh")))
(def out (or (first (remove #(str/starts-with? % "--") (remove #{state} args)))
             "router-dataset.jsonl"))
(def db (str state "/super/super.db"))

(defn q [sql] (:out (p/shell {:out :string} "sqlite3" "-separator" "\t" db sql)))
(defn conv [d] (str state "/conversations/" d))

;; The Router's transcript is a rollover chain: router, then each continued-in.
(def chain (loop [d "router" acc []]
             (let [f (str (conv d) "/continued-in")]
               (if (fs/exists? f) (recur (str/trim (slurp f)) (conj acc d)) (conj acc d)))))

(defn msgs [d]
  (let [f (str (conv d) "/messages.jsonl")]
    (when (fs/exists? f)
      (keep #(try (json/parse-string % true) (catch Exception _ nil)) (str/split-lines (slurp f))))))

(def in-re #"(?s)(?:^|\n)(?:\[Mail [^\]]+\] )?(o\d+) (?:\(Jev: [^)]*\) )?\[([a-z]+)\][ ]?(.*)")
(defn input? [m] (and (= "user" (:role m)) (string? (:content m)) (re-find in-re (:content m))))
(defn other-mail? [m] (and (= "user" (:role m)) (string? (:content m)) (re-find #"^\[Mail|^o\d+ " (:content m))))

(defn segments
  "Each input with the messages after it, up to the next mail."
  [ms]
  (loop [ms ms cur nil out []]
    (if-let [m (first ms)]
      (cond (input? m) (recur (rest ms) {:msg m :after []} (if cur (conj out cur) out))
            (and cur (other-mail? m)) (recur (rest ms) nil (conj out cur))
            :else (recur (rest ms) (when cur (update cur :after conj m)) out))
      (if cur (conj out cur) out))))

(defn calls [m]
  (for [tc (:tool_calls m)]
    (try (str (:code (json/parse-string (get-in tc [:function :arguments]) true))) (catch Exception _ ""))))

(def worker->thread
  (into {} (for [l (str/split-lines (q "select id, thread from workers"))
                 :let [[w t] (str/split l #"\t")] :when (seq t)] [w t])))

(defn decision [{:keys [after]}]
  (let [s (str/join "\n" (mapcat calls (filter #(= "assistant" (:role %)) after)))]
    (cond (re-find #"\(super-thread! " s) "new"
          :else (or (second (re-find #"\(super-(?:start!|start-worker!|link!|cancel!|resume!) \"(T\d+)\"" s))
                    (some-> (re-find #"\(super-steer! \"(W\d+)\"" s) second worker->thread)
                    (when-not (re-find #"\(super-steer! " s) "none")))))

;; When each input arrived, as an event seq, and what each thread was doing.
(def queued (for [l (str/split-lines (q "select seq, at, data from events where kind in ('router-queued','outbox-sent') order by seq"))
                  :let [[s at d] (str/split l #"\t" 3) o (second (re-find #":(?:outbox|id) \"(o\d+)\"" d))] :when o]
              [o (parse-long s) (.toEpochMilli (java.time.Instant/parse at))]))
(def oseq (reduce (fn [m [o s]] (if (m o) m (assoc m o s))) {} queued))
(def oat (reduce (fn [m [o _ at]] (if (m o) m (assoc m o at))) {} queued))
(def created (vec (for [l (str/split-lines (q "select seq, data from events where kind='thread-created'"))
                        :let [[s d] (str/split l #"\t" 2)
                              id (second (re-find #":id \"(T\d+)\"" d))
                              t (second (re-find #":title \"((?:[^\"\\]|\\.)*)\"" d))] :when id]
                    {:seq (parse-long s) :id id :title (str/replace (or t "") #"\\\"" "\"")})))
(def title-of (into {} (map (juxt :id :title) created)))
(def activity
  (reduce (fn [m l] (let [[s t] (str/split l #"\t")] (update m t (fnil conj []) (parse-long s)))) {}
          (str/split-lines (q (str "select seq, thread from events where thread like 'T%' and kind in "
                                   "('thread-created','worker-started','worker-finished','milestone','ask-opened',"
                                   "'reply-sent','thread-reopened','worker-steered') order by seq")))))

(def timeline
  "Each thread's lifecycle events, oldest first, as [seq kind epoch-ms]."
  (reduce (fn [m l] (let [[s t k at] (str/split l #"\t")]
                      (update m t (fnil conj []) [(parse-long s) k (.toEpochMilli (java.time.Instant/parse at))])))
          {}
          (str/split-lines (q (str "select seq, thread, kind, at from events where thread like 'T%' and kind in "
                                   "('thread-created','worker-started','worker-finished','ask-opened','reply-answered',"
                                   "'reply-sent','thread-resolved','thread-reopened','worker-steered','milestone') order by seq")))))

(defn ago [ms]
  (let [m (quot ms 60000)]
    (cond (< m 60) (str m "m") (< m 2880) (str (quot m 60) "h") :else (str (quot m 1440) "d"))))

(defn thread-state
  "What the Router could see of thread t at event s: working, asking,
  resolved or idle, and how long since it last did anything."
  [t s at]
  (let [evs (take-while #(< (first %) s) (timeline t))
        last-of (fn [& ks] (or (last (keep #(when ((set ks) (second %)) (first %)) evs)) -1))
        st (cond (> (last-of "ask-opened") (last-of "reply-answered" "reply-sent")) "asking"
                 (> (last-of "worker-started") (last-of "worker-finished")) "working"
                 (> (last-of "thread-resolved") (last-of "thread-reopened" "worker-started")) "resolved"
                 :else "idle")]
    (str st (when-let [e (last evs)] (str ", " (ago (- at (nth e 2))))))))

(defn recent [s n]
  (->> (keys activity)
       (keep (fn [t] (when-let [x (last (take-while #(< % s) (activity t)))] [t x])))
       (sort-by (comp - second)) (take n) (map first)))

(def stop #{"the" "a" "to" "and" "of" "in" "for" "on" "is" "it" "that" "this" "with" "i" "we" "be" "my"
            "can" "you" "make" "add" "so" "from" "not" "at" "as" "or" "an" "do" "should" "are" "what" "how" "use"})
(defn toks [s] (set (remove stop (map str/lower-case (re-seq #"[A-Za-z][A-Za-z0-9+-]{1,}" (or s ""))))))
(defn lexical [s text n]
  (let [tt (toks text)]
    (->> created (filter #(< (:seq %) s))
         (map (fn [{:keys [id title]}] [id (count (set/intersection tt (toks title)))]))
         (filter #(pos? (second %))) (sort-by (comp - second)) (take n) (map first))))

(defn candidates
  "What the Router could have picked: threads the message names, the 22 most
  recently active, then up to 8 whose titles share words with it."
  [s text]
  (let [named (filter #(some-> (first (activity %)) (< s)) (map str/upper-case (re-seq #"(?i)\bT\d+\b" text)))]
    (vec (take 32 (distinct (concat named (recent s 22) (lexical s text 8)))))))

(defn clip [s n] (let [s (str/replace s #"\s+" " ")] (if (> (count s) n) (str (subs s 0 n) "…") s)))

(defn scrub [s]
  (-> s
      (str/replace #"[\w.+-]+@[\w-]+\.[\w.]+" "<email>")
      (str/replace #"\b(?:sk|ghp|gho|xox[bp]|AIza)[-_A-Za-z0-9]{16,}" "<secret>")
      (str/replace #"\b[0-9a-f]{40,}\b" "<hex>")))

(defn prompt [{:keys [source text candidates at history] s :seq}]
  (str "You route messages from a person to the threads of their coding agents.\n"
       "Answer with one word: new (start a new thread), none (answer or act without a thread), "
       "or the id of the existing thread the message belongs to.\n\n"
       "Threads, most recently active first, with their state:\n"
       (str/join "\n" (map (fn [t] (str t " [" (thread-state t s at) "] " (title-of t))) candidates))
       (when (seq history)
         (str "\n\nThe person's previous messages and where they went:\n"
              (str/join "\n" (for [h history]
                                 (str "- " (ago (- at (:at h))) " ago: \"" (clip (scrub (:text h)) 100) "\" -> " (:went h))))))
       "\n\nMessage (" source "):\n" (let [t (scrub text)] (if (> (count t) 1500) (str (subs t 0 1500) " …") t))
       "\n\nAnswer:"))

(defn went
  "Where a past message went, naming the thread a 'new' decision created."
  [r next-seq]
  (if (= "new" (:label r))
    (or (some #(when (< (:seq r) (:seq %) (or next-seq Long/MAX_VALUE)) (str "new " (:id %))) created) "new")
    (:label r)))

(defn with-history
  "Each row with the person's previous three messages and their outcomes."
  [rows]
  (let [v (vec rows)]
    (for [i (range (count v))]
      (assoc (v i) :history (vec (for [j (range (max 0 (- i 3)) i)]
                                   {:at (:at (v j)) :text (:text (v j)) :went (went (v j) (:seq (v (inc j))))}))))))

(defn rows []
  (->> (mapcat (comp segments msgs) chain)
       (keep (fn [sg]
               (let [[_ o src text] (re-find in-re (:content (:msg sg)))
                     label (decision sg)
                     s (oseq o)]
                 (when (and label s (seq (str/trim text)))
                   (let [r {:outbox o :seq s :at (oat o) :source src :text (str/trim text) :label label}]
                     (assoc r :candidates (candidates s (:text r))))))))
       (reduce (fn [[seen acc] r] (if (seen (:outbox r)) [seen acc] [(conj seen (:outbox r)) (conj acc r)])) [#{} []])
       second
       (sort-by :seq)
       with-history))

(let [rs (vec (rows))
      cut (long (* 0.8 (count rs)))
      out-rows (map-indexed (fn [i r] (-> r (assoc :split (if (< i cut) "train" "test")
                                                   :prompt (prompt r)
                                                   :options (into ["new" "none"] (:candidates r)))
                                         (dissoc :text :history :at)))
                            rs)]
  (spit out (str (str/join "\n" (map json/generate-string out-rows)) "\n"))
  (let [kind #(if (str/starts-with? % "T") "thread" %)]
    (println (str out ": " (count rs) " rows, " cut " train, " (- (count rs) cut) " test; "
                  (into (sorted-map) (frequencies (map (comp kind :label) rs)))))))
