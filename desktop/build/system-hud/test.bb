#!/usr/bin/env snabb
;; The System HUD's feed (T462): desktop/lib/system_hud.clj shapes readings
;; into the sections segel draws, and desktop/bin/system-hud feeds segel only
;; while the HUD is open.
;;
;;   snabb desktop/build/system-hud/test.bb
;;
;; 1. Shaping: fixture readings give the rows and tones a glance needs.
;; 2. The feed against a stand-in for segel's socket, a fixture obs.db,
;;    battery and varv/stale: it pushes for its generation and exits once
;;    segel answers false (the HUD closed), so nothing runs while hidden.
(require '[babashka.classpath :as classpath]
         '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.edn :as edn]
         '[clojure.string :as str])
(def repo (str (fs/normalize (fs/path (fs/parent (fs/real-path *file*)) ".." ".." ".."))))
(classpath/add-classpath (str repo "/desktop/lib"))
(require '[system-hud :as hud])
(import '(java.net UnixDomainSocketAddress StandardProtocolFamily)
        '(java.nio.channels ServerSocketChannel Channels))

(def failures (atom 0))
(defn check [name ok & [detail]]
  (when-not ok (swap! failures inc))
  (println (str (if ok "PASS " "FAIL ") name (when (and detail (not ok)) (str " - " (pr-str detail)))))
  ok)

(defn section [data id] (first (filter #(= id (:id %)) (:sections data))))
(defn row [sec label] (first (filter #(= label (:label %)) (:rows sec))))

;; ---------------------------------------------------------------- 1. Shaping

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
(check "the toggle: 100 -> 80, 80 -> 100" (= [80 100 80] (mapv hud/next-cap [100 80 nil])))

;; ---------------------------------------------------------------- 2. The feed

(defn serve!
  "A stand-in for segel's socket at PATH: reads one form per connection and
  answers true for the first N, false after. Returns an atom of the forms."
  [path n]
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
            (swap! forms conj form)
            (.write out (.getBytes (str (if (<= (count @forms) n) "true" "false") "\n") "UTF-8"))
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
      [server forms] (serve! sock 3)]
  (fs/create-dirs bat)
  (doseq [[f v] {"power_now" "-12000000" "capacity" "55" "status" "Discharging"
                 "charge_control_end_threshold" "100" "time_to_empty_now" "7200" "time_to_full_now" "0"}]
    (spit (str bat "/" f) (str v "\n")))
  (fs/create-dirs bin)
  (spit (str bin "/varv") (str "#!/bin/sh\necho '" (pr-str {:ok {:sections varv-sections}}) "'\n"))
  (spit (str bin "/stale") (str "#!/bin/sh\necho '" (pr-str {:rows stale-rows}) "'\n"))
  (doseq [f ["varv" "stale"]] (fs/set-posix-file-permissions (str bin "/" f) "rwx------"))
  (p/sh "sqlite3" db (str "create table host (at integer primary key, mem_total_kb integer, mem_avail_kb integer, swap_used_kb integer, cpu_pct real, psi_some_ms integer, psi_full_ms integer);"
                         "insert into host values (1, 16000000, 9000000, 0, 10.0, 0, 0);"
                         "insert into host values (" (System/currentTimeMillis) ", 16000000, 4000000, 0, 42.0, 600, 0);"))
  (let [t0 (System/currentTimeMillis)
        proc (p/process {:env (merge (into {} (System/getenv))
                                     {"SEGEL_SOCKET" sock "SYSTEM_HUD_OBS_DB" db "SYSTEM_HUD_BATTERY" bat
                                      "SYSTEM_HUD_BIN_DIR" bin "SYSTEM_HUD_REQUESTS" (str dir "/requests")})
                         :out :string :err :string}
                        (str repo "/desktop/bin/system-hud") "feed" "--gen" "7")
        done (deref proc 20000 nil)
        secs (- (System/currentTimeMillis) t0)
        pushes (keep #(try (edn/read-string %) (catch Exception _ nil)) @forms)
        datas (map #(nth % 2) pushes)
        ids (set (mapcat #(map :id (:sections %)) datas))]
    (check "the feed exits once segel answers false" (and done (zero? (:exit done))) (some-> done :err (#(subs % 0 (min 300 (count %))))))
    (check "... within a push or two of the close" (< secs 15000) secs)
    (check "every push is hud-update! for its generation"
           (and (seq pushes) (every? #(= ['segel.main/hud-update! 7] (take 2 %)) pushes)) (first @forms))
    (check "it reads obs.db's latest row" (some #(= "42 %" (:value (row (section % :machine) "CPU"))) datas))
    (check "it reads the battery" (some #(= "12.0 W" (:value (row (section % :power) "Draw"))) datas))
    (check "varv and make status arrive" (and (ids :varv) (ids :stale)
                                               (some #(= "3 of 4" (:value (row (section % :stale) "Stale"))) datas)) ids)
    (check "no push after the false" (<= (count @forms) 5) (count @forms)))
  (.close server)
  (fs/delete-tree dir))

(println (if (zero? @failures) "system-hud: all passed" (str "system-hud: " @failures " failed")))
(System/exit (if (zero? @failures) 0 1))
