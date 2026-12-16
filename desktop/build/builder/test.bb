#!/usr/bin/env snabb
(require '[babashka.fs :as fs] '[clojure.test :refer [deftest is run-tests]])
(load-file (str (fs/path (fs/parent *file*) "../../bin/builder-prebuild")))
(alias 'bp 'builder-prebuild)

(def now (java.time.Instant/parse "2026-11-10T12:00:00Z"))
(def rev "a66eefb3964bed2cb9db7a13c0ccbfbdd5cb772c")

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
        (java.nio.file.Files/setAttribute link "basic:lastModifiedTime"
                                          (java.nio.file.attribute.FileTime/fromMillis (* (inc i) 100000))
                                          (into-array java.nio.file.LinkOption [java.nio.file.LinkOption/NOFOLLOW_LINKS]))))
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
        (java.nio.file.Files/setAttribute link "basic:lastModifiedTime"
                                          (java.nio.file.attribute.FileTime/fromMillis (* (inc i) 100000))
                                          (into-array java.nio.file.LinkOption [java.nio.file.LinkOption/NOFOLLOW_LINKS]))))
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

(deftest the-hourly-check-resolves-what-recovered
  (is (= [:builder-unreachable :prebuild] (bp/resolved-keys {:rev rev :state :ok :ok? true} false)))
  (is (= [:builder-unreachable] (bp/resolved-keys {:rev rev :state :running} false)) "a running build has not recovered yet")
  (is (= [:builder-unreachable] (bp/resolved-keys {:rev rev :state :failed :ok? false} false)))
  (is (= [] (bp/resolved-keys nil true)) "an unreachable builder resolves nothing"))

(deftest pins-of-reads-the-lock-at-a-revision
  (let [pins (into {} (bp/pins-of ["jj" "--ignore-working-copy"] "@-"))]
    (is (= #{"ane-d" "eko" "second-brain" "segel" "skal" "snabb" "socratic" "tern"} (set (keys pins))))
    (is (every? #(re-matches #"[0-9a-f]{40}" %) (vals pins))))
  (is (empty? (bp/pins-of ["jj" "--ignore-working-copy"] "root()")) "a revision before the lock pins nothing"))

(deftest pin-cooldown-batches-rapid-bumps
  (is (true? (bp/pin-due? nil now)))
  (is (false? (bp/pin-due? (- (.toEpochMilli now) (* 10 60 1000)) now)))
  (is (true? (bp/pin-due? (- (.toEpochMilli now) (* 61 60 1000)) now))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
