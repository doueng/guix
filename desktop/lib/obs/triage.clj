;; Auto-triage (T464): when obs sees an anomaly worth a look, bundle the
;; evidence (the obs window, the process tree, the logs) into a file and file a
;; report into varv through its intake (varv say --from obs, the path the
;; person's messages take), tagged automatic. The Router starts an
;; investigation; its Worker asks the person to approve any fix.
;;
;; Guards against noise and token spend, in gate: a severity threshold, one
;; report per signature per quiet period, at most :max-per-day messages a day
;; (the rest wait for the next digest), and a digest mode that files one message
;; a day. ~/.config/obs/triage.edn overrides defaults; {:mode :off} stops it.
;;
;; detect and gate are pure; run! does the I/O. obs alert (the obs-collector
;; loop, every five minutes) calls run! after its own checks.
(ns obs.triage
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [clojure.pprint :as pprint]
            [clojure.string :as str]
            [obs.span :as span]))

(def defaults
  {:mode :immediate          ; :immediate, :digest (one message a day) or :off
   :min-severity :medium     ; :low, :medium or :high
   :max-per-day 3            ; messages to varv in any 24 hours
   :quiet-days 7             ; a signature files again only after this many days
   :digest-hour 9            ; local hour from which the day's digest goes out
   :auto-fix false})         ; true lets the Router start a :change, not only an investigation

(def severity-rank {:low 0 :medium 1 :high 2})

(def day-ms 86400000)

;;; Detection: pure, each giving anomalies
;;; {:signature :severity :title :subject {:service|:label} :fix}.

(def idle-daemons
  "Labels of daemons that should sit near idle; one that spins is stuck (the
  perf audit's wireplumber at 35% of a core)."
  #{"wireplumber" "pipewire" "pipewire-pulse" "dbus-daemon" "NetworkManager" "upowerd" "polkitd"
    "tailscaled" "elogind" "udevd" "nscd" "earlyoom" "speakersafetyd" "shepherd" "roder"
    "xdg-desktop-portal" "xdg-desktop-portal-gtk" "xdg-document-portal" "iwd" "ntpd"})

(defn cpu-anomalies
  "Idle daemons in CPU-TOP (obs.store/cpu-top rows {:name :core-pct} over the
  last 30 minutes) at 25% of a core or more."
  [cpu-top]
  (for [{:keys [name core-pct]} cpu-top
        :when (and (idle-daemons name) (>= (or core-pct 0) 25))]
    {:signature (str "cpu:" name) :severity :high :subject {:label name}
     :title (format "%s at %.0f%% of a core for 30 minutes" name (double core-pct))
     :fix (str "restart it (herd restart " name " when a Home service runs it, else kill it and let its parent respawn it), then find what it spins on")}))

(defn crash-anomalies
  "From obs.incidents/crashes and start-failures rows of the last week, with
  TODAY (yyyy-MM-dd): a service Shepherd disabled today or that crashed 5 or
  more times today is high; one that crashed or failed to start on 3 or more
  days of the week (failing at every login) is medium. A service in RECOVERED
  (obs.incidents/recovered) has run again since, so its failures are history
  (T475)."
  [crashes start-failures today & [recovered]]
  (let [live? #(not (contains? (set recovered) (:service %)))
        crashes (filter live? crashes)
        by-svc (group-by :service (concat crashes (filter live? start-failures)))]
    (concat
     (for [{:keys [service day crashes disabled how]} crashes
           :when (and (= day today) (or (pos? disabled) (>= crashes 5)))]
       {:signature (str (if (pos? disabled) "disabled:" "crash:") service) :severity :high :subject {:service service}
        :title (str service (if (pos? disabled) " was disabled after crashing " " crashed ") crashes " times today ("
                    (str/join ", " (map (fn [[k n]] (str n " " k)) (sort-by (comp - val) how))) ")")
        :fix (str "read its log and the kills around each exit; herd start " service " once the cause is fixed")})
     (for [[service rows] (sort-by key by-svc)
           :let [days (count (distinct (map :day rows)))]
           :when (>= days 3)]
       {:signature (str "recurring:" service) :severity :medium :subject {:service service}
        :title (str service " failed on " days " of the last 7 days"
                    (when (some :failures rows) " (could not be started)"))
        :fix (str "read why it fails at start (herd status " service ", its log); fix its dependency or drop it from the session")}))))

(defn disk-anomalies
  "obs.alert's disk check (T458), when present: critical is high."
  [disk-alerts]
  (for [{:keys [key urgency title]} disk-alerts :when (= :critical urgency)]
    {:signature (str "disk:" (second key)) :severity :high :subject {:path (second key)}
     :title title :fix "make doctor lists the core dumps and caches; make gc DRY=1 the old generations"}))

(defn detect
  "Every anomaly in FACTS, worst first."
  [{:keys [cpu-top crashes start-failures today recovered disk-alerts]}]
  (->> (concat (cpu-anomalies cpu-top) (crash-anomalies crashes start-failures today recovered) (disk-anomalies disk-alerts))
       (sort-by (comp - severity-rank :severity))
       vec))

