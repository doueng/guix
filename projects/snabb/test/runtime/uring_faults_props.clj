(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.edn :as edn]
         '[clojure.string :as str]
         '[clojure.test.check :as tc]
         '[clojure.test.check.generators :as gen]
         '[clojure.test.check.properties :as prop])

;; Promise: when the kernel refuses an io_uring_enter call, a program never
;; aborts and never ends well with a wrong result, and when the refusal is
;; temporary (EAGAIN, EBUSY) its threads get the results they get without it.
;; When every call is refused for good nothing can wait any more: the program
;; still ends soon, and if it aborts it says why. The program runs in a child, because the
;; failure to catch is a SIGABRT.
;; Replay a failure: snabb uring_faults_props.clj <snabb-sim> <seed>. Soak: add <trials>.

(def child-file (str (fs/parent *file*) "/uring_faults_child.clj"))

(def eagain 11)
(def ebusy 16)
(def temporary #{eagain ebusy})

(def gen-step
  (gen/one-of [(gen/tuple (gen/return :timer) (gen/elements [0 1 5 20]))
               (gen/tuple (gen/return :sh) gen/nat)
               (gen/tuple (gen/return :child) (gen/elements [1 20]))
               (gen/tuple (gen/return :pipe) (gen/elements [0 1 4096 70000 200000]))
               (gen/tuple (gen/return :spawn) (gen/elements [0 1 5]))
               (gen/tuple (gen/return :socket) (gen/elements [1 5 20]))
               (gen/tuple (gen/return :none) gen/nat)]))

(def gen-threads
  (gen/bind (gen/elements [1 2 5 12]) (fn [n] (gen/vector (gen/vector gen-step 0 4) 1 n))))

(defn gen-faults [errnos]
  (gen/vector (gen/tuple (gen/frequency [[3 (gen/choose 0 8)] [2 (gen/choose 9 60)]])
                         (gen/elements [1 2 7 40])
                         (gen/elements errnos))
              0 5))

(def gen-any-case
  (gen/tuple gen-threads
             (gen/one-of [(gen-faults [eagain ebusy])
                          (gen-faults [eagain ebusy 5 12 22])])))

;; The program awaits its threads in order, so while the first still waits for
;; a child, a later one that finishes has to do the waiting. A free choice
;; seldom refuses just that call, and timers alone never enter the ring.
(def gen-finished-waits-threads
  (gen/fmap (fn [short] (into [[[:child 20]]] (map (fn [n] [[:timer n]])) short))
            (gen/vector (gen/elements [1 5]) 1 3)))

(def gen-finished-waits
  (gen/tuple gen-finished-waits-threads
             (gen/tuple (gen/tuple (gen/choose 1 3) (gen/elements [1 2 7]) (gen/elements [5 12 22])))))

;; A read whose wait is refused is cancelled, and a second refusal in a row
;; meets the cancel while the first is still being thrown.
(def gen-cancel-refused
  (gen/tuple (gen/return [[[:socket 20]]])
             (gen/tuple (gen/tuple (gen/frequency [[1 (gen/choose 1 3)] [5 (gen/return 2)]]) (gen/elements [2 7 40]) (gen/elements [5 12 22])))))

;; As runtime/limits.zig has it: past this many in a row, EAGAIN is an error.
(def uring-refusals-max 1000)

(def for-good 1000000)

(def gen-lasting
  (gen/tuple (gen/fmap (fn [threads] (into [[[:sh 1]]] threads)) gen-threads)
             (gen/tuple (gen/tuple (gen/choose 0 3) (gen/return (* 3/2 uring-refusals-max)) (gen/elements [eagain ebusy])))))

(def gen-refused-for-good
  (gen/tuple gen-finished-waits-threads
             (gen/tuple (gen/tuple (gen/choose 0 2) (gen/return for-good) (gen/elements [eagain ebusy 5])))))

(defn temporary? [faults]
  (every? (fn [[_ n errno]] (and (temporary errno) (< n uring-refusals-max))) faults))

(def gen-case
  (gen/frequency [[14 gen-any-case] [4 gen-finished-waits] [4 gen-cancel-refused] [3 gen-lasting] [2 gen-refused-for-good]]))

(defn expected [threads]
  (mapv (fn [steps] (mapv (fn [[op n]] (if (= op :sh) (str n "\n") n)) steps)) threads))

(def reached (atom {}))

;; Timing decides which thread meets a refusal, so running the shrunk case
;; again may pass: keep what the failing run printed.
(def seen (atom nil))

(defn problem [snabb [threads faults]]
  (let [{:keys [exit out err]} (p/sh {:extra-env {"FBB_SIM_URING_FAULTS" (str/join "," (map #(str/join ":" %) faults))}}
                                     "timeout" "30" snabb child-file (pr-str threads))
        refusal-thrown? (and (not (zero? exit)) (str/includes? err "io_uring enter failed"))
        ;; The writer's own failure would show one ExecutionException deeper.
        read-refused? (str/includes? err "Message:  java.io.IOException: io_uring enter failed")
        gave-up? (and (some #(= for-good (second %)) faults)
                      (str/includes? err "panic: a finished thread could not wait for the others"))
        finished-lost? (str/includes? err "a finished thread")]
    (swap! reached (partial merge-with +)
           (frequencies (cond-> []
                          (empty? faults) (conj :no-faults)
                          (and (seq faults) (temporary? faults)) (conj :temporary)
                          refusal-thrown? (conj :refusal-thrown)
                          (and read-refused? (= threads [[[:socket 20]]]) (>= (ffirst faults) 2)) (conj :cancel-refused)
                          (and (or refusal-thrown? finished-lost?) (some #(>= (second %) uring-refusals-max) faults)) (conj :gave-up-retrying)
                          finished-lost? (conj :finished-thread-refused)
                          gave-up? (conj :refused-for-good))))
    (cond
      gave-up? nil
      (or (str/includes? err "panic") (>= exit 124)) {:aborted exit :err err}
      (and (or (zero? exit) (temporary? faults))
           (not (and (zero? exit) (= (expected threads) (edn/read-string out)))))
      {:wrong-result out :exit exit :err err}
      (and (not (zero? exit)) (not refusal-thrown?))
      {:other-failure exit :err err})))

(let [[snabb seed trials] *command-line-args*
      seed (if seed (parse-long seed) 1087)
      trials (if trials (parse-long trials) 100)
      r (tc/quick-check trials (prop/for-all [c gen-case]
                                  (if-let [found (problem snabb c)]
                                    (do (reset! seen {:case c :problem found}) false)
                                    true)) :seed seed :max-size 40)
      missed (remove #(pos? (get @reached % 0)) [:no-faults :temporary :refusal-thrown :finished-thread-refused :cancel-refused :gave-up-retrying :refused-for-good])]
  (cond
    (not (:pass? r)) (println "FAIL a refused io_uring_enter" (pr-str (assoc @seen :seed seed)))
    (seq missed) (println "FAIL never reached" (pr-str {:seed seed :missed missed}))
    :else (println "ok   a refused io_uring_enter never aborts" (pr-str {:seed seed :trials trials :reached @reached})))
  (System/exit (if (and (:pass? r) (empty? missed)) 0 1)))
