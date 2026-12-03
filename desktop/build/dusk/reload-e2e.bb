#!/usr/bin/env bb
;; make refresh reloads Dusk live (T245), checked on a Dusk of its own: a copy of
;; this checkout's Dusk files as a repo, a nested Hyprland in a hidden special
;; workspace of yours (as session-e2e.bb), a fake keyway, and a copy of the Dusk
;; binary. While a thread switches focus every 150 ms, it changes a binding
;; and the code the bb runs and runs stale refresh against that repo, then
;; checks that every focus change still reached keyway, the bb kept its pid and
;; runs the new code and binding. Then runtime.clj (the bb restarts, the core
;; stays) and the binary (the core restarts with its own arguments), with the
;; gap each leaves.
;;   bb desktop/build/dusk/reload-e2e.bb [OUT.edn]
(require '[babashka.fs :as fs] '[babashka.process :as p] '[cheshire.core :as json]
         '[clojure.edn :as edn] '[clojure.string :as str])

(def here (str (fs/canonicalize (fs/path (fs/parent (fs/absolutize *file*)) ".." ".." ".."))))
(def work (str (fs/create-temp-dir {:prefix "dusk-reload"})))
(def repo (str work "/repo"))
(def built (or (System/getenv "DUSK_BIN")
               (first (filter fs/executable? [(str here "/desktop/build/dusk/target/release/dusk")
                                              "/home/engstrand/guix/desktop/build/dusk/target/release/dusk"]))))

(defn sh [env & args]
  (let [{:keys [out err]} @(p/process (vec args) {:out :string :err :string :extra-env env})]
    (str/trim (str out err))))
