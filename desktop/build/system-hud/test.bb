#!/usr/bin/env snabb
(require '[babashka.classpath :as classpath]
         '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[cheshire.core :as json]
         '[clojure.edn :as edn]
         '[clojure.set :as set]
         '[clojure.string :as str]
         '[clojure.test.check :as tc]
         '[clojure.test.check.generators :as gen]
         '[clojure.test.check.properties :as prop])
(def repo (str (fs/normalize (fs/path (fs/parent (fs/real-path *file*)) ".." ".." ".."))))
(classpath/add-classpath (str repo "/desktop/lib"))
(require '[system-hud :as hud] '[test-env :as te])
(import '(java.net UnixDomainSocketAddress StandardProtocolFamily)
        '(java.nio.channels ServerSocketChannel Channels))

(def failures (atom 0))
(defn check [name ok & [detail]]
  (when-not ok (swap! failures inc))
  (println (str (if ok "PASS " "FAIL ") name (when (and detail (not ok)) (str " - " (pr-str detail)))))
  ok)

(defn section [data id] (first (filter #(= id (:id %)) (:sections data))))
(defn row [sec label] (first (filter #(= label (:label %)) (:rows sec))))

(def host {:at 1000000 :mem-total-kb 16000000 :mem-avail-kb 800000 :swap-used-kb 2000000
           :zram-orig-kb 2000000 :zram-used-kb 500000 :psi-some-ms 3000 :psi-full-ms 6600
           :cpu-pct 35.0 :load1 2.5 :temp-max-c 48.0})
(def varv-sections
  [{:section :waiting :threads [{:id "T1" :title "Pick a chord" :execution :waiting}
                                {:id "T2" :title "Review" :execution :waiting}]}
   {:section :working :threads [{:id "T3" :execution :working} {:id "T4" :execution :working}
                                {:id "T5" :execution :queued}]}
   {:section :quiet :threads [{:id "T6" :execution :done}]}])
(def stale-rows
  [{:id "segel" :label "segel" :state :stale :fix {:manual "re-login"}}
   {:id "system" :label "system generation" :state :stale :fix {:cmd "make system" :manual "make system (sudo)"}}
   {:id "links" :label "config links in Home" :state :stale :fix {:run [:stow]}}
   {:id "boot" :label "kernel" :state :fresh}])

(let [d (hud/hud-data {:now 1023000 :host host
                       :bat {:power-uw -21000000 :capacity 8 :status "Discharging" :end-threshold 100 :time-to-empty-s 1800}
                       :disks [{:mount "/" :free-bytes (* 4 hud/gib) :total-bytes (* 100 hud/gib)}]
                       :varv varv-sections :stale stale-rows})]
  (check "the note says how old obs's sample is" (= "obs 23 s ago" (:note d)) (:note d))
  (check "sections in a fixed order" (= [:power :memory :machine :disk :varv :stale] (mapv :id (:sections d))))
  (check "21 W discharging warns" (= [:warn "21.0 W"] ((juxt :tone :value) (row (section d :power) "Draw"))))
  (check "8 % on battery is danger, with the time left"
         (= [:danger "0:30 left"] ((juxt :tone :note) (row (section d :power) "Battery"))))
  (check "no cap reads off, and C offers 80 %"
         (and (= "off (100 %)" (:value (row (section d :power) "Charge cap"))) (= ["C" "Cap at 80 %"] (first (:keys d)))))
  (check "RAM 95 % used is danger" (= :danger (:tone (row (section d :memory) "RAM"))))
  (check "zram shows what it holds in what it takes" (= "1.9 GiB in 0.5 GiB" (:value (row (section d :memory) "zram"))))
  (check "PSI is the share of the minute stalled; full over 10 % is danger"
         (= ["5.0 % / 11.0 %" :danger] ((juxt :value :tone) (row (section d :memory) "Pressure"))))
  (check "4 % free disk is danger" (= :danger (:tone (row (section d :disk) "/"))))
  (check "varv: running and queued Workers" (= "2 running, 1 queued" (:value (row (section d :varv) "Workers"))))
  (check "varv: threads waiting on you warn, each named"
         (and (= ["2 waiting" :warn] ((juxt :value :tone) (row (section d :varv) "On you")))
              (= ["  T1" "Pick a chord"] ((juxt :label :value) (nth (:rows (section d :varv)) 2)))))
  (let [st (section d :stale)]
    (check "make status: stale count" (= "3 of 4" (:value (row st "Stale")))) 
    (check "what each needs: re-login, make system, make refresh, yours first"
           (= ["re-login" "make system" "make refresh"] (mapv :note (rest (:rows st)))) (mapv :note (rest (:rows st))))))

(let [d (hud/hud-data {:now 0 :bat {:power-uw 9000000 :capacity 60 :status "Charging" :end-threshold 80 :cap-asked 100}
                       :varv {:error "no controller"} :stale []})]
  (check "charging is ok" (= :ok (:tone (row (section d :power) "Draw"))))
  (check "a request not yet taken shows as asked" (= "100 % asked…" (:value (row (section d :power) "Charge cap"))))
  (check "capped, C offers 100 %" (= ["C" "Charge to 100 %"] (first (:keys d))))
  (check "no obs sample, no memory or machine section" (nil? (section d :memory)))
  (check "varv unreachable says so" (= "unreachable" (:value (row (section d :varv) "Queue"))))
  (check "nothing stale is all fresh" (= :ok (:tone (first (:rows (section d :stale)))))))
(check "before varv and make status answer, their sections hold places"
       (= [:varv :stale] (mapv :id (:sections (hud/hud-data {:now 0 :varv nil :stale nil})))))
(def agy-data
  {:groups [{:name "Gemini Models"
             :buckets [{:window "weekly" :remaining_fraction 0.08 :reset_time "1970-01-03T00:00:00Z"}
                       {:window "5h" :remaining_fraction 0.93 :reset_time "1970-01-01T04:00:00Z"}]}
            {:name "Claude and GPT models"
             :buckets [{:window "weekly" :remaining_fraction 1 :reset_time "1970-01-01T00:00:00Z"}]}]})
(let [claude (hud/claude-pool {:five_hour {:utilization 10.0 :resets_at "1970-01-01T02:30:00+00:00"}
                               :seven_day {:utilization 80.0 :resets_at "1970-01-04T00:00:00+00:00"}
                               :seven_day_opus nil})
      gem (hud/agy-pools agy-data)
      d (hud/hud-data {:now 3600000 :usage (into [claude] gem)})
      u (section d :usage)]
  (check "usage: Claude's windows in percent, null windows dropped"
         (= [["5h" 90] ["7d" 20]] (mapv (juxt :window #(Math/round (* 100 (:left %)))) (:windows claude))) claude)
  (check "usage: what is left of each window, 5h first"
         (= ["90 % 5h · 20 % 7d" "93 % 5h · 8 % 7d" "100 % 7d"] (mapv :value (:rows u))) (mapv :value (:rows u)))
  (check "usage: pools named Claude, Gemini, then agy's own"
         (= ["Claude" "Gemini" "Claude (agy)"] (mapv :label (:rows u))))
  (check "usage: the tightest window sets the tone: 20 % warns, 8 % is danger, untouched is ok"
         (= [:warn :danger :ok] (mapv :tone (:rows u))) (mapv :tone (:rows u)))
  (check "usage: the note says when the tightest window resets; an untouched pool has none"
         (= ["7d resets in 2 d" "7d resets in 47 h" nil] (mapv :note (:rows u))) (mapv :note (:rows u)))
  (check "usage: an hour or less reads in minutes"
         (= "5h resets in 30 min"
            (:note (first (:rows (hud/usage-section 0 [{:name "X" :windows [{:window "5h" :left 0.5 :resets-at 1800000}]}])))))))
(check "usage: a pool that cannot answer says why"
       (= ["unavailable" :warn "no Claude Code login"]
          ((juxt :value :tone :note) (first (:rows (hud/usage-section 0 [{:name "Claude" :error "no Claude Code login"}]))))))
(check "usage: holds a place before the first answer"
       (= "…" (:value (first (:rows (section (hud/hud-data {:now 0 :usage nil}) :usage))))))
(check "the toggle: 100 -> 80, 80 -> 100" (= [80 100 80] (mapv hud/next-cap [100 80 nil])))

(def seed (or (some-> (System/getenv "HUD_SEED") parse-long) (System/currentTimeMillis)))
(defn property
  "Run PROP over 200 cases of GEN, then require that they reached every one of
  WANTED, the situations SITUATIONS names in a case."
  [name gen situations wanted prop]
  (let [reached (atom #{})
        r (tc/quick-check 200 (prop/for-all* [gen] (fn [x] (swap! reached into (situations x)) (prop x))) :seed seed)]
    (check (str name " (HUD_SEED=" seed ")") (true? (:pass? r)) (or (get-in r [:shrunk :smallest]) (:fail r)))
    (check (str name ": the cases reach " (count wanted) " situations") (set/subset? wanted @reached)
           (set/difference wanted @reached))))
(defn held [& pairs] (set (keep (fn [[on? situation]] (when on? situation)) (partition 2 pairs))))

(property "Top processes: the five largest, largest first"
          (gen/fmap (fn [m] (mapv (fn [[l [n kb]]] {:label l :count n :pss-kb kb}) m))
                    (gen/map (gen/fmap #(str "p" %) (gen/choose 0 30)) (gen/tuple (gen/choose 1 4) (gen/choose 0 3000000)) {:max-elements 12}))
          (fn [ps] (held (empty? ps) :none (<= 1 (count ps) 5) :all-fit (> (count ps) 5) :some-left-out
                         (some #(> (:count %) 1) ps) :shared-label))
          #{:none :all-fit :some-left-out :shared-label}
          (fn [ps]
            (let [rows (:rows (hud/top-section ps 16000000))
                  kb (into {} (map (juxt :label :pss-kb)) ps)
                  shown (map (comp kb :value) rows)]
              (and (= (count rows) (min 5 (count ps)))
                   (or (empty? shown) (apply >= shown))
                   (every? #(<= (kb %) (last shown)) (remove (set (map :value rows)) (keys kb)))))))

(property "Apple Silicon: schedctl's word goes before the fact store's, and silence shows as a warning"
          (gen/let [regime (gen/elements ["cool" "warm" "hot-stress"])
                    spill gen/boolean
                    sched? gen/boolean
                    facts (gen/one-of [(gen/return nil)
                                       (gen/hash-map :regime (gen/elements [:cool :warm :hot-stress]) :allow-p-spill? gen/boolean)])
                    ane (gen/elements [{:error "no socket"} {:models [] :pinned-mib 0} {:models [{:key "kws"}] :pinned-mib 3}])]
            {:sched (if sched? {:state "enabled" :regime regime :p-spill? spill} {:error "no scheduler"}) :facts facts :ane ane})
          (fn [{:keys [sched facts ane]}]
            (held (and (:error sched) facts) :facts-stand-in (and (:error sched) (nil? facts)) :silent
                  (and (:regime sched) facts (not= (:regime sched) (name (:regime facts)))) :disagree
                  (:error ane) :ane-silent (seq (:models ane)) :ane-resident))
          #{:facts-stand-in :silent :disagree :ane-silent :ane-resident}
          (fn [{:keys [sched facts ane] :as s}]
            (let [sec (hud/silicon-section s)
                  sched-row (row sec "Scheduler") ane-row (row sec "Neural Engine")
                  [regime spill] (cond (:regime sched) [(:regime sched) (:p-spill? sched)]
                                       facts [(name (:regime facts)) (:allow-p-spill? facts)])]
              (and (if regime
                     (and (= regime (:value sched-row)) (= (str "P-spill " (if spill "on" "off")) (:note sched-row)))
                     (= ["no answer" :warn "no scheduler"] ((juxt :value :tone :note) sched-row)))
                   (= (= :warn (:tone ane-row)) (some? (:error ane)))
                   (every? #(str/includes? (:value ane-row) (:key %)) (:models ane))))))

(property "rows past the panel's room: only named components and threads go, the last first"
          (gen/vector (gen/fmap (fn [[named detail]]
                                  {:rows (into (mapv #(hash-map :label (str "row " %)) (range named))
                                               (map #(hash-map :label (str "  detail " %)) (range detail)))})
                                (gen/tuple (gen/choose 1 6) (gen/choose 0 8)))
                      1 9)
          (fn [ss] (let [n (reduce + (map (comp count :rows) ss))
                         fixed (count (remove #(str/starts-with? (:label %) "  ") (mapcat :rows ss)))]
                     (held (<= n hud/max-rows) :fits (and (> n hud/max-rows) (<= fixed hud/max-rows)) :cut (> fixed hud/max-rows) :cannot-fit)))
          #{:fits :cut :cannot-fit}
          (fn [ss]
            (let [out (hud/fit-rows ss)
                  indented? #(str/starts-with? (:label %) "  ")
                  size (fn [xs] (reduce + (map (comp count :rows) xs)))
                  fixed (count (remove indented? (mapcat :rows ss)))]
              (and (= (count ss) (count out))
                   (every? true? (map (fn [a b] (= (:rows b) (take (count (:rows b)) (:rows a)))) ss out))
                   (= (remove indented? (mapcat :rows ss)) (remove indented? (mapcat :rows out)))
                   (let [i (first (keep-indexed (fn [i [a b]] (when (not= a b) i)) (map (juxt (comp count :rows first) (comp count :rows second)) (map vector ss out))))]
                     (or (nil? i) (not-any? indented? (mapcat :rows (drop (inc i) out)))))
                   (= (size out) (min (size ss) (max fixed hud/max-rows)))))))

(defn serve!
  "Stand in for segel at PATH: answer true until (DONE? forms), then false."
  [path done?]
  (let [server (ServerSocketChannel/open StandardProtocolFamily/UNIX)
        forms (atom [])]
    (.bind server (UnixDomainSocketAddress/of ^String path))
    (future
      (try
        (loop []
          (let [ch (.accept server)
                in (java.io.BufferedReader. (java.io.InputStreamReader. (Channels/newInputStream ch) "UTF-8"))
                form (.readLine in)
                out (Channels/newOutputStream ch)]
            (.write out (.getBytes (str (if (done? (swap! forms conj form)) "false" "true") "\n") "UTF-8"))
            (.flush out)
            (.close ch)
            (recur)))
        (catch Exception _ nil)))
    [server forms]))

(let [dir (str (fs/create-temp-dir {:prefix "system-hud-test-"}))
      sock (str dir "/segel.sock")
      bat (str dir "/battery")
      bin (str dir "/bin")
      db (str dir "/obs.db")
      complete? (fn [forms]
                  (set/subset? #{:varv :stale :usage}
                               (set (for [f forms s (:sections (nth (edn/read-string f) 2)) :when (seq (:rows s))]
                                      (when-not (some #(= "…" (:value %)) (:rows s)) (:id s))))))
      [server forms] (serve! sock complete?)]
  (fs/create-dirs bat)
  (doseq [[f v] {"power_now" "-12000000" "capacity" "55" "status" "Discharging"
                 "charge_control_end_threshold" "100" "time_to_empty_now" "7200" "time_to_full_now" "0"}]
    (spit (str bat "/" f) (str v "\n")))
  (fs/create-dirs bin)
  (spit (str bin "/varv") (str "#!/bin/sh\necho '" (pr-str {:ok {:sections varv-sections}}) "'\n"))
  (spit (str bin "/stale") (str "#!/bin/sh\necho '" (pr-str {:rows stale-rows}) "'\n"))
  (spit (str bin "/agy") (str "#!/bin/sh\ncat <<'EOF'\n" (json/generate-string {:command {:data agy-data}}) "\nEOF\n"))
  (spit (str bin "/schedctl") "#!/bin/sh\necho '{:state \"enabled\" :policy {:regime :warm :batch-slice-us 3000 :allow-p-spill? true}}'\n")
  (spit (str bin "/ane") "#!/bin/sh\necho 'no model resident'\n")
  (doseq [f ["varv" "stale" "agy" "schedctl" "ane"]] (fs/set-posix-file-permissions (str bin "/" f) "rwx------"))
  (p/sh "sqlite3" db (str "create table host (at integer primary key, mem_total_kb integer, mem_avail_kb integer, swap_used_kb integer, cpu_pct real, psi_some_ms integer, psi_full_ms integer);"
                         "insert into host values (1, 16000000, 9000000, 0, 10.0, 0, 0);"
                         "insert into host values (" (System/currentTimeMillis) ", 16000000, 4000000, 0, 42.0, 600, 0);"
                         "create table proc (at integer, label text, rss_kb integer, pss_kb integer);"
                         "insert into proc values (1, 'gone', 9000000, 9000000), (2, 'java', 900000, 800000), (2, 'java', 500000, null), (2, 'tern', 1000, 900);"))
  (let [proc (p/process {:env (merge (into {} (System/getenv))
                                     {"SEGEL_SOCKET" sock "SYSTEM_HUD_OBS_DB" db "SYSTEM_HUD_BATTERY" bat
                                      "SYSTEM_HUD_BIN_DIR" bin "SYSTEM_HUD_REQUESTS" (str dir "/requests")
                                      "SYSTEM_HUD_AGY" (str bin "/agy") "OBS_J313_CTL" (str bin "/schedctl") "OBS_ANE_CTL" (str bin "/ane")
                                      "SYSTEM_HUD_USAGE_CACHE" (str dir "/usage.edn")
                                      "SYSTEM_HUD_CLAUDE_CREDENTIALS" (str dir "/no-credentials.json")})
                         :out :string :err :string}
                        (str repo "/desktop/bin/system-hud") "feed" "--gen" "7")
        done (deref proc te/patience-ms nil)
        pushes (keep #(try (edn/read-string %) (catch Exception _ nil)) @forms)
        datas (map #(nth % 2) pushes)
        ids (set (mapcat #(map :id (:sections %)) datas))]
    (check "the feed exits once segel answers false" (and done (zero? (:exit done))) (some-> done :err (#(subs % 0 (min 300 (count %))))))
    (check "every push is hud-update! for its generation"
           (and (seq pushes) (every? #(= ['segel.main/hud-update! 7] (take 2 %)) pushes)) (first @forms))
    (check "it reads obs.db's latest row" (some #(= "42 %" (:value (row (section % :machine) "CPU"))) datas))
    (check "it reads the scheduler and ane-d"
           (some #(= ["warm, 3.0 ms slices" "no model resident"] (map :value (:rows (section % :silicon)))) datas)
           (map #(section % :silicon) datas))
    (check "top processes come from the newest sample, one row a label"
           (some #(= [["2 ×" "java"] ["1" "tern"]] (map (juxt :label :value) (:rows (section % :top)))) datas)
           (map #(section % :top) datas))
    (check "T offers obs top" (every? #(some #{["T" "obs top"]} (:keys %)) datas))
    (check "it reads the battery" (some #(= "12.0 W" (:value (row (section % :power) "Draw"))) datas))
    (check "varv and make status arrive" (and (ids :varv) (ids :stale)
                                               (some #(= "3 of 4" (:value (row (section % :stale) "Stale"))) datas)) ids)
    (check "usage arrives: Gemini from agy, Claude says it has no login"
           (some #(= ["no Claude Code login" "93 % 5h · 8 % 7d"]
                     [(:note (row (section % :usage) "Claude")) (:value (row (section % :usage) "Gemini"))]) datas)
           (map #(section % :usage) datas))
    (check "usage is cached for the next open" (fs/exists? (str dir "/usage.edn")))
    (check "no push after the false but those under way"
           (<= (count (drop-while (complement complete?) (rest (reductions conj [] @forms)))) 4) (count @forms)))
  (.close server)
  (fs/delete-tree dir))

(println (if (zero? @failures) "system-hud: all passed" (str "system-hud: " @failures " failed")))
(System/exit (if (zero? @failures) 0 1))
