(ns varv.queue
  "varv queue: who holds the heavy-job slot, who waits for it and since when,
  each Worker's other running jobs, guix builds and guix-builder, and the
  laptop's memory. It reads, never guesses: the kernel's lock table names the
  slot's holder and its waiters in queue order, each process's environment
  names its Worker and job, and the controller maps Workers to threads and
  lists their jobs. guix offload status takes seconds, so it runs detached
  and its last answer is shown with its age."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [varv.conversation :as conversation]
            [varv.heavy :as heavy]
            [varv.super.client :as client]
            [varv.super.process :as process]
            [varv.super.sessions :as sessions]
            [varv.sysenv :as sysenv]
            [cheshire.core :as json]
            [clojure.edn]
            [clojure.string :as str]))

(defn- proc-text [path]
  ;; slurp reads procfs files as empty, since they report size 0.
  (try (String. (fs/read-all-bytes path)) (catch Exception _ nil)))

(def ^:private boot-ms
  (delay (some->> (proc-text "/proc/stat") (re-find #"(?m)^btime (\d+)") second parse-long (* 1000))))

(defn- started-ms
  "When PID started, in epoch ms (clock ticks of 10 ms)."
  [pid]
  (when-let [ticks (some-> (heavy/proc-stat pid) (nth 19 nil) parse-long)]
    (some-> @boot-ms (+ (* 10 ticks)))))

(defn- parent [pid] (some-> (heavy/proc-stat pid) (nth 1 nil) parse-long))

(defn- environ [pid]
  (some->> (proc-text (str "/proc/" pid "/environ"))
           (re-seq #"([^=\u0000]+)=([^\u0000]*)")
           (into {} (map (fn [[_ k v]] [k v])))))

(defn owner
  "The varv Worker (or conversation) and detached job PID runs for, from the
  environment of PID or its nearest ancestor that has one: {:worker :job :job-base}."
  [pid]
  (loop [pid pid n 0]
    (when (and pid (pos? pid) (< n 12))
      (let [env (environ pid)
            conv (some-> (get env "VARV_PORT_FILE") fs/parent)]
        (if conv
          (let [root (conversation/root-id (str conv))
                base (some->> (get env "VARV_JOB") (re-find #"\"([^\"]+)\.pid\"") second)]
            {:worker (cond-> root (str/starts-with? root "super-") (subs 6))
             :job (some-> base fs/file-name str)
             :job-base base})
          (recur (parent pid) (inc n)))))))

(defn- tree
  "PID and its live descendants."
  [pid]
  (if-let [h (some-> (java.lang.ProcessHandle/of pid) (.orElse nil))]
    (cons pid (map #(.pid ^java.lang.ProcessHandle %) (iterator-seq (.iterator (.descendants h)))))
    []))

(defn usage
  "Resident memory in kB and average CPU percent since start of PID's tree."
  [pid]
  (let [pids (tree pid)
        rss (reduce + 0 (keep #(some->> (proc-text (str "/proc/" % "/status")) (re-find #"VmRSS:\s+(\d+)") second parse-long) pids))
        ticks (reduce + 0 (keep #(when-let [s (heavy/proc-stat %)] (+ (parse-long (nth s 11)) (parse-long (nth s 12)))) pids))
        age-ms (some->> (started-ms pid) (- (System/currentTimeMillis)))]
    {:rss-kb rss :cpu (when (and age-ms (pos? age-ms)) (/ (* 1000.0 ticks) age-ms))}))

(defn- read-cmd [base]
  (some-> base (str ".cmd") (#(when (fs/exists? %) (slurp %)))))

(defn- guix-where
  "Where guix command CMD builds: guix-builder for --max-jobs=0, else local, with
  offload when OFFLOADS ssh sessions to the builder are open."
  [cmd offloads]
  (cond (not (re-find #"\bguix\s+(build|system|home|pull|package|time-machine)\b" (str cmd))) "local"
        (re-find #"(--max-jobs=0|-M\s*0)\b" cmd) "guix-builder"
        (pos? (or offloads 0)) "local+offload"
        :else "local"))

(def builder-port
  "guix-builder's ssh port for offloading, from /etc/guix/machines.scm."
  2222)

(defn offload-sessions
  "How many TCP connections are established to the builder's ssh port, one per
  offloaded build in flight."
  ([] (offload-sessions (str (proc-text "/proc/net/tcp") (proc-text "/proc/net/tcp6"))))
  ([text]
   (count (for [line (str/split-lines (or text ""))
                :let [[_ port st] (re-find #"^\s*\d+:\s+\S+\s+[0-9A-F]+:([0-9A-F]{4})\s+(\w\w)" line)]
                :when (and port (= builder-port (Long/parseLong port 16)) (= "01" st))]
            line))))

(defn guix-sessions
  "The guix-daemon sessions from `guix processes` TEXT: [{:session :client :cmd}]."
  [text]
  (vec (for [block (str/split (or text "") #"\n\s*\n")
             :let [f #(some->> block (re-find (re-pattern (str "(?m)^" % ": (.*)$"))) second str/trim)]
             :when (f "SessionPID")]
         {:session (parse-long (f "SessionPID")) :client (some-> (f "ClientPID") parse-long)
          :cmd (some-> (f "ClientCommand") (str/replace #"^\S*guile\S* (--no-auto-compile )?\S*/bin/guix" "guix"))})))

(defn- run-guix-processes []
  (let [r (deref (future (try (p/shell {:out :string :err :discard :continue true :timeout 1500} "guix" "processes")
                              (catch Exception _ nil)))
                 1500 nil)]
    (when (some-> r :exit zero?) (:out r))))

(defn builder-cache []
  (str (fs/path (sysenv/app-dir (or (sysenv/getenv "XDG_CACHE_HOME") (fs/expand-home "~/.cache"))) "builder-status.txt")))

(def builder-max-age-s 30)

(defn- refresh-builder!
  "Refresh the builder cache in a detached process unless one already does."
  [cache]
  (fs/create-dirs (fs/parent cache))
  (let [q #(str "'" (str/replace % "'" "'\\''") "'")]
    (p/shell {:in "" :out :discard :err :discard :continue true}
             "setsid" "-f" "bash" "-c"
             (str "exec 9>>" (q (str cache ".lock")) "; flock -n 9 || exit 0; "
                  "timeout 15 sudo -n /run/current-system/profile/bin/guix offload status /etc/guix/machines.scm >" (q (str cache ".tmp")) " 2>&1; "
                  "echo \"exit: $?\" >>" (q (str cache ".tmp")) "; mv " (q (str cache ".tmp")) " " (q cache)))))

(defn builder-status
  "guix offload status's output TEXT as {:load :disk :error}."
  [text]
  (let [f #(some->> text (re-find (re-pattern (str "(?m)^\\s*" % ": (.*)$"))) second str/trim)
        exit (some-> (f "exit") parse-long)]
    (cond-> {:load (f "normalized load") :disk (f "free disk space")}
      (and exit (not= 0 exit)) (assoc :error (or (some->> text str/split-lines (remove #(re-find #"^exit:" %)) (remove str/blank?) last)
                                                 (str "exit " exit))))))

(defn- builder [refresh?]
  (let [cache (builder-cache)
        age-s (when (fs/exists? cache)
                (quot (- (System/currentTimeMillis) (fs/file-time->millis (fs/last-modified-time cache))) 1000))]
    (when (and refresh? (or (nil? age-s) (> age-s builder-max-age-s)))
      (try (refresh-builder! cache) (catch Exception _ nil)))
    (if age-s
      (assoc (builder-status (slurp cache)) :age-s age-s)
      {:error "no answer yet; asked in the background"})))

(def builder-host-default "guix-builder.tailbf68ad.ts.net")

(defn builder-host
  "The builder's host name in /etc/guix/machines.scm TEXT."
  ([] (builder-host (try (slurp "/etc/guix/machines.scm") (catch Exception _ nil))))
  ([text] (or (some->> text (re-find #"\(name \"([^\"]+)\"") second) builder-host-default)))

(defn tailscale-state
  "tailscale status --json TEXT as {:state :health}, health its first warning."
  [text]
  (let [m (try (json/parse-string (or text "") true) (catch Exception _ nil))]
    {:state (:BackendState m) :health (first (:Health m))}))

(defn- within [ms f] (deref (future (try (f) (catch Exception _ nil))) ms nil))

(defn- builder-name
  "Whether the builder's MagicDNS name resolves, which offload needs, and
  Tailscale's state: {:host :resolves? :tailscale}."
  []
  (let [host (builder-host)
        ts (future (within 2000 #(:out (p/shell {:out :string :err :discard :continue true :in ""}
                                                "tailscale" "status" "--json"))))
        ok (within 2000 #(seq (java.net.InetAddress/getAllByName host)))]
    {:host host :resolves? (boolean ok) :tailscale (tailscale-state @ts)
     :dns (try (:mode (clojure.edn/read-string (slurp (str (fs/path (or (sysenv/getenv "XDG_STATE_HOME") (fs/expand-home "~/.local/state")) "dns-fallback.edn")))))
               (catch Exception _ nil))}))

(defn name-warning
  "The line varv queue prints when the builder's name does not resolve, else nil."
  [{:keys [host resolves? dns] {:keys [state health]} :tailscale}]
  (when (and host (not resolves?))
    (str "  ! " host " does not resolve, so offload fails; tailscale " (or state "not answering")
         (when health (str ": " (str/replace health #"\s+" " ")))
         (when (= :network dns) "; DNS is on the network's resolver (dns-fallback status says why)"))))

(defn- controller []
  (try {:threads (:ok (client/call! {:command :threads}))
        :health (:ok (client/call! {:command :health}))}
       (catch Exception e {:error (ex-message e)})))

(defn earlyoom-recent
  "The earlyoom kill lines in TEXT from the last 24 hours before NOW-MS."
  [text now-ms]
  (vec (for [line (str/split-lines (or text ""))
             :let [t (try (.toEpochMilli (.toInstant (java.time.OffsetDateTime/parse (first (str/split line #" "))
                                                                                     (java.time.format.DateTimeFormatter/ofPattern "yyyy-MM-dd'T'HH:mm:ssxx"))))
                          (catch Exception _ nil))]
             :when (and t (< (- now-ms t) 86400000))]
         line)))

(defn snapshot
  "Everything varv queue shows, read now. BUILDER? refreshes guix-builder's
  status in the background when stale. Without ALL? it leaves out what takes
  seconds on a loaded laptop, for the phone's tab, which asks every 2 s: the
  other jobs, the builder's name, earlyoom's kills and, while nothing is
  offloaded, the guix builds."
  [& {:keys [builder? all?] :or {builder? true all? true}}]
  (let [now (System/currentTimeMillis)
        offloads (offload-sessions)
        guix (future (when (or all? (pos? offloads)) (run-guix-processes)))
        lock (heavy/lock-file)
        light-lock (heavy/light-lock-file lock)
        light (heavy/queue-now light-lock)
        second-lock (heavy/second-lock-file lock)
        second (heavy/queue-now second-lock)
        {:keys [threads health] :as ctl} (controller)
        thread-of (into {} (keep (fn [t] (when (:worker t) [(:worker t) (:id t)]))) threads)
        title-of (into {} (map (juxt :id :title)) threads)
        entry (fn [pid cmd]
                (let [{:keys [worker job job-base]} (owner pid)
                      cmd (or (read-cmd job-base) cmd)]
                  {:pid pid :worker worker :thread (thread-of worker) :title (title-of (thread-of worker)) :job job :cmd cmd
                   :since-ms (started-ms pid)}))
        places (vec (for [{:keys [place label lock]} (heavy/places)]
                      {:place place :label label
                       :running (vec (for [{:keys [pid cmd] :as r} (heavy/running lock)
                                           :let [e (entry pid cmd)]]
                                       (merge e (usage pid) (dissoc r :cmd) {:where (guix-where (:cmd e) offloads)})))
                       :waiting (vec (for [{:keys [pid text] :as w} (heavy/waiting lock)
                                           :let [[_ who cmd] (some->> text (re-find #"(?s)^([^:]+): (.*)$"))]]
                                       (merge (entry pid cmd) (when who {:who who}) (select-keys w [:id :since-ms]))))}))
        laptop (first places)
        holder (some #(when (= 1 (:lane %)) %) (:running laptop))
        waiters (:waiting laptop)
        queued (into #{} (comp (mapcat (juxt :running :waiting)) cat (keep :job)) places)
        jobs (vec (for [[w {:keys [jobs]}] (when all? (sort-by key health))
                        {:keys [id pid state] :as job} jobs
                        :when (and (= :running state) (not (queued id)) (process/matches? job))
                        :let [e (entry pid nil)]]
                    (merge e {:worker w :thread (thread-of w) :job id} (usage pid))))
        sessions (mapv (fn [{:keys [client cmd] :as s}]
                         (let [{:keys [worker]} (some-> client owner)]
                           (assoc s :worker worker :thread (thread-of worker) :title (title-of (thread-of worker)) :where (guix-where cmd offloads))))
                       (guix-sessions @guix))]
    {:now now :holder holder :waiters waiters :places places :jobs jobs :guix sessions :offloads offloads
     :expected (heavy/estimate {:durations (heavy/hold-history) :ahead (count waiters)
                                :elapsed-ms (some->> (:since-ms holder) (- now))})
     :second {:holder (when (:holder second) (some-> (proc-text (heavy/holder-file second-lock)) str/trim))
              :min-mb (heavy/second-min-mb)}
     :light {:holder (when (:holder light) (some-> (proc-text (heavy/holder-file light-lock)) str/trim))
             :waiting (count (:waiters light))}
     :controller-error (:error ctl)
     :builder (cond-> (builder builder?) (and builder? all?) (assoc :name (builder-name)))
     :machine (assoc (sessions/machine)
                     :earlyoom-recent (earlyoom-recent (try (when all? (slurp sessions/earlyoom-kills-log)) (catch Exception _ nil)) now))}))

(defn- dur [ms]
  (if-not ms "?"
          (let [s (quot (max 0 ms) 1000)]
            (cond (< s 60) (str s "s")
                  (< s 3600) (format "%dm%02ds" (quot s 60) (rem s 60))
                  :else (format "%dh%02dm" (quot s 3600) (quot (rem s 3600) 60))))))

(defn- clock [ms]
  (if-not ms "?"
          (.format (java.time.format.DateTimeFormatter/ofPattern "HH:mm:ss")
                   (.atZone (java.time.Instant/ofEpochMilli ms) (java.time.ZoneId/systemDefault)))))

(defn- mb [kb] (if kb (format "%d MB" (quot kb 1024)) "?"))

(defn- who [{:keys [thread worker who pid]}]
  (str (or thread "-") " " (or worker who (str "pid " pid))))

(defn- cut [s n] (let [s (-> (str s) (str/replace #"\s+" " ") (str/replace #"^cd \S+ && " ""))] (if (> (count s) n) (str (subs s 0 (- n 3)) "...") s)))

(defn- table
  "ROWS of strings as left-aligned columns, two spaces apart, under HEADER."
  [header rows]
  (let [all (cons header rows)
        widths (apply map (fn [& col] (apply max (map count col))) all)]
    (str/join "\n" (for [r all]
                       (str "  " (str/trimr (str/join "  " (map #(format (str "%-" %1 "s") %2) widths r))))))))

(defn render
  "The snapshot S as the text varv queue prints."
  [{:keys [now holder waiters places jobs guix offloads builder machine controller-error expected light second]}]
  (let [{:keys [mem-available-mb mem-total-mb swap-used-mb earlyoom-recent]} machine]
    (str/join
     "\n"
     (concat
      [(str "HEAVY SLOT  " (if holder "held" "free"))]
      (when holder
        [(table ["WHO" "JOB" "SINCE" "FOR" "WHERE" "PID" "MEM" "CPU"]
                [[(who holder) (or (:job holder) "-") (clock (:since-ms holder)) (dur (some->> (:since-ms holder) (- now)))
                  (:where holder) (str (:pid holder)) (mb (:rss-kb holder)) (if (:cpu holder) (format "%.0f%%" (:cpu holder)) "?")]])
         (str "  $ " (cut (:cmd holder) 100))])
      (when second
        [(str "SECOND SLOT  " (if (:holder second) (str "held by " (:holder second)) "free")
              "; two heavy commands run together only while " (:min-mb second) " MB is available")])
      ["" (str "WAITING  " (count waiters))
       (str "  a new heavy command: "
            (let [running (count (filter some? [holder (:holder second)]))
                  room? (and second mem-available-mb (>= mem-available-mb (:min-mb second)))]
              (if (or (zero? running) (and (= 1 running) room?))
                "starts at once"
                (heavy/estimate-text expected))))]
      (when (seq waiters)
        [(table ["#" "WHO" "JOB" "WAITED" "COMMAND"]
                (map-indexed (fn [i w] [(str (inc i)) (who w) (or (:job w) "-") (dur (some->> (:since-ms w) (- now))) (cut (:cmd w) 60)])
                             waiters))])
      (mapcat (fn [{:keys [label running waiting]}]
                (when (or (seq running) (seq waiting))
                  ["" (str "QUEUE FOR " (str/upper-case label) "  " (count running) " running, " (count waiting) " waiting")
                   (table ["#" "WHO" "FOR" "COMMAND"]
                          (concat (for [r running] ["-" (who r) (dur (some->> (:since-ms r) (- now))) (cut (:cmd r) 60)])
                                  (map-indexed (fn [i w] [(str (inc i)) (who w) (dur (some->> (:since-ms w) (- now))) (cut (:cmd w) 60)]) waiting)))]))
              (rest places))
      ["" (str "SCREENSHOT SLOT  " (if (:holder light) (str "held by " (:holder light)) "free")
                ", " (or (:waiting light) 0) " waiting")]
      ["" (str "OTHER RUNNING JOBS  " (count jobs))]
      (when (seq jobs)
        [(table ["WHO" "JOB" "FOR" "MEM" "COMMAND"]
                (for [j jobs] [(who j) (:job j) (dur (some->> (:since-ms j) (- now))) (mb (:rss-kb j)) (cut (:cmd j) 60)]))])
      ["" (str "GUIX BUILDS  " (count guix) " daemon sessions, " (or offloads 0) " ssh sessions to guix-builder")]
      (when (seq guix)
        [(table ["WHO" "CLIENT" "WHERE" "COMMAND"]
                (for [g guix] [(if (:worker g) (who g) "-") (str (:client g)) (:where g) (cut (:cmd g) 60)]))])
      ["" (str "GUIX-BUILDER  "
                (str/join ", " (remove nil? [(when (:load builder) (str "load " (:load builder)))
                                             (when (:disk builder) (str (:disk builder) " free"))
                                             (when (:error builder) (str "unreachable: " (:error builder)))
                                             (when (:age-s builder) (str "as of " (dur (* 1000 (:age-s builder))) " ago"))])))]
      (some-> (:name builder) name-warning vector)
      ["" (format "LAPTOP  %s of %s MB available, %s MB swap used, %d earlyoom kills in 24h"
                   (or mem-available-mb "?") (or mem-total-mb "?") (or swap-used-mb "?") (count earlyoom-recent))]
      (when-let [k (last earlyoom-recent)] [(str "  last kill: " k)])
      (when controller-error ["" (str "controller: " controller-error "; Workers and threads unknown")])))))

(defn phone-view
  "What the phone's Heavy tab shows of the snapshot S."
  [{:keys [now places expected second light machine builder guix controller-error]}]
  (let [item (fn [{:keys [worker who pid cmd] :as e}]
               (assoc (select-keys e [:id :thread :title :since-ms :lane :rss-kb :cpu])
                      :who (or worker who (str "pid " pid)) :cmd (some-> cmd (cut 300))))]
    {:now now
     :places (for [p places] (-> (select-keys p [:place :label])
                                 (assoc :running (map item (:running p)) :waiting (map item (:waiting p)))))
     :expected-ms (:ms expected) :second-min-mb (:min-mb second) :mem-available-mb (:mem-available-mb machine)
     :screenshots light :builder (select-keys builder [:load :disk :error :age-s])
     :builds (for [g guix :when (not= "local" (:where g))] (assoc (item (assoc g :pid (:client g))) :where (:where g)))
     :controller-error controller-error}))

(defn act!
  "Change a queue as the person asked: VERB is :move (ID right before BEFORE, or
  last), :cancel (a waiter) or :stop (a running command). Throws ex-info with
  :error :bad-request, :no-place or :gone."
  [verb {:keys [place id before]}]
  (let [lock (some #(when (= place (:place %)) (:lock %)) (heavy/places))]
    (cond (not (and (string? id) (or (nil? before) (string? before))))
          (throw (ex-info "Name the item by its id" {:error :bad-request}))
          (nil? lock) (throw (ex-info (str "No queue " place) {:error :no-place})))
    (case verb
      :move (heavy/move! lock id before)
      :cancel (heavy/cancel! lock id)
      :stop (heavy/stop! lock id))
    nil))

(defn -main
  "varv queue [--watch [SECONDS]]"
  [& args]
  (let [[flag n] args
        every (some-> n parse-long)]
    (case flag
      nil (println (render (snapshot)))
      "--watch" (loop []
                  (let [text (render (snapshot))]
                    (print (str "\u001b[H\u001b[2J" (clock (System/currentTimeMillis)) "  varv queue, every " (or every 2) "s; Ctrl-C quits\n\n" text "\n"))
                    (flush)
                    (Thread/sleep (* 1000 (or every 2)))
                    (recur)))
      (do (println "usage: varv queue [--watch [SECONDS]]") (System/exit 2)))))
