;; make doctor (T464): one view of what needs care on this laptop, reconciled
;; from the tools that already know: stale (stale components and Shepherd
;; services that are down), jj-tidy (Worker workspaces of finished threads and
;; leftover folders), the root filesystem's headroom, core dumps, checks.edn
;; drift and the alerts obs sent in the last day. Each item has a suggested fix;
;; the ones marked auto are safe unattended (doctor --fix runs them). Pure: the
;; facts come in, see desktop/bin/doctor for where they come from.
(ns doctor
  (:require [clojure.string :as str]))

(def gb 1000000000)

(defn- gbs [bytes] (format "%.1f GB" (/ bytes 1.0 gb)))

(defn- size
  "BYTES in GB, or in MB below 1 GB so a 44 MB dump does not read 0.0 GB."
  [bytes]
  (if (< bytes gb) (format "%.0f MB" (/ bytes 1.0e6)) (gbs bytes)))

(defn- item [level text & [fix]] (cond-> {:level level :text text} fix (assoc :fix fix)))

(defn disk-items
  "The root filesystem's headroom. DISK-ALERTS, when given, is obs.alert's own
  check (T458) so doctor and the obs alert agree; else 15 GB or 15% free is low
  and 5 GB or 5% critical."
  [{:keys [path free total] :as usage} disk-alerts]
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

(defn core-items
  "A core dump each in CORES ({:path :bytes :from}): kernel.core_pattern is
  `core`, so a crash leaves one in the process's directory. doctor --fix never
  deletes them: one may be the evidence a bug report needs."
  [cores]
  (if (empty? cores)
    [(item :ok "no core dumps")]
    (for [{:keys [path bytes from]} (sort-by (comp - :bytes) cores)]
      (item :warn (str path " " (size bytes) (when from (str ", from " from)))
            {:cmd (str (when (str/starts-with? path "/var/") "sudo ") "rm " path) :why "a core dump; keep it only to debug that crash"}))))

(defn service-row?
  "A stale row about a Shepherd service, not a component: home:NAME or system:NAME."
  [{:keys [id]}]
  (boolean (re-find #"^(home|system):" (str id))))

(defn- stale-item [{:keys [label why state fix]}]
  (item (if (= :down state) :bad :warn) (str label ": " why)
        (cond-> {:cmd (:cmd fix)}
          (:run fix) (assoc :auto :stale-refresh)
          (and (:manual fix) (not (str/starts-with? (:manual fix) (str (:cmd fix))))) (assoc :why (:manual fix)))))

(defn stale-items
  "[components services] from stale's ROWS: the ones that run old code or config,
  and the Shepherd services that are down, disabled or crash-looping."
  ([rows] (stale-items rows nil))
  ([rows error]
   (if error
     (let [it (item :bad (str "stale check failed: " error) {:cmd "desktop/bin/stale --edn"})]
       [[it] [it]])
     (let [bad (filter #(#{:stale :down} (:state %)) rows)
           {svc true comp false} (group-by service-row? bad)]
       [(if (seq comp) (mapv stale-item comp) [(item :ok "every component runs the current code and config")])
        (if (seq svc) (mapv stale-item svc) [(item :ok "every Shepherd service that should run does")])]))))

(def tidy-flags
  "jj-tidy flags about workspaces and changes that need a look; the rest (unpushed
  trunks, old bookmarks) is jj-tidy's own report."
  #{:workspace :leftover-dir :conflict :divergent})

(defn tidy-items
  "jj-tidy's plans (jj-tidy --all --edn) as items: its actions (forgetting the
  workspaces of finished Workers, abandoning empty changes) are auto, each
  logged with its undo; its workspace flags need a look. DESCRIBE-ACTION and
  DESCRIBE-FLAG are jj-tidy's words."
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

(defn check-items
  "checks.edn drift: PROBLEMS (Makefile, AGENTS.md and checks.edn disagree) and
  UNCOVERED code no rule checks."
  [problems uncovered]
  (let [xs (concat (for [p problems] (item :bad p {:cmd "make lint" :why "fix the Makefile or checks.edn"}))
                   (for [f uncovered] (item :warn (str f ": no checks.edn rule covers it")
                                            {:cmd "add a rule in desktop/build/checks/checks.edn"})))]
    (if (seq xs) (vec xs) [(item :ok "Makefile, AGENTS.md and checks.edn agree; every script has a rule")])))

(defn- crashed-service
  "The service of an obs crash alert's key, \"[:crash \\\"view\\\"]\" in alerts.jsonl."
  [k]
  (second (re-find #"^\[:crash \"([^\"]+)\"\]$" (str k))))

(defn alert-items
  "The alerts obs sent (alerts.jsonl rows {:at :key :title :text}) at or after
  SINCE (an ISO instant): the newest per key, with how often it fired. A crash
  alert about a service in RECOVERED (obs triage's: it ran again since) is
  history, so it is left out (T475), as is one a later {:resolved true} row of
  its key closed, such as a builder prebuild that built since (T480)."
  [alerts since & [recovered]]
  (let [resolved (filter :resolved alerts)
        closed? (fn [{:keys [key at]}]
                  (some #(and (= key (:key %)) (>= (compare (str (:at %)) (str at)) 0)) resolved))
        recent (filter #(and (not (:resolved %))
                             (>= (compare (str (:at %)) since) 0)
                             (not (contains? (set recovered) (crashed-service (:key %))))
                             (not (closed? %)))
                       alerts)
        xs (for [[_ as] (group-by :key recent)
                 :let [{:keys [at title text]} (last (sort-by :at as))]]
             [at (item :warn (str title (when (> (count as) 1) (str " (" (count as) " times)")) ", last " (subs (str at) 0 (min 16 (count (str at)))) ": " text))])]
    (if (seq xs)
      (mapv second (sort-by first xs))
      [(item :ok "obs sent no alert in the last day")])))

(defn anomaly-items
  "What obs triage sees now (obs triage's :anomalies), each with its fix; the
  triage files them into varv on its own, so doctor only shows them."
  ([anomalies] (anomaly-items anomalies nil))
  ([anomalies error]
   (cond error [(item :bad (str "obs triage failed: " error) {:cmd "desktop/bin/obs triage"})]
         (seq anomalies)
         (vec (for [{:keys [severity title fix signature]} anomalies]
                (item (if (= :high severity) :bad :warn) (str title " [" signature "]") {:cmd fix})))
         :else [(item :ok "obs triage sees no anomaly")])))

(defn report
  "Sections [{:section :items}] from FACTS."
  [{:keys [disk disk-alerts cores stale-rows stale-error tidy tidy-error describe-action describe-flag
           check-problems uncovered alerts alerts-since anomalies triage-error recovered]}]
  (let [[components services] (stale-items stale-rows stale-error)]
    [{:section "disk" :items (vec (disk-items disk disk-alerts))}
     {:section "core dumps" :items (vec (core-items cores))}
     {:section "stale" :items components}
     {:section "services" :items services}
     {:section "workspaces" :items (tidy-items tidy describe-action describe-flag tidy-error)}
     {:section "checks" :items (check-items check-problems uncovered)}
     {:section "anomalies" :items (anomaly-items anomalies triage-error)}
     {:section "obs alerts" :items (alert-items alerts alerts-since recovered)}]))

(defn auto-fixes
  "The distinct auto fixes in REPORT (:stale-refresh, :jj-tidy), in the order doctor --fix runs them."
  [report]
  (let [ks (set (keep #(get-in % [:fix :auto]) (mapcat :items report)))]
    (filterv ks [:stale-refresh :jj-tidy])))

(def marks {:ok "✓" :warn "!" :bad "✗"})

(defn summary
  "Counts by level across REPORT."
  [report]
  (merge {:ok 0 :warn 0 :bad 0} (frequencies (map :level (mapcat :items report)))))

(defn render
  "REPORT as text: a line per section when all is well, else its items with fixes."
  [report]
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
                             (str/join ", " (map {:stale-refresh "stale refresh" :jj-tidy "jj-tidy --apply --yes --all"} auto))
                             "; the rest need you.")
             :else (str bad " problem(s), " warn " warning(s); none has an auto fix."))]))))
