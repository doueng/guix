#!/usr/bin/env snabb
(require '[babashka.classpath :as classpath] '[babashka.fs :as fs] '[babashka.process :as p]
         '[cheshire.core :as json] '[clojure.edn :as edn] '[clojure.string :as str]
         '[clojure.test.check :as tc] '[clojure.test.check.generators :as gen] '[clojure.test.check.properties :as prop])
(def root (str (fs/parent (fs/parent (fs/parent (fs/parent (fs/real-path *file*)))))))
(def varv-checkout (or (System/getenv "VARV_CHECKOUT") (str root "/projects/varv")))
(classpath/add-classpath (str root "/desktop/lib:" varv-checkout "/src"))
(require '[obs.store :as store] '[obs.span :as span]
         '[obs.logs :as logs] '[obs.trace :as trace] '[obs.cli :as cli] '[obs.incidents :as inc]
         '[obs.alert :as alert])

(def tmp (str (fs/create-temp-dir {:prefix "obs-test"})))
(defn put! [rel s] (let [f (str tmp "/" rel)] (fs/create-dirs (fs/parent f)) (spit f s) f))

(defn proc! [pid argv comm ticks rss-pages pss-kb]
  (put! (str "m/proc/" pid "/cmdline") (str (str/join "\u0000" argv) "\u0000"))
  (put! (str "m/proc/" pid "/stat") (str pid " (" comm ") S 1 0 0 0 0 0 0 0 0 0 " ticks " 0 0 0 0 0 0 0 500 0"))
  (put! (str "m/proc/" pid "/statm") (str "100 " rss-pages " 0 0 0 0 0"))
  (when pss-kb (put! (str "m/proc/" pid "/smaps_rollup") (str "Rss: " (* 16 rss-pages) " kB\nPss: " pss-kb " kB\nSwap: 0 kB\n"))))
(proc! 10 ["snabb" "--config" "/r/projects/varv/bb.edn" "-m" "varv.main" "acp" "--id" "super-W7"] "snabb" 100 4000 50000)
(proc! 11 ["/app/extra/chrome --type=zygote --x"] "chrome" 300 3000 nil)
(proc! 12 ["tiny"] "tiny (x) y" 0 10 100)
(put! "m/proc/self/status" "VmRSS:\t1600 kB\n")
(put! "m/proc/self/statm" "200 100 0 0 0 0 0")
(put! "m/proc/meminfo" "MemTotal: 16000000 kB\nMemAvailable: 8000000 kB\nSwapTotal: 4000000 kB\nSwapFree: 3000000 kB\n")
(put! "m/proc/stat" "cpu  100 0 100 800 0 0 0 0\n")
(put! "m/proc/loadavg" "0.50 0.40 0.30 1/100 12\n")
(put! "m/sys/class/hwmon/hwmon2/temp1_label" "Battery Hotspot\n")
(put! "m/sys/class/hwmon/hwmon2/temp1_input" "37000\n")
(put! "m/sys/class/hwmon/hwmon2/power1_label" "Total System Power\n")
(put! "m/sys/class/hwmon/hwmon2/power1_input" "5500000\n")
(put! "m/sys/class/power_supply/bat/type" "Battery\n")
(put! "m/sys/class/power_supply/bat/capacity" "80\n")
(put! "m/sys/class/power_supply/bat/status" "Charging\n")
(put! "m/proc/vmstat" "pswpin 100\npswpout 200\npgmajfault 50\nallocstall_dma 1\nallocstall_normal 2\npgscan_direct 400\nworkingset_refault_anon 10\nworkingset_refault_file 5\noom_kill 0\nnr_free_pages 9\n")
(put! "m/proc/pressure/memory" "some avg10=0.00 avg60=0.00 avg300=0.00 total=1000000\nfull avg10=0.00 avg60=0.00 avg300=0.00 total=500000\n")
(put! "m/sys/block/zram0/mm_stat" "4194304000 1811606708 2097152000 0 2664153088 4982 239233 66507 129281\n")

(load-file (str root "/desktop/build/obs-sampler/built.clj"))
(def sampler (obs-sampler.built/binary))
(def db-file (str tmp "/obs.db"))
(defn sample! [db-file state at]
  (let [{:keys [exit err]} (p/sh sampler "--once" "--root" (str tmp "/m") "--db" db-file "--state" state "--at" (str at))]
    (when-not (zero? exit) (throw (ex-info (str "obs-sampler: " err) {}))))
  (let [db (store/open-read db-file)]
    (try {:host (first (store/q db "select * from host where at = ?" at))
          :procs (store/q db "select * from proc where at = ?" at)}
         (finally (store/close! db)))))
(def s1 (sample! db-file (str tmp "/state") 1000))
(put! "m/proc/10/stat" "10 (bb) S 1 0 0 0 0 0 0 0 0 0 300 0 0 0 0 0 0 0 500 0")
(put! "m/proc/stat" "cpu  130 0 100 870 0 0 0 0\n")
(put! "m/proc/vmstat" "pswpin 110\npswpout 260\npgmajfault 80\nallocstall_dma 1\nallocstall_normal 5\npgscan_direct 900\nworkingset_refault_anon 30\nworkingset_refault_file 5\noom_kill 1\n")
(put! "m/proc/pressure/memory" "some avg10=0.00 avg60=0.00 avg300=0.00 total=4000000\nfull avg10=0.00 avg60=0.00 avg300=0.00 total=1500000\n")
(def s2 (sample! db-file (str tmp "/state") 61000))
(defn by-label [s l] (some #(when (= l (:label %)) %) (:procs s)))

(def db (store/open! db-file))
(store/q db "insert into host (at) values (2000000000000)")
(store/q db "insert into proc (at, pid, start, label, grp, rss_kb) values (2000000000000, 13, 1, 'chrome renderer', 'chrome', 900000)")

(binding [span/*dir* (str tmp "/spans")]
  (span/record! "make-switch" 1000 5000 {:status "error" :attrs {:exit 2}})
  (span/with-span "stale.refresh" {:what "x"} (Thread/sleep 5)) ; test-hygiene: ok, measure nonzero wall-clock span duration
  (try (span/with-span "boom" {} (throw (ex-info "no" {}))) (catch Exception _))
  (span/begin! "make-home")
  (span/begin! "make-home")
  (span/end! "make-home" "ok" {})
  (put! "spans/open/make-switch.999999999.edn" (pr-str {:name "make-switch" :start 5000 :pid 999999999 :trace "t9" :id "r9" :step "home-build"}))
  (span/open! "make-switch" {:trace "t10" :id "r10"})
  (span/step! "make-switch" "reconfigure")
  (span/close! "make-switch" "error" {:failed-step "reconfigure" :exit 1}))
(def spans (vec (trace/obs-spans (str tmp "/spans"))))

(put! "logs/svc.log" "2026-11-26 10:00:00 start\n  a continuation line\n2026-11-26 12:00:00 failed: boom\n2026-11-26 12:01:00 ok\n")
(def src {:name "svc" :ts :shepherd :files [(str tmp "/logs/svc.log")]})
(defn local-ms [s] (.toEpochMilli (.toInstant (.atZone (java.time.LocalDateTime/parse s) (java.time.ZoneId/systemDefault)))))

(def kdb (store/open! (str tmp "/kills.db")))
(store/write! kdb {:host {:at 1796421000000 :mem-avail-kb 1024000 :swap-used-kb 6144000}
                   :procs [{:at 1796421000000 :pid 77 :start 1 :label "varv super serve" :rss-kb 600000 :pss-kb 512000 :swap-kb 0
                            :cmd "snabb -Xmx128m -m varv.main super serve"}]})
(put! "kills.log" "2026-12-04T21:51:00+0000 pid=77 uid=1000 name=bb\n2026-12-04T21:51:01+0000 pid=78 uid=1000 name=java\ngarbage\n")
(def ks (inc/kills (str tmp "/kills.log") 0 kdb))
(store/close! kdb)
(def shep ["2026-12-03 16:00:00 Service view (PID 1) terminated with signal 6."
           "2026-12-03 16:00:01 Service view (PID 2) terminated with signal 6."
           "2026-12-03 16:00:02 Service view has been disabled."
           "2026-12-03 16:00:03 Service varv-super (PID 3) terminated with signal 15."
           "2026-12-03 16:00:04 Service varv-super (PID 4) exited with 143."
           "2026-12-04 09:00:00 Service socratic (PID 5) exited with 1."
           "2026-12-04 09:00:00 Timer 'obs-collector' spawned process 6."])

(def conv (str tmp "/conversations"))
(put! "conversations/router/continued-in" "c2\n")
(put! "conversations/c2/runs.jsonl"
      (str (json/generate-string {:kind "turn" :id "t1" :trace "t1" :parent nil :start "2026-11-26T10:00:00Z" :ms 9000 :status "ok"}) "\n"
           (json/generate-string {:kind "tool" :id "x1" :trace "t1" :parent "t1" :start "2026-11-26T10:00:01Z" :ms 120 :status "ok"}) "\n"
           "not json\n"))
(def runs (vec (trace/varv-runs conv 0)))
(def workers (vec (trace/worker-spans [{:at "2026-11-26T10:00:00Z" :kind "worker-prepared" :thread "T1" :data "{:worker \"W1\" :wf-run \"r\"}"}
                                       {:at "2026-11-26T10:10:00Z" :kind "worker-finished" :thread "T1" :data "{:id \"W1\" :state :done :landed \"abc\"}"}
                                       {:at "2026-11-26T11:00:00Z" :kind "worker-prepared" :thread "T2" :data "{:worker \"W2\"}"}])))

(defn obs [& args]
  (let [r (apply p/sh {:continue true :extra-env {"OBS_DIR" (str tmp "/live") "OBS_RUNTIME_DIR" (str tmp "/live") "OBS_SAMPLER" sampler
                                                  "VIRKE_FACTS_DIR" (str tmp "/live") "VIRKE_FACTS_RUNTIME_DIR" (str tmp "/live")}}
                 "bb" (str root "/desktop/bin/obs") args)]
    (assoc r :edn (try (edn/read-string (:out r)) (catch Exception _ nil)))))
(fs/create-dirs (str tmp "/live"))
(obs "collect")
(Thread/sleep 1100) ; test-hygiene: ok, separate two live obs collect samples for CPU delta
(obs "collect")

(def results
  [["the stat fields count from the comm's last ')'" (= 500 (:start (by-label s2 "varv acp W7")))]
   ["the first sample has no CPU figures; the next reports CPU over the interval"
    (and (nil? (get-in s1 [:host :cpu-pct])) (= 30.0 (get-in s2 [:host :cpu-pct]))
         (= 2000 (:cpu-ms (by-label s2 "varv acp W7"))) (= 0 (:cpu-ms (by-label s2 "chrome renderer"))))]
   ["memory: PSS where smaps_rollup is readable, RSS from statm and the page size otherwise; tiny processes are dropped"
    (and (= 50000 (:pss-kb (by-label s2 "varv acp W7"))) (= 48000 (:rss-kb (by-label s2 "chrome renderer")))
         (nil? (:pss-kb (by-label s2 "chrome renderer"))) (nil? (by-label s2 "tiny")))]
   ["host figures: available memory, swap in use, battery, power and the hottest sensor"
    (let [h (:host s2)]
      (and (= 8000000 (:mem-avail-kb h)) (= 1000000 (:swap-used-kb h)) (= 80 (:bat-pct h)) (= "Charging" (:bat-status h))
           (= 5500 (:power-mw h)) (= 37.0 (:temp-max-c h)) (= 0.5 (:load1 h))))]
   ["mem-top ranks labels by peak PSS (RSS when PSS is unknown) and groups by first word"
    (let [top (store/mem-top db 0 {:n 5}) grp (store/mem-top db 0 {:by :group :n 5})]
      (and (= ["chrome renderer" "varv acp W7"] (map :name top))
           (= 878 (:peak-mb (first top))) (= 48 (:peak-mb (second top)))
           (= ["chrome" "varv"] (map :name grp))))]
   ["cpu-top sums CPU per label"
    (= {"varv acp W7" 2.0 "chrome renderer" 0.0} (into {} (map (juxt :name :cpu-s)) (store/cpu-top db 0 {})))]
   ["after two days a label's samples fold into one row per hour: peak memory, CPU summed, answers unchanged"
    (do (store/compact! db (* 3 86400000))
        (let [rows (store/q db "select * from proc where at < 86400000 order by label")]
          (and (= [["chrome renderer" -1 0 48000 0 1] ["varv acp W7" -1 0 50000 2000 1]]
                  (map (juxt :label :pid :at :pss-kb :cpu-ms :start) rows))
               (= ["chrome renderer" "varv acp W7"] (map :name (store/mem-top db 0 {:n 5})))
               (= {"varv acp W7" 2.0 "chrome renderer" 0.0} (into {} (map (juxt :name :cpu-s)) (store/cpu-top db 0 {}))))))]
   ["retention: process rows older than 14 days and host rows older than 90 go"
    (let [n (store/prune! db (+ 61000 (* 15 86400000)))]
      (and (= 4 n) (= 1 (:proc-rows (store/stats db))) (= 3 (:host-rows (store/stats db)))))]
   ["spans read back in OTel's shape: status, attributes, an exception marks error"
    (let [by (group-by :name spans)]
      (and (= "error" (:status (first (by "make-switch")))) (= {:exit 2} (:attrs (first (by "make-switch"))))
           (= "ok" (:status (first (by "stale.refresh")))) (>= (:ms (first (by "stale.refresh"))) 5)
           (= "error" (:status (first (by "boom")))) (= "no" (get-in (first (by "boom")) [:attrs :error]))))]
   ["a begin with no end shows as incomplete, with no duration, when the next begin comes"
    (let [[a b] (filter #(= "make-home" (:name %)) spans)]
      (and (= ["incomplete" "ok"] [(:status a) (:status b)]) (nil? (:ms a)) (number? (:ms b))))]
   ["a make switch killed mid-run is swept up as incomplete, naming its last step; one that ends says where it failed"
    (let [ms (filter #(= "make-switch" (:name %)) (trace/obs-spans (str tmp "/spans")))
          dead (first (filter #(= "r9" (:id %)) ms))
          ended (first (filter #(= "r10" (:id %)) ms))]
      (and (= "incomplete" (:status dead)) (nil? (:ms dead)) (= "home-build" (get-in dead [:attrs :last-step]))
           (= "t9" (:trace dead))
           (= "error" (:status ended)) (= {:failed-step "reconfigure" :exit 1} (:attrs ended)) (= "t10" (:trace ended))
           (empty? (fs/list-dir (str tmp "/spans/open")))))]
   ["summaries leave incomplete runs out of the timings and count them"
    (let [s (first (trace/summarize [{:name "m" :ms 100 :status "ok"} {:name "m" :ms 23000000 :status "unfinished"}
                                     {:name "m" :ms nil :status "incomplete"} {:name "m" :ms 300 :status "error"}]))]
      (and (= 300 (:max-ms s)) (= 2 (:incomplete s)) (= 1 (:errors s)) (= 4 (:count s))))]
   ["pressure without PSI: vmstat counter deltas per interval, swap traffic in kB, zram's real RAM"
    (let [h1 (:host s1) h2 (:host s2)]
      (and (nil? (:majflt h1))
           (= {:swap-in-kb 160 :swap-out-kb 960 :majflt 30 :allocstall 3 :scan-direct 500 :refault 20 :oom-kill 1}
              (select-keys h2 [:swap-in-kb :swap-out-kb :majflt :allocstall :scan-direct :refault :oom-kill]))
           (= 4096000 (:zram-orig-kb h2)) (= 2048000 (:zram-used-kb h2))
           (= 3000 (:psi-some-ms h2)) (= 1000 (:psi-full-ms h2))))]
   ["pressure-series sums the deltas per bucket"
    (let [[r] (store/pressure-series db 0 3600000)]
      (and (= 30 (:majflt r)) (= 3 (:allocstall r)) (= 2000 (:zram-ram-mb r)) (= 3.0 (:psi-some-s r))))]
   ["command lines are kept once per process, scrubbed and cut to 120 characters"
    (let [cdb-file (str tmp "/cmd.db")
          _ (sample! cdb-file (str tmp "/cmd-state") 1000)
          _ (sample! cdb-file (str tmp "/cmd-state") 61000)
          cdb (store/open-read cdb-file)]
      (and (= ["snabb --config /r/projects/varv/bb.edn -m varv.main acp --id super-W7"]
              (map :argv (store/cmds cdb 0 {:label "varv acp W7"})))
           (= 2 (count (store/q cdb "select * from cmd"))) "one row per process, not per sample"
           (= [10] (map :pid (store/cmds cdb 0 {:pid 10})))))]
   ["log lines since a time, continuation lines inheriting the time before, and grep"
    (and (= ["2026-11-26 12:00:00 failed: boom" "2026-11-26 12:01:00 ok"]
            (map :line (logs/read-source src {:since-ms (local-ms "2026-11-26T11:00:00")})))
         (= 2 (count (logs/read-source src {:since-ms (local-ms "2026-11-26T09:00:00") :grep "start|continuation"})))
         (= ["2026-11-26 12:00:00 failed: boom"] (map :line (logs/read-source src {:grep "fail"}))))]
   ["the catalog names the Home Shepherd, segel, kaj, Chrome, varv and system logs"
    (let [names (set (map :name (logs/catalog {:home tmp :runtime-dir tmp :data-dir tmp})))]
      (every? names ["shepherd" "segel" "segel-session" "kaj" "chrome" "varv-jobs" "varv-events" "system:messages"]))]
   ["varv runs become spans named by kind, the Router's continued conversation keeps the name router"
    (and (= ["varv.turn" "varv.tool"] (map :name runs)) (every? #(= "router" (get-in % [:attrs :conversation])) runs)
         (= ["varv.turn" "varv.tool"] (map :name (trace/tree runs "t1"))) (= [0 1] (map :depth (trace/tree runs "t1"))))]
   ["a Worker spans prepared to finished; one not finished is running"
    (and (= 600000 (:ms (first workers))) (= "done" (:status (first workers))) (= "abc" (get-in (first workers) [:attrs :landed]))
         (= "running" (:status (second workers))) (nil? (:ms (second workers))))]
   ["ages: 10m, 2h, 1d before now"
    (= [(- 10000000 600000) (- 10000000 7200000) (- 100000000 86400000)]
       [(cli/since-ms "10m" 10000000) (cli/since-ms "2h" 10000000) (cli/since-ms "1d" 100000000)])]
   ["arguments: flags with values, bare flags, repeated --attr, and the command after --"
    (= [["run" "x"] {:since "1h" :json true :attr ["a=1" "b=2"] :cmd ["make" "-n"]}]
       (cli/parse-args ["run" "x" "--since" "1h" "--json" "--attr" "a=1" "--attr" "b=2" "--" "make" "-n"]))]
   ["the CLI collects this machine into a store and answers mem, cpu, host and status in EDN"
    (let [mem (:edn (obs "mem" "--top" "3")) cpu (:edn (obs "cpu")) host (:edn (obs "host")) st (:edn (obs "status"))]
      (and (= 3 (count (:top mem))) (every? #(pos? (:peak-mb %)) (:top mem))
           (seq (:top cpu)) (= 2 (get-in host [:summary :samples]))
           (< (:last-sample-age-s st) 60) (= 2 (get-in st [:store :host-rows]))))]
   ["--json prints JSON"
    (= 2 (get-in (json/parse-string (:out (obs "host" "--json")) true) [:summary :samples]))]
   ["obs run records the command as a span with its exit code and passes the code on"
    (let [r (obs "run" "t-fail" "--" "false")
          t (:edn (obs "trace" "--name" "^t-fail$"))]
      (and (= 1 (:exit r)) (= "error" (:status (first t))) (= 1 (get-in (first t) [:attrs :exit]))))]
   ["a root-only log says so instead of answering nothing"
    (str/includes? (str (:error (:edn (obs "logs" "--source" "system:messages")))) "root only")]
   ["a kill joins the store: the pid's label and memory before it and the host's then; an unsampled pid keeps its name"
    (and (= 2 (count ks))
         (= {:label "varv super serve" :pss-mb 500 :host-avail-mb 1000 :host-swap-mb 6000}
            (select-keys (first ks) [:label :pss-mb :host-avail-mb :host-swap-mb]))
         (nil? (:label (second ks)))
         (= "snabb -Xmx128m -m varv.main super serve" (:cmd (first ks))) "and the command line, to tell which snabb"
         (= [["varv super serve" 1] ["name=java" 1]] (:by-label (first (inc/kills-summary ks)))))]
   ["an earlyoom alert counts the kills since the last check and names the biggest"
    (let [[a] (alert/kill-alerts ks 0)]
      (and (= :earlyoom (:key a)) (= "earlyoom killed 2 processes" (:title a))
           (str/starts-with? (:text a) "varv super serve 500 MB, java")
           (empty? (alert/kill-alerts ks (:at (second ks))))))]
   ["a crash loop is 5 abnormal exits of one service in 10 minutes; a disable alerts at once; stops never"
    (let [t0 1796421000000
          ex (fn [svc how s] {:service svc :how how :ms (+ t0 (* 1000 s))})
          loop5 (for [i (range 5)] (ex "varv-super" "SIGABRT" (* 60 i)))
          alerts (alert/crash-alerts (concat loop5 [(ex "view" "disabled (respawning too fast)" 10)
                                                    (ex "socratic" "exit 1" 20)]
                                             (for [i (range 9)] (ex "pipewire" "SIGTERM" i)))
                                     (dec t0) (+ t0 300000))]
      (and (= [[:crash "varv-super"] [:crash "view"]] (map :key alerts))
           (= "varv-super is crash-looping" (:title (first alerts)))
           (str/includes? (:text (first alerts)) "5 abnormal exits in 10 minutes (SIGABRT)")
           (str/includes? (:text (second alerts)) "herd start view")
           (empty? (alert/crash-alerts loop5 0 (+ t0 3600000))) "an hour later the loop is old"))]
   ["disk headroom: quiet above 15 GB and 15%, a normal warning below either, critical below 5 GB or 5%"
    (let [gb 1000000000
          d (fn [free total] (alert/disk-alerts {:path "/" :free (* free gb) :total (* total gb)}))
          [low] (d 14 108) [pct] (d 15.5 108) [crit] (d 4 108)]
      (and (empty? (d 18 108)) (empty? (alert/disk-alerts {:path "/" :free nil :total 1}))
           (= [:disk "/" :low] (:key low)) (= :normal (:urgency low))
           (= "/ is low on space: 14.0 GB free" (:title low))
           (str/includes? (:text low) "13% of 108 GB free")
           (= [:disk "/" :low] (:key pct)) "16 GB of 108 is under 15%"
           (= [:disk "/" :critical] (:key crit)) (= :critical (:urgency crit))
           (= [:disk "/" :critical] (:key (first (d 20 1000)))) "20 GB of 1 TB is 2%"))]
   ["disk headroom with the builder's limits: by GB alone, warn below 30, critical below 20 (T491)"
    (let [gb 1000000000
          limits {:low-gb 30 :critical-gb 20 :hint "h"}
          d (fn [free] (alert/disk-alerts {:path "guix-builder:/" :free (* free gb) :total (* 79 gb)} limits))]
      (and (empty? (d 40)) (= [:disk "guix-builder:/" :low] (:key (first (d 25))))
           (= :critical (:urgency (first (d 8)))) (str/ends-with? (:text (first (d 8))) "free. h")))]
   ["a disk alert stands while its level holds, and is resolved once the disk is a tenth clear of it"
    (let [seen (atom #{})
          n (atom 0)
          level (fn [gb] (cond (< gb 20) :critical (< gb 30) :low))
          limits {:low-gb 30 :critical-gb 20 :hint "h"}
          p (prop/for-all [walk (gen/vector (gen/choose 10 45) 1 15)]
              (binding [span/*dir* (str tmp "/disk" (swap! n inc))]
                (every? true?
                        (for [[i gb] (map-indexed vector walk)
                              :let [usage {:path "b:/" :free (* gb 1000000000) :total 80000000000}
                                    now (* (inc i) 100000000)
                                    _ (doseq [{:keys [key title text interval-ms]} (alert/disk-alerts usage limits)]
                                        (alert/notify! key title text interval-ms {:now now :send! (fn [& _])}))
                                    _ (alert/resolve-disk! usage limits {:now now})
                                    open (set (map peek (keys (:sent (alert/read-state)))))
                                    may (disj (set [(level gb) (level (* 0.9 gb))]) nil)]]
                          (do (swap! seen conj [(level gb) (count open)])
                              (and (or (nil? (level gb)) (contains? open (level gb))) (every? may open)))))))
          r (tc/quick-check 100 p :seed (or (some-> (System/getenv "PROP_SEED") parse-long) (System/currentTimeMillis)))]
      (when-not (:pass? r) (prn (select-keys r [:seed :shrunk])))
      (and (:pass? r) (every? @seen [[nil 0] [nil 1] [:low 1] [:low 2] [:critical 1]])))]
   ["an alert goes out at most once per interval per key, and is logged"
    (binding [span/*dir* (str tmp "/alerts")]
      (let [sent (atom [])
            send! (fn [title text _] (swap! sent conj title))
            n! #(alert/notify! :k "T" "x" 1000 {:now % :send! send!})]
        (and (n! 5000) (not (n! 5500)) (n! 6000) (alert/notify! :other "O" "y" 1000 {:now 5600 :send! send!})
             (= ["T" "T" "O"] @sent)
             (= 3 (count (str/split-lines (slurp (alert/log-file))))))))]
   ["the root helper's copy of root-only lines is a source"
    (some #(= "system-public" (:name %)) (logs/catalog {:home tmp :runtime-dir tmp :data-dir tmp}))]
   ["crashes count abnormal exits and disables per service and day; SIGTERM and exit 143 are stops"
    (= [{:service "view" :day "2026-12-03" :stops 0 :last "2026-12-03 16:00:02" :crashes 2 :disabled 1 :how {"SIGABRT" 2 "disabled (respawning too fast)" 1}}
        {:service "socratic" :day "2026-12-04" :stops 0 :last "2026-12-04 09:00:00" :crashes 1 :disabled 0 :how {"exit 1" 1}}]
       (inc/crashes shep "2026-12-01 00:00:00"))]
   ["a bad age is a usage error"
    (= 2 (:exit (obs "mem" "--since" "yesterday")))]
   ["resolve! closes only sent keys, once, and makes the key due again"
    (binding [span/*dir* (str tmp "/resolve")]
      (let [send! (fn [& _])]
        (alert/notify! :prebuild "B" "failed" 100000 {:now 1000 :send! send!})
        (alert/notify! [:builder-ci "r" :failed] "C" "failed" 100000 {:now 1000 :send! send!})
        (and (= [] (alert/resolve! :builder-unreachable {:now 2000})) "never sent: nothing"
             (= [:prebuild] (alert/resolve! :prebuild {:now 2000}))
             (= [] (alert/resolve! :prebuild {:now 3000})) "already resolved"
             (= [[:builder-ci "r" :failed]] (alert/resolve! #(and (vector? %) (= :builder-ci (first %))) {:now 3000}))
             (alert/notify! :prebuild "B" "again" 100000 {:now 4000 :send! send!}) "due again at once"
             (= [":prebuild" "[:builder-ci \"r\" :failed]"]
                (keep #(when (str/includes? % "resolved") (:key (json/parse-string % true)))
                      (str/split-lines (slurp (alert/log-file))))))))]])

(store/close! db)
(doseq [[name ok] results] (println (if ok "ok  " "FAIL") name))
(fs/delete-tree tmp)
(System/exit (if (every? second results) 0 1))
