(ns varv.heavy-slots-property-test
  "The second heavy slot: a heavy command takes the first slot when it
  is free, the second only while the first is held, the second is free and
  MemAvailable reaches the threshold, and otherwise waits and times out; a
  waiter takes the second slot once memory frees up. Waiters run in the order
  they came, or in the order the person put them, and one the person cancels
  never starts. How long a job and a wf gate wait before giving up. Real
  flock(1) holders and real bash wrappers, with the meminfo file drawn per case."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [clojure.test :refer [deftest use-fixtures]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [varv.heavy :as heavy]
            [varv.hermetic :as hermetic]
            [varv.props :as props]
            [varv.sysenv :as sysenv]))

(use-fixtures :once hermetic/fixture)

(defn- patiently
  "hermetic/wait-for with 15 times the patience, for a loaded machine."
  [pred]
  (boolean (some true? (repeatedly 15 #(hermetic/wait-for pred)))))

(defn- exit-of
  "PROC's exit status, or nil when it outlives two minutes, which only a hung
  one does however loaded the machine is."
  [proc]
  (:exit (deref proc 120000 nil)))

(defn- fault-free?
  "Whether RUN, a trial's thunk that returns what went wrong, returns nothing.
  FAILURES keeps the :first and the :smallest wrong answer for :explain, since a
  failure that depends on timing passes when its input is run again. Two
  minutes after the first, further trials pass without running: each hung job
  costs its whole patience, and shrinking them all outlasts bazel's limit, which
  would lose the report."
  [failures run]
  (or (some-> (:at @failures) (+ 120000) (< (System/currentTimeMillis)))
      (let [bad (try (vec (run)) (catch Exception e [{:threw (str e)}]))]
        (when (seq bad)
          (swap! failures #(merge {:at (System/currentTimeMillis) :first bad} % {:smallest bad})))
        (empty? bad))))

(defn- hold!
  "A flock(1) process that holds LOCK until its stdin closes, returned once
  /proc/locks shows the lock held."
  [lock]
  (let [proc (p/process {:err :string} "flock" lock "cat")
        ;; Two minutes, like exit-of: a slow flock start on a loaded machine
        ;; must not leave the lane free for the command under test.
        deadline (+ (System/currentTimeMillis) 120000)]
    (while (and (not (:holder (heavy/queue-now lock))) (< (System/currentTimeMillis) deadline))
      (Thread/sleep 20)) ; test-hygiene: ok, polls /proc/locks until flock holds
    (when-not (:holder (heavy/queue-now lock))
      (throw (ex-info "flock never took the lock" {:lock lock})))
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
                     (heavy/wrap probe :who "W9" :lock lock
                                 ;; Only a command that must give up gets none to wait: a
                                 ;; loaded machine may make one that must start retry.
                                 :timeout-s (if (and (not late?) (= :timeout (expected (assoc c :late-room false)))) 0 600) :meminfo meminfo
                                 :second-min-mb min-mb :requests (str (fs/path tmp "none"))))]
    (when late?
      (patiently #(and (.exists err) (str/includes? (slurp err) "varv: waiting for")))
      (spit meminfo (meminfo-text [:delta 0] min-kb)))
    (let [r (deref w 120000 :hung)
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
   :fast 35
   :reach #{:alone :beside-first :beside-second :joined-after-memory-freed :held-back-for-memory :both-slots-full
            :stale-holder-file-beside-a-waiter}
   :explain (fn [c] (run-case c))))

(defn- gen-queue-command [op]
  (case op
    :arrive (gen/return [:arrive])
    :race (gen/elements [[:race :end] [:race :room]])
    :end (gen/tuple (gen/return :end) (gen/elements [:oldest :newest]))
    :kill (gen/tuple (gen/return :kill) (gen/choose 0 3))
    :room (gen/tuple (gen/return :room) gen/boolean)
    :move (gen/tuple (gen/return :move) (gen/choose 0 4) (gen/choose 0 4))
    :cancel (gen/tuple (gen/return :cancel) (gen/choose 0 4))
    :contest (gen/return [:contest])
    :stop (gen/tuple (gen/return :stop) (gen/elements [:oldest :newest]))
    :stale (gen/tuple (gen/return :stale) (gen/elements [:move :move-before :cancel :stop]))
    :linger (gen/return [:linger])))

(defn- gen-queue-case
  "Commands for one queue: a job arrives, the oldest or newest running job ends,
  the Nth waiter is killed, memory opens or closes for a second job, or the
  waiters wait past the 2 s after which the first in line tries the slots
  again. The person moves the Nth waiter before the Mth, or last, cancels the
  Nth, stops a running job, cancels the first in line just as a slot frees
  for it, or, on an old page, does one of these to a job that
  is gone. Which commands occur and how often is drawn per case; it starts with
  all the jobs memory allows running and a few waiting, since an empty queue
  has no order. :race before an arrival makes it arrive without letting the
  queue settle first.
  AIM, when given, is a command to run first, while those few still wait."
  [aim]
  (gen/let [active (gen/not-empty (gen/set (gen/elements [:arrive :race :end :kill :room :linger :move :cancel :contest :stop :stale])))
            weights (gen/vector (gen/choose 1 5) (count active))
            waiting (gen/choose (if (= :move aim) 2 1) 4)
            room (gen/frequency [[3 (gen/return false)] [1 (gen/return true)]])
            aimed (case aim
                    nil (gen/return [])
                    ;; Drawn blind, most moves leave the queue as it was.
                    :move (gen/fmap (fn [[from to]] [[:move from to]])
                                    (gen/such-that #(apply not= %) (gen/vector (gen/choose 0 (dec waiting)) 2) 100))
                    (gen/vector (gen-queue-command aim) 1))
            steps (gen/vector
                   (gen/frequency (mapv (fn [w op] [w (gen-queue-command op)]) weights (vec active)))
                   0 7)]
    {:room room :steps (-> (vec (repeat (+ waiting (if room 2 1)) [:arrive])) (into aimed) (into steps))}))

(def ^:private gen-queue-trial
  "Eleven cases: one aimed at each command the property claims to reach that three
  trials of random draws may leave out, and two free ones."
  (apply gen/tuple (map gen-queue-case [:race :kill :room :linger :move :cancel :contest :stop :stale nil nil])))

(defn- admit
  "The model: while the first in line may run, alone or beside one job with
  room, it does. :log is every job that ever ran."
  [{:keys [queue running room] :as m}]
  (if (and (seq queue) (or (empty? running) (and room (= 1 (count running)))))
    (recur (-> m (update :queue subvec 1) (update :running conj (first queue)) (update :log conj (first queue))))
    m))

(defn- run-queue
  "Run CASE's commands on real wrappers and on the model, comparing who has
  started, and who is listed as waiting, each time the queue settles, then end
  every job in turn. Returns {:seen labels}, with :bad when the two differ."
  [{:keys [room steps]}]
  (let [tmp (str (fs/create-temp-dir {:prefix "heavy-order"}))
        file #(str (fs/path tmp %))
        lock (file "heavy.lock")
        set-room! #(spit (file "meminfo") (str "MemAvailable: " (if % 2048 0) " kB\n"))
        started (fn [] (into #{} (map #(parse-long (str (fs/file-name %)))) (fs/glob (file "started") "*")))
        procs (atom [])
        seen (atom #{})
        start! (fn [i]
                 ;; The job marks that it started, then runs until its stdin closes.
                 (let [proc (p/process {:out :discard :err :discard :extra-env {"OBS_DIR" (file "obs")}} "bash" "-c"
                                       (heavy/wrap (str ": > " (file "started") "/" i "; cat") :who (str "W" i) :lock lock :timeout-s 86400
                                                   :meminfo (file "meminfo") :second-min-mb 1 :requests (file "none")))
                       handle (.toHandle ^Process (:proc proc))
                       ours (fn [] (into #{(.pid handle)} (map #(.pid ^java.lang.ProcessHandle %)) (iterator-seq (.iterator (.descendants handle)))))]
                   (swap! procs conj proc)
                   (patiently #(or (contains? (started) i) (some (ours) (heavy/heavy-waiters lock))))))
        settle (fn [{:keys [log] :as m} step]
                 (let [want (set log)]
                   ;; A start the model does not allow never goes away, so stop there.
                   (patiently #(let [s (started)] (or (= want s) (not-every? want s))))
                   (let [got (started)
                         listed (fn [] (mapv #(some-> (re-find #"(?<=^W)\d+" (str (:text %))) parse-long) (heavy/waiting lock)))]
                     (cond (not= want got) (assoc m :bad {:after step :want want :got got :queue (:queue m)})
                           ;; What the person sees is the order they will run in.
                           (not (patiently #(= (:queue m) (listed)))) (assoc m :bad {:after step :queue (:queue m) :listed (listed)})
                           :else m))))
        id-of (fn [entries i] (some #(when (re-find (re-pattern (str "^W" i "\\b")) (str (or (:text %) (:who %)))) (:id %)) entries))
        gone? (fn [f] (try (f) false (catch clojure.lang.ExceptionInfo e (= :gone (:error (ex-data e))))))
        ;; The wrapper of a job the person took out ends by itself and says so.
        told? (fn [i] (= 75 (exit-of (nth @procs i))))
        arrive (fn [{:keys [n] :as m}]
                 (if (start! n)
                   (admit (-> m (update :n inc) (update :queue conj n)))
                   (assoc m :bad {:never-queued n})))
        end (fn [{:keys [running] :as m} which]
              (if-let [i (if (= :oldest which) (first running) (peek running))]
                (do (release! (nth @procs i))
                    (admit (assoc m :running (filterv #(not= i %) running))))
                m))
        open (fn [m room] (set-room! room) (admit (assoc m :room room)))
        step (fn [{:keys [queue] :as m} [op arg :as command]]
               (when (seq queue) (swap! seen conj op))
               (let [m2 (case op
                          :arrive (arrive m)
                          :race (arrive (if (= :end arg) (end m :oldest) (open m true)))
                          :end (end m arg)
                          :room (open m arg)
                          :linger (let [t0 (System/nanoTime)]
                                    (patiently #(> (- (System/nanoTime) t0) 2500000000))
                                    m)
                          :move (if-let [i (get queue arg)]
                                 (let [others (filterv #(not= i %) queue)
                                       at (min (nth command 2) (count others))
                                       entries (heavy/waiting lock)]
                                   (heavy/move! lock (id-of entries i) (some->> (get others at) (id-of entries)))
                                   (when (not= i (get queue at)) (swap! seen conj :reordered))
                                   (admit (assoc m :queue (-> (subvec others 0 at) (conj i) (into (subvec others at))))))
                                 m)
                         :cancel (if-let [i (get queue arg)]
                                   (do (heavy/cancel! lock (id-of (heavy/waiting lock) i))
                                       (cond-> (assoc m :queue (filterv #(not= i %) queue))
                                         (not (told? i)) (assoc :bad {:never-told i})))
                                   m)
                         ;; Either side may win, so the model follows the answer:
                         ;; cancelled means it never starts, gone that it did.
                         :contest (let [{:keys [queue running]} m
                                        i (first queue)
                                        ender (peek running)]
                                    (if-not (and i ender)
                                      m
                                      (let [id (id-of (heavy/waiting lock) i)
                                            _ (release! (nth @procs ender))
                                            m (assoc m :running (pop running))]
                                        (if (gone? #(heavy/cancel! lock id))
                                          (admit m)
                                          (cond-> (admit (assoc m :queue (subvec queue 1)))
                                            (not (told? i)) (assoc :bad {:cancelled-but-ran i}))))))
                         :stop (let [running (:running m)]
                                 (if-let [i (if (= :oldest arg) (first running) (peek running))]
                                   (do (heavy/stop! lock (id-of (heavy/running lock) i))
                                       (cond-> (admit (assoc m :running (filterv #(not= i %) running)))
                                         (not (told? i)) (assoc :bad {:never-told i})))
                                   m))
                         :stale (let [live (some :id (heavy/waiting lock))
                                      old "1000000000000-1"]
                                  (cond-> m
                                    (not (gone? #(case arg
                                                   :move (heavy/move! lock old live)
                                                   :move-before (heavy/move! lock (or live old) old)
                                                   :cancel (heavy/cancel! lock old)
                                                   :stop (heavy/stop! lock old))))
                                    (assoc :bad {:changed-a-gone-job arg})))
                         :kill (if-let [i (get queue arg)]
                                  (do (p/destroy-tree (nth @procs i))
                                      @(nth @procs i)
                                      (assoc m :queue (filterv #(not= i %) queue)))
                                  m))
                     m2 (if (:bad m2) m2 (settle m2 command))]
                 (when (and (> (count queue) 1) (> (count (:log m2)) (count (:log m)))) (swap! seen conj :chose-among-waiters))
                 (if (:bad m2) (reduced m2) m2)))]
    (try
      (fs/create-dirs (file "started"))
      (set-room! room)
      (let [m (reduce step {:n 0 :queue [] :running [] :log [] :room room} steps)
            m (if (:bad m) m (reduce step m (repeat (+ (count (:queue m)) (count (:running m))) [:end :oldest])))]
        (cond-> {:seen @seen} (:bad m) (assoc :bad (:bad m))))
      (finally
        (run! p/destroy-tree @procs)
        (run! deref @procs)
        (fs/delete-tree tmp)))))

(deftest property-heavy-waiters-run-in-the-order-they-came-or-were-put
  ;; A case is mostly waiting for 2 s polls, so a trial runs eleven at once.
  (let [failures (atom {})]
    (props/check
     "heavy queue order" 3
     (prop/for-all [cases gen-queue-trial]
       (fault-free? failures
                    (fn []
                      (let [results (mapv deref (mapv #(future (run-queue %)) cases))]
                        (doseq [label (mapcat :seen results)] (props/reached! label))
                        (keep :bad results)))))
     :full 20
     :fast 1
     :reach #{:arrive :race :end :kill :room :linger :chose-among-waiters :move :reordered :cancel :contest :stop :stale}
     :explain (fn [_] (dissoc @failures :at)))))

(defn- stop-early
  "Stop a job WHEN: that many ms into the wait for a memory cap that never comes,
  so before its command has started, or just after on a slow machine, or, for
  :as-it-starts, with the wrapper about to run the command. The command runs
  until told to end: {:exit, nil when the job outlived the stop, :started?,
  :held?, whether the wrapper stood at the command when the stop came}.
  The wrapper sees the cap in its cgroup with grep, which here never finds it,
  since a check may itself run in the capped one. A DEBUG trap, which bash runs
  before each command, in subshells too, holds it at the command."
  [when-to]
  (let [tmp (str (fs/create-temp-dir {:prefix "heavy-early"}))
        file #(str (fs/path tmp %))
        lock (file "heavy.lock")
        _ (fs/create-dirs (file "requests"))
        _ (fs/create-dirs (file "bin"))
        _ (spit (file "bin/grep") "#!/bin/sh\nexit 1\n")
        _ (fs/set-posix-file-permissions (file "bin/grep") "rwxr-xr-x")
        at-start? (= :as-it-starts when-to)
        _ (spit (file "hold.bash")
                (str "set -T\ntrap 'case $BASH_COMMAND in *\"bash -c \"*started*) : > " (file "held")
                     "; until [ -e " (file "go") " ] || read -t 0; do sleep 0.02; done ;; esac' DEBUG\n"))
        proc (p/process {:out :discard :err :discard :extra-env {"OBS_DIR" (file "obs") "BASH_ENV" (if at-start? (file "hold.bash") "") "PATH" (str (file "bin") ":" (System/getenv "PATH"))}} "bash" "-c"
                        (heavy/wrap (str ": > " (file "started") "; cat") :who "W1" :lock lock :requests (file "requests")))
        id #(:id (first (heavy/running lock)))]
    (try
      (patiently #(some? (id)))
      (if at-start?
        (patiently #(fs/exists? (file "held")))
        (let [t0 (System/nanoTime)] (patiently #(>= (- (System/nanoTime) t0) (* 1000000 when-to)))))
      (heavy/stop! lock (id))
      (spit (file "go") "")
      {:exit (exit-of proc) :started? (fs/exists? (file "started")) :held? (fs/exists? (file "held"))}
      (finally (p/destroy-tree proc) @proc (fs/delete-tree tmp)))))

(deftest property-a-job-stopped-before-its-command-starts-ends
  (let [failures (atom {})]
    (props/check
     "heavy early stop" 2
     (prop/for-all [moments (gen/fmap #(conj % 0 :as-it-starts) (gen/vector (gen/choose 0 2500) 3))]
       (fault-free? failures
                    (fn []
                      (let [results (mapv deref (mapv #(future [% (stop-early %)]) moments))]
                        (props/reached! :before-the-command (not-every? (comp :started? second) results))
                        (props/reached! :as-it-starts (some (comp :held? second) results))
                        (remove #(= 75 (:exit (second %))) results)))))
     :full 10
     :fast 1
     :reach #{:before-the-command :as-it-starts}
     :explain (fn [_] (dissoc @failures :at)))))

(defn- unlisted
  "The waiters of WAITERS live jobs that heavy/waiting missed, and the held slot
  that heavy/running missed, in 40 looks while CHURN processes take and drop
  locks of their own. The jobs hold their queue files, and the slot, as wrap's
  do, but ten waiters share a process, so that a hundred start quickly."
  [{:keys [waiters churn]}]
  (let [tmp (str (fs/create-temp-dir {:prefix "heavy-listed"}))
        file #(str (fs/path tmp %))
        lock (file "heavy.lock")
        bash (fn [script] (p/process {:out :discard :err :discard} "bash" "-c" script))
        _ (fs/create-dirs (heavy/waiters-dir lock))
        ready #(count (fs/glob (file "ready") "*"))
        _ (fs/create-dirs (file "ready"))
        ready! (str ": > " (file "ready") "/$$; read -r _")
        procs (into [(bash (str "exec 9>>" lock "; flock 9; echo \"W: job since 00:00:00, pid $$\" > " (heavy/holder-file lock) "; " ready!))]
                    (map (fn [ids] (bash (str "for i in " (str/join " " ids) "; do exec {fd}>" (heavy/waiters-dir lock) "/$((1000000000000 + i))-$$; flock $fd; echo \"W$i: job\" >&$fd; done; " ready!))))
                    (partition-all 10 (range waiters)))
        ;; Each ends once its stdin closes, so a killed test leaves none spinning.
        churners (mapv #(bash (str "exec 5>" (file "churn") % "; until read -t 0; do flock 5; flock -u 5; done")) (range churn))]
    (try
      (if-not (patiently #(= (count procs) (ready)))
        [:never-ready]
        (let [want (set (map #(str "W" % ": job") (range waiters)))]
          (props/reached! :past-one-page (> (alength ^bytes (fs/read-all-bytes "/proc/locks")) 4096))
          (vec (distinct (mapcat (fn [_] (cond-> (vec (remove (set (map :text (heavy/waiting lock))) want))
                                           (not= ["W"] (map :who (heavy/running lock))) (conj :slot)))
                                 (range 40))))))
      (finally
        (run! p/destroy-tree (into procs churners))
        (run! deref (into procs churners))
        (fs/delete-tree tmp)))))

(deftest property-every-live-job-is-listed-however-busy-the-machines-locks-are
  (let [failures (atom {})]
    (props/check
     "heavy live jobs listed" 4
     ;; A read cut short loses the lock at the cut, so in the first case nearly
     ;; every lock is the queue's, and 100 of them fill more than a 4 KB page.
     (prop/for-all [cases (gen/tuple (gen/hash-map :waiters (gen/choose 100 150) :churn (gen/choose 3 6))
                                     (gen/hash-map :waiters (gen/elements [0 1 2 12 60]) :churn (gen/choose 0 6)))]
       (fault-free? failures #(remove (comp empty? second) (mapv (juxt identity unlisted) cases))))
     :full 40
     :fast 2
     :reach #{:past-one-page}
     :explain (fn [_] (dissoc @failures :at)))))

(def ^:private gen-guix-line
  "A command line around guix home and system builds: :line, whether it is
  :split?, so only evaluations need the slot, and the :fail step of the stub
  guix. A line is kept whole when one of its parts is another heavy command, or a
  build the shell function cannot stand in for or would drop an option of."
  (let [build (gen/let [what (gen/elements ["home" "system"])
                        opts (gen/elements ["" "-L modules " "-L 'my modules' " "--load-path=m --save-provenance "])
                        tail (gen/elements ["" " 2>&1" " | cat" " 2>/dev/null | tail -n 1"])]
                (str "guix " what " build " opts what ".scm" tail))
        light (gen/elements ["echo hi" "cd /" "set -o pipefail" "guix build hello" "guix describe" "echo 'guix home build'"])
        whole (gen/elements ["env A=1 guix home build h.scm" "timeout 60 guix system build s.scm" "bash -c 'guix home build h.scm'"
                             "guix home build --root=r h.scm" "guix system build -k s.scm" "guix system build -d s.scm"
                             "guix system -L m build s.scm" "guix home build -n h.scm" "zig build test"])]
    (gen/let [before (gen/vector (gen/one-of [build light]) 0 3)
              always build
              odd (gen/frequency [[2 (gen/return nil)] [1 whole]])
              after (gen/vector (gen/one-of [build light]) 0 2)
              joint (gen/elements ["; " " && " "\n"])
              fail (gen/elements [:none :eval :build])]
      {:line (str/join joint (concat before [always] (when odd [odd]) after)) :split? (nil? odd) :fail fail})))

(defn- guix-line-faults
  "What went wrong when LINE ran wrapped for the slot, against LINE run plain. The
  stub guix evaluates with -d, builds a derivation, or does both, and notes at
  each whether the slot was held, from the lock itself."
  [{:keys [line split? fail]}]
  (let [tmp (str (fs/create-temp-dir {:prefix "heavy-guix"}))
        file #(str (fs/path tmp %))
        lock (file "heavy.lock")
        stub (fn [tool text]
               (spit (file (str "bin/" tool)) (str "#!/usr/bin/env bash\n" text))
               (fs/set-posix-file-permissions (file (str "bin/" tool)) "rwxr-xr-x"))
        run (fn [script]
              (spit (file "log") "")
              (let [proc (p/process {:out :string :err :discard :dir tmp
                                     :extra-env {"OBS_DIR" (file "obs") "FAIL" (name fail) "PATH" (str (file "bin") ":" (System/getenv "PATH"))}}
                                    "bash" "-c" script)]
                {:exit (exit-of proc) :out (:out @proc) :steps (set (map #(str/split % #" ") (fs/read-all-lines (file "log"))))}))]
    (try
      (fs/create-dirs (file "bin"))
      (stub "zig" "echo zig\n")
      (stub "guix" (str "note() { flock -n " lock " true && echo \"$1 free\" >> " (file "log") " || echo \"$1 held\" >> " (file "log") "; [ \"$FAIL\" != \"$1\" ] || exit 3; }\n"
                        "name=$(printf '%s,' \"$@\" | tr ' /' '__'); name=${name%-d,}\n"
                        "case \"$1 $2 $* \" in\n"
                        "  'build '*.drv*) note build; basename \"$2\" .drv ;;\n"
                        "  home*' build '*' -d '*|system*' build '*' -d '*) note eval; echo \"/gnu/store/$name.drv\" ;;\n"
                        "  home*' build '*|system*' build '*) note eval; note build; echo \"$name\" ;;\n"
                        "  *) echo \"$*\" ;;\n"
                        "esac\n"))
      (let [plain (run line)
            slotted (run (heavy/wrap-command line :heavy :dir tmp :lock lock :who "W1" :requests (file "none")))
            lanes (fn [step] (set (keep (fn [[s lane]] (when (= step s) lane)) (:steps slotted))))]
        (props/reached! :built-outside (and split? (seq (lanes "build"))))
        (props/reached! :kept-whole (and (not split?) (seq (:steps slotted))))
        (props/reached! :evaluation-failed (and split? (= :eval fail)))
        (props/reached! :build-failed (and split? (= :build fail) (seq (lanes "build"))))
        (cond-> []
          (not= (dissoc plain :steps) (dissoc slotted :steps)) (conj {:line line :plain plain :slotted slotted})
          (contains? (lanes "eval") "free") (conj {:line line :evaluated-without-slot (:steps slotted)})
          (contains? (lanes "build") (if split? "held" "free")) (conj {:line line :split? split? :built (:steps slotted)})))
      (finally (fs/delete-tree tmp)))))

(deftest property-a-guix-home-or-system-build-holds-the-slot-only-to-evaluate
  (let [failures (atom {})]
    (props/check
     "heavy guix evaluation" 60
     (prop/for-all [c gen-guix-line]
       (fault-free? failures #(guix-line-faults c)))
     :full 200
     :fast 60
     :reach #{:built-outside :kept-whole :evaluation-failed :build-failed}
     :explain (fn [_] (dissoc @failures :at)))))

(def ^:private gen-test-line
  "A shell line that runs tests: :line, the :targets and :config it asks for, and
  whether it is :portable?, so guix-builder can run it too. What keeps a line here
  is a second command, an environment variable, or an option the builder's run
  would lose."
  (gen/let [targets (gen/vector-distinct (gen/elements ["//a/..." "//b:b_test" "//desktop/build/c/..."]) {:min-elements 1 :max-elements 3})
            config (gen/elements ["fast" "verify"])
            tool (gen/elements ["bazel" "bazel-runner" "monorepo-check"])
            place (gen/elements ["" "desktop/bin/" "TMP/desktop/bin/"])
            before (gen/elements ["" "timeout 60 " "cd . && " "cd '.' && timeout 60 "])
            extra (gen/elements ["" " --test_output=errors" " --keep_going --test_output=errors"])
            after (gen/elements ["" " 2>&1" " > log 2>&1" " 2>&1 | tail -n 5" " | tail -5"])
            bound (gen/frequency [[3 (gen/return nil)] [1 (gen/elements [:env :then :option :other-verb])]])]
    (let [check? (= "monorepo-check" tool)
          option (when (= :option bound) (if check? " --local" " --nocache_test_results"))
          verb (if (and (= :other-verb bound) (not check?)) "build" "test")]
      {:line (str (when (= :env bound) "SEED=1 ") before place tool
                  (if check? (when (= "verify" config) " --verify") (str " " verb " --config=" config extra))
                  option " " (str/join " " targets) after (when (= :then bound) "; exit $?"))
       :targets targets :config config
       :portable? (or (nil? bound) (and check? (= :other-verb bound)))
       :piped? (str/includes? after "|")})))

(defn- builder-first-faults
  "What went wrong when a test line ran with guix-builder tried first. The stub
  tools note where they ran, for what and whether the laptop's slot was held then,
  and exit as BUILDER and LAPTOP say. BUILDER :stopped is a run the person stops."
  [{:keys [test builder laptop busy]}]
  (let [{:keys [line targets config portable? piped?]} test
        tmp (str (fs/create-temp-dir {:prefix "heavy-builder"}))
        line (str/replace line "TMP" tmp)
        file #(str (fs/path tmp %))
        lock (file "heavy.lock")
        there (heavy/builder-lock-file lock)
        stub (fn [tool text]
               (spit (file (str "desktop/bin/" tool)) (str "#!/usr/bin/env bash\n" text))
               (fs/set-posix-file-permissions (file (str "desktop/bin/" tool)) "rwxr-xr-x"))
        _ (fs/create-dirs (file "desktop/bin"))
        _ (doseq [tool ["bazel" "bazel-runner" "monorepo-check"]]
            (stub tool (str "place=laptop config=fast targets=\n"
                            "for a; do case $a in --builder) place=builder ;; --verify|--config=verify) config=verify ;; //*) targets=\"$targets $a\" ;; esac; done\n"
                            "slot=held; flock -n " lock " true && slot=free\n"
                            "echo \"$place $slot $config$targets\" >> " (file "ran") "\n"
                            "[ $place = laptop ] && exit " laptop "\n"
                            (if (= :stopped builder) "exec sleep 600\n" (str "exit " builder "\n")))))
        _ (stub "jj" (str "echo " tmp "\n"))
        _ (spit (file "ran") "")
        others (when busy (hold! there))
        proc (p/process {:out :discard :err (fs/file tmp "err") :dir tmp
                         :extra-env {"OBS_DIR" (file "obs") "PATH" (str (file "desktop/bin") ":" (System/getenv "PATH"))}}
                        "bash" "-c" (heavy/command line :dir tmp :lock lock :who "W1" :requests (file "none")))
        ran #(mapv (fn [l] (str/split l #" " 3)) (fs/read-all-lines (file "ran")))]
    (try
      (let [tried? (and portable? (not busy))
            stopped? (and tried? (= :stopped builder))
            _ (when (and stopped? (patiently #(seq (ran)))) (heavy/stop! there (:id (first (heavy/running there)))))
            exit (exit-of proc)
            asks (str config " " (str/join " " targets))
            here (if piped? 0 laptop)
            want (cond stopped? {:exit 75 :ran [["builder" "free" asks]]}
                       (and tried? (= 0 builder)) {:exit 0 :ran [["builder" "free" asks]]}
                       tried? {:exit here :ran [["builder" "free" asks] ["laptop" "held" asks]]}
                       :else {:exit here :ran [["laptop" "held" asks]]})
            got {:exit exit :ran (ran)}]
        (props/reached! :passed-there (and tried? (= 0 builder)))
        (props/reached! :failed-there-passed-here (and tried? (not stopped?) (not= 0 builder) (= 0 laptop)))
        (props/reached! :failed-in-both (and tried? (not stopped?) (not= 0 builder) (not= 0 here)))
        (props/reached! :builder-busy (and portable? busy))
        (props/reached! :only-here (not portable?))
        (props/reached! :stopped-there stopped?)
        (cond-> []
          (not= want got) (conj {:line line :want want :got got})
          (heavy/ended-waiting? (slurp (file "err"))) (conj {:line line :read-as-waiting (slurp (file "err"))})))
      (finally
        (p/destroy-tree proc)
        @proc
        (some-> others release!)
        (fs/delete-tree tmp)))))

(deftest property-tests-run-on-the-builder-first-and-here-when-it-is-busy-or-does-not-pass-them
  (let [failures (atom {})]
    (props/check
     "heavy builder first" 80
     (prop/for-all [c (gen/hash-map :test gen-test-line
                                    :builder (gen/frequency [[3 (gen/return 0)] [3 (gen/elements [1 3 75 124])] [1 (gen/return :stopped)]])
                                    :laptop (gen/elements [0 1])
                                    :busy (gen/frequency [[3 (gen/return false)] [1 (gen/return true)]]))]
       (fault-free? failures #(builder-first-faults c)))
     :full 200
     :fast 80
     :reach #{:passed-there :failed-there-passed-here :failed-in-both :builder-busy :only-here :stopped-there}
     :explain (fn [_] (dissoc @failures :at)))))

(def ^:private self-check
  "A check.sh that takes the slot itself, as varv's own does."
  (str "#!/bin/sh\n# varv-heavy: self\n"
       "[ -n \"$VARV_HEAVY_SLOT\" ] || exec snabb -cp " (fs/path hermetic/varv-dir "src")
       " -e \"(require 'varv.heavy) (varv.heavy/reexec-held! [\\\"./check.sh\\\"])\"\n"))

(defn- announced-limit
  "Start a heavy ./check.sh the WAY [how self?] says while both slots are held,
  free them once it waits, and return the give-up limit in seconds its output
  announced. OVERRIDE is VARV_HEAVY_TIMEOUT_S, or nil."
  [[how self?] override]
  (let [tmp (str (fs/create-temp-dir {:prefix "heavy-limit"}))
        lock (str (fs/path tmp "heavy.lock"))
        repo (str (fs/create-dirs (fs/path tmp "repo")))
        env (cond-> (assoc (sysenv/getenv) "VARV_HEAVY_LOCK" lock "XDG_STATE_HOME" (str (fs/path tmp "state"))
                           "VARV_PORT_FILE" (str (fs/path (fs/create-dirs (fs/path tmp "session")) "repl.port")))
              override (assoc "VARV_HEAVY_TIMEOUT_S" override))
        run (fn [& argv] (apply p/process {:env env :dir repo :out :string :err :string} argv))
        job (fn [cmd] (run "snabb" "-cp" (str (fs/path hermetic/varv-dir "src")) "-e"
                           (str "(require 'varv.tools) (varv.tools/job " (pr-str cmd) ")")))
        wf (str (fs/path hermetic/bin-dir "wf"))
        check (fs/path repo "check.sh")
        _ (spit (str check) (if self? self-check "#!/bin/sh\nexit 0\n"))
        _ (fs/set-posix-file-permissions check "rwxr-xr-x")
        id (when (#{:gate :gate-in-job} how)
             (second (re-find #"run (\S+)" (:out @(run wf "start" "quick" "--task" "t" "--check" "./check.sh" "--cwd" repo)))))
        holders [(hold! lock) (hold! (heavy/second-lock-file lock))]
        proc (case how
               :plain (run "./check.sh")
               :job (job "./check.sh")
               :gate (run wf "attest" id "--claim" "c")
               :gate-in-job (job (str wf " attest " id " --claim c")))
        waited? (patiently #(boolean (seq (:waiters (heavy/queue-now lock)))))
        ;; Two minutes more for a snabb start on a loaded machine.
        waited? (or waited? (let [end (+ (System/currentTimeMillis) 120000)]
                              (while (and (empty? (:waiters (heavy/queue-now lock))) (< (System/currentTimeMillis) end))
                                (Thread/sleep 100)) ; test-hygiene: ok, polls /proc/locks for the waiter
                              (boolean (seq (:waiters (heavy/queue-now lock))))))
        _ (run! release! holders)
        {:keys [err]} @proc
        ;; A job's output is in its log and a gate's in its evidence file.
        texts #(cons err (map (comp slurp str) (mapcat (partial fs/glob tmp) ["**/jobs/*.log" "**/evidence/*.txt"])))
        limit #(some (fn [t] (some-> (re-find #"waiting for the heavy-job slot .*\(timeout (\d+) s\)" t) second parse-long)) (texts))]
    (patiently #(and (some? (limit)) (or (not (#{:job :gate-in-job} how)) (boolean (seq (fs/glob tmp "**/jobs/*.exit"))))))
    (let [found (if waited? (limit) :never-waited)]
      (fs/delete-tree tmp)
      found)))

(def ^:private ways
  "Every way a heavy ./check.sh reaches the slot: a fixed menu, so each trial
  runs them all, without an override and with a drawn one."
  [[:plain true] [:job false] [:job true] [:gate false] [:gate true] [:gate-in-job false] [:gate-in-job true]])

(defn- wrong-limits [override]
  (->> ways
       (mapv (fn [way] [way (future (announced-limit way override))]))
       (keep (fn [[[how _ :as way] got]]
               (let [want (cond override (parse-long override) (= :job how) 86400 :else (heavy/default-timeout-s))]
                 (when (not= want @got) {:way way :want want :got @got}))))
       vec))

(deftest property-a-job-outwaits-the-queue-and-a-gate-gives-up
  (props/check
   "heavy slot give-up limit" 1
   (prop/for-all [override (gen/elements ["900" "1801" "100000"])]
     (empty? (mapcat wrong-limits [nil override])))
   :full 6
   :explain (fn [override] (mapcat wrong-limits [nil override]))))
