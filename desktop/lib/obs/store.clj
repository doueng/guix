;; The metrics store: one SQLite file the collector writes and obs reads.
;; host has a row per sample; proc a row per kept process per sample.
(ns obs.store
  (:require [babashka.fs :as fs]
            [varv.sqlite :as sq]
            [clojure.string :as str]))

(def retention-days {:proc 14 :host 90})

(def full-days
  "Process rows keep every sample this long, then fold into one row per label per hour."
  2)

(def hour-ms 3600000)

(def schema
  ["pragma journal_mode=wal"
   "pragma synchronous=normal"
   "create table if not exists host (at integer primary key, mem_total_kb integer, mem_avail_kb integer,
     swap_used_kb integer, cpu_pct real, load1 real, bat_pct integer, bat_status text, power_mw integer,
     heatpipe_mw integer, temp_max_c real, collector_ms integer, collector_rss_kb integer)"
   "create table if not exists proc (at integer not null, pid integer not null, start integer, label text not null,
     grp text not null, rss_kb integer, pss_kb integer, swap_kb integer, cpu_ms integer)"
   "create index if not exists proc_at on proc (at)"
   "create index if not exists proc_label on proc (label, at)"
   ;; A process's command line, once per process (pid and start), scrubbed of
   ;; secrets and cut to 120 characters, so obs can say which nvim it saw.
   "create table if not exists cmd (pid integer not null, start integer not null, at integer not null,
     label text not null, argv text not null, primary key (pid, start))"
   "create index if not exists cmd_label on cmd (label, at)"])

(def pressure-cols
  "Host columns added after the first stores, so open! adds them to an old one:
  memory pressure over the interval since the last sample (PSI only where the
  kernel has it), and what zram swap really costs."
  [:swap-in-kb :swap-out-kb :majflt :allocstall :scan-direct :refault :oom-kill
   :psi-some-ms :psi-full-ms :zram-orig-kb :zram-used-kb])

(def host-cols (into [:at :mem-total-kb :mem-avail-kb :swap-used-kb :cpu-pct :load1 :bat-pct :bat-status :power-mw
                      :heatpipe-mw :temp-max-c :collector-ms :collector-rss-kb]
                     pressure-cols))
(def proc-cols [:at :pid :start :label :grp :rss-kb :pss-kb :swap-kb :cpu-ms])

(defn- col [k] (str/replace (name k) "-" "_"))

(defn- insert-sql [table cols]
  (str "insert or replace into " table " (" (str/join "," (map col cols)) ") values ("
       (str/join "," (repeat (count cols) "?")) ")"))

(defn open!
  "A connection to the store at PATH, created with its schema if new."
  [path]
  (fs/create-dirs (fs/parent (fs/absolutize path)))
  (let [db (sq/open path)]
    (doseq [s schema] (sq/query db s))
    (let [have (set (map :name (sq/query db "pragma table_info(host)")))]
      (doseq [c pressure-cols :when (not (have (col c)))]
        (sq/query db (str "alter table host add column " (col c) " integer"))))
    db))

(defn open-read
  "A read-only connection, or nil when the store does not exist yet."
  [path]
  (when (fs/exists? path) (sq/open path {:read-only true})))

(def close! sq/close!)

