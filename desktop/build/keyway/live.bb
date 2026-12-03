#!/usr/bin/env bb
;; keyway on the live system (T259), through the sudo rules in
;; modules/engstrand/features/agent-control.scm. Each step prints what it saw and
;; appends an EDN line to $KEYWAY_LIVE_LOG (default /tmp/keyway-live.edn).
;;
;;   bb live.bb status      the services, keyway's state and its log's tail
;;   bb live.bb measure     latency, idle CPU, M1 keys, synthetic keys
;;   bb live.bb crash       keyway dies mid-typing (watchdog); Shepherd brings it back, grabbed, no key held
;;   bb live.bb escape      the escape chord frees the keyboard; keyway grab takes it back
;;   bb live.bb soak [MIN]  sample keyway's state every 10 s: held keys while idle, drops, layer;
;;                          each minute is a keyway.soak span (obs trace --name keyway.soak)
;;                          with keyway's own real-use latency: kernel timestamp to output write
(require '[babashka.classpath :as classpath] '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.string :as str])
(classpath/add-classpath (str (fs/path (fs/parent (fs/parent (fs/parent (fs/absolutize *file*)))) "lib")))
(require '[obs.span :as span])

(def bin "/run/current-system/profile/bin/")
(def log-file (or (System/getenv "KEYWAY_LIVE_LOG") "/tmp/keyway-live.edn"))

(defn sh [& argv] (let [r (apply p/sh {:continue true :in ""} argv)] (assoc r :out (str/trim (:out r)) :err (str/trim (:err r)))))
(defn sudo [& args] (apply sh "sudo" "-n" args))
(defn herd [verb svc] (sudo (str bin "herd") verb svc))
(defn kw [& args] (apply sh (str bin "keyway") args))
(defn bench [& args] (let [r (apply sudo (str bin "keyway") "bench" args)] (str (:out r) (:err r))))
(defn record! [m] (spit log-file (str (pr-str (assoc m :at (str (java.time.Instant/now)))) "\n") :append true) m)
(defn say [& xs] (println (str/join " " xs)) (flush))

(defn state
  "keyway's state as a map of keywords to strings, or nil when it does not answer."
  []
  (let [{:keys [exit out]} (kw "state")]
    (when (zero? exit)
      (into {} (for [[_ k v] (re-seq #"(\w+)=(\S+)" out)] [(keyword k) v])))))

;; The synthetic key through the remaps came out; raw is reported but not required.
(defn synth-ok? [s] (boolean (re-find #"synth key: \d+ out" s)))

(defn running? [svc] (str/includes? (:out (herd "status" svc)) "It is running"))
(defn pid [svc] (some-> (re-find #"Main PID: (\d+)" (:out (herd "status" svc))) second parse-long))
(defn log-tail [svc] (:out (sudo (str bin "tail") "-n" "100" (str "/var/log/" svc ".log"))))

(defn wait-for [ms f]
  (loop [t 0] (or (f) (when (< t ms) (Thread/sleep 200) (recur (+ t 200))))))

(defn status! []
  (let [m {:step :status :keyway (running? "keyway") :state (state)}]
    (say "keyway" (:keyway m) "state" (pr-str (:state m)))
    (say (str/join "\n" (take-last 8 (str/split-lines (log-tail "keyway")))))
    (record! m)))

(defn parse-bench [s]
  (into {} (for [[_ who case p50 p90 p99 mx] (re-seq #"(\w+) (idle|F22 held): n=\d+ p50=(\d+)us p90=(\d+)us p99=(\d+)us max=(\d+)us" s)]
             [(keyword (str who "-" (if (= case "idle") "idle" "held")))
              {:p50 (parse-long p50) :p90 (parse-long p90) :p99 (parse-long p99) :max (parse-long mx)}])))

(defn cpu-ticks [pid]
  (let [f (str/split (str/replace (slurp (str "/proc/" pid "/stat")) #"^.*\) " "") #" ")]
    (+ (parse-long (nth f 11)) (parse-long (nth f 12)))))

(defn idle-cpu
  "CPU seconds per hour each process spent over SECS of whatever the person did."
  [pids secs]
  (let [t0 (into {} (for [[k p] pids :when p] [k (cpu-ticks p)]))]
    (Thread/sleep (* 1000 secs))
    (into {} (for [[k p] pids :when p] [k (double (/ (* 3600 (/ (- (cpu-ticks p) (t0 k)) 100.0)) secs))]))))

;; The M1's keys past the remaps, each pressed and released: Fn (Globe), brightness
;; up and down, keyboard backlight up and down, mute twice, volume up and down,
;; play twice, and F-row sleep, which remap.edn makes mic mute (twice, so it ends
;; as it began). Pairs leave the machine as it was.
(def m1-keys {464 [464] 225 [225] 224 [224] 230 [230] 229 [229] 113 [113] 115 [115] 114 [114] 164 [164] 142 [248]})
(def m1-order [464 225 224 230 229 113 113 115 114 164 164 142 142])

(defn measure! []
  (let [kb (parse-bench (bench "500" "keyway"))
        keys-out (apply bench "keys" (map str m1-order))
        got (into {} (for [[_ c outs] (re-seq #"(\d+) ->([^\n]*)" keys-out)]
                       [(parse-long c) (vec (distinct (map #(parse-long (first (str/split % #":"))) (str/split (str/trim outs) #" "))))]))
        keys-ok (every? (fn [[c want]] (= want (get got c))) m1-keys)
        synth (bench "synth")
        synth-ok (synth-ok? synth)
        cpu (idle-cpu {:keyway (pid "keyway")} 60)]
    (say "latency keyway" (pr-str (:keyway-idle kb)) "held" (pr-str (:keyway-held kb)))
    (say (if (and (get-in kb [:keyway-idle :p50]) (< (get-in kb [:keyway-idle :p50]) 200)) "PASS" "FAIL") "keyway adds under 0.2 ms (p50 us):" (get-in kb [:keyway-idle :p50]))
    (say (if keys-ok "PASS" "FAIL") "M1 keys:" (pr-str got))
    (say (if synth-ok "PASS" "FAIL") "synthetic keys:" (str/replace synth "\n" "; "))
    (say "CPU s/hour:" (pr-str cpu))
    (record! {:step :measure :keyway kb :keys got :keys-ok keys-ok
              :synth synth :synth-ok synth-ok :cpu-s-per-hour cpu})))

(defn crash! []
  (let [before (pid "keyway")
        ;; 200 F23 events queue at one a millisecond; the stall lands mid-way.
        _ (kw "key" (str/join " " (repeat 100 "193:1 193:0")))
        _ (Thread/sleep 50)
        _ (future (kw "stall" "1500"))
        after (wait-for 15000 #(let [p (pid "keyway")] (when (and p (not= p before)) p)))
        st (wait-for 5000 #(let [s (state)] (when (= "true" (:grabbed s)) s)))
        tail (log-tail "keyway")
        ok (and after st (= "0" (:held st)) (str/includes? tail "watchdog"))]
    (say (if ok "PASS" "FAIL") "crash mid-typing: pid" before "->" after "state" (pr-str st))
    (say (str/join "\n" (take-last 6 (str/split-lines tail))))
    (record! {:step :crash :ok ok :before before :after after :state st})))

(defn escape! []
  (let [out (bench "chord" "29" "57" "1")
        st (state)
        freed (= "false" (:grabbed st))
        back (kw "grab")
        st2 (wait-for 5000 #(let [s (state)] (when (= "true" (:grabbed s)) s)))
        ok (and freed st2)]
    (say (if ok "PASS" "FAIL") "escape chord:" (str/trim out) "freed" freed "grab back" (:out back))
    (record! {:step :escape :ok ok :chord out :freed freed :state-after st2})))

(defn soak! [minutes]
  (let [end (+ (System/currentTimeMillis) (* minutes 60000))]
    (loop [n 0 bad 0]
      (if (> (System/currentTimeMillis) end)
        (do (say "soak:" n "samples," bad "suspicious") (record! {:step :soak-end :samples n :suspicious bad}))
        (let [st (state)
              idle (some-> (:idle_ms st) parse-long)
              stuck (and st idle (> idle 3000) (not= "0" (:held st)))
              layer (and st idle (> idle 3000) (not= "base" (:layer st)))
              sus (or (nil? st) stuck layer (not= "0" (:dropped st)) (not= "true" (:grabbed st)))]
          (when sus (record! {:step :soak :state st :stuck stuck :layer-left layer}) (say "soak:" (pr-str st)))
          (when (zero? (mod n 6))
            (span/record! "keyway.soak" (System/currentTimeMillis) 0
                          {:status (if sus "error" "ok")
                           :attrs (merge (select-keys st [:layer :held :dropped :grabbed :idle_ms :keys :lat_p50_us :lat_p99_us :lat_max_us])
                                         {:stuck (boolean stuck) :layer-left (boolean layer)})}))
          (Thread/sleep 10000)
          (recur (inc n) (if sus (inc bad) bad)))))))

(case (first *command-line-args*)
  "status" (status!)
  "measure" (measure!)
  "crash" (crash!)
  "escape" (escape!)
  "soak" (soak! (or (some-> (second *command-line-args*) parse-long) 60))
  (do (println "usage: bb live.bb status|measure|crash|escape|soak [MIN]") (System/exit 2)))
