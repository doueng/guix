(ns rexg.obs-latency-test
  "rexg-panes's key latency spans (csrc/obs-latency.h, T322): a minute of keys
  becomes one ghostty-rex.key-to-frame span in obs's format."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(def here (str (fs/parent *file*)))

(deftest keys-over-a-window-become-one-obs-span-each
  (let [dir (fs/create-temp-dir)
        bin (str (fs/path dir "lat"))
        obs (str (fs/path dir "obs"))
        cc (p/sh "gcc" "-O2" "-Wall" "-Wextra" "-o" bin (str here "/obs_latency_test.c"))]
    (try
      (is (zero? (:exit cc)) (:err cc))
      (is (str/blank? (:err cc)) "no warnings")
      (is (zero? (:exit (p/sh {:extra-env {"OBS_DIR" obs}} bin))))
      (let [spans (mapv #(json/parse-string % true) (str/split-lines (slurp (str (fs/path obs "spans.jsonl")))))
            [a b] spans]
        (is (= 2 (count spans)))
        (is (= "ghostty-rex.key-to-frame" (:name a)))
        (is (= {:count 5 :p50-ms 30.0 :p90-ms 50.0 :max-ms 50.0} (:attributes a)) "the stale key is dropped")
        (is (>= (:ms a) 200))
        (is (re-matches #"\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d\.\d{3}Z" (:start a)))
        (is (re-matches #"[0-9a-f]{16}" (:traceId a)))
        (is (= 1 (get-in b [:attributes :count])) "the last window is flushed at exit"))
      (finally (fs/delete-tree dir)))))
