#!/usr/bin/env snabb
;; Live check: restarting roder (as make switch does when its build changes) must
;; leave segel reading roder's new virtual keyboard and pointer. Each round runs
;; `sudo herd restart roder`, then requires segel to hold an fd on both new
;; /dev/input nodes for a settle window (a late elogind PauseDevice "gone" can
;; drop a device segel opened). A miss is repaired by restarting roder until segel
;; has both again, so a failing run does not leave the keyboard dead.
;; ROUNDS (default 5), SETTLE_MS (default 1500). Exit 1 when any round missed.
(require '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.string :as str])

(def herd "/run/current-system/profile/bin/herd")
(def rounds (or (some-> (System/getenv "ROUNDS") parse-long) 5))
(def settle-ms (or (some-> (System/getenv "SETTLE_MS") parse-long) 1500))

(defn say [& xs] (println (str/join " " xs)) (flush))

(defn cmdline [pid]
  (try (str/split (slurp (str "/proc/" pid "/cmdline")) #"\x00") (catch Exception _ nil)))

(defn segel-pid
  "The running segel compositor (argv0 ends in /bin/segel, no subcommand), not its session wrapper."
  []
  (->> (fs/list-dir "/proc")
       (keep #(parse-long (str (fs/file-name %))))
       (filter #(let [[a0 & more] (cmdline %)] (and a0 (str/ends-with? a0 "/bin/segel") (empty? more))))
       sort first))

(defn node-named
  "The /dev/input/eventN node of the input device called `nm`, or nil."
  [nm]
  (some (fn [d] (when (= nm (str/trim (try (slurp (str d "/device/name")) (catch Exception _ ""))))
                  (str "/dev/input/" (fs/file-name d))))
        (fs/glob "/sys/class/input" "event*")))

(defn held
  "The /dev/input nodes segel has open."
  [pid]
  (set (for [fd (try (fs/list-dir (str "/proc/" pid "/fd")) (catch Exception _ []))
             :let [t (try (str (fs/read-link fd)) (catch Exception _ nil))]
             :when (and t (str/starts-with? t "/dev/input/"))]
         t)))

(defn attached?
  "Both of roder's devices exist and segel holds them."
  [pid]
  (let [k (node-named "roder") m (node-named "roder pointer") h (held pid)]
    (and k m (h k) (h m))))

(def segel-log (str (System/getProperty "user.home") "/.local/state/segel/segel.log"))
(defn log-lines [] (try (count (str/split-lines (slurp segel-log))) (catch Exception _ 0)))
(defn attaches-since
  "How many times segel logged attaching each roder device since line `n`."
  [n]
  (let [new (drop n (try (str/split-lines (slurp segel-log)) (catch Exception _ [])))]
    {:kbd (count (filter #(str/includes? % "keyboard \"roder\"") new))
     :ptr (count (filter #(str/includes? % "\"roder pointer\"") new))}))

(defn wait-for [ms f]
  (loop [t 0] (or (f) (when (< t ms) (Thread/sleep 100) (recur (+ t 100)))))) ; test-hygiene: ok, polls real processes in a live check

(defn restart! []
  (let [r (p/sh {:continue true :in ""} "sudo" "-n" herd "restart" "roder")]
    (when-not (zero? (:exit r)) (say "herd restart roder failed:" (:err r)) (System/exit 2))))

(defn round!
  "Restart roder; true when segel holds both new devices and still does after the settle window."
  [pid]
  (restart!)
  (boolean (and (wait-for 3000 #(attached? pid))
                (do (Thread/sleep settle-ms) (attached? pid))))) ; test-hygiene: ok, the device must stay held for real time

(defn repair! [pid]
  (loop [n 1]
    (cond (> n 10) (say "REPAIR FAILED: segel still lacks roder's keyboard; run segel restart")
          (do (restart!) (wait-for 3000 #(attached? pid))) (say "repaired after" n "more roder restart(s)")
          :else (recur (inc n)))))

(let [pid (or (segel-pid) (do (say "no running segel") (System/exit 2)))]
  (when-not (attached? pid) (say "segel lacks roder's devices before the first round") (System/exit 2))
  (let [results (vec (for [i (range rounds)]
                       (let [n0 (log-lines)
                             ok (round! pid)]
                         ;; logged but not held: segel opened it, then dropped it; not logged: the open failed.
                         (say (format "round %d: %s (roder kbd %s, segel holds %s; segel logged attaching %s)" (inc i) (if ok "ok" "MISS")
                                      (node-named "roder") (str/join " " (sort (held pid))) (pr-str (attaches-since n0))))
                         (when-not ok (repair! pid))
                         ok)))
        misses (count (remove true? results))]
    (say (format "%d of %d roder restarts left segel without roder's keyboard or pointer" misses rounds))
    (System/exit (if (zero? misses) 0 1))))
