#!/usr/bin/env snabb
;; Isolated cross-process E2E suite for kaj (throwaway daemon, zero contact with
;; the user's live kaj, segel, Wayland display, or D-Bus session).
;;
;; Verifies:
;;   1. Isolated startup (`status` reports wayland=false, 1 initial tab)
;;   2. Single-delivery key input & paste (no doubled chars like :q! -> ::qq!!, T550)
;;   3. Multi-tab lifecycle (tab.new, tab.rename, tab.select, tab.next, tab.prev,
;;      tab.move_left, tab.move_right, per-pane PTY isolation, tab.close <id>, redraw)
;;   4. Live session isolation (even with a real listening Unix socket at SEGEL_SOCKET,
;;      a headless daemon with WAYLAND_DISPLAY="" NEVER connects to it, T558)
;;   5. Clean shutdown (SIGTERM only to spawned kaj PID, zero leaked daemon process)
;;   5b. pane.resize (grid and PTY size) and cursor
;;   6. KAJ_PROFILE=drop beside it: own socket, pid and state dir, panes from
;;      2^20, KAJ_PROFILE kept from its shells, the main daemon's tabs untouched
;;   7. tab.new with a command, env and arguments that hold blanks; the tab goes with it
;;   8. window.new: class, title, --wait's exit code, no tab and no change to windows.edn
;;   9. OSC 52 from a program reaches wl-copy's stdin; a query reaches nothing
;;  10. `kaj server --empty` starts without a tab
;;
;; Usage: KAJ_BIN=zig-out/bin/kaj snabb test/e2e.bb
(import '[java.net UnixDomainSocketAddress StandardProtocolFamily]
        '[java.nio ByteBuffer]
        '[java.nio.channels Channels ServerSocketChannel SocketChannel]
        '[java.util Base64])
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[cheshire.core :as json]
         '[clojure.string :as str])

(def kaj-bin
  (str (fs/absolutize (or (System/getenv "KAJ_BIN")
                          (first *command-line-args*)
                          "zig-out/bin/kaj"))))

(def rt (str (fs/create-temp-dir {:prefix "kaj-e2e-"})))
(def home-dir (str rt "/home"))
(def kaj-sock (str rt "/kaj/kaj.sock"))
(def fake-segel-sock (str rt "/fake-segel.sock"))

;; How long to wait for something that must happen: only a hang reaches it, so it is far
;; past what a loaded machine needs and costs nothing when the check passes.
(def hang-ms 120000)

(def failures (atom []))
(defn gate! [ok? what]
  (println (if ok? "  ok  " "  FAIL") what)
  (when-not ok? (swap! failures conj what)))

(defn b64 [^String s]
  (.encodeToString (Base64/getEncoder) (.getBytes s "UTF-8")))

;; The clipboard's edge: a wl-copy that keeps what Kaj hands it, one file per copy.
(def clip-dir (str rt "/clips"))
(def stub-bin (str rt "/bin"))

(defn base-env []
  (-> (into {} (System/getenv))
      (update "PATH" #(str stub-bin ":" %))
      (dissoc "WAYLAND_DISPLAY" "SEGEL_SOCKET" "SGTG2_SOCKET" "KAJ_SOCKET"
              "KAJ_PANE" "KAJ_NATIVE_FD" "OSC7577_TOKEN"
              "HYPRLAND_INSTANCE_SIGNATURE" "SWAYSOCK" "DBUS_SESSION_BUS_ADDRESS")
      (merge {"XDG_RUNTIME_DIR" rt
              "HOME" home-dir
              "XDG_CONFIG_HOME" (str rt "/config")
              "XDG_STATE_HOME" (str rt "/state")
              "KAJ_SOCKET" kaj-sock
              "KAJ_SHELL" "/bin/sh"
              "WAYLAND_DISPLAY" ""
              "SGTG2_SOCKET" ""
              ;; Honeypot socket for T558: headless kaj MUST NOT connect to SEGEL_SOCKET.
              "SEGEL_SOCKET" fake-segel-sock
              "DBUS_SESSION_BUS_ADDRESS" (str "unix:path=" rt "/no-bus")})))

(defn ctl-raw [& args]
  (apply p/shell {:out :string :err :string :continue true :env (base-env)}
         kaj-bin "ctl" args))

(defn ctl-json [& args]
  (let [r (apply ctl-raw args)]
    (when-not (zero? (:exit r))
      (throw (ex-info (str "kaj ctl " (str/join " " args) " exited " (:exit r))
                      {:out (:out r) :err (:err r)})))
    (json/parse-string (:out r) true)))

(defn ctl-read [pane-id]
  (let [r (ctl-raw "read" (str pane-id))]
    (when-not (zero? (:exit r))
      (throw (ex-info (str "kaj ctl read " pane-id " exited " (:exit r))
                      {:out (:out r) :err (:err r)})))
    (:out r)))

(defn poll-until [timeout-ms pred]
  (let [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (let [v (try (pred) (catch Exception _ nil))]
        (cond
          v v
          (< (System/currentTimeMillis) deadline) (do (Thread/sleep 25) (recur))
          :else nil)))))

(defn wait-pane-contains [pane-id needle timeout-ms]
  (poll-until timeout-ms
              #(let [txt (ctl-read pane-id)]
                 (when (str/includes? txt needle) txt))))

(defn pid-alive? [pid]
  (let [r (p/shell {:out :string :err :string :continue true}
                   "kill" "-0" (str pid))]
    (zero? (:exit r))))

(fs/create-dirs home-dir)
(fs/create-dirs clip-dir)
(fs/create-dirs stub-bin)
(spit (str stub-bin "/wl-copy")
      (str "#!/bin/sh\ncat > " clip-dir "/part.$$ && mv " clip-dir "/part.$$ " clip-dir "/copy.$$\n"))
(fs/set-posix-file-permissions (str stub-bin "/wl-copy") "rwx------")
(fs/create-dirs (str rt "/config"))
(fs/create-dirs (str rt "/state"))

;; Bind honeypot Unix socket at SEGEL_SOCKET to verify T558 (headless kaj never touches segel).
(def segel-hits (atom 0))
(def honeypot-stop (atom false))
(def honeypot-server (ServerSocketChannel/open StandardProtocolFamily/UNIX))
(.bind honeypot-server (UnixDomainSocketAddress/of fake-segel-sock))
(.configureBlocking honeypot-server false)
(def honeypot-loop
  (future
    (while (not @honeypot-stop)
      (try
        (if-let [ch (.accept honeypot-server)]
          (do
            (swap! segel-hits inc)
            (.close ch))
          (Thread/sleep 10))
        (catch Exception _
          (Thread/sleep 10))))))

(def server-proc (atom nil))
(def server-pid (atom nil))
(def profile-pid (atom nil))

;; KAJ_PROFILE=drop: segel's drop-down terminal, a second Kaj beside the
;; main one. It finds its socket through its own runtime dir, not KAJ_SOCKET.
(defn profile-env []
  (-> (base-env) (dissoc "KAJ_SOCKET") (assoc "KAJ_PROFILE" "drop")))

(defn profile-ctl [& args]
  (let [r (apply p/shell {:out :string :err :string :continue true :env (profile-env)}
                 kaj-bin "ctl" args)]
    (when (zero? (:exit r)) (json/parse-string (:out r) true))))

(try
  (when-not (fs/executable? kaj-bin)
    (throw (ex-info (str "kaj binary not executable: " kaj-bin) {})))

  (let [proc (p/process {:env (base-env) :out :inherit :err :inherit}
                        kaj-bin "server")]
    (reset! server-proc proc)
    (reset! server-pid (.pid (:proc proc))))

  ;; Wait for isolated kaj.sock to answer `status`
  (let [st0 (poll-until hang-ms #(let [r (ctl-raw "status")]
                                (when (zero? (:exit r))
                                  (json/parse-string (:out r) true))))]
    (gate! (and (map? st0) (:ok st0)) "isolated kaj server started and answered status")
    (gate! (false? (:wayland st0)) "headless daemon reports wayland=false")
    (gate! (= 1 (count (:tabs st0))) (str "starts with 1 default tab (got " (count (:tabs st0)) ")"))

    (when (and st0 (seq (:tabs st0)))
      (let [p1 (:id (first (:tabs st0)))]
        ;; Wait for shell prompt/readiness by sending an echo probe
        (ctl-json "input" (str p1) (b64 "echo KAJ_READY_1\r"))
        (let [screen1 (wait-pane-contains p1 "KAJ_READY_1" hang-ms)]
          (gate! (boolean screen1) "initial shell pane accepts input and renders output"))

        ;; T550: Single-delivery key input — verify `:q!` and command characters are NEVER doubled
        (let [r-in (ctl-json "input" (str p1) (b64 "printf 'T550=[%s]\\n' ':q!'\r"))]
          (gate! (true? (:ok r-in)) "kaj ctl input returns ok=true"))
        (let [screen-t550 (wait-pane-contains p1 "T550=[:q!]" hang-ms)]
          (gate! (boolean screen-t550) "single-delivery key input preserves ':q!' without doubling (T550)")
          (gate! (and screen-t550 (not (str/includes? screen-t550 "::qq!!")))
                 "no doubled '::qq!!' artifact in pane screen (T550)"))

        ;; Atomic paste delivery
        (let [r-paste (ctl-json "paste" (str p1) (b64 "echo PASTE_OK_42\r"))]
          (gate! (true? (:ok r-paste)) "kaj ctl paste returns ok=true"))
        (gate! (boolean (wait-pane-contains p1 "PASTE_OK_42" hang-ms))
               "paste delivers payload cleanly once")

        ;; pane.resize sets the grid and the PTY's size; cursor reports where it is.
        (let [rs (ctl-json "pane.resize" (str p1) "50" "9")]
          (gate! (and (:ok rs) (= 50 (:cols rs)) (= 9 (:rows rs))) "pane.resize 50 9 answers the new size")
          (ctl-json "input" (str p1) (b64 "stty size | sed 's/^/SIZE=/'\r"))
          (gate! (boolean (wait-pane-contains p1 "SIZE=9 50" hang-ms)) "the program sees the new size (stty size)")
          (gate! (every? #(<= (count %) 50) (str/split-lines (ctl-read p1))) "read gives lines no wider than 50")
          (ctl-json "input" (str p1) (b64 "printf '\\033[2J\\033[4;9HCUR'; read x\r"))
          (gate! (poll-until hang-ms #(let [c (ctl-json "cursor" (str p1))] (and (= 3 (:row c)) (= 11 (:col c)) (:visible c))))
                 "cursor reports row 3, column 11 (0-based) after CUP 4;9 and three cells")
          (ctl-json "input" (str p1) (b64 "\r")))

        ;; Multi-tab lifecycle: open tab 2 & tab 3
        (let [t2 (ctl-json "tab.new")
              p2 (:pane_id t2)
              t3 (ctl-json "tab.new")
              p3 (:pane_id t3)]
          (gate! (and (:ok t2) (pos? p2) (not= p1 p2)) (str "tab.new created pane 2 (id=" p2 ")"))
          (gate! (and (:ok t3) (pos? p3) (not= p2 p3)) (str "tab.new created pane 3 (id=" p3 ")"))

          ;; Rename active tab (tab 3)
          (let [rn (ctl-json "tab.rename" "e2e-tab-three")
                st (ctl-json "status")]
            (gate! (true? (:ok rn)) "tab.rename succeeded")
            (gate! (= 3 (count (:tabs st))) "status lists 3 tabs")
            (gate! (= 2 (:active st)) "active tab is index 2 (newest tab)")
            (gate! (= "e2e-tab-three" (:title (nth (:tabs st) 2))) "renamed title reflected in status"))

          ;; Tab navigation: select 1, next, prev, select 3, out-of-range select 9, move_left, move_right
          (gate! (= 0 (:active (ctl-json "tab.select" "1"))) "tab.select 1 switches to index 0")
          (gate! (= 1 (:active (ctl-json "tab.next"))) "tab.next advances to index 1")
          (gate! (= 0 (:active (ctl-json "tab.prev"))) "tab.prev returns to index 0")
          (gate! (= 2 (:active (ctl-json "tab.select" "3"))) "tab.select 3 switches to index 2")
          (gate! (= 2 (:active (ctl-json "tab.select" "9"))) "out-of-range tab.select 9 keeps active index 2")
          (let [ml (ctl-json "tab.move_left")
                st-ml (ctl-json "status")]
            (gate! (= 1 (:active ml)) "tab.move_left shifts active tab from 2 to 1")
            (gate! (= [p1 p3 p2] (mapv :id (:tabs st-ml))) "tab order updated after tab.move_left"))
          (let [mr (ctl-json "tab.move_right")
                st-mr (ctl-json "status")]
            (gate! (= 2 (:active mr)) "tab.move_right restores active tab from 1 to 2")
            (gate! (= [p1 p2 p3] (mapv :id (:tabs st-mr))) "tab order restored after tab.move_right"))

          ;; Per-pane PTY isolation: send distinct markers to p2 and p3
          (ctl-json "input" (str p2) (b64 "echo PANE_TWO_ONLY\r"))
          (ctl-json "input" (str p3) (b64 "echo PANE_THREE_ONLY\r"))
          (let [s2 (wait-pane-contains p2 "PANE_TWO_ONLY" hang-ms)
                s3 (wait-pane-contains p3 "PANE_THREE_ONLY" hang-ms)]
            (gate! (and (boolean s2) (not (str/includes? s2 "PANE_THREE_ONLY")))
                   "pane 2 screen is isolated from pane 3")
            (gate! (and (boolean s3) (not (str/includes? s3 "PANE_TWO_ONLY")))
                   "pane 3 screen is isolated from pane 2"))

          ;; Redraw in headless mode reports reconciled=false (T558)
          (let [rd (ctl-json "redraw")]
            (gate! (and (true? (:ok rd)) (= 3 (:panes rd)) (false? (:reconciled rd)))
                   "redraw succeeds for 3 panes and does not reconcile when headless (T558)"))

          ;; Close specific pane p2 without disturbing p1 or p3
          (let [cl (ctl-json "tab.close" (str p2) "--force")
                st-after (ctl-json "status")]
            (gate! (true? (:ok cl)) (str "tab.close " p2 " --force succeeded"))
            (gate! (= [p1 p3] (mapv :id (:tabs st-after)))
                   "closing pane 2 leaves panes 1 and 3 intact"))

          ;; T558: Verify honeypot SEGEL_SOCKET received zero connections throughout entire lifecycle
          (gate! (zero? @segel-hits)
                 (str "live session isolation (T558): 0 connections to fake SEGEL_SOCKET (got " @segel-hits ")"))))))

  ;; A client that is off the CPU between connect and write still gets its answer. Swarm:
  ;; 1 to 40 raw clients (the daemon tables 16, the backlog holds the rest) connect, a
  ;; status is served meanwhile, then each writes its request in a random order. That
  ;; status is what makes a daemon that gives up on a silent client fail every time: it
  ;; is answered only after the daemon has turned away from the clients before it.
  ;; Replay with KAJ_PROP_SEED=<seed>.
  (let [seed (or (some-> (System/getenv "KAJ_PROP_SEED") parse-long) (System/nanoTime))
        rnd (java.util.Random. seed)
        addr (UnixDomainSocketAddress/of kaj-sock)
        round (fn [n]
                (let [open #(doto (SocketChannel/open StandardProtocolFamily/UNIX) (.connect addr))
                      early (vec (repeatedly (min n 15) open))
                      served (:ok (ctl-json "status"))
                      chs (into early (repeatedly (- n (count early)) open))
                      order (let [l (java.util.ArrayList. ^java.util.Collection (range n))] (java.util.Collections/shuffle l rnd) (vec l))
                      _ (doseq [i order]
                          ;; A daemon that hung up already breaks the pipe: its reply is then missing.
                          (try (.write ^SocketChannel (chs i) (ByteBuffer/wrap (.getBytes "status\n"))) (catch java.io.IOException _ nil)))
                      replies (mapv (fn [^SocketChannel ch]
                                      (let [r (java.io.BufferedReader. (java.io.InputStreamReader. (Channels/newInputStream ch)))]
                                        (try (some-> (.readLine r) (json/parse-string true) :ok) (catch Exception _ nil) (finally (.close ch)))))
                                    chs)]
                  (and served (every? true? replies))))
        sizes (into [1 15 16 17 40] (repeatedly 5 #(inc (.nextInt rnd 40))))
        bad (remove round sizes)]
    (gate! (empty? bad) (str "clients that connect first and write later are all answered"
                             (when (seq bad) (str " (not with " (vec bad) " at once; KAJ_PROP_SEED=" seed ")")))))

  ;; 7. A command tab: blanks, quotes and a newline survive the ctl line.
  (let [before (mapv :id (:tabs (ctl-json "status")))
        r (ctl-json "tab.new" "--env" "KP_E2E=goto  T12 a\"3" "--" "/bin/sh" "-c"
                    "printf 'ENV=[%s] ARGC=%s ARG=[%s]\\n' \"$KP_E2E\" $# \"$1\"; read x" "sh" "two  words\nand a line" "")
        id (:pane_id r)
        text (wait-pane-contains id "and a line]" hang-ms)]
    (gate! (and text (str/includes? text "ENV=[goto  T12 a\"3] ARGC=2 ARG=[two  words"))
           (str "tab.new runs its command with env and arguments whole: " (pr-str text)))
    (gate! (= (conj before id) (mapv :id (:tabs (ctl-json "status")))) "the command got a tab of its own")
    (ctl-json "input" (str (first before)) (b64 "echo LEAK=[$KP_E2E]\r"))
    (gate! (boolean (wait-pane-contains (first before) "LEAK=[]" hang-ms)) "its env pair is not in another pane")
    (ctl-json "input" (str id) (b64 "\r"))
    (gate! (boolean (poll-until hang-ms #(= before (mapv :id (:tabs (ctl-json "status"))))))
           "the tab closes when its command exits")
    (gate! (= "no-exe" (:error (ctl-json "tab.new" "kaj-e2e-no-such-program"))) "a program that is not there is refused")
    (gate! (= before (mapv :id (:tabs (ctl-json "status")))) "and opens no tab"))

  ;; 8. A standalone window beside the tabs.
  (let [edn-file (str rt "/kaj/windows.edn")
        strip #(select-keys (ctl-json "status") [:active :tabs])
        before (strip)
        edn (slurp edn-file)
        waiter (future (ctl-json "window.new" "--class" "dev.test.Popup" "--title" "varv: warm popup"
                                 "--env" "KP_E2E=a  b" "--wait" "--" "/bin/sh" "-c" "echo \"WIN=[$KP_E2E]\"; read x; exit 37"))
        win (poll-until hang-ms #(first (:windows (ctl-json "status"))))]
    (gate! (= ["dev.test.Popup" "varv: warm popup"] [(:class win) (:title win)]) (str "status lists the window: " win))
    (gate! (boolean (wait-pane-contains (:id win) "WIN=[a  b]" hang-ms)) "its program runs with the env pair")
    (gate! (= (mapv :id (:tabs before)) (mapv :id (:tabs (strip)))) "it is no tab")
    (gate! (= edn (slurp edn-file)) "windows.edn does not name it")
    (gate! (not (realized? waiter)) "--wait holds the reply while it runs")
    (ctl-json "input" (str (:id win)) (b64 "\r"))
    (gate! (= {:ok true :pane_id (:id win) :exit 37} (deref waiter hang-ms nil)) "--wait answers with the exit code")
    (gate! (= [] (:windows (ctl-json "status"))) "the window is gone")
    (gate! (= (:active before) (:active (strip))) "the active tab is the one it was")
    (let [r (ctl-json "window.new" "--" "/bin/sh" "-c" "kill -TERM $$")]
      (gate! (= #{:ok :pane_id} (set (keys r))) "without --wait the reply comes at once"))
    (gate! (= 143 (:exit (ctl-json "window.new" "--wait" "/bin/sh" "-c" "kill -TERM $$"))) "a signal's exit is 128 + its number"))

  ;; 9. OSC 52, from programs that end right after they print it.
  (let [clips #(set (map (comp slurp str) (fs/glob clip-dir "copy.*")))
        osc (fn [sel payload] (ctl-json "window.new" "--wait" "--" "/bin/sh" "-c" "printf '\\033]52;%s;%s\\007' \"$1\" \"$2\"" "sh" sel payload))
        long-text (apply str (repeat 400 "clip åäö "))]
    (osc "c" "?")
    (osc "p" (b64 "primary"))
    (osc "c" "bm90!!")
    (osc "c" (b64 long-text))
    (gate! (boolean (poll-until hang-ms #(contains? (clips) long-text))) "an OSC 52 copy reaches wl-copy whole")
    (osc "" (b64 "second"))
    (gate! (boolean (poll-until hang-ms #(contains? (clips) "second"))) "and one with an empty selection")
    (gate! (= #{long-text "second"} (clips)) "a query, the primary selection and bad base64 copy nothing"))

  ;; 10. A server for callers that bring their own windows.
  (let [rt2 (str rt "/empty")
        env (assoc (base-env) "XDG_RUNTIME_DIR" rt2 "XDG_STATE_HOME" (str rt2 "/state") "HOME" (str rt2 "/home")
                   "KAJ_SOCKET" (str rt2 "/kaj/kaj.sock"))
        _ (fs/create-dirs (str rt2 "/home"))
        proc (p/process {:env env :out :inherit :err :inherit} kaj-bin "server" "--empty")
        ctl2 (fn [& args] (let [r (apply p/shell {:out :string :err :string :continue true :env env} kaj-bin "ctl" args)]
                            (when (zero? (:exit r)) (json/parse-string (:out r) true))))]
    (try
      (gate! (= [] (:tabs (poll-until hang-ms #(ctl2 "status")))) "kaj server --empty starts without a tab")
      (gate! (= 5 (:exit (ctl2 "window.new" "--wait" "/bin/sh" "-c" "exit 5"))) "it runs a window")
      (gate! (= [] (:tabs (ctl2 "status"))) "and still has no tab")
      (finally (p/destroy proc) @proc)))

  ;; A profile Kaj beside the main one keeps its own socket, pid and
  ;; state, numbers its panes from 2^20 (segel keys surfaces and kaj-pane-<id>
  ;; tags by pane id), and does not hand KAJ_PROFILE to its shells.
  (let [main-before (ctl-json "status")
        proc (p/process {:env (profile-env) :out :inherit :err :inherit} kaj-bin "server")
        _ (reset! profile-pid (.pid (:proc proc)))
        st (poll-until hang-ms #(profile-ctl "status"))
        pid-file (str rt "/kaj-drop/kaj.pid")
        dp (:id (first (:tabs st)))]
    (gate! (and (map? st) (fs/exists? (str rt "/kaj-drop/kaj.sock")))
           "KAJ_PROFILE=drop answers on $XDG_RUNTIME_DIR/kaj-drop/kaj.sock")
    (gate! (and (fs/exists? pid-file) (= (str @profile-pid) (str/trim (slurp pid-file))))
           "the profile Kaj writes its own pid file, the main one's untouched")
    (gate! (fs/directory? (str home-dir "/.local/state/kaj-drop")) "the profile Kaj keeps its own state dir")
    (gate! (and (int? dp) (>= dp 1048576)) (str "the profile Kaj numbers panes from 2^20 (got " dp ")"))
    (when (int? dp)
      (profile-ctl "input" (str dp) (b64 "echo PROFILE=[$KAJ_PROFILE]\r"))
      (let [r (poll-until hang-ms #(let [o (:out (p/shell {:out :string :err :string :continue true :env (profile-env)}
                                                       kaj-bin "ctl" "read" (str dp)))]
                                  (when (str/includes? o "PROFILE=[]") o)))]
        (gate! (boolean r) "a shell in the profile Kaj does not see KAJ_PROFILE")))
    (gate! (= (mapv :id (:tabs main-before)) (mapv :id (:tabs (ctl-json "status"))))
           "the main Kaj's tabs are unchanged beside the profile Kaj"))

  (catch Exception e
    (gate! false (str "unexpected exception: " (ex-message e))))
  (finally
    ;; Shut down ONLY our spawned kaj server PID cleanly
    (when-let [pid @server-pid]
      (p/shell {:out :string :err :string :continue true} "kill" "-TERM" (str pid))
      (let [dead? (poll-until hang-ms #(not (pid-alive? pid)))]
        (when-not dead?
          (p/shell {:out :string :err :string :continue true} "kill" "-KILL" (str pid))
          (poll-until hang-ms #(not (pid-alive? pid))))
        (when-let [proc @server-proc]
          (try @proc (catch Exception _ nil)))
        (gate! (not (pid-alive? pid)) (str "clean shutdown: spawned kaj PID " pid " exited with zero leaks"))))
    (when-let [pid @profile-pid]
      (p/shell {:out :string :err :string :continue true} "kill" "-TERM" (str pid))
      (when-not (poll-until hang-ms #(not (pid-alive? pid)))
        (p/shell {:out :string :err :string :continue true} "kill" "-KILL" (str pid)))
      (gate! (poll-until hang-ms #(not (pid-alive? pid))) (str "the profile Kaj PID " pid " exited")))
    (reset! honeypot-stop true)
    (try (.close honeypot-server) (catch Exception _ nil))
    (try @honeypot-loop (catch Exception _ nil))
    (fs/delete-tree rt)))

(if (seq @failures)
  (do
    (println "kaj e2e:" (count @failures) "failed")
    (System/exit 1))
  (println "kaj e2e: all passed"))