(defn- keyed [row] (update-keys row #(keyword (str/replace (name %) "_" "-"))))

(defn q [db sql & params] (mapv keyed (sq/query db (into [sql] params))))

(defn write!
  "Store SAMPLE, {:host {...} :procs [...]}, in one transaction."
  [db {:keys [host procs]}]
  (sq/execute! db "begin")
  (try
    (sq/execute! db (into [(insert-sql "host" host-cols)] (map host host-cols)))
    (doseq [r procs]
      (sq/execute! db (into [(insert-sql "proc" proc-cols)]
                            (map (assoc r :grp (first (str/split (:label r) #" "))) proc-cols)))
      (when (and (:cmd r) (:start r))
        (sq/execute! db ["insert or ignore into cmd (pid, start, at, label, argv) values (?, ?, ?, ?, ?)"
                         (:pid r) (:start r) (:at r) (:label r) (:cmd r)])))
    (sq/execute! db "commit")
    (catch Exception e (sq/execute! db "rollback") (throw e))))

(defn compact!
  "Fold process rows older than FULL-DAYS into one row per label per hour, marked
  pid -1: the hour's peak of the label's summed PSS, RSS and swap, its CPU
  summed, and in :start the most processes it had at once. Only whole hours fold."
  [db now-ms]
  (let [cut (* hour-ms (quot (- now-ms (* full-days 86400000)) hour-ms))]
    (sq/execute! db "begin")
    (try
      (sq/execute! db ["insert into proc (at, pid, start, label, grp, rss_kb, pss_kb, swap_kb, cpu_ms)
                        select (at / ?) * ?, -1, max(n), label, grp, max(rss), max(pss), max(swap), sum(cpu)
                        from (select at, label, grp, count(*) n, sum(rss_kb) rss, sum(coalesce(pss_kb, rss_kb)) pss,
                                     sum(swap_kb) swap, sum(cpu_ms) cpu
                              from proc where at < ? and pid >= 0 group by at, label)
                        group by at / ?, label" hour-ms hour-ms cut hour-ms])
      (sq/execute! db ["delete from proc where at < ? and pid >= 0" cut])
      (sq/execute! db "commit")
      (catch Exception e (sq/execute! db "rollback") (throw e)))))

(defn prune!
  "Compact, then delete rows older than the retention at NOW-MS; returns the rows deleted."
  [db now-ms]
  (compact! db now-ms)
  (let [day (* 24 3600 1000)]
    (+ (:rows-changed (sq/execute! db ["delete from proc where at < ?" (- now-ms (* day (:proc retention-days)))]))
       (:rows-changed (sq/execute! db ["delete from host where at < ?" (- now-ms (* day (:host retention-days)))]))
       (:rows-changed (sq/execute! db ["delete from cmd where at < ?" (- now-ms (* day (:proc retention-days)))])))))

(defn mem-top
  "Per label (or group when BY is :group), PSS summed over its processes in
  each sample: the peak and mean since SINCE-MS, the latest, and when the peak was."
  [db since-ms {:keys [by n label] :or {by :label n 15}}]
  (let [k (if (= by :group) "grp" "label")]
    (apply q db (str "with per as (select at, " k " name, sum(coalesce(pss_kb, rss_kb)) kb, sum(swap_kb) swap, count(*) n
                from proc where at >= ? " (when label (str "and " k " = ?")) " group by at, " k "),
              last as (select max(at) at from proc where at >= ?)
         select name, max(kb) / 1024 peak_mb, cast(avg(kb) / 1024 as integer) mean_mb,
                (select kb / 1024 from per p where p.name = per.name and p.at = (select at from last)) now_mb,
                max(swap) / 1024 swap_peak_mb, max(n) procs,
                (select at from per p where p.name = per.name order by kb desc limit 1) peak_at
         from per group by name order by peak_mb desc limit ?")
       (concat [since-ms] (when label [label]) [since-ms n]))))

(defn cpu-top
  "CPU seconds per label (or group) since SINCE-MS, and the share of one core."
  [db since-ms {:keys [by n] :or {by :label n 15}}]
  (let [k (if (= by :group) "grp" "label")
        first-at (:at (first (q db "select min(at) at from host where at >= ?" since-ms)))
        span-s (max 1 (/ (- (System/currentTimeMillis) (or first-at since-ms)) 1000.0))]
    (mapv #(assoc % :core-pct (/ (Math/round (* 1000.0 (/ (:cpu-s %) span-s))) 10.0))
          (q db (str "select " k " name, sum(cpu_ms) / 1000.0 cpu_s from proc where at >= ? and cpu_ms is not null
                      group by " k " order by cpu_s desc limit ?") since-ms n))))

(defn host-summary
  "Min, max and mean of the host figures since SINCE-MS."
  [db since-ms]
  (first (q db "select count(*) samples, min(at) first_at, max(at) last_at,
                 min(mem_avail_kb) / 1024 mem_avail_min_mb, max(swap_used_kb) / 1024 swap_max_mb,
                 round(avg(cpu_pct), 1) cpu_mean_pct, max(cpu_pct) cpu_max_pct, max(load1) load1_max,
                 max(temp_max_c) temp_max_c, round(avg(power_mw)) power_mean_mw, max(power_mw) power_max_mw,
                 min(bat_pct) bat_min_pct, max(bat_pct) bat_max_pct,
                 round(avg(collector_ms), 1) collector_mean_ms, max(collector_rss_kb) collector_rss_max_kb
                 from host where at >= ?" since-ms)))

(defn host-series
  "Host figures since SINCE-MS in BUCKET-MS buckets: mean CPU, min available memory, max temperature."
  [db since-ms bucket-ms]
  (q db "select (at / ?) * ? at, round(avg(cpu_pct), 1) cpu_pct, min(mem_avail_kb) / 1024 mem_avail_mb,
          max(swap_used_kb) / 1024 swap_mb, max(temp_max_c) temp_c, round(avg(power_mw)) power_mw, min(bat_pct) bat_pct
          from host where at >= ? group by at / ? order by 1" bucket-ms bucket-ms since-ms bucket-ms))

(defn label-series
  "PSS of LABEL (summed over its processes) since SINCE-MS in BUCKET-MS buckets, peak per bucket."
  [db label since-ms bucket-ms]
  (q db "select (at / ?) * ? at, max(kb) / 1024 peak_mb, max(n) procs from
          (select at, sum(coalesce(pss_kb, rss_kb)) kb, count(*) n from proc where label = ? and at >= ? group by at)
          group by at / ? order by 1" bucket-ms bucket-ms label since-ms bucket-ms))

(defn pressure-series
  "Memory pressure since SINCE-MS in BUCKET-MS buckets: least available memory,
  most swap and zram's real RAM, swap traffic in MB, and the counts of major
  faults, direct reclaim stalls and scans, refaults and kernel OOM kills;
  PSI stall seconds where the kernel has PSI."
  [db since-ms bucket-ms]
  (q db "select (at / ?) * ? at, min(mem_avail_kb) / 1024 avail_mb, max(swap_used_kb) / 1024 swap_mb,
          max(zram_used_kb) / 1024 zram_ram_mb, sum(swap_in_kb) / 1024 swap_in_mb, sum(swap_out_kb) / 1024 swap_out_mb,
          sum(majflt) majflt, sum(allocstall) allocstall, sum(scan_direct) scan_direct, sum(refault) refault,
          sum(oom_kill) oom_kill, round(sum(psi_some_ms) / 1000.0, 1) psi_some_s, round(sum(psi_full_ms) / 1000.0, 1) psi_full_s
          from host where at >= ? group by at / ? order by 1" bucket-ms bucket-ms since-ms bucket-ms))

(defn cmds
  "Command lines seen since SINCE-MS, newest first: of LABEL, or of PID, at most N."
  [db since-ms {:keys [label pid n] :or {n 20}}]
  (apply q db (str "select pid, at, label, argv from cmd where at >= ?"
                   (when label " and label = ?") (when pid " and pid = ?") " order by at desc limit ?")
         (concat [since-ms] (when label [label]) (when pid [pid]) [n])))

(defn stats [db]
  (first (q db "select (select count(*) from host) host_rows, (select count(*) from proc) proc_rows,
                 (select max(at) from host) last_at, (select min(at) from host) first_at")))
