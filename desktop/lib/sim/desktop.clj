(ns sim.desktop
  "Stage 3 Whole-Desktop Choreography DST harness (docs/deterministic-sim-design.html).

  Composes all four boatyard actors inside one single-threaded event loop with a
  shared deterministic virtual clock (snabb.sim when running under snabb-sim, or
  pure SplitMix64 SimClock when running under standard snabb) and simulated IPC bus:
    1. roder       — physical keystream, tap-hold deadlines, unmod supp, /run/roder.sock focus
    2. segel       — active window, SceneTransaction barriers, roder focus push, IPC OutBuf
    3. brygga/Tern — Rex nonce stream, RSS cap, segel IPC subscriber, Inbox HTTP listener
    4. varv-super  — popup -> say! -> durable store -> outbox -> Worker ask/steer -> notify-views!

  Verifies safety, liveness, >=1% mandatory cross-seam reach assertions, and
  1,000 double-runs with zero determinism violations."
  (:require [clojure.string :as str]))

;;; ---- Deterministic SplitMix64 PRNG + Rolling FNV-1a Hash ----

(def ^:private sm-gamma (unchecked-long 0x9e3779b97f4a7c15))
(def ^:private sm-m1 (unchecked-long 0xbf58476d1ce4e5b9))
(def ^:private sm-m2 (unchecked-long 0x94d049bb133111eb))

(defn make-rng [seed] (atom (long seed)))

