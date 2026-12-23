#!/usr/bin/env snabb

(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.edn :as edn]
         '[clojure.java.io :as io]
         '[clojure.string :as str])

(defn arg [flag]
  (second (drop-while #(not= flag %) *command-line-args*)))

(def segel-bin (or (arg "--segel") (System/getenv "SEGEL_BIN") "segel"))
(def bin-dir (or (arg "--bin") (System/getenv "SEGEL_TTY_BIN")))
(def probe-bin (str bin-dir "/probe"))
(def vkbd-bin (str bin-dir "/vkbd"))
(def root (let [parent (str (fs/absolutize (or (arg "--root") (str (fs/create-temp-dir {:prefix "segel-tty-"})))))]
            (fs/create-dirs parent)
            (str (fs/create-temp-dir {:dir parent :prefix "run-"}))))
(def strict (some #{"--strict"} *command-line-args*))
;; SEGEL_TTY_MUTANT plants a fault the new properties must catch: segv,
;; noenter or nokbd (a keyboard layer that takes no keys) in the layer clients
;; (probe.c), idle a repaint in the idle window, zone segel forgetting the
;; exclusive zones it reserved.
(def mutant (System/getenv "SEGEL_TTY_MUTANT"))
;; Real touchpad logs (segel's test/touch_corpus.bb build): key i replays one.
(def corpus (vec (sort (map str (some-> (or (arg "--corpus") (System/getenv "SEGEL_TTY_CORPUS"))
                                        not-empty (fs/glob "*.evtrace"))))))
(def corpus-names (into {} (some-> (or (arg "--corpus") (System/getenv "SEGEL_TTY_CORPUS")) not-empty
                                   (fs/path "manifest.tsv") str (#(when (fs/exists? %) (slurp %)))
                                   str/split-lines (->> (map #(str/split % #"\t")) (map (juxt first second))))))
(def last-pointer (atom 0))
(def real-kinds (vec (remove str/blank? (str/split (or (arg "--real") (System/getenv "SEGEL_TTY_REAL") "") #","))))
(def rng (java.util.Random. (Long/parseLong (or (arg "--seed") (System/getenv "SEGEL_TTY_SEED") "1"))))
(defn pick [xs] (when (seq xs) (nth (vec xs) (.nextInt rng (count xs)))))

(def logf (io/writer (str root "/tty.log") :append true))
(declare own! kbd-layer stopping)

(defn log! [& xs]
  (locking logf
    (.write logf (str (System/currentTimeMillis) " " (str/join " " xs) "\n"))
    (.flush logf)))

(defn own! [proc]
  (locking logf (spit (str root "/pids") (str (.pid ^Process (:proc proc)) "\n") :append true))
  proc)

(def runtime (str root "/run"))
(def home (str root "/home"))
(def shim (str root "/shim"))
(def sock (str runtime "/segel.sock"))

(def shimmed ["wpctl" "brightnessctl" "eko" "kaj" "varv" "grim" "slurp" "wl-copy" "ghostty" "tern"
              "flatpak" "notify-send" "loginctl" "systemctl" "herd" "shutdown" "reboot"])

(defn setup-dirs! []
  (doseq [d [runtime home shim (str root "/state") (str root "/config")]] (fs/create-dirs d))
  (fs/set-posix-file-permissions runtime "rwx------")
  (doseq [t shimmed]
    (let [f (str shim "/" t)]
      (spit f (str "#!/bin/sh\necho \"$(date +%s) " t " $*\" >> " root "/shim.log\nexit 0\n"))
      (fs/set-posix-file-permissions f "rwxr-xr-x")))
  (doseq [t ["pkill" "busctl"]]
    (let [f (str root "/real-shim/" t)]
      (fs/create-dirs (fs/parent f))
      (spit f "#!/bin/sh\nexit 0\n")
      (fs/set-posix-file-permissions f "rwxr-xr-x"))))

(def base-env
  (-> (into {} (System/getenv))
      (dissoc "WAYLAND_DISPLAY" "DISPLAY" "SWAYSOCK" "VIRKE_FACTS_RUNTIME_DIR"
              "SEGEL_SOCKET" "DBUS_SESSION_BUS_ADDRESS" "WAYLAND_SOCKET")
      (assoc "XDG_RUNTIME_DIR" runtime
             ;; The session's data dir holds varv's controller socket and token.
             "XDG_DATA_HOME" (str root "/data")
             "SEGEL_SAO_SOCKET" (str runtime "/sao.sock")
             "VIRKE_FACTS_DISABLE" "1"
             "HOME" home
             "XDG_CONFIG_HOME" (str root "/config")
             "XDG_STATE_HOME" (str root "/state")
             "RODER_SOCKET" (str runtime "/roder.sock")
             "SEGEL_LISTEN_SOCKET" sock
             "SEGEL_SOCKET" sock
             "SEGEL_NO_AUTOSTART" "1"
             "SEGEL_LOG" "1"
             "PATH" (str shim ":" (System/getenv "PATH")))))

;; segel takes the first free wayland-N in RUNTIME (segel-native starts at 1).
(defn client-env []
  (assoc base-env "WAYLAND_DISPLAY"
         (or (some->> (fs/list-dir runtime) (map (comp str fs/file-name)) (filter #(re-matches #"wayland-\d+" %)) sort first)
             "wayland-0")))

(def live-paths
  "Where the person's session lives: a harness process must not be pointed there."
  (remove nil? [(System/getenv "XDG_RUNTIME_DIR") (System/getenv "XDG_DATA_HOME")
                (str (System/getProperty "user.home") "/.local")]))

(defn assert-isolated!
  "Refuse to start unless every socket, runtime and data path ENV hands its
  children is inside ROOT (wayland-N, sao.sock, factd, varv's controller)."
  [env root]
  (doseq [k ["XDG_RUNTIME_DIR" "XDG_DATA_HOME" "XDG_STATE_HOME" "XDG_CONFIG_HOME" "HOME" "SEGEL_SOCKET"
             "SEGEL_LISTEN_SOCKET" "SEGEL_SAO_SOCKET" "KAJ_SOCKET" "SGTG2_SOCKET" "RODER_SOCKET" "VIRKE_FACTS_RUNTIME_DIR"]
          :let [v (get env k)]
          :when (and v (not= "" v))]
    (when (or (not (str/starts-with? v root)) (some #(str/starts-with? v %) (remove #(str/starts-with? root %) live-paths)))
      (throw (ex-info (str "refusing: " k "=" v " is outside " root) {}))))
  (when (str/starts-with? (str (get env "WAYLAND_DISPLAY")) "/")
    (when-not (str/starts-with? (get env "WAYLAND_DISPLAY") root)
      (throw (ex-info (str "refusing: WAYLAND_DISPLAY outside " root) {})))))

(def segel (atom nil))
(def segel-exit (atom nil))

(defn start-segel! []
  (assert-isolated! base-env root)
  (assert-isolated! (client-env) root)
  (let [proc (own! (p/process [segel-bin "--headless"]
                        {:env base-env :dir root :in nil
                         :out (str root "/segel.out") :err (str root "/segel.err")}))]
    (reset! segel proc)
    (future (let [r @proc] (reset! segel-exit (:exit r)) (log! "segel exited" (:exit r))))
    (loop [i 0]
      (when (and (< i 150) (not (fs/exists? sock)) (p/alive? proc))
        (Thread/sleep 100)
        (recur (inc i))))))

(defn ctl
  [expr]
  (if-not (and @segel (p/alive? @segel))
    {:ctl-error :down}
    (let [proc (p/process [segel-bin "ctl" expr] {:env base-env :out :string :err :string :in nil})
          r (deref proc 4000 nil)]
      (cond (nil? r) (do (p/destroy proc) {:ctl-error :timeout})
            (not (zero? (:exit r))) {:ctl-error (str/trim (str (:err r)))}
            :else (try (edn/read-string {:readers {} :default (fn [_ v] v)} (:out r))
                       (catch Exception _ {:ctl-raw (:out r)}))))))

(defn signal-name [exit]
  (when (and exit (> exit 128)) (get {134 "SIGABRT" 139 "SIGSEGV" 137 "SIGKILL" 143 "SIGTERM" 133 "SIGTRAP" 135 "SIGBUS"} exit (str "signal " (- exit 128)))))

(def probes (atom (sorted-map)))
;; Layer-shell clients (probe in layer mode): slurp's picker and HUDs/bars.
;; Kept apart from probes because they never become windows.
(def layers (atom (sorted-map)))
(def next-probe (atom 0))

(defn spawn-client!
  "Start the probe as client N of the map in atom AT; EXTRA is its layer spec."
  [at n cls extra]
  (let [proc (own! (p/process (cond-> [probe-bin cls (str "probe " n) (format "%06x" (.nextInt rng 0xffffff))] extra (conj extra))
                              {:env (cond-> (client-env) (and extra mutant) (assoc "PROBE_MUTANT" mutant))
                               :in :stream :out :stream :err (str root "/probe-" n ".err")}))]
    (swap! at assoc n {:proc proc :class cls :lines [] :born (System/currentTimeMillis) :spec extra})
    (future (try (with-open [r (io/reader (:out proc))]
                   (doseq [l (line-seq r)]
                     (swap! at update-in [n :lines] (fnil conj []) l)
                     (when-not (str/starts-with? l "configure") (log! "probe" n l))))
                 (catch Exception _ nil))
            (let [ex (:exit @proc)]
              (swap! at update n assoc :dead-at (System/currentTimeMillis) :exit ex)))
    proc))

(defn open-probe! []
  (when (and probe-bin (< (count (remove (comp :dead-at val) @probes)) 10))
    (let [n (swap! next-probe inc)
          cls (str "probe." n)]
      (spawn-client! probes n cls nil)
      (str "open " cls))))

(defn live-probes [] (into {} (remove (comp :dead-at val) @probes)))
(defn live-layers [] (into {} (remove (comp :dead-at val) @layers)))

;; How often each new action was judged, not merely sent (the REACH line).
(def reach (atom (sorted-map :layer 0 :hud 0 :slot-reuse 0 :overlay-key 0 :overlay-ptr 0 :idle 0)))
(defn reached! [k] (swap! reach update k (fnil inc 0)))
;; One-off findings (an idle repaint, a leak past an overlay): kept on screen,
;; since the moment they were judged has passed by the next redraw.
(def sticky-bad (atom []))
(defn sticky! [b] (log! "bad" (pr-str b)) (swap! sticky-bad #(if (some #{b} %) % (conj % b))))

(defn tell! [n cmd]
  (when-let [{:keys [proc]} (get (live-probes) n)]
    (try (let [w (:in proc)] (.write w (.getBytes (str cmd "\n"))) (.flush w)) (catch Exception _ nil))
    (str "probe." n " " cmd)))

(defn class->probe [cls] (some (fn [[n v]] (when (= cls (:class v)) n)) @probes))

(def reals (atom {}))

(defn start-real! []
  (when-let [kind (pick real-kinds)]
    (let [id (str kind "-" (System/currentTimeMillis))
          dir (str root "/real/" id)
          _ (fs/create-dirs dir)
          bus (own! (p/process ["dbus-daemon" "--session" "--nofork" (str "--address=unix:path=" dir "/bus")]
                         {:out :discard :err :discard}))
          _ (loop [i 0] (when (and (< i 50) (not (fs/exists? (str dir "/bus")))) (Thread/sleep 50) (recur (inc i))))
          real-home (System/getProperty "user.home")
          ;; Flatpak portal looks up instances in the real XDG_RUNTIME_DIR; pass segel's socket by full path.
          env (assoc (client-env)
                     "XDG_RUNTIME_DIR" (System/getenv "XDG_RUNTIME_DIR")
                     "WAYLAND_DISPLAY" (str runtime "/wayland-0")
                     "HOME" real-home
                     "PATH" (str root "/real-shim:" (System/getenv "PATH"))
                     "DBUS_SESSION_BUS_ADDRESS" (str "unix:path=" dir "/bus")
                     "CHROME_UNIFIED_ARGS" (str "--user-data-dir=" dir "/profile --no-first-run --no-default-browser-check")
                     "CHROME_UNIFIED_DOC_DIR" (str dir "/no-doc"))
          cmd (case kind
                "chrome" [(str real-home "/.local/bin/chrome-unified")]
                "ghostty" ["ghostty" "--gtk-single-instance=false" "-e" "sh" "-c" "echo segel-tty; sleep 600"]
                "tern" ["ghostty" "--gtk-single-instance=false" "-e" "tern" (str dir "/scratch.txt")]
                "kaj" [(str real-home "/.local/bin/mux-terminal")]
                [kind])
          proc (own! (p/process cmd {:env env :dir dir :in nil :out (str dir "/out.log") :err (str dir "/err.log")}))]
      (swap! reals assoc id {:proc proc :bus bus :dir dir :kind kind})
      (future (let [ex (:exit @proc)] (log! "real" id "exited" ex)))
      (str "start " id))))

(defn kill-tree! [proc]
  (when proc
    (doseq [h (reverse (iterator-seq (.iterator (.descendants (.toHandle ^Process (:proc proc))))))]
      (.destroyForcibly h))
    (p/destroy-tree proc)))

(defn stop-real! [id]
  (when-let [{:keys [proc bus dir]} (get @reals id)]
    (kill-tree! proc)
    ;; Chrome's zygotes leave the tree; they all carry this run's profile.
    (doseq [pid (remove str/blank? (str/split-lines (:out (p/sh "pgrep" "-f" (str dir "/profile")))))]
      (p/sh "kill" "-9" pid))
    (p/destroy bus)
    (swap! reals dissoc id)
    (str "stop " id)))

(def typed (atom nil))

(def vkbd (atom nil))
(def vkbd-replies (java.util.concurrent.LinkedBlockingQueue.))

(defn start-vkbd! []
  (let [proc (own! (p/process [vkbd-bin] {:env (client-env) :in :stream :out :stream :err (str root "/vkbd.err")}))]
    (reset! vkbd proc)
    (future (try (with-open [r (io/reader (:out proc))]
                   (doseq [l (line-seq r)] (.put vkbd-replies l)))
                 (catch Exception _ nil))
            (.put vkbd-replies "exit"))
    (.poll vkbd-replies 5 java.util.concurrent.TimeUnit/SECONDS)))

(defn vk! [& lines]
  (when-let [proc @vkbd]
    (doseq [l lines]
      (try (let [w (:in proc)] (.write w (.getBytes (str l "\n"))) (.flush w)) (catch Exception _ nil))
      (let [r (.poll vkbd-replies 3 java.util.concurrent.TimeUnit/SECONDS)]
        (when (not= "sent" r) (log! "vkbd" l "->" (pr-str r)))))))

(def keycode {"a" 30 "b" 48 "d" 32 "e" 18 "y" 21 "1" 2 "2" 3 "3" 4 "0" 11 "h" 35 "l" 38 "f" 33 "v" 47
              "w" 17 "space" 57 "esc" 1 "enter" 28 "down" 108})
(def modkey {"shift" [42 1] "ctrl" [29 4] "alt" [56 8] "logo" [125 64]})

(defn chord!
  [mods key]
  (let [mask (reduce + 0 (map (comp second modkey) mods))
        k (keycode key)]
    (apply vk! (concat (for [m mods] (str "k " (first (modkey m)) " 1"))
                       (when (seq mods) [(str "m " mask)])
                       [(str "k " k " 1") (str "k " k " 0")]
                       (for [m (reverse mods)] (str "k " (first (modkey m)) " 0"))
                       (when (seq mods) ["m 0"])))))

(defn type-key! [ch]
  (let [before (into {} (for [[n v] (live-probes)] [n (count (:lines v))]))
        focus (ctl "(segel.main/focused)")
        cls (when (number? focus) (ctl (str "(:class (get-in @segel.main/wm [:windows " focus "]))")))
        overlay (or (some? (kbd-layer))
                    (ctl "(boolean (or (:launcher @segel.main/ui-state) (:winhints @segel.main/ui-state) (:leader-panel @segel.main/ui-state)))"))]
    (chord! [] ch)
    (reset! typed {:ch ch :before before :focus focus :class cls :overlay overlay :at (System/currentTimeMillis)})
    (str "type " ch)))

(def chords
  [[["alt"] "1"] [["alt"] "2"] [["alt" "shift"] "3"] [["ctrl" "alt"] "l"] [["ctrl" "alt"] "h"]
   [["ctrl" "alt"] "f"] [["ctrl" "alt"] "v"] [["alt"] "w"] [["logo"] "space"] [["logo"] "f"]
   [["alt"] "space"] [[] "esc"] [[] "enter"] [[] "down"] [["ctrl" "alt" "shift"] "l"]])

(def outputs-supported (atom nil))
(def outputs (atom 1))

(defn output-op! [op]
  (when (nil? @outputs-supported)
    (reset! outputs-supported (= true (ctl "(boolean (resolve 'segel.core/add-headless-output!))"))))
  (when @outputs-supported
    (let [r (ctl (if (= op :add)
                   "(segel.core/add-headless-output! 1920 1080)"
                   "(segel.core/remove-output! -1)"))]
      (when (true? r) (swap! outputs (if (= op :add) inc dec)))
      (str (name op) "-output " (pr-str r) " outputs=" @outputs))))

(def layer-specs
  {"slurp" "layer:overlay:-1:1:all"
   "osd" "layer:overlay:0:0:top"
   "hud" "layer:top:40:0:top"
   "kbd-hud" "layer:top:40:1:top"})

(defn wait-for [f ms]
  (loop [t 0] (or (f) (when (< t ms) (Thread/sleep 50) (recur (+ t 50))))))

(defn layer-lines [n] (get-in @layers [n :lines]))
(defn configured? [n] (some #(str/starts-with? % "layer configure") (layer-lines n)))
(defn spec-part [n i] (get (str/split (str (get-in @layers [n :spec])) #":") i))

(defn kbd-layer
  "A live, mapped layer client that asked for the keyboard, or nil."
  []
  (some (fn [[n _]] (when (and (= "1" (spec-part n 3)) (configured? n)) n)) (live-layers)))

(defn open-layer! [kind]
  (when (and probe-bin (< (count (live-layers)) 4))
    (let [n (swap! next-probe inc)]
      (spawn-client! layers n (str "layer." n) (layer-specs kind))
      (if (wait-for #(or (configured? n) (get-in @layers [n :dead-at])) 3000)
        (when (configured? n)
          (reached! (if (= "overlay" (spec-part n 1)) :layer :hud))
          (when (= mutant "zone")
            (ctl "(do (swap! segel.main/wm assoc-in [:opts :reserved] [0 0 0 0]) (segel.main/resync!) :ok)")))
        (sticky! ["layer-unconfigured" kind n]))
      n)))

(defn send-line! [proc cmd]
  (try (let [w (:in proc)] (.write w (.getBytes (str cmd "\n"))) (.flush w)) (catch Exception _ nil)))

(defn quit-layer! [n]
  (when-let [{:keys [proc]} (get (live-layers) n)]
    (send-line! proc "quit")
    (wait-for #(get-in @layers [n :dead-at]) 1500)
    (str "quit layer." n)))

(defn slurp-cycle!
  "slurp run back to back, as a region pick does: each run maps an overlay
  layer into the slot the last one left, gets pointer motion, and exits.
  Motion once reached a reused slot before its enter and slurp crashed."
  []
  (ctl "(segel.main/close-overlays!)")
  (let [judged (atom 0)]
    (dotimes [_ (+ 2 (.nextInt rng 3))]
      (when-let [n (open-layer! "slurp")]
        (when (configured? n)
          (let [x (+ 20 (.nextInt rng 1500)) y (+ 20 (.nextInt rng 900))
                alone (= [n] (keys (live-layers)))]
            (ctl (str "(do (segel.core/inject-pointer! " x " " y ") (segel.core/inject-pointer! " (+ x 9) " " (+ y 6) ") :ok)"))
            (reset! last-pointer (System/currentTimeMillis))
            (if (wait-for #(some (fn [l] (str/starts-with? l "ptr motion")) (layer-lines n)) 1000)
              (swap! judged inc)
              (when alone (sticky! ["layer-pointer-lost" (str "layer." n) x y])))))
        (if (zero? (.nextInt rng 4))
          (do (swap! layers assoc-in [n :expect-signal] true)
              (some-> (get-in @layers [n :proc :proc]) (.destroyForcibly)))
          (quit-layer! n))
        (wait-for #(get-in @layers [n :dead-at]) 1500)))
    (when (pos? @judged) (reached! :slot-reuse))
    (str "slurp-cycle judged=" @judged)))

(defn overlay-input!
  "Keys and a click while a keyboard-grabbing layer is up (slurp, a launcher
  HUD): nothing may reach the windows underneath."
  []
  (ctl "(segel.main/close-overlays!)")
  ;; A leak needs a window underneath to land in, so map one first.
  (when (and (empty? (live-probes)) (open-probe!))
    (let [n @next-probe]
      (wait-for #(some (fn [l] (str/starts-with? l "configure")) (get-in @probes [n :lines])) 3000)))
  (let [kb (or (kbd-layer) (do (open-layer! "slurp") (kbd-layer)))]
    (when (and kb (seq (live-probes)))
      (let [before (into {} (for [[n v] (live-probes)] [n (count (:lines v))]))
            lbefore (into {} (for [[n v] (live-layers)] [n (count (:lines v))]))
            ch (pick ["a" "b" "d" "e"])
            cover (some (fn [[n _]] (when (and (= "all" (spec-part n 4)) (configured? n)) n)) (live-layers))
            [x y] [(+ 20 (.nextInt rng 1500)) (+ 60 (.nextInt rng 900))]]
        (chord! [] ch)
        (when cover
          (ctl (str "(do (segel.core/inject-pointer! " x " " y ") (segel.core/inject-button! 272 true) (segel.core/inject-button! 272 false))"))
          (reset! last-pointer (System/currentTimeMillis)))
        (let [code (str "key " (keycode ch) " 1")
              fresh (fn [at old n] (drop (get old n 0) (get-in @at [n :lines])))
              _ (wait-for #(some (fn [n] (some #{code} (fresh layers lbefore n))) (keys lbefore)) 2000)
              leaked (for [n (keys before) l (fresh probes before n)
                           :when (or (= l code) (and cover (str/starts-with? l "ptr button ")))]
                       [(get-in @probes [n :class]) l])
              got (some (fn [n] (some #{code} (fresh layers lbefore n))) (keys lbefore))]
          (when (seq leaked) (sticky! ["overlay-leak" (vec leaked)]))
          (if got (reached! :overlay-key) (when (live-layers) (sticky! ["overlay-key-lost" ch (str "layer." kb)])))
          (when cover (reached! :overlay-ptr))
          (str "overlay-input " ch (when cover (str " click " x "," y)) " leaked=" (count leaked)))))))

(def idling (atom false))
(declare last-frames)

(defn idle-check!
  "Stop acting and watch segel's frame counters: nothing changed, so segel
  must not repaint the whole screen (idle full damage burns the battery)."
  []
  (if (seq @reals)
    "idle skipped: real clients draw on their own"
    (do (reset! idling true)
        (try
          (let [perf #(ctl "(select-keys (segel.core/perf) [:frames :full-damage])")
                settled (loop [prev (perf) t 0]
                          (Thread/sleep 300)
                          (let [cur (perf)]
                            (cond (not (map? cur)) nil
                                  (= cur prev) cur
                                  (> t 4000) (do (sticky! ["idle-repaint" :never-settled cur]) nil)
                                  :else (recur cur (+ t 300)))))]
            (if-not settled
              "idle unsettled"
              (do (when (= mutant "idle")
                    (ctl "(let [w (:active-ws @segel.main/wm)] (segel.main/switch-workspace! (if (= w 1) 2 1)) (segel.main/switch-workspace! w))"))
                  ;; Observation window: idle means nothing repaints for a while.
                  (Thread/sleep 1500)
                  (let [after (perf)]
                    (when (map? after)
                      (reached! :idle)
                      (when (> (:full-damage after) (:full-damage settled))
                        (sticky! ["idle-repaint" :full (- (:full-damage after) (:full-damage settled))
                                  :frames (- (:frames after) (:frames settled))])))
                    (str "idle " (pr-str settled) " -> " (pr-str after))))))
          (finally
            (reset! idling false)
            (swap! last-frames assoc :at (System/currentTimeMillis)))))))

(def moves (atom nil))

(defn act! [k]
  (let [focus-probe #(some-> (ctl "(segel.main/focused)") (as-> f (when (number? f) (ctl (str "(:class (get-in @segel.main/wm [:windows " f "]))")))) class->probe)
        any-probe #(or (focus-probe) (pick (keys (live-probes))))
        ws-of {\! 1 \@ 2 \# 3 \$ 4}]
    (case k
      \n (open-probe!)
      \q (some-> (any-probe) (tell! "quit"))
      \A (when-let [n (pick (keys (live-probes)))]
           (swap! probes assoc-in [n :expect-signal] true)
           (tell! n "abort"))
      \X (when-let [n (pick (keys (live-probes)))]
           (swap! probes assoc-in [n :expect-signal] true)
           (.destroyForcibly ^Process (:proc (:proc (get @probes n))))
           (str "kill probe." n))
      \x (str "close " (ctl "(segel.main/close-focused!)"))
      (\1 \2 \3 \4) (str "ws " (ctl (str "(segel.main/switch-workspace! " k ")")))
      (\! \@ \# \$) (let [ws (ws-of k)
                          f (ctl "(segel.main/focused)")]
                      (when (number? f)
                        (ctl (str "(segel.main/move-to-workspace! " ws ")"))
                        (reset! moves {:id f :ws ws :got (ctl (str "(get-in @segel.main/wm [:windows " f " :ws])"))}))
                      (str "move " f " to " ws))
      (\h \j \k \l) (str "focus-dir " (ctl (str "(segel.main/focus-dir! " ({\h :left \j :down \k :up \l :right} k) ")")))
      (\H \J \K \L) (str "move-dir " (ctl (str "(segel.main/move-dir! " ({\H :left \J :down \L :right} k :up) ")")))
      \f (str "fullscreen " (ctl "(segel.main/toggle-fullscreen!)"))
      \F (some-> (any-probe) (tell! "fs"))
      \U (some-> (any-probe) (tell! "unfs"))
      \m (some-> (any-probe) (tell! (pick ["max" "unmax"])))
      \t (str "float " (ctl "(segel.main/toggle-float!)"))
      \p (some-> (any-probe) (tell! "popup"))
      \P (some-> (any-probe) (tell! "popdown"))
      \g (some-> (any-probe) (tell! "grow"))
      \z (some-> (any-probe) (tell! (pick ["min 3000 2000" "min 1 1" "min 0 0"])))
      \T (some-> (any-probe) (tell! (str "title " (apply str (repeat (.nextInt rng 300) "\u00e9")))))
      \c (let [x (.nextInt rng 1600) y (.nextInt rng 1000)]
           (ctl (str "(do (segel.core/inject-pointer! " x " " y ") (segel.core/inject-button! 272 true) (segel.core/inject-button! 272 false))"))
           (reset! last-pointer (System/currentTimeMillis))
           (str "click " x "," y))
      \i (when-let [f (pick corpus)]
           (let [r (ctl (str "(segel.core/replay-input-trace! " (pr-str f) ")"))]
             (reset! last-pointer (System/currentTimeMillis))
             (str "replay " (get corpus-names (str (fs/file-name f)) (fs/file-name f)) " -> " (pr-str r))))
      (\a \b \d \e \y) (type-key! (str k))
      \Y (let [[mods k] (pick chords)] (chord! mods k) (str "chord " (str/join "+" (conj mods k))))
      \o (str "palette " (ctl "(segel.main/open-palette!)"))
      \w (str "hints " (ctl "(segel.main/open-winhints!)"))
      \u001b (do (chord! [] "esc") (ctl "(segel.main/close-overlays!)") "escape")
      \r (let [kind (pick ["nil" "[:dwindle ids]" "[:tabs {:id :t :active (first ids)} ids]"
                           "[:hsplit {:ratio 0.7} [:win (first ids)] [:dwindle (vec (rest ids))]]"
                           "[:vsplit {:ratio 0.3} [:win (last ids)] [:win 999]]"])]
           (str "layout " kind " "
                (ctl (str "(let [ids (get-in @segel.main/wm [:ws-order (:active-ws @segel.main/wm)])] (when (seq ids) (segel.main/set-layout! " kind ")))"))))
      \G (str "tabs " (ctl (str "(let [w @segel.main/wm ws (:active-ws w) ids (shuffle (get-in w [:ws-order ws])) k " (.nextInt rng 4) ""
                               " tabs (vec (take k ids))] (segel.main/reconcile-kaj! {:workspace ws :tabs (conj tabs 4242)"
                               " :active (first tabs) :tiled (vec (drop k ids)) :focus (last ids)}))")))
      \R (str "reload " (ctl "(segel.main/reload-config!)"))
      \s (start-real!)
      \S (some-> (pick (keys @reals)) stop-real!)
      \v (some->> (open-layer! (pick (keys layer-specs))) (str "open layer."))
      \V (some-> (pick (keys (live-layers))) quit-layer!)
      \Z (slurp-cycle!)
      \O (overlay-input!)
      \I (idle-check!)
      \+ (output-op! :add)
      \- (output-op! :remove)
      nil)))

(def snap-expr
  (pr-str '(let [w @segel.main/wm
                 u @segel.main/ui-state]
             {:focused (:focused w)
              :ws (:active-ws w)
              :wins (mapv (fn [x] (select-keys x [:id :class :ws :floating])) (vals (:windows w)))
              :order (:ws-order w)
              :fs (:ws-fullscreen w)
              :output (:output w)
              :solved (mapv (fn [x] (select-keys x [:id :x :y :w :h :floating :fullscreen])) (:windows (segel.state/solve-active w)))
              :frames (:frames (segel.core/perf))
              :wp-cpu-bytes (:wp-cpu-bytes (segel.core/perf))
              :raw (mapv :id (segel.core/windows-raw))
              :reserved (segel.core/layer-reserved)
              :overlay (boolean (or (:launcher u) (:winhints u) (:leader-panel u)))
              :error (:error-msg u)})))

(def last-frames (atom nil))

(defn probe-state [{:keys [lines]}]
  (reduce (fn [s l]
            (cond (str/starts-with? l "configure ")
                  (let [[_ w h] (str/split l #" ")]
                    (assoc s :cfg [(parse-long w) (parse-long h)] :fs (str/includes? l "fullscreen")))
                  (= l "kbd enter") (assoc s :kbd true :down #{})
                  (= l "kbd leave") (assoc s :kbd false :down #{})
                  (str/starts-with? l "key ")
                  (let [[_ code st] (str/split l #" ")]
                    (if (= st "1")
                      (update s :down (fnil conj #{}) code)
                      (cond-> (update s :down (fnil disj #{}) code)
                        (not (contains? (:down s) code)) (update :stray (fnil conj []) code))))
                  (str/starts-with? l "ptr button ")
                  (let [[_ _ b st] (str/split l #" ")]
                    (update s :btn (fnil (if (= st "1") conj disj) #{}) b))
                  (= l "ptr leave") (assoc s :btn #{})
                  (str/starts-with? l "error protocol") (assoc s :proto-error l)
                  :else s))
          {} lines))

(defn rect-bad [{:keys [x y w h floating]} [ow oh]]
  (cond (or (nil? w) (nil? h) (<= w 0) (<= h 0)) "zero-size"
        (and (not floating) (or (< x -1) (< y -1) (> (+ x w) (inc ow)) (> (+ y h) (inc oh)))) "offscreen"
        (let [vx (max 0 (- (min (+ x w) ow) (max x 0))) vy (max 0 (- (min (+ y h) oh) (max y 0)))]
          (< (* vx vy) (* 0.25 w h))) "offscreen"
        :else nil))

(defn check [s now]
  (let [{:keys [focused ws wins order solved output fs raw]} s
        by-id (into {} (map (juxt :id identity) wins))
        listed (frequencies (mapcat val order))
        bad (transient [])]
    (when (and focused (not (by-id focused))) (conj! bad ["focus-missing" focused]))
    (when (and focused (by-id focused) (not= ws (:ws (by-id focused)))) (conj! bad ["focus-other-ws" focused (:ws (by-id focused))]))
    (when (and (nil? focused) (some #(= ws (:ws %)) wins)) (conj! bad ["focus-none" ws]))
    (doseq [{:keys [id] :as w} wins]
      (when (not= 1 (get listed id 0)) (conj! bad ["ws-lost" id (get listed id 0)]))
      (when-not (some #{id} (get order (:ws w))) (conj! bad ["ws-order" id (:ws w)])))
    (doseq [id (keys listed)] (when-not (by-id id) (conj! bad ["ws-ghost" id])))
    (doseq [{:keys [id] :as r} solved]
      (when-not (by-id id) (conj! bad ["layout-ghost" id]))
      (when (< 1 (count (filter #(= id (:id %)) solved))) (conj! bad ["layout-duplicate" id]))
      (when-let [why (rect-bad r (or output [1600 1000]))] (conj! bad [why id (select-keys r [:x :y :w :h])]))
      (when (and (by-id id) (not= ws (:ws (by-id id)))) (conj! bad ["visible-other-ws" id])))
    (when (not= (set raw) (set (keys by-id))) (conj! bad ["zig-clj-split" (sort raw) (sort (keys by-id))]))
    (when-let [{:keys [id ws got]} @moves]
      (when (and (by-id id) (not= ws got)) (conj! bad ["move-failed" id ws got])))
    (let [classes (set (map :class wins))]
      (doseq [[n {:keys [class dead-at born exit] :as pr}] @probes
              :let [st (probe-state pr)]]
        (when (and (not dead-at) (:cfg st) (> (- now born) 1500) (not (classes class))) (conj! bad ["client-unmapped" class]))
        (when (and dead-at (> (- now dead-at) 1500) (classes class)) (conj! bad ["window-leak" class]))
        (when (:proto-error st) (conj! bad ["protocol-error" class (:proto-error st)]))
        ;; Every finger and button is up at the end of a click or a replayed log.
        (when (and (not dead-at) (seq (:btn st)) (> (- now @last-pointer) 2000))
          (conj! bad ["button-stuck" class (sort (:btn st))]))
        (when (and strict (seq (:stray st))) (conj! bad ["stray-release" class (:stray st)]))
        (when (and (not dead-at) (:kbd st) (> (- now (or (:acted @last-frames) 0)) 600)
                   (not= class (:class (by-id focused))))
          (conj! bad ["keyboard-elsewhere" class :focus focused]))
        (when-let [w (some #(when (= class (:class %)) %) wins)]
          (let [r (some #(when (= (:id w) (:id %)) %) solved)
                vfs (boolean (or (:fullscreen r) (= (:id w) (get fs ws))))]
            (when (and r (not (:floating r)) (:cfg st) (pos? (first (:cfg st)))
                       (> (- now (or (:acted @last-frames) 0)) 1000)
                       (or (> (Math/abs (- (first (:cfg st)) (:w r))) 2) (> (Math/abs (- (second (:cfg st)) (:h r))) 2)))
              (conj! bad ["size-mismatch" class (:cfg st) [(:w r) (:h r)]]))
            (when (and r (> (- now (or (:acted @last-frames) 0)) 1000) (not= vfs (boolean (:fs st))))
              (conj! bad ["fullscreen-mismatch" class vfs (boolean (:fs st))])))))
      (when-let [{:keys [ch before focus class overlay at]} @typed]
        (when (> (- now at) 400)
          (let [got (for [[n v] @probes
                          :let [old (get before n)]
                          :when (and old (some #(= (str "key " (keycode ch) " 1") %) (drop old (:lines v))))]
                      (:class v))
                want (when (and (not overlay) class (class->probe class)) class)]
            (when (and (not (map? focus)) (not (map? class)) (not (map? overlay))
                       (not= (set got) (if want #{want} #{})))
              (log! "misrouted" (pr-str (dissoc @typed :before)))
              (conj! bad ["input-misrouted" ch :focus focus :want want :got (vec got)]))
            (reset! typed nil)))))
    (doseq [at [probes layers]
            [_ {:keys [class exit dead-at expect-signal lines]}] @at]
      ;; A client that dies of a signal nobody sent it crashed, as slurp did with 139 in a reused slot.
      (when (and dead-at exit (> exit 128) (not expect-signal) (not @stopping))
        (conj! bad ["client-crash" class exit (signal-name exit)]))
      (when-let [l (some #(when (str/starts-with? % "ptr motion-no-enter") %) lines)]
        (conj! bad ["motion-before-enter" class l]))
      (when (= at layers)
        (when-let [l (some #(when (str/starts-with? % "error protocol") %) lines)]
          (conj! bad ["protocol-error" class l]))))
    ;; Tiles stay out of what top HUDs and bars reserve.
    (when-let [[top right bottom left] (when (= 1 @outputs) (:reserved s))]
      (let [[ow oh] (or output [1600 1000])]
        (doseq [{:keys [id x y w h floating fullscreen]} solved
                :when (and (not floating) (not fullscreen) (not= id (get fs ws)) x y w h)
                :when (or (< y (dec top)) (< x (dec left)) (> (+ x w) (inc (- ow right))) (> (+ y h) (inc (- oh bottom))))]
          (conj! bad ["exclusive-overlap" id [x y w h] :reserved [top right bottom left]]))))
    (doseq [b @sticky-bad] (conj! bad b))
    (when (:error s) (conj! bad ["segel-error" (:error s)]))
    (when (and (pos? (or (:frames s) 0)) (pos? (or (:wp-cpu-bytes s) 0)))
      (conj! bad ["wp-cpu-leak" (:wp-cpu-bytes s)]))
    (when-let [spid (when @segel (.pid ^Process (:proc @segel)))]
      (let [fds (try (.listFiles (java.io.File. (str "/proc/" spid "/fd"))) (catch Exception _ nil))
            buf-fds (count (filter (fn [f]
                                     (let [t (try (str (java.nio.file.Files/readSymbolicLink (.toPath f))) (catch Exception _ ""))]
                                       (or (str/includes? t "dmabuf") (str/includes? t "memfd"))))
                                   (or fds [])))
            limit (+ 48 (* 8 (max 1 (count (:wins s)))))]
        (when (> buf-fds limit)
          (conj! bad ["fd-leak" buf-fds :limit limit :wins (count (:wins s))]))))
    (persistent! bad)))

(def screen-lock (Object.))
(def last-screen (atom nil))
(def last-action (atom "start"))
(def last-bad (atom []))

(defn draw! []
  (locking screen-lock
    (let [now (System/currentTimeMillis)
          alive (and @segel (p/alive? @segel))
          s (when alive (ctl snap-expr))
          lines (transient [])]
      (cond
        (not alive)
        (let [ex @segel-exit]
          (conj! lines (str "SEGEL DOWN exit=" ex " " (or (signal-name ex) "")))
          (doseq [l (take-last 6 (str/split-lines (str (try (slurp (str root "/segel.err")) (catch Exception _ "")))))]
            (conj! lines (str "  err: " (subs l 0 (min 130 (count l)))))))
        (:ctl-error s) (conj! lines (str "SEGEL HUNG ctl=" (:ctl-error s)))
        (not (map? s)) (conj! lines (str "SEGEL HUNG reply=" (pr-str s)))
        :else
        (let [{:keys [frames]} s
              prev @last-frames
              stalled (and prev (not @idling) (pos? @outputs) (= frames (:frames prev)) (> (- now (:at prev)) 1500))]
          (when (or (nil? prev) (not= frames (:frames prev))) (swap! last-frames assoc :frames frames :at now))
          (conj! lines (str "SEGEL UP" (when stalled " STALLED") " outputs=" @outputs " ws=" (:ws s) " focus=" (:focused s)
                            " windows=" (count (:wins s)) " probes=" (count (live-probes)) " reals=" (count @reals)
                            " overlay=" (:overlay s)))
          (when stalled (conj! lines (str "BAD frames-stalled " frames)))
          (let [bad (check s now)]
            (reset! last-bad bad)
            (doseq [b bad] (conj! lines (str "BAD " (str/join " " (map pr-str b))))))
          (conj! lines (str "REACH " (str/join " " (map (fn [[k n]] (str (name k) "=" n)) @reach))
                            " layers=" (count (live-layers))))
          (doseq [{:keys [id x y w h floating fullscreen]} (take 14 (:solved s))
                  :let [cls (:class (some #(when (= id (:id %)) %) (:wins s)))]]
            (conj! lines (str "  win " id " " cls " " w "x" h "+" x "+" y
                              (if floating " float" "") (if fullscreen " fs" ""))))))
      (conj! lines (str "ACT " @last-action))
      (let [out (persistent! lines)]
        (when (not= out @last-screen)
          (reset! last-screen out)
          (when (some #(str/starts-with? % "BAD") out) (log! "screen" (pr-str out)))
          (print (str "\u001b[H\u001b[2J" (str/join "\r\n" out) "\r\n"))
          (flush))))))

(def stopping (atom false))

(defn cleanup! []
  (reset! stopping true)
  (doseq [id (keys @reals)] (try (stop-real! id) (catch Exception _ nil)))
  (doseq [[_ {:keys [proc]}] (concat @probes @layers)] (try (kill-tree! proc) (catch Exception _ nil)))
  (when @vkbd (try (kill-tree! @vkbd) (catch Exception _ nil)))
  (when @segel (try (kill-tree! @segel) (catch Exception _ nil))))

(defn -main []
  (setup-dirs!)
  (.addShutdownHook (Runtime/getRuntime) (Thread. ^Runnable cleanup!))
  (p/shell {:in :inherit :out :inherit :err :string :continue true} "stty" "raw" "-echo")
  (start-segel!)
  (log! "vkbd" (start-vkbd!))
  (log! "segel up" (pr-str (ctl "(segel.core/output-size)")))
  (future (loop [] (Thread/sleep 1000) (try (draw!) (catch Exception e (log! "draw" (ex-message e)))) (recur)))
  (draw!)
  (let [in System/in]
    (loop []
      (let [b (.read in)]
        (when (>= b 0)
          (let [k (char b)
                r (try (act! k) (catch Exception e (log! "act" k (ex-message e)) (str "error " (ex-message e))))]
            (log! "key" (pr-str k) "->" (pr-str r))
            (reset! last-action (str k " " (let [r (str r)] (subs r 0 (min 90 (count r))))))
            (reset! last-screen nil)
            (swap! last-frames assoc :acted (System/currentTimeMillis))
            (Thread/sleep 100)
            (try (draw!) (catch Exception e (log! "draw" (ex-message e))))
            (recur)))))))

(-main)
