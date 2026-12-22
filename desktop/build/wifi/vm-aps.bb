#!/usr/bin/env snabb
;; Runs as root in the VM before iwd: moves three of the simulated radios into
;; network namespaces of their own, each an access point with DHCP, DNS and a
;; web server that answers for every name, as a home, a café and a dead uplink do.
(require '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.string :as str])

(def self (str (fs/real-path *file*)))

(def networks
  {"home" {:phy 1 :ssid "Ho:me \\ \"1\" å" :password "correct horse:1"}
   "cafe" {:phy 2 :ssid "Café Wi-Fi"}
   "dead" {:phy 3 :ssid "Dead uplink" :password "nothing here"}})

(defn sh! [& args] (apply p/shell {:out *err*} args))
(defn hex [s] (apply str (map #(format "%02x" (bit-and 0xff %)) (.getBytes ^String s "UTF-8"))))
(defn in-ns [n & args] (concat ["ip" "netns" "exec" n] args))

(defn hostapd! [n]
  (apply sh! (in-ns n "hostapd" "-B" "-P" (str "/tmp/" n "-ap.pid") (str "/tmp/" n ".conf"))))

(defn change-password! [n]
  (let [conf (str "/tmp/" n ".conf")]
    (spit conf (str/replace (slurp conf) #"(?m)^wpa_passphrase=.*$" "wpa_passphrase=changed since"))
    (sh! "kill" (str/trim (slurp (str "/tmp/" n "-ap.pid"))))
    (while (fs/exists? (str "/tmp/" n "-ap.pid")) (Thread/sleep 100)) ; test-hygiene: ok, hostapd removes its pid file when it has exited
    (hostapd! n)))

(defn answer
  "What the web server of network N says to a GET of PATH: a portal's own
  pages, a real internet's 204, or a redirect to the portal."
  [n addr path signed-in?]
  (cond (= "/login" path) ["200 OK" {} "CAFE LOGIN PAGE"]
        (= "/accept" path) ["200 OK" {} "WELCOME"]
        (= "/change-password" path) ["200 OK" {} "CHANGING"]
        (or (= n "home") signed-in?) ["204 No Content" {} ""]
        :else ["302 Found" {"Location" (str "http://" addr "/login")} ""]))

(defn serve [n addr]
  (let [server (java.net.ServerSocket. 80 50 (java.net.InetAddress/getByName addr))]
    (loop [signed-in? false]
      (let [path (atom nil)]
        (try
          (with-open [s (.accept server)]
            (let [in (java.io.BufferedReader. (java.io.InputStreamReader. (.getInputStream s)))]
              (reset! path (second (str/split (str (.readLine in)) #" ")))
              (while (seq (.readLine in)))
              (let [[status headers body] (answer n addr @path signed-in?)]
                (.write (.getOutputStream s)
                        (.getBytes (str "HTTP/1.1 " status "\r\nConnection: close\r\nContent-Length: " (count body) "\r\n"
                                        (apply str (for [[k v] headers] (str k ": " v "\r\n"))) "\r\n" body))))))
          (catch Exception e (println (ex-message e))))
        (when (= "/change-password" @path) (change-password! n))
        (recur (or signed-in? (= "/accept" @path)))))))

(defn start! [n {:keys [phy ssid password]}]
  (let [dev (str "wlan" phy) net (str "10." phy ".0") addr (str net ".1") conf (str "/tmp/" n ".conf")]
    (sh! "ip" "netns" "add" n)
    (sh! "iw" "phy" (str "phy" phy) "set" "netns" "name" n)
    (apply sh! (in-ns n "ip" "link" "set" "lo" "up"))
    (apply sh! (in-ns n "ip" "addr" "add" (str addr "/24") "dev" dev))
    (spit conf (str "interface=" dev "\ndriver=nl80211\nhw_mode=g\nchannel=" (* phy 3) "\nssid2=" (hex ssid) "\nutf8_ssid=1\n"
                    (when password (str "wpa=2\nwpa_key_mgmt=WPA-PSK\nrsn_pairwise=CCMP\nwpa_passphrase=" password "\n"))))
    (hostapd! n)
    ;; Turning Wi-Fi off blocks every simulated radio, these too; hostapd
    ;; carries on once its interface is up again.
    (apply sh! (in-ns n "setsid" "-f" "sh" "-c" (str "exec >/dev/null 2>&1; while sleep 1; do ip link set " dev " up; done")))
    (apply sh! (concat (in-ns n "dnsmasq" "--conf-file=/dev/null" (str "--interface=" dev) "--bind-interfaces"
                              (str "--pid-file=/tmp/" n ".pid") "--no-resolv" "--no-hosts" "--user=root"
                              (str "--dhcp-leasefile=/tmp/" n ".leases")
                              (str "--dhcp-range=" net ".50," net ".90,1h"))
                       (when (not= n "dead") [(str "--address=/#/" addr)])))
    (when (not= n "dead")
      (apply p/process {:out :write :out-file (fs/file (str "/tmp/" n "-http.log")) :err :out}
             (concat ["setsid" "-f"] (in-ns n "snabb" self "serve" n addr))))))

(defn shared-connection!
  "Save a network for every user, as nmtui does: only an admin may change it."
  [{:keys [ssid password]}]
  (let [f "/etc/NetworkManager/system-connections/shared.nmconnection"]
    (fs/create-dirs (fs/parent f))
    (spit f (str "[connection]\nid=shared\ntype=wifi\nautoconnect=false\n[wifi]\nssid=" ssid
                 "\n[wifi-security]\nkey-mgmt=wpa-psk\npsk=" password "\n[ipv4]\nmethod=auto\n"))
    (fs/set-posix-file-permissions f "rw-------")))

(case (first *command-line-args*)
  "serve" (serve (second *command-line-args*) (last *command-line-args*))
  (do (shared-connection! (networks "dead"))
      (sh! "env" "LINUX_MODULE_DIRECTORY=/run/booted-system/kernel/lib/modules" "modprobe" "mac80211_hwsim" "radios=4")
      (doseq [[n network] (sort networks)] (start! n network))
      ;; The console log is all that is left of the VM when a check fails.
      (sh! "sh" "-c" "setsid -f tail -q -n +1 -F /var/log/messages /tmp/vm-client.bb.log > /dev/ttyAMA0 2>&1")
      (System/exit 0)))
