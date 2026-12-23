(ns varv.sim-test
  "Stage 1 VOPR deterministic simulation tests for varv-super
  (docs/deterministic-sim-design.html):
  - run-tape on a real super.db through simvfs: torn and short writes, ENOSPC,
    failed fsyncs, a refused WAL write lock and power cuts, each recovered by
    SQLite and checked for integrity and for the acknowledged state, or that plus
    one command whose commit failed
  - Single-threaded varv.super/init-controller! determinism (clock/RNG/socket seams closed)
  - 100,000+ simulated hours with Swarm fault injection & mandatory reach coverage
  - Double-run state-hash determinism verification
  - The real controller under crashes, disk faults and slow views
    (varv.sim.controller), checked for lost mail, facts and views left behind
  - Production mutations (test/varv/sim/mutations.edn) of varv.super, its model and
    store, each caught by run-tape and shrunk by ddmin to < 15 events, on a
    scratch copy that also runs clean with none."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [varv.faults :as faults]
            [varv.heavy :as heavy]
            [varv.hermetic :as hermetic]
            [varv.inbox :as inbox]
            [varv.props :as props]
            [varv.sim.controller :as sim-controller]
            [varv.sim.world :as sim]
            [varv.super :as super]
            [varv.super.model :as model]
            [varv.super.notify :as notify]
            [varv.super.store :as store]
            [varv.workflow :as workflow]))

(use-fixtures :once hermetic/own-fixture)

(deftest single-threaded-controller-is-fully-deterministic
  (let [run-one
        (fn [dir]
          (let [clock (atom 1765843200000)
                rng (sim/make-rng 0x51a7)
                id-seq (atom 0)
                notified (atom 0)
                c (super/init-controller!
                   {:dir dir
                    :conversations (str (fs/path dir "conv"))
                    :single-threaded? true
                    :skip-lock? true
                    :now #(deref clock)
                    :rng (fn [n]
                           (let [b (byte-array n)]
                             (dotimes [i n]
                               (aset b i (unchecked-byte (sim/rand-range! rng 0 256))))
                             b))
                    :new-id #(str "sim-id-" (swap! id-seq inc))
                    :notify-views! (fn [_] (swap! notified inc))
                    :sessions {:machine (constantly {:mem-total-mb 16384 :mem-available-mb 8192 :swap-used-mb 0})}
                    :launch {:open! (fn [_] "sim-buf")
                             :release! (fn [_] "sim-buf")
                             :workspace! (fn [_ w] (str (fs/path dir "ws" (:id w))))
                             :wf-start! (fn [_ w] (str "wf-" (:id w)))
                             :wf-close! (fn [_] nil)
                             :retire! (fn [_] nil)
                             :open-router! (fn [_] nil)
                             :host-up? (constantly true)
                             :wake-host! (constantly nil)}})]
            (try
              (let [tok (slurp (str (fs/path dir "token")))
                    r1 (super/handle-request! c {:token tok :command :thread! :args {:title "deterministic"}})
                    _ (swap! clock + 5000)
                    r2 (super/handle-request! c {:token tok :command :say! :args {:text "hello sim" :origin :tern}})
                    _ (swap! clock + 125000)
                    wait-ms (super/step-pass! c)]
                {:token tok
                 :r1 r1
                 :r2 r2
                 :wait-ms wait-ms
                 :notified @notified
                 :events (store/events (:db c))
                 :state @(:state c)
                 :replayed (store/replay (:db c))})
              (finally
                (super/stop! c)))))
        d1 (str (fs/create-temp-dir {:prefix "varv-sim-det-a-"}))
        d2 (str (fs/create-temp-dir {:prefix "varv-sim-det-b-"}))]
    (try
      (let [a (run-one d1)
            b (run-one d2)]
        (is (= (:state a) (:replayed a)))
        (is (= (:token a) (:token b)) "deterministic RNG produces identical owner token")
        (is (= (:events a) (:events b)) "identical SQLite event timestamps and seqs")
        (is (= (:state a) (:state b)) "identical live controller state")
        (is (= (:wait-ms a) (:wait-ms b)) "identical next-wait-ms without wall clock leak")
        (is (pos? (:notified a))))
      (finally
        (fs/delete-tree d1)
        (fs/delete-tree d2)))))

(deftest double-run-determinism-across-swarm-profiles
  (let [profile-rng (sim/make-rng 9001)]
    (doseq [seed (range 100 108)]
      (let [prof (sim/swarm-draw-profile! profile-rng)
            tape (sim/generate-tape seed 60)
            a (sim/run-tape {:seed seed :profile prof :tape tape})
            b (sim/run-tape {:seed seed :profile prof :tape tape})]
        (is (empty? (:violations a)) (str "unexpected violation on seed " seed ": " (:violations a)))
        (is (= (:hash a) (:hash b)) (str "determinism violation on seed " seed))
        (is (= (:events a) (:events b)))
        (is (= (:reach a) (:reach b)))))))

(defn- hundred-thousand-hour-sweep
  "N seeds × ~3,200+ sim-hours each (35 seeds = >100,000 virtual hours total)."
  ([] (hundred-thousand-hour-sweep 35))
  ([n-seeds]
   (let [profile-rng (sim/make-rng 20261218)]
     (mapv (fn [seed]
             (let [prof (if (< seed 5)
                          sim/chaos-profile
                          (sim/swarm-draw-profile! profile-rng))
                   ;; Larger idle gap simulates long multi-day agent weeks
                   tape (sim/generate-tape (+ 5000 seed) 140 :idle-gap-ms (* 36 3600000))]
               (sim/run-tape {:seed (+ 5000 seed) :profile prof :tape tape})))
           (range n-seeds)))))

