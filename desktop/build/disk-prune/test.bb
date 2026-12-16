#!/usr/bin/env snabb
;; disk-prune (desktop/bin/disk-prune, desktop/lib/disk_prune.clj) on a made-up
;; home: what it frees, what it spares, and that -n frees nothing.
(require '[babashka.classpath :as classpath] '[babashka.fs :as fs] '[babashka.process :as p]
         '[clojure.string :as str])
(def root (str (fs/parent (fs/parent (fs/parent (fs/parent (fs/real-path *file*)))))))
(classpath/add-classpath (str root "/desktop/lib"))
(require '[disk-prune :as dp])

(def day (* 24 3600 1000))
(def now (System/currentTimeMillis))
(def failures (atom 0))
(defn check [what ok?] (println (if ok? "ok  " "FAIL") what) (when-not ok? (swap! failures inc)))

(defn home! []
  (let [h (str (fs/create-temp-dir {:prefix "disk-prune-test"}))
        put! (fn [rel kb age-days]
               (let [f (fs/path h rel)]
                 (fs/create-dirs (fs/parent f))
                 (spit (str f) (apply str (repeat (* kb 1024) "x")))
                 (fs/set-last-modified-time f (fs/millis->file-time (- now (* age-days day))))))
        age! (fn [rel age-days]
               (fs/set-last-modified-time (fs/path h rel) (fs/millis->file-time (- now (* age-days day)))))]
    ;; Zig caches: big and idle, big and busy, small; the global one keeps p/.
    (put! "projects/big/.zig-cache/o/a" 600 1) (put! "projects/big/.zig-cache/h/m" 10 1)
    (doseq [d ["projects/big/.zig-cache/o" "projects/big/.zig-cache/h" "projects/big/.zig-cache"]] (age! d 1))
    (put! ".local/share/varv/super/workspaces/T1-1/.zig-cache/o/a" 600 1)
    (doseq [d [".local/share/varv/super/workspaces/T1-1/.zig-cache/o"
               ".local/share/varv/super/workspaces/T1-1/.zig-cache"]] (age! d 1))
    (put! "projects/busy/.zig-cache/o/a" 600 0)
    (put! "projects/small/.zig-cache/o/a" 10 1) (age! "projects/small/.zig-cache/o" 1) (age! "projects/small/.zig-cache" 1)
    (put! ".cache/zig/o/a" 600 1) (put! ".cache/zig/p/pkg/build.zig" 10 1)
    (doseq [d [".cache/zig/o" ".cache/zig/p/pkg" ".cache/zig/p" ".cache/zig"]] (age! d 1))
    ;; ~/.cache: an old one, a fresh one, an old one too small, and old guix.
    (put! ".cache/old-eval/x" 600 40) (age! ".cache/old-eval" 40)
    (put! ".cache/fresh/x" 600 40) (put! ".cache/fresh/y" 1 2)
    (put! ".cache/tiny/x" 4 40) (age! ".cache/tiny" 40)
    (put! ".cache/guix/checkouts/x" 600 40) (age! ".cache/guix/checkouts" 40) (age! ".cache/guix" 40)
    ;; Librarian checkouts: one fetched 90 days ago, one today.
    (put! ".cache/checkouts/github.com/a/old/.git/FETCH_HEAD" 1 90)
    (put! ".cache/checkouts/github.com/a/new/.git/FETCH_HEAD" 1 0)
    h))

;; The real rules with caps a test can reach: 500 kB for zig, the rest as is
;; but 100 kB for an idle cache.
(def rules (mapv #(case (:id %) :zig (assoc % :cap 500000) :idle-cache (assoc % :min-bytes 100000) %) dp/rules))

(let [h (home!)
      steps (dp/plan rules (dp/facts h rules now))
      planned (set (map #(str/replace (:path %) (str h "/") "") steps))]
  (check "it frees the idle zig caches over the cap, an idle ~/.cache entry and an unfetched checkout"
         (= #{"projects/big/.zig-cache" ".local/share/varv/super/workspaces/T1-1/.zig-cache"
              ".cache/zig" ".cache/old-eval" ".cache/checkouts/github.com/a/old"} planned))
  (check "zig caches are wiped, the rest deleted"
         (= {:wipe 3 :delete 2} (frequencies (map :action steps))))
  (let [r (p/sh {:extra-env {"HOME" h}} (str root "/desktop/bin/disk-prune") "-n" "--no-generations")]
    (check "-n lists and frees nothing" (and (zero? (:exit r)) (str/includes? (:out r) "would delete")
                                              (fs/exists? (fs/path h ".cache/checkouts/github.com/a/old")))))
  (let [done (mapv #(dp/apply! rules %) steps)]
    (check "every step succeeds" (not-any? :error done))
    (check "a wiped zig cache stays, empty" (and (fs/exists? (fs/path h "projects/big/.zig-cache"))
                                                 (empty? (fs/list-dir (fs/path h "projects/big/.zig-cache")))))
    (check "the global zig cache keeps its fetched packages (p/)"
           (= ["p"] (map fs/file-name (fs/list-dir (fs/path h ".cache/zig")))))
    (check "busy, small, fresh, tiny, guix and the fetched checkout stay"
           (every? #(fs/exists? (fs/path h %)) ["projects/busy/.zig-cache/o/a" "projects/small/.zig-cache/o/a" ".cache/fresh/x"
                                                ".cache/tiny/x" ".cache/guix/checkouts/x" ".cache/checkouts/github.com/a/new"]))
    (check "the old entries are gone" (not-any? #(fs/exists? (fs/path h %)) [".cache/old-eval" ".cache/checkouts/github.com/a/old"])))
  (fs/delete-tree h))

(if (pos? @failures) (do (println @failures "failed") (System/exit 1)) (println "all passed"))
