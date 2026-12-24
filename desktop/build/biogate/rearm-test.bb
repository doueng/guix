#!/usr/bin/env snabb
;; `biogate rearm` and cap-execd's root_log_read against the real programs around them:
;; - the password goes to linux-pam's own unix_chkpwd, which reads a scratch /etc/shadow
;; - op sequences (failed fingers, matches, right, wrong and malformed passwords) agree
;;   with a lockout model; a wrong password gets the same answer as a right one while
;;   nothing is locked, so the socket is no password oracle
;; - the SEP ioctls reach the kernel boundary in the right order, and a password that
;;   failed the check never reaches SEP_BIO_REARM (strace stands in for the driver)
;; - root_log_read returns every byte of an allowlisted log, and nothing else
;; Runs in its own user and mount namespace, where /etc/shadow and /var/log are scratch
;; files and ptrace is allowed. BIOGATE_REARM_SEED replays a run.
(require '[babashka.classpath :as classpath]
         '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.string :as str]
         '[clojure.test.check :as tc]
         '[clojure.test.check.generators :as gen]
         '[clojure.test.check.properties :as prop])

(def dir (str (fs/parent (fs/canonicalize *file*))))
(classpath/add-classpath (str dir "/../../lib"))
(require '[test-env :as te])

(defn built [package file]
  (->> (str/split-lines (:out (p/shell {:out :string :err :string} "guix" "build" package)))
       (map #(str % file)) (filter fs/exists?) first))

(when-not (System/getenv "BIOGATE_REARM_NS")
  (load-file (str dir "/built.clj"))
  (let [env {"BIOGATE_REARM_NS" "1"
             "BIOGATE_REARM_USER" (str/trim (:out (p/sh "id" "-un")))
             "BIOGATE" ((resolve 'biogate.built/binary))
             "STRACE" (built "strace" "/bin/strace")
             "OPENSSL" (built "openssl" "/bin/openssl")
             "UNIX_CHKPWD" (built "linux-pam" "/sbin/unix_chkpwd")}]
    (System/exit (:exit @(p/process {:inherit true :extra-env env} "unshare" "-rm" "snabb" (str (fs/canonicalize *file*)))))))

(def bin (System/getenv "BIOGATE"))
(def cap-execd (some-> bin fs/parent (str "/cap-execd")))
(def user (System/getenv "BIOGATE_REARM_USER"))
(def chkpwd (System/getenv "UNIX_CHKPWD"))
(def seed (or (some-> (System/getenv "BIOGATE_REARM_SEED") parse-long) (System/currentTimeMillis)))
(def failures (atom 0))
(defn check [what ok & [detail]]
  (when-not ok (swap! failures inc))
  (println (str (if ok "PASS " "FAIL ") what (when (and detail (not ok)) (str " - " (pr-str detail)))))
  ok)

(def scratch (te/scratch! "biorearm"))
(def tmp (str (:root scratch)))
(def logs (str tmp "/log"))
(fs/create-dirs logs)
(spit (str tmp "/shadow") "")
(p/shell "mount" "--bind" (str tmp "/shadow") "/etc/shadow")
(p/shell "mount" "--bind" logs "/var/log")

(defn set-password! [pw]
  (let [hash (str/trim (:out (p/shell {:in pw :out :string} (System/getenv "OPENSSL") "passwd" "-6" "-stdin")))]
    (spit "/etc/shadow" (str user ":" hash ":19000::::::\n"))))

(defn rearm [run pw]
  (let [{:keys [exit out]} (p/sh {:in (str pw "\n")} bin "rearm" "--socket" (str run "/req.sock"))]
    [exit (str/trim out)]))

(defn sensor!
  "A mock sensor answering each prompt with @REPLY."
  [path reply]
  (let [srv (java.nio.channels.ServerSocketChannel/open java.net.StandardProtocolFamily/UNIX)]
    (.bind srv (java.net.UnixDomainSocketAddress/of path))
    (future
      (try
        (loop []
          (with-open [ch (.accept srv)]
            (.read ch (java.nio.ByteBuffer/allocate 512))
            (.write ch (java.nio.ByteBuffer/wrap (.getBytes (str @reply "\n")))))
          (recur))
        (catch Exception _ nil)))
    srv))

(def daemons (atom 0))
(defn with-daemon [args f]
  (let [run (str tmp "/run" (swap! daemons inc))
        d (apply p/process {:out :string :err :string}
                 bin "daemon" "--run-dir" run "--uid" "0" "--boot-pw-cleared" args)]
    (try
      (check "the daemon listens" (te/eventually #(fs/exists? (str run "/sao.sock"))))
      (f run (.pid (:proc d)))
      (finally (te/stop! d)))))

;; 1. The lockout model, on biogate's own failure count.

(def password-gen
  (gen/fmap str/join (gen/vector (gen/one-of [gen/char-ascii (gen/elements ["é" "ß" " " "'" "\"" "\\" "%" "語"])]) 1 40)))
(def line-password-gen
  (gen/such-that #(not (str/blank? %)) (gen/fmap #(str/replace % #"[\x00-\x1f\x7f]" "x") password-gen) 100))

;; Five failed fingers in a row are rare by chance, so a run of them is one op.
(def settle-ns 500000000)
(def landing-gen
  "When a finger lands, in ns after the prompt: near the settle guard's edge or anywhere."
  (gen/one-of [(gen/fmap #(+ settle-ns %) (gen/choose -2 2)) (gen/choose 0 (* 4 settle-ns))]))
(def op-gen
  (gen/frequency [[3 (gen/return [:fingers 5])] [2 (gen/fmap #(vector :fingers %) (gen/choose 1 4))]
                  [3 (gen/fmap #(vector :match %) landing-gen)] [3 (gen/return [:right])]
                  [2 (gen/elements [[:wrong :prefix] [:wrong :suffix] [:wrong :other]])]
                  [1 (gen/elements [[:malformed ""] [:malformed "zz"] [:malformed "6100"] [:malformed (str/join (repeat 512 "61"))]])]]))

(defn wrong [pw kind]
  (case kind :prefix (subs pw 0 (dec (count pw))) :suffix (str pw "x") :other (str "not " pw)))

(defn ask [sock line]
  (with-open [ch (java.nio.channels.SocketChannel/open (java.net.UnixDomainSocketAddress/of sock))]
    (.write ch (java.nio.ByteBuffer/wrap (.getBytes (str line "\n"))))
    (let [buf (java.nio.ByteBuffer/allocate 1024) n (.read ch buf)]
      (str/trim (String. (.array buf) 0 (max n 0))))))

(def reached (atom #{}))

(defn step
  "Do OP; [next-model held?]. The model is {:fails :locked}."
  [{:keys [run reply pw]} {:keys [fails locked] :as m} [op arg]]
  (let [prompt (fn [r] (reset! reply r) (str/starts-with? (ask (str run "/req.sock") "REQ root_herd_op 5 6162") "OK "))]
    (swap! reached conj [(if (and (= op :match) (< arg settle-ns)) :early-match op) locked])
    (case op
      :fingers (let [ok? (not-any? true? (doall (repeatedly arg #(prompt "FAIL"))))
                     n (if locked fails (min 5 (+ fails arg)))]
                 [{:fails n :locked (or locked (= 5 n))} ok?])
      :match (let [minted? (prompt (str "MATCH " arg)) due? (and (not locked) (>= arg settle-ns))]
               [(if due? (assoc m :fails 0) m) (= minted? due?)])
      :right (let [r (rearm run pw)] (if locked [{:fails 0 :locked false} (= [0 "OK rearmed"] r)] [m (= [0 "OK not locked"] r)]))
      :wrong (let [w (wrong pw arg) r (rearm run w)]
               [m (cond (= "" w) (not (zero? (first r)))
                        locked (= [2 "DENIED WrongPassword"] r)
                        :else (= [0 "OK not locked"] r))])
      :malformed [m (= "DENIED BadPassword" (ask (str run "/req.sock") (str "REARM " arg)))])))

(defn trial [pw ops]
  (set-password! pw)
  (let [reply (atom "FAIL") sock (str tmp "/sensor" (inc @daemons)) srv (sensor! sock reply) held (atom true)]
    (try
      (with-daemon ["--mock-sensor" sock "--password-check" chkpwd "--password-user" user]
        (fn [run _]
          (reduce (fn [m op] (let [[m2 ok?] (step {:run run :reply reply :pw pw} m op)]
                               (if ok? m2 (do (println "  broke at" (pr-str m op)) (reset! held false) (reduced m)))))
                  {:fails 0 :locked false} ops)))
      @held
      (finally (.close srv)))))

(check "lockout model on a sequence that reaches every op in both states"
       (trial "p ä'\"\\ss%w" [[:wrong :other] [:right] [:malformed "zz"] [:fingers 4] [:match settle-ns] [:fingers 4] [:match (dec settle-ns)] [:fingers 1] [:match settle-ns] [:match 0]
                              [:malformed "6100"] [:fingers 2] [:wrong :prefix] [:wrong :suffix] [:match settle-ns] [:right] [:match settle-ns]]))
(let [r (tc/quick-check 6 (prop/for-all [pw line-password-gen ops (gen/vector op-gen 3 8)] (trial pw ops)) :seed seed)]
  (check (str "lockout model on random sequences (seed " seed ")") (:pass? r) (get-in r [:shrunk :smallest])))
(check "every op ran locked and unlocked"
       (= (set (for [op [:fingers :match :early-match :right :wrong :malformed] locked [true false]] [op locked])) @reached) @reached)

;; 2. The SEP path. strace answers the ioctls, one answer per tracer, so the checker
;; waits while the test swaps a locked enclave for an unlocked one. biogate runs the
;; checker without a PATH.

(def gate (str tmp "/checker"))
(spit gate (str "#!/bin/sh\n: > " tmp "/asked\nwhile [ ! -e " tmp "/go ]; do " (fs/which "sleep") " 0.02; done\nexec " chkpwd " \"$@\"\n"))
(fs/set-posix-file-permissions gate "rwx------")
(def device (str tmp "/sep"))
(spit device "")

(defn driver!
  "Answer PID's ioctls: success, and with LOCKED? a first word of 1 in the answer."
  [pid log locked?]
  (let [s (p/process {:out :string :err (fs/file (str log ".err"))}
                     (System/getenv "STRACE") "-p" (str pid) "-e" "trace=ioctl" "-X" "raw" "-o" log
                     "-e" (str "inject=ioctl:retval=0" (when locked? ":poke_exit=@arg3=01000000")))]
    (check "the stand-in driver attached" (te/eventually #(str/includes? (slurp (str log ".err")) "attached")))
    s))
(defn ioctls [log] (mapv #(case % "0x8010b10e" :state "0x4408b10f" :rearm %)
                         (map second (re-seq #"ioctl\(\d+, (0x[0-9a-f]+)" (slurp log)))))

(set-password! "right one")
(with-daemon ["--sep-device" device "--sep-rearm" device "--password-check" gate "--password-user" user]
  (fn [run pid]
    (let [locked-log (str tmp "/locked") open-log (str tmp "/open") a (driver! pid locked-log true)]
      (fs/create-file (str tmp "/go"))
      (check "SEP locked, wrong password: refused" (= [2 "DENIED WrongPassword"] (rearm run "wrong one")))
      (check "SEP locked, wrong password: the driver never sees it" (te/eventually #(= [:state] (ioctls locked-log))) (ioctls locked-log))
      (check "a SEP that stays locked is not reported as rearmed" (= [2 "DENIED StillLocked"] (rearm run "right one")))
      (fs/delete (str tmp "/go"))
      (fs/delete-if-exists (str tmp "/asked"))
      (let [answer (future (rearm run "right one"))]
        (check "the checker is asked before the driver"
               (and (te/eventually #(fs/exists? (str tmp "/asked")))
                    (te/eventually #(= [:state :state :rearm :state :state] (ioctls locked-log)))) (ioctls locked-log))
        (te/stop! a)
        (let [b (driver! pid open-log false)]
          (fs/create-file (str tmp "/go"))
          (check "SEP locked, right password: rearmed" (= [0 "OK rearmed"] (deref answer 10000 :timeout)))
          (check "the driver re-arms, then confirms" (= [:rearm :state] (ioctls open-log)) (ioctls open-log))
          (te/stop! b)))
      (check "a driver that refuses the ioctls fails the rearm" (= 2 (first (rearm run "right one")))))))

(with-daemon ["--sep-device" device "--sep-rearm" device]
  (fn [run _] (check "without a password checker rearm is refused" (= [2 "DENIED NoPasswordCheck"] (rearm run "right one")))))

;; 3. root_log_read.

(def verdict-like ["ok" "refused: no" "> ok" "" "line"])
(def log-gen
  (gen/fmap (fn [[lines end]] (str (str/join "\n" lines) end))
            (gen/tuple (gen/vector (gen/one-of [(gen/elements verdict-like)
                                                (gen/fmap #(str/join (repeat % "x")) (gen/elements [1023 1024 1025 2047 5000]))
                                                (gen/fmap #(str/replace % #"[\r\n]" " ") gen/string-ascii)]) 0 30)
                       (gen/elements ["" "\n"]))))

(defn printed
  "What the reader should print for LOG: its lines, those over 1024 bytes continued."
  [log]
  (let [lines (str/split log #"\n" -1) lines (if (= "" (last lines)) (butlast lines) lines)]
    (str/join (map #(str % "\n") (mapcat #(if (= "" %) [""] (map str/join (partition-all 1024 %))) lines)))))

(let [reply (atom (str "MATCH " settle-ns)) sock (str tmp "/logsensor") srv (sensor! sock reply)]
  (with-daemon ["--mock-sensor" sock]
    (fn [run _]
      (let [cap (str tmp "/cap.sock")
            ce (p/process {:out :string :err :string} cap-execd "--socket" cap "--pubkey" (str run "/pubkey") "--uid" "0" "--allow-mock-tokens")
            read-log (fn [path] (p/sh bin "exec" "--socket" (str run "/req.sock") "--target" cap "--action" "root_log_read" "--args" path))
            whole? (fn [log] (spit "/var/log/roder.log" log)
                     (let [{:keys [exit out err]} (read-log "/var/log/roder.log") ok? (and (zero? exit) (= out (str (printed log) "ok\n")))]
                       (when-not ok? (println "  exec exited" exit (pr-str (subs out (max 0 (- (count out) 80)))) (str/trim err)))
                       ok?))
            refused? (fn [path why] (let [{:keys [exit out]} (read-log path)] (and (= 1 exit) (= out (str "refused: " why "\n")))))]
        (try
          (check "cap-execd listens" (te/eventually #(fs/exists? cap)))
          (check "a log of verdict lines and long lines comes back whole"
                 (whole? (str (str/join "\n" (concat verdict-like (map #(str/join (repeat % "y")) [1024 1025 5000]))) "\nno newline")))
          (check "a 3 MB log comes back whole" (whole? (str/join (repeat 40000 (str (str/join (repeat 79 "z")) "\n")))))
          (let [r (tc/quick-check 12 (prop/for-all [log log-gen] (whole? log)) :seed seed)]
            (check (str "any log comes back whole (seed " seed ")") (:pass? r) (get-in r [:shrunk :smallest])))
          (check "a path off the allowlist is refused" (refused? "/etc/shadow" "log path not allowlisted"))
          (spit "/var/log/j313-schedd.log" "attached\n")
          (spit "/var/log/j313-schedd.log.1" "rotated\n")
          (check "the scheduler's log is readable"
                 (= [0 "attached\nok\n"] ((juxt :exit :out) (read-log "/var/log/j313-schedd.log")))
                 (read-log "/var/log/j313-schedd.log"))
          (check "its rotated neighbour is not" (refused? "/var/log/j313-schedd.log.1" "log path not allowlisted"))
          (check "a missing log is refused" (refused? "/var/log/biogate.log" "log cannot be opened"))
          (fs/create-sym-link "/var/log/beatdropd.log" "/etc/shadow")
          (check "a log that is a symlink is refused" (refused? "/var/log/beatdropd.log" "log cannot be opened"))
          (p/shell "mkfifo" "/var/log/cap-execd.log")
          (check "a log that is a fifo is refused, not waited on" (refused? "/var/log/cap-execd.log" "log is not a regular file"))
          (spit "/var/log/roder.log" (str/join (repeat 200000 "0123456789\n")))
          (let [tok (subs (ask (str run "/req.sock") (str "REQ root_log_read 15 " (str/join (map #(format "%02x" %) (.getBytes "/var/log/roder.log"))))) 3)]
            (with-open [ch (java.nio.channels.SocketChannel/open (java.net.UnixDomainSocketAddress/of cap))]
              (.write ch (java.nio.ByteBuffer/wrap (.getBytes (str tok " root_log_read /var/log/roder.log\n"))))
              (.read ch (java.nio.ByteBuffer/allocate 64))
              (check "a client that stops reading does not hold cap-execd"
                     (whole? "next\n")))
            (check "a client that hung up mid-log did not kill cap-execd" (.isAlive (:proc ce))))
          (finally (te/stop! ce) (.close srv)))))))

(te/cleanup! scratch)
(println (if (zero? @failures) "biogate rearm: all passed" (str "biogate rearm: " @failures " failed")))
(System/exit (if (zero? @failures) 0 1))
