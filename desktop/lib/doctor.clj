(ns doctor
  (:require [clojure.string :as str]))

(def gb 1000000000)

(defn- gbs [bytes] (format "%.1f GB" (/ bytes 1.0 gb)))

(defn- size [bytes]
  (if (< bytes gb) (format "%.0f MB" (/ bytes 1.0e6)) (gbs bytes)))

(defn- item [level text & [fix]] (cond-> {:level level :text text} fix (assoc :fix fix)))

(defn disk-items [{:keys [path free total] :as usage} disk-alerts]
  (when (and free total (pos? total))
    (let [pct (/ (* 100.0 free) total)
          [a] (if disk-alerts
                (disk-alerts usage)
                (let [crit? (or (< free (* 5 gb)) (< pct 5))]
                  (when (or crit? (< free (* 15 gb)) (< pct 15)) [{:urgency (if crit? :critical :normal)}])))
          what (format "%s: %s free of %s (%.0f%%)" path (gbs free) (gbs total) pct)]
      [(if a
         (item (if (= :critical (:urgency a)) :bad :warn) what
               {:cmd "make gc DRY=1, then make gc" :why "old generations and the store hold most of the space"})
         (item :ok what))])))

(defn core-items [cores]
  (if (empty? cores)
    [(item :ok "no core dumps")]
    (for [{:keys [path bytes from]} (sort-by (comp - :bytes) cores)]
      (item :warn (str path " " (size bytes) (when from (str ", from " from)))
            {:cmd (str (when (str/starts-with? path "/var/") "sudo ") "rm " path) :why "a core dump; keep it only to debug that crash"}))))

