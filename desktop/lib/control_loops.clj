(ns control-loops
  "Verdicts on control loops that can die without an error: each one reads a
  loop's own counters and says whether the loop did its job, not only whether
  its process runs. Each of these was found dead only weeks later, by hand:
  j313 routing no frame-critical task, segel blurring the full screen at 12 fps
  while idle, frame telemetry absent from factd, a sim-hunter nightly that never
  finished. Pure: desktop/bin/doctor gathers the inputs, and each verdict
  is a doctor item {:level :ok|:warn|:bad :text ...}."
  (:require [clojure.edn :as edn]
            [clojure.string :as str])
  (:import [java.time Duration Instant]))

(defn- item [level text & [fix]] (cond-> {:level level :text text} fix (assoc :fix fix)))

(defn- delta [before after k]
  (when (and (number? (get before k)) (number? (get after k)))
    (- (get after k) (get before k))))

;;; segel: an idle desktop draws no full-screen frame

(defn segel-idle-item
  "Judge two `segel.main/perf` samples taken MS apart. A window without a single
  client commit is idle; a full-damage frame then is a repaint nothing asked for.
  BEFORE nil means segel did not answer, which is not a loop failure here."
  [before after ms]
  (let [commits (delta before after :client-commits)
        full (delta before after :full-damage)
        frames (delta before after :frames)
        secs (/ (double ms) 1000)]
    (cond
      (or (nil? before) (nil? after))
      (item :ok "segel idle repaint: segel does not answer on its socket; skipped")

      (or (nil? commits) (nil? full) (nil? frames))
      (item :warn "segel idle repaint: segel.main/perf lacks :client-commits, :full-damage or :frames"
            {:cmd "segel ctl '(segel.main/perf)'"})

      (pos? commits)
      (item :ok (format "segel idle repaint: not idle during the %.0f s sample (%d client commits); not judged" secs commits))

      (pos? full)
      (item :bad (format "segel repainted the full screen %d times in %.0f s with no client commit (%.1f fps idle)"
                         full secs (/ full secs))
            {:cmd "segel ctl '(segel.main/perf)'"
             :why "an idle desktop should draw nothing; a blur, glass or animation keeps damaging the whole output"})

      :else
      (item :ok (format "segel idle: %d frames, none full-screen, in %.0f s" frames secs)))))

;;; factd: telemetry arrives and none of it is lost

(def frame-fact-window-min 10)
(def manifest-warn-ratio 0.8)

(defn factd-items
  "Judge `factd status` (STATUS, nil when factd does not answer) and the age in
  seconds of the newest :segel/frame-draw-us datom (FRAME-AGE-S, nil when none in
  the window, :error when the query itself failed). SEGEL? says whether a segel runs, since only then must frames arrive."
  [status frame-age-s segel?]
  (if (nil? status)
    [(item :warn "factd does not answer `factd status`; no telemetry is being stored"
           {:cmd "herd status factd"})]
    (let [{:keys [failed-ring-batches torn-bytes sealed-count manifest-segs-max]} status
          ratio (when (and (number? sealed-count) (number? manifest-segs-max) (pos? manifest-segs-max))
                  (/ (double sealed-count) manifest-segs-max))
          xs (cond-> []
               (and (number? failed-ring-batches) (pos? failed-ring-batches))
               (conj (item :bad (str "factd lost " failed-ring-batches " ring batches it could not store")
                           {:cmd "herd status factd" :why "see factd's log for the store error"}))

               (nil? torn-bytes)
               (conj (item :warn "factd status reports no :torn-bytes; the installed factd predates the check"
                           {:cmd "make home"}))

               (and (number? torn-bytes) (pos? torn-bytes))
               (conj (item :bad (str "factd rings lost " torn-bytes " torn bytes (two writers on one ring?)")
                           {:cmd "ls -l $XDG_RUNTIME_DIR/virke-facts/rings"}))

               (nil? ratio)
               (conj (item :warn "factd status reports no :manifest-segs-max; the installed factd predates the check"
                           {:cmd "make home"}))

               (and ratio (>= ratio manifest-warn-ratio))
               (conj (item :warn (format "factd manifest holds %d of %d segments (%.0f%%)" sealed-count manifest-segs-max (* 100 ratio))
                           {:cmd "facts seal" :why "past the limit factd must merge segments before it can seal"}))

               (= :error frame-age-s)
               (conj (item :warn "facts q failed, so segel's frame telemetry was not checked"
                           {:cmd "facts range 10m"}))

               (and segel? (nil? frame-age-s))
               (conj (item :bad (str "no :segel/frame-draw-us in factd for " frame-fact-window-min " min while segel runs")
                           {:cmd "facts range 10m" :why "segel's frame telemetry is dead"})))]
      (if (seq xs)
        xs
        [(item :ok (str "factd: no lost batches or torn bytes, manifest " (Math/round (* 100 ratio)) "% full"
                        (when (number? frame-age-s) (str ", newest frame fact " (long frame-age-s) " s old"))))]))))

;;; j313-sched: the scheduler routes frame-critical tasks

(def j313-max-age-ms 10000)

