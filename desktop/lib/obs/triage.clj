(ns obs.triage
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [clojure.pprint :as pprint]
            [clojure.string :as str]
            [obs.span :as span]))

(def defaults
  {:mode :immediate
   :min-severity :medium
   :quiet-days 7
   :auto-fix false
   :sink :utkik})

(def severity-rank {:low 0 :medium 1 :high 2})

(def day-ms 86400000)

(def idle-daemons
  #{"wireplumber" "pipewire" "pipewire-pulse" "dbus-daemon" "NetworkManager" "upowerd" "polkitd"
    "tailscaled" "elogind" "udevd" "nscd" "earlyoom" "speakersafetyd" "shepherd" "roder"
    "xdg-desktop-portal" "xdg-desktop-portal-gtk" "xdg-document-portal" "iwd" "ntpd"})

(defn cpu-anomalies [cpu-top]
  (for [{:keys [name core-pct]} cpu-top
        :when (and (idle-daemons name) (>= (or core-pct 0) 25))]
    {:signature (str "cpu:" name) :severity :high :subject {:label name}
     :title (format "%s at %.0f%% of a core for 30 minutes" name (double core-pct))
     :fix (str "restart it (herd restart " name " when a Home service runs it, else kill it and let its parent respawn it), then find what it spins on")}))

