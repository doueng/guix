(ns varv.gens.pause
  "Generators for varv.pause-mbt-test: action sequences in super.qnt's
  limits vocabulary on the Router (subject 0) and two Workers, with a clock
  the controller's timers read. Agents may rewrite this file (desktop/build/pbt,
  snabb try varv-pause); the driver and the rules stay in the test file."
  (:require [clojure.test.check.generators :as gen]))

(def subjects [0 1 2])

(def base-weights
  "The default mix: how often each action is chosen."
  {:msg 5 :limitHit 3 :clock 3 :clock-ms 2 :timers 3 :resumeNow 1 :cancelPause 1 :dispatch 6 :take 6
   :cancel 1 :cancelDelivered 2 :finish 1})

(def boundary-deltas
  "Clock advances in ms right around stagger-ms (45000), grace-ms (60000), and probe-ms (900000)."
  [0 1 44999 45000 45001 59999 60000 60001 899999 900000 900001])

(def action-gens
  "[name arg]: arg is a subject, a Worker, for :clock 15 s steps, or for :clock-ms exact ms."
  (let [s (gen/elements subjects) w (gen/elements (rest subjects))]
    {:msg (gen/tuple (gen/return :msg) s)
     :limitHit (gen/tuple (gen/return :limitHit) s)
     :clock (gen/tuple (gen/return :clock) (gen/frequency [[3 (gen/choose 1 8)] [1 (gen/choose 60 100)]]))
     :clock-ms (gen/tuple (gen/return :clock-ms) (gen/elements boundary-deltas))
     :timers (gen/return [:timers nil])
     :resumeNow (gen/tuple (gen/return :resumeNow) s)
     :cancelPause (gen/tuple (gen/return :cancelPause) s)
     :dispatch (gen/return [:dispatch nil])
     :take (gen/tuple (gen/return :take) s)
     :cancel (gen/tuple (gen/return :cancel) w)
     :cancelDelivered (gen/tuple (gen/return :cancelDelivered) w)
     :finish (gen/tuple (gen/return :finish) w)}))

(defn gen-action-with [weights]
  (gen/frequency (vec (for [[k n] weights :when (pos? n)] [n (action-gens k)]))))

(def gen-weights
  "Swarm weights: balanced, limit-heavy, cancel-heavy, or random active subset with random weights."
  (gen/frequency [[2 (gen/return base-weights)]
                  [1 (gen/return (assoc base-weights :limitHit 6 :clock 1 :clock-ms 4 :timers 5))]
                  [1 (gen/return (assoc base-weights :cancel 3 :finish 2 :cancelDelivered 4))]
                  [2 (gen/let [active (gen/not-empty (gen/set (gen/elements (sort (keys base-weights)))))
                               ws (gen/vector (gen/choose 1 8) (count active))]
                       (zipmap (sort active) ws))]]))

(def fragments
  "The cases the brief names: a limit during a tool call (a job exits while
  paused), a limit during a cancel, and a second limit right after resuming;
  and every session paused at once, so the timers must stagger."
  [[[:dispatch nil] [:take 1] [:limitHit 1] [:msg 1] [:dispatch nil] [:clock 70] [:timers nil] [:dispatch nil] [:take 1]]
   [[:limitHit 1] [:cancel 1] [:limitHit 1] [:dispatch nil] [:take 1] [:cancelDelivered 1] [:dispatch nil]]
   [[:limitHit 0] [:msg 0] [:clock 70] [:timers nil] [:limitHit 0] [:dispatch nil] [:clock 70] [:timers nil] [:dispatch nil] [:take 0]]
   [[:limitHit 0] [:limitHit 1] [:limitHit 2] [:clock 70] [:timers nil] [:clock-ms 44999] [:timers nil] [:clock-ms 1] [:timers nil] [:clock-ms 45000] [:timers nil]]])

(defn gen-chunk [weights]
  (gen/frequency [[4 (gen/vector (gen-action-with weights) 2 14)]
                  [1 (gen/elements fragments)]]))

(def gen-input
  "{:actions :start-now}: the actions after the Router and two Workers start working,
  with start-now sometimes < stagger-ms (45000) to test cold first-resume without :last-resume."
  (gen/hash-map
   :start-now (gen/frequency [[3 (gen/return 1795600000000)]
                              [1 (gen/elements [0 1000 10000 44999])]])
   :actions (gen/bind gen-weights
                      (fn [w] (gen/fmap #(vec (take 60 (apply concat %)))
                                        (gen/vector (gen-chunk w) 0 8))))))
