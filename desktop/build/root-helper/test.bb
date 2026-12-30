#!/usr/bin/env snabb
(require '[babashka.classpath :as classpath]
         '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.string :as str]
         '[clojure.test.check :as tc]
         '[clojure.test.check.generators :as gen]
         '[clojure.test.check.properties :as prop])

(classpath/add-classpath (str (fs/parent (fs/canonicalize *file*)) "/../../lib"))
(require '[test-env :as te])
(load-file (str (fs/parent (fs/canonicalize *file*)) "/built.clj"))
(def bin (root-helper.built/binary))
(def uid (str/trim (:out (p/sh "id" "-u"))))
(def failures (atom 0))

(defn check [name ok & [detail]]
  (when-not ok (swap! failures inc))
  (println (str (if ok "PASS " "FAIL ") name (when (and detail (not ok)) (str " - " detail))))
  ok)

(defn put [root f s] (let [f (str root f)] (fs/create-dirs (fs/parent f)) (spit f s)))

(defn proc! [root pid argv env & [adj]]
  (put root (str "/proc/" pid "/cmdline") (str (str/join "\u0000" argv) "\u0000"))
  (put root (str "/proc/" pid "/environ") (str (str/join "\u0000" env) "\u0000"))
  (put root (str "/proc/" pid "/oom_score_adj") (str (or adj 0) "\n")))

(defn run! [root & args]
  (apply p/sh bin "--once" "--root" root "--uid" uid "--heavy-max" "1000" args))

(defn adj [root pid] (str/trim (slurp (str root "/proc/" pid "/oom_score_adj"))))

(let [root (str (fs/create-temp-dir {:prefix "root-helper-guixbuild-"}))
      gid (str/trim (:out (p/sh "id" "-g")))
      other-uid (str (inc (parse-long uid)))]
  (doseq [[pid a] {200 1000, 201 0, 202 -500}]
    (proc! root pid ["git-remote-https" "origin"] [] a))
  (let [pass! (fn [group-gid]
                (put root "/etc/group" (str "users:x:1:\nguixbuild:x:" group-gid ":guixbuilder01\n"))
                (p/sh bin "--once" "--root" root "--uid" other-uid))]
    (pass! (inc (parse-long gid)))
    (check "another group's process keeps its adj" (= "1000" (adj root 200)))
    (pass! gid)
    (check "a Guix builder's 1000 drops to 0, so earlyoom ranks it by size" (= "0" (adj root 200)) (adj root 200))
    (check "a Guix builder at 0 or below is left alone" (= ["0" "-500"] [(adj root 201) (adj root 202)])))
  (fs/delete-tree root))

(def job (p/process "sleep" "3600"))
(def job-pid (str (.pid (:proc job))))

(let [root (str (fs/create-temp-dir {:prefix "root-helper-test-"}))]
  (proc! root 100 ["snabb" "-Xmx128m" "--config" "/x/bb.edn" "-m" "varv.main" "super" "serve"] ["HOME=/h"])
  (proc! root 101 ["bb" "/home/u/projects/varv/bin/varv" "super" "serve"] [])
  (proc! root 102 ["snabb" "-m" "varv.main" "acp" "--id" "router"] ["VARV_ROLE=router"])
  (proc! root 103 ["/lib/ld-linux-aarch64.so.1" "--argv0" "/n/claude-agent-sdk/claude" "-p"] ["VARV_ROLE=router"])
  (proc! root 104 ["snabb" "-m" "varv.main" "acp" "--id" "super-W1"] ["VARV_ROLE=worker"])
  (proc! root 105 ["/lib/ld-linux-aarch64.so.1" "--argv0" "/n/claude" "-p"] [])
  (proc! root 106 ["snabb" "-e" "(nrepl)"] ["VARV_ROLE=router"])
  (proc! root 107 ["snabb" "-m" "varv.main" "super" "serve"] [] -900)
  (proc! root job-pid ["python" "-m" "pytest"] [])
  (put root "/sys/fs/cgroup/cgroup.subtree_control" "")
  (put root (str "/run/root-helper/requests/heavy-" job-pid) "")
  (put root "/run/root-helper/requests/heavy-999" "")
  (put root "/run/root-helper/requests/junk" "")
  (put root "/run/root-helper/requests/dmabuf-snapshot" "")
  (put root "/sys/kernel/debug/dma_buf/bufinfo" "Dma-buf Objects:\nsize flags mode count exp_name\n08294400 00000002 00080005 00000003 asahi\n")
  (put root "/sys/kernel/debug/dri/0/state" "plane[31]: plane-0\n\tcrtc=crtc-0\n")
  (put root "/sys/kernel/debug/dri/128/name" "asahi\n")
  (put root "/sys/fs/cgroup/heavy/job-56/cgroup.events" "populated 1\nfrozen 0\n")
  (put root "/var/log/messages" (str "Dec  4 13:54:00 localhost guix-daemon[1]: offload: cannot connect to guix-builder\n"
                                      "Dec  4 13:54:01 localhost kernel: usb 1-1: new device\n"
                                      "Dec  4 13:54:02 localhost NetworkManager[2]: dns: could not set global DNS\n"))
  (put root "/var/log/earlyoom.log" (str "mem avail:  1200 of 15000 MiB\n"
                                         "low memory! at or below SIGTERM limits\n"
                                         "sending SIGTERM to process 42 uid 1000 \"python\": badness 600\n"))
  (let [{:keys [exit err out]} (run! root)]
    (check "one pass exits 0" (zero? exit) (str out err))
    (check "the controller gets -500 (varv.main form)" (= "-500" (adj root 100)))
    (check "the controller gets -500 (bin/varv form, before its exec)" (= "-500" (adj root 101)))
    (check "the Router's varv acp gets -500" (= "-500" (adj root 102)))
    (check "the Router's Claude Code gets -500" (= "-500" (adj root 103)))
    (check "a Worker's varv acp is left alone" (= "0" (adj root 104)))
    (check "a Claude Code without the Router's role is left alone" (= "0" (adj root 105)))
    (check "the Router's REPL sandbox is left alone" (= "0" (adj root 106)))
    (check "a lower adj is not raised" (= "-900" (adj root 107)))
    (check "memory and cpu are enabled for the root's children"
           (let [sc (slurp (str root "/sys/fs/cgroup/cgroup.subtree_control"))]
             (and (str/includes? sc "memory") (str/includes? sc "cpu"))))
    (check "the heavy cgroup gets its cap" (= "1000" (str/trim (slurp (str root "/sys/fs/cgroup/heavy/memory.max")))))
    (check "the heavy cgroup gets its Stage 0 uclamp cap" (= "40.00" (str/trim (slurp (str root "/sys/fs/cgroup/heavy/cpu.uclamp.max")))))
    (check "a heavy request moves the pid into its own job cgroup"
           (= job-pid (str/trim (slurp (str root "/sys/fs/cgroup/heavy/job-" job-pid "/cgroup.procs")))))
    (check "a job's OOM kills the whole job" (= "1" (slurp (str root "/sys/fs/cgroup/heavy/job-" job-pid "/memory.oom.group"))))
    (check "a request for a missing pid makes no cgroup" (not (fs/exists? (str root "/sys/fs/cgroup/heavy/job-999"))))
    (check "every request file is consumed" (empty? (fs/list-dir (str root "/run/root-helper/requests"))))
    (check "a populated job cgroup stays" (fs/exists? (str root "/sys/fs/cgroup/heavy/job-56")))
    (let [snap (str root "/run/root-helper/out/dmabuf-snapshot.txt")
          text (when (fs/exists? snap) (slurp snap))]
      (check "a dmabuf-snapshot request copies bufinfo and each KMS state"
             (and text (str/includes? text "08294400 00000002 00080005 00000003 asahi")
                  (str/includes? text "dri/0/state\nplane[31]: plane-0")
                  (not (str/includes? text "dri/128")))
             (pr-str text))
      (check "the snapshot is the user's alone"
             (= (str uid " 600") (str/trim (:out (p/sh "stat" "-c" "%u %a" snap))))))
    (let [log (slurp (str root "/var/log/root-helper/system.log"))]
      (check "offload and DNS lines are copied" (and (str/includes? log "messages: Dec  4 13:54:00 localhost guix-daemon[1]: offload")
                                                    (str/includes? log "could not set global DNS")) log)
      (check "other lines are not" (not (str/includes? log "usb 1-1")) log)
      (check "earlyoom's kills are copied, its minute reports are not"
             (and (str/includes? log "earlyoom.log: sending SIGTERM") (not (str/includes? log "mem avail"))) log)
      (check "the copy is readable by everyone"
             (= "644" (str/trim (:out (p/sh "stat" "-c" "%a" (str root "/var/log/root-helper/system.log"))))))
      (spit (str root "/var/log/messages") "Dec  4 14:00:00 localhost NetworkManager[2]: dns: second\n" :append true)
      (run! root)
      (let [log2 (slurp (str root "/var/log/root-helper/system.log"))]
        (check "a second pass copies only new lines"
               (and (= 1 (count (re-seq #"offload" log2))) (str/includes? log2 "dns: second")) log2))
      (spit (str root "/var/log/messages") "Dec  4 15:00:00 localhost NetworkManager[2]: dns: after rotation\n")
      (run! root)
      (check "a rotated (shorter) log is read from its start"
             (str/includes? (slurp (str root "/var/log/root-helper/system.log")) "after rotation"))))
  (fs/delete-tree root))

(let [root (str (fs/create-temp-dir {:prefix "root-helper-reboot-"}))
      ran (str root "/rebooted")
      ok-cmd (str root "/reboot-ok")
      fail-cmd (str root "/reboot-fail")
      token (str root "/var/lib/remote-reboot/autologin")
      request! #(put root "/run/root-helper/requests/reboot" "")
      reboot! (fn [cmd & args] (apply run! root "--reboot-command" cmd args))
      runs #(if (fs/exists? ran) (count (str/split-lines (slurp ran))) 0)]
  (spit ok-cmd (str "#!/bin/sh\necho ran >> " ran "\n"))
  (spit fail-cmd "#!/bin/sh\nexit 3\n")
  (doseq [f [ok-cmd fail-cmd]] (fs/set-posix-file-permissions f "rwx------"))
  (put root "/proc/sys/kernel/random/boot_id" "0b1e5f0a-1111-2222-3333-444455556666\n")
  (reboot! ok-cmd)
  (check "no request, no reboot" (zero? (runs)))
  (request!)
  (reboot! ok-cmd)
  (check "a reboot request runs the reboot command" (= 1 (runs)))
  (check "it arms the token: when and in which boot"
         (re-matches #"\d+ 0b1e5f0a-1111-2222-3333-444455556666\n" (slurp token)) (slurp token))
  (check "the token is the helper's alone"
         (= (str uid " 600") (str/trim (:out (p/sh "stat" "-c" "%u %a" token)))))
  (check "the request is consumed" (not (fs/exists? (str root "/run/root-helper/requests/reboot"))))
  (request!)
  (reboot! ok-cmd)
  (check "a second request within the interval is refused" (= 1 (runs)))
  (check "the refusal is in the user's log"
         (str/includes? (slurp (str root "/var/log/root-helper/system.log")) "reboot refused"))
  (fs/delete-tree (str root "/var/lib/remote-reboot"))
  (request!)
  (reboot! fail-cmd)
  (check "a reboot that fails disarms the token" (not (fs/exists? token)))
  (fs/delete-tree root))

(let [root (str (fs/create-temp-dir {:prefix "root-helper-charge-"}))
      knob (str root "/sys/class/power_supply/macsmc-battery/charge_control_end_threshold")
      kept (str root "/var/lib/root-helper/charge-limit")
      request! #(put root (str "/run/root-helper/requests/charge-limit-" %) "")
      knob-val #(str/trim (slurp knob))]
  (put root "/sys/class/power_supply/macsmc-ac/online" "1\n")
  (put root "/sys/class/power_supply/macsmc-battery/charge_control_end_threshold" "100\n")
  (run! root)
  (check "no request leaves the knob alone" (= "100" (knob-val)))
  (request! 80)
  (run! root)
  (check "a charge-limit-80 request caps the battery at 80" (= "80" (knob-val)) (knob-val))
  (check "the limit is kept" (= "80" (str/trim (slurp kept))))
  (check "the request is consumed" (not (fs/exists? (str root "/run/root-helper/requests/charge-limit-80"))))
  (spit knob "100\n")
  (run! root)
  (check "after the kernel resets it, a pass caps it again" (= "80" (knob-val)) (knob-val))
  (request! 42)
  (run! root)
  (check "a limit other than 80 or 100 is refused" (and (= "80" (knob-val)) (= "80" (str/trim (slurp kept)))))
  (request! 100)
  (run! root)
  (check "charge-limit-100 lifts the cap" (= "100" (knob-val)) (knob-val))
  (check "the change is in the user's log"
         (str/includes? (slurp (str root "/var/log/root-helper/system.log")) "charge limit 100 %"))
  (fs/delete-tree root))

(defn ask
  "Send LINE on the helper's socket under ROOT; its answer."
  [root line]
  (let [ch (java.nio.channels.SocketChannel/open (java.net.UnixDomainSocketAddress/of (str root "/run/root-helper/socket")))]
    (try (.write ch (java.nio.ByteBuffer/wrap (.getBytes (str line "\n"))))
         (let [buf (java.nio.ByteBuffer/allocate 128) n (.read ch buf)]
           (String. (.array buf) 0 (max n 0)))
         (finally (.close ch)))))

(let [root (str (fs/create-temp-dir {:prefix "root-helper-daemon-"}))
      knob (str root "/sys/class/power_supply/macsmc-battery/charge_control_end_threshold")
      log (str root "/var/log/root-helper/system.log")]
  (put root "/sys/class/power_supply/macsmc-battery/charge_control_end_threshold" "100\n")
  (put root "/sys/fs/cgroup/cgroup.subtree_control" "")
  (put root "/sys/kernel/debug/dma_buf/bufinfo" "Dma-buf Objects:\n")
  (put root "/var/log/messages" "Dec  4 13:54:00 localhost guix-daemon[1]: offload: first\n")
  (proc! root (.pid (java.lang.ProcessHandle/current)) ["snabb" "test.bb"] [])
  (let [daemon (p/process {:err :string :out :string} bin "--root" root "--uid" uid "--heavy-max" "1000")]
    (try
      (check "the daemon listens on its socket" (te/eventually #(te/listening? (str root "/run/root-helper/socket"))))
      (dotimes [_ 50] (te/listening? (str root "/run/root-helper/socket")))
      (check "clients that hang up before their answer leave it running" (p/alive? daemon))
      (check "the socket answers a request with ok" (= "ok\n" (ask root "charge-limit-80")))
      (check "and carries it out" (= "80" (str/trim (slurp knob))))
      (check "an unknown request is refused" (str/starts-with? (ask root "rm -rf /") "refused"))
      (check "so is one the grammar knows but the value not" (str/starts-with? (ask root "charge-limit-50") "refused"))
      (check "heavy alone moves the asking process"
             (and (= "ok\n" (ask root "heavy"))
                  (fs/exists? (str root "/sys/fs/cgroup/heavy/job-" (.pid (java.lang.ProcessHandle/current))))))
      (let [me (.pid (java.lang.ProcessHandle/current))]
        (check "protect-self refuses an ordinary process"
               (and (str/starts-with? (ask root "protect-self") "refused")
                    (= "0" (adj root me))))
        (proc! root me ["snabb" "-m" "varv.main" "super" "serve"] [])
        (check "protect-self protects a wanted peer synchronously on the socket"
               (and (= "ok\n" (ask root "protect-self"))
                    (= "-500" (adj root me)))))
      (put root "/run/root-helper/requests/dmabuf-snapshot" "")
      (check "a request file is served when written (inotify)"
             (te/eventually #(fs/exists? (str root "/run/root-helper/out/dmabuf-snapshot.txt"))))
      (spit (str root "/var/log/messages") "Dec  4 14:00:00 localhost NetworkManager[2]: dns: live\n" :append true)
      (check "a log line is copied when written (inotify)"
             (te/eventually #(and (fs/exists? log) (str/includes? (slurp log) "dns: live"))))
      (finally
        (te/stop! daemon)
        (fs/delete-tree root)))))

(def boot-id "0b1e5f0a-1111-2222-3333-444455556666")
(def login-interval 1000)

(defn login-root!
  "A fresh root whose login command notes the token it was started with in
  /ran, then exits with the number in /code."
  [prefix]
  (let [root (str (fs/create-temp-dir {:prefix prefix}))
        cmd (str root "/login-cmd")]
    (put root "/proc/sys/kernel/random/boot_id" (str boot-id "\n"))
    (put root "/code" "0\n")
    (put root "/ran" "")
    (spit cmd (str "#!/bin/sh\nread -r token < " root "/var/lib/remote-reboot/login\necho \"$token\" >> " root
                   "/ran\nread -r code < " root "/code\nexit $code\n"))
    (fs/set-posix-file-permissions cmd "rwx------")
    root))

(defn login-daemon! [root & args]
  (let [d (apply p/process {:err :string :out :string} bin "--root" root "--uid" uid "--heavy-max" "1000"
                 "--login-command" (str root "/login-cmd") "--reboot-command" (str root "/login-cmd")
                 "--login-interval" (str login-interval) args)]
    (te/eventually #(te/listening? (str root "/run/root-helper/socket")))
    d))

(defn login-token [root] (str root "/var/lib/remote-reboot/login"))
(defn helper-log [root]
  (let [f (str root "/var/log/root-helper/system.log")] (if (fs/exists? f) (slurp f) "")))

(defn drop-file!
  "Drop request NAME and wait until the daemon is done with it: one thread serves
  both doors, so an answer on the socket after the file is gone means it is."
  [root name]
  (put root (str "/run/root-helper/requests/" name) "")
  (te/eventually #(not (fs/exists? (str root "/run/root-helper/requests/" name))))
  (ask root "nonsense"))

(def gen-session
  (gen/hash-map :display (gen/frequency [[4 (gen/return "c2")] [1 (gen/elements [nil ""])]])
                :file? (gen/frequency [[4 (gen/return true)] [1 (gen/return false)]])
                :class (gen/frequency [[3 (gen/return "user")] [1 (gen/elements ["greeter" "manager"])]])
                :state (gen/elements ["active" "online" "opening" "closing"])
                :type (gen/elements ["wayland" "x11" "tty"])
                :remote (gen/elements [nil "0" "1"])))

(def gen-attempt
  "One login request: the session elogind reports (nil: no user file), the age in
  seconds of the last login on record (:keep leaves what the attempts so far
  left) and the login command's exit code."
  (gen/hash-map :session (gen/one-of [(gen/return nil) gen-session])
                :age (gen/frequency [[3 (gen/return :keep)]
                                     [3 (gen/elements [0 1 (- login-interval 100) (+ login-interval 100) -100 :junk])]])
                :code (gen/elements [0 0 1 3])))

(defn put-session! [root {:keys [display file? class state type remote] :as session}]
  (fs/delete-tree (str root "/run/systemd"))
  (when session
    (put root (str "/run/systemd/users/" uid)
         (str "NAME=u\nSTATE=active\n" (when display (str "DISPLAY=" display "\n")) "ACTIVE_SESSIONS=c9\n"))
    (when file?
      (put root "/run/systemd/sessions/c2"
           (str "ACTIVE=1\nSTATE=" state "\nTYPE=" type "\nORIGINAL_TYPE=wayland\nCLASS=" class "\n"
                (when remote (str "REMOTE=" remote "\n")))))))

(defn login-expected
  "What a person at the phone is promised: never restart greetd under a live
  desktop, never twice in a row, and no token left behind by a failed start. An
  open SSH session is not a desktop, so it does not keep them out."
  [{:keys [recent?]} {:keys [session age code]}]
  (let [{:keys [display file? class state type remote]} session]
    (cond
      (and (not (str/blank? display)) file? (= class "user") (not= remote "1")
           (or (= state "active") (= type "wayland"))) :logged-in
      (if (= age :keep) recent? (and (number? age) (<= 0 age) (< age login-interval))) :too-soon
      (pos? code) :failed
      :else :armed)))

(def login-answers
  {:logged-in "refused: already logged in\n" :too-soon "refused: login requested too recently\n"
   :failed "refused: login failed\n" :armed "ok\n"})

(def login-reached (atom #{}))

(defn login-trial [root attempts]
  (fs/delete-tree (str root "/var/lib/remote-reboot"))
  (reduce
   (fn [{:keys [armed?] :as m} {:keys [session age code] :as attempt}]
     (let [want (login-expected m attempt)
           last-file (str root "/var/lib/remote-reboot/last-login")]
       (put-session! root session)
       (when-not (= age :keep)
         (put root "/var/lib/remote-reboot/last-login"
              (if (= age :junk) "junk" (str (- (quot (System/currentTimeMillis) 1000) age)))))
       (put root "/code" (str code "\n"))
       (put root "/ran" "")
       (let [before (when (fs/exists? last-file) (slurp last-file))
             got (ask root "login")
             ran (slurp (str root "/ran"))
             token (when (fs/exists? (login-token root)) (slurp (login-token root)))
             started? (contains? #{:armed :failed} want)
             armed? (case want :armed true :failed false armed?)]
         (swap! login-reached into (cond-> [want]
                                     (and started? (:display session)) (conj :started-beside-a-harmless-session)
                                     (and started? (= "1" (:remote session))
                                          (= :logged-in (login-expected m (assoc-in attempt [:session :remote] "0"))))
                                     (conj :started-beside-ssh)
                                     (and (= want :too-soon) (= age :keep)) (conj :refused-a-rapid-repeat)))
         (if (and (= (login-answers want) got)
                  (if started?
                    (and (re-matches (re-pattern (str "\\d+ " boot-id "\n")) ran)
                         (= (slurp last-file) (first (str/split ran #" "))))
                    (and (= "" ran) (= before (when (fs/exists? last-file) (slurp last-file)))))
                  (= armed? (some? token))
                  (or (not= want :armed)
                      (and (= ran token)
                           (= (str uid " 600") (str/trim (:out (p/sh "stat" "-c" "%u %a" (login-token root))))))))
           (assoc m :armed? armed?
                  :recent? (cond started? true
                                 (= age :keep) (:recent? m)
                                 :else (and (number? age) (<= 0 age) (< age login-interval))))
           (reduced {:bad {:attempt attempt :want want :got got :ran ran :token token}})))))
   {:armed? false :recent? false}
   attempts))

(let [root (login-root! "root-helper-login-")
      daemon (login-daemon! root)
      live {:display "c2" :file? true :class "user" :state "active" :type "wayland"}
      each-outcome [{:session (assoc live :class "greeter") :age :keep :code 3}
                    {:session nil :age :keep :code 0}
                    {:session (assoc live :type "tty" :remote "1") :age (+ login-interval 100) :code 0}
                    {:session live :age :junk :code 0}]
      seed (or (some-> (System/getenv "ROOT_HELPER_SEED") parse-long) (System/currentTimeMillis))]
  (try
    (check "a login on the attempts that reach every outcome" (not (:bad (login-trial root each-outcome)))
           (pr-str (login-trial root each-outcome)))
    (check "those attempts reached every outcome"
           (= #{:logged-in :too-soon :failed :armed :started-beside-a-harmless-session
                :started-beside-ssh :refused-a-rapid-repeat} @login-reached)
           (pr-str @login-reached))
    (let [r (tc/quick-check 60 (prop/for-all [attempts (gen/vector gen-attempt 1 8)] (not (:bad (login-trial root attempts))))
                            :seed seed)]
      (check (str "a login arms once, spares a live session and disarms on failure (60 trials, seed " seed ")")
             (:pass? r) (pr-str (select-keys r [:shrunk]) (some->> r :shrunk :smallest first (login-trial root)))))
    (let [log (helper-log root)]
      (check "each outcome is in the user's log"
             (every? #(str/includes? log %) ["login refused: user already has an active session"
                                             "login requested: one-shot login armed, restarting greetd"
                                             "login failed (3); token disarmed"])
             log))
    (fs/delete-tree (str root "/var/lib/remote-reboot"))
    (put-session! root nil)
    (put root "/ran" "")
    (drop-file! root "login")
    (check "a dropped login file is refused even without biogate"
           (and (= "" (slurp (str root "/ran"))) (not (fs/exists? (login-token root)))
                (str/includes? (helper-log root) "login refused: file-drop")))
    (finally (te/stop! daemon) (fs/delete-tree root))))

(let [root (login-root! "root-helper-gated-")
      daemon (login-daemon! root "--biogate-pubkey" (str root "/pubkey"))]
  (put root "/pubkey" (str (apply str (repeat 64 "0")) "\n"))
  (try
    (doseq [verb ["login" "reboot"]]
      (check (str "with biogate, a bare socket " verb " is refused")
             (= (str "refused: " verb " requires CapTokenV1\n") (ask root verb)))
      (drop-file! root verb)
      (check (str "with biogate, a malformed or unsigned token does not " verb)
             (every? #(str/starts-with? (ask root (str "cap " % " " verb)) "refused: ")
                     ["00" (apply str (repeat 384 "0")) (apply str (repeat 384 "f"))]))
      (check (str "both refusals of " verb " are in the user's log")
             (every? #(str/includes? (helper-log root) (str verb " refused: " %)) ["unauthenticated socket" "file-drop"])
             (helper-log root)))
    (check "none of them ran a command or armed a token"
           (and (= "" (slurp (str root "/ran"))) (not (fs/exists? (str root "/var/lib/remote-reboot")))))
    (finally (te/stop! daemon) (fs/delete-tree root))))

(p/destroy-tree job)
(println (if (zero? @failures) "root-helper: all passed" (str "root-helper: " @failures " failed")))
(System/exit (if (zero? @failures) 0 1))
