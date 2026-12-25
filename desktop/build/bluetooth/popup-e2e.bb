#!/usr/bin/env snabb
(require '[babashka.classpath :as classpath] '[babashka.fs :as fs] '[babashka.process :as p]
         '[clojure.string :as str])
(def root (str (fs/normalize (fs/path (fs/parent (fs/real-path *file*)) "../../.."))))
(classpath/add-classpath (str root "/desktop/lib"))
(require '[nested-segel :as nested] '[test-env :as te])

(def dir (str (fs/create-temp-dir {:prefix "bluetooth-popup-"})))
(def shots (str (fs/create-dirs (or (first *command-line-args*) (str dir "/shots")))))
(def bin (str (fs/create-dirs (str dir "/bin"))))
(def failures (atom 0))
(defn check [label ok detail]
  (println (if ok "ok  " "FAIL") label (if ok "" (pr-str detail)))
  (when-not ok (swap! failures inc)))
(defn wait-for [f] (te/eventually f 10000 100))

;; A bluetoothctl whose adapter is the files of DIR: `on`, `found` (the scan's
;; second device is in range) and one `connected-MAC` or `paired-MAC` a device.
;; Like BlueZ, it knows of a scan only while the scanning client lives.
(def pods "A0:B1:C2:00:00:01")
(def keyboard "A0:B1:C2:00:00:02")
(def speaker "A0:B1:C2:00:00:03")
(def bluetoothctl
  (str "#!/bin/sh
cd " dir "
echo \"$*\" >> argv
yes_no() { if [ -e \"$1\" ]; then echo yes; else echo no; fi; }
case \"$1 $2\" in
  'show ') printf 'Controller 00:00:00:00:00:00 (public)\\n\\tPowered: %s\\n\\tDiscovering: no\\n' $(yes_no on) ;;
  'power on') touch on; echo 'Changing power on succeeded' ;;
  'power off') rm -f on; echo 'Changing power off succeeded' ;;
  'scan on') echo $$ > scan.pid; echo 'Discovery started'; exec sleep 600 ;;
  'devices ')
    echo 'Device " pods " AirPods'
    echo 'Device " keyboard " Keyboard'
    if [ -e found ]; then echo 'Device " speaker " Café Speaker'; fi ;;
  info*)
    printf 'Device %s (public)\\n\\tPaired: %s\\n\\tTrusted: %s\\n\\tConnected: %s\\n' $2 $(yes_no paired-$2) $(yes_no paired-$2) $(yes_no connected-$2)
    if [ $2 = " pods " ]; then printf '\\tIcon: audio-headphones\\n\\tBattery Percentage: 0x50 (80)\\n'; fi ;;
  pair*)
    if kill -0 $(cat scan.pid); then touch paired-during-scan; fi
    touch paired-$2; echo 'Pairing successful' ;;
  trust*) echo 'trust succeeded' ;;
  connect*)
    if [ $2 = " keyboard " ]; then echo 'Failed to connect: org.bluez.Error.Failed br-connection-page-timeout'; exit 1; fi
    touch connected-$2; echo 'Connection successful' ;;
  disconnect*) rm -f connected-$2; echo 'Successful disconnected' ;;
  remove*) rm -f paired-$2 connected-$2; echo 'Device has been removed' ;;
esac
"))
(spit (str bin "/bluetoothctl") bluetoothctl)
(fs/set-posix-file-permissions (str bin "/bluetoothctl") "rwx------")
(doseq [f ["on" (str "paired-" pods) (str "connected-" pods) (str "paired-" keyboard)]] (spit (str dir "/" f) ""))

(def v (nested/start! dir "bluetooth-popup" (str root "/desktop/configs/segel")))
(def env (merge (nested/env v)
                {"PATH" (str bin ":" (System/getenv "PATH")) "XDG_STATE_HOME" (str dir "/state")
                 "DBUS_SESSION_BUS_ADDRESS" "unix:path=/nonexistent"}))
