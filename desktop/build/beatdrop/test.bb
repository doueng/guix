(ns beatdrop.test
  (:require [babashka.classpath :as classpath]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]))

(classpath/add-classpath (str (fs/path (fs/parent (fs/canonicalize *file*)) "../../lib")))
(require '[test-env :as te])

;; The longest cycles PipeWire allows (170 ms). Without real-time priority a loaded
;; machine misses the sink's own 5 ms ones, and PipeWire drops a missed cycle's samples.
(def pw-conf "context.properties = {
    core.daemon = true
    core.name = pipewire-0
    default.clock.rate = 48000
    default.clock.quantum = 8192
    default.clock.min-quantum = 8192
    default.clock.max-quantum = 8192
    support.dbus = false
}
context.spa-libs = {
    audio.convert.* = audioconvert/libspa-audioconvert
    audio.adapt     = audioconvert/libspa-audioconvert
    support.*       = support/libspa-support
}
context.modules = [
    { name = libpipewire-module-protocol-native }
    { name = libpipewire-module-metadata }
    { name = libpipewire-module-spa-node-factory }
    { name = libpipewire-module-client-node }
    { name = libpipewire-module-access args = { } }
    { name = libpipewire-module-adapter }
    { name = libpipewire-module-link-factory }
]
context.objects = [
    { factory = spa-node-factory
        args = {
            factory.name    = support.node.driver
            node.name       = Dummy-Driver
            node.group      = pipewire.dummy
            priority.driver = 20000
        }
    }
]
")

(def failures (atom []))
(defn check [ok? what]
  (println (if ok? "ok  " "FAIL") what)
  (when-not ok? (swap! failures conj what)))

(defn env-for [dir prefix]
  {"PATH" (str prefix "/bin")
   "HOME" (str dir)
   "XDG_RUNTIME_DIR" (str dir "/rt")
   "PIPEWIRE_RUNTIME_DIR" (str dir "/rt")
   "XDG_CONFIG_HOME" (str dir "/cfg")
   "PIPEWIRE_CONFIG_DIR" (str dir)
   "SPA_PLUGIN_DIR" (str prefix "/lib/spa-0.2")
   "PIPEWIRE_MODULE_DIR" (str prefix "/lib/pipewire-0.3")})

(def started (atom []))
(defn start! [env args & [log]]
  (let [proc (p/process args {:env env :out (or log :discard) :err (or log :discard)})]
    (swap! started conj proc)
    proc))
(defn stop! [proc] (p/destroy proc) (deref proc te/patience-ms nil))

(defn run [env & args]
  (let [r (deref (p/process args {:env env :out :string :err :string}) te/patience-ms nil)]
    (or r {:exit -1 :out "" :err "timeout"})))

(defn wait-for [what pred]
  (or (te/eventually pred) (check false (str "waited too long for " what))))

(defn nodes [env]
  (let [{:keys [out]} (run env "pw-dump")]
    (->> (try (json/parse-string out true) (catch Exception _ []))
         (filter #(= "PipeWire:Interface:Node" (:type %)))
         (map (fn [n] {:id (:id n) :name (get-in n [:info :props :node.name])
                       :class (get-in n [:info :props :media.class])
                       :factory (get-in n [:info :props :factory.name])})))))

(defn node-id [env name] (:id (first (filter #(= name (:name %)) (nodes env)))))

(defn props
  "The Props a node reports, as wpctl get-volume and the OSD read them."
  [env id]
  (let [{:keys [out]} (run env "pw-dump" (str id))]
    (->> (try (json/parse-string out true) (catch Exception _ []))
         (filter #(= id (:id %)))
         first :info :params :Props
         (some #(when (contains? % :channelVolumes) %)))))

(defn dsp-ports! [env id direction]
  (run env "pw-cli" "s" (str id) "PortConfig"
       (str "{ \"direction\": \"" direction "\", \"mode\": \"dsp\", \"format\": { \"mediaType\": \"audio\", "
            "\"mediaSubtype\": \"raw\", \"format\": \"F32P\", \"rate\": 48000, \"channels\": 2, "
            "\"position\": [ \"FL\", \"FR\" ] } }")))

(defn log-lines [path]
  (when (fs/exists? path)
    (mapv #(let [[seq flags mvsc frames] (str/split % #" ")]
             {:seq (parse-long seq) :flags (parse-long flags) :mvsc mvsc :frames (parse-long frames)})
          (remove str/blank? (str/split-lines (slurp (str path)))))))

(defn play!
  "Play FILE (raw stereo f32) into the bridge's sink; returns when pw-cat ends and
  the mock daemon behind LOG, if given, has stored all of it."
  [env file & [log]]
  (let [before (if log (count (log-lines log)) 0)
        cat (start! env ["pw-cat" "-p" "-a" "--format" "f32" "--rate" "48000" "--channels" "2"
                         "-P" "{ node.name = beatdrop-test-src node.autoconnect = false }" (str file)])]
    (when (wait-for "pw-cat's node" #(node-id env "beatdrop-test-src"))
      (dsp-ports! env (node-id env "beatdrop-test-src") "Output")
      (wait-for "pw-cat's two ports"
                #(= 2 (count (re-seq #"(?m)^beatdrop-test-src:" (:out (run env "pw-link" "-o"))))))
      ;; Link nodes (not ports) so both channels start together.
      (run env "pw-link" "beatdrop-test-src" "beatdropd.speakers")
      (deref cat te/patience-ms nil)
      ;; The bridge ends a stream with an inactive packet (flag 1 clear), and the mock
      ;; logs a packet after storing its samples.
      (when log
        (wait-for "the end of the stream"
                  #(let [active (map (comp odd? :flags) (drop before (log-lines log)))]
                     (and (some true? active) (not (last active)))))))))

(defn f32s [path]
  (let [b (fs/read-all-bytes path)
        bb (doto (java.nio.ByteBuffer/wrap b) (.order java.nio.ByteOrder/LITTLE_ENDIAN))]
    (mapv #(.getInt bb (int (* 4 %))) (range (quot (alength b) 4)))))

(defn frames-without-silence
  "Stereo frames as [L R] bit patterns, all-zero frames dropped."
  [ints]
  (->> (partition 2 ints) (remove #(every? (fn [x] (or (zero? x) (= x (unchecked-int 0x80000000)))) %))))

(defn guix-args
  "--pw, --mockd and --pipewire from the Guix packages of this checkout."
  []
  (let [modules (str (fs/path (fs/parent *file*) ".." ".." ".." "modules"))
        {:keys [exit out err]} @(p/process ["guix" "build" "-L" modules
                                            "-e" "(@ (engstrand packages beatdrop) beatdropd-pw)"
                                            "-e" "(@ (engstrand asahi sound) asahi-pipewire)"]
                                           {:out :string :err :string})
        [pw pipewire] (str/split-lines (str/trim out))]
    (when-not (zero? exit)
      (binding [*out* *err*] (println err))
      (System/exit 1))
    ["--pw" (str pw "/bin/beatdropd-pw") "--mockd" (str pw "/libexec/bin/beatdropd-mockd") "--pipewire" pipewire]))

(defn -main [& args]
  (let [args (if (= ["--guix"] args) (guix-args) args)
        {:strs [--pw --mockd --pipewire]} (apply hash-map args)
        _ (when-not (and --pw --mockd --pipewire)
            (binding [*out* *err*] (println "usage: test.bb --pw BIN --mockd BIN --pipewire PREFIX"))
            (System/exit 2))
        dir (fs/create-temp-dir {:prefix "beatdrop-test-"})
        env (env-for dir --pipewire)
        sock (str dir "/audio.sock")
        mockd! (fn [n] (start! {} [--mockd "--socket" sock "--out" (str dir "/out" n ".f32")
                                   "--log" (str dir "/log" n) "--period" "256"]))
        input (str dir "/in.f32")]
    (try
      (fs/create-dirs (fs/path dir "rt"))
      (fs/create-dirs (fs/path dir "cfg"))
      (spit (str (fs/path dir "pw.conf")) pw-conf)
      (fs/copy (str --pipewire "/share/pipewire/client.conf") (str (fs/path dir "client.conf")))
      (load-file (str (fs/path (fs/parent *file*) "signals.bb")))
      ((resolve 'beatdrop.signals/-main) (str dir "/sig"))
      (fs/copy (str dir "/sig/noise.f32") input)
      (start! env ["pipewire" "-c" (str dir "/pw.conf")] (str dir "/pipewire.log"))
      (wait-for "the private PipeWire" #(fs/exists? (fs/path dir "rt" "pipewire-0")))
      (let [m1 (mockd! 1)
            _ (wait-for "the mock daemon" #(fs/exists? sock))
            ;; A mock starved for longer than the bridge's 25 ms patience would lose the stream.
            bridge (start! env [--pw "--audio-socket" sock "--send-timeout-ms" (str te/patience-ms)] (str dir "/bridge.log"))
            _ (wait-for "the sink" #(node-id env "beatdropd.speakers"))
            sink (node-id env "beatdropd.speakers")
            all (nodes env)]
        (check (empty? (filter #(some-> (:factory %) (str/starts-with? "api.alsa")) all)) "no ALSA node exists in the test graph")
        (check (= ["beatdropd.speakers"] (map :name (filter #(= "Audio/Sink" (:class %)) all))) "the bridge is the only sink")
        (dsp-ports! env sink "Input")
        (let [want (frames-without-silence (f32s input))]
          (play! env input (str dir "/log1"))
          (check (= want (frames-without-silence (f32s (str dir "/out1.f32")))) "an app's stream reaches the daemon bit for bit")
          (check (every? #(= "1.000000" (:mvsc %)) (log-lines (str dir "/log1"))) "mvsc is 1 at full volume")
          (run env "pw-cli" "s" (str sink) "Props" "{ \"channelVolumes\": [ 0.125, 0.125 ] }")
          (check (te/eventually #(= [0.125 0.125] (:channelVolumes (props env sink))))
                 "the sink reports the volume it was set to (wpctl steps from it)")
          (let [n (count (log-lines (str dir "/log1"))) b (count (f32s (str dir "/out1.f32")))]
            (play! env input (str dir "/log1"))
            (let [new (drop n (log-lines (str dir "/log1")))]
              (check (and (seq new) (every? #(= "0.500000" (:mvsc %)) (filter #(= 1 (:flags %)) new)))
                     "a 0.125 cubic volume arrives as mvsc 0.5")
              (check (= want (frames-without-silence (drop b (f32s (str dir "/out1.f32")))))
                     "PipeWire does not scale the samples as well (unity gain)")))
          (run env "pw-cli" "s" (str sink) "Props" "{ \"mute\": true }")
          (check (te/eventually #(true? (:mute (props env sink)))) "the sink reports mute (wpctl toggles from it)")
          (let [n (count (log-lines (str dir "/log1"))) b (count (f32s (str dir "/out1.f32")))]
            (play! env input (str dir "/log1"))
            (let [new (drop n (log-lines (str dir "/log1")))]
              (check (and (seq new) (every? #(= 3 (:flags %)) (butlast new))) "muted packets carry the muted flag")
              (check (= b (count (f32s (str dir "/out1.f32")))) "no samples reach the daemon while muted")))
          (run env "pw-cli" "s" (str sink) "Props" "{ \"mute\": false }")
          (check (te/eventually #(false? (:mute (props env sink)))) "the sink reports unmute")
          (stop! m1)
          ;; The dead mock's socket file would pass for the new one's.
          (fs/delete-if-exists sock)
          ;; The bridge reconnects while something plays, so play until frames arrive. A
          ;; mock serves one connection and ends with it, also one the bridge gave up on.
          (let [m2 (atom nil)]
            (check (te/eventually #(do (when-not (some-> @m2 p/alive?)
                                         (reset! m2 (mockd! 2))
                                         (wait-for "the restarted mock" (fn [] (fs/exists? sock))))
                                       (play! env input)
                                       (pos? (count (frames-without-silence (f32s (str dir "/out2.f32")))))))
                   "the bridge reconnects to a restarted daemon"))
          (check (.isAlive ^Process (:proc bridge)) "the bridge stays up across the restart")))
      (finally
        (doseq [proc (reverse @started)] (p/destroy proc))
        (println "logs and captures in" (str dir))))
    (when (seq @failures)
      (println (count @failures) "failed")
      (System/exit 1))
    (println "all passed")))

(when (= *file* (System/getProperty "babashka.file"))
  (apply -main *command-line-args*))
