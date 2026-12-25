#!/usr/bin/env snabb
(ns bluetooth-test
  "What bluetoothctl says of a set of devices reads back as those devices, and the
  popup shows each once, in order, whatever order BlueZ gave. The model is the
  generated set; `printed-*` below writes it as BlueZ 5.79's client/main.c does.

  PBT_SEED replays a failure, PBT_TRIALS=4000 is the soak."
  (:require [babashka.classpath :as classpath]
            [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is run-tests]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

(classpath/add-classpath (str (fs/path (fs/parent (fs/real-path *file*)) "../../lib")))
(require '[bluetooth])

(def ^:private seed (or (some-> (System/getenv "PBT_SEED") parse-long) (System/currentTimeMillis)))
(def ^:private trials (or (some-> (System/getenv "PBT_TRIALS") parse-long) 200))

(defn- check
  "Run PROP; each label of REACH must come up in some case, by LABELS of the case."
  [name g labels reach holds?]
  (let [seen (atom #{})
        r (tc/quick-check trials (prop/for-all [c g] (swap! seen into (labels c)) (holds? c)) :seed seed)]
    (is (:pass? r) (str name " PBT_SEED=" seed " " (pr-str (:shrunk r) (:result r))))
    (is (empty? (remove @seen reach)) (str name " PBT_SEED=" seed " never reached " (vec (remove @seen reach))))))

(defn- dashed [mac] (str/replace mac ":" "-"))

;; Few enough that two devices often share a name; several look like the output around them.
(def ^:private names
  ["AirPods" "airpods" "Douglas’s AirPods Pro" "Box: Paired: yes" "Connected: yes" "Device" "(80)" " x " "鍵盤" "Z"])

(defn- gen-device [weights]
  (gen/let [name (gen/frequency [[4 (gen/elements names)] [1 (gen/fmap #(str "n" %) gen/string-alphanumeric)] [2 (gen/return nil)]])
            [connected? paired? trusted?] (apply gen/tuple (for [w weights] (gen/frequency [[w (gen/return true)] [(- 10 w) (gen/return false)]])))
            battery (gen/frequency [[1 (gen/return nil)] [2 (gen/elements [0 1 9 10 99 100])]])
            icon (gen/elements [nil "audio-headphones" "input-keyboard" "unheard-of"])
            class (gen/elements [nil 0 2360344 16777215])]
    {:name name :connected? connected? :paired? paired? :trusted? trusted? :battery battery :icon icon :class class}))

(def ^:private gen-devices
  (gen/let [weights (gen/vector (gen/choose 0 10) 3)
            n (gen/frequency [[1 (gen/return 0)] [4 (gen/choose 1 6)] [1 (gen/choose 7 60)]])
            macs (gen/vector-distinct (gen/choose 0 0xffffff) {:num-elements n :max-tries 100})
            devices (gen/vector (gen-device weights) n)]
    (mapv (fn [i d]
            (let [mac (str "A0:B1:C2:" (str/join ":" (map #(apply str %) (partition 2 (format "%06X" i)))))]
              (assoc d :mac mac :name (or (:name d) (dashed mac)))))
          macs devices)))

(defn- yes-no [b] (if b "yes" "no"))

(defn- printed-devices [devices noise?]
  (str (when noise? "[\u0001\u001b[0;93m\u0002CHG\u0001\u001b[0m\u0002] Device A0:B1:C2:00:00:00 RSSI: 0xffffffc4 (-60)\n")
       (str/join (for [{:keys [mac name]} devices] (str "Device " mac " " name "\n")))))

(defn- printed-info [{:keys [mac name connected? paired? trusted? battery icon class]}]
  (str "Device " mac " (public)\n"
       (when (not= name (dashed mac)) (str "\tName: " name "\n"))
       "\tAlias: " name "\n"
       (when class (format "\tClass: 0x%08x (%d)\n" class class))
       (when icon (str "\tIcon: " icon "\n"))
       "\tPaired: " (yes-no paired?) "\n\tBonded: " (yes-no paired?) "\n\tTrusted: " (yes-no trusted?)
       "\n\tBlocked: no\n\tConnected: " (yes-no connected?)
       "\n\tLegacyPairing: no\n\tUUID: Audio Sink                (0000110b-0000-1000-8000-00805f9b34fb)\n"
       (when battery (format "\tBattery Percentage: 0x%02x (%d)\n" battery battery))))

(defn- labels [{:keys [devices noise?]}]
  (cond-> (set (mapcat (fn [{:keys [connected? paired? trusted? battery name mac]}]
                         [(when connected? :connected) (when (and paired? (not connected?)) :paired)
                          (when (and trusted? (not paired?)) :only-trusted) (when-not (or connected? paired? trusted?) :new)
                          (when battery :battery) (when (= name (dashed mac)) :nameless)])
                       devices))
    (empty? devices) (conj :none)
    noise? (conj :noise)
    (and (seq devices) (not (apply distinct? (map :name devices)))) (conj :same-name)))

(deftest printed-devices-read-back
  (check "round trip" (gen/hash-map :devices gen-devices :noise? gen/boolean) labels
         [:connected :paired :only-trusted :new :battery :nameless :none :noise :same-name]
         (fn [{:keys [devices noise?]}]
           (let [listed (bluetooth/parse-devices (printed-devices devices noise?))]
             (and (= (map #(select-keys % [:mac :name]) devices) listed)
                  ;; The name can arrive between the two commands, so info alone must give it.
                  (= devices (map #(bluetooth/parse-info {:mac (:mac %1) :name "before"} (printed-info %2)) listed devices)))))))

(deftest controller-reads-back
  (doseq [powered? [true false] discovering? [true false]]
    (is (= {:powered? powered? :discovering? discovering?}
           (bluetooth/parse-controller
            (str "Controller 18:3E:EF:00:00:00 (public)\n\tAlias: BlueZ\n\tPowered: " (yes-no powered?)
                 "\n\tPowerState: " (if powered? "on" "off") "\n\tDiscoverable: no\n\tDiscovering: " (yes-no discovering?) "\n")))))
  (is (= {:powered? false :discovering? false} (bluetooth/parse-controller "No default controller available\n"))))

(deftest rows-show-each-device-once-in-order
  (check "rows" (gen/let [devices gen-devices, order (gen/vector gen/nat (count devices))]
                  {:devices devices :shuffled (map second (sort-by first (map vector order devices)))})
         labels [:connected :paired :only-trusted :new :nameless :none :same-name]
         (fn [{:keys [devices shuffled]}]
           (let [rows (bluetooth/rows {:powered? true :devices devices})
                 by-mac (into {} (map (juxt :mac identity)) devices)
                 of (fn [action] (for [{[a mac] :value} rows :when (= action a)] mac))
                 shown (map by-mac (of :device))
                 group #(cond (:connected? %) 0 (or (:paired? %) (:trusted? %)) 1 :else 2)]
             (and (= rows (bluetooth/rows {:powered? true :devices shuffled}))
                  (= (count devices) (count shown)) (= (set devices) (set shown))
                  (or (empty? shown) (apply <= (map group shown)))
                  (every? (fn [same] (or (empty? same) (apply <= (map #(if (= (:name %) (dashed (:mac %))) 1 0) same))))
                          (partition-by group shown))
                  (= (map #(str/starts-with? (:label %) "● ") (take (count devices) rows)) (map :connected? shown))
                  (every? (fn [[row {:keys [battery]}]]
                            (if battery (= (str battery " %") (:source row)) (not (str/includes? (:source row) "%"))))
                          (map vector rows shown))
                  ;; More is cut off in the palette's last column.
                  (every? #(<= (count (:source % "")) 9) rows)
                  (= (sort (of :remove)) (sort (map :mac (filter #(or (:paired? %) (:trusted? %)) devices))))
                  (= [:power "off"] (:value (last rows)))
                  (apply distinct? (map :value rows))
                  (= [[:power "on"]] (map :value (bluetooth/rows {:powered? false :devices devices}))))))))

(deftest a-device-answers-to-its-address-and-name
  (check "find" gen-devices #(labels {:devices %}) [:same-name :nameless]
         (fn [devices]
           (every? (fn [{:keys [mac name] :as d}]
                     (and (= d (bluetooth/find-device devices (str/lower-case mac)))
                          (= (str/lower-case name) (str/lower-case (:name (bluetooth/find-device devices (str/upper-case name)))))))
                   devices))))

(deftest picking-a-device-does-what-its-state-needs
  (doseq [[connected? paired? trusted? action]
          [[true true true :disconnect] [true false false :disconnect] [false true true :connect]
           [false true false :connect] [false false true :connect] [false false false :pair]]]
    (is (= action (bluetooth/action {:connected? connected? :paired? paired? :trusted? trusted?})))))

(deftest failures-read-as-sentences
  (doseq [[out text]
          [["Attempting to connect to A0\nFailed to connect: org.bluez.Error.Failed br-connection-page-timeout\n"
            "It did not answer. Check that it is on and in range."]
           ["Failed to connect: org.bluez.Error.Failed br-connection-key-missing\n"
            "It no longer knows this computer. Forget it and pair again."]
           ["Failed to connect: org.bluez.Error.NotReady br-connection-adapter-not-powered\n" "Bluetooth is off."]
           ["Failed to pair: org.bluez.Error.AuthenticationFailed\n[\u001b[0;93mCHG\u001b[0m] Device A0 Connected: no\n"
            "Pairing was refused. Put it in pairing mode and try again."]
           ["Device A0:B1:C2:00:00:00 not available\n" "It is no longer in range. Put it in pairing mode and try again."]
           ["No default controller available\n" "No Bluetooth adapter was found."]
           ["Failed to set power: org.bluez.Error.Blocked\n" "Bluetooth is blocked (rfkill)."]
           ["Failed to remove device: org.bluez.Error.DoesNotExist\n" "Failed to remove device: DoesNotExist"]
           ["" "The Bluetooth service did not answer."]
           [nil "The Bluetooth service did not answer."]]]
    (is (= text (bluetooth/failure out)))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (pos? (+ fail error)) 1 0)))
