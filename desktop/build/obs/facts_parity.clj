(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.edn :as edn]
         '[clojure.java.io :as io]
         '[clojure.string :as str]
         '[clojure.test.check :as tc]
         '[clojure.test.check.generators :as gen]
         '[clojure.test.check.properties :as prop])

(def commands
  "Command lines by the label obs-sampler gives them: one word, two words of
  one group, and one that two command lines share."
  [["zig"] ["/usr/bin/zig" "build"] ["tiny"]
   ["/app/extra/chrome" "--type=renderer"] ["/app/extra/chrome" "--type=gpu-process"] ["/app/extra/chrome"]])

(def kept-procs "obs-sampler's cap on the processes of one sample." 40)

(def gen-table
  "pid -> process. Between two samples a pid may keep its process (same start,
  more ticks), get another, or be gone."
  (gen/let [n (gen/frequency [[1 (gen/return 0)] [5 (gen/choose 1 8)] [3 (gen/choose (dec kept-procs) (+ 10 kept-procs))]])
            procs (gen/vector (gen/tuple (gen/choose 0 (dec (count commands))) (gen/frequency [[5 (gen/return 500)] [1 (gen/return 900)]])
                                         (gen/elements [0 1 7 100 30000]) (gen/elements [10 400 3000]))
                              n)]
    (into {} (map-indexed (fn [i [cmd start ticks rss]] [(+ 10 i) {:cmd (commands cmd) :start start :more ticks :rss rss}])) procs)))

(def gen-samples
  (gen/fmap (fn [tables]
              (rest (reductions (fn [prev table]
                                  (into {} (for [[pid {:keys [cmd start more] :as proc}] table
                                                 :let [was (prev pid)]]
                                             [pid (assoc proc :ticks (if (and was (= [cmd start] [(:cmd was) (:start was)]))
                                                                       (+ more (:ticks was)) more))])))
                                {} tables)))
            (gen/vector gen-table 1 5)))

