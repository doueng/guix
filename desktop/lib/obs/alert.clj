;; Alerts: a desktop notification when something needs the person, at most
;; once per key per interval, each also kept in alerts.jsonl so obs can list
;; what it said (T322). obs alert (the obs-collector loop, every 5 minutes)
;; checks earlyoom's kills, the Home Shepherd's crash loops and the root
;; filesystem's headroom (T458); builder-prebuild
;; alert sends the builder's through notify! too. obs.incidents loads only
;; for the checks, so builder-prebuild needs no SQLite.
(ns obs.alert
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [obs.span :as span]))

(defn state-file [] (str (span/state-dir) "/alerts.edn"))
(defn log-file [] (str (span/state-dir) "/alerts.jsonl"))

(defn read-state []
  (or (try (edn/read-string (slurp (state-file))) (catch Exception _ nil)) {}))

(defn- write-state! [s]
  (fs/create-dirs (span/state-dir))
  (spit (state-file) (pr-str s)))

(defn due?
  "Whether KEY may alert at NOW-MS under STATE: never sent, or last sent at
  least INTERVAL-MS ago."
  [state key now-ms interval-ms]
  (let [last (get-in state [:sent key])]
    (or (nil? last) (>= (- now-ms last) interval-ms))))

(defn- runtime-dir []
  (or (System/getenv "XDG_RUNTIME_DIR") (str "/run/user/" (str/trim (:out (p/sh "id" "-u"))))))

(defn send-desktop!
  "Show TITLE and TEXT with notify-send, whatever the timer's environment."
  [title text urgency]
  (let [rt (runtime-dir)]
    (try (p/shell {:continue true :out :string :err :string
                   :extra-env {"XDG_RUNTIME_DIR" rt
                               "DBUS_SESSION_BUS_ADDRESS" (or (System/getenv "DBUS_SESSION_BUS_ADDRESS") (str "unix:path=" rt "/bus"))}}
                  "notify-send" "-a" "obs" "-u" (name urgency) title text)
         (catch Exception _ nil))))

(defn notify!
  "Send alert KEY (TITLE, TEXT) unless KEY sent within INTERVAL-MS; record it.
  Returns true when sent. OPTS: :urgency (critical), :now, :send! for tests."
  [key title text interval-ms & [{:keys [urgency now send!] :or {urgency :critical}}]]
  (let [now (or now (System/currentTimeMillis))
        state (read-state)]
    (when (due? state key now interval-ms)
      ((or send! send-desktop!) title text urgency)
      (write-state! (assoc-in state [:sent key] now))
      (try (spit (log-file) (str (json/generate-string {:at (str (java.time.Instant/ofEpochMilli now)) :key (pr-str key)
                                                        :title title :text text})
                                 "\n")
                 :append true)
           (catch Exception _ nil))
      true)))

