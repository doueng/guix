(ns spejare.keys
  "Text and chords as segel's agent seat takes them: [mods keycode] pairs,
  evdev keycodes on a US layout."
  (:require [clojure.string :as str]))

(def ^:private mod-bits {"shift" 1 "ctrl" 2 "alt" 4 "super" 8})

(def ^:private rows
  "First keycode, then what the keys from there on give plain and shifted."
  [[2 "1234567890-=" "!@#$%^&*()_+"]
   [16 "qwertyuiop[]" "QWERTYUIOP{}"]
   [30 "asdfghjkl;'`" "ASDFGHJKL:\"~"]
   [43 "\\zxcvbnm,./" "|ZXCVBNM<>?"]
   [57 " " ""]])

(def ^:private chars
  (into {} (for [[start plain shifted] rows
                 [mods row] [[0 plain] [1 shifted]]
                 [i c] (map-indexed vector row)]
             [c [mods (+ start i)]])))

(def ^:private named
  {"enter" 28 "return" 28 "ret" 28 "tab" 15 "esc" 1 "escape" 1 "space" 57 "backspace" 14 "delete" 111
   "up" 103 "down" 108 "left" 105 "right" 106 "home" 102 "end" 107 "pageup" 104 "pagedown" 109
   "f1" 59 "f2" 60 "f3" 61 "f4" 62 "f5" 63 "f6" 64 "f7" 65 "f8" 66 "f9" 67 "f10" 68 "f11" 87 "f12" 88})

(defn text
  "The keys that type S, or nil when S has a character no key here gives."
  [s]
  (let [ks (map chars s)]
    (when (every? some? ks) (vec ks))))

(defn chord
  "The key a chord such as ctrl+shift+t presses, or nil."
  [s]
  (let [parts (str/split (str/lower-case s) #"\s*\+\s*")
        mods (map #(mod-bits (get {"control" "ctrl"} % %)) (butlast parts))
        [k-mods code] (or (some->> (last parts) named (vector 0))
                          (when (= 1 (count (last parts))) (chars (first (last parts)))))]
    (when (and code (every? some? mods))
      [(apply bit-or k-mods 0 mods) code])))

(defn enter?
  "Whether KEY is Enter, or the control characters a terminal reads as it."
  [[mods code]]
  (or (= 28 code)
      (and (bit-test mods 1) (contains? #{36 50} code))))