;;; The gate: pure.

(defn- local-date [ms]
  (str (.toLocalDate (.atZone (java.time.Instant/ofEpochMilli ms) (java.time.ZoneId/systemDefault)))))

(defn- local-hour [ms]
  (.getHour (.atZone (java.time.Instant/ofEpochMilli ms) (java.time.ZoneId/systemDefault))))

(defn gate
  "What to do with ANOMALIES at NOW under CFG and STATE ({:filed {sig ms}
  :sent [ms] :queue [anomaly] :digest-day day}): {:file [anomaly] (each its
  own message), :digest [anomaly] (one message), :dropped [{:signature :why}],
  :state} where state is the new state, assuming every message is sent."
  [anomalies {:keys [mode min-severity max-per-day quiet-days digest-hour]} state now]
  (let [{:keys [filed sent queue digest-day]} state
        sent (filterv #(> % (- now day-ms)) sent)
        quiet? #(when-let [at (get filed (:signature %))] (< (- now at) (* quiet-days day-ms)))
        queued (set (map :signature queue))
        {keep true low false} (group-by #(>= (severity-rank (:severity %)) (severity-rank min-severity)) anomalies)
        {quiet true fresh false} (group-by (comp boolean quiet?) keep)
        fresh (remove (comp queued :signature) fresh)
        dropped (concat (for [a low] {:signature (:signature a) :why (str (name (:severity a)) " is below " (name min-severity))})
                        (for [a quiet] {:signature (:signature a) :why "filed within the quiet period"}))
        room (max 0 (- max-per-day (count sent)))
        [now-file later] (if (= mode :immediate) (split-at room fresh) [[] fresh])
        queue (into (vec queue) later)
        digest? (and (seq queue) (pos? (- room (count now-file)))
                     (not= digest-day (local-date now)) (>= (local-hour now) digest-hour))
        digest (if digest? queue [])
        out (concat now-file digest)]
    {:file (vec now-file) :digest (vec digest) :dropped (vec dropped)
     :state (cond-> (assoc state
                           :filed (reduce #(assoc %1 (:signature %2) now) (or filed {}) out)
                           :sent (into sent (repeat (+ (count now-file) (if digest? 1 0)) now))
                           :queue (if digest? [] queue))
              digest? (assoc :digest-day (local-date now)))}))

;;; Words

(defn message
  "The report for one ANOMALY with its EVIDENCE file."
  [{:keys [signature severity title fix]} evidence {:keys [auto-fix]}]
  (str "auto-triage (" (name severity) ", " signature "): " title
       ". Evidence: " evidence ". Suggested fix: " fix
       ". auto-fix: " (if auto-fix "on" "off") " (investigate and ask the person to approve the fix)."))

(defn digest-message
  "One report for ITEMS [[anomaly evidence]]."
  [items {:keys [auto-fix]}]
  (str "auto-triage digest, " (count items) " anomal" (if (= 1 (count items)) "y" "ies")
       " (auto-fix: " (if auto-fix "on" "off") "; investigate the worst and ask the person to approve fixes): "
       (str/join " | " (for [[{:keys [signature severity title fix]} ev] items]
                          (str (name severity) " " signature ": " title ". Evidence: " ev ". Suggested fix: " fix)))))

;;; I/O

(defn config-file [] (str (or (System/getenv "XDG_CONFIG_HOME") (str (System/getProperty "user.home") "/.config")) "/obs/triage.edn"))
(defn state-file [] (str (span/state-dir) "/triage.edn"))
(defn evidence-dir [] (str (span/state-dir) "/triage"))

(defn config []
  (merge defaults (try (edn/read-string (slurp (config-file))) (catch Exception _ nil))))

(defn read-state [] (or (try (edn/read-string (slurp (state-file))) (catch Exception _ nil)) {}))

(defn- write-state! [s] (fs/create-dirs (span/state-dir)) (spit (state-file) (pr-str s)))

(defn- sh-out [& argv]
  (try (:out (apply p/sh {:continue true :in ""} argv)) (catch Exception e (str "(" (ex-message e) ")"))))

(defn- cut [s] (if (> (count s) 200) (str (subs s 0 199) "…") s))

(defn process-tree
  "ps's forest lines that name SUBJECT (a label or service name), with ps's
  header; when none does, a line saying so and the 25 busiest processes."
  [subject]
  (let [lines (str/split-lines (or (sh-out "ps" "-eo" "pid,ppid,etimes,pcpu,rss,args" "--forest") ""))
        hits (when subject (filter #(str/includes? % subject) (rest lines)))]
    (if (seq hits)
      (str/join "\n" (map cut (take 80 (cons (first lines) hits))))
      (str "(no running process names " subject "; the 25 busiest)\n"
           (str/join "\n" (map cut (take 26 (str/split-lines (or (sh-out "ps" "-eo" "pid,ppid,etimes,pcpu,rss,args" "--sort=-pcpu") "")))))))))

(defn evidence!
  "Write ANOMALY's evidence: the obs window (WINDOW, a map of what obs knew
  over the last hour), the process tree and the log lines that name its
  subject. Returns the file."
  [{:keys [signature subject] :as anomaly} window log-lines now]
  (let [who (or (:service subject) (:label subject))
        f (str (evidence-dir) "/" (str/replace (str (java.time.Instant/ofEpochMilli now)) #"[:.]" "") "-"
               (str/replace signature #"[^A-Za-z0-9_-]+" "-") ".txt")]
    (fs/create-dirs (evidence-dir))
    (spit f (str "obs auto-triage evidence (T464), " (java.time.Instant/ofEpochMilli now) "\n\n"
                 "== anomaly\n" (with-out-str (pprint/pprint anomaly))
                 "\n== obs window, last hour (obs host, obs cpu, obs mem)\n" (with-out-str (pprint/pprint window))
                 "\n== processes (ps" (when who (str ", lines naming " who)) ")\n" (process-tree who)
                 "\n\n== log lines naming " (or who "it") " (Shepherd log, last 60)\n"
                 (str/join "\n" (take-last 60 (if who (filter #(str/includes? % who) log-lines) log-lines)))
                 "\n"))
    f))

(defn prune-evidence!
  "Delete evidence files older than 30 days."
  [now]
  (doseq [f (when (fs/directory? (evidence-dir)) (fs/list-dir (evidence-dir)))
          :when (< (.toMillis (fs/last-modified-time f)) (- now (* 30 day-ms)))]
    (fs/delete-if-exists f)))

(defn file!
  "Send TEXT to varv's intake, tagged :obs. Returns nil, or the error."
  [text]
  (let [varv (str (System/getProperty "user.home") "/.local/bin/varv")
        {:keys [exit out err]} (try (p/sh {:continue true :in ""} varv "say" "--from" "obs" text)
                                    (catch Exception e {:exit 1 :err (ex-message e)}))]
    (when-not (zero? exit) (str/trim (str err out)))))

(defn run!
  "Detect over FACTS, gate, write evidence and file into varv. OPTS: :now,
  :window (the obs window for evidence), :log-lines, :dry-run, and for tests
  :file! and :config (over the config file's).
  Returns {:filed [signature] :digest [signature] :dropped :queued :recovered
  :error}, :recovered being FACTS' services that ran again since they failed."
  [facts {:keys [now window log-lines dry-run] send! :file! :or {send! file!} :as opts}]
  (let [cfg (merge (config) (:config opts))]
    (let [state (read-state)]
      (cond
        (= :off (:mode cfg)) {:off true}
        ;; varv refused or was down: try again in an hour, not every five minutes.
        (and (not dry-run) (:error-at state) (< (- now (:error-at state)) 3600000)) {:backoff (:error state)}
        :else
        (let [anomalies (detect facts)
              {:keys [file digest dropped] new-state :state} (gate anomalies cfg state now)
              ;; Evidence is written when an anomaly is first seen, also for
              ;; one that waits for the digest, so it shows that moment.
              ev #(or (:evidence %) (if dry-run "(dry run)" (evidence! % window log-lines now)))
              singles (mapv #(assoc % :evidence (ev %)) file)
              digests (mapv #(assoc % :evidence (ev %)) digest)
              new-state (update new-state :queue #(mapv (fn [a] (assoc a :evidence (ev a))) %))
              ;; [anomalies-it-covers text]: each single, then the digest.
              msgs (concat (for [a singles] [[a] (message a (:evidence a) cfg)])
                           (when (seq digests) [[digests (digest-message (map (juxt identity :evidence) digests) cfg)]]))
              results (when-not dry-run (mapv (fn [[as text]] [as (send! text)]) msgs))
              errors (keep second results)
              ;; An unsent single is detected again next run; an unsent digest
              ;; goes back to the queue, since its anomalies may be over by then.
              unsent (when (and (seq digests) (second (last results))) digests)
              sent-ok (mapcat first (remove second results))
              ok? (set (map :signature sent-ok))
              shown #(mapv :signature (if dry-run % (filter (comp ok? :signature) %)))]
          (when-not dry-run (prune-evidence! now))
          (cond
            dry-run nil
            ;; What was sent counts as filed; what was not waits in the queue,
            ;; with its evidence, for a later run.
            (seq errors) (write-state! (assoc state :error (first errors) :error-at now
                                              :filed (reduce #(assoc %1 (:signature %2) now) (or (:filed state) {}) sent-ok)
                                              :sent (into (vec (:sent state)) (repeat (count (remove second results)) now))
                                              :queue (vec (distinct (concat (:queue new-state) unsent)))))
            :else (write-state! (dissoc new-state :error :error-at)))
          (span/record! "obs.triage" now 0 {:status (if (seq errors) "error" "ok")
                                             :attrs {:filed (count singles) :digest (count digests) :queued (count (:queue new-state))}})
          {:anomalies (mapv #(select-keys % [:signature :severity :title :fix]) anomalies)
           (if dry-run :would-file :filed) (shown singles)
           (if dry-run :would-digest :digest) (shown digests)
           :queued (mapv :signature (:queue new-state))
           :recovered (vec (sort (:recovered facts)))
           :dropped dropped :error (first errors)})))))
