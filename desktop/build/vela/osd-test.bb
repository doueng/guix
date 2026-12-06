#!/usr/bin/env bb
;; Does vela's volume OSD show the level wpctl reports after each key press?
;; (T340: vela.default showed fixed numbers.) Runs a private PipeWire and
;; WirePlumber in a temp runtime dir with one null sink and no device monitors,
;; so nothing reaches the live session's audio, then boots headless vela with
;; desktop/configs/vela/init.clj and presses the volume keys' actions. After
;; each press the OSD's percent and mute state must equal `wpctl get-volume
;; @DEFAULT_AUDIO_SINK@` and the expected level, clamped to 0-100%.
;;
;; Usage: bb desktop/build/vela/osd-test.bb  (VELA_BIN, default vela on PATH;
;; VELA_INIT, default this repo's init.clj)
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.edn :as edn]
         '[clojure.string :as str])

(def repo (str (fs/parent (fs/parent (fs/parent (fs/parent (fs/absolutize *file*)))))))
(def init-clj (or (System/getenv "VELA_INIT") (str repo "/desktop/configs/vela/init.clj")))
(def vela-bin (or (System/getenv "VELA_BIN") (some-> (fs/which "vela") str)))
(def dir (str (fs/create-temp-dir {:prefix "vela-osd-"})))
(def sink "vela-osd-test")

(def env
  (-> (into {} (System/getenv))
      (dissoc "PIPEWIRE_REMOTE" "PULSE_SERVER" "PIPEWIRE_CONFIG_DIR" "VELA_SOCKET")
      (merge {"XDG_RUNTIME_DIR" (str dir "/run")
              "PIPEWIRE_RUNTIME_DIR" (str dir "/run")
              "XDG_CONFIG_HOME" (str dir "/config")
              "XDG_STATE_HOME" (str dir "/state")
              "HOME" (str dir "/home")
              "DBUS_SESSION_BUS_ADDRESS" (str "unix:path=" dir "/no-bus")
              "WAYLAND_DISPLAY" "" "VELA_SOCKET" "" "HYPRLAND_INSTANCE_SIGNATURE" ""
              "VELA_NO_AUTOSTART" "1" "VELA_MODE" "test"
              "KEYWAY_SOCKET" (str dir "/keyway.sock")})))

(def pipewire-conf
  (str "context.properties = { core.daemon = true core.name = pipewire-0 }\n"
       "context.spa-libs = { audio.convert.* = audioconvert/libspa-audioconvert\n"
       "  audio.adapt = audioconvert/libspa-audioconvert support.* = support/libspa-support }\n"
       "context.modules = [\n"
       "  { name = libpipewire-module-protocol-native\n"
       "    args = { sockets = [ { name = pipewire-0 } { name = pipewire-0-manager } ] } }\n"
       "  { name = libpipewire-module-metadata }\n"
       "  { name = libpipewire-module-spa-node-factory }\n"
       "  { name = libpipewire-module-client-node }\n"
       "  { name = libpipewire-module-access }\n"
       "  { name = libpipewire-module-adapter }\n"
       "  { name = libpipewire-module-link-factory } ]\n"
       "context.objects = [\n"
       "  { factory = spa-node-factory args = { factory.name = support.node.driver\n"
       "      node.name = Dummy-Driver priority.driver = 20000 } }\n"
       "  { factory = adapter args = { factory.name = support.null-audio-sink\n"
       "      node.name = " sink " node.description = \"vela OSD test sink\"\n"
       "      media.class = Audio/Sink audio.position = [ FL FR ]\n"
       "      monitor.channel-volumes = true } } ]\n"))

;; No device monitors: the private WirePlumber must never open the real card.
(def wireplumber-conf
  (str "wireplumber.profiles = { main = {\n"
       "  monitor.alsa = disabled monitor.alsa-midi = disabled monitor.bluez = disabled\n"
       "  monitor.bluez-midi = disabled monitor.v4l2 = disabled monitor.libcamera = disabled\n"
       "  support.dbus = disabled support.reserve-device = disabled\n"
       "  support.portal-permissionstore = disabled support.logind = disabled } }\n"))

(defn wpctl [& args]
  (apply p/shell {:out :string :err :string :continue true :env env} "wpctl" args))

(defn parse-volume
  "{:percent :muted?} of `wpctl get-volume` output, parsed here, independently
  of init.clj."
  [out]
  (let [[_ v] (re-find #"Volume: ([0-9.]+)" (str out))]
    (when v {:percent (long (Math/round (* 100 (Double/parseDouble v))))
             :muted? (str/includes? out "MUTED")})))

(def failures (atom []))
(defn gate! [ok? what]
  (println (if ok? "  ok  " "  FAIL") what)
  (when-not ok? (swap! failures conj what)))

(def procs (atom []))
(defn cleanup! []
  (doseq [pr (reverse @procs)] (p/destroy-tree pr))
  (doseq [pr @procs] (deref pr 3000 nil))
  (try (fs/delete-tree dir) (catch Exception _ nil)))

(defn wait-for-test-sink! []
  (loop [n 0]
    (let [out (:out (wpctl "inspect" "@DEFAULT_AUDIO_SINK@"))]
      (cond (str/includes? out (str "node.name = \"" sink "\"")) true
            (> n 100) false
            :else (do (Thread/sleep 100) (recur (inc n)))))))

;; Each step: a key, then the level it must leave.
(def steps
  [["XF86AudioRaiseVolume" 95 false]
   ["XF86AudioRaiseVolume" 100 false]
   ["XF86AudioRaiseVolume" 100 false]
   ["XF86AudioLowerVolume" 95 false]
   ["XF86AudioMute" 95 true]
   ["XF86AudioLowerVolume" 90 true]
   ["XF86AudioMute" 90 false]
   [:set "0.07"]
   ["XF86AudioLowerVolume" 2 false]
   ["XF86AudioLowerVolume" 0 false]
   ["XF86AudioLowerVolume" 0 false]
   ["XF86AudioRaiseVolume" 5 false]])

(defn vela-expr
  "Clojure for vela to run: press each step's key and print, per press, the
  OSD and a raw `wpctl get-volume` taken right after it."
  []
  (str
   "(let [press (fn [chord]"
   "              (let [reg @vela.main/keyreg"
   "                    ids (keep (fn [b] (when (= chord (:chord b)) (:id b))) (:bindings reg))]"
   "                (doseq [id ids] ((get-in reg [:actions id :on-press])))"
   "                (count ids)))"
   "      wp (fn [& a] (:out (apply babashka.process/shell {:out :string :continue true} \"wpctl\" a)))]"
   "  (wp \"set-mute\" \"@DEFAULT_AUDIO_SINK@\" \"0\")"
   "  (wp \"set-volume\" \"@DEFAULT_AUDIO_SINK@\" \"0.90\")"
   "  (println \"OSD-BRIGHTNESS\" (pr-str (some-> (resolve 'user.config/parse-brightnessctl) (apply [\"apple-panel-bl,backlight,56,13%,420\"]))))"
   "  (doseq [[k a] '" (pr-str steps) "]"
   "    (if (= k :set)"
   "      (wp \"set-volume\" \"@DEFAULT_AUDIO_SINK@\" a)"
   "      (let [n (press k)]"
   "        (println \"OSD-STEP\" (pr-str {:key k :bindings n :osd (:osd @vela.main/ui-state)"
   "                                     :wpctl (wp \"get-volume\" \"@DEFAULT_AUDIO_SINK@\")})))))"
   "  :done)"))

(defn run-vela! []
  (let [home (str dir "/home")]
    (fs/create-dirs (str dir "/config/vela"))
    (fs/copy init-clj (str dir "/config/vela/init.clj"))
    (fs/create-dirs home)
    (p/shell {:out :string :err :string :continue true :env env}
             vela-bin "--headless-eval" (vela-expr))))

(try
  (fs/create-dirs (str dir "/run"))
  (fs/create-dirs (str dir "/config/wireplumber/wireplumber.conf.d"))
  (spit (str dir "/pipewire.conf") pipewire-conf)
  (spit (str dir "/config/wireplumber/wireplumber.conf.d/90-no-devices.conf") wireplumber-conf)
  (swap! procs conj (p/process {:env env :out (str dir "/pipewire.log") :err :out}
                               "pipewire" "-c" (str dir "/pipewire.conf")))
  (Thread/sleep 300)
  (swap! procs conj (p/process {:env env :out (str dir "/wireplumber.log") :err :out} "wireplumber"))
  (when-not (wait-for-test-sink!)
    (println (slurp (str dir "/pipewire.log")) (slurp (str dir "/wireplumber.log")))
    (throw (ex-info "the private test sink never became the default; not touching any audio" {})))
  (println "private PipeWire up; default sink is" sink)
  (let [r (run-vela!)
        lines (str/split-lines (:out r))
        osd-steps (keep #(when (str/starts-with? % "OSD-STEP ") (edn/read-string (subs % 9))) lines)
        bright (some #(when (str/starts-with? % "OSD-BRIGHTNESS ") (edn/read-string (subs % 15))) lines)
        key-steps (remove #(= :set (first %)) steps)]
    (when-not (zero? (:exit r)) (println (:out r) (:err r)))
    (gate! (zero? (:exit r)) "headless vela ran the steps")
    (gate! (= 13 bright) "brightnessctl -m output parses to 13%")
    (gate! (= (count key-steps) (count osd-steps)) (str "every press reported (" (count osd-steps) "/" (count key-steps) ")"))
    (doseq [[[k want-pct want-muted] {:keys [osd bindings] :as step}] (map vector key-steps osd-steps)]
      (gate! (= (parse-volume (:wpctl step)) (select-keys osd [:percent :muted?]))
             (format "%-22s OSD equals wpctl get-volume (%s)" k (str/trim (str (:wpctl step)))))
      (gate! (= {:percent want-pct :muted? want-muted}
                (select-keys osd [:percent :muted?]))
             (format "%-22s OSD %s, expected %d%%%s" k (pr-str (select-keys osd [:percent :muted?]))
                     want-pct (if want-muted " muted" "")))
      (gate! (pos? bindings) (str k " is bound")))
    ;; The final OSD equals what wpctl now reports, read independently.
    (let [now (parse-volume (:out (wpctl "get-volume" "@DEFAULT_AUDIO_SINK@")))]
      (gate! (= now (select-keys (:osd (last osd-steps)) [:percent :muted?]))
             (str "after vela exits, wpctl still reports the last OSD " (pr-str now)))))
  (finally (cleanup!)))

(if (seq @failures)
  (do (println (count @failures) "failed") (System/exit 1))
  (println "all passed"))
