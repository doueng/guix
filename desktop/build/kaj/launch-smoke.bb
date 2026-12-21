#!/usr/bin/env snabb
;; Kaj launch smoke: Kaj opens only when `kaj server` reaches a compositor over Wayland.
;;   snabb desktop/build/kaj/launch-smoke.bb [--kaj BIN] [--segel BIN]
;;     starts a headless segel and `kaj server` in a scratch runtime dir (never the user's) and
;;     requires a Wayland roundtrip with wl_compositor and xdg_wm_base, segel holding
;;     wayland-N.lock (else other compositors unlink its socket), `kaj status` with
;;     "wayland":true and a dev.engstrand.KajPane window in that segel. make switch runs it
;;     on the built Home's kaj before activating it.
;;   snabb desktop/build/kaj/launch-smoke.bb --live
;;     checks the person's session: every compositor listening on $XDG_RUNTIME_DIR/wayland-N
;;     still owns that path (no listener whose path was unlinked, no two listeners on one
;;     name, read from /proc/net/unix), $WAYLAND_DISPLAY answers the same roundtrip, and a
;;     running Kaj server is connected to Wayland.
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[cheshire.core :as json]
         '[clojure.string :as str])
(import '[java.net UnixDomainSocketAddress]
        '[java.nio ByteBuffer ByteOrder]
        '[java.nio.channels SocketChannel])

(babashka.classpath/add-classpath (str (fs/path (fs/parent (fs/absolutize *file*)) "../../lib")))
(require '[session])

(def args (vec *command-line-args*))
(defn opt [k] (second (drop-while #(not= k %) args)))
(def failures (atom 0))

(defn check [what ok & [detail]]
  (when-not ok (swap! failures inc))
  (println (str (if ok "PASS " "FAIL ") what (when (and detail (not ok)) (str ": " detail))))
  ok)

(defn wait-for [ms f]
  (loop [t 0]
    (or (try (f) (catch Exception _ nil))
        (when (< t ms) (Thread/sleep 100) (recur (+ t 100))))))

(defn- msg ^ByteBuffer [obj opcode & words]
  (let [b (.order (ByteBuffer/allocate (* 4 (+ 2 (count words)))) ByteOrder/LITTLE_ENDIAN)]
    (.putInt b (int obj))
    (.putInt b (int (bit-or (bit-shift-left (.capacity b) 16) opcode)))
    (doseq [w words] (.putInt b (int w)))
    (.flip b)))

(defn wayland-globals
  "Interfaces the compositor at socket PATH advertises: wl_display.get_registry, then sync
  and read events until the callback is done. Throws when nothing listens there."
  [path]
  (with-open [ch (SocketChannel/open (UnixDomainSocketAddress/of (str path)))]
    (.write ch (msg 1 1 2))
    (.write ch (msg 1 0 3))
    (let [in (.order (ByteBuffer/allocate 65536) ByteOrder/LITTLE_ENDIAN)
          deadline (+ (System/currentTimeMillis) 3000)]
      (loop [found #{}]
        (when (> (System/currentTimeMillis) deadline) (throw (ex-info "no reply to wl_display.sync" {})))
        (when (neg? (.read ch in)) (throw (ex-info "compositor closed the connection" {})))
        (.flip in)
        (let [[found done?]
              (loop [found found]
                (if (< (.remaining in) 8)
                  [found false]
                  (let [start (.position in)
                        obj (.getInt in)
                        word (.getInt in)
                        size (unsigned-bit-shift-right word 16)
                        opcode (bit-and word 0xffff)]
                    (if (< (- (.remaining in) (- size 8)) 0)
                      (do (.position in start) [found false])
                      (cond
                        (and (= obj 3) (= opcode 0)) [found true]
                        (and (= obj 2) (= opcode 0))
                        (let [_name (.getInt in)
                              len (.getInt in)
                              bs (byte-array (max 0 (dec len)))]
                          (.get in bs)
                          (.position in (+ start size))
                          (recur (conj found (String. bs "UTF-8"))))
                        :else (do (.position in (+ start size)) (recur found)))))))]
          (.compact in)
          (if done? found (recur found)))))))

(defn roundtrip! [what path]
  (let [r (try (wayland-globals path) (catch Exception e (str (class e) " " (ex-message e))))]
    (check (str what " answers a Wayland roundtrip (" path ")")
           (and (set? r) (every? r ["wl_compositor" "xdg_wm_base"]))
           (if (set? r) (str "globals: " (str/join " " (sort r))) r))))

(defn kaj-status [kaj env]
  (let [{:keys [exit out]} (p/sh {:extra-env env :continue true} kaj "status")]
    (when (zero? exit) (json/parse-string out true))))

(defn wayland-listeners
  "Listening Unix sockets bound to RT/wayland-N, as {path [socket-inode ...]}, from /proc/net/unix
  (flag 00010000 is a listening socket; the path is what bind named, even after an unlink)."
  [rt]
  (->> (rest (str/split-lines (slurp "/proc/net/unix")))
       (keep #(let [[_ _ _ flags _ _ inode path] (str/split (str/trim %) #"\s+")]
                (when (and (= flags "00010000") path (re-matches (re-pattern (str "\\Q" rt "\\E/wayland-\\d+")) path))
                  [path inode])))
       (reduce (fn [m [path inode]] (update m path (fnil conj []) inode)) (sorted-map))))

(defn socket-owners
  "inode -> \"pid comm\" for this user's processes holding socket:[inode]."
  [inodes]
  (let [want (set inodes)]
    (into {} (for [d (fs/list-dir "/proc")
                   :let [pid (str (fs/file-name d))]
                   :when (re-matches #"\d+" pid)
                   fd (try (fs/list-dir (str d "/fd")) (catch Exception _ nil))
                   :let [target (try (str (fs/read-link fd)) (catch Exception _ nil))
                         inode (some->> target (re-find #"^socket:\[(\d+)\]$") second)]
                   :when (want inode)]
               [inode (str pid " " (str/trim (try (slurp (str d "/comm")) (catch Exception _ "?"))))]))))

(defn live! []
  (let [rt (session/runtime-dir)
        listeners (wayland-listeners rt)
        owners (socket-owners (mapcat val listeners))
        who #(str/join ", " (map (fn [i] (get owners i (str "socket " i))) %))]
    (check "a compositor listens on a wayland-N socket" (seq listeners))
    (doseq [[path inodes] listeners]
      (check (str path " belongs to one live compositor (" (who inodes) ")")
             (and (= 1 (count inodes)) (fs/exists? path))
             (if (fs/exists? path)
               "several compositors bound this name: the path reaches only the newest, the others lost it"
               "its compositor still runs but the path was unlinked: no new window can reach it until it restarts")))
    (when-let [d (not-empty (System/getenv "WAYLAND_DISPLAY"))]
      (roundtrip! "WAYLAND_DISPLAY" (if (str/starts-with? d "/") d (str rt "/" d))))
    (when-let [st (kaj-status "kaj" {})]
      (check "the running Kaj server is connected to Wayland" (:wayland st) "kaj status says \"wayland\":false"))))

(defn headless! []
  (let [kaj (str (fs/canonicalize (or (opt "--kaj") (str (fs/which "kaj")))))
        segel (str (or (opt "--segel") (fs/which "segel")))
        tmp (str (fs/create-temp-dir {:prefix "kaj-launch-smoke-"}))
        rt (str tmp "/run")
        segel-sock (str tmp "/segel.sock")
        segel-out (str tmp "/segel.out")
        kaj-log (str tmp "/kaj.log")
        base (-> (into {} (System/getenv))
                 (dissoc "WAYLAND_DISPLAY" "DISPLAY" "SWAYSOCK" "SEGEL_SOCKET" "SGTG2_SOCKET" "KAJ_SOCKET")
                 (assoc "XDG_RUNTIME_DIR" rt "XDG_CONFIG_HOME" (str tmp "/cfg") "XDG_STATE_HOME" (str tmp "/state")
                        "HOME" (str tmp "/home") "RODER_SOCKET" (str tmp "/roder.sock")
                        "SEGEL_LISTEN_SOCKET" segel-sock "SEGEL_NO_AUTOSTART" "1"))
        _ (doseq [d [rt (str tmp "/cfg") (str tmp "/state") (str tmp "/home")]] (fs/create-dirs d))
        _ (fs/set-posix-file-permissions rt "rwx------")
        sp (p/process [segel "--headless"] {:env base :out segel-out :err segel-out})
        kp (atom nil)]
    (println "kaj:" kaj)
    (println "segel:" segel)
    (try
      (let [display (wait-for 20000 #(some->> (slurp segel-out) (re-find #"WAYLAND_DISPLAY=(\S+)") second))]
        (when (check "a headless segel starts in a scratch runtime dir" (and display (wait-for 10000 #(fs/exists? segel-sock)))
                     (slurp segel-out))
          (let [wl (if (str/starts-with? display "/") display (str rt "/" display))
                env (assoc base "WAYLAND_DISPLAY" wl "SEGEL_SOCKET" segel-sock "KAJ_SOCKET" (str tmp "/kaj.sock")
                           "KAJ_SHELL" "/bin/sh" "KAJ_FOCUS" "1")]
            (roundtrip! "the headless segel" wl)
            ;; Without the lock, libwayland compositors (sway) and other segels treat the
            ;; socket as stale and unlink it, leaving every new client with ENOENT.
            (check (str "segel holds " wl ".lock, so no other compositor unlinks its socket")
                   (= 1 (:exit (p/sh {:continue true} "flock" "-n" (str wl ".lock") "true"))))
            (reset! kp (p/process [kaj "server"] {:env env :out kaj-log :err kaj-log}))
            (check "kaj server answers kaj status" (wait-for 10000 #(:ok (kaj-status kaj env))) (slurp kaj-log))
            (check "kaj server is connected to Wayland" (wait-for 5000 #(:wayland (kaj-status kaj env)))
                   (str (kaj-status kaj env) "\n" (slurp kaj-log)))
            (when-not (seq (:tabs (kaj-status kaj env))) (p/sh {:env env :continue true} kaj "ctl" "tab.new"))
            (let [clients #(json/parse-string (:out (p/sh {:env env :continue true} segel "ctl" "[:hyprctl \"clients\"]")) true)]
              (check "a Kaj pane window opens in segel"
                     (wait-for 10000 #(some (fn [c] (= "dev.engstrand.KajPane" (:class c))) (clients)))
                     (pr-str (try (clients) (catch Exception e (ex-message e)))))))))
      (finally
        (some-> @kp p/destroy-tree)
        (some-> @kp (deref 3000 nil))
        (p/destroy-tree sp)
        (deref sp 3000 nil)
        (fs/delete-tree tmp)))))

(if (some #{"--live"} args) (live!) (headless!))
(if (pos? @failures)
  (do (println @failures "failed") (System/exit 1))
  (println "kaj launch smoke: all pass"))
