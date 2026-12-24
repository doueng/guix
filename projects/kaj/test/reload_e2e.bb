;; `kaj reload` moves a running daemon onto another build without dropping a shell
;; Throwaway headless daemon in a scratch runtime dir; never the user's kaj.
;;
;; Promises:
;;   1. Handoff: after `<new>/kaj reload` the same daemon pid runs <new>, its tabs keep
;;      their ids, each pane's shell is the same process, and screen plus scrollback
;;      (more lines than the screen holds) read back as before.
;;   2. The panes still work: input typed after the reload reaches the same shells.
;;   3. Refusal keeps everything: a target that is not kaj, or a kaj whose state layout
;;      differs, is refused before exec; the daemon keeps its build, pid and panes.
;;   4. Hand back: a build that passes the probe but still refuses the state after exec
;;      gives it back to the build that wrote it, with the same pid, shells and scrollback.
;;
;;   4b. A `window.new --wait` caller hears its program's exit code across the handoffs.
;;   5. The server lock goes with the daemon: held in every build it runs, by no shell.
;;
;; Usage: KAJ_BIN=zig-out/bin/kaj snabb test/reload_e2e.bb
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[cheshire.core :as json]
         '[clojure.string :as str])
(import '[java.util Base64])

(def kaj-bin (str (fs/canonicalize (or (System/getenv "KAJ_BIN") "zig-out/bin/kaj"))))
(def rt (str (fs/create-temp-dir {:prefix "kaj-reload-e2e-"})))
(def failures (atom []))
(defn gate! [ok? what]
  (println (if ok? "  ok  " "  FAIL") what)
  (when-not ok? (swap! failures conj what)))

(def env
  (-> (into {} (System/getenv))
      (dissoc "KAJ_PANE" "KAJ_NATIVE_FD" "OSC7577_TOKEN" "KAJ_PROFILE")
      (merge {"XDG_RUNTIME_DIR" rt "HOME" (str rt "/home")
              "XDG_CONFIG_HOME" (str rt "/config") "XDG_STATE_HOME" (str rt "/state")
              "KAJ_SOCKET" (str rt "/kaj/kaj.sock") "KAJ_SHELL" "/bin/sh"
              ;; Empty: a headless daemon that never looks for the user's compositor.
              "WAYLAND_DISPLAY" "" "SGTG2_SOCKET" "" "SEGEL_SOCKET" (str rt "/no-segel.sock")
              "DBUS_SESSION_BUS_ADDRESS" (str "unix:path=" rt "/no-bus")})))

(defn run [bin & args] (apply p/shell {:out :string :err :string :continue true :env env} bin args))
(defn ctl [& args]
  (let [r (apply run kaj-bin "ctl" args)]
    (when (zero? (:exit r)) (json/parse-string (:out r) true))))
(defn status [] (ctl "status"))
(defn b64 [^String s] (.encodeToString (Base64/getEncoder) (.getBytes s "UTF-8")))
(defn read-pane [id] (:out (run kaj-bin "ctl" "read" (str id) "5000")))

(load-file (str (fs/parent *file*) "/events.clj"))

(defn await-text
  "Blocks until pane ID shows S (the daemon holds the reply until it does), then reads it."
  [id s]
  (when (:ok (ctl "wait" (str hang-ms) "text" (str id) (b64 s)))
    (read-pane id)))

(defn shell-pid
  "Asks the pane's shell for its pid; TAG keeps answers apart. The $((1+1)) makes the
  answer differ from the typed command, which the pane echoes first."
  [id tag]
  (ctl "input" (str id) (b64 (prompt-cmd (str "echo " tag "=$((1+1))=$$=") tag)))
  (some->> (await-text id (str "<" tag ">")) (re-find (re-pattern (str tag "=2=(\\d+)="))) second))

(defn fake-kaj
  "An executable that answers `reload-abi` like a kaj build would, with ABI."
  [name abi]
  (let [f (str rt "/" name)]
    (spit f (str "#!/bin/sh\nif [ \"$1\" = reload-abi ]; then echo " abi "; exit 0; fi\nexit 1\n"))
    (fs/set-posix-file-permissions f "rwx------")
    f))

(defn lock-held-by
  "Pids the kernel lists as holding kaj.lock."
  []
  (let [ino (str/trim (:out (p/shell {:out :string} "stat" "-c" "%i" (str rt "/kaj/kaj.lock"))))]
    (vec (for [l (str/split-lines (slurp "/proc/locks"))
               :let [[_ kind _ _ pid file] (str/split (str/trim l) #"\s+")]
               :when (and (= "FLOCK" kind) (str/ends-with? (str file) (str ":" ino)))]
           (parse-long pid)))))

(defn open-files [pid]
  (keep #(try (str (fs/read-link %)) (catch Exception _ nil)) (fs/list-dir (str "/proc/" pid "/fd"))))

(fs/create-dirs (str rt "/home"))
(def server (p/process {:env env :out :inherit :err :pipe} kaj-bin "server"))
(def server-log (line-watch (:err server)))
(def daemon-pid (.pid (:proc server)))

(try
  (let [st0 (when (await-line server-log #"kaj: listening" hang-ms) (status))
        p1 (-> st0 :tabs first :id)
        p2 (:pane_id (ctl "tab.new"))
        ;; 120 lines: more than the 40-row screen, so most of them sit in scrollback.
        _ (ctl "input" (str p1) (b64 "i=0; while [ $i -lt 120 ]; do echo line-$i-of-p1; i=$((i+1)); done\r"))
        _ (ctl "input" (str p2) (b64 "echo only-in-$((1+1))-p2\r"))
        _ (await-text p1 "line-119-of-p1")
        _ (await-text p2 "only-in-2-p2")
        sh1 (shell-pid p1 "before1")
        sh2 (shell-pid p2 "before2")
        waiter (future (ctl "window.new" "--class" "dev.test.Kept" "--title" "kept window" "--wait" "--"
                            "/bin/sh" "-c" "echo win-$((1+1))-up; read x; exit 37"))
        ;; Pane ids count up, so the window's is the one after the last tab's.
        win (inc p2)
        ;; Asked again until the pane is there to wait on.
        _ (some identity (repeatedly 200 #(await-text win "win-2-up")))
        before (status)
        text1 (read-pane p1)
        text2 (read-pane p2)
        new-dir (str rt "/new-build/bin")
        new-kaj (str new-dir "/kaj")]
    (gate! (and st0 (= kaj-bin (:exe st0)) (zero? (:reloads st0))) "the daemon reports its exe, abi and a zero reload count")
    (gate! (and (= daemon-pid (:pid st0)) (= "headless" (:wayland_state st0)) (false? (:wayland st0)))
           "status names the daemon's pid and says it is headless")
    (gate! (<= 0 (- (System/currentTimeMillis) (:started_ms st0)) (* 2 hang-ms)) (str "started_ms is when it started: " (:started_ms st0)))
    (gate! (= [daemon-pid] (lock-held-by)) "the daemon holds kaj.lock")
    (gate! (and sh1 sh2) "both panes run a shell")
    (gate! (< 40 (count (re-seq #"line-\d+-of-p1" text1))) "pane 1 holds more lines than its screen")

    ;; 3. Refusals, before any handoff.
    (let [r (ctl "reload" "/bin/true")
          st (status)]
      (gate! (= "not-kaj" (:error r)) (str "a target that is not kaj is refused: " r))
      (gate! (and (= kaj-bin (:exe st)) (zero? (:reloads st))) "the refused daemon keeps its build"))
    (let [r (ctl "reload" (fake-kaj "other-layout" "00000000deadbeef"))]
      (gate! (= "abi-mismatch" (:error r)) (str "a kaj with another state layout is refused: " r)))
    (gate! (= text1 (read-pane p1)) "pane 1 reads the same after both refusals")

    ;; 1. Handoff to a copy at another path: a different build with the same layout.
    (fs/create-dirs new-dir)
    (fs/copy kaj-bin new-kaj)
    (let [r (run new-kaj "reload")
          after (status)]
      (gate! (zero? (:exit r)) (str "kaj reload exits 0: " (str/trim (str (:out r) (:err r)))))
      (gate! (= new-kaj (:exe after)) (str "the daemon now runs the new build: " (:exe after)))
      (gate! (= 1 (:reloads after)) "the reload count moved by one")
      (gate! (= daemon-pid (.pid (:proc server)) (:pid after)) "same daemon process")
      ;; Both are read off the kernel's clocks, which NTP may nudge apart in between.
      (gate! (< (abs (- (:started_ms after) (:started_ms st0))) 1000) "started_ms is still when the process started")
      (gate! (= [daemon-pid] (lock-held-by)) "the daemon still holds kaj.lock")
      (gate! (= new-kaj (str (fs/read-link (str "/proc/" daemon-pid "/exe")))) "the daemon's /proc exe is the new build")
      (gate! (= (mapv :id (:tabs before)) (mapv :id (:tabs after))) "tabs keep their ids and order")
      (gate! (and (= [[win "dev.test.Kept" "kept window"]] (mapv (juxt :id :class :title) (:windows after))) (not (realized? waiter)))
             (str "the standalone window is kept, and its caller still waits: " (:windows after)))
      (gate! (= (mapv :sb_count (:tabs before)) (mapv :sb_count (:tabs after))) "scrollback line counts are unchanged")
      (gate! (= text1 (read-pane p1)) "pane 1 screen and scrollback read back unchanged")
      (gate! (= text2 (read-pane p2)) "pane 2 screen and scrollback read back unchanged"))

    ;; 2. Same shells, still answering.
    (gate! (= sh1 (shell-pid p1 "after1")) "pane 1 is the same shell process")
    (gate! (= sh2 (shell-pid p2 "after2")) "pane 2 is the same shell process")

    (let [p3 (:pane_id (ctl "tab.new"))
          sh3 (shell-pid p3 "locked")]
      (gate! (and sh3 (not-any? #(str/includes? % "kaj.lock") (open-files sh3)))
             "a shell started after the reload does not hold the lock open")
      (ctl "tab.close" (str p3) "--force"))

    ;; Asking the running build to reload onto itself execs nothing.
    (let [r (run new-kaj "reload")]
      (gate! (and (zero? (:exit r)) (= 1 (:reloads (status)))) "reloading onto the running build is a no-op"))

    ;; 4. The probe cannot see every refusal (a header the new build reads differently, a
    ;; record it rejects), so this target answers the probe like the real build, then breaks
    ;; the state's magic before exec'ing it. Its fallback is a shim that puts the bytes back
    ;; and execs the build the daemon named, so the hand-back must carry fd and old exe.
    (let [dir (str rt "/refusing")
          shim (str dir "/give-back")
          script (fn [f body] (spit f (str "#!/bin/sh\n" body)) (fs/set-posix-file-permissions f "rwx------") f)
          _ (fs/create-dirs dir)
          target (script (str dir "/kaj-refusing")
                         (str "if [ \"$1\" = reload-abi ]; then exec " kaj-bin " reload-abi; fi\n"
                              "# argv: server --exec-reload FD --fallback OLD\n"
                              "echo \"$5\" > " dir "/old-exe\n"
                              "head -c 4 /proc/self/fd/$3 > " dir "/magic\n"
                              "printf XXXX 1<>/proc/self/fd/$3\n"
                              "exec " kaj-bin " server --exec-reload $3 --fallback " shim "\n"))
          _ (script shim (str "touch " dir "/handed-back\n"
                              "cat " dir "/magic 1<>/proc/self/fd/$3\n"
                              "exec \"$(cat " dir "/old-exe)\" \"$@\"\n"))
          text-before (read-pane p1)
          m (mark server-log)
          r (ctl "reload" target)
          ;; The build that takes the state back prints its listening line again.
          after (when (await-line server-log #"kaj: listening" hang-ms :after m) (status))]
      (gate! (:reloading r) (str "the probe passes the refusing build: " r))
      (gate! (fs/exists? (str dir "/handed-back")) "the new build refused the state and exec'd its fallback")
      (gate! (= new-kaj (:exe after)) (str "the daemon runs the build it ran before: " (:exe after)))
      (gate! (= daemon-pid (.pid (:proc server))) "same daemon process after the hand-back")
      (gate! (= [daemon-pid] (lock-held-by)) "the daemon still holds kaj.lock after the hand-back")
      (gate! (= text-before (read-pane p1)) "pane 1 screen and scrollback read back unchanged after the hand-back")
      (gate! (= sh1 (shell-pid p1 "back1")) "pane 1 is the same shell after the hand-back"))

    ;; 5. A client the daemon has accepted is answered before the exec closes its socket.
    (let [next-kaj (str rt "/next-kaj")
          sock (get env "KAJ_SOCKET")
          _ (fs/copy kaj-bin next-kaj)
          m (mark server-log)
          ch (java.nio.channels.SocketChannel/open (java.net.UnixDomainSocketAddress/of ^String sock))
          _ (status) ; answered after CH was accepted
          [rch replies] (unix-lines sock (str "reload " next-kaj))
          _ (await-line replies #"reloading" hang-ms)
          late (try (.write ch (java.nio.ByteBuffer/wrap (.getBytes "status\n")))
                    (some-> (.readLine (java.io.BufferedReader. (java.io.InputStreamReader. (java.nio.channels.Channels/newInputStream ch))))
                            (json/parse-string true))
                    (catch java.io.IOException _ nil))]
      (.close ch) (.close rch)
      (gate! (= new-kaj (:exe late)) "a client connected before the reload gets its answer from the build that accepted it")
      (await-line server-log #"kaj: listening" hang-ms :after m)
      (gate! (= next-kaj (:exe (status))) "the reload goes ahead once that client is served"))
    (ctl "input" (str win) (b64 "\r"))
    (gate! (= {:ok true :pane_id win :exit 37} (deref waiter hang-ms nil)) "the --wait caller gets the exit code after every handoff"))
  (catch Exception e
    (gate! false (str "exception: " (ex-message e) " " (ex-data e))))
  (finally
    (p/destroy server)
    @server
    (fs/delete-tree rt)))

(if (seq @failures)
  (do (println "KAJ-RELOAD-E2E FAIL:" (count @failures)) (System/exit 1))
  (println "KAJ-RELOAD-E2E OK"))