(defn service-row? [{:keys [id]}]
  (boolean (re-find #"^(home|system):" (str id))))

(defn- stale-item [{:keys [label why state fix]}]
  (item (if (= :down state) :bad :warn) (str label ": " why)
        (cond-> {:cmd (:cmd fix)}
          (:run fix) (assoc :auto :stale-refresh)
          (and (:manual fix) (not (str/starts-with? (:manual fix) (str (:cmd fix))))) (assoc :why (:manual fix)))))

(defn stale-items
  ([rows] (stale-items rows nil))
  ([rows error]
   (if error
     (let [it (item :bad (str "stale check failed: " error) {:cmd "desktop/bin/stale --edn"})]
       [[it] [it]])
     (let [bad (filter #(#{:stale :down} (:state %)) rows)
           {svc true comp false} (group-by service-row? bad)]
       [(if (seq comp) (mapv stale-item comp) [(item :ok "every component runs the current code and config")])
        (if (seq svc) (mapv stale-item svc) [(item :ok "every Shepherd service that should run does")])]))))

(def tidy-flags #{:workspace :leftover-dir :conflict :divergent})

(defn tidy-items
  ([plans describe-action describe-flag] (tidy-items plans describe-action describe-flag nil))
  ([plans describe-action describe-flag error]
   (if error
     [(item :bad (str "jj-tidy check failed: " error) {:cmd "desktop/bin/jj-tidy --all"})]
     (let [xs (for [{:keys [repo actions flags status]} plans
                    :let [r (last (str/split (str repo) #"/"))]
                    x (concat
                       (when-let [e (:error status)] [(item :warn (str r ": jj-tidy could not read it: " e))])
                       (for [a actions] (item :warn (str r ": " (describe-action a))
                                              {:cmd (str "jj-tidy --apply " repo) :auto :jj-tidy}))
                       (for [f flags :when (tidy-flags (:flag f))]
                         (item :warn (str r ": " (describe-flag f)) {:cmd (str "jj-tidy " repo) :why "see the jj-tidy skill"})))]
                x)]
       (if (seq xs) (vec xs) [(item :ok "no stale workspaces or leftover folders")])))))

(defn bazel-items
  ([bases error] (bazel-items bases error nil))
  ([bases error stale-downloads]
   (cond
     error [(item :bad (str "Bazel output-base check failed: " error))]
     (and (empty? bases) (empty? stale-downloads))
     [(item :ok "no orphaned Bazel output bases or stale downloads")]
     :else
     (cond-> []
       (seq bases)
       (conj (item :warn (format "%d orphaned Bazel output base%s, %s: the workspace directory is gone"
                                 (count bases) (if (= 1 (count bases)) "" "s") (size (reduce + (map :bytes bases))))
                   {:cmd "desktop/bin/doctor --fix" :auto :bazel-bases
                    :why "stops each base's server, then deletes it"}))
       (seq stale-downloads)
       (conj (item :warn (format "%d stale Bazel download-cache entr%s, %s: unused for >30d"
                                 (count stale-downloads) (if (= 1 (count stale-downloads)) "y" "ies")
                                 (size (reduce + (map :bytes stale-downloads))))
                   {:cmd "desktop/bin/doctor --fix" :auto :bazel-bases
                    :why "prunes unused entries from cache/repos/v1/content_addressable"}))))))

(defn check-items [problems uncovered]
  (let [xs (concat (for [p problems] (item :bad p {:cmd "make lint" :why "fix the Makefile or checks.edn"}))
                   (for [f uncovered] (item :warn (str f ": no checks.edn rule covers it")
                                            {:cmd "add a rule in desktop/build/checks/checks.edn"})))]
    (if (seq xs) (vec xs) [(item :ok "Makefile, AGENTS.md and checks.edn agree; every script has a rule")])))

(defn- crashed-service [k]
  (second (re-find #"^\[:crash \"([^\"]+)\"\]$" (str k))))

(def event-alerts [:earlyoom])

(defn alert-items [alerts since & [recovered]]
  (let [resolved (filter :resolved alerts)
        closed? (fn [{:keys [key at]}]
                  (some #(and (= key (:key %)) (>= (compare (str (:at %)) (str at)) 0)) resolved))
        recent (filter #(and (not (:resolved %))
                             (>= (compare (str (:at %)) since) 0)
                             (not (contains? (set recovered) (crashed-service (:key %))))
                             (not (closed? %)))
                       alerts)
        xs (for [[_ as] (group-by :key recent)
                 :let [{:keys [at title text key]} (last (sort-by :at as))]]
             [at (item :warn (str title (when (> (count as) 1) (str " (" (count as) " times)")) ", last " (subs (str at) 0 (min 16 (count (str at)))) ": " text)
                       (when (some #(= key (pr-str %)) event-alerts)
                         {:cmd "desktop/bin/doctor --fix" :auto :alert-ack :why "it is over; the fix marks it read"}))])]
    (if (seq xs)
      (mapv second (sort-by first xs))
      [(item :ok "obs sent no alert in the last day")])))

(defn anomaly-items
  ([anomalies] (anomaly-items anomalies nil))
  ([anomalies error]
   (cond error [(item :bad (str "obs triage failed: " error) {:cmd "desktop/bin/obs triage"})]
         (seq anomalies)
         (vec (for [{:keys [severity title fix signature]} anomalies]
                (item (if (= :high severity) :bad :warn) (str title " [" signature "]") {:cmd fix})))
         :else [(item :ok "obs triage sees no anomaly")])))

(defn report [{:keys [disk disk-alerts cores stale-rows stale-error tidy tidy-error describe-action describe-flag
                      check-problems uncovered alerts alerts-since anomalies triage-error recovered loops
                      bazel-orphans bazel-stale-downloads bazel-error]}]
  (let [[components services] (stale-items stale-rows stale-error)]
    [{:section "disk" :items (vec (disk-items disk disk-alerts))}
     {:section "core dumps" :items (vec (core-items cores))}
     {:section "stale" :items components}
     {:section "services" :items services}
     {:section "workspaces" :items (tidy-items tidy describe-action describe-flag tidy-error)}
     {:section "bazel" :items (bazel-items bazel-orphans bazel-error bazel-stale-downloads)}
     {:section "checks" :items (check-items check-problems uncovered)}
     {:section "anomalies" :items (anomaly-items anomalies triage-error)}
     {:section "control loops" :items (if (seq loops) (vec loops) [(item :ok "no control-loop check ran")])}
     {:section "obs alerts" :items (alert-items alerts alerts-since recovered)}]))

(defn auto-fixes [report]
  (let [ks (set (keep #(get-in % [:fix :auto]) (mapcat :items report)))]
    (filterv ks [:stale-refresh :jj-tidy :bazel-bases :alert-ack])))

(def marks {:ok "✓" :warn "!" :bad "✗"})

(defn summary [report]
  (merge {:ok 0 :warn 0 :bad 0} (frequencies (map :level (mapcat :items report)))))

(defn render [report]
  (let [{:keys [warn bad]} (summary report)
        auto (auto-fixes report)]
    (str/join
     "\n"
     (concat
      (for [{:keys [section items]} report
            :let [worst (cond (some #(= :bad (:level %)) items) :bad (some #(= :warn (:level %)) items) :warn :else :ok)]
            line (if (= :ok worst)
                   [(format "%s %-11s %s" (marks :ok) section (str/join "; " (map :text items)))]
                   (cons (format "%s %s" (marks worst) section)
                         (for [{:keys [level text fix]} items :when (not= :ok level)]
                           (str "    " (marks level) " " text
                                (when fix (str "\n        fix: " (:cmd fix)
                                               (when (:auto fix) "  [auto]")
                                               (when (:why fix) (str "  (" (:why fix) ")"))))))))]
        line)
      [""
       (cond (and (zero? warn) (zero? bad)) "All well."
             (seq auto) (str bad " problem(s), " warn " warning(s). make doctor FIX=1 runs the [auto] fixes: "
                             (str/join ", " (map {:stale-refresh "stale refresh" :jj-tidy "jj-tidy --apply --yes --all"
                                                  :bazel-bases "Bazel output bases & stale downloads"
                                                  :alert-ack "mark past events read"} auto))
                             "; the rest need you.")
             :else (str bad " problem(s), " warn " warning(s); none has an auto fix."))]))))