(deftest ^:perf hundred-thousand-virtual-hours-run-within-two-minutes
  ;; A loaded machine misses this budget, so only snabb test:perf runs it (T436).
  (let [t0 (System/currentTimeMillis)
        _ (hundred-thousand-hour-sweep)
        elapsed-ms (- (System/currentTimeMillis) t0)]
    (is (< elapsed-ms 120000) (str "100k virtual hours must run in < 2 min, took " elapsed-ms " ms"))))

(deftest hundred-thousand-virtual-hours-pass-with-reach-coverage
  (let [fast? (= "fast" (System/getenv "VARV_TEST_BUDGET"))
        n-seeds (if fast? 8 35)
        min-hours (if fast? 20000.0 100000.0)
        results (hundred-thousand-hour-sweep n-seeds)
        total-hours (reduce + 0.0 (map :sim-hours results))
        total-reach (apply merge-with + (map :reach results))
        all-violations (mapcat :violations results)]
    (is (empty? all-violations) (str "violations in sweep: " (pr-str (take 3 all-violations))))
    (is (>= total-hours min-hours) (str "expected >= " min-hours " virtual hours, got " total-hours))
    ;; Mandatory 'sometimes' reach coverage across the sweep
    (doseq [tag [:disk-crash-recovered
                 :disk-in-doubt-survived
                 :disk-short-write
                 :disk-enospc
                 :disk-fsync
                 :disk-busy
                 :outbox-sigkill-mid-send
                 :llm-5h-limit
                 :llm-529
                 :jj-conflict
                 :answered-in-chat-t-1
                 :answered-in-chat-t
                 :answered-in-chat-t+1]]
      (is (pos? (get total-reach tag 0)) (str "mandatory reach tag never fired: " tag)))))

(def ^:private controller-reach
  "The races the controller sweep must have met, or a pass says nothing."
  [:killed-in-commit :killed-after-commit :killed-after-send :killed-after-open :killed-before-workspace :power-cut :disk-fsync :disk-busy
   :slow-view-beside-pass :slow-view-beside-start :slow-view-beside-session :slow-view-beside-steer :slow-view-beside-reply
   :asked-again :mail-seen-again :session-died :usage-limit :mirror-failed])

(defn- controller-run [seed]
  (let [profile (nth [sim/clean-profile sim/default-profile sim/chaos-profile] (mod seed 3))]
    (sim-controller/run-tape {:seed seed :profile profile :tape (sim-controller/generate-tape seed 60)})))

(deftest controller-keeps-its-promises-through-crashes-and-slow-views
  ;; Fixed seeds, so the races met hardly vary from run to run: only the
  ;; length of this process's pid and start time can move a disk fault.
  (let [scale (if (= "full" (System/getenv "VARV_PROPS")) 20 1)
        runs (mapv (fn [seed] (assoc (controller-run seed) :seed seed)) (range (* scale 24)))
        reach (apply merge-with + (map :reach runs))]
    (doseq [{:keys [seed violations]} runs :when (seq violations)]
      (is (empty? violations) (str "seed " seed)))
    (is (empty? (remove reach controller-reach)) (str "races never met; met " reach))))

(deftest controller-sweep-is-deterministic
  (doseq [seed [1 2 3]]
    (is (= (controller-run seed) (controller-run seed)) (str "seed " seed))))

(defn- heavy-told-wrong
  "Take, release and look at the heavy slot as STEPS say: a pass must tell the
  holder exactly when it is not the one last told."
  [steps]
  (let [root (str (fs/create-temp-dir {:prefix "varv-sim-heavy-"}))
        lock (heavy/lock-file)
        told (atom [])
        holder (atom nil)
        held #(some? (:holder (heavy/queue-now lock)))
        release! #(when-let [h @holder] (.close (:in h)) @h (reset! holder nil))
        c (super/init-controller! {:dir (str (fs/path root "ctrl")) :conversations (str (fs/path root "convs")) :single-threaded? true :skip-lock? true
                                   :notify-views! (constantly nil) :mirror! #(when (contains? % :heavy-holder) (swap! told conj (:heavy-holder %)))
                                   :sessions {:machine (constantly {}) :sweep! (constantly {})}})]
    (fs/create-dirs (fs/parent lock))
    (try
      (reduce (fn [due step]
                (case step
                  :take (do (when-not @holder (reset! holder (p/process {:err :string} "flock" lock "cat")) (hermetic/wait-for held)) due)
                  :release (do (release!) due)
                  :pass (let [now (when @holder (str "pid " (:holder (heavy/queue-now lock))))
                              due (cond-> due (not= [now] (take-last 1 due)) (conj now))]
                          (super/step-pass! c)
                          (props/reached! :told-of-a-holder (some? now))
                          (props/reached! :told-it-is-free-again (and (nil? now) (< 1 (count due))))
                          (if (= due @told) due (reduced {:due due :told @told})))))
              [] steps)
      (finally (release!) (super/stop! c) (fs/delete-tree root)))))

(def ^:private heavy-steps
  "Steps, nine cases in ten with a slot seen taken and then seen free somewhere
  in them: four trials, as --fast runs, must reach both claims."
  (let [any (fn [lo hi] (gen/vector (gen/elements [:take :release :pass :pass]) lo hi))]
    (gen/frequency [[9 (gen/fmap (fn [[before after]] (vec (concat before [:take :pass :release :pass] after)))
                                 (gen/tuple (any 0 4) (any 0 4)))]
                    [1 (any 4 12)]])))

