;; Kaj outlives a segel restart with its windows back. A segel restart closes
;; every Wayland connection, Kaj's too, while Kaj's shells keep running; Kaj then
;; reconnects to the next segel on the same display and opens a window per pane again.
;; Headless segels and a kaj in a scratch runtime dir; never the user's session.
;;
;; Promises: after segel A stops and segel B listens on the same display, `kaj status`
;; says wayland:true again, B lists a dev.engstrand.KajPane window for each pane, each
;; pane is the same shell process, and its scrollback reads back unchanged.
;;
;; Usage: KAJ_BIN=zig-out/bin/kaj [SEGEL_BIN=segel] snabb test/segel_restart_e2e.bb
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[cheshire.core :as json]
         '[clojure.string :as str])
(import '[java.util Base64])

(def kaj (str (fs/canonicalize (or (System/getenv "KAJ_BIN") "zig-out/bin/kaj"))))
(def segel (or (System/getenv "SEGEL_BIN") (str (fs/which "segel"))))
(def tmp (str (fs/create-temp-dir {:prefix "kaj-segel-restart-"})))
(def rt (str tmp "/run"))
(def segel-sock (str tmp "/segel.sock"))
(def failures (atom []))
(defn gate! [ok? what & [detail]]
  (println (if ok? "  ok  " "  FAIL") what (if (and detail (not ok?)) (str ": " detail) ""))
  (when-not ok? (swap! failures conj what)))

(load-file (str (fs/parent *file*) "/events.clj"))

(def base
  (-> (into {} (System/getenv))
      (dissoc "WAYLAND_DISPLAY" "DISPLAY" "SWAYSOCK" "SEGEL_SOCKET" "SGTG2_SOCKET" "KAJ_SOCKET" "KAJ_PANE" "KAJ_PROFILE")
      (assoc "XDG_RUNTIME_DIR" rt "XDG_CONFIG_HOME" (str tmp "/cfg") "XDG_STATE_HOME" (str tmp "/state")
             "HOME" (str tmp "/home") "RODER_SOCKET" (str tmp "/roder.sock")
             "SEGEL_LISTEN_SOCKET" segel-sock "SEGEL_NO_AUTOSTART" "1"
             "DBUS_SESSION_BUS_ADDRESS" (str "unix:path=" tmp "/no-bus"))))
(doseq [d [rt (str tmp "/cfg") (str tmp "/state") (str tmp "/home")]] (fs/create-dirs d))
(fs/set-posix-file-permissions rt "rwx------")

(defn start-segel!
  "Starts a headless segel and returns once it prints its ready line (its ctl socket
  listens by then), subscribed to its events so a wait sees every window it maps."
  []
  (let [proc (p/process [segel "--headless"] {:env base :out :pipe :err :pipe})
        out (line-watch (:out proc))
        err (line-watch (:err proc))
        display (or (some-> (await-line err #"WAYLAND_DISPLAY=(\S+)" hang-ms) second)
                    (some-> (await-line out #"WAYLAND_DISPLAY=(\S+)" 0) second))
        [ch events] (when display (unix-lines segel-sock ":subscribe"))]
    (when events (await-line events #":subscribed" hang-ms))
    {:proc proc :display display :ch ch :events events
     :log #(str (lines-text out) "\n" (lines-text err))}))

(defn stop! [proc]
  (p/destroy-tree proc)
  (deref proc hang-ms nil))

(def segel-a (start-segel!))
(def kenv (assoc base "WAYLAND_DISPLAY" (str rt "/" (:display segel-a)) "SEGEL_SOCKET" segel-sock
                 "KAJ_SOCKET" (str tmp "/kaj.sock") "KAJ_SHELL" "/bin/sh"))
(defn kctl [& args]
  (let [r (apply p/sh {:env kenv :continue true} kaj "ctl" args)]
    (when (zero? (:exit r)) (json/parse-string (:out r) true))))
(defn read-pane [id] (:out (p/sh {:env kenv :continue true} kaj "ctl" "read" (str id) "5000")))
(defn b64 [^String s] (.encodeToString (Base64/getEncoder) (.getBytes s "UTF-8")))
(defn await-text
  "Blocks until pane ID shows S (kaj holds the reply until it does), then reads it."
  [id s]
  (when (:ok (kctl "wait" (str hang-ms) "text" (str id) (b64 s)))
    (read-pane id)))
(defn await-wayland [up?] (:ok (kctl "wait" (str hang-ms) "wayland" (if up? "1" "0"))))
(defn shell-pid
  "Asks the pane's shell for its pid; the $((1+1)) keeps the answer apart from the echoed command."
  [id tag]
  (kctl "input" (str id) (b64 (prompt-cmd (str "echo " tag "=$((1+1))=$$=") tag)))
  (some->> (await-text id (str "<" tag ">")) (re-find (re-pattern (str tag "=2=(\\d+)="))) second))
(defn kaj-windows []
  (->> (json/parse-string (:out (p/sh {:env kenv :continue true} segel "ctl" "[:hyprctl \"clients\"]")) true)
       (filter #(= "dev.engstrand.KajPane" (:class %)))))
(defn await-windows
  "Checks segel's window list now and after each event it sends, until it shows N Kaj panes."
  [sg n]
  (await-check (:events sg) #(= n (count (kaj-windows))) hang-ms))

(def kp (p/process [kaj "server"] {:env kenv :out :inherit :err :pipe}))
(def kaj-log (line-watch (:err kp)))
(def segel-b (atom nil))

(try
  (gate! (:events segel-a) "segel A starts" ((:log segel-a)))
  (gate! (and (await-line kaj-log #"kaj: listening" hang-ms) (await-wayland true)) "kaj connects to segel A" (lines-text kaj-log))
  (let [p1 (-> (kctl "status") :tabs first :id)
        p2 (:pane_id (kctl "tab.new"))
        ;; A window resizes its pane as it maps, and the shell redraws its prompt for that:
        ;; take the text to compare only after both have.
        shown (await-windows segel-a 2)
        _ (kctl "wait" (str hang-ms) "settled")
        _ (kctl "input" (str p1) (b64 "i=0; while [ $i -lt 90 ]; do echo row-$i; i=$((i+1)); done\r"))
        _ (await-text p1 "row-89")
        sh1 (shell-pid p1 "a1")
        sh2 (shell-pid p2 "a2")
        text1 (read-pane p1)]
    (gate! (= "connected" (:wayland_state (kctl "status"))) "status says connected")
    (gate! shown "segel A shows both Kaj panes" (pr-str (kaj-windows)))

    (stop! (:proc segel-a))
    (gate! (await-wayland false) "kaj notices segel A is gone and keeps answering")
    (gate! (= "disconnected" (:wayland_state (kctl "status"))) "status says disconnected, not headless")
    (gate! (= text1 (read-pane p1)) "pane 1 is unchanged while no compositor runs")

    (reset! segel-b (start-segel!))
    (gate! (= (:display segel-a) (:display @segel-b)) "segel B listens on the same display"
           (str (:display segel-a) " vs " (:display @segel-b)))
    (gate! (await-wayland true) "kaj reconnects to segel B" (lines-text kaj-log))
    (gate! (await-windows @segel-b 2) "segel B shows both Kaj panes again" (pr-str (kaj-windows)))
    (gate! (= (str/trimr text1) (str/trimr (first (str/split (read-pane p1) #"b1=")))) "pane 1 scrollback reads back unchanged")
    (gate! (= sh1 (shell-pid p1 "b1")) "pane 1 is the same shell process")
    (gate! (= sh2 (shell-pid p2 "b2")) "pane 2 is the same shell process"))
  (catch Exception e (gate! false (str "exception: " (ex-message e))))
  (finally
    (stop! kp)
    (some-> @segel-b :proc stop!)
    (stop! (:proc segel-a))
    (fs/delete-tree tmp)))

(if (seq @failures)
  (do (println "KAJ-SEGEL-RESTART-E2E FAIL:" (count @failures)) (System/exit 1))
  (println "KAJ-SEGEL-RESTART-E2E OK"))
