#!/usr/bin/env snabb
(ns builder-ci-test
  (:require [babashka.classpath :as classpath]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is run-tests testing]])
  (:import [java.time Instant]))

(def repo (str (fs/normalize (fs/path (fs/parent (fs/real-path *file*)) ".." ".." ".."))))
(classpath/add-classpath (str repo "/desktop/lib"))
(require '[builder-ci :as ci])

(deftest parse-bazel-summary-handles-pass-cached-fail-and-timeout
  (let [log (str "INFO: Elapsed time: 42.750s, Critical Path: 12.10s\n"
                 "//projects/alpha:sys_test                                       (cached) PASSED in 0.1s\n"
                 "//projects/beta:malm_verify_test                                         PASSED in 3.2s\n"
                 "//projects/gamma:heavy_test                                              FAILED in 1.4s\n"
                 "//projects/delta:slow_test                                               TIMEOUT in 60.0s\n"
                 "Executed 3 out of 4 tests: 2 tests pass and 2 fail locally.\n")
        s (ci/parse-bazel-summary log)]
    (is (= 2 (:passed s)))
    (is (= 3 (:executed s)))
    (is (= 4 (:total s)))
    (is (= 1 (:cached s)))
    (is (= 2 (:failed s)))
    (is (= ["//projects/gamma:heavy_test" "//projects/delta:slow_test"] (:failed-targets s)))
    (is (= 42.75 (:elapsed-s s)))))

(deftest skip-unchanged-and-alert-verdicts
  (let [now (Instant/parse "2026-12-24T12:00:00Z")
        ok-rec {:rev "aaaa111122223333444455556666777788889999"
                :state :ok :ok? true :config "verify" :targets ["//..."]
                :passed 196 :duration-s 125.0
                :started "2026-12-24T10:00:00Z" :finished "2026-12-24T10:02:05Z"
                :log "/var/lib/prebuild/logs/bazel-ci-aaaa11112222.log"}
        fail-rec (assoc ok-rec :state :failed :ok? false :failed 2
                        :failed-targets ["//projects/segel:a" "//projects/varv:b"])
        stale-rec (assoc ok-rec :finished "2026-12-20T01:00:00Z")
        stuck-rec {:rev (:rev ok-rec) :state :running :started "2026-12-24T05:00:00Z"
                   :log "/var/lib/prebuild/logs/bazel-ci-aaaa11112222.log"}]
    (testing "skip-unchanged? only skips identical passing runs when flag is set"
      (is (true? (ci/skip-unchanged? ok-rec {:rev (:rev ok-rec) :config "verify" :targets ["//..."] :only-if-changed? true})))
      (is (false? (ci/skip-unchanged? ok-rec {:rev (:rev ok-rec) :config "verify" :targets ["//..."] :only-if-changed? false})))
      (is (false? (ci/skip-unchanged? fail-rec {:rev (:rev ok-rec) :config "verify" :targets ["//..."] :only-if-changed? true})))
      (is (false? (ci/skip-unchanged? ok-rec {:rev "bbbb111122223333444455556666777788889999" :config "verify" :targets ["//..."] :only-if-changed? true}))))
    (testing "alert-line returns nil on fresh pass, descriptive message on fail/stale/stuck"
      (is (nil? (ci/alert-line ok-rec now)))
      (is (str/includes? (ci/ok-line ok-rec now) "196 passed"))
      (is (str/includes? (ci/alert-line fail-rec now) "//projects/segel:a"))
      (is (str/includes? (ci/alert-line stale-rec now) "no full verification run"))
      (is (str/includes? (ci/alert-line stuck-rec now) "running since")))
    (testing "doctor-item classifies fresh pass, failure, and stale cache"
      (is (= :ok (:level (ci/doctor-item {:fetched-at "2026-12-24T11:30:00Z" :status ok-rec} now))))
      (is (= :bad (:level (ci/doctor-item {:fetched-at "2026-12-24T11:30:00Z" :status fail-rec} now))))
      (is (= :warn (:level (ci/doctor-item {:fetched-at "2026-12-24T01:00:00Z" :status ok-rec} now)))))))

(deftest no-room-reads-the-builders-answer
  (let [proc (fn [load mb] (str load " 1.00 0.50 2/300 999\nMemTotal:  16000000 kB\nMemAvailable:  " (* mb 1024) " kB\n"))]
    (doseq [[room? status text] [[true nil (proc "0.10" 6000)]
                                 [true {:state :failed} (proc "14.00" 4000)]
                                 [false {:state :running :rev "aaaa"} (proc "0.10" 6000)]
                                 [false nil (proc "14.01" 6000)]
                                 [false nil (proc "28.43" 6000)]
                                 [false nil (proc "0.10" 3999)]
                                 [false nil nil]
                                 [false nil ""]
                                 [false nil "0.10 0.10 0.10 1/2 3\n"]]]
      (is (= room? (nil? (ci/no-room status text))) (pr-str status text)))))

(deftest format-cache-status-renders-metrics
  (let [s (ci/format-cache-status {:CurrSize (* 512 1024 1024)
                                   :UncompressedSize (* 1536 1024 1024)
                                   :MaxSize (* 10 1024 1024 1024)
                                   :NumFiles 420})]
    (is (str/includes? s "512.0 MB"))
    (is (str/includes? s "10.00 GB"))
    (is (str/includes? s "420 items"))
    (is (str/includes? s "3.0x zstd"))))

(defn metrics-text [{:keys [evicted idle hits misses s3-hits s3-misses]}]
  (str (when s3-hits (str "bazel_remote_s3_cache_hits " s3-hits "\n"
                          "bazel_remote_s3_cache_misses " s3-misses "\n"))
       "# TYPE bazel_remote_disk_cache_evicted_bytes_total counter\n"
       "bazel_remote_disk_cache_evicted_bytes_total " evicted "\n"
       "bazel_remote_disk_cache_longest_item_idle_time_seconds " idle "\n"
       "bazel_remote_disk_cache_size_bytes 1.0201088e+09\n"
       "bazel_remote_incoming_requests_total{kind=\"ac\",method=\"get\",status=\"hit\"} " hits "\n"
       "bazel_remote_incoming_requests_total{kind=\"ac\",method=\"get\",status=\"miss\"} " misses "\n"
       "bazel_remote_incoming_requests_total{kind=\"cas\",method=\"get\",status=\"hit\"} 7777\n"))

(deftest cache-verdict-reads-the-servers-metrics
  (doseq [[verdict shown text]
          [[:unknown "no eviction metrics" nil]
           [:unknown "no eviction metrics" ""]
           [:unknown "no eviction metrics" "Endpoint metrics are not enabled on this server.\n"]
           [:no-evictions "no action cache lookups" (metrics-text {:evicted "0" :idle "0" :hits "0" :misses "0"})]
           [:no-evictions "hits 0% of 9" (metrics-text {:evicted "0" :idle "60.5" :hits "0" :misses "9"})]
           [:thrashing "evicted 6.00 GB" (metrics-text {:evicted "6.442450944e+09" :idle "3600.25" :hits "1" :misses "3"})]
           [:thrashing "hits 25% of 4" (metrics-text {:evicted "1" :idle "86399.9" :hits "1" :misses "3"})]
           [:spilling "s3 cold tier hits 30/40" (metrics-text {:evicted "6.442450944e+09" :idle "3600" :hits "1" :misses "3" :s3-hits "30" :s3-misses "10"})]
           [:spilling "s3 cold tier active" (metrics-text {:evicted "1" :idle "60" :hits "1" :misses "3" :s3-hits "0" :s3-misses "0"})]
           [:no-evictions "s3 cold tier hits 1/2" (metrics-text {:evicted "0" :idle "60" :hits "1" :misses "3" :s3-hits "1" :s3-misses "1"})]
           [:healthy "idle 24.0 h" (metrics-text {:evicted "1" :idle "86400" :hits "1" :misses "3"})]
           [:healthy "hits 75% of 1600000" (metrics-text {:evicted "6e+10" :idle "2.592e+05" :hits "1.2e+06" :misses "400000"})]]]
    (let [metrics (ci/parse-cache-metrics text)
          line (ci/format-cache-verdict metrics)]
      (is (= verdict (ci/cache-verdict metrics)) (pr-str text))
      (is (str/includes? line shown))
      (is (= (= :thrashing verdict) (str/starts-with? line "WARNING")) line))))

(def stand-in-bazel
  "Records what a Bazel run sees, then leaves the litter that broke later runs: a
  fixed-name cache and a directory without write permission. The first run also
  leaves a process in its mount namespace, like Bazel's warm server, which the
  second asks to write to /tmp."
  "#!/usr/bin/env bash
[ \"$1\" = test ] || exit 0
printf '{:uid %s :gid %s :tmp %s :args \"%s\"}' \"$(id -u)\" \"$(id -g)\" \"$(ls -A /tmp | wc -l)\" \"$*\" > \"$SEEN\"
mkdir -p /tmp/zig-cache/locked && touch /tmp/zig-cache/locked/f && chmod 500 /tmp/zig-cache/locked
soon() { for _ in {1..1200}; do [ -e \"$1\" ] && return; sleep 0.05; done; return 1; }
if [ -e \"$SERVER.up\" ]; then
  touch \"$SERVER.asked\"; soon \"$SERVER\"
else
  touch \"$SERVER.up\"
  ( soon \"$SERVER.asked\"; touch /tmp/from-server && a=wrote || a=failed; echo $a > \"$SERVER.new\"; mv \"$SERVER.new\" \"$SERVER\" ) > /dev/null 2>&1 &
fi
")

(deftest worker-runs-bazel-in-its-own-empty-tmp
  (let [root (str (fs/create-temp-dir {:dir "/var/tmp" :prefix "builder-ci-test"}))
        src (str root "/src")
        seen (str root "/seen.edn")
        server (str root "/server")
        bazel (str root "/bazel")
        marker (str (fs/create-temp-file {:dir "/tmp" :prefix "builder-ci-test-another-users-file"}))
        id (fn [flag] (parse-long (str/trim (:out (p/shell {:out :string} "id" flag)))))
        git (fn [& args] (apply p/shell {:out :string :err :string} "git" "-c" "user.email=t@t" "-c" "user.name=t" args))]
    (try
      (spit bazel stand-in-bazel)
      (fs/set-posix-file-permissions bazel "rwx------")
      (git "init" "-q" src)
      (git "-C" src "commit" "-q" "--allow-empty" "-m" "one")
      (dotimes [n 2]
        (fs/delete-if-exists seen)
        (let [{:keys [exit out err]} (p/shell {:continue true :out :string :err :string :extra-env {"SEEN" seen "SERVER" server}}
                                              "snabb" (str repo "/desktop/bin/builder-ci") "worker" "--rev" "HEAD"
                                              "--state" (str root "/state") "--git-dir" (str src "/.git")
                                              "--bazel" bazel "--config" "fast")]
          (is (zero? exit) (str "run " n ": " out err))
          (is (= {:uid (id "-u") :gid (id "-g") :tmp 0 :args "test --config=builder-fast //..."}
                 (edn/read-string (slurp seen)))
              (str "run " n))))
      (is (= "wrote\n" (slurp server)) "the first run's server still has a /tmp in the second run")
      (is (fs/exists? marker) "the shared /tmp is left alone")
      (finally
        (fs/delete-if-exists marker)
        (p/shell "chmod" "-R" "u+rwX" root)
        (fs/delete-tree root)))))

(deftest fast-worker-resets-warm-server-only-on-server-errors
  (let [root (str (fs/create-temp-dir {:dir "/var/tmp" :prefix "builder-ci-reset"}))
        src (str root "/src")
        log-calls (str root "/calls")
        bazel (str root "/bazel")
        git (fn [& args] (apply p/shell {:out :string :err :string} "git" "-c" "user.email=t@t" "-c" "user.name=t" args))]
    (try
      (spit bazel (str "#!/usr/bin/env bash\n"
                       "echo \"$1\" >> \"$CALLS\"\n"
                       "if [ \"$1\" = test ]; then exit \"$FAKE_EXIT\"; fi\n"
                       "exit 0\n"))
      (fs/set-posix-file-permissions bazel "rwx------")
      (git "init" "-q" src)
      (git "-C" src "commit" "-q" "--allow-empty" "-m" "one")
      (doseq [[code expect-reset?] [[0 false] [3 false] [36 true] [37 true]]]
        (fs/delete-if-exists log-calls)
        (let [state (str root "/state-" code)
              {:keys [exit out err]} (p/shell {:continue true :out :string :err :string
                                               :extra-env {"CALLS" log-calls "FAKE_EXIT" (str code)}}
                                              "snabb" (str repo "/desktop/bin/builder-ci") "worker" "--rev" "HEAD"
                                              "--state" state "--git-dir" (str src "/.git")
                                              "--bazel" bazel "--config" "fast")
              calls (str/split-lines (str/trim (slurp log-calls)))
              rec (edn/read-string (slurp (str state "/ci/last-fast-run.edn")))]
          (is (= code exit) (str "code " code ": " out err))
          (is (= expect-reset? (boolean (some #{"shutdown"} calls)))
              (str "code " code " calls=" calls))
          (is (= expect-reset? (boolean (:server-reset? rec)))
              (str "code " code " rec=" rec))))
      (finally
        (p/shell "chmod" "-R" "u+rwX" root)
        (fs/delete-tree root)))))

(deftest guix-bazel-lock-repair-preserves-existing-paths-and-repairs-missing
  (let [tmp (str (fs/create-temp-dir {:prefix "guix-bazel-lock-test"}))
        lock (str tmp "/guix-tools.lock.json")
        keep-bin (str tmp "/keep-snabb")
        missing-bin (str tmp "/definitely-missing-pipewire")]
    (try
      (spit keep-bin "#!/bin/sh\n")
      (spit lock (str "{\"snabb\": \"" keep-bin "\", \"pipewire\": \"" missing-bin "\"}\n"))
      (let [{:keys [exit out err]} (p/shell {:continue true :out :string :err :string}
                                            "snabb" (str repo "/desktop/bin/guix-bazel-lock")
                                            "--repair" "--out" lock)
            after (json/parse-string (slurp lock))]
        (is (zero? exit) (str out err))
        (is (= keep-bin (get after "snabb")) "--repair must preserve existing paths verbatim")
        (is (not= missing-bin (get after "pipewire")) "--repair must replace missing paths")
        (is (str/ends-with? (get after "zig") "/bin/zig") "zig path must normalize to /bin/zig, not /lib/zig/zig"))
      (finally
        (fs/delete-tree tmp)))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