(deftest heavy-slot-holder-is-mirrored-as-it-changes
  (props/check "heavy holder facts" 12
               (prop/for-all [steps heavy-steps]
                 (vector? (heavy-told-wrong steps)))
               :explain heavy-told-wrong :full 100 :reach [:told-of-a-holder :told-it-is-free-again]))

(def ^:private mutations-file (str (fs/path hermetic/varv-dir "test" "varv" "sim" "mutations.edn")))

(defn- hunt-in
  "Hunt every mutation of FAULTS in the planted copy DIR with VARV_FAULTS set
  to ACTIVE (\"\" for none): {name (varv.sim.world/hunt result)}."
  [dir faults active]
  (let [code (pr-str `(do (require 'varv.sim.world)
                          (prn (into {} (for [{:keys [~'name ~'profile ~'seeds ~'sim]} '~faults]
                                          [~'name (varv.sim.world/hunt
                                                   {:seeds (apply range ~'seeds) :sim (or ~'sim '~'varv.sim.world)
                                                    :profile (merge (get varv.sim.world/profiles (:base ~'profile))
                                                                    (:set ~'profile))})])))))
        {:keys [exit out err]} (p/shell {:dir dir :out :string :err :string :continue true
                                         :extra-env {"VARV_FAULTS" active}}
                                        "snabb" "-cp" "src:test" "-e" code)]
    (if (zero? exit)
      (edn/read-string (last (str/split-lines out)))
      {::error (str "exit " exit ": " err)})))

(deftest production-mutations-are-caught-and-shrunk-under-15-events
  ;; Each fault is a regression of the real model or store (the WAL pragmas,
  ;; the answered-in-chat boundary, the Worker cap, dead letters, message ids),
  ;; not a switch in the harness; one planted copy runs them all, and with none active must
  ;; be clean.
  (let [{:keys [faults]} (edn/read-string (slurp mutations-file))
        fast? (= "fast" (System/getenv "VARV_TEST_BUDGET"))
        active-faults (if fast? (vec (take 2 faults)) faults)
        dir (str (fs/create-temp-dir {:prefix "varv-sim-mutants-"}))]
    (try
      (is (empty? (faults/problems hermetic/varv-dir faults)) "every mutation still finds its line")
      ;; Without principles/ no workflow is valid, and no Worker would start.
      (doseq [part ["src" "test" "principles"]]
        (fs/copy-tree (fs/path hermetic/varv-dir part) (fs/path dir part)))
      (faults/plant! dir active-faults)
      (let [clean-specs (vec (map-indexed (fn [i spec] (assoc spec :name (str "clean-" i)))
                                          (distinct (map #(select-keys % [:profile :seeds :sim]) active-faults))))
            clean-fut (future (hunt-in dir clean-specs ""))
            runs (into {} (for [{:keys [name] :as f} active-faults] [name (future (hunt-in dir [f] name))]))]
        (let [clean-res @clean-fut]
          (doseq [{:keys [name]} clean-specs]
            (is (= nil (get clean-res name))
                (str "with no mutation active every hunt must be clean: " (pr-str clean-res)))))
        (doseq [{:keys [name caught-as]} active-faults
                :let [found (get @(get runs name) name)]]
          (testing name
            (is (= caught-as (:violation found)) (str name " was not caught as " caught-as ": " (pr-str @(get runs name))))
            (is (= caught-as (:shrunk-violation found)) (str "the shrunk tape for " name " does not reproduce it: " (pr-str found)))
            (is (< (count (:tape found)) 15) (str "the shrunk tape for " name " has " (count (:tape found)) " events")))))
      (finally (fs/delete-tree dir)))))

;;; ---- Deterministic single-threaded controller scenarios (migrated from super_test.clj) ----
;;; Zero sleeps, zero mocks: real SQLite, real varv.workflow, real varv.inbox, virtual clock.

(defn- make-sim-controller
  "Open a deterministic single-threaded controller on DIR/CONVS with virtual CLOCK.
  Pass shared RNG and ID-SEQ atoms across restarts on the same DIR so tokens and
  command IDs never collide with prior commits in super.db."
  [{:keys [dir convs ws clock rng id-seq opened opts launch-extra]}]
  (let [rng (or rng (sim/make-rng 0x51a7))
        id-seq (or id-seq (atom 0))
        launch (merge {:workspace! (fn [_ w] (str (fs/create-dirs (fs/path ws (str (:thread w) "-" (:generation w))))))
                       :open! (fn [spec] (when opened (swap! opened conj spec)) (str "buf-" (:conversation spec)))
                       :land! (fn [_] {:landed nil})
                       :retire! (constantly nil)
                       :release! (constantly nil)
                       :host-up? (constantly true)
                       :wake-host! (constantly nil)}
                      launch-extra)]
    (super/init-controller!
     (merge {:dir dir
             :conversations convs
             :single-threaded? true
             :skip-lock? true
             :scan-ms 10
             :health-ms 1000
             :restart-grace-ms 30000
             :now #(deref clock)
             :rng (fn [n]
                    (let [b (byte-array n)]
                      (dotimes [i n] (aset b i (unchecked-byte (sim/rand-range! rng 0 256))))
                      b))
             :new-id #(str "sim-id-" (swap! id-seq inc))
             :sessions {:machine (constantly {:mem-total-mb 16384 :mem-available-mb 8192 :swap-used-mb 0})
                        :sweep! (fn [_] {:shells-ended 0 :timers-swept 0 :mail-timers 0})}
             :launch launch}
            opts))))

(defn- sim-call!
  "Call controller C synchronously, injecting owner token unless :token is given."
  [c req]
  (let [tok (or (:token req) (str/trim (slurp (str (fs/path (:dir c) "token")))))]
    (super/handle-request! c (assoc req :token tok))))

(defn- drain-mailbox! [c conv]
  (let [root (str (fs/path (:conversations c) conv))]
    (doseq [m (inbox/pending root)] (inbox/ack! {:root root} (:id m)))))

(defn- start-sim-worker!
  "Start a Worker on THREAD, optionally announce its live session in agent.json
  (default true), deliver & ack its brief, and return {:resp :token}."
  [c opened thread & {:keys [announce?] :or {announce? true} :as extra}]
  (let [args (merge {:thread thread :workflow :investigation :brief "look" :repo (str (fs/home))}
                    (dissoc extra :announce?))
        r (sim-call! c {:command :start-worker! :args args})]
    (when (:ok r)
      (when-let [wid (:id (:ok r))]
        (let [conv (str "super-" wid)]
          (when announce?
            (inbox/announce! {:root (str (fs/path (:conversations c) conv)) :project "p"} false))
          (super/step-pass! c)
          (drain-mailbox! c conv)
          (super/step-pass! c))))
    {:resp r :token (:token (last @opened))}))

(deftest restarted-controller-replays-without-renotifying-and-notifies-new-asks
  (let [root (fs/create-temp-dir {:prefix "varv-sim-notify-"})
        dir (str (fs/path root "ctrl"))
        convs (str (fs/path root "convs"))
        ws (str (fs/path root "ws"))
        clock (atom 1765843200000)
        rng (sim/make-rng 0x51a7)
        id-seq (atom 0)
        opened (atom [])
        log (atom [])
        notify-impl {:show! (fn [n _] (swap! log conj [:show (:keys n) (:urgency n)]) {})
                     :close! (fn [shown] (swap! log conj [:close (:key shown)]))}
        open-ctrl #(make-sim-controller {:dir dir :convs convs :ws ws :clock clock :rng rng :id-seq id-seq :opened opened
                                         :opts {:policy {:notify-delay-seconds 0} :notify notify-impl}})]
    (try
      (let [c (open-ctrl)]
        (sim-call! c {:command :thread! :args {:title "Alt+W closes windows"}})
        (let [{:keys [token]} (start-sim-worker! c opened "T1")]
          ;; Live ask notifies once, and answering closes that notification.
          (sim-call! c {:token token :command :ask!
                        :args {:kind :question :text "Keep alias?"
                               :options [{:id "no" :label "No"} {:id "yes" :label "Yes"}]
                               :stopped true}})
          (super/step-pass! c)
          (is (= [[:show #{[:ask "a1"]} :normal]] @log) "live ask notifies once")
          (let [v (:asks-version (:ok (sim-call! c {:command :thread :args {:id "T1"}})))]
            (sim-call! c {:command :reply! :args {:thread "T1" :asks-version v :picks {"a1" "no"}}})
            (super/step-pass! c)
            (is (= [[:show #{[:ask "a1"]} :normal] [:close "T1"]] @log) "answering closes the notification"))
          ;; Open a second ask and restart before notifying (after replay-grace-ms): replayed ask must not show.
          (sim-call! c {:token token :command :ask!
                        :args {:kind :question :text "Open across restart?"
                               :options [{:id "y" :label "Yes"}] :stopped true}})
          (super/stop! c)
          (swap! clock + (+ notify/replay-grace-ms 1000))
          (reset! log [])
          (let [c2 (open-ctrl)]
            (try
              (super/step-pass! c2)
              (is (contains? (:notified @(:state c2)) [:ask "a2"]) "replayed ask is recorded")
              (is (= [] @log) "replayed ask is not shown again")
              (sim-call! c2 {:token token :command :ask!
                             :args {:kind :question :text "And Cmd+W?" :options [{:id "y" :label "Yes"}]}})
              (super/step-pass! c2)
              (is (= [[:show #{[:ask "a3"]} :normal]] @log) "a new live ask after restart notifies once")
              (is (= (store/replay (:db c2)) @(:state c2)))
              (finally (super/stop! c2))))))
      (finally (fs/delete-tree root)))))

(deftest usage-limit-pause-staggered-resume-and-cancel-across-restart
  (let [root (fs/create-temp-dir {:prefix "varv-sim-pause-"})
        dir (str (fs/path root "ctrl"))
        convs (str (fs/path root "convs"))
        ws (str (fs/path root "ws"))
        base-ms 1765843200000
        clock (atom (- base-ms 600000))
        rng (sim/make-rng 0x51a8)
        id-seq (atom 0)
        opened (atom [])
        router-root (str (fs/path convs "router"))
        w-root (str (fs/path convs "super-W1"))
        limit! (fn [r at] (inbox/announce! {:root r :limit {:at at :until (+ at 60000) :window "5-hour" :text "5-hour limit"}} false))
        texts (fn [r] (mapv :text (inbox/pending r)))
        paused (fn [c] (set (map first (model/pauses @(:state c)))))
        open-ctrl #(make-sim-controller {:dir dir :convs convs :ws ws :clock clock :rng rng :id-seq id-seq :opened opened})]
    (try
      (let [c (open-ctrl)]
        (sim-call! c {:command :register-router! :args {:conversation "router"}})
        (sim-call! c {:command :thread! :args {:title "limited"}})
        (start-sim-worker! c opened "T1")
        (limit! router-root (- base-ms 300000))
        (limit! w-root (- base-ms 300000))
        (super/step-pass! c)
        (is (= #{"router" "W1"} (paused c)) "observe-limits! pauses both from agent.json")
        (sim-call! c {:command :say! :args {:text "hello" :origin :emacs}})
        (sim-call! c {:command :steer! :args {:thread "T1" :text "also this"}})
        (super/step-pass! c)
        (is (= [] (texts router-root) (texts w-root)) "mail is held while paused")
        (super/stop! c)
        ;; Restart past reset time: Router resumes first, W1 waits out stagger.
        (reset! clock base-ms)
        (let [c2 (open-ctrl)]
          (try
            ;; First pass fires the due pause-ended timer for Router; second dispatches its released mail.
            (super/step-pass! c2)
            (super/step-pass! c2)
            (is (= #{"W1"} (paused c2)) "after restart Router resumes first")
            (let [[hello resumed] (texts router-root)]
              (is (str/includes? hello "hello") "held message arrives first")
              (is (str/includes? resumed "[Resumed]")))
            (swap! clock + 1000)
            (super/step-pass! c2)
            (is (= #{"W1"} (paused c2)) "Worker waits out stagger")
            (swap! clock + 46000)
            (super/step-pass! c2)
            (super/step-pass! c2)
            (is (empty? (paused c2)))
            (is (= 2 (count (texts w-root))))
            (is (str/includes? (first (texts w-root)) "also this"))
            (is (str/starts-with? (second (texts w-root)) "[Resumed]"))
            (is (= :working (get-in @(:state c2) [:workers "W1" :state])) "a pause never fails the Worker")
            (drain-mailbox! c2 "router")
            (drain-mailbox! c2 "super-W1")
            (super/step-pass! c2)
            (let [launched (count @opened)]
              (limit! w-root (- base-ms 1000))
              (super/step-pass! c2)
              (is (= #{"W1"} (paused c2)))
              (is (= "W1" (:ok (sim-call! c2 {:command :resume! :args {:thread "T1"}}))) "manual resume lifts pause")
              (super/step-pass! c2)
              (is (empty? (paused c2)))
              (is (seq (texts w-root)))
              (is (= launched (count @opened)) "manual resume does not reopen a live session"))
            (limit! router-root (- base-ms 1000))
            (super/step-pass! c2)
            (is (= #{"router"} (paused c2)))
            (sim-call! c2 {:command :pause-ended! :args {:subject "router" :how :cancel}})
            (super/step-pass! c2)
            (is (empty? (paused c2)))
            (is (= [] (texts router-root)) "cancel-pause sends no [Resumed] mail")
            (is (= (store/replay (:db c2)) @(:state c2)))
            (finally (super/stop! c2)))))
      (finally (fs/delete-tree root)))))

(deftest deadlines-fire-once-and-host-down-or-refused-launch-handled-across-restart
  (let [root (fs/create-temp-dir {:prefix "varv-sim-deadline-"})
        dir (str (fs/path root "ctrl"))
        convs (str (fs/path root "convs"))
        ws (str (fs/path root "ws"))
        clock (atom 1765843200000)
        rng (sim/make-rng 0x51a9)
        id-seq (atom 0)
        up (atom false)
        opened (atom [])
        notified (atom [])
        fail-open (atom false)
        open-ctrl #(make-sim-controller
                    {:dir dir :convs convs :ws ws :clock clock :rng rng :id-seq id-seq :opened opened
                     :opts {:policy {:workers 2 :notify-delay-seconds 0}
                            :restart-grace-ms -1
                            :notify {:show! (fn [n _] (swap! notified conj (:keys n)) {}) :close! (fn [_])}}
                     :launch-extra {:host-up? (fn [] @up)
                                    :open! (fn [spec]
                                             (cond
                                               (not @up) (throw (ex-info "varv host is not running" {:error :no-host}))
                                               @fail-open (throw (ex-info "No such directory: /w" {:error :invalid}))
                                               :else (do (swap! opened conj spec) (str "buf-" (:conversation spec)))))}})
        fired (fn [c] (mapv (comp (juxt :kind :subject) :data)
                            (filter #(= :timer-fired (:kind %)) (store/events (:db c)))))]
    (try
      (let [c (open-ctrl)]
        (sim-call! c {:command :thread! :args {:title "slow start"}})
        (let [r (sim-call! c {:command :start-worker! :args {:thread "T1" :workflow :investigation :brief "look" :repo (str (fs/home))}})]
          (is (= :starting (:state (:ok r))) "host down keeps Worker :starting instead of failing"))
        (swap! clock + (* 9 60000))
        (super/step-pass! c)
        (is (= [] (fired c)) "no deadline fires before 10 min")
        (super/stop! c)
        (swap! clock + 61000)
        (let [c2 (open-ctrl)]
          (try
            (super/step-pass! c2)
            (is (= [[:notify [:needs-human "W1"]]] (fired c2)) "deadline fires once after restart")
            (swap! clock + (* 60 60000))
            (super/step-pass! c2)
            (is (= [[:notify [:needs-human "W1"]]] (fired c2)) "never fires twice")
            (is (= :starting (get-in @(:state c2) [:workers "W1" :state])) "nothing is killed")
            ;; Host comes up -> reconcile opens W1 to :working.
            (reset! up true)
            (super/reconcile! c2)
            (is (= :working (get-in @(:state c2) [:workers "W1" :state])))
            (is (= ["super-W1"] (map :conversation @opened)))
            ;; Refused launch fails W2 and frees its slot so T3 is not queued behind it.
            (reset! fail-open true)
            (sim-call! c2 {:command :thread! :args {:title "refused"}})
            (let [r2 (sim-call! c2 {:command :start-worker! :args {:thread "T2" :workflow :investigation :brief "b" :repo (str (fs/home))}})]
              (is (= :invalid (:error r2)))
              (is (= :failed (get-in @(:state c2) [:workers "W2" :state]))))
            (reset! fail-open false)
            (sim-call! c2 {:command :thread! :args {:title "after-fail"}})
            (let [r3 (sim-call! c2 {:command :start-worker! :args {:thread "T3" :workflow :investigation :brief "b" :repo (str (fs/home))}})]
              (is (= :working (:state (:ok r3))) "failed W2 freed its slot"))
            (is (= (store/replay (:db c2)) @(:state c2)))
            (finally (super/stop! c2)))))
      (finally (fs/delete-tree root)))))

(deftest crash-mid-outbox-send-and-cancel-row-settle-once-across-restart
  (let [root (fs/create-temp-dir {:prefix "varv-sim-outbox-"})
        dir (str (fs/path root "ctrl"))
        convs (str (fs/path root "convs"))
        ws (str (fs/path root "ws"))
        clock (atom 1765843200000)
        rng (sim/make-rng 0x51aa)
        id-seq (atom 0)
        opened (atom [])
        w-root (str (fs/path convs "super-W1"))
        open-ctrl #(make-sim-controller {:dir dir :convs convs :ws ws :clock clock :rng rng :id-seq id-seq :opened opened})]
    (try
      (let [c (open-ctrl)]
        (sim-call! c {:command :thread! :args {:title "plan"}})
        (start-sim-worker! c opened "T1")
        (super/stop! c)
        ;; Simulate crash after writing steer mailbox file, before recording :outbox-sent!.
        (let [db (store/open (str (fs/path dir "super.db")))
              st (try (:state (store/commit! db (store/replay db) :owner
                                             {:id "s1" :command :steer! :args {:thread "T1" :text "use plan B"}}))
                      (finally (store/close! db)))
              row (some #(when (= :steer (:delivery %)) %) (vals (:outbox st)))
              msg-id (model/message-id (:id row))]
          (is (= :pending (:state row)))
          (inbox/send! w-root (:text row) nil {:kind :steer :message-id msg-id})
          (let [c2 (open-ctrl)]
            (try
              (super/step-pass! c2)
              (is (= :sent (get-in @(:state c2) [:outbox (:id row) :state])))
              (is (= [{:id msg-id :kind "steer" :text "[Steering] use plan B"}] (inbox/pending w-root))
                  "exactly one mailbox file under the row's message-id")
              (inbox/ack! {:root w-root} msg-id)
              (super/step-pass! c2)
              (is (= :done (get-in @(:state c2) [:outbox (:id row) :state])))
              (super/step-pass! c2)
              (is (= [] (inbox/pending w-root)) "acked message is never resent")
              ;; Cancel with live session: waits for cancel outbox ack across restart.
              (is (= {:ok "W1"} (sim-call! c2 {:command :cancel! :args {:thread "T1" :reason "stop now"}})))
              (super/step-pass! c2)
              (let [crow (some #(when (= :cancel (:delivery %)) %) (vals (:outbox @(:state c2))))
                    cmsg (model/message-id (:id crow))]
                (is (= :sent (get-in @(:state c2) [:outbox (:id crow) :state])))
                (is (= :cancelling (get-in @(:state c2) [:workers "W1" :state])))
                (super/stop! c2)
                (let [c3 (open-ctrl)]
                  (try
                    (super/step-pass! c3)
                    (super/reconcile! c3)
                    (is (= :cancelling (get-in @(:state c3) [:workers "W1" :state])) "still waiting after restart")
                    (is (= [cmsg] (map :id (inbox/pending w-root))) "no duplicate cancel row")
                    (inbox/ack! {:root w-root} cmsg)
                    (super/step-pass! c3)
                    (super/reconcile! c3)
                    (is (= :cancelled (get-in @(:state c3) [:workers "W1" :state])))
                    (is (= :done (get-in @(:state c3) [:outbox (:id crow) :state])))
                    (is (= {:cancel-requested 1 :worker-finished 1}
                           (select-keys (frequencies (map :kind (store/events (:db c3))))
                                        [:cancel-requested :worker-finished])))
                    (is (= (store/replay (:db c3)) @(:state c3)))
                    (finally (super/stop! c3)))))
              (finally (when-not @(:stopped c2) (super/stop! c2)))))))
      (finally (fs/delete-tree root)))))

(deftest finish-effects-and-retries-settle-idempotently-across-restarts
  (let [root (fs/create-temp-dir {:prefix "varv-sim-effects-"})
        dir (str (fs/path root "ctrl"))
        convs (str (fs/path root "convs"))
        ws (str (fs/path root "ws"))
        clock (atom 1765843200000)
        rng (sim/make-rng 0x51ab)
        id-seq (atom 0)
        opened (atom [])
        ran (atom [])
        retire-tries (atom 0)
        open-ctrl #(make-sim-controller
                    {:dir dir :convs convs :ws ws :clock clock :rng rng :id-seq id-seq :opened opened
                     :launch-extra {:retire! (fn [w]
                                               (if (and (= "W1" (:id w)) (< (swap! retire-tries inc) 3))
                                                 (throw (ex-info "jj is locked" {}))
                                                 (do (swap! ran conj [:retire (:id w)]) nil)))
                                    :advance! (fn [{:keys [tip]}] (swap! ran conj [:advance tip]) :moved)}})
        effect-events (fn [c] (mapv (juxt :kind (comp :kind :data))
                                    (filter #(= :effect-done (:kind %)) (store/events (:db c)))))]
    (try
      (let [c (open-ctrl)]
        (doseq [t ["lands" "fails"]] (sim-call! c {:command :thread! :args {:title t}}))
        (start-sim-worker! c opened "T1")
        (start-sim-worker! c opened "T2")
        (let [runs [(get-in @(:state c) [:workers "W1" :wf-run])
                    (get-in @(:state c) [:workers "W2" :wf-run])]]
          (is (= [:active :active] (map #(:status (workflow/status %)) runs)))
          (super/stop! c)
          ;; Simulate crash right after finish commits, before any effect runs.
          (let [db (store/open (str (fs/path dir "super.db")))]
            (try (reduce (fn [st cmd] (:state (store/commit! db st :controller cmd)))
                         (store/replay db)
                         [{:id "f1" :command :finish-worker! :args {:worker "W1" :state-after :done :landed "tip1"}}
                          {:id "f2" :command :finish-worker! :args {:worker "W2" :state-after :failed :reason "gave up"}}])
                 (finally (store/close! db))))
          (is (= [] @ran))
          (let [c2 (open-ctrl)]
            (try
              (is (= [:stop-jobs :close-wf :advance :retire] (get-in @(:state c2) [:workers "W1" :owes])))
              (is (= [:stop-jobs :close-wf :retire] (get-in @(:state c2) [:workers "W2" :owes])))
              ;; Three passes past health-ms let W1's failing :retire! succeed on attempt 3.
              (dotimes [_ 3] (swap! clock + 2000) (super/step-pass! c2))
              (is (= 3 @retire-tries))
              (is (= [[:advance "tip1"] [:retire "W1"]] @ran) "failed W2 workspace stays until archived")
              (is (= [:abandoned :abandoned] (map #(:status (workflow/status %)) runs)))
              (is (= {:ok "T2"} (sim-call! c2 {:command :archive! :args {:thread "T2"}})))
              (swap! clock + 2000)
              (super/step-pass! c2)
              (is (= [[:advance "tip1"] [:retire "W1"] [:retire "W2"]] @ran))
              (is (= 7 (count (effect-events c2))))
              (is (= (store/replay (:db c2)) @(:state c2)))
              (finally (super/stop! c2))))
          (let [c3 (open-ctrl)]
            (try
              (swap! clock + 2000)
              (super/step-pass! c3)
              (super/reconcile! c3)
              (is (= 3 (count @ran)) "a second restart runs no effect again")
              (is (= 7 (count (effect-events c3))))
              (finally (super/stop! c3))))))
      (finally (fs/delete-tree root)))))

(deftest dead-session-frees-slot-resumes-with-model-and-rebooted-jobs-and-reopens-on-reply-or-steer
  (let [root (fs/create-temp-dir {:prefix "varv-sim-resume-"})
        dir (str (fs/path root "ctrl"))
        convs (str (fs/path root "convs"))
        ws (str (fs/path root "ws"))
        clock (atom 1765843200000)
        opened (atom [])
        fable "claude/claude-fable-5-2"
        c (make-sim-controller {:dir dir :convs convs :ws ws :clock clock :opened opened
                                :opts {:policy {:workers 2 :worker-models [fable] :auto-resumes 0}
                                       :restart-grace-ms -1}})]
    (try
      (doseq [t ["fable" "plain" "third" "fourth"]]
        (sim-call! c {:command :thread! :args {:title t}}))
      (is (= :invalid (:error (:resp (start-sim-worker! c opened "T1" :model "claude/typo")))) "unknown model refused")
      (let [{t1-tok :token} (start-sim-worker! c opened "T1" :model fable :announce? false)
            _ (start-sim-worker! c opened "T2" :announce? false)
            a1 (:ok (sim-call! c {:token t1-tok :command :ask!
                                  :args {:kind :question :text "ok?" :options [{:id "y" :label "Yes"}]}}))]
        (is (= [fable nil] (map :model @opened)))
        ;; With no agent.json, reconcile marks W1 and W2 :session-ended, freeing both slots.
        (dotimes [_ 2] (super/reconcile! c))
        (is (model/session-ended? (get-in @(:state c) [:workers "W1"])))
        (is (not (model/holds-slot? @(:state c) (get-in @(:state c) [:workers "W1"]))))
        (is (= :working (:state (:ok (:resp (start-sim-worker! c opened "T3"))))) "slot freed under cap=2")
        (is (= :working (:state (:ok (:resp (start-sim-worker! c opened "T4"))))))
        (is (= :cap-full (:error (sim-call! c {:command :resume! :args {:thread "T1"}}))) "resume respects cap")
        (sim-call! c {:command :finish-worker! :args {:worker "W3" :state-after :failed :reason "done"}})
        ;; Plant a rebooted job marker on W1 before resuming.
        (let [jobs (fs/create-dirs (fs/path convs "super-W1" "jobs"))]
          (spit (str (fs/path jobs "build.cmd")) "sleep 1000")
          (spit (str (fs/path jobs "build.pid")) "999999")
          (spit (str (fs/path jobs "build.start")) "1")
          (spit (str (fs/path jobs "build.boot")) "an-earlier-boot"))
        (super/reconcile! c)
        (is (= :session-ended (get-in @(:state c) [:workers "W1" :health :classification])))
        ;; Reply to dead W1 automatically reopens it with its model and revokes the old token.
        (let [v (get-in @(:state c) [:threads "T1" :asks-version])
              before-launches (count @opened)]
          (sim-call! c {:command :reply! :args {:thread "T1" :asks-version v :picks {a1 "y"}}})
          (is (= (inc before-launches) (count @opened)) "reply reopens dead session")
          (is (= ["super-W1" fable] ((juxt :conversation :model) (last @opened))) "reopen preserves model")
          (is (= :unauthorized (:error (sim-call! c {:token t1-tok :command :note! :args {:text "old"}}))) "old token revoked")
          (is (some #(re-find #"jobs build died unfinished" (str (:text %))) (vals (:outbox @(:state c))))
              "recovery mail reports rebooted job"))
        ;; Steering dead W2 also reopens it automatically once a slot is free.
        (sim-call! c {:command :finish-worker! :args {:worker "W4" :state-after :failed :reason "done"}})
        (let [before-launches (count @opened)
              r (sim-call! c {:command :steer! :args {:thread "T2" :text "continue"}})]
          (is (= {:worker "W2" :resumed true} (:ok r)))
          (is (= (inc before-launches) (count @opened)))
          (is (not (model/session-ended? (get-in @(:state c) [:workers "W2"])))))
        (is (= (store/replay (:db c)) @(:state c))))
      (finally (super/stop! c) (fs/delete-tree root)))))

(deftest router-restarts-when-idle-and-internal-events-suppress-view-pushes
  (let [root (fs/create-temp-dir {:prefix "varv-sim-router-"})
        dir (str (fs/path root "ctrl"))
        convs (str (fs/path root "convs"))
        ws (str (fs/path root "ws"))
        clock (atom 1765843200000)
        opened (atom [])
        router-opens (atom [])
        pushes (atom 0)
        router-root (str (fs/path convs "router"))
        request (fs/path dir super/router-restart-file)
        c (make-sim-controller
           {:dir dir :convs convs :ws ws :clock clock :opened opened
            :opts {:manage-router true :restart-grace-ms -1 :router-idle-ms 5000
                   :notify-views! (fn [_] (swap! pushes inc))}
            :launch-extra {:open-router! (fn [{:keys [conversation token]}]
                                           (swap! router-opens conj [conversation token])
                                           (inbox/announce! {:root router-root :project "router"} false))}})]
    (try
      (super/reconcile! c)
      (is (= 1 (count @router-opens)) "ensure-router! starts Router once host is up")
      ;; Multiple say! messages batch as separate files in Router mailbox.
      (is (= {:ok {:to :router}} (sim-call! c {:command :say! :args {:text "first msg" :origin :rex}})))
      (is (= {:ok {:to :router}} (sim-call! c {:command :say! :args {:text "second msg" :origin :voice}})))
      (super/step-pass! c)
      (is (= 2 (count (inbox/pending router-root))) "one mailbox file per Router outbox row")
      (drain-mailbox! c "router")
      (super/step-pass! c)
      ;; Busy Router defers restart-router request.
      (inbox/announce! {:root router-root :project "router"} true)
      (spit (str request) "{:by \"test\"}")
      (super/step-pass! c)
      (is (= 1 (count @router-opens)) "busy Router is not restarted")
      (is (fs/exists? request))
      ;; Idle Router with unread mailbox also defers restart.
      (inbox/announce! {:root router-root :project "router"} false)
      (let [m (inbox/send! router-root "unread" nil {})]
        (super/step-pass! c)
        (is (= 1 (count @router-opens)) "Router with pending mail is not restarted")
        (inbox/ack! {:root router-root} (:id m)))
      ;; First idle look starts the idle timer; after router-idle-ms it restarts and revokes old token.
      (super/step-pass! c)
      (is (= 1 (count @router-opens)) "waits out router-idle-ms")
      (swap! clock + 5001)
      (super/step-pass! c)
      (is (= 2 (count @router-opens)) "restarts once idle for router-idle-ms")
      (is (not (fs/exists? request)))
      (is (= :unauthorized (:error (sim-call! c {:token (second (first @router-opens)) :command :threads}))))
      (is (= {:ok []} (sim-call! c {:token (second (second @router-opens)) :command :threads})))
      ;; Absent Router drops restart request without opening.
      (fs/delete-if-exists (fs/path router-root "agent.json"))
      (spit (str request) "{}")
      (is (= :dropped (super/restart-router-when-idle! c)))
      (is (not (fs/exists? request)))
      (is (= 2 (count @router-opens)))
      ;; Steady health, outbox-sent/acked, and job-exited do not push Inbox reloads; milestone does.
      (sim-call! c {:command :thread! :args {:title "quiet pushes"}})
      (let [{:keys [token]} (start-sim-worker! c opened "T1")]
        (dotimes [_ 2] (super/reconcile! c))
        (let [steady @pushes]
          (super/reconcile! c)
          (is (= steady @pushes) "steady health pass pushes no reload")
          (sim-call! c {:command :job-exited! :args {:worker "W1" :job "j1" :exit 0 :log "/tmp/j1.log"}})
          (is (= steady @pushes) "job-exited pushes no reload")
          (sim-call! c {:token token :command :milestone! :args {:text "real progress"}})
          (is (> @pushes steady) "milestone pushes reload")))
      (is (= (store/replay (:db c)) @(:state c)))
      (finally (super/stop! c) (fs/delete-tree root)))))
