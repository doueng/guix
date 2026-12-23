#!/usr/bin/env snabb
;; The popup as you see it: desktop/bin/wifi in a nested segel, with an nmcli
;; stand-in (joining for real is vm-test.bb's). Give a directory to keep the screenshots.
(require '[babashka.classpath :as classpath] '[babashka.fs :as fs] '[babashka.process :as p]
         '[clojure.string :as str])
(def root (str (fs/normalize (fs/path (fs/parent (fs/real-path *file*)) "../../.."))))
(classpath/add-classpath (str root "/desktop/lib"))
(require '[nested-segel :as nested] '[test-env :as te])

(def dir (str (fs/create-temp-dir {:prefix "wifi-popup-"})))
(def shots (str (fs/create-dirs (or (first *command-line-args*) (str dir "/shots")))))
(def bin (str (fs/create-dirs (str dir "/bin"))))
(def password "s3cret: Horse")
(def failures (atom 0))
(defn check [label ok detail]
  (println (if ok "ok  " "FAIL") label (if ok "" (pr-str detail)))
  (when-not ok (swap! failures inc)))
(defn wait-for [f] (te/eventually f 10000 100))

(def nmcli
  (str "#!/bin/sh
echo \"$*\" >> " dir "/argv
case \"$*\" in
  *'connection add'*) echo \"Connection 'x' (11111111-2222-3333-4444-555555555555) successfully added.\" ;;
  *'connection up'*'passwd-file /dev/stdin'*) cat > " dir "/stdin ;;
  *'radio wifi') echo enabled ;;
  *'UUID,TYPE connection show') printf 'u1:802-11-wireless\\nu2:tun\\n' ;;
  *'802-11-wireless.ssid connection show'*) printf 'connection.uuid:u1\\nconnection.timestamp:7\\n802-11-wireless.ssid:Office\\n' ;;
  *'--rescan no') printf '*:68:WPA2:Home 5G\\n :30:WPA2:DIRECT-0A-HP DeskJet\\n' ;;
  *'--rescan auto')
    while [ ! -e " dir "/scanned ]; do sleep 0.1; done
    printf '*:68:WPA2:Home 5G\\n :82::Café Wi-Fi\\n :55:WPA2:Office\\n :30:WPA2:DIRECT-0A-HP DeskJet\\n :24:WPA2 802.1X:eduroam\\n' ;;
esac
"))
(spit (str bin "/nmcli") nmcli)
(spit (str bin "/browser") "#!/bin/sh\n")
(doseq [f ["nmcli" "browser"]] (fs/set-posix-file-permissions (str bin "/" f) "rwx------"))

(def v (nested/start! dir "wifi-popup" (str root "/desktop/configs/segel")))
(defn labels [] (map first (:rows (nested/launcher v 20))))
(defn shot! [n] (p/sh {:extra-env {"WAYLAND_DISPLAY" (:wayland v)}} "grim" (str shots "/" n ".png")))
(try
  (nested/ctl v '(user.config/open-apps!))
  (nested/type! v "wifi")
  (check "typing wifi in the launcher puts the popup first" (= "Wi-Fi: join a network" (first (labels))) (labels))
  (nested/key! v "escape")
  (let [run (p/process {:extra-env (merge (nested/env v)
                                          {"PATH" (str bin ":" (System/getenv "PATH")) "WIFI_BROWSER" (str bin "/browser")
                                           "XDG_STATE_HOME" (str dir "/state") "DBUS_SESSION_BUS_ADDRESS" "unix:path=/nonexistent"
                                           "WIFI_CHECK_URL" "http://127.0.0.1:9/"})
                        :in "" :out (fs/file dir "out") :err :out}
                       (str root "/desktop/bin/wifi"))]
    (check "it opens at once with the last scan" (wait-for #(= "● Home 5G" (first (labels)))) (labels))
    (nested/key! v "down")
    (let [before (nested/ctl v '(let [l (:launcher @segel.main/ui-state)] (:label (get (:matches l) (:selected l)))))]
      (spit (str dir "/scanned") "")
      (check "networks a fresh scan finds join the open list" (wait-for #(some #{"Café Wi-Fi"} (labels))) (labels))
      (check "and the selection stays on its network"
             (= "DIRECT-0A-HP DeskJet" before
                (nested/ctl v '(let [l (:launcher @segel.main/ui-state)] (:label (get (:matches l) (:selected l)))))) before))
    (shot! "list")
    (nested/key! v "enter")
    (check "a new network asks for its password"
           (wait-for #(= "Password for DIRECT-0A-HP DeskJet" (:prompt (nested/launcher v)))) (nested/launcher v))
    (shot! "password-empty")
    (nested/type! v password)
    (shot! "password")
    (let [drawn (nested/ctl v '(pr-str (segel.ui/build-ui-tree @segel.main/ui-state [1600 1000])))]
      (check "what is drawn does not show the password" (and (str/includes? drawn "●●●") (not (str/includes? drawn "s3cret"))) drawn))
    (nested/key! v "enter")
    (check "nmcli reads the password from stdin via passwd-file"
           (wait-for #(and (fs/exists? (str dir "/stdin"))
                           (= (str "802-11-wireless-security.psk:" password "\n") (slurp (str dir "/stdin")))))
           (slurp (str dir "/out")))
    (check "and never as an argument" (not (str/includes? (slurp (str dir "/argv")) "s3cret")) (slurp (str dir "/argv")))
    (p/destroy-tree run))
  (finally (nested/stop! v)))
(println "screenshots:" shots)
(System/exit (if (zero? @failures) 0 1))