(defn rows [] (:rows (nested/launcher v 20)))
(defn labels [] (map first (rows)))
(defn selected [] (nested/ctl v '(let [l (:launcher @segel.main/ui-state)] (:label (get (:matches l) (:selected l))))))
(defn shot! [n] (p/sh {:extra-env {"WAYLAND_DISPLAY" (:wayland v)}} "grim" (str shots "/" n ".png")))
(defn marked? [f] (fs/exists? (str dir "/" f)))
(defn commands [] (str/split-lines (slurp (str dir "/argv"))))
(defn scanning? []
  (when-let [pid (when (marked? "scan.pid") (str/trim (slurp (str dir "/scan.pid"))))]
    (fs/exists? (str "/proc/" pid))))
(def running (atom nil))
(defn open! []
  (fs/delete-if-exists (str dir "/scan.pid"))
  (reset! running (p/process {:extra-env env :in "" :out (fs/file dir "out") :err :out} (str root "/desktop/bin/bluetooth"))))
(defn output [] (slurp (str dir "/out")))
(defn ended? [] (some? (deref @running 10000 nil)))
(defn cli [& args]
  (apply p/sh {:extra-env env :in ""} (str root "/desktop/bin/bluetooth") args))

(try
  (nested/ctl v '(user.config/open-apps!))
  (nested/type! v "bluetooth")
  (check "typing bluetooth in the launcher puts the popup first" (= "Bluetooth: connect a device" (first (labels))) (labels))
  (nested/key! v "escape")

  (open!)
  (check "it opens with the devices BlueZ knows, the connected one marked with its battery"
         (wait-for #(= ["● AirPods" "connected" "80 %"] (first (rows)))) (rows))
  (check "it scans while it is open" (wait-for scanning?) (output))
  (nested/key! v "down")
  (let [before (selected)]
    (spit (str dir "/connected-" keyboard) "")
    (spit (str dir "/found") "")
    (check "a device the scan finds joins the open list" (wait-for #(some #{"Café Speaker"} (labels))) (labels))
    (check "and the selection stays on its device, which has connected since"
           (and (= "Keyboard" before) (wait-for #(= "● Keyboard" (selected)))) [before (selected)])
    (fs/delete (str dir "/connected-" keyboard)))
  (shot! "list")
  (nested/key! v "escape")
  (check "closing it ends the popup and the scan" (and (ended?) (not (scanning?))) (output))

  (open!)
  (wait-for #(= "● AirPods" (first (labels))))
  (nested/key! v "enter")
  (check "picking the connected device disconnects it"
         (and (ended?) (not (marked? (str "connected-" pods))) (str/includes? (output) "Disconnected from AirPods")) (output))

  (open!)
  (wait-for #(= "AirPods" (first (labels))))
  (nested/key! v "enter")
  (check "picking a paired device connects it, without pairing again"
         (and (ended?) (marked? (str "connected-" pods)) (not-any? #(= (str "pair " pods) %) (commands))) (output))

  (open!)
  (wait-for #(seq (labels)))
  (nested/type! v "speaker")
  (wait-for #(= "Café Speaker" (first (labels))))
  (nested/key! v "enter")
  (check "picking a new device pairs, trusts and connects it, in that order"
         (and (ended?) (marked? (str "connected-" speaker))
              (= [(str "pair " speaker) (str "trust " speaker) (str "connect " speaker)]
                 (filter #(re-find (re-pattern (str "^(pair|trust|connect) " speaker)) %) (commands)))) (commands))

  (check "and only once the scan has stopped" (not (marked? "paired-during-scan")) (commands))

  (open!)
  (wait-for #(seq (labels)))
  (nested/type! v "forget caf")
  (wait-for #(= "Forget Café Speaker" (first (labels))))
  (nested/key! v "enter")
  (check "forgetting a device removes it" (and (ended?) (not (marked? (str "paired-" speaker)))) (output))

  (open!)
  (wait-for #(seq (labels)))
  (nested/type! v "turn bluetooth")
  (wait-for #(= "Turn Bluetooth off" (first (labels))))
  (nested/key! v "enter")
  (check "Turn Bluetooth off powers it off" (and (ended?) (not (marked? "on"))) (output))

  (open!)
  (check "off, it offers only to turn on, and does not scan"
         (and (wait-for #(= ["Turn Bluetooth on"] (labels))) (not (marked? "scan.pid"))) (labels))
  (shot! "off")
  (nested/key! v "enter")
  (check "turning it on brings the devices back"
         (and (wait-for #(= "● AirPods" (first (labels)))) (marked? "on")) (labels))
  (nested/key! v "escape")
  (ended?)

  (let [{:keys [exit out]} (cli "connect" "keyboard")]
    (check "a failed connect from the command line says why and exits 1"
           (and (= 1 exit) (str/includes? out "Could not connect to Keyboard: It did not answer.")) [exit out]))
  (check "list prints a device a line" (= 3 (count (str/split-lines (:out (cli "list"))))) (cli "list"))
  (check "disconnect takes an address" (and (= 0 (:exit (cli "disconnect" pods))) (not (marked? (str "connected-" pods)))) (output))
  (check "power off works from the command line" (and (= 0 (:exit (cli "power" "off"))) (not (marked? "on"))) (output))
  (finally
    (some-> @running p/destroy-tree)
    (nested/stop! v)))
(println "screenshots:" shots)
(System/exit (if (zero? @failures) 0 1))
