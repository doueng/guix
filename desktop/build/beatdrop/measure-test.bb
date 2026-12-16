;; Silent tests for the bring-up tools (T492): measure.bb's analysis on
;; synthetic recordings with a known response, and preflight.bb's reading
;; of beatdropd's thermal limits.  Plays nothing.
;;   snabb desktop/build/beatdrop/measure-test.bb
(ns beatdrop.measure-test
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is run-tests]]))

(def dir (fs/parent (fs/absolutize *file*)))
(load-file (str (fs/path dir "measure.bb")))
(load-file (str (fs/path dir "preflight.bb")))
(alias 'm 'beatdrop.measure)
(alias 'pf 'beatdrop.preflight)

(defn- recording
  "What the mic would hear: the -18 dBFS test signal `offset-s` in, scaled by
  `gain`, through a one-pole low-pass at `fc` (nil for none), over faint
  noise, after a start-up burst like the beamformed mic's."
  [{:keys [offset-s gain fc seed]}]
  (let [xs (m/signal-at -18.0)
        off (int (* offset-s m/rate))
        rec (double-array (+ off (alength xs) 24000))
        r (java.util.Random. seed)
        a (if fc (Math/exp (/ (* -2 Math/PI fc) m/rate)) 0.0)]
    (dotimes [i (alength rec)] (aset rec i (* 1e-4 (.nextGaussian r))))
    (dotimes [i 2400] (aset rec i (* 100.0 (.nextGaussian r))))
    (loop [i 0 y 0.0]
      (when (< i (alength xs))
        (let [y (+ (* (- 1 a) (aget xs i)) (* a y))]
          (aset rec (+ off i) (+ (aget rec (+ off i)) (* gain y)))
          (recur (inc i) y))))
    rec))

(defn- at [res f] (some (fn [[g d]] (when (== f g) d)) (:response res)))

(deftest flat-path-reads-flat
  (let [res (m/analyse (recording {:offset-s 0.41 :gain 1.0 :seed 1}) -18.0)]
    (is (< (Math/abs (- (:marker-at-s res) 0.41)) 0.012) "marker found")
    (is (< (:mic-peak res) 1.0) "the start-up burst is not signal")
    (doseq [[f d] (:response res)]
      (is (< (Math/abs d) 0.5) (str f " Hz reads " d " dB")))))

(deftest known-response-is-recovered
  ;; -6 dB and a one-pole at 2 kHz: -3 dB there, -7 dB at 4 kHz.
  (let [res (m/analyse (recording {:offset-s 0.53 :gain 0.5 :fc 2000.0 :seed 2}) -18.0)]
    (is (< (Math/abs (- (at res 250.0) -6.1)) 0.5))
    (is (< (Math/abs (- (- (at res 2000.0) (at res 250.0)) -3.0)) 0.7))
    (is (< (Math/abs (- (- (at res 4000.0) (at res 250.0)) -6.9)) 0.8))))

(def verified-log
  "INFO beatdropd: thermal limits driver=g0_ch0 soft_limit_c=105.0 hard_limit_c=120.0 ambient_c=50.0 volts_full_scale=9.0 sense_mode=OpenLoop
INFO beatdropd: thermal limits driver=g1_ch1 soft_limit_c=105.0 hard_limit_c=120.0 ambient_c=50.0 volts_full_scale=9.0 sense_mode=OpenLoop")

(defn- safe? [log] (pf/limits-safe? (pf/limits log)))

(deftest preflight-accepts-only-the-capped-limits
  (is (safe? verified-log))
  ;; Apple's own AID4 limits, without --max-coil-c.
  (is (not (safe? (-> verified-log
                      (.replace "soft_limit_c=105.0" "soft_limit_c=120.0")
                      (.replace "hard_limit_c=120.0" "hard_limit_c=135.0")))))
  (is (not (safe? (.replace verified-log "volts_full_scale=9.0" "volts_full_scale=11.9"))))
  (is (not (safe? (first (.split verified-log "\n")))) "one driver is not both")
  (is (not (safe? "")) "no log, no sound"))

(deftest watcher-catches-ansi-coloured-errors
  (let [coloured (str "2026-12-16 10:14:38 \u001b[2m2026-12-16T10:14:38Z\u001b[0m \u001b[32m INFO\u001b[0m beatdropd: ok\n"
                      "2026-12-16 10:14:39 \u001b[2m2026-12-16T10:14:39Z\u001b[0m \u001b[31mERROR\u001b[0m beatdropd: pcm write aborted\n"
                      "2026-12-16 10:14:40 \u001b[2m2026-12-16T10:14:40Z\u001b[0m \u001b[33m WARN\u001b[0m beatdropd: slow tick")
        hits (m/alarm-lines coloured)]
    (is (= 2 (count hits)) "both ANSI-coloured ERROR (no leading space) and WARN match")
    (is (some #(clojure.string/includes? % "pcm write aborted") hits))
    (is (some #(clojure.string/includes? % "slow tick") hits))))

(let [{:keys [fail error]} (run-tests 'beatdrop.measure-test)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