(defn resolve!
  "Mark alerts as over: each key in the sent state that PRED (a key, or a
  predicate on keys) matches gets a {:resolved true} row in alerts.jsonl, so
  doctor stops listing it, and leaves the state, so it is due again at once if
  it recurs (T480). Keys never sent or already resolved write nothing. Returns
  the keys resolved. OPTS: :now."
  [pred & [{:keys [now]}]]
  (let [now (or now (System/currentTimeMillis))
        pred (if (fn? pred) pred #(= pred %))
        state (read-state)
        ks (filter pred (keys (:sent state)))]
    (when (seq ks)
      (write-state! (update state :sent #(apply dissoc % ks)))
      (try (spit (log-file) (apply str (for [k ks]
                                         (str (json/generate-string {:at (str (java.time.Instant/ofEpochMilli now)) :key (pr-str k) :resolved true})
                                              "\n")))
                 :append true)
           (catch Exception _ nil)))
    (vec ks)))

;;; Checks: pure, over parsed inputs, each giving alerts {:key :title :text :interval-ms}.

(def minute 60000)

(defn kill-alerts
  "One alert for earlyoom KILLS (enriched, see obs.incidents/kills) after
  SINCE-MS: how many, and the biggest ones by label and memory."
  [kills since-ms]
  (let [ks (filter #(> (:at %) since-ms) kills)]
    (when (seq ks)
      (let [top (->> ks (sort-by #(- (or (:pss-mb %) 0))) (take 3)
                     (map #(str (or (:label %) (:name %)) (when (:pss-mb %) (str " " (:pss-mb %) " MB")))))]
        [{:key :earlyoom :interval-ms (* 30 minute)
          :title (str "earlyoom killed " (count ks) (if (= 1 (count ks)) " process" " processes"))
          :text (str (str/join ", " top) (when (> (count ks) 3) ", …") ". obs kills --list")}]))))

(defn crash-alerts
  "Alerts for Home Shepherd services in EXITS (obs.incidents/parse-exit rows
  with :ms) that crashed 5 or more times in 10 minutes before NOW-MS, or were
  disabled since SINCE-MS."
  [exits since-ms now-ms]
  (let [stop? #(#{"SIGTERM" "exit 0" "exit 143"} (:how %))
        disabled? #(str/starts-with? (:how %) "disabled")
        by-svc (group-by :service (remove stop? exits))]
    (vec (for [[svc es] (sort-by key by-svc)
               :let [recent (filter #(> (:ms %) (- now-ms (* 10 minute))) (remove disabled? es))
                     dis (filter #(and (disabled? %) (> (:ms %) since-ms)) es)]
               :when (or (>= (count recent) 5) (seq dis))]
           {:key [:crash svc] :interval-ms (* 60 minute)
            :title (if (seq dis) (str svc " was disabled") (str svc " is crash-looping"))
            :text (str (count recent) " abnormal exits in 10 minutes (" (str/join ", " (distinct (map :how recent))) ")"
                   (when (seq dis) "; Shepherd disabled it for respawning too fast, so it stays down until herd start ")
                   (when (seq dis) svc)
                   ". obs crashes")}))))

(def gb 1000000000)

(defn disk-usage
  "PATH's filesystem as {:path :free :total} in bytes, free as a user sees it."
  [path]
  (let [f (java.io.File. ^String path)]
    {:path path :free (.getUsableSpace f) :total (.getTotalSpace f)}))

(def laptop-disk
  "The laptop's thresholds (T458). Its scheduled guix gc keeps 25 GB free, so
  an alert means it could not: old generations or caches hold the space."
  {:low-gb 15 :low-pct 15 :critical-gb 5 :critical-pct 5
   :hint "disk-prune -n lists the caches it would free; make gc DRY=1 the old generations."})

(defn disk-alerts
  "An alert when the filesystem in USAGE ({:path :free :total}) runs low: below
  :low-gb or :low-pct free (LIMITS, laptop-disk by default) a normal one every
  6 hours, below :critical-gb or :critical-pct a critical one every hour. A
  missing percentage limit is not checked."
  ([usage] (disk-alerts usage laptop-disk))
  ([{:keys [path free total]} {:keys [low-gb low-pct critical-gb critical-pct hint]}]
   (when (and free total (pos? total))
     (let [pct (/ (* 100.0 free) total)
           below? (fn [limit-gb limit-pct] (or (< free (* limit-gb gb)) (and limit-pct (< pct limit-pct))))
           critical? (below? critical-gb critical-pct)]
       (when (or critical? (below? low-gb low-pct))
         [{:key [:disk path (if critical? :critical :low)]
           :interval-ms (* (if critical? 60 360) minute)
           :urgency (if critical? :critical :normal)
           :title (format "%s is %s: %.1f GB free" path (if critical? "almost full" "low on space") (/ free 1.0 gb))
           :text (format "%.0f%% of %.0f GB free. %s" pct (/ total 1.0 gb) hint)}])))))

(defn local-ms [ts]
  (.toEpochMilli (.toInstant (.atZone (java.time.LocalDateTime/parse ts (java.time.format.DateTimeFormatter/ofPattern "yyyy-MM-dd HH:mm:ss"))
                                      (java.time.ZoneId/systemDefault)))))

(defn check!
  "Check kills and crashes since the last run (at most an hour back) and the
  root filesystem's headroom, and notify. OPTS: :kills-log, :shepherd-log, :db,
  :disk ({:path :free :total}), :now, :send!. Returns the alerts sent."
  [{:keys [kills-log shepherd-log db disk now send!]}]
  (let [now (or now (System/currentTimeMillis))
        state (read-state)
        since (max (or (:checked state) 0) (- now (* 60 minute)))
        kills ((requiring-resolve 'obs.incidents/kills) kills-log since db)
        lines (when (fs/exists? shepherd-log)
                ((requiring-resolve 'obs.logs/tail-lines) shepherd-log (* 2 1024 1024)))
        parse-exit (requiring-resolve 'obs.incidents/parse-exit)
        exits (keep #(when-let [e (parse-exit %)] (assoc e :ms (local-ms (:at-local e)))) lines)
        alerts (concat (kill-alerts kills since) (crash-alerts exits since now)
                       (disk-alerts (or disk (disk-usage "/"))))
        sent (vec (for [{:keys [key title text interval-ms urgency] :as a} alerts
                        :when (notify! key title text interval-ms {:now now :send! send! :urgency (or urgency :critical)})]
                    (dissoc a :interval-ms :urgency)))]
    (write-state! (assoc (read-state) :checked now))
    sent))
