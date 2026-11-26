(ns rexg.latency-test
  "Key-to-output timing: one measurement per key, flushed as one obs span."
  (:require [babashka.fs :as fs]
            [clojure.test :refer [deftest is]]
            [obs.span :as span]
            [obs.trace :as trace]
            [rexg.latency :as latency]))

(deftest quantiles-of-a-window
  (is (= {:count 4 :p50-ms 30.0 :p90-ms 40.0 :max-ms 40.0} (latency/summary [10 20 30 40])))
  (is (nil? (latency/summary []))))

(deftest a-key-times-the-first-output-after-it-and-a-minute-becomes-one-span
  (let [dir (str (fs/create-temp-dir))]
    (binding [span/*dir* dir]
      (latency/flush!)
      (latency/key!)
      (latency/key!)
      (Thread/sleep 5)
      (latency/output!)
      (latency/output!)
      (latency/flush!)
      (let [[s & more] (trace/obs-spans dir)]
        (is (empty? more))
        (is (= "ghostty-rex.key-to-output" (:name s)))
        (is (= 1 (get-in s [:attrs :count])))
        (is (<= 5 (get-in s [:attrs :max-ms]) 1000))))
    (fs/delete-tree dir)))
