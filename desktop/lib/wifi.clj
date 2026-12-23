(ns wifi
  "What nmcli prints and the palette shows, as data; desktop/bin/wifi does the I/O."
  (:require [clojure.string :as str]))

(defn key-mgmt
  "Key management for a new password-protected connection from nmcli's SECURITY column."
  [security]
  (let [s (str security)]
    (if (and (str/includes? s "WPA3") (not (re-find #"WPA[12]" s)))
      :sae
      :wpa-psk)))

(defn parse-scan
  "Access points from `nmcli -t -e no -f IN-USE,SIGNAL,SECURITY,SSID device wifi list`.
  Unescaped with the SSID last, an SSID may hold any character but a newline."
  [out]
  (for [line (str/split-lines out)
        :let [[in-use signal security ssid] (str/split line #":" 4)]
        :when (not (str/blank? ssid))]
    {:ssid ssid :active? (= "*" in-use) :signal (or (parse-long signal) 0)
     :key-mgmt (key-mgmt security)
     :security (cond (str/includes? security "802.1X") :enterprise
                     ;; OWE encrypts an open network without a password.
                     (every? #(str/starts-with? % "OWE") (re-seq #"\S+" security)) :open
                     :else :password)}))

(defn parse-saved
  "SSID to the UUID of its last used connection, from
  `nmcli -t -e no -f connection.uuid,connection.timestamp,802-11-wireless.ssid connection show UUID...`."
  [out]
  (->> (str/split out #"\n\n")
       (map (fn [block] (into {} (for [line (str/split-lines block) :when (str/includes? line ":")] (str/split line #":" 2)))))
       (filter #(get % "802-11-wireless.ssid"))
       (sort-by #(or (parse-long (get % "connection.timestamp" "")) 0))
       (into {} (map (juxt #(get % "802-11-wireless.ssid") #(get % "connection.uuid"))))))

(defn networks
  "One network per SSID, by its connected or else strongest access point: the
  connected one first, then those with a saved password, each by signal."
  [aps saved]
  (->> (vals (group-by :ssid aps))
       (map (fn [same] (first (sort-by (juxt (comp not :active?) (comp - :signal)) same))))
       (map #(assoc % :saved? (contains? saved (:ssid %))))
       (sort-by (juxt (comp not :active?) (comp not :saved?) (comp - :signal) :ssid))))

(defn needs-password? [{:keys [security saved?]}]
  (and (= :password security) (not saved?)))

(defn rows
  "The palette's rows for a snapshot {:radio? :networks}; :value says what picking one does."
  [{:keys [radio? networks]}]
  (if-not radio?
    [{:label "Turn Wi-Fi on" :value [:radio "on"]}]
    (let [current (:ssid (first (filter :active? networks)))]
      (concat
       (for [{:keys [ssid active? saved? security signal]} networks]
         {:label (str (when active? "● ") ssid)
          :keys (cond active? "connected"
                      saved? "saved"
                      (= :open security) "open"
                      (= :enterprise security) "enterprise"
                      :else "password")
          :source (str signal " %")
          :value [(if active? :check :join) ssid]})
       (when current
         [{:label "Open the login page" :keys "captive portal" :source "" :value [:login]}
          {:label (str "Disconnect from " current) :value [:disconnect]}])
       [{:label "Turn Wi-Fi off" :value [:radio "off"]}]))))

(def portal-statuses #{200 301 302 303 307 308})

(defn verdict
  "What the connectivity check's HTTP status says: 204 is :online, explicit
  captive-portal responses (200/301/302/303/307/308) are :portal, and
  nil/0/5xx/other errors are :no-answer."
  [status]
  (cond (= 204 status) :online
        (portal-statuses status) :portal
        :else :no-answer))

(defn connected-state?
  "Matches nmcli device STATE for both 'connected' and 'connected (externally)'."
  [state]
  (str/starts-with? (str state) "connected"))

(defn parse-added-uuid
  "Extracts the UUID from `nmcli connection add` stdout, or nil."
  [out]
  (second (re-find #"\(([0-9a-fA-F-]+)\)\s+successfully added" (str out))))

(defn failure
  "Why nmcli's connect failed: its error, and whether another password may help."
  [err]
  (let [line (or (last (remove str/blank? (str/split-lines (str err)))) "nmcli gave no reason")]
    {:password? (boolean (re-find #"(?i)secrets were required|\bpsk\b|wep-key|passwords or encryption keys" (str err)))
     :text (str/replace line #"^Error: " "")}))
