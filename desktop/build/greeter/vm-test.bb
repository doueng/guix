#!/usr/bin/env snabb
;; The greeter in a VM (T370): the real greetd, PAM, elogind and segel --greeter
;; on virtio-gpu, under qemu TCG on guix-builder, never the live login.
;; Builds the image from vm.scm here (no offload) unless one is given.
;;
;; usage: bb desktop/build/greeter/vm-test.bb [IMAGE.qcow2] [OUTDIR]
;; Run from the repo root; SEGEL_DIR picks the segel checkout as for make.
(require '[babashka.process :as p] '[clojure.string :as str] '[babashka.fs :as fs])
(import '[java.net Socket])

(def image
  (or (not-empty (first *command-line-args*))
      (-> (p/shell {:out :string} (str (fs/home) "/.config/guix/current/bin/guix")
                   "system" "image" "--no-offload" "--max-jobs=2" "-t" "qcow2-gpt"
                   "--image-size=6G" "-L" "modules" "desktop/build/greeter/vm.scm")
          :out str/trim str/split-lines last)))
(def out (fs/create-dirs (or (second *command-line-args*) (str (fs/create-temp-dir {:prefix "greeter-vm-"})))))
(def host "guix-builder")
(def rdir "/tmp/t370vm")
(defn ssh [& cmd] (let [r (apply p/shell {:out :string :err :string :continue true} "ssh" "-o" "BatchMode=yes" host cmd)] (str (:out r) (:err r))))
(def t0 (System/currentTimeMillis))
(defn log [& xs] (let [s (str (format "%7.1fs " (/ (- (System/currentTimeMillis) t0) 1000.0)) (str/join " " xs))] (println s) (spit (str out "/run.log") (str s "\n") :append true)))
(def results (atom []))
(defn check [name ok? & [detail]] (swap! results conj [name ok?]) (log (if ok? "ok  " "FAIL") name (or detail "")))

;; 1. qemu on the builder: snapshot drive, so the image stays pristine.
(log "copying image" image)
(p/shell "ssh" "-o" "BatchMode=yes" host (str "rm -rf " rdir "; mkdir -p " rdir))
(p/shell "scp" "-q" image (str host ":" rdir "/disk.qcow2"))
(ssh (str "cd " rdir " && chmod u+w disk.qcow2 && setsid nohup guix shell qemu ovmf-aarch64 -- sh -c '"
          "exec qemu-system-aarch64 -M virt -cpu max -smp 4 -m 2048 "
          "-bios $GUIX_ENVIRONMENT/share/firmware/ovmf_aarch64.bin "
          "-drive file=disk.qcow2,if=virtio,snapshot=on "
          "-device virtio-gpu-pci,xres=1280,yres=800 -device qemu-xhci -device usb-kbd "
          "-nic user,model=virtio-net-pci -display none -pidfile " rdir "/qemu.pid "
          "-device virtio-serial-pci -chardev socket,id=c0,host=127.0.0.1,port=4445,server=on,wait=off "
          "-device virtconsole,chardev=c0 -monitor tcp:127.0.0.1:4444,server,nowait'"
          " > qemu.log 2>&1 < /dev/null &"))
(Thread/sleep 3000)
(def tunnel (p/process ["ssh" "-o" "BatchMode=yes" "-N" "-L" "14444:127.0.0.1:4444" "-L" "14445:127.0.0.1:4445" host]))
(Thread/sleep 3000)

(def serial (Socket. "127.0.0.1" 14445))
(def sbuf (StringBuilder.))
(future (let [in (.getInputStream serial)] (loop [] (let [b (.read in)] (when (>= b 0) (locking sbuf (.append sbuf (char b))) (recur))))))
(defn serial-text [] (locking sbuf (str sbuf)))
(defn wait-serial [re ms] (let [end (+ (System/currentTimeMillis) ms)] (loop [] (cond (re-find re (serial-text)) true (> (System/currentTimeMillis) end) false :else (do (Thread/sleep 500) (recur))))))
(def mon (Socket. "127.0.0.1" 14444))
(def mon-out (.getOutputStream mon))
(future (let [in (.getInputStream mon)] (loop [] (when (>= (.read in) 0) (recur)))))
(defn monitor [cmd] (.write mon-out (.getBytes (str cmd "\n"))) (.flush mon-out) (Thread/sleep 250))

(def marker (atom 0))
(defn sh-vm
  "Run CMD as root on ttyAMA0, return its output."
  [cmd & [ms]]
  ;; The end marker is computed by the shell, so the echoed command line never
  ;; contains it.
  (let [n (+ 1000 (swap! marker inc)) tag (str "ZZ" (inc n) "ZZ")
        start (count (serial-text))
        o (.getOutputStream serial)]
    (.write o (.getBytes (str cmd "; echo ZZ$((" n "+1))ZZ\n"))) (.flush o)
    (let [end (+ (System/currentTimeMillis) (or ms 120000))]
      (loop []
        (let [s (subs (serial-text) start) i (str/index-of s tag)]
          (cond i (str/trim (str/replace (subs s 0 i) #"\r|\u001b\[\?2004[hl]" ""))
                (> (System/currentTimeMillis) end) (str "TIMEOUT " cmd)
                :else (do (Thread/sleep 300) (recur))))))))

(defn shot
  "Screendump NAME.png into OUT; returns the raw P6 PPM's path, for pixels."
  [name]
  (monitor (str "screendump " rdir "/" name ".ppm"))
  (Thread/sleep 2000)
  (ssh (str "cd " rdir " && guix shell netpbm -- pnmtopng " name ".ppm > " name ".png 2>/dev/null"))
  (p/shell {:continue true} "scp" "-q" (str host ":" rdir "/" name ".png") (str out "/" name ".png"))
  (p/shell {:continue true} "scp" "-q" (str host ":" rdir "/" name ".ppm") (str out "/" name ".ppm"))
  (str out "/" name ".ppm"))

(defn pixels
  "[w h rgb-bytes] of the P6 PPM at PATH (qemu's screendump), or nil."
  [path]
  (when (fs/exists? path)
    (let [bs (fs/read-all-bytes path)
          hdr (loop [i 0 nl 0] (if (= nl 3) i (recur (inc i) (if (= 10 (aget bs i)) (inc nl) nl))))
          [w h] (map parse-long (rest (re-find #"P6\s+(\d+)\s+(\d+)" (String. bs 0 (int hdr)))))]
      [w h (java.util.Arrays/copyOfRange bs (int hdr) (alength bs))])))

(defn count-px
  "Pixels of PPM in the box [x0 y0 x1 y1) for which (pred r g b)."
  [[w _ rgb] [x0 y0 x1 y1] pred]
  (let [px (fn [i] (bit-and 0xff (aget ^bytes rgb i)))]
    (reduce (fn [n y]
              (reduce (fn [n x]
                        (let [i (* 3 (+ x (* y w)))]
                          (if (pred (px i) (px (inc i)) (px (+ i 2))) (inc n) n)))
                      n (range x0 x1)))
            0 (range y0 y1))))

(defn near [[r g b]] (fn [r' g' b'] (and (<= (abs (- r r')) 16) (<= (abs (- g g')) 16) (<= (abs (- b b')) 16))))
;; Grey, or as near it as the card's paper is (#eeede9).
(defn grey? [r g b] (<= (- (max r g b) (min r g b)) 16))

(def keymap {\space "spc" \- "minus" \. "dot" \/ "slash"})
(defn type! [s] (doseq [c s] (monitor (str "sendkey " (cond (keymap c) (keymap c) (Character/isUpperCase c) (str "shift-" (str/lower-case c)) :else c)))))
(defn key! [k] (monitor (str "sendkey " k)))

(try
  (check "VM booted to a root shell on ttyAMA0" (wait-serial #"(?m)root@greetvm.*[#] ?$" 1500000))
  (sh-vm "stty -echo; bind 'set enable-bracketed-paste off'; export PS1='# '")
  (log "uptime" (sh-vm "cat /proc/uptime"))
  ;; 2. greeter visible: segel --greeter wrote its ready line.
  (let [ready (loop [i 0] (let [s (sh-vm "cat /var/lib/segel-greeter/greeter.log 2>/dev/null")] (if (or (re-find #"(?i)ready" s) (> i 120)) s (do (Thread/sleep 5000) (recur (inc i))))))]
    (log "greeter.log:" ready)
    (check "segel --greeter reported ready" (boolean (re-find #"(?i)ready" ready))))
  (log "greetd.log:" (sh-vm "tail -20 /var/log/greetd.log"))
  (log "procs:" (sh-vm "ps -eo user,pid,etimes,args | grep -E 'greetd|segel|tuigreet' | grep -v grep"))
  (log "boot to ready: uptime" (sh-vm "cat /proc/uptime") "stat greeter.log" (sh-vm "stat -c %Y /var/lib/segel-greeter/greeter.log; date +%s"))
  ;; The card's look (design B): the screen is the black-and-white still, the
  ;; card in the lower left corner; its password well is near #fbfaf6.
  (let [[w h :as ppm] (pixels (shot "01-card"))]
    (check "the card stands in the lower left corner"
           (and ppm (> (count-px ppm [0 (quot h 2) (quot w 2) h] (near [251 250 246])) 4000)
                ;; Not the Brygga card in the upper middle (40,000 there at 2560x1600).
                (< (count-px ppm [(quot w 3) (quot h 4) (* 2 (quot w 3)) (quot h 2)] (near [251 250 246])) 5000)))
    (check "the screen is black and white"
           (and ppm (> (count-px ppm [0 0 w h] grey?) (* 0.99 w h)))))
  ;; 3. wrong password
  (type! "wrong") (key! "ret") (Thread/sleep 15000)
  (shot "02-wrong")
  (check "wrong password: greeter still up, no alice session"
         (let [s (sh-vm "loginctl list-sessions --no-legend; pgrep -u alice . | wc -l")] (log s) (str/ends-with? (str/trim s) "0")))
  ;; 4. caps lock hint
  (key! "caps_lock") (type! "x") (Thread/sleep 4000)
  (shot "03-caps")
  (key! "ctrl-u") (key! "caps_lock") (Thread/sleep 2000)
  ;; 5. greetd restart: the greeter comes back
  (log "restart greetd:" (sh-vm "herd restart greetd 2>&1 | tail -2"))
  (Thread/sleep 30000)
  (log "procs after restart:" (sh-vm "ps -eo user,pid,etimes,args | grep -E 'greetd|segel|tuigreet' | grep -v grep"))
  (check "greeter back after greetd restart" (re-find #"segel" (sh-vm "pgrep -u greeter -a segel")))
  (shot "04-after-restart")
  ;; 6. right password: alice's segel session starts
  (type! "test") (key! "ret") (Thread/sleep 45000)
  (let [s (sh-vm "loginctl list-sessions --no-legend; ps -u alice -o pid,args | head")]
    (log s)
    (check "right password: alice's session runs segel" (boolean (re-find #"segel" s))))
  (shot "05-session")
  ;; 7. logout: quit alice's segel, the greeter returns
  (sh-vm "pkill -TERM -u alice -x segel")
  (Thread/sleep 40000)
  (check "logout returns to the greeter" (re-find #"segel" (sh-vm "pgrep -u greeter -a segel")))
  (shot "06-after-logout")
  ;; 8. segel greeter crashes: the launcher falls back to tuigreet
  (sh-vm "pkill -SEGV -u greeter -x segel")
  (Thread/sleep 30000)
  (let [s (sh-vm "ps -eo user,args | grep -E 'tuigreet|segel' | grep -v grep; tail -5 /var/lib/segel-greeter/greeter.log")]
    (log s)
    (check "a crashed greeter falls back to tuigreet" (boolean (re-find #"tuigreet" s))))
  (shot "07-tuigreet")
  (finally
    (spit (str out "/serial.log") (serial-text))
    (ssh (str "kill $(cat " rdir "/qemu.pid) 2>/dev/null; true"))
    (p/destroy tunnel)
    (log "RESULT" (count (filter second @results)) "/" (count @results) "passed; screenshots in" (str out))
    (shutdown-agents)
    (System/exit (if (and (seq @results) (every? second @results)) 0 1))))
