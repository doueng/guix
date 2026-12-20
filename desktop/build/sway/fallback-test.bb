#!/usr/bin/env snabb
;; Pins the recovery path of the sway fallback session: Cmd+Return must open a
;; terminal even when segel, Kaj and the stowed ~/.local/bin scripts are broken.
;; It presses the chord in a headless sway that loads the real config, so a
;; renamed $mod, a shadowing binding or a terminal that cannot start all fail.
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[cheshire.core :as json]
         '[clojure.string :as str])
(import '[java.net UnixDomainSocketAddress]
        '[java.nio ByteBuffer ByteOrder]
        '[java.nio.channels SocketChannel])

;; Whatever the binding spawns (a terminal, or a Kaj server with restored panes
;; in a regression) dies with this PID namespace instead of outliving the test.
(when (and (not= "1" (System/getenv "SWAY_FALLBACK_NS")) (fs/which "unshare"))
  (System/exit (:exit @(p/process ["unshare" "--user" "--map-current-user" "--pid" "--fork"
                                   "--mount-proc" "--kill-child" "snabb" (str (fs/real-path *file*))]
                                  {:inherit true :extra-env {"SWAY_FALLBACK_NS" "1"}}))))

(def root (str (fs/parent (fs/parent (fs/parent (fs/parent (fs/real-path *file*)))))))
(def config (str root "/desktop/configs/sway/config"))
(def terminal-app-id "com.mitchellh.ghostty")

(def failures (atom 0))
(defn ok [pass? what]
  (println (if pass? "PASS" "FAIL") what)
  (when-not pass? (swap! failures inc)))

(defn variables [lines]
  (into {} (keep #(when-let [[_ k v] (re-matches #"set\s+(\$\S+)\s+(\S+)" %)] [k v])) lines))

(defn bindings [lines]
  (let [vars (variables lines)]
    (into {} (keep #(when-let [[_ chord cmd] (re-matches #"bindsym\s+(\S+)\s+(.*)" %)]
                      [(reduce-kv str/replace chord vars) cmd]))
          lines)))


(defn windows [env]
  (->> (json/parse-string (:out (p/sh ["swaymsg" "-t" "get_tree"] {:env env})) true)
       (tree-seq map? #(concat (:nodes %) (:floating_nodes %)))
       (keep :app_id)))

;; swaymsg block-buffers `subscribe` into a pipe, so events are read from the
;; i3-ipc socket itself: "i3-ipc", little-endian length and type, JSON payload.
(defn ipc-send! [^SocketChannel ch type ^String payload]
  (let [body (.getBytes payload "UTF-8")
        buf (doto (ByteBuffer/allocate (+ 14 (alength body))) (.order ByteOrder/LITTLE_ENDIAN)
              (.put (.getBytes "i3-ipc" "US-ASCII")) (.putInt (alength body)) (.putInt type) (.put body) (.flip))]
    (while (.hasRemaining buf) (.write ch buf))))

(defn ipc-read! [^SocketChannel ch]
  (let [fill (fn [n] (let [b (ByteBuffer/allocate n)]
                       (while (.hasRemaining b) (when (neg? (.read ch b)) (throw (ex-info "sway closed IPC" {}))))
                       (doto b (.flip) (.order ByteOrder/LITTLE_ENDIAN))))
        head (fill 14)
        len (.getInt head 6)]
    (json/parse-string (String. (.array ^ByteBuffer (fill len)) "UTF-8") true)))

(defn window-events [sock]
  (let [ch (SocketChannel/open (UnixDomainSocketAddress/of ^String sock))]
    (ipc-send! ch 2 "[\"window\"]")
    (ipc-read! ch)
    {:channel ch :events (repeatedly #(ipc-read! ch))}))

(defn within [ms f]
  (deref (future (f)) ms nil))

(defn live! []
  ;; Own runtime, state dir and session bus: sway's socket, the terminal's
  ;; single-instance D-Bus lookup and any checkpoint a spawned program writes
  ;; can never reach the person's live session.
  (let [dir (str (fs/create-temp-dir {:prefix "sway-fallback-"}))
        rt (str dir "/run")
        cfg (str dir "/config")
        ;; Startup execs (polkit agent, Kaj autostart) are dropped so any window
        ;; that appears can only come from the key press.
        ready (str dir "/ready")
        _ (fs/create-dirs rt)
        _ (p/sh "mkfifo" ready)
        ;; sway runs this exec once its sockets exist, so reading the FIFO is the
        ;; readiness signal and names the sockets without guessing wayland-N.
        _ (spit cfg (str (str/join "\n" (remove #(re-find #"^exec\s" %) (str/split-lines (slurp config))))
                         "\nexec printf '%s %s\\n' \"$WAYLAND_DISPLAY\" \"$SWAYSOCK\" > " ready "\n"))
        _ (fs/set-posix-file-permissions rt "rwx------")
        base (-> (apply dissoc (into {} (System/getenv))
                        ["WAYLAND_DISPLAY" "SWAYSOCK" "DISPLAY" "SEGEL_SOCKET" "DBUS_SESSION_BUS_ADDRESS"])
                 (assoc "XDG_RUNTIME_DIR" rt "XDG_STATE_HOME" (str dir "/state") "WLR_BACKENDS" "headless" "WLR_LIBINPUT_NO_DEVICES" "1"))
        ;; GTK terminals need a session bus; this one activates nothing, so no second
        ;; xdg-desktop-portal can take the person's document mount over.
        _ (spit (str dir "/bus.conf")
                (str "<busconfig><type>session</type><listen>unix:tmpdir=" dir "</listen><auth>EXTERNAL</auth>"
                     "<policy context=\"default\"><allow send_destination=\"*\" eavesdrop=\"true\"/>"
                     "<allow eavesdrop=\"true\"/><allow own=\"*\"/></policy></busconfig>"))
        sway (p/process ["dbus-run-session" (str "--config-file=" dir "/bus.conf") "--" "sway" "-c" cfg]
                        {:env base :out (str dir "/sway.log") :err :out})]
    (try
      (let [[wl sock] (some-> (within 15000 #(slurp ready)) str/trim (str/split #" "))
            env (assoc base "SWAYSOCK" sock "WAYLAND_DISPLAY" wl)]
        (ok (and sock wl) (str "headless sway started with the fallback config (" dir ")"))
        (when (and sock wl)
          (ok (empty? (windows env)) "no window exists before the key press")
          (let [{:keys [channel events]} (window-events sock)
                seen (atom [])
                hit (future (some #(let [id (get-in % [:container :app_id])]
                                     (swap! seen conj id)
                                     (= terminal-app-id id))
                                  events))]
            (p/sh ["wtype" "-M" "logo" "-k" "Return" "-m" "logo"] {:env env})
            (ok (deref hit 15000 false)
                (str "Cmd+Return (logo+Return) opened " terminal-app-id ", window events: " (pr-str (distinct @seen))))
            (.close ^SocketChannel channel))))
      (finally
        (p/destroy-tree sway)
        (deref sway 5000 nil)
        (fs/delete-tree dir)))))

(let [lines (map str/trim (str/split-lines (slurp config)))
      b (bindings lines)
      cmd (get b "Mod4+Return")]
  (ok (= "Mod4" (get (variables lines) "$mod")) "$mod is Mod4, the Super key that Cmd sends")
  (ok (some-> cmd (str/starts-with? "exec ")) (str "Mod4+Return execs a command: " (pr-str cmd)))
  ;; A bare name resolves on the Guix profile PATH; ~/ or kaj would make recovery
  ;; depend on the stow links or the multiplexer that may be what broke.
  (ok (and cmd (not (re-find #"~|\$HOME|/\.local/|kaj|mux-terminal" cmd)))
      "Mod4+Return does not depend on ~/.local scripts or Kaj")
  (live!))

(if (pos? @failures)
  (do (println "FAILED:" @failures) (System/exit 1))
  (println "sway fallback test passed"))
