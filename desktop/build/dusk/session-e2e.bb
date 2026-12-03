#!/usr/bin/env bb
;; Dusk's bb as the desktop helpers (desktop/lib/dusk/session.clj), live: a nested
;; Hyprland in a hidden special workspace of yours (as keybindings/hypr-nested.bb),
;; a Dusk on it with this checkout's config, and a fake keyway on its own socket.
;; Checks: focus changes switch the layer, a leader submap shows the which-key
;; panel and leaving it hides it, Cmd+Space's palette opens Dusk's launcher, and
;; how long that takes against the old way (the script loading everything).
;;   bb desktop/build/dusk/session-e2e.bb [OUT.edn]
(require '[babashka.fs :as fs] '[babashka.process :as p] '[cheshire.core :as json]
         '[clojure.edn :as edn] '[clojure.string :as str])

(def repo (str (fs/canonicalize (fs/path (fs/parent (fs/absolutize *file*)) ".." ".." ".."))))
(def work (str (fs/create-temp-dir {:prefix "dusk-session"})))
(def dusk-bin (or (System/getenv "DUSK_BIN")
                  (first (filter fs/executable? [(str repo "/desktop/build/dusk/target/release/dusk")
                                                 "/home/engstrand/guix/desktop/build/dusk/target/release/dusk"]))))

(defn sh [env & args]
  (let [{:keys [out err]} @(p/process (vec args) {:out :string :err :string :extra-env env})]
    (str/trim (str out err))))
