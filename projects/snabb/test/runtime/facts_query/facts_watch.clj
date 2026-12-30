(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.edn :as edn]
         '[clojure.java.io :as io]
         '[clojure.string :as str]
         '[clojure.test.check :as tc]
         '[clojure.test.check.generators :as gen]
         '[clojure.test.check.properties :as prop])

(def this-file *file*)
(def watched-pool [:watch/a :watch/b :watch/c])
(def noise-pool [:noise/x :noise/y :noise/z :noise/w])
(def late-attr :watch/late)

(defn run-watch-child [sdir sock out-path]
  (let [watch-attrs (into #{late-attr :sync/ready :sync/barrier :sync/hold :sync/done} watched-pool)
        received (atom [])
        ready-sent (atom false)
        in-rd (io/reader System/in)
        stats (snabb.facts/watch
               {:dir sdir :sock sock :attrs watch-attrs :stats true}
               (fn [d]
                 (case (:a d)
                   :sync/ready
                   (when (compare-and-set! ready-sent false true)
                     (println "watch: ready")
                     (flush))

                   :sync/barrier
                   (do
                     (println (str "watch: barrier " (:v d)))
                     (flush))

                   :sync/hold
                   (do
                     ;; Pause inside callback until parent signals on stdin so :seal commits and seals unseen datoms.
                     (println (str "watch: hold " (:v d)))
                     (flush)
                     (.readLine in-rd))

                   :sync/done
                   (do
                     (println "watch: done")
                     (flush))

                   (swap! received conj (select-keys d [:e :a :v :tx])))))]
    (spit out-path (pr-str {:received @received :stats stats}))))

(defn wait-line [rd expected timeout-ms]
  (loop [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (let [rem (max 1 (- deadline (System/currentTimeMillis)))
          line (deref (future (.readLine rd)) rem ::timeout)]
      (cond
        (= line expected) true
        (= line ::timeout) false
        (nil? line) false
        :else (recur deadline)))))

(defn wait-ready [daemon]
  (let [rd (io/reader (:out daemon))
        line (deref (future (.readLine rd)) 30000 ::timeout)]
    (when-not (= "factd: ready" line)
      (p/destroy daemon)
      (let [done (deref daemon 2000 nil)]
        (throw (ex-info (if (= ::timeout line)
                          "factd did not print ready line within 30 s"
                          "factd exited before ready line")
                        {:line line :exit (:exit done) :err (:err done)}))))))

(defn with-factd [factd-bin f]
  (let [root (str (fs/create-temp-dir {:prefix "snabb-facts-watch-"}))
        sdir (str root "/state")
        rdir (str root "/run")
        _ (fs/create-dirs sdir)
        _ (fs/create-dirs rdir)
        daemon (p/process [factd-bin "serve" "--dir" sdir "--runtime-dir" rdir]
                          {:err :string})]
    (try
      (wait-ready daemon)
      (f {:root root :dir sdir :rdir rdir :sock (str rdir "/factd.sock")
          :stop! (fn []
                   (p/destroy daemon)
                   (deref daemon 5000 nil))})
      (finally
        (p/destroy daemon)
        (deref daemon 5000 nil)
        (fs/delete-tree root)))))

(def entities
  (mapv #(snabb.facts/entity-id "watch-test" (str "e" %)) (range 4)))

(def sync-entity (snabb.facts/entity-id "watch-test" "sync"))

(def cmd-gens
  {:ring-auto   (gen/let [e-idx (gen/choose 0 3)
                          a-idx (gen/choose 0 2)
                          noise-n (gen/choose 2 18)]
                  [:ring-auto e-idx a-idx noise-n])
   :ring-manual (gen/let [e-idx (gen/choose 0 3)
                          a-idx (gen/choose 0 2)
                          batch-n (gen/choose 1 4)
                          noise-n (gen/choose 2 15)]
                  [:ring-manual e-idx a-idx batch-n noise-n])
   :emit-sync   (gen/let [e-idx (gen/choose 0 3)
                          a-idx (gen/choose 0 2)
                          noise-n (gen/choose 1 12)]
                  [:emit-sync e-idx a-idx noise-n])
   :seal        (gen/return [:seal])
   :forget      (gen/let [e-idx (gen/choose 0 3)]
                  [:forget e-idx])
   :late-attr   (gen/let [e-idx (gen/choose 0 3)]
                  [:late-attr e-idx])})

(def gen-case
  ;; Vary active action subsets and weights per trial so seals, forgets, and ring modes do not average out.
  (gen/let [extra-active (gen/set (gen/elements (keys cmd-gens)))
            active (gen/return (into #{:ring-auto :ring-manual :seal :forget :late-attr} extra-active))
            weights (gen/vector (gen/choose 1 6) (count active))
            n (gen/frequency [[2 (gen/choose 6 10)] [2 (gen/choose 11 18)] [1 (gen/choose 19 24)]])
            cmds (gen/vector (gen/frequency (mapv (fn [w k] [w (cmd-gens k)]) weights (vec active))) n)]
    cmds))

(def reach (atom #{}))

(defn run-trial [factd-bin snabb-bin cmds]
  (with-factd factd-bin
    (fn [{:keys [root dir rdir sock stop!]}]
      (let [out-path (str root "/watch-out.edn")
            child (p/process [snabb-bin this-file "--watch" dir sock out-path]
                             {:err :string})
            child-out (io/reader (:out child))
            child-in (io/writer (:in child))
            ready-fut (future (.readLine child-out))]
        (try
          ;; Handshake via single reader future + deref timeout (no Thread/sleep) until child subscribes.
          (loop [attempt 0]
            (snabb.facts/emit-sync! sock [{:e sync-entity :a :sync/ready :v attempt :op :assert}])
            (let [line (deref ready-fut 50 ::waiting)]
              (cond
                (= line "watch: ready") true
                (not= line ::waiting) (throw (ex-info "unexpected child line before ready"
                                                       {:line line :err (:err (deref child 1000 nil))}))
                (>= attempt 200) (throw (ex-info "watcher child failed to become ready" {}))
                :else (recur (inc attempt)))))

          (let [r-auto (snabb.facts/ring-open (str rdir "/rings/auto.ring") 1 {:wake true :sock sock})
                r-manual (snabb.facts/ring-open (str rdir "/rings/manual.ring") 2 {:wake :manual :sock sock})
                expected (atom [])
                expected-by-chan (atom {:auto [] :manual [] :sync []})
                total-emitted (atom 0)
                next-val (atom 1)]
            (try
              (doseq [cmd cmds]
                (case (first cmd)
                  :ring-auto
                  (let [[_ e-idx a-idx noise-n] cmd
                        e (nth entities e-idx)
                        a (nth watched-pool a-idx)
                        v (swap! next-val inc)]
                    (dotimes [ni noise-n]
                      (assert (snabb.facts/ring-push! r-auto e (nth noise-pool (mod ni 4)) (+ 100000 ni)))
                      (swap! total-emitted inc))
                    (assert (snabb.facts/ring-push! r-auto e a v))
                    (swap! total-emitted inc)
                    (swap! expected conj [e a v])
                    (swap! expected-by-chan update :auto conj [e a v])
                    (swap! reach conj :ring-wake-auto :noise-skipped))

                  :ring-manual
                  (let [[_ e-idx a-idx batch-n noise-n] cmd
                        e (nth entities e-idx)
                        a (nth watched-pool a-idx)]
                    (dotimes [ni noise-n]
                      (assert (snabb.facts/ring-push! r-manual e (nth noise-pool (mod ni 4)) (+ 200000 ni)))
                      (swap! total-emitted inc))
                    (dotimes [_ batch-n]
                      (let [v (swap! next-val inc)]
                        (assert (snabb.facts/ring-push! r-manual e a v))
                        (swap! total-emitted inc)
                        (swap! expected conj [e a v])))
                    (swap! expected-by-chan update :manual into (take-last batch-n @expected))
                    (assert (true? (snabb.facts/ring-wake! r-manual)))
                    (swap! reach conj :ring-wake-manual))

                  :emit-sync
                  (let [[_ e-idx a-idx noise-n] cmd
                        e (nth entities e-idx)
                        a (nth watched-pool a-idx)
                        v (swap! next-val inc)
                        batch (conj (vec (for [ni (range noise-n)]
                                           {:e e :a (nth noise-pool (mod ni 4)) :v (+ 300000 ni) :op :assert}))
                                    {:e e :a a :v v :op :assert})]
                    (snabb.facts/emit-sync! sock batch)
                    (swap! total-emitted + (count batch))
                    (swap! expected conj [e a v])
                    (swap! expected-by-chan update :sync conj [e a v]))

                  :seal
                  (let [e0 (nth entities 0)
                        hv (swap! next-val inc)]
                    (snabb.facts/emit-sync! sock [{:e sync-entity :a :sync/hold :v hv :op :assert}])
                    (swap! total-emitted inc)
                    (assert (wait-line child-out (str "watch: hold " hv) 10000) "child did not enter hold before seal")
                    (try
                      ;; Commit unseen datoms and seal while child is paused so scanSinceSeq must cross into the sealed segment.
                      (let [sv1 (swap! next-val inc)
                            sv2 (swap! next-val inc)
                            hv1 (swap! next-val inc)]
                        (snabb.facts/emit-sync! sock
                                                [{:e e0 :a (nth noise-pool 0) :v 400001 :op :assert}
                                                 {:e e0 :a (nth watched-pool 1) :v sv1 :op :assert}
                                                 {:e e0 :a (nth noise-pool 1) :v 400002 :op :assert}
                                                 {:e e0 :a (nth watched-pool 2) :v sv2 :op :assert}])
                        (swap! total-emitted + 4)
                        (swap! expected conj [e0 (nth watched-pool 1) sv1] [e0 (nth watched-pool 2) sv2])
                        (swap! expected-by-chan update :sync conj [e0 (nth watched-pool 1) sv1] [e0 (nth watched-pool 2) sv2])
                        (snabb.facts/seal! sock)
                        (assert (snabb.facts/ring-push! r-auto e0 (nth watched-pool 0) hv1))
                        (swap! total-emitted inc)
                        (swap! expected conj [e0 (nth watched-pool 0) hv1])
                        (swap! expected-by-chan update :auto conj [e0 (nth watched-pool 0) hv1]))
                      (finally
                        (.write child-in "go\n")
                        (.flush child-in))))

                  :forget
                  (let [[_ e-idx] cmd
                        e (nth entities e-idx)
                        bv (swap! next-val inc)]
                    ;; Flush in-flight watched datoms before forgetting so model and async child agree on pre-forget visibility.
                    (snabb.facts/emit-sync! sock [{:e sync-entity :a :sync/barrier :v bv :op :assert}])
                    (swap! total-emitted inc)
                    (assert (wait-line child-out (str "watch: barrier " bv) 10000) "barrier timed out before forget")
                    (snabb.facts/forget! sock e)
                    (swap! reach conj :forget-entity))

                  :late-attr
                  (let [[_ e-idx] cmd
                        e (nth entities e-idx)
                        v (swap! next-val inc)]
                    (assert (snabb.facts/ring-push! r-auto e late-attr v))
                    (swap! total-emitted inc)
                    (swap! expected conj [e late-attr v])
                    (swap! expected-by-chan update :auto conj [e late-attr v]))))

              (snabb.facts/emit-sync! sock [{:e sync-entity :a :sync/done :v 1 :op :assert}])
              (swap! total-emitted inc)
              (assert (wait-line child-out "watch: done" 10000) "watcher child did not receive :sync/done")
              (finally
                (snabb.facts/ring-close! r-auto)
                (snabb.facts/ring-close! r-manual)))

            ;; Closing factd triggers clean EOF on the subscribe socket so watch returns its stats map.
            (stop!)
            (let [cres (deref child 10000 ::timeout)]
              (assert (and (map? cres) (zero? (:exit cres))) (str "watcher child failed: " (pr-str cres)))
              (let [{:keys [received stats]} (edn/read-string (slurp out-path))
                    got-eav (mapv (juxt :e :a :v) received)
                    want @expected
                    txs (mapv :tx received)]
                (assert (map? stats) (str "expected stats map, got " (pr-str stats)))
                (when (pos? (:sealed-spillovers stats)) (swap! reach conj :sealed-spillover))
                (when (>= (:dict-refreshes stats) 2) (swap! reach conj :dict-refresh))
                (let [strict-tx? (every? true? (map < txs (rest txs)))
                      multiset-match? (= (frequencies want) (frequencies got-eav))
                      ;; Independent producer channels (auto ring, manual ring, sync RPC) may interleave,
                      ;; but each channel's own events must arrive in exact FIFO order.
                      by-chan @expected-by-chan
                      chan-fifo? (every? (fn [[_ ch-want]]
                                           (let [ch-set (set ch-want)]
                                             (= ch-want (filterv ch-set got-eav))))
                                         by-chan)
                      ;; Zero Clojure maps may be boxed for non-matching noisy attributes.
                      zero-noise-boxing? (= (:maps-boxed stats) (:delivered stats))
                      ;; Incremental cursor must never scan more datoms than emitted plus handshake/tombstone overhead.
                      incremental-bound? (<= (:datoms-scanned stats) (+ @total-emitted 30))]
                  (if (and multiset-match? chan-fifo? strict-tx? zero-noise-boxing? incremental-bound?)
                    true
                    (throw (ex-info "watch property violated"
                                    {:want-count (count want)
                                     :got-count (count got-eav)
                                     :multiset-match? multiset-match?
                                     :chan-fifo? chan-fifo?
                                     :strict-tx? strict-tx?
                                     :zero-noise-boxing? zero-noise-boxing?
                                     :incremental-bound? incremental-bound?
                                     :total-emitted @total-emitted
                                     :stats stats})))))))
          (finally
            (p/destroy child)
            (deref child 2000 nil)))))))

(defn -main [& args]
  (if (= (first args) "--watch")
    (let [[_ sdir sock out-path] args]
      (run-watch-child sdir sock out-path))
    (let [factd-bin (or (System/getenv "FACTD_BIN") (throw (ex-info "FACTD_BIN env var is required" {})))
          snabb-bin (or (System/getenv "SNABB_BIN") (throw (ex-info "SNABB_BIN env var is required" {})))
          seed (if-let [s (System/getenv "PROP_SEED")]
                 (Long/parseLong s)
                 (System/currentTimeMillis))
          trials (if-let [n (System/getenv "PROP_TRIALS")]
                   (Long/parseLong n)
                   8)
          res (tc/quick-check
               trials
               (prop/for-all [cmds gen-case]
                 (run-trial factd-bin snabb-bin cmds))
               :seed seed)]
      (when-not (:pass? res)
        (binding [*out* *err*]
          (println "facts_watch_test FAILED; replay with PROP_SEED=" (:seed res))
          (prn (:shrunk res)))
        (System/exit 1))
      (doseq [label [:ring-wake-auto :ring-wake-manual :noise-skipped :sealed-spillover :dict-refresh :forget-entity]]
        (when-not (contains? @reach label)
          (binding [*out* *err*]
            (println "facts_watch_test reach claim missed:" label "reached:" @reach "PROP_SEED=" seed))
          (System/exit 1)))
      (println "facts_watch_test passed" {:trials trials :seed seed :reached (sort @reach)}))))

(apply -main *command-line-args*)
