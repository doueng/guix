(ns obs.cli
  (:require [babashka.fs :as fs]
            [session]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.pprint :as pprint]
            [clojure.string :as str]
            [obs.facts :as facts]
            [obs.logs :as logs]
            [obs.silicon :as silicon]
            [obs.span :as span]
            [obs.trace :as trace]))

(defn- home [] (System/getProperty "user.home"))
(defn- data-dir [] (or (System/getenv "XDG_DATA_HOME") (str (home) "/.local/share")))
(defn db-path [] (str (span/state-dir) "/obs.db"))
(defn- super-db
  "Same choice as utkik.conn.varv/super-dir: prefer varv/super/super.db when
  present, else bbh/super/super.db while the live store still sits there."
  []
  (let [d (data-dir)
        varv-db (str d "/varv/super/super.db")
        bbh-db (str d "/bbh/super/super.db")]
    (if (and (not (fs/exists? varv-db)) (fs/exists? bbh-db)) bbh-db varv-db)))

(defn since-ms [s now-ms]
  (when s
    (if (= s "today")
      (.toEpochMilli (.toInstant (.atStartOfDay (java.time.LocalDate/now) (java.time.ZoneId/systemDefault))))
      (let [[_ n u] (or (re-matches #"(\d+)([smhdw])" s) (throw (ex-info (str "not an age: " s " (use 30s, 10m, 2h, 1d, 1w or today)") {})))]
        (- now-ms (* (parse-long n) ({"s" 1000 "m" 60000 "h" 3600000 "d" 86400000 "w" 604800000} u)))))))

(defn parse-args [args]
  (let [[before after] (split-with #(not= "--" %) args)]
    (loop [[a & more :as xs] before pos [] opts (cond-> {} (seq after) (assoc :cmd (vec (rest after))))]
      (cond
        (empty? xs) [pos opts]
        (re-matches #"--?[a-z-]+" a)
        (let [k (keyword (str/replace a #"^--?" ""))
              v? (and (seq more) (not (re-matches #"--?[a-z-]+" (first more))))
              v (if v? (first more) true)]
          (recur (if v? (rest more) more) pos (if (= k :attr) (update opts k (fnil conj []) v) (assoc opts k v))))
        :else (recur more (conj pos a) opts)))))

(defn- iso [ms] (when ms (str (java.time.Instant/ofEpochMilli ms))))

(defn- readable-times [x]
  (clojure.walk/postwalk
   (fn [v] (if (map-entry? v)
             (let [[k x] v]
               (if (and (keyword? k) (or (= k :at) (str/ends-with? (name k) "-at")) (int? x)) [k (iso x)] v))
             v))
   x))

(defn- out! [opts x]
  (let [x (readable-times x)]
    (if (:json opts) (println (json/generate-string x {:pretty true})) (pprint/pprint x))))

(defn- with-store [f]
  (require 'obs.store)
  (let [open-read (resolve 'obs.store/open-read) close! (resolve 'obs.store/close!)]
    (if-let [db (open-read (db-path))]
      (try (f db) (finally (close! db)))
      {:error (str "no store at " (db-path) ": start the collector (herd start obs-collector)")})))

(defn- store-fn [s] (require 'obs.store) (resolve (symbol "obs.store" s)))

(defn- n-of [opts default] (or (some-> (:n opts) str parse-long) (some-> (:top opts) str parse-long)
                               (some-> (:last opts) str parse-long) default))

(defn cmd-now [opts]
  (let [{:keys [exit out err]} (p/sh (silicon/sampler) "--now")]
    (if (zero? exit)
      (update (json/parse-string out true) :procs #(vec (take (n-of opts 15) %)))
      {:error (str "obs-sampler --now: " (str/trim err))})))

(defn cmd-mem [opts now]
  (let [since (or (since-ms (:since opts) now) (since-ms "1d" now))
        by (if (= "group" (:by opts)) :group :label)
        n (n-of opts 15)]
    (if-let [label (:label opts)]
      (let [bucket (- now (or (since-ms (:bucket opts) now) (since-ms "1h" now)))]
        (if-let [s (facts/label-series now label since bucket)]
          {:label label :since (iso since) :source :facts :series s}
          (with-store
            (fn [db]
              {:label label :since (iso since) :source :obs-db
               :series ((store-fn "label-series") db label since bucket)}))))
      (if-let [top (facts/mem-top now since {:by by :n n})]
        {:since (iso since) :by by :source :facts :top top}
        (with-store
          (fn [db]
            {:since (iso since) :by by :source :obs-db
             :top ((store-fn "mem-top") db since {:by by :n n})}))))))

(defn cmd-cpu [opts now]
  (let [since (or (since-ms (:since opts) now) (since-ms "1h" now))
        args {:by (if (= "group" (:by opts)) :group :label) :n (n-of opts 15)}
        answer (fn [source top] {:since (iso since) :source source :top top})]
    (if-let [top (facts/cpu-top now since args)]
      (answer :facts top)
      (with-store #(answer :obs-db ((store-fn "cpu-top") % since args))))))

(defn cmd-host [opts now]
  (let [since (or (since-ms (:since opts) now) (since-ms "1d" now))
        bucket (when (:bucket opts) (- now (since-ms (:bucket opts) now)))]
    (if-let [summary (facts/host-summary since)]
      (cond-> {:since (iso since) :source :facts :summary summary}
        bucket (assoc :series (facts/host-series since bucket)))
      (with-store
        #(cond-> {:since (iso since) :source :obs-db :summary ((store-fn "host-summary") % since)}
           bucket (assoc :series ((store-fn "host-series") % since bucket)))))))

(defn- env []
  {:home (home) :data-dir (data-dir)
   :runtime-dir (session/runtime-dir)})

(defn cmd-logs [opts now]
  (let [cat (logs/catalog (env))
        name (or (:source opts) (:service opts))]
    (if-not name
      (mapv logs/describe cat)
      (let [src (or (first (filter #(= name (:name %)) cat))
                    (throw (ex-info (str "no log source " name "; obs logs lists them") {})))]
        (cond
          (= name "varv-events") {:error "use obs events"}
          (and (seq (:files src)) (not-any? fs/readable? (filter fs/exists? (:files src))))
          {:error (str name " is readable by root only: " (str/join ", " (:files src))) :hint "its offload, DNS and earlyoom lines are in obs logs --source system-public; else sudo tail it, or ask the person"}
          :else (logs/read-source src {:since-ms (since-ms (:since opts) now) :grep (:grep opts) :n (n-of opts 200)}))))))

(defn cmd-events [opts now]
  (require 'sqlite)
  (let [query (resolve 'sqlite/query)
        since (or (since-ms (:since opts) now) (since-ms "1h" now))
        rows (query (super-db) ["select seq, at, kind, thread, data from events where at >= ? order by seq desc limit 5000"
                                (iso since)])
        re (some-> (:kind opts) re-pattern)]
    (->> rows
         (filter #(and (or (nil? re) (re-find re (:kind %))) (or (nil? (:thread opts)) (= (:thread opts) (:thread %)))))
         (take (n-of opts 50))
         reverse
         (mapv #(update % :data (fn [d] (if (> (count d) 600) (str (subs d 0 600) "…") d)))))))

(defn all-spans [since]
  (require 'sqlite)
  (span/sweep!)
  (concat (trace/obs-spans (span/state-dir))
          (trace/varv-runs (str (data-dir) "/varv/conversations") since)
          (when (fs/exists? (super-db))
            (trace/worker-spans ((resolve 'sqlite/query) (super-db)
                                 ["select at, kind, thread, data from events where kind in ('worker-prepared', 'worker-finished') and at >= ? order by seq"
                                  (iso since)])))))

(defn cmd-trace [opts now]
  (let [since (or (since-ms (:since opts) now) (since-ms "1d" now))
        spans (all-spans since)]
    (cond
      (:id opts) (trace/tree spans (:id opts))
      (:summary opts) (trace/summarize (trace/select spans {:name (:name opts) :since-ms since :n Integer/MAX_VALUE}))
      :else (trace/select spans {:name (:name opts) :since-ms since :n (n-of opts 20)
                                 :slow-ms (some-> (:slow opts) str parse-long)}))))

(defn cmd-pressure [opts now]
  (require 'obs.incidents)
  (let [since (or (since-ms (:since opts) now) (since-ms "1d" now))
        bucket (- now (or (since-ms (:bucket opts) now) (since-ms "1h" now)))
        log (or (System/getenv "OBS_KILLS_LOG") @(resolve 'obs.incidents/kills-log))
        kills (frequencies (map #(* bucket (quot (:at %) bucket)) ((resolve 'obs.incidents/kills) log since nil)))
        annotate #(mapv (fn [r] (let [k (kills (:at r))] (cond-> r k (assoc :earlyoom-kills k)))) %)]
    (if-let [fs (facts/pressure-series since bucket)]
      {:since (iso since) :source :facts
       :note "per bucket: least available, most swap, zram's real RAM; swap traffic and counts summed; psi only where the kernel has PSI"
       :series (annotate fs)}
      (with-store
        (fn [db]
          {:since (iso since) :source :obs-db
           :note "per bucket: least available, most swap, zram's real RAM; swap traffic and counts summed; psi only where the kernel has PSI"
           :series (annotate ((store-fn "pressure-series") db since bucket))})))))

(defn cmd-cmdline [opts now]
  (let [since (or (since-ms (:since opts) now) (since-ms "1w" now))]
    (with-store
      #((store-fn "cmds") % since {:label (:label opts) :pid (some-> (:pid opts) str parse-long) :n (n-of opts 20)}))))

(defn- shepherd-log []
  (or (System/getenv "OBS_SHEPHERD_LOG") (str (home) "/.local/state/shepherd/shepherd.log")))

(defn triage-facts [db now lines]
  (require 'obs.incidents)
  (let [local #(.format (java.time.LocalDateTime/ofInstant (java.time.Instant/ofEpochMilli %) (java.time.ZoneId/systemDefault))
                        (java.time.format.DateTimeFormatter/ofPattern "yyyy-MM-dd HH:mm:ss"))
        week (local (- now (* 7 86400000)))
        disk-alerts (try (requiring-resolve 'obs.alert/disk-alerts) (catch Exception _ nil))
        disk-usage (try (requiring-resolve 'obs.alert/disk-usage) (catch Exception _ nil))]
    {:cpu-top (or (facts/cpu-top now (- now 1800000) {:n 40})
                  ((store-fn "cpu-top") db (- now 1800000) {:n 40}))
     :crashes ((resolve 'obs.incidents/crashes) lines week)
     :start-failures ((resolve 'obs.incidents/start-failures) lines week)
     :recovered ((resolve 'obs.incidents/recovered) lines (local (- now 600000)))
     :today (subs (local now) 0 10)
     :crash-since (local (- now 3600000))
     :disk-alerts (when (and disk-alerts disk-usage) (disk-alerts (disk-usage "/")))}))

(defn triage! [db now opts]
  (require 'obs.triage)
  (let [lines (when (fs/exists? (shepherd-log)) ((requiring-resolve 'obs.logs/tail-lines) (shepherd-log) (* 4 1024 1024)))
        hour (- now 3600000)]
    ((resolve 'obs.triage/run!)
     (triage-facts db now lines)
     (merge {:now now :log-lines lines
             :window {:host ((store-fn "host-summary") db hour)
                      :cpu ((store-fn "cpu-top") db hour {:n 10})
                      :mem ((store-fn "mem-top") db hour {:n 10})}}
            opts))))

(defn cmd-alert [opts now]
  (require 'obs.alert 'obs.incidents)
  (if (:list opts)
    (let [f ((resolve 'obs.alert/log-file))]
      (if (fs/exists? f)
        (vec (take-last (n-of opts 20) (map #(json/parse-string % true) (str/split-lines (slurp f)))))
        []))
    (let [db ((store-fn "open-read") (db-path))]
      (try
        (let [sent ((resolve 'obs.alert/check!)
                    {:kills-log (or (System/getenv "OBS_KILLS_LOG") @(resolve 'obs.incidents/kills-log))
                     :shepherd-log (shepherd-log)
                     :db db :now now})]
          (try (triage! db now {})
               (catch Exception e (binding [*out* *err*] (println "obs: triage failed:" (ex-message e)))))
          sent)
        (finally (some-> db ((store-fn "close!"))))))))

(defn cmd-triage [opts now]
  (require 'obs.triage)
  (if (:state opts)
    {:config ((resolve 'obs.triage/config)) :state ((resolve 'obs.triage/read-state))}
    (with-store #(triage! % now {:dry-run (not (:file opts))}))))

(defn cmd-kills [opts now]
  (require 'obs.incidents)
  (let [since (or (since-ms (:since opts) now) (since-ms "1w" now))
        log (or (System/getenv "OBS_KILLS_LOG") @(resolve 'obs.incidents/kills-log))
        ks (if-let [db ((store-fn "open-read") (db-path))]
             (try ((resolve 'obs.incidents/kills) log since db) (finally ((store-fn "close!") db)))
             ((resolve 'obs.incidents/kills) log since nil))]
    (if (:list opts)
      (vec (take-last (n-of opts 50) ks))
      {:since (iso since) :kills (count ks) :by-day ((resolve 'obs.incidents/kills-summary) ks)})))

(defn cmd-crashes [opts now]
  (require 'obs.incidents)
  (let [since (or (since-ms (:since opts) now) (since-ms "1w" now))
        local (.format (java.time.LocalDateTime/ofInstant (java.time.Instant/ofEpochMilli since) (java.time.ZoneId/systemDefault))
                       (java.time.format.DateTimeFormatter/ofPattern "yyyy-MM-dd HH:mm:ss"))
        f (or (System/getenv "OBS_SHEPHERD_LOG") (str (home) "/.local/state/shepherd/shepherd.log"))]
    (if (fs/exists? f)
      ((resolve 'obs.incidents/crashes) (str/split-lines (slurp f)) local)
      {:error (str "no Shepherd log at " f)})))

(defn cmd-status [_ now]
  (with-store
    (fn [db]
      (let [st ((store-fn "stats") db)
            cost ((store-fn "host-summary") db (since-ms "1h" now))
            size #(if (fs/exists? %) (fs/size %) 0)]
        {:last-sample-age-s (some->> (:last-at st) (- now) (quot 1000))
         :sample-ms-mean-1h (:collector-mean-ms cost)
         :collector-rss-max-kb-1h (:collector-rss-max-kb cost)
         :store {:path (db-path) :bytes (+ (size (db-path)) (size (str (db-path) "-wal")))
                 :host-rows (:host-rows st) :proc-rows (:proc-rows st) :first-at (:first-at st)}
         :spans {:path (span/spans-file) :bytes (size (span/spans-file))}}))))

(defn prev-file []
  (str (or (System/getenv "OBS_RUNTIME_DIR") (:runtime-dir (env))) "/obs-sampler.state"))

(defn cmd-collect []
  (fs/create-dirs (fs/parent (db-path)))
  (:exit @(p/process [(silicon/sampler) "--once" "--db" (db-path) "--state" (prev-file)] {:inherit true})))

(defn- attrs [opts] (into {} (for [a (:attr opts) :let [[k v] (str/split a #"=" 2)]] [k v])))

(defn cmd-top [opts]
  (require 'obs.top)
  (if (some opts [:once :plain :width :height])
    ((resolve 'obs.top/once!) opts)
    ((resolve 'obs.top/run!))))

(defn cmd-run [[name] opts]
  (let [start (System/currentTimeMillis)
        exit (:exit @(p/process (:cmd opts) {:inherit true}))]
    (span/record! name start (- (System/currentTimeMillis) start)
                  {:status (if (zero? exit) "ok" "error") :attrs (assoc (attrs opts) :exit exit)})
    exit))

(defn cmd-compiler [opts now]
  (let [since (when (:since opts) (since-ms (:since opts) now))
        rows (facts/compiler-facts since
                                   {:file (:file opts)
                                    :fn (:fn opts)
                                    :effect (:effect opts)
                                    :not-inlined? (boolean (:not-inlined opts))
                                    :not-vectorized? (boolean (:not-vectorized opts))
                                    :n (n-of opts 50)})]
    (cond-> {:source :facts :count (count rows) :functions (or rows [])}
      since (assoc :since (iso since)))))

(defn -main [& args]
  (let [[[cmd & pos] opts] (parse-args args)
        now (System/currentTimeMillis)]
    (try
      (case cmd
        "now" (out! opts (cmd-now opts))
        "top" (System/exit (cmd-top opts))
        "mem" (out! opts (cmd-mem opts now))
        "cpu" (out! opts (cmd-cpu opts now))
        "host" (out! opts (cmd-host opts now))
        "logs" (out! opts (cmd-logs opts now))
        "events" (out! opts (cmd-events opts now))
        "trace" (out! opts (cmd-trace opts now))
        "status" (out! opts (cmd-status opts now))
        "kills" (out! opts (cmd-kills opts now))
        "pressure" (out! opts (cmd-pressure opts now))
        "alert" (out! opts (cmd-alert opts now))
        "triage" (out! opts (cmd-triage opts now))
        "cmdline" (out! opts (cmd-cmdline opts now))
        "crashes" (out! opts (cmd-crashes opts now))
        "compiler" (out! opts (cmd-compiler opts now))
        "collect" (System/exit (cmd-collect))
        "begin" (span/begin! (first pos))
        "end" (span/end! (first pos) (or (:status opts) "ok") (attrs opts))
        "run" (System/exit (cmd-run pos opts))
        (do (println "usage: obs now|top|mem|cpu|host|pressure|cmdline|logs|events|trace|kills|crashes|compiler|alert|triage|status|collect|begin|end|run; see the header of desktop/bin/obs")
            (System/exit (if (#{nil "help" "--help" "-h"} cmd) 0 2))))
      (catch clojure.lang.ExceptionInfo e
        (binding [*out* *err*] (println (str "obs: " (ex-message e))))
        (System/exit 2)))))