(defn instances [] (json/parse-string (sh {} "hyprctl" "-j" "instances") true))
(def user-env (if-let [i (first (sort-by :time (filter #(fs/exists? (str "/proc/" (:pid %))) (instances))))]
                {"HYPRLAND_INSTANCE_SIGNATURE" (:instance i) "WAYLAND_DISPLAY" (:wl_socket i)} {}))
(defn outer [& args] (apply sh user-env args))
(defn wait-for [ms pred]
  (loop [t 0] (or (try (pred) (catch Exception _ nil)) (when (< t ms) (Thread/sleep 50) (recur (+ t 50))))))

(def failures (atom []))
(def results (atom {}))
(defn check [ok? what & [detail]]
  (println (if ok? "PASS" "FAIL") what (if detail (pr-str detail) ""))
  (swap! results assoc what {:pass? (boolean ok?) :detail detail})
  (when-not ok? (swap! failures conj what)))

;; ---- fake keyway: records the class of each focus request ----
(def focuses (atom []))
(def keyway-socket (str work "/keyway.sock"))
(def keyway (doto (java.nio.channels.ServerSocketChannel/open java.net.StandardProtocolFamily/UNIX)
              (.bind (java.net.UnixDomainSocketAddress/of ^String keyway-socket))))
(future (loop []
          (with-open [ch (.accept keyway)]
            (let [l (.readLine (java.io.BufferedReader. (java.io.InputStreamReader. (java.nio.channels.Channels/newInputStream ch))))]
              (when-let [[_ c] (some->> l (re-find #"^focus (.*)"))] (swap! focuses conj c))
              (.write ch (java.nio.ByteBuffer/wrap (.getBytes "ok\n")))))
          (recur)))

;; ---- nested Hyprland with this checkout's binds, no startup ----
(def cfg (str work "/hypr"))
(fs/create-dirs cfg)
(doseq [f (fs/glob (str repo "/desktop/configs/hypr") "*.lua")] (fs/copy f (str cfg "/" (fs/file-name f))))
(spit (str cfg "/startup.lua") "-- no startup in the check\n")
(spit (str cfg "/hyprland.lua") (str (slurp (str cfg "/hyprland.lua"))
                                    "\nhl.device({ name = \"hl-virtual-keyboard-wtype\", resolve_binds_by_sym = true })\n"))
;; The checkout's keybindings, but remap.edn's apps name the test terminal.
;; (Since keyway, remap.edn lives in keybindings/, so the directory can no
;; longer be one link: the link failed with FileAlreadyExistsException.)
(fs/create-dirs (str work "/config/keybindings"))
(doseq [f (fs/list-dir (str repo "/desktop/configs/keybindings")) :when (not= "remap.edn" (fs/file-name f))]
  (fs/create-sym-link (str work "/config/keybindings/" (fs/file-name f)) f))
(spit (str work "/config/keybindings/remap.edn") (pr-str {:apps {"kt.term" :terminal}}))
(outer "hyprctl" "eval" (str "hl.window_rule({ name = \"test-display-nested-hyprland\", match = { class = \"^aquamarine$\" }, "
                             "workspace = \"special:test-display silent\", no_initial_focus = true })"))
(def before (set (map :instance (instances))))
;; In work: Hyprland starts Xwayland with -core, so a crash dumps core in the
;; cwd (T244's 28.8 MB Xwayland core landed in ~/guix from this script).
(def nested (p/process ["Hyprland" "-c" (str cfg "/hyprland.lua")] {:dir work :out :discard :err :discard :extra-env user-env}))
(assert (wait-for 10000 #(seq (remove before (map :instance (instances))))) "nested Hyprland did not start")
(def inst (first (remove #(before (:instance %)) (instances))))
(def env {"HYPRLAND_INSTANCE_SIGNATURE" (:instance inst) "WAYLAND_DISPLAY" (:wl_socket inst)
          "XDG_CONFIG_HOME" (str work "/config") "KEYWAY_SOCKET" keyway-socket
          "KEYLEADER_CONFIG" (str repo "/desktop/configs/keybindings/leader.edn")
          "XDG_STATE_HOME" (str work "/state") "KEYLOG_FILE" (str work "/keys.tsv")})
(defn hypr [& args] (apply sh env "hyprctl" args))
(defn active [] (:class (json/parse-string (hypr "-j" "activewindow") true)))
(defn msg [& args] (apply sh env dusk-bin "msg" args))
(defn surfaces [] (set (some-> (msg "surfaces") not-empty edn/read-string)))
(defn client! [class]
  (p/process ["ghostty" "--gtk-single-instance=false" "--config-default-files=false" (str "--class=" class) "-e" "sleep" "300"]
             {:out :discard :err :discard :extra-env env})
  (wait-for 10000 #(= class (active))))

(def dusk (p/process [dusk-bin "--config" (str repo "/desktop/configs/dusk/config.clj")
                      "--runtime" (str repo "/desktop/build/dusk/runtime") "--no-notifications"]
                     {:out (str work "/dusk.log") :err (str work "/dusk.log") :extra-env env}))

(defn launcher-ms
  "Milliseconds from running PALETTE until Dusk shows its launcher, closed after."
  [palette]
  (msg "eval" "(config/close-launcher! nil)")
  (assert (wait-for 3000 #(not (contains? (surfaces) "launcher"))) "the launcher did not close")
  (Thread/sleep 200)
  (let [t0 (System/nanoTime)
        proc (p/process [palette] {:out :discard :err (str work "/palette.err") :extra-env env})
        shown (wait-for 8000 #(contains? (surfaces) "launcher"))
        ms (/ (- (System/nanoTime) t0) 1e6)]
    (msg "eval" "(config/close-launcher! nil)")
    (deref proc 3000 nil)
    (p/destroy-tree proc)
    (Thread/sleep 300)
    (if shown ms (do (println "launcher did not open:" (slurp (str work "/palette.err")) (slurp (str work "/dusk.log"))) nil))))

(defn median [xs] (let [s (vec (sort xs))] (when (seq s) (s (quot (count s) 2)))))

(try
  (check (wait-for 20000 #(re-find #"loaded" (slurp (str work "/dusk.log")))) "Dusk loads the config"
         (some-> (slurp (str work "/dusk.log")) (str/split-lines) (->> (take-last 3))))
  (client! "kt.term")
  (check (wait-for 5000 #(= "kt.term" (last @focuses))) "focusing a terminal tells keyway its class" @focuses)
  (client! "kt.other")
  (check (wait-for 5000 #(= "kt.other" (last @focuses))) "focusing another app tells keyway its class" @focuses)
  (hypr "dispatch" "hl.dsp.submap(\"local-chrome-t\")")
  (check (wait-for 5000 #(contains? (surfaces) "leader-hint")) "a leader submap shows the which-key panel" (surfaces))
  (hypr "dispatch" "hl.dsp.submap(\"reset\")")
  (check (wait-for 5000 #(not (contains? (surfaces) "leader-hint"))) "leaving it hides the panel" (surfaces))
  ;; Interleaved, so a busy minute weighs on both.
  (let [pairs (vec (repeatedly 15 #(vector (launcher-ms (str repo "/desktop/bin/palette"))
                                           (launcher-ms "/home/engstrand/guix/desktop/bin/palette"))))
        new (vec (keep first pairs))
        old (vec (keep second pairs))]
    (check (= 15 (count new)) "Cmd+Space's palette opens Dusk's launcher every time" {:opened (count new)})
    (check (and (seq new) (seq old) (<= (median new) (median old))) "the launcher opens no slower than the script that loads everything"
           {:resident-ms (Math/round (double (median new))) :script-ms (some-> (median old) double Math/round)
            :resident-all (mapv #(Math/round (double %)) new) :script-all (mapv #(Math/round (double %)) old)}))
  (let [dusk-bb (some-> (sh {} "pgrep" "-n" "-f" (str "dusk.runtime")) not-empty parse-long)]
    (check (= "dusk-bb" (some-> (fs/read-all-lines (str "/proc/" dusk-bb "/comm")) first)) "Dusk's bb is named dusk-bb for earlyoom")
    (let [kb (fn [k] (some-> (re-find (re-pattern (str "(?m)^" k ":\\s+(\\d+)")) (str/join "\n" (fs/read-all-lines (str "/proc/" dusk-bb "/smaps_rollup")))) second parse-long))
          mb (Math/round (/ (+ (kb "Pss") (or (kb "SwapPss") 0)) 1024.0))]
      (check (< mb 120) "Dusk's bb, with the helpers loaded, stays under 120 MB (PSS and swap)" {:mb mb})))
  (finally
    (p/destroy-tree dusk)
    (p/destroy-tree nested)
    (when-let [pid (:pid inst)] (outer "kill" (str pid)))
    (when-let [out (first *command-line-args*)] (spit out (pr-str @results)))
    (fs/delete-tree work)))

(if (seq @failures)
  (do (println (count @failures) "failed") (System/exit 1))
  (println "All Dusk session checks passed"))
