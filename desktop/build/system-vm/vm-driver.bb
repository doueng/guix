#!/usr/bin/env snabb
;; Runs inside the headless Guix System VM (as root on tty1) under QEMU TCG -icount.
;; Prints "SYS-VM ..." lines parsed by desktop/build/system-vm/vm-test.bb.
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.string :as str])

(defn say [& xs]
  (println (str "SYS-VM " (str/join " " xs)))
  (flush))

(def failures (atom 0))
(defn check [label ok detail]
  (when-not ok (swap! failures inc))
  (say (if ok "ok  " "FAIL") label (if ok "" (pr-str detail))))

(defn sh [& args]
  (apply p/sh {:continue true :in ""} args))

(defn uptime-sec []
  (parse-double (first (str/split (str/trim (slurp "/proc/uptime")) #"\s+"))))

(defn epoch-sec []
  (parse-long (str/trim (:out (sh "date" "+%s")))))

(defn v-sleep
  "Sleep SECS of virtual guest time via /bin/sleep so the CPU halts on WFI
  and QEMU -icount sleep=off warps virtual time instantaneously."
  [secs]
  (sh "sleep" (str secs)))

(defn eventually
  "Poll PRED every STEP-SEC virtual seconds up to MAX-STEPS virtual steps."
  [pred step-sec max-steps]
  (loop [i 0]
    (or (pred)
        (when (< i max-steps)
          (v-sleep step-sec)
          (recur (inc i))))))

(defn read-epochs [path]
  (if (fs/exists? path)
    (->> (str/split-lines (slurp path))
         (remove str/blank?)
         (mapv parse-long))
    []))

(defn as-alice [cmd]
  (sh "su" "-l" "alice" "-c" cmd))

(defn herd-alice [rdir & args]
  (let [sock (str rdir "/shepherd/socket")]
    (as-alice (str "GUILE_AUTO_COMPILE=0 XDG_RUNTIME_DIR=" rdir
                   " herd -s " sock " " (str/join " " args)))))

(say "START" "epoch=" (epoch-sec) "uptime=" (format "%.2f" (uptime-sec)))

;; Stop Guix's VM-injected `term-console` (agetty on x86 ttyS0, which does not
;; exist on ARM64 -M virt and otherwise crash-loops every 13 virtual seconds).
(sh "herd" "stop" "term-console")
(when (fs/exists? "/sys/kernel/mm/transparent_hugepage/enabled")
  (try (spit "/sys/kernel/mm/transparent_hugepage/enabled" "never\n") (catch Exception _)))

(try
  (let [;; 1. elogind linger creates alice's runtime dir at boot before any login.
        rdir (eventually
              #(let [linger (str/trim (:out (sh "loginctl" "show-user" "alice" "-p" "Linger")))
                     rpath  (str/trim (:out (sh "loginctl" "show-user" "alice" "-p" "RuntimePath" "--value")))]
                 (when (and (= linger "Linger=yes")
                            (not (str/blank? rpath))
                            (fs/directory? rpath))
                   rpath))
              2 30)
        sock (str rdir "/shepherd/socket")
        bus  (str rdir "/bus")]
    (check "elogind linger active and runtime dir ready before login"
           (boolean rdir)
           {:linger (str/trim (:out (sh "loginctl" "show-user" "alice" "-p" "Linger")))
            :rdir rdir})

    ;; 2. Launch Home Shepherd in login session 1; verify it + session-dbus survive logout & re-login.
    (let [launch (as-alice (str "exec </dev/null >/dev/null 2>&1; "
                                "mkdir -p " rdir "/shepherd && "
                                "GUILE_AUTO_COMPILE=0 XDG_RUNTIME_DIR=" rdir " "
                                "setsid -f shepherd --config=/etc/sysvm/home-shepherd.scm "
                                "--socket=" sock " --logfile=/tmp/home-shepherd.log"))
          ready? (eventually #(and (fs/exists? sock)
                                   (fs/exists? bus)
                                   (zero? (:exit (herd-alice rdir "status" "session-dbus"))))
                             5 15)
          pid1   (str/trim (:out (sh "pgrep" "-u" "alice" "-x" "shepherd")))
          ino1   (str/trim (:out (sh "stat" "-c" "%i" bus)))]
      (check "Home Shepherd and session-dbus started in session 1"
             (and ready? (not (str/blank? pid1)) (not (str/blank? ino1)))
             {:launch (:exit launch) :pid1 pid1 :ino1 ino1
              :log (when (fs/exists? "/tmp/home-shepherd.log") (slurp "/tmp/home-shepherd.log"))})

      ;; Session 1 has exited; wait 10 virtual seconds, then open login session 2.
      (v-sleep 10)
      (let [s2     (herd-alice rdir "status" "session-dbus")
            pid2   (str/trim (:out (sh "pgrep" "-u" "alice" "-x" "shepherd")))
            count2 (count (remove str/blank? (str/split-lines pid2)))
            ino2   (str/trim (:out (sh "stat" "-c" "%i" bus)))]
        (check "linger keeps single Home Shepherd PID and D-Bus socket across re-login"
               (and (= count2 1) (= pid1 pid2) (= ino1 ino2) (zero? (:exit s2)))
               {:pid1 pid1 :pid2 pid2 :ino1 ino1 :ino2 ino2 :status (:out s2)})))

    ;; 3. Shepherd respawn-delay (30s) and respawn-limit (3 in 180s) under virtual time.
    (herd-alice rdir "start" "flaky-backoff")
    (let [disabled? (eventually
                     #(let [out (:out (herd-alice rdir "status" "flaky-backoff"))]
                        (when (re-find #"(?i)it is disabled" out) out))
                     35 8)
          attempts (read-epochs "/tmp/respawn.log")
          gaps (mapv - (rest attempts) attempts)]
      (say "respawn" "attempts=" (count attempts) "gaps=" (pr-str gaps))
      (check "Shepherd enforces 30s respawn-delay and disables after respawn-limit"
             (and (boolean disabled?)
                  (>= (count attempts) 3)
                  (<= (count attempts) 5)
                  (every? #(>= % 25) gaps))
             {:disabled disabled? :attempts attempts :gaps gaps}))

    ;; 4. Time-warp across 4+ virtual hours: verify 1-min Shepherd timer, 4-hr Shepherd timer, and 4-hr mcron.
    (let [u0 (uptime-sec)
          t0 (epoch-sec)
          warped? (eventually
                   #(let [m1 (read-epochs "/tmp/shepherd-1m.log")
                          h4 (read-epochs "/tmp/shepherd-4h.log")
                          mc (read-epochs "/tmp/mcron-4h.log")]
                      (let [irqs (some->> (str/split-lines (slurp "/proc/interrupts"))
                                          (filter (fn [l] (str/includes? l "arch_timer")))
                                          first str/trim (re-find #"\S+\s+(\d+)") second)]
                        (say "warp-tick"
                             (str "uptime=" (format "%.0f" (uptime-sec)))
                             (str "epoch=" (epoch-sec))
                             (str "arch_timer_irqs=" irqs)
                             (str "m1=" (count m1))
                             (str "h4=" (count h4))
                             (str "mc=" (count mc))))
                      (and (seq h4) (seq mc)))
                   1800 10)
          u1 (uptime-sec)
          t1 (epoch-sec)
          m1 (read-epochs "/tmp/shepherd-1m.log")
          h4 (read-epochs "/tmp/shepherd-4h.log")
          mc (read-epochs "/tmp/mcron-4h.log")
          guest-sec (- u1 u0)]
      (say "WARP"
           (str "guest_sec=" (format "%.1f" guest-sec))
           (str "epoch_delta=" (- t1 t0))
           (str "timer_1m=" (count m1))
           (str "timer_4h=" (count h4))
           (str "mcron_4h=" (count mc)))
      (check "4-hour Shepherd and mcron timers fired under virtual clock"
             (and (boolean warped?) (>= (count h4) 1) (>= (count mc) 1))
             {:warped? warped? :h4 h4 :mc mc :guest-sec guest-sec})
      (check "1-minute Shepherd timer fired >= 200 times across 4 virtual hours"
             (>= (count m1) 200)
             {:count (count m1) :first (first m1) :last (last m1)})
      (check "guest monotonic uptime warped by >= 14000 virtual seconds"
             (>= guest-sec 14000.0)
             {:u0 u0 :u1 u1 :guest-sec guest-sec})))
  (catch Exception e
    (swap! failures inc)
    (say "FAIL threw" (pr-str (ex-message e)))))

(say "DONE" @failures)
@(promise)
