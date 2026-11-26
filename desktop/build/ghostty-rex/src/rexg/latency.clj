(ns rexg.latency
  "How long a key takes to bring pane output back: from the client reading a
  key to the first pane bytes it hands rexg-render after it. That is the Rex
  round trip and the program's echo, not the paint. Keys collect for a minute,
  then one obs span (desktop/lib/obs/span.clj) carries the count and quantiles,
  so typing costs an atom swap and nothing is written per key."
  (:require [obs.span :as span]))

(def stale-ms
  "A key with no output within this long (an arrow at an empty prompt) is dropped."
  1000)

(defonce ^:private pending (atom nil))
(defonce ^:private window (atom {:start-ms (System/currentTimeMillis) :ms []}))

(defn key! [] (compare-and-set! pending nil (System/nanoTime)))

(defn output! []
  (when-let [t @pending]
    (when (compare-and-set! pending t nil)
      (let [ms (/ (- (System/nanoTime) t) 1e6)]
        (when (< ms stale-ms)
          (swap! window update :ms conj ms))))))

(defn summary
  "Count, p50, p90 and max of MS, a collection of milliseconds."
  [ms]
  (when (seq ms)
    (let [v (vec (sort ms))
          at (fn [q] (v (min (dec (count v)) (int (* q (count v))))))
          r #(/ (Math/round (* 10.0 %)) 10.0)]
      {:count (count v) :p50-ms (r (at 0.5)) :p90-ms (r (at 0.9)) :max-ms (r (peek v))})))

(defn flush!
  "Record the past window as one span, when it saw any key."
  []
  (let [[{:keys [start-ms ms]}] (swap-vals! window (constantly {:start-ms (System/currentTimeMillis) :ms []}))]
    (when-let [s (summary ms)]
      (span/record! "ghostty-rex.key-to-output" start-ms (- (System/currentTimeMillis) start-ms) {:attrs s}))))

(defn start!
  "Flush every minute on a daemon thread."
  []
  (doto (Thread. #(loop [] (Thread/sleep 60000) (flush!) (recur)))
    (.setDaemon true)
    .start))