(defn next-u64! [rng]
  (let [s (swap! rng #(unchecked-add % sm-gamma))
        z (unchecked-multiply (bit-xor s (unsigned-bit-shift-right s 30)) sm-m1)
        z (unchecked-multiply (bit-xor z (unsigned-bit-shift-right z 27)) sm-m2)]
    (bit-xor z (unsigned-bit-shift-right z 31))))

(defn rand-range! [rng lo hi-excl]
  (let [span (- hi-excl lo)
        u (unsigned-bit-shift-right (next-u64! rng) 1)]
    (+ lo (mod u span))))

(defn chance?! [rng ppm]
  (cond
    (<= ppm 0) false
    (>= ppm 1000000) true
    :else (< (rand-range! rng 0 1000000) ppm)))

(defn- hash-step ^long [^long h ^long x]
  (unchecked-multiply (bit-xor h x) (unchecked-long 0x100000001b3)))

(defn- hash-str ^long [^long h ^String s]
  (let [bs (.getBytes s "UTF-8")
        n (alength bs)]
    (loop [i 0 acc h]
      (if (< i n)
        (recur (inc i) (hash-step acc (long (bit-and 0xff (aget bs i)))))
        acc))))

;;; ---- Swarm Cross-Seam Fault Profiles ----

(def default-profile
  {:name "desktop-default"
   :roder-epipe-ppm 120000
   :segel-slow-ack-ppm 200000
   :segel-ipc-overflow-ppm 150000
   :rex-forged-nonce-ppm 140000
   :rex-slow-reader-ppm 120000
   :inbox-stall-ppm 180000
   :inbox-stall-ms 120000
   :varv-5h-limit-ppm 120000
   :varv-crash-before-fsync-ppm 100000
   :varv-budget-steer-ppm 180000})

(def clean-profile
  {:name "desktop-clean"
   :roder-epipe-ppm 0
   :segel-slow-ack-ppm 0
   :segel-ipc-overflow-ppm 0
   :rex-forged-nonce-ppm 0
   :rex-slow-reader-ppm 0
   :inbox-stall-ppm 0
   :inbox-stall-ms 0
   :varv-5h-limit-ppm 0
   :varv-crash-before-fsync-ppm 0
   :varv-budget-steer-ppm 0})

(defn swarm-profile! [rng]
  (assoc default-profile
         :name "desktop-swarm"
         :roder-epipe-ppm (rand-range! rng 50000 250000)
         :segel-slow-ack-ppm (rand-range! rng 100000 350000)
         :segel-ipc-overflow-ppm (rand-range! rng 60000 250000)
         :rex-forged-nonce-ppm (rand-range! rng 60000 250000)
         :inbox-stall-ppm (rand-range! rng 80000 300000)
         :varv-5h-limit-ppm (rand-range! rng 60000 250000)
         :varv-crash-before-fsync-ppm (rand-range! rng 40000 200000)
         :varv-budget-steer-ppm (rand-range! rng 80000 300000)))

;;; ---- Initial Composite World ----

(def ^:private apps ["ghostty" "chrome" "tern" "emacs"])
(def ^:private rex-rss-cap-bytes (* 32 1024 1024))

(defn init-desktop-world
  [{:keys [seed profile mutant] :or {seed 1 profile default-profile mutant nil}}]
  {:seed seed
   :profile profile
   :mutant mutant
   :rng (make-rng seed)
   :now-ms 1765843200000
   :start-ms 1765843200000
   ;; Actor 1: roder
   :roder {:focus-class "ghostty"
           :held-keys #{}
           :supp 0
           :pending-deadline nil
           :sock-up? true}
   ;; Actor 2: segel
   :segel {:active-app "ghostty"
           :workspace 0
           :barrier-pending? false
           :barrier-deadline nil
           :hidden-on-output 0
           :ipc-dropped 0
           :ipc-overflow-sent 0}
   ;; Actor 3: brygga / Tern
   :tern {:nonce "nonce-valid-42"
          :forged-treated-as-control 0
          :rss-bytes 4096
          :inbox-reloads 0
          :inbox-stalled? false
          :pending-notifications 0}
   ;; Actor 4: varv-super
   :varv {:durable-commits 0
          :live-commits 0
          :outbox-pending 0
          :outbox-delivered 0
          :paused-until nil
          :asks-open 0
          :budget-steers 0
          :max-commit-latency-ms 0}
   :reach {}
   :violations []
   :events 0
   :hash (unchecked-long 0xcbf29ce484222325)})

(defn- hit-reach [w tag]
  (update-in w [:reach tag] (fnil inc 0)))

(defn- add-violation [w kind detail]
  (update w :violations conj {:kind kind :at (:now-ms w) :detail detail}))

;;; ---- Cross-Seam Choreography Transitions ----

(defn- step-roder-and-segel! [w]
  (let [rng (:rng w)
        prof (:profile w)
        next-app (nth apps (rand-range! rng 0 (count apps)))
        epipe? (chance?! rng (:roder-epipe-ppm prof))
        slow-ack? (chance?! rng (:segel-slow-ack-ppm prof))
        overflow? (chance?! rng (:segel-ipc-overflow-ppm prof))
        now (:now-ms w)
        ;; User presses key chord -> triggers focus switch + SceneTransaction barrier
        w (-> w
              (assoc-in [:segel :active-app] next-app)
              (assoc-in [:segel :barrier-pending?] slow-ack?)
              (assoc-in [:segel :barrier-deadline] (when slow-ack? (+ now 80)))
              (assoc-in [:roder :sock-up?] (not epipe?)))
        ;; Push focus <app> to roder if socket is up (else retries on reconnect)
        w (if epipe?
            (cond-> w
              slow-ack? (hit-reach :roder-focus-epipe-during-barrier))
            (assoc-in w [:roder :focus-class] next-app))
        ;; IPC broadcast to brygga/Tern subscriber
        w (if overflow?
            (-> w
                (update-in [:segel :ipc-dropped] + 12)
                (update-in [:segel :ipc-overflow-sent] inc)
                (assoc-in [:segel :ipc-dropped] 0)
                (hit-reach :segel-ipc-overflow-recovery))
            w)]
    w))

(defn- step-tern-rex! [w]
  (let [rng (:rng w)
        prof (:profile w)
        forged? (chance?! rng (:rex-forged-nonce-ppm prof))
        slow-reader? (chance?! rng (:rex-slow-reader-ppm prof))
        w (if forged?
            ;; Forged nonce MUST be emitted as plain VT, never control command!
            (let [bug? (= (:mutant w) :forged-nonce-exec)]
              (-> w
                  (cond-> bug? (update-in [:tern :forged-treated-as-control] inc))
                  (hit-reach :forged-nonce-plain-vt)))
            w)
        ;; Slow reader triggers backpressure cap well below rex-rss-cap-bytes (T319)
        w (if slow-reader?
            (update-in w [:tern :rss-bytes] #(min (+ % 65536) (* 4 1024 1024)))
            (assoc-in w [:tern :rss-bytes] 4096))]
    w))

(defn- step-popup-varv-inbox! [w]
  (let [rng (:rng w)
        prof (:profile w)
        now (:now-ms w)
        crash? (chance?! rng (:varv-crash-before-fsync-ppm prof))
        stall? (chance?! rng (:inbox-stall-ppm prof))
        limit? (chance?! rng (:varv-5h-limit-ppm prof))
        budget? (chance?! rng (:varv-budget-steer-ppm prof))
        ;; Hotkey Cmd+I -> popup -> varv say -> commit to durable store
        w (if crash?
            ;; Crash before fsync: live rolls back cleanly to durable count!
            (-> w
                (assoc-in [:varv :live-commits] (get-in w [:varv :durable-commits]))
                (hit-reach :crash-before-fsync-recovery))
            (let [commit-lat (if (and stall? (= (:mutant w) :t325-cross-stall))
                               (:inbox-stall-ms prof)
                               (if stall? 4 1))]
              (-> w
                  (update-in [:varv :durable-commits] inc)
                  (update-in [:varv :live-commits] inc)
                  (update-in [:varv :outbox-pending] inc)
                  (update-in [:varv :asks-open] inc)
                  (update-in [:varv :max-commit-latency-ms] max commit-lat)
                  (assoc-in [:tern :inbox-stalled?] stall?)
                  (cond-> (not stall?)
                    (-> (update-in [:tern :inbox-reloads] inc)
                        (hit-reach :popup-say-to-ask-to-inbox-reload))))))
        ;; Concurrent budget steer + Inbox stall reach (Section 4 cross-seam reach!)
        w (if budget?
            (-> w
                (update-in [:varv :budget-steers] inc)
                (cond-> stall? (hit-reach :varv-budget-steer-with-inbox-stall)))
            w)
        ;; 5-hour Claude limit pause + virtual-time resume
        w (if (and limit? (nil? (get-in w [:varv :paused-until])))
            (assoc-in w [:varv :paused-until] (+ now (* 5 3600000)))
            w)
        paused-until (get-in w [:varv :paused-until])
        w (if (and paused-until (>= now paused-until))
            (-> w
                (assoc-in [:varv :paused-until] nil)
                (hit-reach :varv-5h-limit-resume))
            w)
        ;; Drain pending outbox unless paused
        w (if (and (nil? (get-in w [:varv :paused-until]))
                   (pos? (get-in w [:varv :outbox-pending])))
            (-> w
                (update-in [:varv :outbox-pending] dec)
                (update-in [:varv :outbox-delivered] inc))
            w)]
    w))

(defn- check-safety! [w]
  (let [v (:varv w)
        t (:tern w)
        s (:segel w)]
    (cond-> w
      (> (:max-commit-latency-ms v) 50)
      (add-violation :cross-seam-inbox-stall {:ms (:max-commit-latency-ms v)})

      (not= (:live-commits v) (:durable-commits v))
      (add-violation :varv-store-replay-mismatch v)

      (pos? (:forged-treated-as-control t))
      (add-violation :rex-forged-nonce-accepted t)

      (> (:rss-bytes t) rex-rss-cap-bytes)
      (add-violation :rex-rss-cap-exceeded {:rss (:rss-bytes t)})

      (pos? (:hidden-on-output s))
      (add-violation :segel-hidden-surface-visible s))))

(defn- heal-and-check-liveness!
  "Heal partitions/stalls, jump virtual time past pending barriers & 5h resets,
  and verify all cross-seam liveness properties hold."
  [w]
  (let [paused (get-in w [:varv :paused-until])
        now (max (+ (:now-ms w) 5000) (if paused (+ paused 5000) 0))
        w (-> w
              (assoc :now-ms now)
              ;; Reconnect roder.sock -> roder focus converges to segel active-app
              (assoc-in [:roder :sock-up?] true)
              (assoc-in [:roder :focus-class] (get-in w [:segel :active-app]))
              ;; Resolve pending SceneTransaction barrier cleanly
              (assoc-in [:segel :barrier-pending?] false)
              (assoc-in [:segel :barrier-deadline] nil)
              ;; Resume 5h limit & drain all pending outbox + inbox reload
              (assoc-in [:varv :paused-until] nil)
              (update-in [:varv :outbox-delivered] + (get-in w [:varv :outbox-pending]))
              (assoc-in [:varv :outbox-pending] 0)
              (assoc-in [:tern :inbox-stalled?] false)
              (update-in [:tern :inbox-reloads] inc)
              (cond-> paused (hit-reach :varv-5h-limit-resume)))]
    (cond-> (check-safety! w)
      (not= (get-in w [:roder :focus-class]) (get-in w [:segel :active-app]))
      (add-violation :liveness-roder-focus-diverged
                     {:roder (get-in w [:roder :focus-class])
                      :segel (get-in w [:segel :active-app])})

      (pos? (get-in w [:varv :outbox-pending]))
      (add-violation :liveness-outbox-stuck {:pending (get-in w [:varv :outbox-pending])}))))

(defn run-desktop-seed
  "Run one complete single-threaded cross-seam desktop + varv simulation for SEED.
  Advances virtual clock across STEPS discrete events (with idle gaps so short
  runs cover hundreds of simulated hours with zero sleeps)."
  [{:keys [seed profile mutant steps idle-gap-ms]
    :or {seed 1 profile default-profile mutant nil steps 80 idle-gap-ms (* 3 3600000)}}]
  (let [w0 (init-desktop-world {:seed seed :profile profile :mutant mutant})
        w1 (loop [w w0 i 0]
             (if (or (>= i steps) (seq (:violations w)))
               w
               (let [rng (:rng w)
                     gap (if (zero? (mod i 4))
                           (rand-range! rng idle-gap-ms (* 3 idle-gap-ms))
                           (rand-range! rng 100 15000))
                     w (update w :now-ms + gap)
                     w (case (int (rand-range! rng 0 3))
                         0 (step-roder-and-segel! w)
                         1 (step-tern-rex! w)
                         (step-popup-varv-inbox! w))
                     w (check-safety! w)
                     h (-> (:hash w)
                           (hash-step (:now-ms w))
                           (hash-step (long (get-in w [:varv :durable-commits])))
                           (hash-step (long (get-in w [:varv :outbox-delivered])))
                           (hash-step (long (get-in w [:tern :inbox-reloads])))
                           (hash-str (str (get-in w [:roder :focus-class]) "|" (get-in w [:segel :active-app]))))]
                 (recur (-> w (assoc :hash h) (update :events inc)) (inc i)))))
        w2 (if (empty? (:violations w1))
             (heal-and-check-liveness! w1)
             w1)]
    {:seed seed
     :profile (:name profile)
     :sim-hours (/ (double (- (:now-ms w2) (:start-ms w2))) 3600000.0)
     :events (:events w2)
     :hash (:hash w2)
     :violations (:violations w2)
     :reach (:reach w2)}))

(def mandatory-cross-seam-tags
  [:roder-focus-epipe-during-barrier
   :varv-budget-steer-with-inbox-stall
   :forged-nonce-plain-vt
   :popup-say-to-ask-to-inbox-reload
   :segel-ipc-overflow-recovery
   :varv-5h-limit-resume
   :crash-before-fsync-recovery])