(defn crash-anomalies
  "Services Shepherd disabled today, those that crashed 5 times today and at
  least once after CRASH-SINCE, and those failing on 3 days of the week."
  [{:keys [crashes start-failures today recovered crash-since]}]
  (let [live? #(not (contains? (set recovered) (:service %)))
        crashes (filter live? crashes)
        by-svc (group-by :service (concat crashes (filter live? start-failures)))]
    (concat
     (for [{:keys [service day crashes disabled how last]} crashes
           :when (and (= day today) (or (pos? disabled)
                                     (and (>= crashes 5) (or (nil? crash-since) (nil? last) (>= (compare last crash-since) 0)))))]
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

(defn disk-anomalies [disk-alerts]
  (for [{:keys [key urgency title]} disk-alerts :when (= :critical urgency)]
    {:signature (str "disk:" (second key)) :severity :high :subject {:path (second key)}
     :title title :fix "make doctor lists the core dumps and caches; make gc DRY=1 the old generations"}))

(defn detect [{:keys [cpu-top disk-alerts] :as facts}]
  (->> (concat (cpu-anomalies cpu-top) (crash-anomalies facts) (disk-anomalies disk-alerts))
       (sort-by (comp - severity-rank :severity))
       vec))

(defn gate [anomalies {:keys [min-severity quiet-days]} state now]
  (let [{:keys [filed]} state
        quiet? #(when-let [at (get filed (:signature %))] (< (- now at) (* quiet-days day-ms)))
        {keep true low false} (group-by #(>= (severity-rank (:severity %)) (severity-rank min-severity)) anomalies)
        {quiet true fresh false} (group-by (comp boolean quiet?) keep)
        dropped (concat (for [a low] {:signature (:signature a) :why (str (name (:severity a)) " is below " (name min-severity))})
                        (for [a quiet] {:signature (:signature a) :why "filed within the quiet period"}))]
    {:file (vec fresh) :dropped (vec dropped)
     :state (assoc state :filed (reduce #(assoc %1 (:signature %2) now) (or filed {}) fresh))}))

(defn message [{:keys [signature severity title fix]} evidence {:keys [auto-fix]}]
  (str "auto-triage (" (name severity) ", " signature "): " title
       ". Evidence: " evidence ". Suggested fix: " fix
       ". auto-fix: " (if auto-fix "on" "off") " (investigate and ask the person to approve the fix)."))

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

(defn process-tree [subject]
  (let [lines (str/split-lines (or (sh-out "ps" "-eo" "pid,ppid,etimes,pcpu,rss,args" "--forest") ""))
        hits (when subject (filter #(str/includes? % subject) (rest lines)))]
    (if (seq hits)
      (str/join "\n" (map cut (take 80 (cons (first lines) hits))))
      (str "(no running process names " subject "; the 25 busiest)\n"
           (str/join "\n" (map cut (take 26 (str/split-lines (or (sh-out "ps" "-eo" "pid,ppid,etimes,pcpu,rss,args" "--sort=-pcpu") "")))))))))

(defn evidence! [{:keys [signature subject] :as anomaly} window log-lines now]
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

(defn prune-evidence! [now]
  (doseq [f (when (fs/directory? (evidence-dir)) (fs/list-dir (evidence-dir)))
          :when (< (.toMillis (fs/last-modified-time f)) (- now (* 30 day-ms)))]
    (fs/delete-if-exists f)))

(defn utkik-ingest-argv
  "Command argv that files anomaly A with EVIDENCE into utkik's Z3 policy gate
  as an inferred :obs trigger."
  [{:keys [signature severity title fix]} evidence text]
  (let [utkik (str (System/getProperty "user.home") "/.local/bin/utkik")]
    (cond-> [utkik "ingest" "--source" "obs" "--inferred"
             "--severity" (name (or severity :medium))
             "--signature" (str signature)]
      title (into ["--title" (str title)])
      evidence (into ["--evidence" (str evidence)])
      fix (into ["--fix" (str fix)])
      true (conj (str text)))))

(defn file-varv! [text]
  (let [varv (str (System/getProperty "user.home") "/.local/bin/varv")
        {:keys [exit out err]} (try (p/sh {:continue true :in ""} varv "say" "--from" "obs" text)
                                    (catch Exception e {:exit 1 :err (ex-message e)}))]
    (when-not (zero? exit) (str/trim (str err out)))))

(defn file-utkik! [anomaly evidence text]
  (let [argv (utkik-ingest-argv anomaly evidence text)
        {:keys [exit out err]} (try (apply p/sh {:continue true :in ""} argv)
                                    (catch Exception e {:exit 1 :err (ex-message e)}))]
    (if (zero? exit)
      nil
      (or (file-varv! text) nil))))

(defn file!
  ([text] (file-varv! text))
  ([anomaly evidence cfg text]
   (if (= :varv (:sink cfg))
     (file-varv! text)
     (file-utkik! anomaly evidence text))))

(defn run! [facts {:keys [now window log-lines dry-run] send! :file! :as opts}]
  (let [cfg (merge (config) (:config opts))]
    (let [state (read-state)]
      (cond
        (= :off (:mode cfg)) {:off true}
        (and (not dry-run) (:error-at state) (< (- now (:error-at state)) 3600000)) {:backoff (:error state)}
        :else
        (let [anomalies (detect facts)
              {:keys [file dropped] new-state :state} (gate anomalies cfg state now)
              ev #(or (:evidence %) (if dry-run "(dry run)" (evidence! % window log-lines now)))
              singles (mapv #(assoc % :evidence (ev %)) file)
              dispatch-one (fn [a]
                             (let [msg (message a (:evidence a) cfg)]
                               (if send!
                                 (send! msg)
                                 (file! a (:evidence a) cfg msg))))
              results (when-not dry-run (mapv (fn [a] [a (dispatch-one a)]) singles))
              errors (keep second results)
              sent-ok (map first (remove second results))
              ok? (set (map :signature sent-ok))
              shown #(mapv :signature (if dry-run % (filter (comp ok? :signature) %)))]
          (when-not dry-run (prune-evidence! now))
          (cond
            dry-run nil
            (seq errors) (write-state! (assoc state :error (first errors) :error-at now
                                              :filed (reduce #(assoc %1 (:signature %2) now) (or (:filed state) {}) sent-ok)))
            :else (write-state! (dissoc new-state :error :error-at)))
          (span/record! "obs.triage" now 0 {:status (if (seq errors) "error" "ok")
                                             :attrs {:filed (count singles)}})
          {:anomalies (mapv #(select-keys % [:signature :severity :title :fix]) anomalies)
           (if dry-run :would-file :filed) (shown singles)
           :recovered (vec (sort (:recovered facts)))
           :dropped dropped :error (first errors)})))))
