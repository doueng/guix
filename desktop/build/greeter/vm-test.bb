#!/usr/bin/env snabb
(require '[babashka.classpath :as classpath] '[babashka.process :as p] '[clojure.string :as str] '[babashka.fs :as fs])
(classpath/add-classpath (str (fs/path (fs/parent (fs/absolutize *file*)) "../../lib")))
(require '[test-env :as te] '[vm-accel :as va])
(import '[java.net Socket])

(defn parse-cli [args]
  (loop [xs args opts {:mode nil :pos []}]
    (if-let [a (first xs)]
      (case a
        "--local"  (recur (next xs) (assoc opts :mode :local))
        "--remote" (recur (next xs) (assoc opts :mode :remote))
        (recur (next xs) (update opts :pos conj a)))
      opts)))

(def cli (parse-cli *command-line-args*))
(def local-kvm? (or (= :local (:mode cli))
                    (and (not= :remote (:mode cli)) (va/kvm-available?))))
(def accel (when local-kvm? (va/local-accel {:smp 4})))
(def host "guix-builder")
(def ssh-opts ["-o" "BatchMode=yes" "-o" "ConnectTimeout=15" "-o" "ServerAliveInterval=10" "-o" "ServerAliveCountMax=3"])
;; ssh's own timeouts end at login: Tailscale SSH holds the login open until
;; someone visits its re-auth link, so only a deadline on the command ends it.
(defn bounded [secs prog & args]
  (let [{:keys [exit out err]} (apply p/shell {:out :string :err :string :continue true} "timeout" "-k" "5" (str secs) prog (concat ssh-opts args))]
    {:exit exit :text (str out err)}))
(defn remote! [secs what prog & args]
  (let [{:keys [exit text]} (apply bounded secs prog args)]
    (when-not (zero? exit)
      (binding [*out* *err*]
        (println (str "vm-test: " what " on " host (if (#{124 137} exit) (str " did not finish in " secs " s") (str " failed, exit " exit)) ":"))
        (println (str/trim text))
        (when (re-find #"login\.tailscale\.com" text)
          (println "vm-test: Tailscale SSH wants a re-auth: open the link above, then run this again.")))
      (System/exit 1))
    text))
(when-not local-kvm?
  (remote! 30 "ssh login" "ssh" host "true"))

(def image
  (or (not-empty (first (:pos cli)))
      (-> (p/shell {:out :string} (str (fs/home) "/.config/guix/current/bin/guix")
                   "system" "image" "--no-offload" "--max-jobs=2" "-t" "qcow2-gpt"
                   "--image-size=6G" "-L" "modules" "desktop/build/greeter/vm.scm")
          :out str/trim str/split-lines last)))
(def out (fs/create-dirs (or (second (:pos cli)) (str (fs/create-temp-dir {:prefix "greeter-vm-"})))))
(def rdir (if local-kvm? (str out "/vm") "/tmp/t370vm"))
(def mon-port (if local-kvm? (te/free-port) 14444))
(def ser-port (if local-kvm? (te/free-port) 14445))
(defn ssh [& cmd] (:text (apply bounded 300 "ssh" host cmd)))
(defn fetch! [file] (bounded 120 "scp" "-q" (str host ":" rdir "/" file) (str out "/" file)))
(def t0 (System/currentTimeMillis))
(defn log [& xs] (let [s (str (format "%7.1fs " (/ (- (System/currentTimeMillis) t0) 1000.0)) (str/join " " xs))] (println s) (spit (str out "/run.log") (str s "\n") :append true)))
(def results (atom []))
(defn check [name ok? & [detail]] (swap! results conj [name ok?]) (log (if ok? "ok  " "FAIL") name (or detail "")))

(def local-vm (atom nil))
(def tunnel
  (if local-kvm?
    (do
      (log "starting local VM" (:mode accel) (or (:cpulist accel) "all-cpus") "image" image)
      (fs/create-dirs rdir)
      (let [disk (str rdir "/disk.qcow2")
            qcmd (str (when (seq (:prefix accel)) (str (str/join " " (:prefix accel)) " "))
                      "exec qemu-system-aarch64 -M virt " (str/join " " (:args accel)) " -m 2048 "
                      "-bios $GUIX_ENVIRONMENT/share/firmware/ovmf_aarch64.bin "
                      "-drive file=" disk ",if=virtio,snapshot=on "
                      "-device virtio-gpu-pci,xres=1280,yres=800 -device qemu-xhci -device usb-kbd "
                      "-nic user,model=virtio-net-pci -display none "
                      "-device virtio-serial-pci -chardev socket,id=c0,host=127.0.0.1,port=" ser-port ",server=on,wait=off "
                      "-device virtconsole,chardev=c0 -monitor tcp:127.0.0.1:" mon-port ",server,nowait")]
        (fs/copy image disk {:replace-existing true})
        (fs/set-posix-file-permissions disk "rw-r--r--")
        (reset! local-vm (p/process [(str (fs/home) "/.config/guix/current/bin/guix")
                                     "shell" "qemu" "ovmf-aarch64" "--" "sh" "-c" qcmd]
                                    {:out (fs/file (str out "/qemu.log"))
                                     :err :out})))
      nil)
    (do
      (log "copying image" image)
      (remote! 60 "making the work directory" "ssh" host (str "rm -rf " rdir "; mkdir -p " rdir))
      (remote! 1800 "copying the image" "scp" "-q" image (str host ":" rdir "/disk.qcow2"))
      (remote! 60 "starting the VM" "ssh" host
               (str "cd " rdir " && chmod u+w disk.qcow2 || exit 1; setsid nohup guix shell qemu ovmf-aarch64 -- sh -c '"
                    "exec qemu-system-aarch64 -M virt -cpu max -smp 4 -m 2048 "
                    "-bios $GUIX_ENVIRONMENT/share/firmware/ovmf_aarch64.bin "
                    "-drive file=disk.qcow2,if=virtio,snapshot=on "
                    "-device virtio-gpu-pci,xres=1280,yres=800 -device qemu-xhci -device usb-kbd "
                    "-nic user,model=virtio-net-pci -display none -pidfile " rdir "/qemu.pid "
                    "-device virtio-serial-pci -chardev socket,id=c0,host=127.0.0.1,port=4445,server=on,wait=off "
                    "-device virtconsole,chardev=c0 -monitor tcp:127.0.0.1:4444,server,nowait'"
                    " > qemu.log 2>&1 < /dev/null &"))
      (Thread/sleep 3000) ; test-hygiene: ok, wait for QEMU VM monitor socket startup
      (p/process (into ["ssh"] (concat ssh-opts ["-N" "-L" "14444:127.0.0.1:4444" "-L" "14445:127.0.0.1:4445" host]))))))

(defn connect [port] (or (te/eventually #(try (Socket. "127.0.0.1" port) (catch java.net.ConnectException _ nil)))
                         (throw (ex-info (str "no VM socket on port " port) {}))))

(def serial (connect ser-port))
(def sbuf (StringBuilder.))
(future (let [in (.getInputStream serial)] (loop [] (let [b (.read in)] (when (>= b 0) (locking sbuf (.append sbuf (char b))) (recur))))))
(defn serial-text [] (locking sbuf (str sbuf)))
(defn wait-serial [re ms] (boolean (te/eventually #(re-find re (serial-text)) ms)))
(def mon (connect mon-port))
(def mon-out (.getOutputStream mon))
(future (let [in (.getInputStream mon)] (loop [] (when (>= (.read in) 0) (recur)))))
(defn monitor [cmd] (.write mon-out (.getBytes (str cmd "\n"))) (.flush mon-out) (Thread/sleep 250)) ; test-hygiene: ok, pace QEMU monitor sendkey commands

(def marker (atom 0))
(defn sh-vm [cmd & [ms]]
  (let [n (+ 1000 (swap! marker inc)) tag (str "ZZ" (inc n) "ZZ")
        start (count (serial-text))
        o (.getOutputStream serial)]
    (.write o (.getBytes (str cmd "; echo ZZ$((" n "+1))ZZ\n"))) (.flush o)
    (or (te/eventually #(let [s (subs (serial-text) start)]
                          (when-let [i (str/index-of s tag)]
                            (str/trim (str/replace (subs s 0 i) #"\r|\u001b\[\?2004[hl]" ""))))
                       (or ms 120000))
        (str "TIMEOUT " cmd))))

(defn shot [name]
  (monitor (str "screendump " rdir "/" name ".ppm"))
  (Thread/sleep 2000) ; test-hygiene: ok, wait for QEMU screendump PPM flush
  (if local-kvm?
    (let [ppm (str rdir "/" name ".ppm")
          out-ppm (str out "/" name ".ppm")
          out-png (str out "/" name ".png")]
      (when (fs/exists? ppm)
        (fs/copy ppm out-ppm {:replace-existing true})
        (p/sh {:continue true} (str (fs/home) "/.config/guix/current/bin/guix")
              "shell" "netpbm" "--" "sh" "-c"
              (str "pnmtopng '" out-ppm "' > '" out-png "' 2>/dev/null")))
      out-ppm)
    (do
      (ssh (str "cd " rdir " && guix shell netpbm -- pnmtopng " name ".ppm > " name ".png 2>/dev/null"))
      (fetch! (str name ".png"))
      (fetch! (str name ".ppm"))
      (str out "/" name ".ppm"))))

(defn pixels [path]
  (when (fs/exists? path)
    (let [bs (fs/read-all-bytes path)
          hdr (loop [i 0 nl 0] (if (= nl 3) i (recur (inc i) (if (= 10 (aget bs i)) (inc nl) nl))))
          [w h] (map parse-long (rest (re-find #"P6\s+(\d+)\s+(\d+)" (String. bs 0 (int hdr)))))]
      [w h (java.util.Arrays/copyOfRange bs (int hdr) (alength bs))])))

(defn count-px [[w _ rgb] [x0 y0 x1 y1] pred]
  (let [px (fn [i] (bit-and 0xff (aget ^bytes rgb i)))]
    (reduce (fn [n y]
              (reduce (fn [n x]
                        (let [i (* 3 (+ x (* y w)))]
                          (if (pred (px i) (px (inc i)) (px (+ i 2))) (inc n) n)))
                      n (range x0 x1)))
            0 (range y0 y1))))

(defn near [[r g b]] (fn [r' g' b'] (and (<= (abs (- r r')) 16) (<= (abs (- g g')) 16) (<= (abs (- b b')) 16))))

(def keymap {\space "spc" \- "minus" \. "dot" \/ "slash"})
(defn type! [s] (doseq [c s] (monitor (str "sendkey " (cond (keymap c) (keymap c) (Character/isUpperCase c) (str "shift-" (str/lower-case c)) :else c)))))
(defn key! [k] (monitor (str "sendkey " k)))

(try
  (check "VM booted to a root shell on ttyAMA0" (wait-serial #"(?m)root@greetvm.*[#] ?$" 1500000))
  (sh-vm "stty -echo; bind 'set enable-bracketed-paste off'; export PS1='# '")
  (log "uptime" (sh-vm "cat /proc/uptime"))
  (let [log-text #(sh-vm "cat /var/lib/segel-greeter/greeter.log 2>/dev/null")
        ready (or (te/eventually #(let [s (log-text)] (when (re-find #"(?i)ready" s) s)) 600000) (log-text))]
    (log "greeter.log:" ready)
    (check "segel --greeter reported ready" (boolean (re-find #"(?i)ready" ready))))
  (log "greetd.log:" (sh-vm "tail -20 /var/log/greetd.log"))
  (log "procs:" (sh-vm "ps -eo user,pid,etimes,args | grep -E 'greetd|segel|tuigreet' | grep -v grep"))
  (log "boot to ready: uptime" (sh-vm "cat /proc/uptime") "stat greeter.log" (sh-vm "stat -c %Y /var/lib/segel-greeter/greeter.log; date +%s"))
  (let [[w h :as ppm] (pixels (shot "01-card"))
        accent (near [203 166 247])]
    (check "the glass panel stands in the centre"
           (and ppm (> (count-px ppm [(quot w 3) (quot h 4) (* 2 (quot w 3)) (* 3 (quot h 4))] accent) 2000)
                (< (count-px ppm [0 (* 3 (quot h 4)) (quot w 4) h] accent) 200)))
    (check "the wallpaper shows"
           (and ppm (< (count-px ppm [0 0 w h] (near [17 17 27])) (* 0.5 w h)))))
  (type! "wrong") (key! "ret") (Thread/sleep 15000) ; test-hygiene: ok, wait for PAM rejection in QEMU VM
  (shot "02-wrong")
  (check "wrong password: greeter still up, no alice session"
         (let [s (sh-vm "loginctl list-sessions --no-legend; pgrep -u alice . | wc -l")] (log s) (str/ends-with? (str/trim s) "0")))
  (key! "caps_lock") (type! "x") (Thread/sleep 4000) ; test-hygiene: ok, wait for QEMU VM greeter redraw
  (shot "03-caps")
  (key! "ctrl-u") (key! "caps_lock") (Thread/sleep 2000) ; test-hygiene: ok, wait for QEMU VM greeter redraw
  (log "restart greetd:" (sh-vm "herd restart greetd 2>&1 | tail -2"))
  (Thread/sleep 30000) ; test-hygiene: ok, wait for greetd restart in QEMU VM
  (log "procs after restart:" (sh-vm "ps -eo user,pid,etimes,args | grep -E 'greetd|segel|tuigreet' | grep -v grep"))
  (check "greeter back after greetd restart" (re-find #"segel" (sh-vm "pgrep -u greeter -a segel")))
  (shot "04-after-restart")
  (type! "test") (key! "ret") (Thread/sleep 45000) ; test-hygiene: ok, wait for QEMU VM user session startup
  (let [s (sh-vm "loginctl list-sessions --no-legend; ps -u alice -o pid,args | head")]
    (log s)
    (check "right password: alice's session runs segel" (boolean (re-find #"segel" s))))
  (shot "05-session")
  (let [s (sh-vm "cat /home/alice/.local/state/segel/segel.log /home/alice/.local/state/segel/session.log")]
    (log s)
    (check "alice's segel is ready and has not crashed"
           (and (str/includes? s "segel ready") (not (re-find #"panic|fault|killed by|crashed" s)))))
  (sh-vm "pkill -TERM -u alice -f segel-session.scm")
  (check "logout returns to the greeter" (te/eventually #(re-find #"segel" (sh-vm "pgrep -u greeter -a segel")) 180000))
  (log "greeter.log after logout:" (sh-vm "tail -3 /var/lib/segel-greeter/greeter.log; cat /proc/uptime; tail -5 /home/alice/.local/state/segel/session.log"))
  (shot "06-after-logout")
  (sh-vm "pkill -SEGV -u greeter -x segel")
  (Thread/sleep 30000) ; test-hygiene: ok, wait for QEMU VM tuigreet fallback
  (let [s (sh-vm "ps -eo user,args | grep -E 'tuigreet|segel' | grep -v grep; tail -5 /var/lib/segel-greeter/greeter.log")]
    (log s)
    (check "a crashed greeter falls back to tuigreet" (boolean (re-find #"tuigreet" s))))
  (shot "07-tuigreet")
  (finally
    (spit (str out "/serial.log") (serial-text))
    (if local-kvm?
      (when-let [p @local-vm] (te/stop! p))
      (do
        (ssh (str "kill $(cat " rdir "/qemu.pid) 2>/dev/null; true"))
        (when tunnel (p/destroy tunnel))))
    (log "RESULT" (count (filter second @results)) "/" (count @results) "passed; screenshots in" (str out))
    (shutdown-agents)
    (System/exit (if (and (seq @results) (every? second @results)) 0 1))))