(defn instances [] (json/parse-string (sh {} "hyprctl" "-j" "instances") true))
(def user-env (if-let [i (first (sort-by :time (filter #(fs/exists? (str "/proc/" (:pid %))) (instances))))]
                {"HYPRLAND_INSTANCE_SIGNATURE" (:instance i) "WAYLAND_DISPLAY" (:wl_socket i)} {}))
(defn wait-for [ms pred]
  (loop [t 0] (or (try (pred) (catch Exception _ nil)) (when (< t ms) (Thread/sleep 50) (recur (+ t 50))))))

(def failures (atom []))
(def results (atom {}))
(defn check [ok? what & [detail]]
  (println (if ok? "PASS" "FAIL") what (if detail (pr-str detail) ""))
  (swap! results assoc what {:pass? (boolean ok?) :detail detail})
  (when-not ok? (swap! failures conj what)))

;; ---- the repo: what Dusk's bb loads, and the binary ----
(doseq [d ["desktop/lib" "desktop/configs/dusk" "desktop/configs/keybindings" "desktop/build/dusk/runtime"
           "desktop/build/rexmux/sidecar"]]
  (fs/copy-tree (str here "/" d) (str repo "/" d)))
(doseq [s ["hyprkan" "keyleader" "keyguide" "palette" "dusk"]]
  (fs/create-dirs (str repo "/desktop/bin"))
  (fs/copy (str here "/desktop/bin/" s) (str repo "/desktop/bin/" s)))
(def bin (str repo "/desktop/build/dusk/target/release/dusk"))
(fs/create-dirs (fs/parent bin))
(fs/copy built bin)
;; make status times a start to the second it began in; start after these files.
(Thread/sleep 1500)

;; ---- fake keyway: records the class of each focus request with its time ----
(def focuses (atom []))
(def keyway-socket (str work "/keyway.sock"))
(def keyway (doto (java.nio.channels.ServerSocketChannel/open java.net.StandardProtocolFamily/UNIX)
              (.bind (java.net.UnixDomainSocketAddress/of ^String keyway-socket))))
(future (loop []
          (with-open [ch (.accept keyway)]
            (let [l (.readLine (java.io.BufferedReader. (java.io.InputStreamReader. (java.nio.channels.Channels/newInputStream ch))))]
              (when-let [[_ c] (some->> l (re-find #"^focus (.*)"))] (swap! focuses conj [(System/currentTimeMillis) c]))
              (.write ch (java.nio.ByteBuffer/wrap (.getBytes "ok\n")))))
          (recur)))

;; ---- nested Hyprland with this checkout's binds, no startup ----
(def cfg (str work "/hypr"))
(fs/create-dirs cfg)
(doseq [f (fs/glob (str here "/desktop/configs/hypr") "*.lua")] (fs/copy f (str cfg "/" (fs/file-name f))))
(spit (str cfg "/startup.lua") "-- no startup in the check\n")
(fs/create-dirs (str work "/config/keybindings"))
(spit (str work "/config/keybindings/remap.edn") (pr-str {:apps {"kt.term" :terminal}}))
(sh user-env "hyprctl" "eval" (str "hl.window_rule({ name = \"test-display-nested-hyprland\", match = { class = \"^aquamarine$\" }, "
                                    "workspace = \"special:test-display silent\", no_initial_focus = true })"))
(def before (set (map :instance (instances))))
(def nested (p/process ["Hyprland" "-c" (str cfg "/hyprland.lua")] {:out :discard :err :discard :extra-env user-env}))
(assert (wait-for 10000 #(seq (remove before (map :instance (instances))))) "nested Hyprland did not start")
(def inst (first (remove #(before (:instance %)) (instances))))
(def env {"HYPRLAND_INSTANCE_SIGNATURE" (:instance inst) "WAYLAND_DISPLAY" (:wl_socket inst)
          "XDG_CONFIG_HOME" (str work "/config") "KEYWAY_SOCKET" keyway-socket
          "KEYLEADER_CONFIG" (str repo "/desktop/configs/keybindings/leader.edn")
          "XDG_STATE_HOME" (str work "/state") "KEYLOG_FILE" (str work "/keys.tsv")})
(defn hypr [& args] (apply sh env "hyprctl" args))
(defn active [] (:class (json/parse-string (hypr "-j" "activewindow") true)))
(defn msg [& args] (apply sh env bin "msg" args))
(defn client! [class]
  (p/process ["ghostty" "--gtk-single-instance=false" "--config-default-files=false" (str "--class=" class) "-e" "sleep" "600"]
             {:out :discard :err :discard :extra-env env})
  (wait-for 10000 #(= class (active))))

(def dusk (p/process [bin "--config" (str repo "/desktop/configs/dusk/config.clj")
                      "--runtime" (str repo "/desktop/build/dusk/runtime") "--no-notifications"]
                     {:out (str work "/dusk.log") :err (str work "/dusk.log") :extra-env env}))

(defn core-pid []
  (some-> (sh {} "pgrep" "-n" "-f" (str "^" bin)) not-empty parse-long))
(defn bb-pid []
  (some #(when (str/includes? (str/replace (slurp (str "/proc/" % "/cmdline")) "\u0000" " ") "dusk.runtime") %)
        (some->> (core-pid) (sh {} "pgrep" "-P") str/split-lines (keep parse-long))))
(defn stale [& args]
  (let [{:keys [out err]} @(p/process (into ["bb" (str here "/desktop/bin/stale")] args)
                                     {:out :string :err :string :extra-env (assoc env "STALE_REPO" repo)})]
    (str out err)))
(defn row-of
  "The lines make status prints for the stale row LABEL, or nil when it is fresh."
  [out label]
  (some #(when (and (str/includes? % label) (str/includes? % "    why ")) %) (str/split out #"\n\n")))

(defn fresh? [out label]
  (and (nil? (row-of out label)) (some #(and (str/starts-with? % "fresh session:") (str/includes? % label)) (str/split-lines out))))

(defn refreshed? [out label] (boolean (re-find (re-pattern (str "refresh: " label "[^\n]*\\.\\.\\. ok")) out)))

(defn flipping
  "Run F while a thread switches focus between kt.term and kt.other every 150 ms;
  return {:focuses n :missed n :longest-ms gap}, where a focus change is missed
  when keyway got no focus request for it before the next one."
  [f]
  (let [run? (atom true) log (atom []) replies (atom #{})
        t (future (loop [i 0]
                    (when @run?
                      (let [class (if (even? i) "kt.term" "kt.other")]
                        (swap! log conj [(System/currentTimeMillis) class])
                        (swap! replies conj (hypr "dispatch" (str "hl.dsp.focus({ window = \"class:" class "\" })")))
                        (Thread/sleep 150)
                        (recur (inc i))))))
        result (f)]
    (Thread/sleep 600)
    (reset! run? false)
    @t
    (Thread/sleep 300)
    (let [focuses (butlast @log)
          ends (map first (rest @log))
          served (fn [[t0 class] t1] (some (fn [[t c]] (and (= c class) (<= t0 t) (< t (+ t1 50)))) @focuses))
          missed (remove nil? (map (fn [fc t1] (when-not (served fc t1) fc)) focuses ends))
          stretch (reduce (fn [[best start prev] [t]] (if (and prev (< (- t prev) 400)) [(max best (- t start)) start t] [best t t]))
                          [0 nil nil] missed)]
      {:result result :focuses (count focuses) :missed (count missed) :replies @replies
       :requests (count @focuses)
       :longest-ms (if (seq missed) (+ 150 (first stretch)) 0)})))

(try
  (check (wait-for 20000 #(re-find #"loaded" (slurp (str work "/dusk.log")))) "Dusk loads the config")
  (client! "kt.term")
  (client! "kt.other")
  ;; A leader submap, so the bb has loaded keyleader before it changes.
  (hypr "dispatch" "hl.dsp.submap(\"local-chrome-t\")")
  (check (wait-for 5000 #(str/includes? (msg "eval" "(pr-str (:rows @config/leader-hint))") "New tab")) "the which-key panel shows")
  (hypr "dispatch" "hl.dsp.submap(\"reset\")")
  (let [core (core-pid) bb (bb-pid)
        fresh (stale)]
    (check (and core bb (fresh? fresh "Dusk bb") (fresh? fresh "Dusk core"))
           "make status lists this Dusk's two processes, both fresh" {:core core :bb bb})
    ;; Change a binding and the code the bb runs: keyleader (the panel), session.clj (the follower).
    (Thread/sleep 1100)
    (let [leader (str repo "/desktop/configs/keybindings/leader.edn")
          probe "\n(defn t245-probe [] :new-code)\n"]
      (spit leader (str/replace (slurp leader) "\"New tab\"" "\"New tab (T245)\""))
      (spit (str repo "/desktop/bin/keyleader") probe :append true)
      (spit (str repo "/desktop/lib/dusk/session.clj") probe :append true)
      (spit (str repo "/desktop/configs/dusk/config.clj") "\n(def t245-config :new-config)\n" :append true)
      (spit (str repo "/desktop/lib/stale.clj") "\n" :append true))
    (let [status (stale)
          row (row-of status "Dusk bb")]
      (check (and row (str/includes? row "reloads live") (str/includes? row "bin/keyleader")
                  (not (str/includes? row "stale.clj")) (not (str/includes? row "leader.edn")))
             "make status: the bb reloads live, for keyleader and session.clj, not stale.clj or leader.edn" row))
    (let [{:keys [result] :as gap} (flipping #(stale "refresh" "dusk:"))]
      (check (refreshed? result "Dusk bb") "make refresh reloads the bb" (str/trim result))
      (check (zero? (:missed gap)) "every focus change during the live reload reached keyway" (dissoc gap :result))
      (check (and (= core (core-pid)) (= bb (bb-pid))) "the core and the bb keep their pids" {:core (core-pid) :bb (bb-pid)}))
    (hypr "dispatch" "hl.dsp.submap(\"local-chrome-t\")")
    (check (wait-for 5000 #(str/includes? (msg "eval" "(pr-str (:rows @config/leader-hint))") "New tab (T245)"))
           "the which-key panel shows the changed binding")
    (let [probe (msg "eval" "[((resolve 'keyleader/t245-probe)) ((resolve 'dusk.session/t245-probe))]")]
      (check (str/includes? probe "[:new-code :new-code]") "the bb runs the new keyleader and session.clj" probe))
    (check (str/includes? (msg "eval" "config/t245-config") ":new-config") "and the new shell config")
    (hypr "dispatch" "hl.dsp.submap(\"reset\")")
    (let [names #(msg "eval" "(vec (sort (filter #(re-find #\"hypr-events\" %) (map (fn [t] (.getName t)) (keys (Thread/getAllStackTraces))))))")]
      (check (wait-for 3000 #(= "[\"hypr-events-2\"]" (names))) "only the new follower runs" (names)))
    (check (fresh? (stale) "Dusk bb") "make status: fresh after the refresh")
    ;; runtime.clj: the bb restarts, the core stays.
    (Thread/sleep 1100)
    (spit (str repo "/desktop/build/dusk/runtime/dusk/runtime.clj") "\n" :append true)
    (check (some-> (row-of (stale) "Dusk bb") (str/includes? "restart Dusk's bb")) "make status: runtime.clj restarts the bb")
    (let [{:keys [result] :as gap} (flipping #(stale "refresh" "dusk:"))]
      (check (and (refreshed? result "Dusk bb") (= core (core-pid)) (not= bb (bb-pid)))
             "make refresh restarts the bb under the same core" (str/trim result))
      (check (< (:longest-ms gap) 3000) "keyway follows focus again within 3 s of the bb restart" (dissoc gap :result)))
    ;; A new binary: the core restarts with its own arguments.
    (Thread/sleep 1100)
    (fs/set-last-modified-time bin (java.nio.file.attribute.FileTime/fromMillis (System/currentTimeMillis)))
    (check (some-> (row-of (stale) "Dusk core") (str/includes? "restart Dusk with its own")) "make status: a new binary restarts the core")
    (let [old-bb (bb-pid)
          {:keys [result] :as gap} (flipping #(stale "refresh" "dusk-core:"))]
      (check (and (refreshed? result "Dusk core") (core-pid) (not= core (core-pid)) (bb-pid)
                  (not (fs/exists? (str "/proc/" old-bb))))
             "make refresh restarts the core with its own arguments, and it starts its bb" (str/trim result))
      (check (< (:longest-ms gap) 5000) "keyway follows focus again within 5 s of the core restart" (dissoc gap :result))))
  (finally
    (p/destroy-tree dusk)
    (when-let [pid (core-pid)] (sh {} "kill" (str pid)))
    (p/destroy-tree nested)
    (when-let [pid (:pid inst)] (sh user-env "kill" (str pid)))
    (when-let [out (first *command-line-args*)] (spit out (pr-str @results)))
    (fs/delete-tree work)))

(if (seq @failures)
  (do (println (count @failures) "failed") (System/exit 1))
  (println "All Dusk reload checks passed"))
