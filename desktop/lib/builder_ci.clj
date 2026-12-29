(ns builder-ci
  "Pure logic for Tier 2 remote Bazel CI on guix-builder: Bazel summary
  parsing, skip-if-unchanged decisions, alert/status formatting, doctor
  control-loop verdicts, and bazel-remote cache status formatting."
  (:require [clojure.edn :as edn]
            [clojure.string :as str])
  (:import [java.time Duration Instant]))

(def stale-hours 36)
(def stuck-hours 4)
(def cache-stale-hours 3)
(def min-free-gb 5)
(def min-cache-idle-hours 24)

(def server-error-exits
  "Bazel exit codes indicating a wedged or poisoned server/sandbox
  (LOCAL_ENVIRONMENTAL_ERROR = 36, BLAZE_INTERNAL_ERROR = 37)."
  #{36 37})

(defn server-error-exit?
  "True when Bazel exit code RC warrants shutting down a persistent warm server
  so subsequent fast runs do not inherit a poisoned JVM or sandbox."
  [rc]
  (contains? server-error-exits rc))

(defn status-cache-path
  "Local cache of guix-builder's last Tier 2 CI status, written by
  `builder-prebuild alert` and `builder-ci status` so `doctor` stays local."
  [home]
  (str home "/.cache/builder-prebuild/builder-ci-status.edn"))

(defn parse-status
  "Parse EDN text from `builder-ci status` into a status map, or nil."
  [text]
  (when-not (str/blank? text)
    (let [forms (try (edn/read-string (str "[" text "\n]")) (catch Exception _ nil))
          [m] forms]
      (when (and (= 1 (count forms)) (map? m) (or (:state m) (:rev m) (:error m)))
        m))))

(defn parse-bazel-summary
  "Extract structured test counts and failing target labels from Bazel test output."
  [log-text]
  (let [lines (str/split-lines (str log-text))
        failed-targets (->> lines
                            (keep (fn [l]
                                    (second (re-matches #"^(//\S+)\s+(?:FAILED|TIMEOUT|FLAKY)\b.*" l))))
                            distinct
                            vec)
        passed-lines (count (filter #(re-matches #"^//\S+\s+(?:\(cached\)\s+)?PASSED\b.*" %) lines))
        cached-lines (count (filter #(re-matches #"^//\S+\s+\(cached\)\s+PASSED\b.*" %) lines))
        [_ exec-n total-n pass-n] (re-find #"Executed (\d+) out of (\d+) tests: (\d+) tests? pass" (str log-text))
        [_ elapsed] (re-find #"Elapsed time:\s+([0-9.]+)s" (str log-text))]
    {:passed (or (some-> pass-n parse-long) passed-lines)
     :executed (or (some-> exec-n parse-long) (- passed-lines cached-lines))
     :total (or (some-> total-n parse-long) (+ passed-lines (count failed-targets)))
     :cached cached-lines
     :failed (count failed-targets)
     :failed-targets failed-targets
     :elapsed-s (some-> elapsed parse-double)}))

(defn skip-unchanged?
  "True when periodic CI can skip running because LAST already passed for the
  same rev, config, and target list."
  [last-status {:keys [rev config targets only-if-changed?]}]
  (boolean
   (and only-if-changed?
        (map? last-status)
        (= :ok (:state last-status))
        (true? (:ok? last-status))
        (= rev (:rev last-status))
        (= (or config "verify") (or (:config last-status) "verify"))
        (= (vec targets) (vec (:targets last-status))))))

(defn no-room
  "Why the builder should not take a run now, or nil when it has room, from the
  CI STATUS and its /proc/loadavg and /proc/meminfo as one TEXT (nil when it did
  not answer). A run leaves the one-minute load of its four jobs behind for minutes,
  so the limit is above that: a shared builder still beats the laptop."
  [status text]
  (let [load (some-> (re-find #"^\s*([0-9.]+) " (str text)) second parse-double)
        avail-mb (some-> (re-find #"(?m)^MemAvailable:\s+(\d+)" (str text)) second parse-long (quot 1024))]
    (cond
      (not (and load avail-mb)) "it did not answer"
      (= :running (:state status)) (str "it runs CI for " (:rev status))
      (> load 14.0) (str "load " load)
      (< avail-mb 4000) (str avail-mb " MB memory available"))))

(defn- hours-since [^Instant now t]
  (when t
    (try (/ (.toMinutes (Duration/between (Instant/parse (str t)) now)) 60.0)
         (catch Exception _ nil))))

(defn- short-rev [rev]
  (when rev (subs (str rev) 0 (min 12 (count (str rev))))))

(defn- fmt-dur [secs]
  (when (number? secs)
    (let [s (long (Math/round (double secs)))]
      (cond (< s 60) (str s "s")
            (< s 3600) (format "%dm%02ds" (quot s 60) (rem s 60))
            :else (format "%dh%02dm" (quot s 3600) (quot (rem s 3600) 60))))))

(defn alert-line
  "Alert text for builder-ci STATUS at NOW, or nil when healthy."
  [status ^Instant now]
  (cond
    (nil? status) nil
    (:error status) (str "builder ci: " (:error status))
    (= :running (:state status))
    (when (> (or (hours-since now (:started status)) 0) stuck-hours)
      (str "builder ci: " (short-rev (:rev status)) " has been running since " (:started status)
           "; log " (:log status)))
    (false? (:ok? status))
    (let [ft (:failed-targets status)
          preview (when (seq ft)
                    (str " (" (str/join ", " (take 3 ft))
                         (when (> (count ft) 3) (str " +" (- (count ft) 3) " more")) ")"))]
      (str "builder ci: " (short-rev (:rev status)) " failed" preview
           (when (:error status) (str ": " (:error status)))
           (when (:log status) (str "; log " (:log status)))))
    (and (:finished status) (>= (or (hours-since now (:finished status)) 0) stale-hours))
    (str "builder ci: no full verification run since " (:finished status))))

(defn ok-line
  "One-line human summary for a healthy or in-progress builder-ci STATUS."
  [status ^Instant now]
  (let [rev (short-rev (:rev status))
        ago (fn [t]
              (if-let [h (hours-since now t)]
                (if (< h 1) "<1h ago" (str (Math/round h) "h ago"))
                "?"))]
    (cond
      (nil? status) "builder ci: no run recorded yet; run `make ci`"
      (= :running (:state status))
      (str "builder ci: running " rev " (" (or (:config status) "verify") "), started " (ago (:started status)))
      :else
      (str "builder ci: ok, " rev " (" (or (:config status) "verify")
           ", " (or (:passed status) 0) " passed"
           (when-let [d (fmt-dur (:duration-s status))] (str " in " d))
           ", " (ago (:finished status)) ")"))))

(defn doctor-item
  "Doctor control-loop item for cached builder-ci status ({:fetched-at :status})."
  [cache ^Instant now]
  (let [age (some->> (:fetched-at cache) (hours-since now))]
    (cond
      (nil? cache)
      {:level :ok
       :text "builder ci: no cached status yet (run `builder-ci status` or wait for builder-alert)"}

      (or (nil? age) (>= age cache-stale-hours))
      {:level :warn
       :text (str "builder ci: cached status was fetched " (:fetched-at cache) "; is builder-alert running?")
       :fix {:cmd "builder-ci status"}}

      (nil? (:status cache))
      {:level :ok
       :text "builder ci: no remote full run recorded yet; run `make ci`"}

      :else
      (if-let [line (alert-line (:status cache) now)]
        {:level :bad
         :text line
         :fix {:cmd "builder-ci logs" :why "Tier 2 full verification on guix-builder failed or stalled"}}
        {:level :ok
         :text (ok-line (:status cache) now)}))))

(defn format-cache-status
  "Format bazel-remote's /status JSON map into a concise multi-line summary."
  [m]
  (let [mb (fn [b] (format "%.1f MB" (/ (double (or b 0)) (* 1024 1024))))
        gb (fn [b] (format "%.2f GB" (/ (double (or b 0)) (* 1024 1024 1024))))
        curr (long (or (:CurrSize m) 0))
        uncomp (long (or (:UncompressedSize m) 0))
        max-b (long (or (:MaxSize m) 0))
        pct (if (pos? max-b) (* 100.0 (/ (double curr) max-b)) 0.0)
        ratio (if (pos? curr) (/ (double uncomp) curr) 1.0)]
    (str (format "bazel-remote: %s / %s (%.1f%%), %d items, uncompressed %s (%.1fx zstd)"
                 (mb curr) (gb max-b) pct (long (or (:NumFiles m) 0)) (mb uncomp) ratio))))

(defn parse-cache-metrics
  "The LRU facts in bazel-remote's /metrics TEXT, or nil when the server does not
  export them. Counters start at zero when the server starts."
  [text]
  (let [value (fn [series]
                (some-> (re-find (re-pattern (str "(?m)^" (java.util.regex.Pattern/quote series) " (\\S+)$")) (str text))
                        second parse-double))
        ac (fn [status] (or (value (str "bazel_remote_incoming_requests_total{kind=\"ac\",method=\"get\",status=\"" status "\"}")) 0.0))
        evicted (value "bazel_remote_disk_cache_evicted_bytes_total")
        idle (value "bazel_remote_disk_cache_longest_item_idle_time_seconds")
        s3-hits (value "bazel_remote_s3_cache_hits")
        s3-misses (value "bazel_remote_s3_cache_misses")]
    (when (and evicted idle)
      {:evicted-bytes evicted :oldest-idle-s idle :ac-hits (ac "hit") :ac-misses (ac "miss")
       :s3-backed? (boolean (or s3-hits s3-misses)) :s3-hits (or s3-hits 0.0) :s3-misses (or s3-misses 0.0)})))

(defn cache-verdict
  "How the LRU is doing, from parse-cache-metrics. A warm LRU is always nearly
  full, so fullness says nothing: it thrashes when it evicts entries that were
  used within min-cache-idle-hours. File times can miss recent uses (relatime,
  existence checks), so :oldest-idle-s may be too long but never too short, and
  thrashing may be reported late. Evictions count from the server's start, not today."
  [{:keys [evicted-bytes oldest-idle-s s3-backed?] :as metrics}]
  (cond
    (nil? metrics) :unknown
    (zero? evicted-bytes) :no-evictions
    (< oldest-idle-s (* 3600 min-cache-idle-hours)) (if s3-backed? :spilling :thrashing)
    :else :healthy))

(defn format-cache-verdict
  "One line on evictions, retention and Action Cache hits, starting with WARNING
  only when the cache thrashes."
  [{:keys [evicted-bytes oldest-idle-s ac-hits ac-misses s3-backed? s3-hits s3-misses] :as metrics}]
  (let [verdict (cache-verdict metrics)
        gb (fn [] (format "%.2f GB" (/ evicted-bytes 1024.0 1024.0 1024.0)))
        idle (fn [] (format "%.1f h" (/ oldest-idle-s 3600.0)))
        lookups (+ (or ac-hits 0) (or ac-misses 0))
        hits (if (pos? lookups)
               (format "; action cache hits %.0f%% of %d" (* 100.0 (/ ac-hits lookups)) (long lookups))
               "; no action cache lookups yet")
        s3-lookups (+ (or s3-hits 0) (or s3-misses 0))
        hits (if s3-backed?
               (str hits (if (pos? s3-lookups)
                           (format "; s3 cold tier hits %.0f/%.0f" (double s3-hits) (double s3-lookups))
                           "; s3 cold tier active"))
               hits)]
    (case verdict
      :unknown "lru: unknown, the server exports no eviction metrics (they need --enable_endpoint_metrics, so deploy the builder)"
      :no-evictions (str "lru: ok, nothing evicted since the server started" hits)
      :healthy (str "lru: ok, evicted " (gb) " since the server started, oldest entry idle " (idle) hits)
      :spilling (str "lru: ok (s3-backed), evicted " (gb) " locally, oldest entry idle " (idle) hits)
      :thrashing (str "WARNING lru: thrashing, evicted " (gb) " since the server started and the oldest entry was used only "
                      (idle) " ago (want " min-cache-idle-hours " h)" hits
                      "; see the disk budget in modules/engstrand/system/bazel-cache.scm before raising the cap"))))

(defn parse-args
  "Parse CLI flags for builder-ci subcommands."
  [args]
  (loop [[a & more :as all] args acc {:pos [] :targets []}]
    (cond
      (empty? all) acc
      (= a "--wait") (recur more (assoc acc :wait? true))
      (= a "--if-room") (recur more (assoc acc :if-room? true))
      (= a "--only-if-changed") (recur more (assoc acc :only-if-changed? true))
      (= a "--edn") (recur more (assoc acc :edn? true))
      (= a "--json") (recur more (assoc acc :json? true))
      (= a "--notify") (recur more (assoc acc :notify? true))
      (= a "--rev") (recur (rest more) (assoc acc :rev (first more)))
      (= a "--config") (recur (rest more) (assoc acc :config (first more)))
      (= a "--trigger") (recur (rest more) (assoc acc :trigger (first more)))
      (= a "--targets") (recur (rest more) (update acc :targets into (remove str/blank? (str/split (str (first more)) #","))))
      (= a "--state") (recur (rest more) (assoc acc :state (first more)))
      (= a "--git-dir") (recur (rest more) (assoc acc :git-dir (first more)))
      (= a "--bazel") (recur (rest more) (assoc acc :bazel (first more)))
      (= a "--profile") (recur (rest more) (assoc acc :profile (first more)))
      (str/starts-with? a "--rev=") (recur more (assoc acc :rev (subs a 6)))
      (str/starts-with? a "--config=") (recur more (assoc acc :config (subs a 9)))
      (str/starts-with? a "--trigger=") (recur more (assoc acc :trigger (subs a 10)))
      (str/starts-with? a "--targets=") (recur more (update acc :targets into (remove str/blank? (str/split (subs a 10) #","))))
      (str/starts-with? a "--state=") (recur more (assoc acc :state (subs a 8)))
      (str/starts-with? a "--git-dir=") (recur more (assoc acc :git-dir (subs a 10)))
      (str/starts-with? a "--bazel=") (recur more (assoc acc :bazel (subs a 8)))
      (str/starts-with? a "--profile=") (recur more (assoc acc :profile (subs a 10)))
      :else (recur more (update acc :pos conj a)))))
