(ns dusk.session
  "The desktop helpers that run inside Dusk's bb process instead of as their
  own: one reader of Hyprland's event socket switches kanata's layer for the
  focused app (desktop/bin/hyprkan) and shows the leader submap's which-key
  panel (desktop/bin/keyleader), and the Cmd+Space launcher (desktop/bin/palette)
  opens from here. The scripts stay the single source of their behaviour; this
  loads them as libraries."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]))

(def bin
  "desktop/bin beside this file's checkout."
  (str (fs/normalize (fs/path (fs/parent (fs/real-path *file*)) ".." ".." "bin"))))

(defn- log [& xs] (binding [*out* *err*] (apply println "dusk(session):" xs)))

(defn effects
  "What one line of Hyprland's event socket asks for: [:focus class] when the
  focused window changes, [:submap name] when the submap does (\"\" is the
  default one)."
  [line]
  (or (when-let [[_ class] (re-matches #"activewindow>>([^,]*),.*" line)] [[:focus class]])
      (when-let [[_ name] (re-matches #"submap>>(.*)" line)] [[:submap name]])
      []))

(defonce ^:private loaded (atom #{}))

(defn load-script!
  "Load desktop/bin/NAME once as a library (its own main does not run)."
  [name]
  (locking loaded
    (when-not (@loaded name)
      (load-file (str bin "/" name))
      (swap! loaded conj name))))

(defn- resolve! [script sym]
  (load-script! script)
  @(requiring-resolve sym))

(defn apply-effect!
  "Carry out one effect. SHOW-PANEL! takes the which-key panel, or nil to hide it."
  [show-panel! [kind arg]]
  (case kind
    :focus ((resolve! "hyprkan" 'hyprkan/focus!) arg)
    :submap (show-panel! ((resolve! "keyleader" 'keyleader/submap-panel)
                          ((resolve! "keyleader" 'keyleader/load-grammar)) arg))))

(defn- event-socket []
  (str (System/getenv "XDG_RUNTIME_DIR") "/hypr/" (System/getenv "HYPRLAND_INSTANCE_SIGNATURE") "/.socket2.sock"))

(defonce ^:private follower (atom nil))

(defn- name-process!
  "earlyoom prefers to kill processes named bb (modules/engstrand/system/asahi.scm).
  Killed, this process would leave kanata on the last app's layer, so after a
  terminal Cmd+T and Cmd+W would do nothing in Chrome. Under its own name it is
  ranked by its memory instead."
  []
  (try (spit (str "/proc/" (.pid (java.lang.ProcessHandle/current)) "/comm") "dusk-bb")
       (catch Exception e (log "cannot rename process:" (ex-message e)))))

(defn follow!
  "Start the one follower of Hyprland's events, unless it runs already or
  this session has no Hyprland. It reconnects after a second when the socket drops."
  [show-panel!]
  (when (and (System/getenv "HYPRLAND_INSTANCE_SIGNATURE") (nil? @follower))
    (name-process!)
    (reset! follower
            (doto (Thread.
                   ^Runnable
                   (fn []
                     (try (apply-effect! show-panel! [:focus ((resolve! "hyprkan" 'hyprkan/active-class))])
                          (catch Exception e (log "first focus:" (ex-message e))))
                     (loop []
                       (try
                         (with-open [ch (java.nio.channels.SocketChannel/open
                                         (java.net.UnixDomainSocketAddress/of ^String (event-socket)))
                                     r (java.io.BufferedReader.
                                        (java.io.InputStreamReader. (java.nio.channels.Channels/newInputStream ch)))]
                           (doseq [line (line-seq r) e (effects line)]
                             (try (apply-effect! show-panel! e)
                                  (catch Exception ex (log (first e) (ex-message ex))))))
                         (catch Exception e (log "reconnecting:" (ex-message e))))
                       (Thread/sleep 1000)
                       (recur)))
                   "hypr-events")
              (.setDaemon true)
              (.start)))))

(defn open-launcher!
  "Open the Cmd+Space launcher, off the caller's thread: it asks Dusk to draw
  its list and waits for the choice."
  []
  (future
    (try ((resolve! "palette" 'palette/open!))
         (catch Exception e (log "launcher:" (ex-message e))))))
