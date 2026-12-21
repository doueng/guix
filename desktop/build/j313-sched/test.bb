#!/usr/bin/env snabb
;; Unit, ABI layout, BPF ELF verification, and CLI smoke tests for j313-sched.
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.edn :as edn]
         '[clojure.string :as str])

(load-file (str (fs/parent (fs/canonicalize *file*)) "/built.clj"))

(def failures (atom 0))

(defn check [name ok & [detail]]
  (when-not ok (swap! failures inc))
  (println (str (if ok "PASS " "FAIL ") name (when (and detail (not ok)) (str " - " detail))))
  ok)

(j313-sched.built/build-all! :test? true)
(check "zig unit + C/Zig ABI layout tests pass" true)

(let [{:keys [daemon ctl]} (j313-sched.built/build-all! :test? false)]
  (check "j313-schedd binary built" (fs/exists? daemon))
  (check "j313-schedctl binary built" (fs/exists? ctl))

  (let [r (p/sh daemon "--dry-run")]
    (check "j313-schedd --dry-run loads embedded BPF ELF (full ops)"
           (and (zero? (:exit r)) (str/includes? (:err r) "dry-run ok") (str/includes? (:err r) "ops=j313_ops"))
           (str (:out r) (:err r))))

  (let [r (p/sh daemon "--partial" "--dry-run")]
    (check "j313-schedd --partial --dry-run loads embedded BPF ELF (partial ops)"
           (and (zero? (:exit r)) (str/includes? (:err r) "ops=j313_ops_partial"))
           (str (:out r) (:err r))))

  (let [r (p/sh daemon "--verify")]
    (check "j313-schedd --verify without CAP_BPF exits 77 (nothing verified), never 0"
           (= 77 (:exit r)) (str (:exit r) " " (:err r))))

  (let [r (p/sh ctl "abi-check")
        m (when (zero? (:exit r)) (edn/read-string (:out r)))]
    (check "j313-schedctl abi-check reports exact 64B cache-line maps and 16KiB page"
           (and (= 64 (:focus-bytes m))
                (= 64 (:policy-bytes m))
                (= 16384 (:page-size m)))
           (pr-str m)))

  (let [r (p/sh ctl "status" "--pin-dir" "/nonexistent-j313-dir")
        m (when (zero? (:exit r)) (edn/read-string (:out r)))]
    (check "j313-schedctl status degrades cleanly when maps are absent"
           (and (zero? (:exit r)) (map? m) (contains? m :state))
           (str (:out r) (:err r))))

  (let [r (p/sh ctl "status" "--json" "--pin-dir" "/nonexistent-j313-dir")]
    (check "j313-schedctl status --json emits valid JSON object"
           (and (zero? (:exit r))
                (str/starts-with? (str/trim (:out r)) "{")
                (str/ends-with? (str/trim (:out r)) "}"))
           (str (:out r) (:err r)))))

;; The installed daemon through the real kernel verifier (load, no attach), via
;; the NOPASSWD sudoers rule: a rejection here is the exit-78 crash-loop Shepherd
;; would otherwise find. Without the rule (before `make system`) nothing is verified.
(let [bin "/run/current-system/profile/bin/j313-schedd"
      r (when (fs/exists? bin) (p/sh "sudo" "-n" bin "--verify"))]
  (if (and r (str/includes? (:err r) "verify"))
    (check "the installed j313-schedd passes the kernel verifier (--verify exits 0)"
           (zero? (:exit r)) (str (:exit r) " " (:err r)))
    (println "INFO installed j313-schedd not verified (no sudoers rule for --verify yet, or not installed)")))

;; The A/B gate's verdict, on a short real arm of whatever scheduler is live.
;; Oracle independent of bench.bb's code: this test reads sysfs for the live
;; scheduler and j313-schedctl's dispatch counters itself, before and after the
;; whole bench run. bench.bb's per-lane deltas must lie within that bracket, and
;; a j313 arm whose bracketed compositor+focused counters did not move must be
;; called vacuous and exit 1 rather than report numbers.
(defn ab-live-arm []
  (let [rd #(try (str/trim (slurp %)) (catch Exception _ nil))]
    (if (and (= "enabled" (rd "/sys/kernel/sched_ext/state"))
             (some-> (rd "/sys/kernel/sched_ext/root/ops") (str/starts-with? "j313_sched")))
      :j313 :eevdf)))

(defn ab-dispatches []
  (let [r (p/sh "j313-schedctl" "status")]
    (when (zero? (:exit r)) (get-in (edn/read-string (:out r)) [:stats :dispatches]))))

(let [out (str (fs/create-temp-dir {:prefix "j313-ab-"}))
      bench (or (System/getenv "J313_BENCH") (str (fs/parent (fs/canonicalize *file*)) "/bench.bb"))
      arm-before (ab-live-arm)
      d0 (ab-dispatches)
      r (p/sh "snabb" bench "ab" "--seconds" "3" "--workers" "2" "--seed" "7" "--out" out)
      d1 (ab-dispatches)
      arm-after (ab-live-arm)
      saved (first (fs/glob out "*.edn"))
      m (when saved (edn/read-string (slurp (str saved))))
      lanes (:lane-dispatches m)
      j313? (= :j313 arm-before arm-after)
      bracket (when (and d0 d1) (into {} (for [[k v] d1] [k (- v (get d0 k 0))])))
      moved (+ (get bracket :compositor 0) (get bracket :focused 0))]
  (check "bench.bb names the live scheduler as sysfs does"
         (or (not= arm-before arm-after) (= arm-before (:arm m))) (pr-str [arm-before (:arm m)]))
  (check "bench.bb ab saves one arm with a non-empty wakeup probe"
         (and m (pos? (get-in m [:probe :n] 0))) (str (:out r) (:err r)))
  (check "on a j313 arm, every bench lane delta lies within this test's own counter bracket"
         (or (not j313?) (not bracket)
             (and (map? lanes) (every? (fn [[k v]] (<= 0 (get lanes k -1) v)) bracket)))
         (pr-str {:bench lanes :bracket bracket}))
  (check "an EEVDF arm is never vacuous; a j313 arm whose bracketed compositor+focused counters stayed still is"
         (cond (= :eevdf arm-before arm-after) (false? (:vacuous? m))
               (and j313? bracket (zero? moved)) (true? (:vacuous? m))
               :else true)
         (pr-str {:vacuous? (:vacuous? m) :bracket bracket}))
  (check "a vacuous arm exits 1, a measured one exits 0"
         (= (:exit r) (if (:vacuous? m) 1 0)) (str (:exit r) " " (:err r)))
  (println (str "INFO live arm " (:arm m) " lanes " (pr-str lanes) " bracket " (pr-str bracket) (when (:vacuous? m) " (vacuous: j313-sched prioritised nothing)")))
  (fs/delete-tree out))

(when (pos? @failures)
  (binding [*out* *err*] (println (str @failures " failure(s)")))
  (System/exit 1))
