(ns bluetooth
  "What bluetoothctl prints and the palette shows, as data; desktop/bin/bluetooth does the I/O."
  (:require [clojure.string :as str]))

(defn- plain
  "OUT without colours: bluetoothctl writes them to a pipe too."
  [out]
  (str/replace (str out) #"\x1b\[[0-9;]*m|[\x01\x02\r]" ""))

(defn- fields
  "The `Key: value` lines of show or info; the first of a repeated key counts."
  [out]
  (reduce (fn [m line]
            (let [[_ k v] (re-matches #"\s*([^:]+): (.*)" line)]
              (if (or (nil? k) (contains? m k)) m (assoc m k v))))
          {} (str/split-lines (plain out))))

(defn- yes? [v] (= "yes" v))

(defn parse-controller
  "The default adapter from `bluetoothctl show`."
  [out]
  (let [m (fields out)]
    {:powered? (yes? (get m "Powered")) :discovering? (yes? (get m "Discovering"))}))

(defn parse-devices
  "{:mac :name} of each device in `bluetoothctl devices`."
  [out]
  (for [line (str/split-lines (plain out))
        :let [[_ mac name] (re-matches #"Device ([0-9A-Fa-f:]{17})(?: (.*))?" line)]
        :when mac]
    {:mac mac :name (if (str/blank? name) mac name)}))

(defn parse-info
  "DEVICE with what `bluetoothctl info` says of it. The alias is the name: BlueZ
  makes it the device's own unless the user set another."
  [device out]
  (let [m (fields out)
        number #(some->> (get m %) (re-find #"\((\d+)\)") second parse-long)]
    (assoc device
           :name (or (first (remove str/blank? [(get m "Alias") (get m "Name")])) (:name device))
           :connected? (yes? (get m "Connected"))
           :paired? (yes? (get m "Paired"))
           :trusted? (yes? (get m "Trusted"))
           :battery (number "Battery Percentage")
           :icon (get m "Icon")
           :class (number "Class"))))

(defn known?
  "Whether BlueZ keeps the device after a scan. One that needs no pairing is only trusted."
  [{:keys [paired? trusted?]}]
  (boolean (or paired? trusted?)))

(defn- nameless?
  "BlueZ calls a device that gave no name by its address, with dashes."
  [{:keys [mac name]}]
  (= (str/upper-case mac) (str/replace (str/upper-case name) "-" ":")))

(defn sort-devices
  "Connected ones first, then those BlueZ knows, then the rest, each by name.
  A scan finds many nameless ones, so within each group they go last."
  [devices]
  (sort-by (fn [d] [(cond (:connected? d) 0 (known? d) 1 :else 2)
                    (if (nameless? d) 1 0)
                    (str/lower-case (:name d)) (:mac d)])
           devices))

(defn action
  "What picking DEVICE does."
  [device]
  (cond (:connected? device) :disconnect
        (known? device) :connect
        :else :pair))

(defn find-device
  "The device of DEVICES that S names, by address or by name in any case."
  [devices s]
  (let [same? #(= (str/lower-case (str s)) (str/lower-case %))]
    (or (first (filter (comp same? :mac) devices))
        (first (filter (comp same? :name) (sort-devices devices))))))

(def ^:private kinds
  "Short words: the palette's last column cuts off after 9 characters."
  {"audio-card" "speaker" "audio-headphones" "headset" "audio-headset" "headset"
   "input-gaming" "gamepad" "input-keyboard" "keyboard" "input-mouse" "mouse"
   "input-tablet" "tablet" "computer" "computer" "phone" "phone"})

(defn rows
  "The palette's rows for a snapshot {:powered? :devices}. A device's :value stays
  the same when it connects, so a refresh keeps the selection on it."
  [{:keys [powered? devices]}]
  (if-not powered?
    [{:label "Turn Bluetooth on" :value [:power "on"]}]
    (let [devices (sort-devices devices)]
      (concat
       (for [{:keys [mac name connected? paired? battery icon] :as d} devices]
         {:label (str (when connected? "● ") name)
          :keys (cond connected? "connected"
                      paired? "paired"
                      (known? d) "trusted"
                      :else "new")
          :source (if battery (str battery " %") (kinds icon ""))
          :value [:device mac]})
       (for [{:keys [mac name] :as d} devices :when (known? d)]
         {:label (str "Forget " name) :keys "unpair" :source (subs mac 9) :value [:remove mac]})
       [{:label "Turn Bluetooth off" :value [:power "off"]}]))))

(def ^:private reasons
  [[#"No default controller" "No Bluetooth adapter was found."]
   [#"not available" "It is no longer in range. Put it in pairing mode and try again."]
   [#"key-missing" "It no longer knows this computer. Forget it and pair again."]
   [#"page-timeout|ConnectionAttemptFailed|host-down|connection-abort-by-remote"
    "It did not answer. Check that it is on and in range."]
   [#"profile-unavailable" "It offers nothing this computer can use."]
   [#"Error\.Blocked|rfkill" "Bluetooth is blocked (rfkill)."]
   [#"NotReady|not-powered" "Bluetooth is off."]
   [#"InProgress|[Bb]usy" "It is busy. Try again in a moment."]
   [#"Authentication(Failed|Rejected|Canceled|Timeout)"
    "Pairing was refused. Put it in pairing mode and try again."]
   [#"NotConnected" "It is not connected."]])

(defn failure
  "Why a bluetoothctl command failed, from what it printed, for a notification."
  [out]
  (let [lines (remove str/blank? (map str/trim (str/split-lines (plain out))))
        line (last (filter #(re-find #"^Failed|not available|^No default controller|^Invalid" %) lines))]
    (cond
      (nil? line) "The Bluetooth service did not answer."
      :else (or (some (fn [[re text]] (when (re-find re line) text)) reasons)
                (str/replace line #"org\.bluez\.Error\." "")))))
