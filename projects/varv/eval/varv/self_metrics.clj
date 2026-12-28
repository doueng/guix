(ns varv.self-metrics
  "Measure whether varv.self live self-modification and code-emitting
  skill-review are succeeding or creating churn.

  Reads append-only metadata from varv.self/events.jsonl, cross-references
  varv.super.vents and conversation runs.jsonl, and outputs a falsifiable
  Pass / Watch / Kill scorecard."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [varv.conversation :as conversation]
            [varv.runs :as runs]
            [varv.self :as self]
            [varv.super.client :as client]
            [varv.super.vents :as vents]))

(def thresholds
  "Explicit success and kill-criterion bounds for varv.self."
  {:min-defines 10
   :min-exercise-rate 0.80
   :max-probe-p50-ms 250
   :min-probe-pass-rate 0.70
   :max-yak-shave-share 0.10
   :kill-yak-shave-share 0.20
   :max-discard-without-promote 0.85
   :recurrence-window-days 14})

(defn- percentile [sorted q]
  (when (seq sorted)
    (nth sorted (min (dec (count sorted)) (long (* q (count sorted)))))))

(defn- parse-ms [iso]
  (try (some-> iso str java.time.Instant/parse .toEpochMilli)
       (catch Exception _ nil)))

(defn- safe-ratio [num den]
  (when (and den (pos? den))
    (/ (double num) (double den))))

