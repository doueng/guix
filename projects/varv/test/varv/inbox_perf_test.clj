(ns varv.inbox-perf-test
  "What keeps the Inbox quick to open (T333): every view reads the
  controller's sections, so building them stays linear in the threads,
  Workers, asks and replies, and the header's source version is not rehashed
  while the source is unchanged. The ^:perf tests hold the time budgets;
  snabb test leaves them to snabb test:perf, since a loaded machine fails
  them (T436)."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [varv.hermetic :as hermetic]
            [varv.super.model :as model]
            [varv.version :as version]
            [clojure.edn :as edn]
            [clojure.test :refer [deftest is use-fixtures]]))

(use-fixtures :once hermetic/fixture)

(defn- big-state
  "N threads, each with three Workers, two asks and a reply, a third of them
  archived and some with an open stopped ask."
  [n]
  (let [ids (range 1 (inc n))]
    (merge model/empty-state
           {:threads (into {} (for [i ids :let [t (str "T" i)]]
                                [t {:id t :title (str "thread " i) :worker (str "W" (* 3 i)) :history [(str "W" (- (* 3 i) 2)) (str "W" (- (* 3 i) 1))]
                                    :milestone-seq (* 10 i) :read-seq (if (even? i) (* 10 i) 0)
                                    :resolved-at (when (zero? (mod i 3)) (* 10 i)) :summary "s"}]))
            :workers (into {} (for [i ids k (range 3) :let [w (str "W" (- (* 3 i) k))]]
                                [w {:id w :thread (str "T" i) :state (if (zero? k) (if (zero? (mod i 5)) :working :done) :done)}]))
            :asks (into {} (for [i ids k (range 2) :let [a (str "a" (+ (* 2 i) k))]]
                             [a {:id a :thread (str "T" i) :worker (str "W" (* 3 i)) :seq (+ (* 10 i) k) :text "?"
                                 :state (if (and (zero? k) (zero? (mod i 5))) :open :answered) :stopped true}]))
            :replies (into {} (for [i ids :let [r (str "r" i)]]
                                [r {:id r :thread (str "T" i) :seq (* 10 i) :state :handled}]))})))

(defn- median-ms [f]
  (f)
  (let [ts (sort (for [_ (range 5)] (let [t (System/nanoTime)] (f) (/ (- (System/nanoTime) t) 1e6))))]
    (nth ts 2)))

(deftest sections-of-600-threads-list-every-thread
  (is (= 600 (count (mapcat :threads (model/sections (big-state 600)))))))

(deftest ^:perf sections-of-600-threads-build-within-budget
  (let [st (big-state 600)
        ms (median-ms #(doall (model/sections st)))]
    (is (< ms 80) (format "model/sections over 600 threads took %.0f ms, budget 80" ms))))

(defn- source-tree
  "A source tree of 200 files under a temp root, with src/varv/a.clj to change:
  {:root :file :fresh}, where (fresh) fingerprints it in a new process, as a new
  Tern or CLI does, and returns [version ms]."
  []
  (let [root (fs/create-temp-dir {:prefix "varv-version"})
        src (fs/create-dirs (fs/path root "src" "varv"))
        f (str (fs/path src "a.clj"))
        cache (str (fs/create-temp-dir {:prefix "varv-cache"}))]
    (spit (str (fs/path root "bb.edn")) "{}")
    (doseq [i (range 200)] (spit (str (fs/path src (str "f" i ".clj"))) (apply str (repeat 2000 "(x)\n"))))
    (spit f "(ns a)")
    {:root root :file f
     :fresh #(edn/read-string
              (:out (p/shell {:out :string :dir (str version/root) :extra-env {"XDG_CACHE_HOME" cache}}
                             "snabb" "-cp" "src" "-e"
                             (format "(require 'varv.version) (let [t (System/nanoTime) v (varv.version/fingerprint %s)] (prn [v (/ (- (System/nanoTime) t) 1e6)]))"
                                     (pr-str (str root))))))}))

(deftest the-source-version-is-hashed-again-only-when-a-file-changes
  (let [{:keys [root file fresh]} (source-tree)
        v1 (version/fingerprint root)]
    (is (= v1 (version/fingerprint root)))
    (is (= v1 (first (fresh))) "the first new process hashes")
    (is (= v1 (first (fresh))) "the next reads the last hash")
    (spit file "(ns a) ;; changed")
    (is (not= v1 (version/fingerprint root)) "a changed file changes the version")
    (is (not= v1 (first (fresh))) "also in a new process that has the old hash cached")))

(deftest ^:perf an-unchanged-source-is-fingerprinted-within-budget
  (let [{:keys [root fresh]} (source-tree)
        _ (version/fingerprint root)
        warm (median-ms #(version/fingerprint root))
        _ (fresh)
        [_ ms] (fresh)]
    (is (< warm 50) (format "an unchanged source took %.0f ms to fingerprint, budget 50" warm))
    (is (< ms 50) (format "a new process took %.0f ms to fingerprint an unchanged source, budget 50" ms))))