(defn j313-item
  "Judge `j313-schedctl status` (STATUS, nil when it fails). Active means
  sched_ext is enabled with j313's stats map pinned. The policy map's age shows
  j313-schedd's loop runs; the focus map must have been stamped with a compositor
  tgid, or no task can be routed as compositor or focused. Its age is not judged:
  an idle segel draws no frame, so it rightly ages."
  [status]
  (let [{:keys [state stats policy focus]} status
        {:keys [compositor focused normal]} (:dispatches stats)
        pol-age (:age-ms policy)]
    (cond
      (not (and (= "enabled" state) stats))
      (item :ok "j313-sched: not active; skipped")

      (or (nil? pol-age) (> pol-age j313-max-age-ms))
      (item :bad (str "j313-schedd's policy map is " (if pol-age (str (quot pol-age 1000) " s old") "never written")
                      "; its control loop has stopped")
            {:cmd "sudo herd status j313-schedd"})

      (or (nil? (:age-ms focus)) (not (pos? (or (:compositor-tgid focus) 0))))
      (item :bad "j313-sched's focus map has no compositor: segel never told it which task draws frames"
            {:cmd "j313-schedctl status" :why "without it no dispatch is compositor or focused"})

      (zero? (+ (or compositor 0) (or focused 0)))
      (item :bad (str "j313-sched dispatched 0 compositor or focused tasks (" (or normal 0) " normal)")
            {:cmd "j313-schedctl status" :why "the priority classes are dead"})

      :else
      (item :ok (str "j313-sched: " compositor " compositor and " focused " focused dispatches")))))

;;; sim-hunter: the nightly ran, recently, and passed

(def sim-stale-hours 36)

(defn sim-status-cache
  "Where builder-prebuild alert leaves the builder's last-run.edn for doctor, which
  must stay local and fast and so never ssh-es to the builder."
  [home]
  (str home "/.cache/builder-prebuild/sim-hunter-status.edn"))
(def sim-cache-stale-hours 3)

(defn- hours-since [^Instant now at]
  (try (/ (.toMinutes (Duration/between (Instant/parse (str at)) now)) 60.0)
       (catch Exception _ nil)))

(defn parse-sim-status
  "The answer to `sim-hunter status` ({:exit :out :err}) as last-run.edn's map, nil when
  no night has run, or {:error TEXT} for anything else. Prose is EDN too: read-string
  takes `sim-hunter: 0 recorded findings` for the symbol sim-hunter:, so the text must be
  one whole form."
  [{:keys [exit out err]}]
  (let [forms (when (and (= 0 exit) (not (str/blank? out)))
                (try (edn/read-string (str "[" out "\n]")) (catch Exception _ nil)))
        [run] forms
        said (or (first (remove str/blank? (mapcat #(str/split-lines (str %)) [out err]))) "nothing")
        said (str/trim (subs said 0 (min 200 (count said))))]
    (cond
      (not= 0 exit) {:error (str "exit " exit ": " said)}
      (and (= 1 (count forms)) (or (nil? run) (and (map? run) (:at run)))) run
      :else {:error (str "not a last-run.edn map: " said)})))

(defn sim-hunter-problem
  "The alert line for sim-hunter's LAST-RUN (see parse-sim-status) at NOW, nil when the
  last night ran clean within sim-stale-hours. A builder that has just got the nightly
  has no run yet: MISSING-SINCE, when it was first seen without one, gives it that long."
  [last-run now & [missing-since]]
  (cond
    (and (some? last-run) (nil? (:at last-run)))
    (str "sim-hunter: status unreadable on the builder: " (or (:error last-run) (pr-str last-run)))
    (nil? last-run) (when-not (< (or (hours-since now missing-since) sim-stale-hours) sim-stale-hours)
                      "sim-hunter: the nightly has never written last-run.edn")
    (not (:ok? last-run)) (str "sim-hunter: the " (:at last-run) " night failed: " (:error last-run))
    (>= (or (hours-since now (:at last-run)) 0) sim-stale-hours)
    (str "sim-hunter: no nightly since " (:at last-run))))

(defn sim-hunter-item
  "Judge the status builder-prebuild alert cached from the builder (CACHE is
  {:fetched-at :last-run :missing-since}, nil when never written) at NOW."
  [cache now]
  (let [age (some->> (:fetched-at cache) (hours-since now))]
    (cond
      (nil? cache)
      (item :warn "sim-hunter: no cached nightly status; the builder-alert timer writes it hourly"
            {:cmd "builder-prebuild alert"})

      (or (nil? age) (>= age sim-cache-stale-hours))
      (item :warn (str "sim-hunter: the cached status was fetched " (:fetched-at cache) "; is the builder-alert timer running?")
            {:cmd "herd status builder-alert"})

      :else
      (if-let [line (sim-hunter-problem (:last-run cache) now (:missing-since cache))]
        (item :bad line {:cmd "builder-prebuild alert" :why "the trace path is in the night's last-run.edn"})
        (item :ok (if-let [run (:last-run cache)]
                    (str "sim-hunter: the " (:at run) " nightly passed")
                    (str "sim-hunter: waiting for its first night since " (:missing-since cache))))))))
