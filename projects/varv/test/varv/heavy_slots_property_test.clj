(ns varv.heavy-slots-property-test
  "The second heavy slot: a heavy command takes the first slot when it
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


(defn- meminfo-text [[kind d] min-kb]
  (case kind
    :delta (str "MemTotal:  16000000 kB\nMemFree:  1 kB\nMemAvailable:  " (max 0 (+ min-kb d)) " kB\nSwapTotal: 0 kB\n")
    :zero "MemAvailable: 0 kB\n"
    :no-line "MemTotal:  99999999 kB\nMemFree: 99999999 kB\n"
    :garbage "MemAvailable: lots kB\n"
    :no-file nil))

(defn- roomy? [[kind d] min-kb]
  (and (= :delta kind) (>= (max 0 (+ min-kb d)) min-kb)))

(def ^:private gen-short-of-room
  "A meminfo shape that keeps the second command out."
  (gen/elements [[:delta -1] [:delta -100000] [:zero] [:no-line] [:garbage] [:no-file]]))

(def ^:private gen-mem
  "The meminfo file as the admission rule sees it: a MemAvailable line on the
  threshold's edges or far above it, or one that keeps a second command out,
  half and half so each start meets both."
  (gen/one-of [(gen/elements [[:delta 0] [:delta 1] [:delta 100000]]) gen-short-of-room]))

(def ^:private gen-case
  "Mostly any start, plus a branch aimed at a waiter beside one running
  command that gets in once memory frees up, which the random branch never
  draws."
  (gen/frequency
   [[5 (gen/hash-map :first-held gen/boolean
                     :second-held gen/boolean
                     :mem gen-mem
                     :min-mb (gen/elements [1 64 5120])
                     :late-room (gen/return false)
                     :stale gen/boolean)]
    [1 (gen/let [first-held gen/boolean
                 mem gen-short-of-room
                 min-mb (gen/elements [1 64 5120])
                 stale gen/boolean]
         {:first-held first-held :second-held (not first-held) :mem mem :min-mb min-mb :late-room true :stale stale})]]))

(defn- expected
  "The model: a command runs alone at once and beside one other only with
  room, in whichever lane is free; else it times out. LATE-ROOM is memory
  freeing up while it waits."
  [{:keys [first-held second-held mem min-mb late-room]}]
  (let [running (count (filter true? [first-held second-held]))
        free-lane (if first-held 2 1)]
    (cond (zero? running) 1
          (= 2 running) :timeout
          (roomy? mem (* 1024 min-mb)) free-lane
          late-room free-lane
          :else :timeout)))

(defn- run-case [{:keys [first-held second-held mem min-mb late-room stale] :as c}]
  (let [tmp (str (fs/create-temp-dir {:prefix "heavy-slots"}))
        lock (str (fs/path tmp "heavy.lock"))
        lock2 (heavy/second-lock-file lock)
        meminfo (str (fs/path tmp "meminfo"))
        err (fs/file tmp "err")
        min-kb (* 1024 min-mb)
        _ (some->> (meminfo-text mem min-kb) (spit meminfo))
        late? (and late-room (not= first-held second-held) (not (roomy? mem min-kb)))
        ;; A free lane may keep the holder file its last command left, which
        ;; a waiter must not name.
        _ (doseq [[held? l tag] [[first-held lock "P1"] [second-held lock2 "P2"]]]
            (when (or held? stale) (spit (heavy/holder-file l) (str (if held? tag "STALE") ": pre since 00:00:00, pid 1\n"))))
        holders (cond-> [] first-held (conj (hold! lock)) second-held (conj (hold! lock2)))
        probe (str "flock -n " lock " true && echo free1; flock -n " lock2 " true && echo free2; echo slot=$VARV_HEAVY_SLOT")
        w (p/process {:out :string :err err} "bash" "-c"
                     (heavy/wrap probe :who "W9" :lock lock :timeout-s (if late? 10 0) :meminfo meminfo
                                 :second-min-mb min-mb :requests (str (fs/path tmp "none"))))]
    (when late?
      (hermetic/wait-for #(and (.exists err) (str/includes? (slurp err) "varv: waiting for")))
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
      (let [err-text (when (.exists err) (slurp err))]
        (fs/delete-tree tmp)
        (assoc c :late late? :got lane :want (expected (assoc c :late-room late?)) :out (when (map? r) (:out r))
               :waited-for (some->> err-text (re-find #"waiting for the heavy-job slot held by (.*?); a second") second))))))

(deftest property-two-heavy-commands-run-together-only-while-memory-allows
  (props/check
   "heavy second slot" 60
   (prop/for-all [c gen-case]
     (let [{:keys [got want late first-held second-held mem min-mb waited-for stale]} (run-case c)
           one-running (not= first-held second-held)]
       (props/reached! :alone (and (not first-held) (not second-held) (= 1 got)))
       (props/reached! :beside-first (and first-held (= 2 got) (not late)))
       (props/reached! :beside-second (and second-held (= 1 got) (not late)))
       (props/reached! :joined-after-memory-freed (and late (number? got)))
       (props/reached! :held-back-for-memory (and one-running (not (roomy? mem (* 1024 min-mb))) (= :timeout got)))
       (props/reached! :both-slots-full (and first-held second-held (= :timeout got)))
       (props/reached! :stale-holder-file-beside-a-waiter (and stale waited-for (not= first-held second-held)))
       (and (= want got)
            ;; A waiter names who runs, in every busy lane, and nobody else.
            (or (nil? waited-for)
                (= waited-for (str/join " and " (cond-> [] first-held (conj "P1: pre since 00:00:00, pid 1")
                                                     second-held (conj "P2: pre since 00:00:00, pid 1"))))))))
   :reach #{:alone :beside-first :beside-second :joined-after-memory-freed :held-back-for-memory :both-slots-full
            :stale-holder-file-beside-a-waiter}
   :explain (fn [c] (run-case c))))
