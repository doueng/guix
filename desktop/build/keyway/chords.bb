#!/usr/bin/env bb
;; The keyboard's chords through `keyway sim` with remap.edn: each case's key
;; events, 10 ms apart, must come out as written (T259). The cases began as
;; kanata.kbd's chord tests.
;; Usage: bb desktop/build/keyway/chords.bb KEYWAY
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.edn :as edn]
         '[clojure.string :as str])

(def root (str (fs/parent (fs/parent (fs/parent (fs/parent (fs/absolutize *file*)))))))
(def remap (str root "/desktop/configs/keybindings/remap.edn"))
(def keyway (or (first *command-line-args*) "keyway"))

(defn emitted
  "Key events keyway emits for EVENTS, a space-separated list of sim events."
  [events]
  (let [file (str (fs/create-temp-file {:suffix ".sim"}))]
    (try
      (spit file events)
      (let [{:keys [exit out err]} @(p/process [keyway "sim" "-c" remap file] {:out :string :err :string})]
        (when-not (zero? exit) (throw (ex-info "keyway sim failed" {:events events :error err})))
        (->> (str/split-lines out) (keep #(second (re-matches #"out:(.*)" %))) (str/join " ")))
      (finally (fs/delete-if-exists file)))))

(defn spaced [input] (str (str/join " t:10 " (str/split input #" ")) " t:600"))

(def cases
  [["Cmd+Shift+M reaches Hyprland for agent voice" "d:lmet d:lsft d:m u:m u:lsft u:lmet"
    "↓LGui ↓LShift ↓M ↑M ↑LShift ↑LGui"]
   ["Terminal Cmd+Shift+M reaches Hyprland for agent voice" "ls:terminal d:lmet d:lsft d:m u:m u:lsft u:lmet"
    "↓LGui ↓LShift ↓M ↑M ↑LShift ↑LGui"]
   ["IntelliJ Cmd+Shift+M reaches Hyprland for agent voice" "ls:intellij d:lmet d:lsft d:m u:m u:lsft u:lmet"
    "↓LGui ↓LShift ↓M ↑M ↑LShift ↑LGui"]
   ["Cmd+C copies with Ctrl+Insert" "d:lmet d:c u:c u:lmet"
    "↓LGui ↑LGui ↓LCtrl ↓Insert ↑LCtrl ↑Insert ↓LGui ↑LGui"]
   ["Cmd+V pastes with Shift+Insert" "d:lmet d:v u:v u:lmet"
    "↓LGui ↑LGui ↓LShift ↓Insert ↑LShift ↑Insert ↓LGui ↑LGui"]
   ["Cmd+Caps+V reaches Hyprland as Super+Ctrl+V for clipboard history" "d:lmet d:caps d:v u:v u:caps u:lmet"
    "↓LGui ↓LCtrl ↓V ↑V ↑LCtrl ↑LGui"]
   ["Caps+Cmd+V reaches Hyprland as Super+Ctrl+V" "d:caps d:lmet d:v u:v u:lmet u:caps"
    "↓LCtrl ↓LGui ↓V ↑V ↑LGui ↑LCtrl"]
   ["Terminal Cmd+Caps+V reaches Hyprland too" "ls:terminal d:lmet d:caps d:v u:v u:caps u:lmet"
    "↓LGui ↓LCtrl ↓V ↑V ↑LCtrl ↑LGui"]
   ["Unmapped Cmd chords reach Hyprland as Super" "d:lmet d:b u:b u:lmet"
    "↓LGui ↓B ↑B ↑LGui"]
   ["Cmd+F reaches Hyprland as Super+F for window hints" "d:lmet d:f u:f u:lmet"
    "↓LGui ↓F ↑F ↑LGui"]
   ["Terminal Cmd+F also reaches Hyprland" "ls:terminal d:lmet d:f u:f u:lmet"
    "↓LGui ↓F ↑F ↑LGui"]
   ["Cmd+Shift+Z redoes with Ctrl+Y" "d:lmet d:lsft d:z u:z u:lsft u:lmet"
    "↓LGui ↓LShift ↑LGui ↑LShift ↓LCtrl ↓Y ↑LCtrl ↑Y ↓LGui ↓LShift ↑LShift ↑LGui"]
   ["Cmd+Shift+T keeps Shift" "d:lmet d:lsft d:t u:t u:lsft u:lmet"
    "↓LGui ↓LShift ↑LGui ↓LCtrl ↓T ↑LCtrl ↑T ↓LGui ↑LShift ↑LGui"]
   ["Cmd+Backspace deletes to the line start" "d:lmet d:bspc t:100 u:bspc u:lmet"
    "↓LGui ↑LGui ↓LShift ↓Home ↑LShift ↑Home ↓LGui ↑LGui ↓BSpace ↑BSpace ↓LGui ↑LGui"]
   ["Cmd+Shift+H selects left" "d:lmet d:lsft d:h u:h u:lsft u:lmet"
    "↓LGui ↓LShift ↑LGui ↓Left ↑Left ↓LGui ↑LShift ↑LGui"]
   ["Cmd+Shift+3 sends Print" "d:lmet d:lsft d:3 u:3 u:lsft u:lmet"
    "↓LGui ↓LShift ↑LGui ↑LShift ↓SysReq ↑SysReq ↓LGui ↓LShift ↑LShift ↑LGui"]
   ["Cmd+Shift+4 sends Shift+Print" "d:lmet d:lsft d:4 u:4 u:lsft u:lmet"
    "↓LGui ↓LShift ↑LGui ↓SysReq ↑SysReq ↓LGui ↑LShift ↑LGui"]
   ["Right Cmd+5 sends Ctrl+5" "d:rmet d:5 u:5 u:rmet"
    "↓RGui ↑RGui ↓LCtrl ↓Kb5 ↑LCtrl ↑Kb5 ↓RGui ↑RGui"]
   ["Caps tapped is Escape" "d:caps u:caps" "↓Escape ↑Escape"]
   ["Caps tapped for 150 ms is still Escape" "d:caps t:150 u:caps" "↓Escape ↑Escape"]
   ["Caps held alone becomes Ctrl" "d:caps t:600 u:caps" "↓LCtrl ↑LCtrl"]
   ["Caps held 300 ms for a click is Ctrl, not Escape" "d:caps t:300 u:caps" "↓LCtrl ↑LCtrl"]
   ["Shift held 300 ms for a click types no parenthesis" "d:lsft t:300 u:lsft" "↓LShift ↑LShift"]
   ["Caps+Alt+H is Ctrl+Alt+H" "d:caps d:lalt d:h u:h u:lalt u:caps"
    "↓LCtrl ↓LAlt ↓H ↑H ↑LAlt ↑LCtrl"]
   ["Caps+Alt+Shift+H is Ctrl+Alt+Shift+H" "d:caps d:lalt d:lsft d:h u:h u:lsft u:lalt u:caps"
    "↓LCtrl ↓LAlt ↓LShift ↓H ↑H ↑LShift ↑LAlt ↑LCtrl"]
   ["Alt+Space reaches the desktop leader" "d:lalt d:spc u:spc u:lalt"
    "↓LAlt ↓Space ↑Space ↑LAlt"]
   ["Alt+Backspace deletes a word" "d:lalt d:bspc u:bspc u:lalt"
    "↓LAlt ↑LAlt ↓LCtrl ↓BSpace ↑LCtrl ↑BSpace ↓LAlt ↑LAlt"]
   ["Alt+Right moves a word" "d:ralt d:right u:right u:ralt"
    "↓RAlt ↑RAlt ↓LCtrl ↓Right ↑LCtrl ↑Right ↓RAlt ↑RAlt"]
   ["Left Shift tapped types (" "d:lsft u:lsft" "↓LShift ↓Kb9 ↑LShift ↑Kb9"]
   ["Right Shift tapped types )" "d:rsft u:rsft" "↓LShift ↓Kb0 ↑LShift ↑Kb0"]
   ["Shift+A types A" "d:lsft d:a u:a u:lsft" "↓LShift ↓A ↑A ↑LShift"]
   ["Sleep mutes the microphone" "d:sleep u:sleep" "↓MediaMute ↑MediaMute"]
   ["IntelliJ Cmd+Shift+Z redoes with Ctrl+Shift+Z" "ls:intellij d:lmet d:lsft d:z u:z u:lsft u:lmet"
    "↓LGui ↓LShift ↑LGui ↓LCtrl ↓Z ↑LCtrl ↑Z ↓LGui ↑LShift ↑LGui"]
   ["IntelliJ Cmd+C still copies" "ls:intellij d:lmet d:c u:c u:lmet"
    "↓LGui ↑LGui ↓LCtrl ↓Insert ↑LCtrl ↑Insert ↓LGui ↑LGui"]
   ["IntelliJ keeps Caps as Escape" "ls:intellij d:caps u:caps" "↓Escape ↑Escape"]
   ["Terminal Cmd+Backspace deletes to the line start with Ctrl+U" "ls:terminal d:lmet d:bspc u:bspc u:lmet"
    "↓LGui ↑LGui ↓LCtrl ↓U ↑LCtrl ↑U ↓LGui ↑LGui"]
   ["Terminal Cmd+C still copies" "ls:terminal d:lmet d:c u:c u:lmet"
    "↓LGui ↑LGui ↓LCtrl ↓Insert ↑LCtrl ↑Insert ↓LGui ↑LGui"]
   ["Terminal Cmd+Z never suspends with Ctrl+Z" "ls:terminal d:lmet d:z u:z u:lmet" "↓LGui ↑LGui"]
   ["Terminal Cmd+Shift+Z sends nothing" "ls:terminal d:lmet d:lsft d:z u:z u:lsft u:lmet" "↓LGui ↓LShift ↑LShift ↑LGui"]
   ["Terminal Cmd+W sends nothing" "ls:terminal d:lmet d:w u:w u:lmet" "↓LGui ↑LGui"]
   ["Terminal Cmd+T sends nothing" "ls:terminal d:lmet d:t u:t u:lmet" "↓LGui ↑LGui"]
   ["Terminal Cmd+N still sends Ctrl+N for Pi and bbh" "ls:terminal d:lmet d:n u:n u:lmet"
    "↓LGui ↑LGui ↓LCtrl ↓N ↑LCtrl ↑N ↓LGui ↑LGui"]
   ["Cmd held from a terminal through Cmd+U into Chrome sends Ctrl+T" "ls:terminal d:lmet d:u u:u ls:base d:t u:t u:lmet"
    "↓LGui ↓U ↑U ↑LGui ↓LCtrl ↓T ↑LCtrl ↑T ↓LGui ↑LGui"]
   ["Cmd held from Chrome into a terminal sends nothing for Cmd+T" "d:lmet d:u u:u ls:terminal d:t u:t u:lmet"
    "↓LGui ↓U ↑U ↑LGui"]
   ["Cmd+Z outside terminals still undoes" "d:lmet d:z u:z u:lmet"
    "↓LGui ↑LGui ↓LCtrl ↓Z ↑LCtrl ↑Z ↓LGui ↑LGui"]])

;; The Cmd chords Hyprland binds as Super (T259): each must reach it as Super
;; held around the key, from both remappers, in every app layer. Cmd+Space is
;; the launcher, Cmd+Return, E, D and G the terminal's tabs, Cmd+B and Y Rex.
(def cmd-chords
  (for [layer ["base" "terminal" "intellij"]
        [meta gui] [["lmet" "LGui"] ["rmet" "RGui"]]
        [k out] [["spc" "Space"] ["e" "E"] ["ret" "Enter"] ["d" "D"] ["g" "G"] ["b" "B"] ["y" "Y"]]]
    {:label (str "Cmd chord " layer " " meta "+" k)
     :events (str "ls:" layer " t:10 d:" meta " t:10 d:" k " t:10 u:" k " t:10 u:" meta " t:600")
     :expect [(str "↓" gui) (str "↓" out) (str "↑" out) (str "↑" gui)]}))

(def app-layers (map name (vals (:apps (edn/read-string (slurp remap))))))

(def failures
  (concat
   (for [[label input expected] cases
         :let [actual (try (emitted (spaced input)) (catch clojure.lang.ExceptionInfo e (str/trim (str (:error (ex-data e))))))]
         :when (not= expected actual)]
     (str label "\n  expected " expected "\n  actual   " actual))
   (for [{:keys [label events expect]} cmd-chords
         :let [actual (try (emitted events) (catch clojure.lang.ExceptionInfo e (str/trim (str (:error (ex-data e))))))]
         :when (not= (str/join " " expect) actual)]
     (str label "\n  expected " (str/join " " expect) "\n  actual   " actual))))

(if (seq failures)
  (do (run! println failures) (System/exit 1))
  (println (count cases) "chord cases and" (count cmd-chords) "Cmd chords passed in" (count app-layers) "app layers"))
