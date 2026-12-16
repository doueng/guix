(ns brygga.latency
  (:require [obs.span :as span]))

(def stale-ms 1000)

(defonce ^:private pending (atom nil))
(defonce ^:private window (atom {:start-ms (System/currentTimeMillis) :ms []}))

(defn key! [] (compare-and-set! pending nil (System/nanoTime)))

(defn output! []
  (when-let [t @pending]
    (when (compare-and-set! pending t nil)
      (let [ms (/ (- (System/nanoTime) t) 1e6)]
        (when (< ms stale-ms)
          (swap! window update :ms conj ms))))))

(defn summary [ms]
  (when (seq ms)
    (let [v (vec (sort ms))
          at (fn [q] (v (min (dec (count v)) (int (* q (count v))))))
          r #(/ (Math/round (* 10.0 %)) 10.0)]
      {:count (count v) :p50-ms (r (at 0.5)) :p90-ms (r (at 0.9)) :max-ms (r (peek v))})))

(defn flush! []
  (let [[{:keys [start-ms ms]}] (swap-vals! window (constantly {:start-ms (System/currentTimeMillis) :ms []}))]
    (when-let [s (summary ms)]
      (span/record! "brygga.key-to-output" start-ms (- (System/currentTimeMillis) start-ms) {:attrs s}))))

(defn start! []
  (doto (Thread. #(loop [] (Thread/sleep 60000) (flush!) (recur)))
    (.setDaemon true)
    .start))
