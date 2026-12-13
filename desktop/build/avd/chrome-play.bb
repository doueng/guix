;; Chrome playback of the AVD bench streams (T478): an isolated Flatpak Chrome
;; (its own profile, started through chrome-unified) on a hidden test-display
;; plays each stream from ~/.cache/avd-bench (make them with `bench.bb streams`)
;; and reports the decoder Chrome picked, dropped frames, Chrome's CPU and system
;; power.  --sw runs the same with software decode, the before case.
;; Kills only the processes of its own profile, never your Chrome.
;;
;;   snabb desktop/build/avd/chrome-play.bb [--sw] [--seconds 15] [NAME..]
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[cheshire.core :as json]
         '[clojure.java.io :as io]
         '[clojure.pprint :refer [pprint]]
         '[clojure.string :as str])

(def root (str (fs/canonicalize (fs/path (fs/parent *file*) "../../.."))))
(def opts (loop [[a b :as args] *command-line-args* m {:seconds 15 :names []}]
            (cond (empty? args) m
                  (= a "--sw") (recur (rest args) (assoc m :sw true))
                  (= a "--seconds") (recur (drop 2 args) (assoc m :seconds (parse-long b)))
                  :else (recur (rest args) (update m :names conj a)))))
(def bench-dir (str (fs/home) "/.cache/avd-bench"))
(def files (let [all (sort (map str (fs/glob bench-dir "*.{mp4,webm,mkv}")))]
             (if (seq (:names opts))
               (for [n (:names opts)] (or (first (filter #(= n (fs/strip-ext (fs/file-name %))) all)) (throw (ex-info (str "no stream " n) {}))))
               (remove #(str/includes? % "/av1-") all))))

(def pid-self (.pid (java.lang.ProcessHandle/current)))
(def display (str "avd-chrome-" pid-self))
(def profile (str (fs/home) "/.var/app/com.google.Chrome/avd-chrome-play-" pid-self))
(defn sh [& args] (apply p/sh args))
(defn td [& args] (apply sh "test-display" "--name" display args))

(defn wait-for [pred ms]
  (loop [left ms] (let [v (pred)] (cond v v (pos? left) (do (Thread/sleep 250) (recur (- left 250))) :else nil))))

(defn all-procs []
  (for [f (.listFiles (io/file "/proc")) :when (re-matches #"\d+" (.getName f))
        :let [pid (parse-long (.getName f))
              cmd (try (slurp (str "/proc/" pid "/cmdline")) (catch Exception _ ""))
              stat (try (slurp (str "/proc/" pid "/stat")) (catch Exception _ ""))
              ppid (some-> (re-find #"\) \S+ (\d+)" stat) second parse-long)]]
    {:pid pid :ppid ppid :cmd cmd :stat stat}))

(defn test-procs
  "Processes of this run's profile and their descendants, never the user's Chrome."
  []
  (let [all (all-procs) roots (set (map :pid (filter #(str/includes? (:cmd %) profile) all)))]
    (loop [seen roots]
      (let [nxt (into seen (map :pid (filter #(contains? seen (:ppid %)) all)))]
        (if (= nxt seen) (filter #(seen (:pid %)) all) (recur nxt))))))

(defn cpu-ticks [procs]
  (reduce + (for [{:keys [stat]} procs :when (seq stat)
                  :let [f (str/split (str/trim (subs stat (inc (str/last-index-of stat ")")))) #" ")]]
              (+ (parse-long (nth f 11)) (parse-long (nth f 12))))))

(defn stop-chrome! []
  (doseq [{:keys [pid]} (test-procs)] (sh "kill" "-TERM" (str pid)))
  (wait-for #(empty? (test-procs)) 10000)
  (doseq [{:keys [pid]} (test-procs)] (sh "kill" "-KILL" (str pid))))

(def power-file
  (some (fn [h] (let [l (str h "/power1_label")]
                  (when (and (fs/exists? l) (= "Total System Power" (str/trim (slurp l)))) (str h "/power1_input"))))
        (map str (fs/glob "/sys/class/hwmon" "hwmon*"))))
(defn watts [] (when power-file (/ (parse-long (str/trim (slurp power-file))) 1e6)))

(defn free-port [] (with-open [s (java.net.ServerSocket. 0)] (.getLocalPort s)))
(def port (free-port))
(defn targets [] (try (json/parse-string (:out (sh "curl" "-sS" "--max-time" "2" (str "http://127.0.0.1:" port "/json"))) true) (catch Exception _ nil)))

(defn media-decoder [ws-url]
  (let [props (atom {}) buf (StringBuilder.)
        l (reify java.net.http.WebSocket$Listener
            (onOpen [_ ws] (.request ws 1))
            (onText [_ ws data last?]
              (.append buf data)
              (when last?
                (let [m (json/parse-string (str buf) true)]
                  (.setLength buf 0)
                  (when (= "Media.playerPropertiesChanged" (:method m))
                    (doseq [{:keys [name value]} (get-in m [:params :properties])] (swap! props assoc name value)))))
              (.request ws 1) nil)
            (onClose [_ _ _ _] nil) (onError [_ _ _] nil))
        ws (.join (.buildAsync (.newWebSocketBuilder (java.net.http.HttpClient/newHttpClient)) (java.net.URI. ws-url) l))]
    (.join (.sendText ws (json/generate-string {:id 1 :method "Media.enable" :params {}}) true))
    (let [d (wait-for #(get @props "kVideoDecoderName") 8000)] (.abort ws) d)))

(defn page [file]
  (str "<!doctype html><body style='margin:0;background:#000'>"
       "<video id=v autoplay muted loop playsinline style='width:100vw;height:100vh' src='file://" file "'></video><script>"
       "setInterval(() => { const q = v.getVideoPlaybackQuality();"
       "document.title = ['Q', q.totalVideoFrames, q.droppedVideoFrames, v.currentTime.toFixed(2), v.videoWidth, v.error ? v.error.code : 0].join(' '); }, 250);"
       "</script></body>"))

(defn quality [] (some->> (targets) (keep :title) (some #(re-matches #"Q (\d+) (\d+) (\S+) (\d+) (\d+)" %))
                          rest (zipmap [:frames :dropped :t :width :error]) (#(update-vals % parse-double))))

(defn play [file]
  ;; The Flatpak sandbox sees ~/.var/app/com.google.Chrome, not ~/.cache.
  (let [html (str profile "/" (fs/file-name file) ".html")
        copy (str profile "/" (fs/file-name file))]
    (fs/copy file copy {:replace-existing true})
    (spit html (page copy))
    (let [env (-> (into {} (System/getenv))
                  (dissoc "DISPLAY" "SEGEL_SOCKET" "SEGEL_LISTEN_SOCKET" "SWAYSOCK")
                  (merge (select-keys (into {} (keep #(let [[k v] (str/split % #"=" 2)] (when v [k v]))
                                                     (str/split-lines (:out (td "exec" "--" "env")))))
                                      ["WAYLAND_DISPLAY" "XDG_SESSION_TYPE"]))
                  (assoc "CHROME_UNIFIED_ARGS" (str "--user-data-dir=" profile " --remote-debugging-port=" port
                                                    " --no-first-run --no-default-browser-check --disable-sync --autoplay-policy=no-user-gesture-required"
                                                    " --allow-file-access-from-files"
                                                    ;; Chrome 159 uses VA-API even without chrome-unified's features.
                                                    (when (:sw opts) " --disable-accelerated-video-decode"))
                         "XDG_STATE_HOME" (str profile "/state"))
                  (cond-> (:sw opts) (assoc "CHROME_NO_HWDEC" "1")))]
      (p/process [(str root "/desktop/bin/chrome-unified") (str "file://" html)] {:extra-env env :out :discard :err :discard})
      (try
        (let [started (wait-for #(when-let [q (quality)] (when (pos? (:frames q)) q)) 30000)
              ws (some :webSocketDebuggerUrl (filter #(= "page" (:type %)) (targets)))
              decoder (when ws (media-decoder ws))
              q0 (quality) c0 (cpu-ticks (test-procs)) t0 (System/nanoTime)
              ws* (atom [])
              _ (dotimes [_ (* 4 (:seconds opts))] (when-let [w (watts)] (swap! ws* conj w)) (Thread/sleep 250))
              q1 (quality) c1 (cpu-ticks (test-procs)) secs (/ (- (System/nanoTime) t0) 1e9)]
          {:stream (fs/strip-ext (fs/file-name file)) :started (boolean started) :decoder decoder
           :frames (some-> q1 :frames (- (:frames q0)) long) :dropped (some-> q1 :dropped (- (:dropped q0)) long)
           :width (some-> q1 :width long) :media-error (some-> q1 :error long)
           :chrome-cores (/ (- c1 c0) 100.0 secs)
           :watts (when (seq @ws*) (/ (reduce + @ws*) (count @ws*)))})
        (finally (stop-chrome!))))))

(try
  (fs/create-dirs profile)
  (when-not (zero? (:exit (td "--size" "1920x1080" "start"))) (throw (ex-info "test-display failed to start" {})))
  (let [idle (do (Thread/sleep 3000) (let [xs (doall (for [_ (range 24)] (do (Thread/sleep 250) (watts))))] (/ (reduce + (remove nil? xs)) (max 1 (count (remove nil? xs))))))
        before (count (str/split-lines (:out (sh "dmesg"))))
        rs (mapv (fn [f] (let [r (play f)] (println (json/generate-string r)) r)) files)
        kernel (->> (str/split-lines (:out (sh "dmesg"))) (drop before) (filter #(re-find #"(?i)avd|dart|oops|bug:|call trace" %)))]
    (println (format "%n%s decode, idle %.2f W%n%-12s %-28s %7s %7s %6s %6s" (if (:sw opts) "software" "hardware") idle "stream" "decoder" "frames" "dropped" "cores" "W+"))
    (doseq [r rs]
      (println (format "%-12s %-28s %7s %7s %6.2f %6s" (:stream r) (str (:decoder r)) (:frames r) (:dropped r) (:chrome-cores r)
                       (if (:watts r) (format "%.2f" (- (:watts r) idle)) "-"))))
    (println "kernel lines:" (count kernel))
    (doseq [l kernel] (println "  " l)))
  (finally
    (stop-chrome!)
    (td "stop")
    (fs/delete-tree profile)))
