(ns brygga.keys-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [brygga.keys :as k]))

(defn- keys-of [s] (mapv second (first (k/read-input s))))

(deftest chords-round-trip
  (doseq [c ["ctrl+b" "alt+x" "shift+n" "%" "enter" "ctrl+shift+u" "super+y" "?" "+" "ctrl++"]]
    (is (= c (k/chord (k/parse c)))))
  (is (= {:key "=" :ctrl true :shift true} (k/parse "ctrl++")) "ctrl++ preserves :ctrl")
  (is (= {:key "a" :shift true :text "A"} (k/parse "A")) "uppercase A preserves :shift"))

(deftest kitty-keys-read-as-rex-names
  (is (= ["ctrl+b" "%" "shift+u" "alt+x" "enter" "escape" "a"]
         (map k/chord (keys-of "\u001b[98;5u\u001b[37;;37u\u001b[117;2;85u\u001b[120;3u\u001b[13u\u001b[27u\u001b[97;;97u"))))
  (is (= "A" (:text (first (keys-of "\u001b[97;2;65u")))) "the terminal's text wins")
  (is (= ["up" "ctrl+left" "pagedown" "f5"] (map k/chord (keys-of "\u001b[A\u001b[1;5D\u001b[6~\u001b[15~"))))
  (is (empty? (keys-of "\u001b[57441;2u")) "a lone modifier is ignored")
  (is (= ["shift+o" "shift+l"] (map k/chord (keys-of "\u001b[79;;79u\u001b[108;2;76u")))
      "an uppercase key code, as wtype sends it, is the letter with shift"))

(deftest plain-bytes-read-too
  (is (= ["ctrl+b" "%" "enter" "alt+x" "backspace" "A"] (map #(if (= "a" (:key %)) (:text %) (k/chord %)) (keys-of "\u0002%\r\u001bx\u007fA")))))

(deftest mouse-paste-and-focus
  (let [[evs more] (k/read-input "\u001b[<0;10;5M\u001b[200~hi\nthere\u001b[201~\u001b[I\u001b[")]
    (is (= [[:mouse {:button 0 :x 9 :y 4 :kind :press}] [:paste "hi\nthere"] [:focus true]] evs))
    (is (= "\u001b[" more) "an unfinished sequence waits for the next read"))
  (doseq [bad ["\u001b[<0;1M" "\u001b[<;;M" "\u001b[<0;1;1A" "\u001b[97;1;:u" "\u001b[97;1;99999999u"]]
    (let [[evs more] (k/read-input bad)]
      (is (vector? evs) (str "malformed CSI does not throw: " (pr-str bad)))
      (is (= "" more)))))

(deftest client-key-names-the-physical-key
  (is (= {:key "digit_5" :mods "shift" :text "%" :consumed_mods "shift"}
         (select-keys (k/to-rex (k/parse "%")) [:key :mods :text :consumed_mods])))
  (is (= {:key "key_b" :mods "ctrl" :text ""} (select-keys (k/to-rex (k/parse "ctrl+b")) [:key :mods :text]))))

(def ^:private gen-key-map
  (gen/let [key (gen/elements (concat (map str (seq "abcdefghijklmnopqrstuvwxyz0123456789-=[]\\;',./`"))
                                      ["enter" "tab" "backspace" "escape" "space" "up" "down" "left" "right" "f5"]))
            ctrl gen/boolean alt gen/boolean shift gen/boolean super gen/boolean]
    (cond-> {:key key}
      ctrl (assoc :ctrl true)
      alt (assoc :alt true)
      shift (assoc :shift true)
      super (assoc :super true))))

(deftest property-chord-parse-round-trips
  (let [seen (atom #{})
        r (tc/quick-check 300
                          (prop/for-all [km gen-key-map]
                            (let [ch (k/chord km)
                                  parsed (k/parse ch)]
                              (when (str/ends-with? ch "+") (swap! seen conj :plus))
                              (when (and (:ctrl km) (:shift km)) (swap! seen conj :ctrl-shift))
                              (when (not (or (:ctrl km) (:alt km) (:super km))) (swap! seen conj :plain))
                              (and (= ch (k/chord parsed))
                                   (= km (dissoc parsed :text))))))]
    (is (:pass? r) (pr-str (select-keys r [:seed :shrunk])))
    (is (= #{:plus :ctrl-shift :plain} @seen))))

(deftest property-read-input-never-throws-on-arbitrary-or-malformed-csi
  (let [gen-frag (gen/one-of
                  [(gen/fmap str/join (gen/vector (gen/elements (seq "abcABC123+-?!\r\n\t \u007f\u0001\u001b[<;:]~uMOAI0123456789")) 0 30))
                   (gen/elements ["\u001b[<0;1;1M" "\u001b[<;;M" "\u001b[<0;1M" "\u001b[97;1;:u"
                                  "\u001b[97;1;99999999u" "\u001b[200~hello\u001b[201~" "\u001b[1;5D" "\u001bOA"])])
        r (tc/quick-check 300
                          (prop/for-all [s (gen/fmap str/join (gen/vector gen-frag 0 6))]
                            (let [[evs tail] (k/read-input s)]
                              (and (vector? evs) (string? tail)))))]
    (is (:pass? r) (pr-str (select-keys r [:seed :shrunk])))))
