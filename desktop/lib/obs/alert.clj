(ns obs.alert
  (:require [babashka.fs :as fs]
            [session]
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

(defn due? [state key now-ms interval-ms]
  (let [last (get-in state [:sent key])]
    (or (nil? last) (>= (- now-ms last) interval-ms))))

(defn- runtime-dir []
  (session/runtime-dir))

(defn- shell-quote [s]
  (str "'" (str/replace (str s) "'" "'\"'\"'") "'"))

(defn- kaj-term-cmd [sh-cmd]
  (str "KAJ_FOCUS=1 ~/.local/bin/mux-terminal tab.new -- sh -lc " (shell-quote sh-cmd)))

(defn send-desktop!
  ([title text urgency] (send-desktop! title text urgency nil))
  ([title text urgency {:keys [action-cmd action-label transient?]}]
   (let [rt (runtime-dir)
         argv (cond-> ["notify-send" "-a" "obs" "-u" (name urgency)]
                transient? (into ["-h" "boolean:transient:true"])
                (not (str/blank? action-cmd)) (into ["-h" (str "string:x-segel-cmd:" action-cmd)])
                (not (str/blank? action-label)) (into ["-h" (str "string:x-segel-label:" action-label)])
                true (into [title text]))]
     (try (apply p/shell {:continue true :out :string :err :string
                          :extra-env {"XDG_RUNTIME_DIR" rt
                                      "DBUS_SESSION_BUS_ADDRESS" (or (System/getenv "DBUS_SESSION_BUS_ADDRESS") (str "unix:path=" rt "/bus"))}}
                 argv)
          (catch Exception _ nil)))))

(defn notify! [key title text interval-ms & [{:keys [urgency now send! action-cmd action-label transient?] :or {urgency :critical}}]]
  (let [now (or now (System/currentTimeMillis))
        state (read-state)]
    (when (due? state key now interval-ms)
      (if send!
        (send! title text urgency)
        (send-desktop! title text urgency {:action-cmd action-cmd :action-label action-label :transient? transient?}))
      (write-state! (assoc-in state [:sent key] now))
      (try (spit (log-file) (str (json/generate-string (cond-> {:at (str (java.time.Instant/ofEpochMilli now)) :key (pr-str key)
                                                                :title title :text text}
                                                         (not (str/blank? action-cmd)) (assoc :action-cmd action-cmd)))
                                 "\n")
                 :append true)
           (catch Exception _ nil))
      true)))

(defn resolve! [pred & [{:keys [now]}]]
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

(def minute 60000)

(defn kill-alerts [kills since-ms]
  (let [ks (filter #(> (:at %) since-ms) kills)]
    (when (seq ks)
      (let [top (->> ks (sort-by #(- (or (:pss-mb %) 0))) (take 3)
                     (map #(str (or (:label %) (:name %)) (when (:pss-mb %) (str " " (:pss-mb %) " MB")))))]
        [{:key :earlyoom :interval-ms (* 30 minute)
          :title (str "earlyoom killed " (count ks) (if (= 1 (count ks)) " process" " processes"))
          :text (str (str/join ", " top) (when (> (count ks) 3) ", …") ". obs kills --list")
          :action-label "Inspect kills"
          :action-cmd (kaj-term-cmd "obs kills --list; echo; read -r -p 'Press Enter to close...' _")}]))))

(defn crash-alerts [exits since-ms now-ms]
  (let [stop? #(#{"SIGTERM" "exit 0" "exit 143"} (:how %))
        disabled? #(str/starts-with? (:how %) "disabled")
        by-svc (group-by :service (remove stop? exits))]
    (vec (for [[svc es] (sort-by key by-svc)
               :let [recent (filter #(> (:ms %) (- now-ms (* 10 minute))) (remove disabled? es))
                     dis (filter #(and (disabled? %) (> (:ms %) since-ms)) es)
                     safe-svc (str/replace (str svc) #"[^A-Za-z0-9._-]" "")]
               :when (or (>= (count recent) 5) (seq dis))]
           {:key [:crash svc] :interval-ms (* 60 minute)
            :title (if (seq dis) (str svc " was disabled") (str svc " is crash-looping"))
            :text (str (count recent) " abnormal exits in 10 minutes (" (str/join ", " (distinct (map :how recent))) ")"
                   (when (seq dis) "; Shepherd disabled it for respawning too fast, so it stays down until herd start ")
                   (when (seq dis) svc)
                   ". obs crashes")
            :action-label (str "Inspect " safe-svc)
            :action-cmd (kaj-term-cmd (str "obs crashes; echo; herd status " safe-svc
                                           "; echo; tail -n 40 ~/.local/state/" safe-svc ".log 2>/dev/null; echo; read -r -p 'Press Enter to close...' _"))}))))

(def gb 1000000000)

(defn disk-usage [path]
  (let [f (java.io.File. ^String path)]
    {:path path :free (.getUsableSpace f) :total (.getTotalSpace f)}))

(def laptop-disk
  {:low-gb 15 :low-pct 15 :critical-gb 5 :critical-pct 5
   :hint "disk-prune -n lists the caches it would free; make gc DRY=1 the old generations."
   :action-label "Run disk-prune -n"
   :action-cmd (kaj-term-cmd "~/.local/bin/disk-prune -n; echo; read -r -p 'Press Enter to close...' _")})

(defn disk-alerts
  ([usage] (disk-alerts usage laptop-disk))
  ([{:keys [path free total]} {:keys [low-gb low-pct critical-gb critical-pct hint action-label action-cmd]}]
   (when (and free total (pos? total))
     (let [pct (/ (* 100.0 free) total)
           below? (fn [limit-gb limit-pct] (or (< free (* limit-gb gb)) (and limit-pct (< pct limit-pct))))
           critical? (below? critical-gb critical-pct)]
       (when (or critical? (below? low-gb low-pct))
         [(cond-> {:key [:disk path (if critical? :critical :low)]
                   :interval-ms (* (if critical? 60 360) minute)
                   :urgency (if critical? :critical :normal)
                   :title (format "%s is %s: %.1f GB free" path (if critical? "almost full" "low on space") (/ free 1.0 gb))
                   :text (format "%.0f%% of %.0f GB free. %s" pct (/ total 1.0 gb) hint)}
            action-label (assoc :action-label action-label)
            action-cmd (assoc :action-cmd action-cmd))])))))

(defn resolve-disk!
  "Resolve USAGE's disk alerts whose level no longer holds. The level must also be gone
  with a tenth less free, so a disk at the limit does not alert and resolve by turns."
  [{:keys [path free] :as usage} limits & [opts]]
  (let [standing (set (map :key (mapcat #(disk-alerts (assoc usage :free %) limits) [free (* 0.9 free)])))]
    (resolve! #(and (vector? %) (= [:disk path] (take 2 %)) (not (standing %))) opts)))

(defn local-ms [ts]
  (.toEpochMilli (.toInstant (.atZone (java.time.LocalDateTime/parse ts (java.time.format.DateTimeFormatter/ofPattern "yyyy-MM-dd HH:mm:ss"))
                                      (java.time.ZoneId/systemDefault)))))

(defn check! [{:keys [kills-log shepherd-log db disk now send!]}]
  (let [now (or now (System/currentTimeMillis))
        state (read-state)
        since (max (or (:checked state) 0) (- now (* 60 minute)))
        kills ((requiring-resolve 'obs.incidents/kills) kills-log since db)
        lines (when (fs/exists? shepherd-log)
                ((requiring-resolve 'obs.logs/tail-lines) shepherd-log (* 2 1024 1024)))
        parse-exit (requiring-resolve 'obs.incidents/parse-exit)
        exits (keep #(when-let [e (parse-exit %)] (assoc e :ms (local-ms (:at-local e)))) lines)
        usage (or disk (disk-usage "/"))
        alerts (concat (kill-alerts kills since) (crash-alerts exits since now) (disk-alerts usage))
        sent (vec (for [{:keys [key title text interval-ms urgency action-cmd action-label] :as a} alerts
                        :when (notify! key title text interval-ms
                                       {:now now :send! send! :urgency (or urgency :critical)
                                        :action-cmd action-cmd :action-label action-label})]
                    (dissoc a :interval-ms :urgency :action-cmd :action-label)))]
    (resolve-disk! usage laptop-disk {:now now})
    (write-state! (assoc (read-state) :checked now))
    sent))
