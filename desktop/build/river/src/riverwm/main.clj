(ns riverwm.main
  "river's window manager: connects as river's window-management client, folds
  events through riverwm.policy and carries out its requests and effects."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [riverwm.input :as input]
            [riverwm.policy :as policy]
            [riverwm.wire :as wire]))

(defn- log [& xs] (binding [*out* *err*] (apply println "riverwm:" xs)))

(defn protocol-paths
  "wayland.xml and river's window-management and xkb-bindings XML, from
  RIVERWM_PROTOCOLS, else beside RIVER (or river on PATH) and the libwayland it links."
  []
  (if-let [env (not-empty (System/getenv "RIVERWM_PROTOCOLS"))]
    (str/split env #":")
    (let [bin (str (fs/real-path (or (System/getenv "RIVER") (fs/which "river"))))
          share (str (fs/parent (fs/parent bin)) "/share/river-protocols/stable/")
          lib (second (re-find #"=> (\S+)/lib/libwayland-server" (:out (p/sh "ldd" bin))))]
      [(str lib "/share/wayland/wayland.xml")
       (str share "river-window-management-v1.xml")
       (str share "river-xkb-bindings-v1.xml")
       (str share "river-layer-shell-v1.xml")
       (str share "river-input-management-v1.xml")
       (str share "river-libinput-config-v1.xml")])))

(defn- runtime-file [name]
  (str (or (System/getenv "RIVERWM_STATE_DIR") (System/getenv "XDG_RUNTIME_DIR") "/tmp") "/" name))

(defn- dump-state!
  "What riverwm-state.edn shows other programs, such as the launcher and the checks."
  [state]
  (spit (runtime-file "riverwm-state.edn")
        (pr-str {:ws (:ws state) :focused-app (:focused-app state)
                 :windows (vec (for [w (:order state) :let [m (get-in state [:windows w])]]
                                 (select-keys m [:app-id :title :ws :visible? :fullscreen? :proposed])))})))

;; ---- effects ----

(defn spawn! [cmd]
  (let [cmd (str/replace cmd #"^~" (str (fs/home)))]
    (p/process {:out :discard :err :discard} "setsid" "-f" "sh" "-c" cmd)))

(defn kanata-layer
  "kanata's layer for APP-ID: remap.edn's :apps, whose app names are kanata's layers."
  [app-id]
  (let [f (str (or (System/getenv "XDG_CONFIG_HOME") (str (fs/home) "/.config")) "/keybindings/remap.edn")]
    (name (get (try (:apps (edn/read-string (slurp f))) (catch Exception _ {})) app-id :base))))

;; keyway (T259) when its socket exists, which looks the app up itself; else kanata.
(defn tell-kanata! [app-id]
  (future
    (if (fs/exists? (or (System/getenv "KEYWAY_SOCKET") "/run/keyway.sock"))
      (let [{:keys [exit err]} (p/sh {:continue true} "keyway" "focus" (str app-id))]
        (when-not (zero? exit) (log "keyway:" err)))
      (try (with-open [s (java.net.Socket. "127.0.0.1" 7333)]
             (doto (.getOutputStream s)
               (.write (.getBytes (str (json/generate-string {:ChangeLayer {:new (kanata-layer app-id)}}) "\n")))
               (.flush)))
           (catch Exception e (log "kanata:" (ex-message e)))))))

(defn remember-file
  "Where the :remember windows' workspace outlives riverwm (a restart, a reboot)."
  []
  (str (or (System/getenv "XDG_STATE_HOME") (str (fs/home) "/.local/state")) "/river/remember.edn"))

(defn remembered []
  (try (:workspace (edn/read-string (slurp (remember-file)))) (catch Exception _ nil)))

(defn effect! [[kind a]]
  (case kind
    :remember (do (fs/create-dirs (fs/parent (remember-file)))
                  (spit (remember-file) (pr-str {:workspace a})))
    :spawn (spawn! a)
    :focused-app (do (spit (runtime-file "riverwm-focus") (str a))
                     (when-not (System/getenv "RIVERWM_NO_KANATA") (tell-kanata! a)))
    :log (log a)
    (log "unknown effect" kind)))

;; ---- loop ----

(def stats (atom {:manage [] :render []}))

(defn- record! [k t0]
  (let [ms (/ (- (System/nanoTime) t0) 1e6)
        s (swap! stats update k #(conj (if (>= (count %) 2000) (subvec % 1000) %) ms))]
    (when (zero? (mod (+ (count (:manage s)) (count (:render s))) 10))
      (spit (runtime-file "riverwm-stats.edn") (pr-str s)))))

(defn- send-all! [conn state wm reqs]
  (doseq [[obj & r] reqs
          :let [obj (case obj :seat (:seat state) :wm wm obj)]
          :when obj]
    (apply wire/request! conn obj r)))

(defn- ensure-nodes [conn state]
  (reduce (fn [s [w {:keys [node]}]] (if node s (assoc-in s [:windows w :node] (wire/request! conn w "get_node"))))
          state (:windows state)))

(defn- ensure-bindings
  "Create and enable the configured key bindings once a seat exists."
  [conn state xkb]
  (if (or (:bound? state) (not (:seat state)) (not xkb))
    state
    (let [made (for [{:keys [keys action release]} (:binds (:config state))
                     :let [{:keys [keysym modifiers]} (policy/parse-chord keys)
                           id (wire/request! conn xkb "get_xkb_binding" (:seat state) keysym modifiers)]]
                 (do (wire/request! conn id "enable") [id {:action action :release release :keys keys}]))]
      (assoc state :bound? true :bindings (into {} made)))))

(defn- ensure-layer-shell
  "Bind Dusk's layer surfaces (wallpaper, toasts, launcher) to the output: river
  maps layer surfaces only once the window manager names a default output."
  [conn state layer-shell]
  (if (or (:layer-output state) (not layer-shell) (not (:output-id state)))
    state
    (let [lo (wire/request! conn layer-shell "get_output" (:output-id state))]
      (wire/request! conn lo "set_default")
      (assoc state :layer-output lo))))

(defn run [config]
  (let [ifaces (apply merge (map wire/parse-protocol (protocol-paths)))
        conn (wire/connect (str (System/getenv "XDG_RUNTIME_DIR") "/" (System/getenv "WAYLAND_DISPLAY")) ifaces)
        registry (wire/request! conn 1 "get_registry")]
    (loop [state (policy/initial-state config (remembered)) wm nil xkb nil]
      (let [[id iface ev vals :as e] (wire/next-event! conn)
            t0 (System/nanoTime)]
        (case [iface ev]
          ["wl_registry" "global"]
          (let [[name interface version] vals]
            (case interface
              "river_window_manager_v1" (recur state (wire/request! conn registry "bind" name interface (min 5 version)) xkb)
              "river_xkb_bindings_v1" (recur state wm (wire/request! conn registry "bind" name interface (min 3 version)))
              "river_layer_shell_v1" (recur (assoc state :layer-shell (wire/request! conn registry "bind" name interface 1)) wm xkb)
              ("river_input_manager_v1" "river_libinput_config_v1")
              (do (wire/request! conn registry "bind" name interface (min 2 version)) (recur state wm xkb))
              (recur state wm xkb)))

          ["wl_display" "error"] (throw (ex-info (str "protocol error: " (pr-str vals)) {:vals vals}))
          ["river_window_manager_v1" "unavailable"] (throw (ex-info "another window manager is running" {}))
          ["river_window_manager_v1" "finished"] nil

          ["river_xkb_binding_v1" "released"]
          (do (when-let [cmd (get-in state [:bindings id :release])] (effect! [:spawn cmd]))
              (recur state wm xkb))

          ["river_window_manager_v1" "manage_start"]
          (let [state (as-> state s (ensure-nodes conn s) (ensure-bindings conn s xkb) (ensure-layer-shell conn s (:layer-shell s)))
                [state reqs effs] (policy/manage state)]
            (send-all! conn state wm reqs)
            (wire/request! conn wm "manage_finish")
            (wire/flush! conn)
            (record! :manage t0)
            (run! effect! effs)
            (dump-state! state)
            (recur state wm xkb))

          ["river_window_manager_v1" "render_start"]
          (do (send-all! conn state wm (policy/render state))
              (wire/request! conn wm "render_finish")
              (wire/flush! conn)
              (record! :render t0)
              (recur state wm xkb))

          ["river_window_v1" "closed"]
          (let [node (get-in state [:windows id :node])]
            (when node (wire/request! conn node "destroy") (wire/forget! conn node))
            (wire/request! conn id "destroy")
            (wire/forget! conn id)
            (recur (policy/event state e) wm xkb))

          (do (when (re-find #"^river_(input|libinput)_" (str iface)) (input/event! conn (:input config) e))
              (recur (policy/event state e) wm xkb)))))))

(defn config-path []
  (or (System/getenv "RIVERWM_CONFIG")
      (str (or (System/getenv "XDG_CONFIG_HOME") (str (fs/home) "/.config")) "/river/wm.edn")))

(defn -main [& _]
  (spit "/proc/self/comm" "riverwm")
  (run (edn/read-string (slurp (config-path)))))
