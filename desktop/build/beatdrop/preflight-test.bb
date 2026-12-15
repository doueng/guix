;; preflight.bb's reading of beatdropd's log, offline: it must judge only the
;; last start, see through the ANSI colours beatdropd writes, and fail every
;; log check when the log is unreadable rather than pass on nothing.
;;
;;   snabb desktop/build/beatdrop/preflight-test.bb
(load-file (str (babashka.fs/parent *file*) "/preflight.bb"))
(ns beatdrop.preflight-test
  (:require [beatdrop.preflight :as pf]
            [clojure.string :as str]))

(def failures (atom []))
(defn check [ok? what]
  (println (if ok? "ok  " "FAIL") what)
  (when-not ok? (swap! failures conj what)))

(defn colour [s] (str/replace s #"(\w+)=" "\u001b[3m$1\u001b[0m\u001b[2m=\u001b[0m"))

(def start
  [(colour "INFO beatdropd: thermal limits driver=g0_ch0 soft_limit_c=105.0 hard_limit_c=120.0 ambient_c=50.0 volts_full_scale=9.0 sense_mode=OpenLoop")
   (colour "INFO beatdropd: thermal limits driver=g1_ch1 soft_limit_c=105.0 hard_limit_c=120.0 ambient_c=50.0 volts_full_scale=9.0 sense_mode=OpenLoop")
   (colour "INFO beatdropd: verified config and initialized speaker pipeline model=MacBook Air acoustic_id=4 drivers=2")])

(def crashed
  (str/join "\n" (concat start ["\u001b[31mERROR\u001b[0m beatdropd: fail-closed runtime exit: lease error"])))

(def healthy
  (str/join "\n" (concat start [(colour "INFO beatdropd: verified kernel Speaker Channel Map against config channels=[\"Left\", \"Right\"]")])))

(defn alarms [log] (filter #(re-find pf/alarm %) (str/split-lines log)))

(let [run (pf/last-run (str crashed "\n" healthy))]
  (check (not (str/includes? run "ERROR")) "an earlier run's ERROR does not count against the last start")
  (check (= 2 (count (pf/limits run))) "both drivers' limits read through the colours")
  (check (pf/limits-safe? (pf/limits run)) "the logged limits pass the cap check")
  (check (re-find #"verified config.*acoustic_id=4 drivers=2" run) "the AID4 verification reads through the colours")
  (check (str/includes? run "verified kernel Speaker Channel Map") "the channel map verification is found"))

(let [run (pf/last-run (str healthy "\n" crashed))]
  (check (seq (alarms run)) "a crash in the last run is an alarm"))

(check (nil? (pf/last-run "unrelated\nlines")) "a log without a start is no run")

(with-redefs [pf/beatdropd-log (constantly nil)
              pf/herd-status (constantly nil)]
  (let [by-name (into {} (map (juxt first second) (pf/checks)))]
    (doseq [n ["beatdropd verified AID4 (MacBook Air M1, 2 drivers)"
               "both drivers capped at 105/120 C, 9 V full scale, 50 C ambient"
               "kernel Speaker Channel Map matches AID4"
               "no warnings or errors in beatdropd's log since it started"
               "beatdropd is running"]]
      (check (not (by-name n)) (str "unreadable log fails: " n)))))

(check (not (pf/kernel-current? "/gnu/store/a-profile" "/gnu/store/b-profile")) "a switch not yet booted fails the kernel check")
(check (not (pf/kernel-current? nil nil)) "a missing kernel profile fails the kernel check")
(check (pf/kernel-current? "/gnu/store/a-profile" "/gnu/store/a-profile") "the booted switch passes the kernel check")

(if (seq @failures)
  (do (println (count @failures) "failed") (System/exit 1))
  (println "all passed"))
