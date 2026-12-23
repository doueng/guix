;; One kaj server per session (kaj.lock), in throwaway runtime dirs; never the user's kaj.
;;
;; Promises:
;;   1. Of any number of `kaj server`s started at once, exactly one serves. The others touch
;;      nothing, exit 0 and name it; kaj.pid and `kaj status` name it too.
;;   2. That holds from every state a server leaves behind: none, killed (stale pid file and
;;      socket on disk), or just told to stop and still saving its tabs.
;;   3. A server that finds another's socket in $KAJ_SOCKET leaves it alone, though its own
;;      runtime dir has no lock.
;;
;; Swarm: rounds of 1 to 6 starts, the last server ended by KILL or TERM with no wait for it
;; to be gone. Both endings must happen. Replay with KAJ_PROP_SEED=<seed>.
;;
;; Usage: KAJ_BIN=zig-out/bin/kaj snabb test/lock_e2e.bb
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[cheshire.core :as json]
         '[clojure.string :as str])

(def kaj-bin (str (fs/canonicalize (or (System/getenv "KAJ_BIN") "zig-out/bin/kaj"))))
(def rt (str (fs/create-temp-dir {:prefix "kaj-lock-e2e-"})))
(def seed (or (some-> (System/getenv "KAJ_PROP_SEED") parse-long) (System/nanoTime)))
(def rnd (java.util.Random. seed))
(def failures (atom []))
(defn gate! [ok? what]
  (println (if ok? "  ok  " "  FAIL") what)
  (when-not ok? (swap! failures conj what)))

(load-file (str (fs/parent *file*) "/events.clj"))

(defn env-in [dir extra]
  (-> (into {} (System/getenv))
      (dissoc "KAJ_SOCKET" "KAJ_PANE" "KAJ_NATIVE_FD" "OSC7577_TOKEN" "KAJ_PROFILE")
      (merge {"XDG_RUNTIME_DIR" dir "HOME" (str dir "/home")
              "XDG_CONFIG_HOME" (str dir "/config") "XDG_STATE_HOME" (str dir "/state")
              "KAJ_SHELL" "/bin/sh" "WAYLAND_DISPLAY" "" "SGTG2_SOCKET" ""
              "SEGEL_SOCKET" (str dir "/no-segel.sock")
              "DBUS_SESSION_BUS_ADDRESS" (str "unix:path=" dir "/no-bus")}
             extra)))
(def env (env-in rt {}))

(defn status []
  (let [r (p/shell {:out :string :err :string :continue true :env env} kaj-bin "status")]
    (json/parse-string (:out r) true)))

(def started (atom []))

(defn start!
  "Starts a server; :fate is delivered :serving once it listens, or its exit code."
  [env]
  (let [proc (p/process {:env env :out :string :err :pipe} kaj-bin "server")
        fate (promise)
        log (line-watch (:err proc))]
    (swap! started conj proc)
    (future (when (await-line log #"kaj: listening" hang-ms) (deliver fate :serving)))
    (future (deliver fate (:exit @proc)))
    {:proc proc :pid (.pid ^Process (:proc proc)) :fate fate}))

(defn round-problems [servers]
  (let [fates (mapv #(deref (:fate %) hang-ms :hung) servers)
        winners (keep-indexed (fn [i f] (when (= :serving f) (servers i))) fates)
        losers (keep-indexed (fn [i f] (when (not= :serving f) (servers i))) fates)
        pid (:pid (first winners))
        st (status)]
    [(first winners)
     (cond-> []
       (not= 1 (count winners)) (conj (str "fates " fates))
       (some #(not (contains? #{0 :serving} %)) fates) (conj (str "exit codes " fates))
       (some #(not (str/includes? (:out @(:proc %)) (str "already running (pid " pid ")"))) losers)
       (conj (str "a refused server did not name pid " pid ": " (mapv #(:out @(:proc %)) losers)))
       (not= pid (:pid st)) (conj (str "status names pid " (:pid st) ", not " pid))
       (not= (str pid) (str/trim (slurp (str rt "/kaj/kaj.pid")))) (conj "kaj.pid names another process"))]))

(fs/create-dirs (str rt "/home"))
(try
  (loop [n 0 ended #{}]
    (when (or (< n 12) (and (< n 60) (not= ended #{"KILL" "TERM"})))
      (let [k (inc (.nextInt rnd 6))
            [winner problems] (round-problems (vec (repeatedly k #(start! env))))
            how (if (.nextBoolean rnd) "KILL" "TERM")]
        (gate! (empty? problems) (str "round " n ": one of " k " servers serves"
                                      (when (seq problems) (str " " problems " KAJ_PROP_SEED=" seed))))
        (when winner (p/shell "kill" (str "-" how) (str (:pid winner))))
        (when (empty? problems) (recur (inc n) (conj ended how))))))

  (let [live (start! env)
        _ (deref (:fate live) hang-ms :hung)
        other (str rt "/other")
        _ (fs/create-dirs (str other "/home"))
        thief (start! (env-in other {"KAJ_SOCKET" (str rt "/kaj/kaj.sock")}))]
    (gate! (= 0 (deref (:fate thief) hang-ms :hung)) "a server whose KAJ_SOCKET is another's exits")
    (gate! (= (:pid live) (:pid (status))) "the socket still answers for the server that owns it"))
  (catch Exception e
    (gate! false (str "exception: " (ex-message e) " " (ex-data e))))
  (finally
    (doseq [proc @started] (p/destroy proc) @proc)
    (fs/delete-tree rt)))

(if (seq @failures)
  (do (println "KAJ-LOCK-E2E FAIL:" (count @failures) "KAJ_PROP_SEED=" seed) (System/exit 1))
  (do (println "KAJ-LOCK-E2E OK") (System/exit 0)))
