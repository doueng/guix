#!/usr/bin/env snabb
(require '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.string :as str] '[clojure.test :refer [deftest is run-tests]]
         '[clojure.test.check :as tc] '[clojure.test.check.generators :as gen] '[clojure.test.check.properties :as prop])
(load-file (str (fs/path (fs/parent *file*) "../../bin/builder-prebuild")))
(alias 'bp 'builder-prebuild)
(require 'obs.span 'obs.alert)

;; The JVM sets a symlink's time through to its target, so touch -h sets the link's own.
(defn set-link-mtime! [link ms]
  ((requiring-resolve 'babashka.process/shell) "touch" "-h" "-d" (str "@" (/ ms 1000.0)) (str link)))

(def now (java.time.Instant/parse "2026-11-10T12:00:00Z"))
(def rev "a66eefb3964bed2cb9db7a13c0ccbfbdd5cb772c")

(deftest sim-alert-names-a-failed-or-missing-night
  (is (nil? (bp/sim-alert {:at "2026-11-10T04:15:00Z" :ok? true} now)))
  (is (re-find #"never written" (bp/sim-alert nil now)))
  (is (= "sim-hunter: status unreadable on the builder: not a last-run.edn map: sim-hunter: 0 recorded findings in /var/lib/prebuild/sim-hunter"
         (bp/sim-alert (control-loops/parse-sim-status
                        {:exit 0 :err "" :out "sim-hunter: 0 recorded findings in /var/lib/prebuild/sim-hunter\n"}) now))
      "what a builder still running the sim-hunter of 2026-12-18 answers")
  (is (= "sim-hunter: the 2026-11-10T04:15:00Z night failed: free disk 1.0 GB < 2 GB"
         (bp/sim-alert {:at "2026-11-10T04:15:00Z" :ok? false :error "free disk 1.0 GB < 2 GB"} now)))
  (is (re-find #"no nightly since 2026-11-08" (bp/sim-alert {:at "2026-11-08T04:15:00Z" :ok? true} now))))

(deftest parse-status
  (is (= {:rev rev :ok? true} (bp/parse-status (str (pr-str {:rev rev :ok? true}) "\n"))))
  (is (nil? (bp/parse-status "{}")) "an empty status is no status")
  (is (nil? (bp/parse-status "")))
  (is (nil? (bp/parse-status "prebuild: command not found")))
  (is (nil? (bp/parse-status "{:rev")) "a truncated file"))

(deftest alert
  (is (re-find #"no status" (bp/alert nil now)))
  (is (nil? (bp/alert {:rev rev :state :ok :ok? true :started "2026-11-10T03:00:00Z"
                       :finished "2026-11-10T04:00:00Z"} now)))
  (is (nil? (bp/alert {:rev rev :ok? true :finished "2026-11-09T04:00:00Z"
                       :checked "2026-11-10T03:00:00Z"} now))
      "an unchanged revision the nightly skipped")
  (is (= "builder prebuild: a66eefb3964b failed: guix system build; log /l"
         (bp/alert {:rev rev :state :failed :ok? false :started "2026-11-10T03:00:00Z"
                    :error "guix system build" :log "/l"} now)))
  (is (re-find #"failed" (bp/alert {:rev rev :ok? false :error "x" :started "2026-11-10T03:00:00Z"} now))
      "the format before :state")
  (is (nil? (bp/alert {:rev rev :state :running :started "2026-11-10T09:00:00Z"} now)) "still running")
  (is (re-find #"killed or stuck" (bp/alert {:rev rev :state :running :started "2026-11-09T20:00:00Z" :log "/l"} now)))
  (is (re-find #"has not run since 2026-11-08T03:00:00Z"
               (bp/alert {:rev rev :ok? true :finished "2026-11-08T03:00:00Z"} now))))

(deftest plan-notifies-late-and-moves-to-the-newest-commit
  (let [tip "b000000000000000000000000000000000000000"
        failed {:rev rev :state :failed :ok? false :started "2026-11-10T03:00:00Z" :finished "2026-11-10T03:00:10Z" :error "x" :log "/l"}]
    (is (= {:notify? true :advance? true} (select-keys (bp/plan failed now {:tip tip}) [:notify? :advance?]))
        "failed 9 hours ago: notify, and push the tip instead of retrying")
    (is (false? (:notify? (bp/plan (assoc failed :finished "2026-11-10T10:30:00Z") now {:tip tip})))
        "failed 1.5 hours ago: not yet")
    (is (false? (:advance? (bp/plan failed now {:tip rev}))) "the tip is the failed commit: nothing newer to push")
    (is (false? (:advance? (bp/plan failed now {:tip nil}))))
    (is (false? (:advance? (bp/plan {:rev rev :state :running :started "2026-11-10T11:00:00Z"} now {:tip tip}))))
    (is (true? (:advance? (bp/plan {:rev rev :state :ok :ok? true :finished "2026-11-08T04:00:00Z" :checked "2026-11-10T03:00:00Z"} now {:tip tip})))
        "an ok build two days old gives way to the newest commit")
    (is (false? (:advance? (bp/plan {:rev rev :state :ok :ok? true :finished "2026-11-10T04:00:00Z"} now {:tip tip}))))
    (is (= {:notify? false} (select-keys (bp/plan nil now {:unreachable-since "2026-11-10T11:00:00Z"}) [:notify?])))
    (let [p (bp/plan nil now {:unreachable-since "2026-11-10T09:00:00Z"})]
      (is (:notify? p) "unreachable for three hours")
      (is (re-find #"unreachable .* since 2026-11-10T09:00:00Z" (:line p))))))

(deftest error-line-names-what-failed
  (is (= "error: %familiar-os: unbound variable"
         (bp/error-line "$ guix system build\nwarning: channel 'extra' is not trusted\nerror: %familiar-os: unbound variable\nhint: Did you forget\n")))
  (is (nil? (bp/error-line "$ git fetch\nall good\n"))))

(deftest ok-line
  (is (= "builder prebuild: ok, a66eefb3964b built 8h ago, nightly checked 9h ago"
         (bp/ok-line {:rev rev :state :ok :ok? true :finished "2026-11-10T04:00:00Z" :checked "2026-11-10T03:00:00Z"} now)))
  (is (= "builder prebuild: ok, a66eefb3964b built 8h ago"
         (bp/ok-line {:rev rev :ok? true :finished "2026-11-10T04:00:00Z" :checked "2026-11-10T04:00:00Z"} now)))
  (is (= "builder prebuild: building a66eefb3964b, started 3h ago"
         (bp/ok-line {:rev rev :state :running :started "2026-11-10T09:00:00Z"} now))))

(deftest prune-roots-keeps-the-newest
  (let [dir (fs/create-temp-dir)
        target (fs/create-file (fs/path dir "item"))
        revs (for [i (range 5)] (apply str (repeat 40 (char (+ (int \a) i)))))]
    (fs/set-last-modified-time target (java.nio.file.attribute.FileTime/fromMillis 1000))
    (fs/create-dirs (fs/path dir "roots"))
    (doseq [[i rev] (reverse (map-indexed vector revs)) kind ["system" "home"]]
      (let [link (fs/create-sym-link (fs/path dir "roots" (str kind "-" rev)) target)]
        (set-link-mtime! link (* (inc i) 100000))))
    (bp/prune-roots (str (fs/path dir "roots")))
    (is (= (set (for [rev (drop 2 revs) kind ["system" "home"]] (str kind "-" rev)))
           (set (map (comp str fs/file-name) (fs/list-dir (fs/path dir "roots"))))))
    (fs/delete-tree dir)))

(deftest prune-roots-keeps-the-newest-good-build
  (let [dir (fs/create-temp-dir)
        target (fs/create-file (fs/path dir "item"))
        revs (for [i (range 5)] (apply str (repeat 40 (char (+ (int \a) i)))))]
    (doseq [[i rev] (map-indexed vector revs)]
      (let [link (fs/create-sym-link (fs/path dir (str "system-" rev)) target)]
        (set-link-mtime! link (* (inc i) 100000))))
    (fs/delete target)
    (bp/prune-roots (str dir) #{(nth revs 0) (nth revs 1)})
    (is (= (set (map #(str "system-" %) [(nth revs 1) (nth revs 2) (nth revs 3) (nth revs 4)]))
           (set (map (comp str fs/file-name) (fs/list-dir dir))))
        "three failed runs keep the newest good one, not the older good one")
    (fs/delete-tree dir)))

(deftest a-prebuild-stops-early-on-a-full-disk
  (is (nil? (bp/disk-full-error 40e9)))
  (is (= "builder disk full: 7.6 GB free in /tmp, a prebuild needs 25 GB (guix gc --free-space=40G could not free more; see mcron.log)"
         (bp/disk-full-error 7.6e9)))
  (is (= {:free 8160000000 :total 79000000000}
         (bp/parse-df "      Avail         1B-blocks\n 8160000000 79000000000\n")))
  (is (nil? (bp/parse-df "df: /: No such file"))))

(deftest ci-tells-failures-and-recoveries-once
  (let [failed {:state :failed :error "guix home build" :log "/l"}]
    (is (nil? (bp/ci-transition rev {:state :running} nil)) "a running build tells nothing")
    (is (nil? (bp/ci-transition rev nil nil)) "no status yet tells nothing")
    (is (= {:told [rev :failed] :notify? true :line "builder ci: a66eefb3964b failed: guix home build; log /l"}
           (bp/ci-transition rev failed nil)))
    (is (nil? (bp/ci-transition rev failed [rev :failed])) "told once")
    (is (true? (:notify? (bp/ci-transition rev {:state :ok} ["b" :failed]))) "a recovery notifies")
    (is (false? (:notify? (bp/ci-transition rev {:state :ok} ["b" :ok]))) "a success after a success only logs")))

(deftest a-green-build-resolves-the-failure-alerts
  (let [dir (str (fs/create-temp-dir {:prefix "builder-ci-tell-"}))
        sent (atom [])
        old [:builder-ci "b" :failed]]
    (try
      (with-redefs [bp/ci-state dir ; test-hygiene: ok, redirect state dir and stub desktop notification boundary
                    obs.alert/send-desktop! (fn [& args] (swap! sent conj args))]
        (binding [obs.span/*dir* dir]
          (spit (str dir "/alerts.edn") (pr-str {:sent {old 1 [:other] 2}}))
          (is (= [rev :ok] (bp/tell! rev {:state :ok} ["b" :failed] (str dir "/told.edn"))))
          (let [left (:sent (obs.alert/read-state))]
            (is (and (not (contains? left old)) (contains? left [:other])) "the failure alert is resolved, others stay"))
          (is (= 1 (count @sent)) "the recovery is told once")
          (is (= [rev :ok] (read-string (slurp (str dir "/told.edn")))))
          (is (fs/exists? (str dir "/green.edn")))))
      (finally (fs/delete-tree dir)))))

(deftest concise-error-strips-guix-time-machine-prefix
  (let [raw "/run/current-system/profile/bin/guix time-machine -C /var/lib/prebuild/channels.scm -- repl -L modules -- desktop/prebuild.scm --roots /var/lib/prebuild/roots --rev 3892b96878d05c974abec3e333abad08a85998ee --with-builder: guix repl: error: build of `/gnu/store/fzhmfmcqv3l80ppas8qkv7xpar1f5pa7-home.drv', `/gnu/store/x5h0x6s3g54v5ckxgi3hqvyv6w2p1y7f-system.drv' failed"]
    (is (= "guix repl: error: build of home.drv, system.drv failed" (bp/concise-error raw)))
    (is (= "guix home build" (bp/concise-error "guix home build")))))

(deftest only-the-newest-outcome-stands
  (let [seen (atom #{})
        p (prop/for-all [outcomes (gen/vector (gen/tuple (gen/elements ["a" "b" "c"]) (gen/elements [:ok :failed :running])) 1 12)]
            (let [dir (str (fs/create-temp-dir {:prefix "builder-ci-tell-"}))]
              (try
                (with-redefs [bp/ci-state dir ; test-hygiene: ok, redirect state dir and stub desktop notification boundary
                              obs.alert/send-desktop! (fn [& _])]
                  (binding [obs.span/*dir* dir]
                    (with-out-str (reduce (fn [prev [r state]]
                                            (or (bp/tell! r {:state state :error "x"} prev (str dir "/told.edn")) prev))
                                          nil outcomes))
                    (let [[_ state] (last (remove #(= :running (second %)) outcomes))
                          open (set (keys (:sent (obs.alert/read-state))))]
                      (swap! seen conj state)
                      (= open (if (= :failed state) #{:builder-ci} #{})))))
                (finally (fs/delete-tree dir)))))
        res (tc/quick-check 100 p :seed (or (some-> (System/getenv "PROP_SEED") parse-long) (System/currentTimeMillis)))]
    (is (:pass? res) (pr-str (select-keys res [:seed :shrunk])))
    (is (every? @seen [:ok :failed]))))

(deftest a-builder-without-a-night-keeps-when-it-was-first-seen
  (let [at #(.plusSeconds now (* 3600 %))
        seen (atom #{})
        p (prop/for-all [polls (gen/vector (gen/frequency [[4 (gen/return nil)] [1 (gen/return {:at "x" :ok? true})]]) 1 12)]
            (let [entry (reduce-kv (fn [prev i run] (bp/sim-status-entry prev run (at i))) nil (vec polls))
                  missing (count (take-while nil? (rseq (vec polls))))]
              (swap! seen conj (pos? missing))
              (= (:missing-since entry) (when (pos? missing) (str (at (- (count polls) missing)))))))
        res (tc/quick-check 200 p :seed (or (some-> (System/getenv "PROP_SEED") parse-long) (System/currentTimeMillis)))]
    (is (:pass? res) (pr-str (select-keys res [:seed :shrunk])))
    (is (= #{true false} @seen))))

(deftest the-hourly-check-resolves-what-recovered
  (is (= [:builder-unreachable :prebuild] (bp/resolved-keys {:rev rev :state :ok :ok? true} false)))
  (is (= [:builder-unreachable] (bp/resolved-keys {:rev rev :state :running} false)) "a running build has not recovered yet")
  (is (= [:builder-unreachable] (bp/resolved-keys {:rev rev :state :failed :ok? false} false)))
  (is (= [] (bp/resolved-keys nil true)) "an unreachable builder resolves nothing"))

(deftest pins-of-reads-the-lock-at-a-revision
  (let [pins (into {} (bp/pins-of ["jj" "--ignore-working-copy"] "@-"))
        lock (bp/lock-text-of ["jj" "--ignore-working-copy"] "@-")
        named (set (map second (re-seq #"\(checkout \(name \"([^\"]+)\"\)" (or lock ""))))]
    (is (string? lock))
    (is (= named (set (keys pins))))
    (is (every? #(re-matches #"[0-9a-f]{40}" %) (vals pins))))
  (is (empty? (bp/pins-of ["jj" "--ignore-working-copy"] "root()")) "a revision before the lock pins nothing"))

(deftest pin-cooldown-batches-rapid-bumps
  (is (true? (bp/pin-due? nil now)))
  (is (false? (bp/pin-due? (- (.toEpochMilli now) (* 10 60 1000)) now)))
  (is (true? (bp/pin-due? (- (.toEpochMilli now) (* 61 60 1000)) now))))

(deftest stale-remote-refs-finds-only-orphaned-checkouts-and-channels
  (let [refs ["refs/heads/prebuild"
              "refs/heads/pins-lock"
              "refs/heads/checkout-segel"
              "refs/heads/checkout-vela"
              "refs/heads/channel-nixpkgs-bridge"
              "refs/heads/channel-local"]]
    (is (= ["refs/heads/channel-nixpkgs-bridge" "refs/heads/checkout-vela"]
           (bp/stale-remote-refs refs ["segel"] ["local"])))))

(deftest warm-candidates-diffs-and-excludes-build-sources
  (let [prev ["/gnu/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-glibc-2.39"]
        next-items ["/gnu/store/aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa-glibc-2.39"
                    "/gnu/store/bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb-segel-0.1.0"
                    "/gnu/store/cccccccccccccccccccccccccccccccc-linux-source-asahi-7.3.7-1-checkout"
                    "/gnu/store/dddddddddddddddddddddddddddddddd-foo-1.0-source"
                    "/gnu/store/bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb-segel-0.1.0"]]
    (is (= ["/gnu/store/bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb-segel-0.1.0"]
           (bp/warm-candidates prev next-items)))))

(deftest debounce-ready-waits-until-quiet
  (is (false? (bp/debounce-ready? nil 10000 5000)))
  (is (false? (bp/debounce-ready? 8000 10000 5000)))
  (is (true? (bp/debounce-ready? 4000 10000 5000))))

(deftest prune-roots-preserves-hot-input-roots
  (let [dir (fs/create-temp-dir)
        target (fs/create-file (fs/path dir "item"))
        revs (for [i (range 5)] (apply str (repeat 40 (char (+ (int \a) i)))))]
    (fs/create-sym-link (fs/path dir "hot-linux-source") target)
    (fs/create-sym-link (fs/path dir "hot-linux-kernel") target)
    (fs/create-sym-link (fs/path dir "hot-linux-kernel-module-builder") target)
    (doseq [[i r] (map-indexed vector revs)]
      (let [link (fs/create-sym-link (fs/path dir (str "system-" r)) target)]
        (set-link-mtime! link (* (inc i) 100000))))
    (bp/prune-roots (str dir) (constantly false) (first revs))
    (is (fs/exists? (fs/path dir "hot-linux-source")) "hot-* roots have no rev suffix and are kept")
    (is (fs/exists? (fs/path dir "hot-linux-kernel")))
    (is (fs/exists? (fs/path dir "hot-linux-kernel-module-builder")))
    (is (fs/exists? (fs/path dir (str "system-" (first revs)))) "an explicitly protected retry rev survives pruning")
    (is (not (fs/exists? (fs/path dir (str "system-" (second revs))))))
    (fs/delete-tree dir)))

(deftest stale-files-and-ci-log-rotation
  (let [now-ms 1000000000000
        old-ms (- now-ms (* 20 24 3600 1000))
        fresh-ms (- now-ms (* 2 24 3600 1000))]
    (is (= ["a"] (bp/stale-files [["a" old-ms] ["b" fresh-ms] ["c" (+ fresh-ms 1000)]] 2 (- now-ms (* 14 24 3600 1000)))))
    (is (= [] (bp/stale-files [["a" old-ms] ["b" old-ms]] 2 (- now-ms (* 14 24 3600 1000))))
        "keeps at least keep-min newest even when older than cutoff")))

(deftest record-pins-commit-and-resolve-build-spec
  (let [d (fs/create-temp-dir)
        pins-dir (str d "/pins.git")
        g-rev (apply str (repeat 40 "1"))
        lock "(checkout (name \"segel\") (commit \"2222222222222222222222222222222222222222\") (sha256 \"0000000000000000000000000000000000000000000000000000\"))\n"
        id1 (bp/record-pins-commit! g-rev lock ["segel" "tern"] pins-dir)
        id2 (bp/record-pins-commit! g-rev lock ["tern" "segel"] pins-dir)
        spec (bp/resolve-build-spec (str pins-dir "/.git") id1)]
    (is (re-matches #"[0-9a-f]{40}" id1))
    (is (= id1 id2) "identical content does not create a duplicate pins commit")
    (is (= g-rev (:guix-rev spec)))
    (is (= lock (:lock-text spec)))
    (is (= ["segel" "tern"] (:changed spec)))
    (fs/delete-tree d)))

(defn git-out [dir & args]
  (str/trim (:out (apply p/shell {:dir (str dir) :out :string :err :string} "git" args))))

(def gen-lock
  "checkouts.lock at the pushed commit: absent, only comments (all projects in the repo), or with a pin."
  (gen/elements [nil ";; every project lives in projects/\n"
                 "(checkout (name \"segel\") (commit \"2222222222222222222222222222222222222222\") (sha256 \"0\"))\n"]))

(deftest the-builder-builds-the-last-pushed-commit
  (let [d (fs/create-temp-dir)
        src (str d "/src")
        _ (do (fs/create-dirs src) (git-out src "init" "-q" "-b" "master"))
        tree (git-out src "write-tree")
        revs (vec (for [n (range 3)]
                    (git-out src "-c" "user.name=t" "-c" "user.email=t@localhost" "commit-tree" "-m" (str n) tree)))
        ;; Counts a push with a lock followed by one without, which once left pins-lock behind.
        reached (atom 0)
        runs (atom 0)
        promise (prop/for-all [pushes (gen/vector (gen/tuple (gen/elements revs) gen-lock) 1 5)]
                  (let [run (str d "/" (swap! runs inc))
                        remote (str run "/guix.git")
                        push (fn [git-dir refspec] (git-out src (str "--git-dir=" git-dir) "push" "--force" "--quiet" remote refspec))]
                    (fs/create-dirs run)
                    (git-out run "init" "-q" "--bare" remote)
                    (when (some (fn [[[_ a] [_ b]]] (and a (nil? b))) (partition 2 1 pushes)) (swap! reached inc))
                    (every? (fn [[rev lock]]
                              (let [id (bp/push-build! push (str src "/.git") rev lock [] (str run "/pins.git"))
                                    picked (bp/pushed-rev remote)]
                                (and (= id picked)
                                     (= {:guix-rev rev :lock-text lock}
                                        (select-keys (bp/resolve-build-spec remote picked) [:guix-rev :lock-text])))))
                            pushes)))
        result (tc/quick-check 25 promise :seed (or (some-> (System/getenv "PROP_SEED") parse-long) (System/currentTimeMillis)))]
    (is (:pass? result) (pr-str (select-keys result [:seed :shrunk])))
    (is (pos? @reached) "no case pushed without a lock after one with a lock")
    (fs/delete-tree d)))

(deftest manifests-finds-top-level-manifests-dir
  (let [d (fs/create-temp-dir)]
    (fs/create-dirs (fs/path d "manifests"))
    (spit (str d "/manifests/zig-perf.scm") "()")
    (is (= ["manifests/zig-perf.scm"] (map str (bp/manifests (str d)))))
    (is (= "manifest-zig-perf" (bp/manifest-root (first (bp/manifests (str d))))))
    (fs/delete-tree d)))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