(defn reach [samples]
  (into #{}
        (mapcat (fn [[a b]]
                  (let [same (filter #(= (:start (a %)) (:start (b %))) (keys b))
                        cmds (keep #(when (a %) (:cmd (b %))) same)]
                    (cond-> []
                      (some #(> (val %) 1) (frequencies cmds)) (conj :label-shared)
                      (some #(and (a %) (not= (:start (a %)) (:start (b %)))) (keys b)) (conj :pid-reused)
                      (some #(not (b %)) (keys a)) (conj :process-gone)
                      (> (count b) kept-procs) (conj :more-than-kept)))))
        (partition 2 1 samples)))

(def reach-labels #{:label-shared :pid-reused :process-gone :more-than-kept})

(defn put! [root rel s]
  (let [f (str root "/" rel)] (fs/create-dirs (fs/parent f)) (spit f s)))

(defn write-machine! [root procs]
  (fs/delete-tree root)
  (put! root "proc/meminfo" "MemTotal: 16000000 kB\nMemAvailable: 8000000 kB\nSwapTotal: 0 kB\nSwapFree: 0 kB\n")
  (put! root "proc/stat" "cpu  100 0 100 800 0 0 0 0\n")
  (put! root "proc/loadavg" "0.50 0.40 0.30 1/100 12\n")
  (doseq [[pid {:keys [cmd start ticks rss]}] procs]
    (put! root (str "proc/" pid "/cmdline") (str (str/join "\u0000" cmd) "\u0000"))
    (put! root (str "proc/" pid "/stat") (str pid " (x) S 1 0 0 0 0 0 0 0 0 0 " ticks " 0 0 0 0 0 0 0 " start " 0"))
    (put! root (str "proc/" pid "/statm") (str "100 " rss " 0 0 0 0 0"))))

(defn run! [env & cmd]
  (let [{:keys [exit out err]} (apply p/sh {:extra-env env} cmd)]
    (when-not (zero? exit) (throw (ex-info (str (first cmd) " exited with " exit ": " err) {:cmd cmd})))
    out))

(defn await-samples!
  "factd drains the rings after each client it answers, so asking it often
  enough takes the place of waiting."
  [factd env n]
  (let [h (snabb.facts/open (env "VIRKE_FACTS_DIR"))]
    (try
      (loop [left 500]
        (run! env factd "ping")
        (snabb.facts/refresh! h)
        (when-not (= n (count (snabb.facts/q h '{:find [?t] :where [[_ :obs/mem-avail-kb _ ?t]]})))
          (when (zero? left) (throw (ex-info "the samples never reached the fact store" {})))
          (recur (dec left))))
      (finally (snabb.facts/close! h)))))

(defn answers
  "What obs says of SAMPLES, by the store it is meant to ask."
  [{:keys [snabb factd sampler classpath]} samples]
  (let [root (str (fs/create-temp-dir {:prefix "obs-facts-parity-"}))
        dir #(let [d (str root "/" %)] (fs/create-dirs d) d)
        env {"VIRKE_FACTS_DIR" (dir "facts") "VIRKE_FACTS_RUNTIME_DIR" (dir "run") "OBS_DIR" (dir "obs")}
        daemon (p/process [factd "serve"] {:extra-env env :err (io/file root "factd.log")})
        now (System/currentTimeMillis)
        obs (fn [env & args] (edn/read-string (apply run! env snabb "-cp" classpath "-m" "obs.cli" "cpu" "--top" "1000" args)))]
    (try
      (.readLine (io/reader (:out daemon)))
      (doseq [[i procs] (map-indexed vector samples)]
        (write-machine! (str root "/m") procs)
        (run! env sampler "--once" "--root" (str root "/m") "--db" (str root "/obs/obs.db") "--state" (str root "/state")
              "--at" (str (- now (* 60000 (- (count samples) i))))))
      (await-samples! factd env (count samples))
      (let [without (assoc env "VIRKE_FACTS_DIR" (dir "no-facts"))
            obs-cmd (fn [e & args] (edn/read-string (apply run! e snabb "-cp" classpath "-m" "obs.cli" args)))]
        {:facts [(obs env) (obs env "--by" "group")]
         :obs-db [(obs without) (obs without "--by" "group") (obs env "--since" "3d")]
         :host-facts (obs-cmd env "host")
         :host-db (obs-cmd without "host")
         :mem-facts (obs-cmd env "mem" "--top" "1000")
         :mem-db (obs-cmd without "mem" "--top" "1000")
         :pressure-facts (obs-cmd env "pressure")
         :pressure-db (obs-cmd without "pressure")})
      (finally (p/destroy daemon) @daemon (fs/delete-tree root)))))

(defn wrong
  "How the answers differ. Not in :core-pct or timestamps: factd stamps these
  backdated samples when they arrive."
  [tools samples]
  (let [{:keys [facts obs-db host-facts host-db mem-facts mem-db pressure-facts pressure-db]} (answers tools samples)
        rows (fn [a] (into {} (map (juxt :name :cpu-s)) (:top a)))
        mem-rows (fn [a] (into {} (map (juxt :name :peak-mb)) (:top a)))]
    (cond-> []
      (not= [:facts :facts] (map :source facts)) (conj [:not-from-facts facts])
      (not= [:obs-db :obs-db :obs-db] (map :source obs-db)) (conj [:not-from-obs-db obs-db])
      (not= (map rows facts) (map rows (take 2 obs-db))) (conj [:differ (map rows facts) (map rows (take 2 obs-db))])
      (not-every? #(apply >= Double/MAX_VALUE (map :cpu-s (:top %))) facts) (conj [:unsorted facts])
      (not= :facts (:source host-facts)) (conj [:host-not-from-facts host-facts])
      (not= (:samples (:summary host-facts)) (:samples (:summary host-db))) (conj [:host-samples-differ host-facts host-db])
      (not= (:mem-avail-min-mb (:summary host-facts)) (:mem-avail-min-mb (:summary host-db))) (conj [:host-mem-differ host-facts host-db])
      (not= :facts (:source mem-facts)) (conj [:mem-not-from-facts mem-facts])
      (not= (mem-rows mem-facts) (mem-rows mem-db)) (conj [:mem-differ (mem-rows mem-facts) (mem-rows mem-db)])
      (not= :facts (:source pressure-facts)) (conj [:pressure-not-from-facts pressure-facts])
      (not= (mapv :avail-mb (:series pressure-facts)) (mapv :avail-mb (:series pressure-db))) (conj [:pressure-differ pressure-facts pressure-db]))))

(defn smallest
  "SAMPLES without each sample, then each pid, that the failure does not need."
  [tools samples]
  (let [fails? #(seq (wrong tools %))
        drop-if (fn [without] (fn [xs x] (let [ys (without xs x)] (if (and (seq ys) (fails? ys)) ys xs))))
        samples (reduce (drop-if (fn [xs x] (remove #(identical? x %) xs))) samples samples)]
    (reduce (drop-if (fn [xs pid] (map #(dissoc % pid) xs))) samples (distinct (mapcat keys samples)))))

(def trials 15)

(let [[snabb factd sampler classpath seed n] (or (seq *command-line-args*)
                                                 (map #(System/getenv %) ["SNABB_UNDER_TEST" "FACTD" "OBS_SAMPLER" "OBS_CLASSPATH"]))
      tools {:snabb snabb :factd factd :sampler sampler :classpath classpath}
      n (if n (parse-long n) trials)]
  (if (= "--reach" snabb)
    (let [runs (for [seed (range 1000)]
                 (let [reached (atom #{})]
                   (tc/quick-check trials (prop/for-all [samples (gen/no-shrink gen-samples)] (swap! reached into (reach samples)) true)
                                   :seed seed :max-size 30)
                   @reached))]
      (prn (into {} (for [l reach-labels] [l (count (remove l runs))]))))
    (let [reached (atom #{})
          r (tc/quick-check n (prop/for-all [samples (gen/no-shrink gen-samples)]
                                (swap! reached into (reach samples))
                                (empty? (wrong tools samples)))
                            :seed (if seed (parse-long seed) 863) :max-size 30)
          small (when (false? (:result r)) (smallest tools (first (:fail r))))
          missed (remove @reached reach-labels)
          ok (and (true? (:pass? r)) (empty? missed))]
      (println (if ok "ok  " "FAIL") "obs cpu answers the same from the fact store and obs.db"
               (pr-str (cond-> {:seed (:seed r) :trials (:num-tests r)}
                         (seq missed) (assoc :unreached missed)
                         small (assoc :samples small :wrong (wrong tools small))
                         (instance? Throwable (:result r)) (assoc :error (ex-message (:result r))))))
      (System/exit (if ok 0 1)))))
