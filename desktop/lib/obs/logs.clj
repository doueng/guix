;; Every log on the machine an agent may want, as one catalog of sources read
;; in place: no copies, no daemon. A source names files and how their lines
;; carry time; reading tails the newest file and keeps lines since a time.
(ns obs.logs
  (:require [babashka.fs :as fs]
            [clojure.string :as str]))

(def ts-formats
  "Timestamp at the start of a line: a regex and how to read its match."
  {:shepherd {:re #"^(\d{4}-\d\d-\d\d \d\d:\d\d:\d\d)" :fmt "yyyy-MM-dd HH:mm:ss"}
   :slash {:re #"^(\d{4}/\d\d/\d\d \d\d:\d\d:\d\d)" :fmt "yyyy/MM/dd HH:mm:ss"}
   :syslog {:re #"^([A-Z][a-z]{2} [ \d]\d \d\d:\d\d:\d\d)" :fmt "MMM ppd HH:mm:ss"}
   ;; A trailing Z marks UTC (the root helper's lines since T465); without it, local time.
   :iso {:re #"^(\d{4}-\d\d-\d\dT\d\d:\d\d:\d\dZ?)" :fmt "yyyy-MM-dd'T'HH:mm:ss"}})

(defn catalog
  "Sources as {:name :files :ts :what}. ENV has :home, :runtime-dir and :data-dir."
  [{:keys [home runtime-dir data-dir]}]
  (let [st (str home "/.local/state")
        g (fn [root pat] (when (fs/exists? root) (sort-by #(- (fs/file-time->millis (fs/last-modified-time %))) (map str (fs/glob root pat)))))]
    (concat
     [{:name "shepherd" :what "the Home Shepherd: services started, stopped, timers" :ts :shepherd
       :files [(str st "/shepherd/shepherd.log")]}]
     (for [f (concat (g (str st "/shepherd") "*.log") (g st "*.log"))
           :let [n (str/replace (fs/file-name f) #"\.log$" "")]
           :when (not= n "shepherd")]
       {:name n :what "a Home Shepherd service's output" :ts :shepherd :files [f]})
     [{:name "segel" :what "segel's stderr, this login (times of day only)"
       :files (vec (g (str st "/segel") "segel.log"))}
      {:name "segel-session" :what "how each segel session started and ended, and its cores (segel-session)"
       :files (vec (g (str st "/segel") "session.log"))}
      {:name "rex" :what "Rex servers" :ts :slash :files (vec (g (str st "/rex/servers") "*.log"))}
      {:name "chrome" :what "Chrome's stderr, one file per launch (no dates)" :files (vec (take 3 (g (str st "/chrome-unified") "*.log")))}
      {:name "varv-jobs" :what "varv Worker and Router job output, newest first"
       :files (vec (take 20 (g (str data-dir "/varv/conversations") "*/jobs/*.log")))}
      {:name "varv-events" :what "varv super's event log (SQLite); use obs events" :files []}
      {:name "earlyoom-kills" :what "processes earlyoom killed" :ts :iso :files ["/var/log/earlyoom-kills.log"]}
      {:name "system-public" :what "offload, DNS and earlyoom lines of the root-only logs below, copied by the root helper (T322)"
       :ts :iso :files ["/var/log/root-helper/system.log"]}]
     (for [n ["messages" "secure" "debug" "guix-daemon.log" "earlyoom.log" "roder.log" "tailscaled.log" "dbus-daemon.log" "ntpd.log"]]
       {:name (str "system:" (str/replace n #"\.log$" "")) :what "syslog and system daemons (root only)" :ts :syslog
        :files [(str "/var/log/" n)]}))))

(defn describe
  "A source with each file's size, time and whether we may read it."
  [src]
  (assoc (select-keys src [:name :what])
         :files (vec (for [f (:files src) :when (fs/exists? f)]
                       {:path f :bytes (fs/size f) :modified (str (fs/last-modified-time f)) :readable (fs/readable? f)}))))

(defn line-ms
  "Epoch ms of LINE's leading timestamp in format TS (local time, or UTC when
  it ends in Z), or nil."
  [ts line year]
  (when-let [{:keys [re fmt]} (ts-formats ts)]
    (when-let [[_ s] (re-find re line)]
      (try
        (let [utc? (str/ends-with? s "Z")
              s (cond (= ts :syslog) (str year " " s) utc? (subs s 0 (dec (count s))) :else s)
              fmt (if (= ts :syslog) (str "yyyy " fmt) fmt)
              ldt (java.time.LocalDateTime/parse s (java.time.format.DateTimeFormatter/ofPattern fmt java.util.Locale/ENGLISH))]
          (.toEpochMilli (.toInstant (.atZone ldt (if utc? java.time.ZoneOffset/UTC (java.time.ZoneId/systemDefault))))))
        (catch Exception _ nil)))))

(defn tail-lines
  "The last lines of file F, reading at most MAX-BYTES from its end."
  [f max-bytes]
  (with-open [raf (java.io.RandomAccessFile. (str f) "r")]
    (let [len (.length raf) start (max 0 (- len max-bytes)) buf (byte-array (- len start))]
      (.seek raf start)
      (.readFully raf buf)
      (cond-> (str/split-lines (String. buf "UTF-8")) (pos? start) rest))))

(defn read-source
  "Lines of SRC: {:source :file :at :line}, newest last. SINCE-MS keeps lines at
  or after it (lines without a time inherit the one before; a file without
  timestamps counts only when modified since). GREP is a regex string. At most N."
  [src {:keys [since-ms grep n max-bytes] :or {n 200 max-bytes (* 4 1024 1024)}}]
  (let [re (some-> grep re-pattern)
        year (.getYear (java.time.LocalDate/now))]
    (->> (for [f (:files src)
               :when (and (fs/exists? f) (fs/readable? f)
                          (or (nil? since-ms) (>= (fs/file-time->millis (fs/last-modified-time f)) since-ms)))]
           (->> (tail-lines f max-bytes)
                (reductions (fn [[at] line] [(or (line-ms (:ts src) line year) at) line]) [nil nil])
                rest
                (keep (fn [[at line]]
                        (when (and (or (nil? since-ms) (nil? (:ts src)) (and at (>= at since-ms)))
                                   (or (nil? re) (re-find re line)))
                          (cond-> {:source (:name src) :file f :line line}
                            at (assoc :at (str (java.time.Instant/ofEpochMilli at)))))))))
         (apply concat)
         (take-last n)
         vec)))