(defn- proposal-kind [text]
  (let [s (str/lower-case (str/trim (str text)))]
    (if (or (re-find #"^(helper|tool|code)\b" s)
            (str/includes? s "varv.tools"))
      :code
      :skill)))

(defn- vent-sighting-times
  "All timestamps (epoch ms) when V or any vent sharing its non-nil signature
  or area was reported."
  [all-vents v]
  (let [sig (:signature v)
        area (:area v)
        related (filter (fn [x]
                          (or (= (:id x) (:id v))
                              (and sig (= sig (:signature x)))
                              (and (nil? sig) area (= area (:area x)))))
                        all-vents)]
    (vec (keep parse-ms
               (mapcat (fn [x] (cons (:at x) (map :at (:sightings x)))) related)))))

(defn- vent-recurrence
  "For each promoted event linked to a vent, count pre- vs post-promotion
  sightings in the recurrence window."
  [promotes all-vents window-days]
  (let [by-id (into {} (map (juxt :id identity)) all-vents)
        win-ms (* (long window-days) 86400000)]
    (vec (for [p promotes
               :let [vid (:vent p)
                     v (when vid (get by-id vid))
                     p-ms (parse-ms (:at p))]
               :when (and v p-ms)]
           (let [times (vent-sighting-times all-vents v)
                 pre (count (filter #(and (>= % (- p-ms win-ms)) (<= % p-ms)) times))
                 post (count (filter #(and (> % p-ms) (<= % (+ p-ms win-ms))) times))]
             {:id (:id p)
              :symbol (:symbol p)
              :vent vid
              :vent-status (:status v)
              :pre-sightings pre
              :post-sightings post
              :eliminated? (zero? post)})))))

(defn summarize
  "Compute the full varv.self scorecard from pure inputs:
  {:events [...] :vents [...] :proposals [{:text :answer}]
   :tool-calls-by-conv {conv n} :restarts-by-conv {conv n} :thresholds map}."
  [{:keys [events vents proposals tool-calls-by-conv restarts-by-conv]
    t :thresholds}]
  (let [th (merge thresholds t)
        by-ev (group-by :event events)
        defines (vec (by-ev "define"))
        exercises (vec (by-ev "exercise"))
        discards (vec (by-ev "discard"))
        probes (vec (by-ev "probe"))
        promotes (vec (by-ev "promote"))
        n-defines (count defines)
        defined-ids (set (keep :id defines))
        exercised-ids (set (keep :id exercises))
        exercised-defines (count (filter defined-ids exercised-ids))
        ex-passed (count (filter :passed exercises))
        probe-ok (count (filter :ok probes))
        probe-ms (sort (keep :ms probes))
        n-discards (count discards)
        n-promotes (count promotes)
        ex-rate (safe-ratio exercised-defines n-defines)
        ex-pass-rate (safe-ratio ex-passed (count exercises))
        discard-rate (safe-ratio n-discards n-defines)
        promote-rate (safe-ratio n-promotes n-defines)
        probe-pass-rate (safe-ratio probe-ok (count probes))
        probe-p50 (percentile probe-ms 0.5)
        probe-p95 (percentile probe-ms 0.95)
        candidates (->> defines
                        (group-by :symbol)
                        (keep (fn [[sym ds]]
                                (let [ps (count (filter #(= sym (:symbol %)) promotes))]
                                  (when (and sym (>= (count ds) 2) (zero? ps))
                                    {:symbol sym :defines (count ds)
                                     :vents (vec (distinct (keep :vent ds)))}))))
                        (sort-by (juxt (comp - :defines) :symbol))
                        vec)
        vent-impact (vent-recurrence promotes (or vents []) (:recurrence-window-days th))
        eliminated (count (filter :eliminated? vent-impact))
        zero-recur-rate (safe-ratio eliminated (count vent-impact))
        accepted (filter #(= "accept" (:answer %)) (or proposals []))
        code-props (count (filter #(= :code (proposal-kind (:text %))) accepted))
        skill-props (- (count accepted) code-props)
        self-convs (set (keep :conversation events))
        self-ev-in-tracked (count (filter #(contains? tool-calls-by-conv (:conversation %)) events))
        total-tool-calls (reduce + 0 (vals (select-keys (or tool-calls-by-conv {}) self-convs)))
        yak-shave-share (safe-ratio self-ev-in-tracked total-tool-calls)
        self-restarts (reduce + 0 (vals (select-keys (or restarts-by-conv {}) self-convs)))
        purity-warns (count (filter #(pos? (or (:purity_warnings %) 0)) defines))
        reasons
        (cond-> []
          (< n-defines (:min-defines th))
          (conj (format "only %d defines recorded (need >= %d for a verdict)" n-defines (:min-defines th)))
          (and yak-shave-share (> yak-shave-share (:kill-yak-shave-share th)))
          (conj (format "yak-shave share %.1f%% exceeds kill ceiling %.0f%%" (* 100 yak-shave-share) (* 100 (:kill-yak-shave-share th))))
          (and yak-shave-share (<= yak-shave-share (:kill-yak-shave-share th)) (> yak-shave-share (:max-yak-shave-share th)))
          (conj (format "yak-shave share %.1f%% above watch threshold %.0f%%" (* 100 yak-shave-share) (* 100 (:max-yak-shave-share th))))
          (and (>= n-defines (:min-defines th)) (zero? n-promotes) discard-rate (> discard-rate (:max-discard-without-promote th)))
          (conj (format "%.0f%% discards with 0 promotions indicates thrashing" (* 100 discard-rate)))
          (and ex-rate (< ex-rate (:min-exercise-rate th)))
          (conj (format "exercise rate %.0f%% below %.0f%% target" (* 100 ex-rate) (* 100 (:min-exercise-rate th))))
          (and probe-p50 (> probe-p50 (:max-probe-p50-ms th)))
          (conj (format "probe p50 %d ms above %d ms budget" probe-p50 (:max-probe-p50-ms th)))
          (and probe-pass-rate (< probe-pass-rate (:min-probe-pass-rate th)))
          (conj (format "probe pass rate %.0f%% below %.0f%% target" (* 100 probe-pass-rate) (* 100 (:min-probe-pass-rate th))))
          (some #(pos? (:post-sightings %)) vent-impact)
          (conj (str (count (filter #(pos? (:post-sightings %)) vent-impact)) " promoted vent(s) recurred within " (:recurrence-window-days th) "d")))
        status
        (cond
          (< n-defines (:min-defines th)) :insufficient-data
          (or (and yak-shave-share (> yak-shave-share (:kill-yak-shave-share th)))
              (and (zero? n-promotes) discard-rate (> discard-rate (:max-discard-without-promote th))))
          :kill
          (or (seq reasons) (zero? n-promotes)) :watch
          :else :pass)]
    {:funnel {:defines n-defines
              :unique-targets (count (distinct (keep :symbol defines)))
              :unique-sessions (count self-convs)
              :exercised-defines exercised-defines
              :exercise-rate ex-rate
              :exercises (count exercises)
              :exercise-pass-rate ex-pass-rate
              :discards n-discards
              :discard-rate discard-rate
              :probes (count probes)
              :probe-pass-rate probe-pass-rate
              :probe-p50-ms probe-p50
              :probe-p95-ms probe-p95
              :promotes n-promotes
              :promotion-rate promote-rate}
     :candidates candidates
     :vent-impact {:tracked (count vent-impact)
                   :eliminated eliminated
                   :zero-recurrence-rate zero-recur-rate
                   :items vent-impact}
     :proposals {:accepted (count accepted)
                 :code code-props
                 :skill skill-props
                 :code-share (safe-ratio code-props (count accepted))}
     :guardrails {:yak-shave-share yak-shave-share
                  :self-restarts self-restarts
                  :purity-warning-defines purity-warns}
     :verdict {:status status :reasons reasons}}))

(defn- pct [x] (if x (format "%.0f%%" (* 100.0 (double x))) "-"))

(defn render
  "Format the summarize output as a concise CLI scorecard."
  [{:keys [funnel candidates vent-impact proposals guardrails verdict]}]
  (let [{:keys [defines unique-targets unique-sessions exercise-rate exercises exercise-pass-rate
                discards discard-rate probes probe-pass-rate probe-p50-ms probe-p95-ms promotes promotion-rate]} funnel]
    (str/join
     "\n"
     (remove nil?
             [(str "varv.self scorecard  [" (str/upper-case (name (:status verdict))) "]")
              (format "  funnel:     %d defines (%d targets, %d sessions) | exercised %s (%d runs, %s pass) | discarded %d (%s) | promoted %d (%s)"
                      defines unique-targets unique-sessions (pct exercise-rate) exercises (pct exercise-pass-rate)
                      discards (pct discard-rate) promotes (pct promotion-rate))
              (format "  probes:     %d runs | pass %s | p50/p95 %s/%s ms"
                      probes (pct probe-pass-rate) (or probe-p50-ms "-") (or probe-p95-ms "-"))
              (format "  vents:      %d promoted with vent | %d/%d zero recurrence (%s)"
                      (:tracked vent-impact) (:eliminated vent-impact) (:tracked vent-impact) (pct (:zero-recurrence-rate vent-impact)))
              (when (pos? (:accepted proposals))
                (format "  reviews:    %d accepted (%d code, %d skill; %s code)"
                        (:accepted proposals) (:code proposals) (:skill proposals) (pct (:code-share proposals))))
              (format "  guardrails: yak-shave %s | self-session restarts %d | purity warnings %d"
                      (pct (:yak-shave-share guardrails)) (:self-restarts guardrails) (:purity-warning-defines guardrails))
              (when (seq candidates)
                (str "  candidates: "
                     (str/join ", " (map #(str (:symbol %) " (" (:defines %) "x)") (take 5 candidates)))))
              (when (seq (:reasons verdict))
                (str "  notes:\n" (str/join "\n" (map #(str "    - " %) (:reasons verdict)))))]))))

(defn- load-conv-runs
  [conv-root conv-ids]
  (reduce (fn [acc cid]
            (let [d (conversation/dir conv-root cid)
                  rs (when (fs/exists? d) (runs/load-runs d))
                  tools (filter #(= "tool" (:kind %)) rs)]
              (if (seq tools)
                (-> acc
                    (assoc-in [:tool-calls cid] (count tools))
                    (assoc-in [:restarts cid] (count (filter :restart tools))))
                acc)))
          {:tool-calls {} :restarts {}} conv-ids))

(defn- parse-args [args]
  (loop [[a & more :as xs] args opts {}]
    (cond (empty? xs) opts
          (= "--since" a) (recur (rest more) (assoc opts :since (first more)))
          (= "--log" a) (recur (rest more) (assoc opts :log-path (first more)))
          (= "--super-dir" a) (recur (rest more) (assoc opts :super-dir (first more)))
          (= "--conversations" a) (recur (rest more) (assoc opts :conversations (first more)))
          :else (recur more opts))))

(defn -main [& args]
  (let [{:keys [since log-path super-dir conversations]} (parse-args args)
        since-ms (when since (parse-ms since))
        events (self/recent-events {:log-path log-path :since-ms since-ms})
        sdir (or super-dir (client/super-dir))
        vs (if (fs/exists? sdir) (vents/all sdir) [])
        conv-root (or conversations (conversation/base))
        {:keys [tool-calls restarts]} (load-conv-runs conv-root (set (keep :conversation events)))
        summary (summarize {:events events
                            :vents vs
                            :tool-calls-by-conv tool-calls
                            :restarts-by-conv restarts})]
    (println (render summary))))
