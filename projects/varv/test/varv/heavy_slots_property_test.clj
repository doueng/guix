(ns varv.heavy-slots-property-test
  "The second heavy slot (T664): a heavy command takes the first slot when it
  is free, the second only while the first is held, the second is free and
  MemAvailable reaches the threshold, and otherwise waits and times out; a
  waiter takes the second slot once memory frees up. Real flock(1) holders
  and real bash wrappers, with the meminfo file drawn per case."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [clojure.test :refer [deftest use-fixtures]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [varv.heavy :as heavy]
            [varv.hermetic :as hermetic]
            [varv.props :as props]))

(use-fixtures :once hermetic/fixture)

(defn- hold!
  "A flock(1) process that holds LOCK until its stdin closes, returned once
  /proc/locks shows the lock held."
  [lock]
  (let [proc (p/process {:err :string} "flock" lock "cat")]
    (hermetic/wait-for #(:holder (heavy/queue-now lock)))
    proc))

(defn- release! [proc]
  (.close ^java.io.OutputStream (:in proc))
  @proc)

(def ^:private gen-mem
  "The meminfo file as the admission rule sees it: a MemAvailable line on the
  threshold's edges or far from it, or a file that has no usable line."
  (gen/frequency
   [[6 (gen/let [d (gen/elements [-1 0 1 -100000 100000])] [:delta d])]
    [1 (gen/return [:zero])]
    [1 (gen/return [:no-line])]
    [1 (gen/return [:garbage])]
    [1 (gen/return [:no-file])]]))

(defn- meminfo-text [[kind d] min-kb]
  (case kind
    :delta (str "MemTotal:  16000000 kB\nMemFree:  1 kB\nMemAvailable:  " (max 0 (+ min-kb d)) " kB\nSwapTotal: 0 kB\n")
    :zero "MemAvailable: 0 kB\n"
    :no-line "MemTotal:  99999999 kB\nMemFree: 99999999 kB\n"
    :garbage "MemAvailable: lots kB\n"
    :no-file nil))

(defn- roomy? [[kind d] min-kb]
  (and (= :delta kind) (>= (max 0 (+ min-kb d)) min-kb)))

(def ^:private gen-case
  (gen/hash-map :first-held (gen/frequency [[3 (gen/return true)] [1 (gen/return false)]])
                :second-held gen/boolean
                :mem gen-mem
                :min-mb (gen/elements [1 64 5120])
                :late-room (gen/frequency [[4 (gen/return false)] [1 (gen/return true)]])))

(defn- expected
  "The model: which lane the command runs in, or :timeout."
  [{:keys [first-held second-held mem min-mb late-room]}]
  (let [min-kb (* 1024 min-mb)]
    (cond (not first-held) 1
          second-held :timeout
          (roomy? mem min-kb) 2
          late-room 2
          :else :timeout)))

(defn- run-case [{:keys [first-held second-held mem min-mb late-room] :as c}]
  (let [tmp (str (fs/create-temp-dir {:prefix "heavy-slots"}))
        lock (str (fs/path tmp "heavy.lock"))
        lock2 (heavy/second-lock-file lock)
        meminfo (str (fs/path tmp "meminfo"))
        min-kb (* 1024 min-mb)
        _ (some->> (meminfo-text mem min-kb) (spit meminfo))
        late? (and late-room first-held (not second-held) (not (roomy? mem min-kb)))
        holders (cond-> [] first-held (conj (hold! lock)) second-held (conj (hold! lock2)))
        probe (str "flock -n " lock " true && echo free1; flock -n " lock2 " true && echo free2; echo slot=$VARV_HEAVY_SLOT")
        w (p/process {:out :string :err :string} "bash" "-c"
                     (heavy/wrap probe :who "W9" :lock lock :timeout-s (if late? 10 0) :meminfo meminfo
                                 :second-min-mb min-mb :requests (str (fs/path tmp "none"))))]
    (when late?
      (hermetic/wait-for #(seq (:waiters (heavy/queue-now lock))))
      (spit meminfo (meminfo-text [:delta 0] min-kb)))
    (let [r (deref w 15000 :hung)
          names-us? #(and (fs/exists? %) (str/starts-with? (slurp %) "W9: "))
          ;; The holder file says which lane the wrapper took; the probe,
          ;; run inside it, shows that lane's lock really was held meanwhile.
          lane (cond (= :hung r) :hung
                     (= 75 (:exit r)) :timeout
                     (not (str/includes? (:out r) "slot=1")) :no-slot-env
                     (names-us? (heavy/holder-file lock)) (if (str/includes? (:out r) "free1") :lock-not-held 1)
                     (names-us? (heavy/holder-file lock2)) (if (str/includes? (:out r) "free2") :lock-not-held 2)
                     :else :no-holder-file)]
      (run! release! holders)
      (when (= :hung r) (p/destroy-tree w))
      (fs/delete-tree tmp)
      (assoc c :late late? :got lane :want (expected (assoc c :late-room late?)) :out (when (map? r) (:out r))))))

(deftest property-a-second-heavy-command-runs-only-while-memory-allows
  (props/check
   "heavy second slot" 30
   (prop/for-all [c gen-case]
     (let [{:keys [got want late first-held second-held mem min-mb]} (run-case c)]
       (props/reached! :first-slot (= 1 got))
       (props/reached! :second-slot (and (= 2 got) (not late)))
       (props/reached! :second-slot-after-memory-freed (and (= 2 got) late))
       (props/reached! :held-back-for-memory (and first-held (not second-held) (not (roomy? mem (* 1024 min-mb))) (= :timeout got)))
       (props/reached! :both-slots-full (and first-held second-held (= :timeout got)))
       (= want got)))
   :reach #{:first-slot :second-slot :second-slot-after-memory-freed :held-back-for-memory :both-slots-full}
   :explain (fn [c] (run-case c))))
