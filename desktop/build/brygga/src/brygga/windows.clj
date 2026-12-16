(ns brygga.windows
  "brygga windows hub (T225, docs/brygga-one-parser.html):
  every Rex pane is a Wayland window of its own drawn by brygga-panes
  (libghostty-vt), and segel tiles and tabs them.

  This bb process is the hub. It holds the Rex connections, the model
  (brygga.model) and the engine (rexmux.engine), and serves a Unix socket
  brygga-panes connects to.

  brygga.slots says which window shows which pane. For a pane the hub takes
  the block, sizes it to its window, waits for Rex's answer, then connects
  the stream, so the snapshot brygga-panes paints is at the window's size.
  The stream's bytes go from its reader thread straight to brygga-panes;
  keys go from the relay's reader thread straight to Rex. A window the person
  closes (brygga-panes says so with an x frame) closes its Rex tab, as Alt+W
  does, asking first for an editor or a live agent (brygga.model/window-closed,
  T482); a window lost any other way opens again: no program goes on unseen.
  brygga.place places the windows.

  The panes draw no chrome: Alt+Space is segel's leader tree for Rex
  (local-rex), whose keys run commands over the hub's socket; the minibuffer
  (M-x, picks, prompts) opens in segel's palette (brygga.model/overlay), and
  tiny fingers label the tokens over the pane's window, or list them in the
  launcher when the window manager cannot say where it is; the echo line is
  a notification; tabs and agent states are the windows' titles in segel's
  tab bar; and an agent that starts wanting the person rings its window's
  bell, which segel shows as urgent."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [brygga.external :as external]
            [brygga.hints :as hints]
            [brygga.place :as place]
            [brygga.main :as main]
            [brygga.model :as model]
            [brygga.rex :as rex]
            [brygga.slots :as slots]
            [brygga.ws :as ws]
            [rexmux.engine :as engine])
  (:import [java.io DataInputStream DataOutputStream]
           [java.net StandardProtocolFamily UnixDomainSocketAddress]
           [java.nio.channels Channels ServerSocketChannel]
           [java.util.concurrent LinkedBlockingQueue]))

(def window-class "dev.engstrand.RexPane")

(defn socket-path
  "The hub's socket: BRYGGA_WINDOWS_SOCKET, else one per Wayland display
  in the runtime directory."
  []
  (or (not-empty (System/getenv "BRYGGA_WINDOWS_SOCKET"))
      (str (or (System/getenv "XDG_RUNTIME_DIR") (System/getProperty "java.io.tmpdir"))
           "/brygga-windows-" (str/replace (or (System/getenv "WAYLAND_DISPLAY") "wayland-0") "/" "_") ".sock")))

(defn windows-file
  "Where the hub says which window shows which pane, beside its socket:
  {:session id :wins {block window} :focus window :tabs [...]}, :focus the
  window of Rex's focused pane, which mux-tab focuses from another app
  (T301), :tabs as tab-windows gives them. Cmd+F's chooser (desktop/bin/winhint)
  reads it to name the pane windows it hints and to leave them out of its
  list (T273)."
  []
  (str/replace (socket-path) #"\.sock$" ".edn"))

(defn tab-windows
  "Rex's tabs in order, as segel's tab keys read them from windows-file
  (T421): {:label :focus :wins}, :focus the window of the pane Rex remembers
  for the tab (its first pane's when none), :wins every window it shows."
  [m v wins]
  (vec (for [w (:windows v)]
         {:label (str (model/tab-label m w))
          :focus (or (get wins (:focused w)) (get wins (:block (first (:tiles w)))))
          :wins (vec (keep #(get wins (:block %)) (:tiles w)))})))

(defn publish-windows!
  "Write NOW to windows-file."
  [now]
  (try (let [f (windows-file) tmp (str f ".tmp")]
         (spit tmp (pr-str now))
         (fs/move tmp f {:replace-existing true :atomic-move true}))
       (catch Exception _ nil)))

(defn chord-key
  "The key press a pane window's 'c' frame names, such as ctrl+2, as
  brygga.keys reads one: {:key \"2\" :ctrl true}. brygga-panes sends Ctrl+1..9
  (Cmd+N through roder) this way rather than as terminal bytes, so the hub
  runs the keymap's command, tab N or the last tab, as the one-window client
  does (T225). Nil for anything else."
  [s]
  (let [parts (str/split (str s) #"\+")
        mods (set (butlast parts))
        k (last parts)]
    (when (and (seq k) (every? #{"ctrl" "alt" "shift" "super"} mods))
      (cond-> {:key k}
        (mods "ctrl") (assoc :ctrl true) (mods "alt") (assoc :alt true)
        (mods "shift") (assoc :shift true) (mods "super") (assoc :super true)))))

;; ---- relay frames: a type byte, a 4-byte big-endian length, the payload ----

(defn frame-bytes ^bytes [type ^bytes payload]
  (let [n (alength payload)
        out (byte-array (+ 5 n))]
    (aset out 0 (unchecked-byte (int type)))
    (aset out 1 (unchecked-byte (bit-shift-right n 24)))
    (aset out 2 (unchecked-byte (bit-shift-right n 16)))
    (aset out 3 (unchecked-byte (bit-shift-right n 8)))
    (aset out 4 (unchecked-byte n))
    (System/arraycopy payload 0 out 5 n)
    out))

(defn send!
  "Send a frame to relay connection C; false when it is gone."
  [{:keys [^java.io.OutputStream out lock]} type ^bytes payload]
  (try (locking lock (.write out (frame-bytes type payload)) (.flush out)) true
       (catch Exception _ false)))

(defn read-frame
  "The next frame from IN as [type-char payload], or nil at the end."
  [^DataInputStream in]
  (try (let [t (.readUnsignedByte in)
             n (.readInt in)
             b (byte-array n)]
         (.readFully in b)
         [(char t) b])
       (catch java.io.IOException _ nil)))

(defn title-bytes
  "The escape code that names a window TITLE, control characters dropped."
  ^bytes [title]
  (.getBytes (str "\u001b]2;" (str/replace (str title) #"[\u0000-\u001f\u007f]" " ") "\u0007") "UTF-8"))

(defn join-bytes ^bytes [^bytes a ^bytes b]
  (let [r (byte-array (+ (alength a) (alength b)))]
    (System/arraycopy a 0 r 0 (alength a))
    (System/arraycopy b 0 r (alength a) (alength b))
    r))

(defn utf8-cut
  "How many of BYTES' first N make whole UTF-8 characters: a character cut
  at the end waits for the next read."
  [^bytes bytes n]
  (let [lead (fn [b] (let [b (bit-and 0xff b)] (cond (< b 0x80) 1 (< b 0xc0) 0 (< b 0xe0) 2 (< b 0xf0) 3 :else 4)))]
    (loop [i (dec n) back 1]
      (cond (or (neg? i) (> back 4)) n
            :else (let [l (lead (aget bytes i))]
                    (cond (zero? l) (recur (dec i) (inc back))
                          (< back l) i
                          :else n))))))

;; ---- brygga-panes: the pane windows (T232 step 4) ----

(def open-wait-ms
  "How long a window brygga-panes --open asked for has to say hello before
  the hub opens it again (BRYGGA_OPEN_WAIT_MS for tests)."
  (or (some-> (System/getenv "BRYGGA_OPEN_WAIT_MS") parse-long) 5000))

(defn pane-config
  "desktop/configs/brygga/pane, loaded after the person's Ghostty config."
  []
  (let [linked (str (fs/path (or (System/getenv "XDG_CONFIG_HOME") (str (fs/home) "/.config")) "brygga" "pane"))
        here (str (fs/normalize (fs/path (fs/parent (System/getProperty "babashka.config")) ".." ".." "configs" "brygga" "pane")))]
    ;; The copy beside this code first: it matches the code (a workspace's tests).
    (some #(when (fs/exists? %) %) [here linked])))

(defn panes-program
  "brygga-panes binary: BRYGGA_PANES, else on PATH, else the checkout's target/ build."
  []
  (or (not-empty (System/getenv "BRYGGA_PANES"))
      (some-> (fs/which "brygga-panes") str)
      (let [t (some-> (System/getProperty "babashka.config") fs/parent (fs/path "target" "brygga-panes") str)]
        (when (and t (fs/executable? t)) t))
      "brygga-panes"))

(defn panes-open-argv [panes sock slot]
  [panes "--open" sock (str slot)])

(defn panes-control-path
  "brygga-panes' control socket, as csrc/brygga-panes.c names it: one per
  Wayland display in the runtime directory."
  []
  (str (or (not-empty (System/getenv "XDG_RUNTIME_DIR")) "/tmp")
       "/brygga-panes-" (str/replace (or (not-empty (System/getenv "WAYLAND_DISPLAY")) "wayland-0") "/" "_") ".sock"))

(defn retire-panes!
  "Make the running brygga-panes stop taking windows, so the next --open
  starts the installed build: its control line retire frees the path, and
  it exits once its last window closes. A build from before retire answers
  nothing, so its socket file goes instead and make refresh stops it by pid.
  Returns :retired, :unlinked or :none."
  []
  (let [path (panes-control-path)]
    (if-not (fs/exists? path)
      :none
      (let [answer (try (with-open [ch (java.nio.channels.SocketChannel/open (UnixDomainSocketAddress/of path))]
                          (let [out (Channels/newOutputStream ch)
                                in (java.io.BufferedReader. (java.io.InputStreamReader. (Channels/newInputStream ch) "UTF-8"))]
                            (.write out (.getBytes "retire\n" "UTF-8"))
                            (.flush out)
                            (deref (future (.readLine in)) 2000 nil)))
                        (catch Exception _ nil))]
        (if (some-> answer (str/starts-with? "ok"))
          :retired
          (do (fs/delete-if-exists path) :unlinked))))))

(defn tab-labels
  "Each tab's window (WINS: block to window) to what its pill in segel's
  tab bar reads: an agent's state icon, the tab's number among the tabs
  that have a window, which is the bar's order, and its name. Numbered so,
  a closed tab's neighbours renumber in the same reconcile that drops it,
  before Rex's view and the windows' titles follow (T440)."
  [m wins]
  (let [v (model/view m)
        tabs (filter #(wins (some-> % :tiles first :block)) (:windows v))]
    (into {} (map-indexed (fn [i w]
                            (let [b (:block (first (:tiles w)))
                                  agent (some #(when (= b (:block %)) %) (:agents m))]
                              [(wins b) (str (when agent (str (model/icon (:state agent)) " "))
                                             (inc i) " " (or (model/tab-label m w) ""))]))
                          tabs))))

(defn window-title
  "The title of BLOCK's window, which the compositor's tab bar shows: for a
  tab's first pane the tab's number and name, else the pane's program and
  directory; an agent's state icon first."
  [m block]
  (let [v (model/view m)
        tabs (vec (:windows v))
        i (first (keep-indexed (fn [i w] (when (some #(= block (:block %)) (:tiles w)) i)) tabs))
        w (when i (nth tabs i))
        agent (some #(when (= block (:block %)) %) (:agents m))]
    (when w
      (str (when agent (str (model/icon (:state agent)) " "))
           (if (= block (:block (first (:tiles w))))
             (str (inc i) " " (or (model/tab-label m w) ""))
             (or (model/pane-title m block) "pane"))))))

;; ---- what the panes cannot show: the minibuffer, tiny fingers, echoes ----

(defn new-size?
  "Whether relay C's grid SIZE for SLOT is news to size the pane by: C must
  still be the slot's relay. In make refresh's handover the old window lives
  on beside the new one and is squeezed as that one maps; a size it sends
  then would resize Rex to it while the new window draws, and the two
  terminals disagree from then on, which tiny fingers' labels show (T272)."
  [app slot size c]
  (and (identical? c (get-in app [:relays slot]))
       (not= size (get-in app [:sizes slot]))))

(defn drawn-grid
  "What brygga-panes says of a window's grid after its COLS and ROWS: [CW CH]
  the cell and PX PY the padding, in pixels, as it draws them. [CW CH PX PY],
  [CW CH] from a build that sends no padding, nil from one that sends no cell."
  [[cw ch px py]]
  (when (and cw ch (pos? cw) (pos? ch))
    (if (and px py (>= px 0) (>= py 0)) [cw ch px py] [cw ch])))

(defn screen-lines
  "The visible screen in terminal.format's text CONTENT, screen and
  scrollback: its last ROWS lines."
  [content rows]
  (let [ls (str/split (str content) #"\n" -1)
        ls (if (and (seq ls) (= "" (peek ls))) (pop ls) ls)]
    (vec (take-last (max 1 rows) ls))))

(defn- segel-request!
  "One interactive overlay request on segel's IPC socket ($SEGEL_SOCKET)."
  [req]
  (let [path (or (not-empty (System/getenv "SEGEL_SOCKET")) "/tmp/segel.sock")]
    (with-open [ch (java.nio.channels.SocketChannel/open (UnixDomainSocketAddress/of path))]
      (let [out (Channels/newOutputStream ch)
            in (java.io.BufferedReader. (java.io.InputStreamReader. (Channels/newInputStream ch) "UTF-8"))]
        (.write out (.getBytes (str (pr-str [:request req]) "\n") "UTF-8"))
        (.flush out)
        (.shutdownOutput ch)
        (edn/read-string (.readLine in))))))

(defn- overlay-request!
  "An interactive overlay request, which segel draws."
  [req]
  (segel-request! req))

(defn ask-overlay!
  "Ask the person brygga.model/overlay O in segel's launcher and return the
  chosen :value, the typed text, or nil. BRYGGA_PICK_CMD (tests) is asked
  instead: O's EDN on its stdin, the answer on its stdout."
  [o]
  (if-let [cmd (not-empty (System/getenv "BRYGGA_PICK_CMD"))]
    (not-empty (str/trim (:out (p/sh {:in (pr-str (dissoc o :token))} "bash" "-c" cmd))))
    (let [reply (overlay-request! {:op :request :name :palette
                                   :args {:prompt (:prompt o) :free (:free o) :source "Rex" :entries (:entries o)}})]
      (when-not (:ok reply) (throw (ex-info (str "Overlay: " (:error reply)) reply)))
      (:value reply))))

(defn- config-lines
  "The lines of Ghostty config FILE with each config-file it names read in
  its place, a relative one from FILE's directory and a ? one optional, as
  Ghostty and brygga-panes read them (tokens.conf sets the padding, T447)."
  [file seen]
  (when (and file (fs/exists? file) (not (contains? seen (str (fs/canonicalize file)))))
    (let [seen (conj seen (str (fs/canonicalize file)))]
      (mapcat (fn [l]
                (if-let [[_ f] (re-matches #"\s*config-file\s*=\s*\"?\??([^\"]+?)\"?\s*" l)]
                  (config-lines (str (fs/path (fs/parent (fs/absolutize file)) f)) seen)
                  [l]))
              (str/split-lines (slurp file))))))

(defn padding
  "The pane windows' padding in points, [x y], as brygga-panes reads it: the
  person's Ghostty config and the files it includes, then BRYGGA_PANES_CONFIG;
  2 each by default. Only for a brygga-panes that reports no padding of its
  own (brygga.hints/rects)."
  []
  (let [home (or (not-empty (System/getenv "XDG_CONFIG_HOME")) (str (System/getProperty "user.home") "/.config"))
        lines (mapcat #(config-lines % #{})
                      [(str home "/ghostty/config") (not-empty (System/getenv "BRYGGA_PANES_CONFIG"))])
        value (fn [k d] (or (some->> lines
                                     (keep #(second (re-matches (re-pattern (str "\\s*" k "\\s*=\\s*([0-9.]+).*")) %)))
                                     last parse-double)
                            d))]
    [(value "window-padding-x" 2) (value "window-padding-y" 2)]))

(defn ask-hints!
  "Ask the person to pick one of tiny fingers' TARGETS by its label, drawn
  over it at RECTS (brygga.hints/rects) by segel's :window-hints, as Cmd+F's
  winhint does for windows. Returns the picked target's index as a string,
  the answer brygga.model/overlay-answer takes, or nil. BRYGGA_PICK_CMD (tests)
  gets the request's EDN on its stdin and answers a label."
  [targets rects]
  (let [args {:targets rects :style :token}
        label (if-let [cmd (not-empty (System/getenv "BRYGGA_PICK_CMD"))]
                (not-empty (str/trim (:out (p/sh {:in (pr-str {:window-hints args :texts (into {} (map (juxt :hint :text)) targets)})} "bash" "-c" cmd))))
                (let [reply (overlay-request! {:op :request :name :window-hints :args args})]
                  (when-not (:ok reply) (throw (ex-info (str "Overlay: " (:error reply)) reply)))
                  (:value reply)))]
    (some (fn [[i t]] (when (= label (:hint t)) (str i))) (map-indexed vector targets))))

(defn echo!
  "Show the model's echo line TEXT as a short notification (BRYGGA_ECHO_FILE,
  for tests, gets it as a line instead)."
  [text]
  (if-let [f (System/getenv "BRYGGA_ECHO_FILE")]
    (spit f (str text "\n") :append true)
    (p/process ["notify-send" "-a" "Rex" "-t" "2500" "-h" "string:x-canonical-private-synchronous:rex-echo" "Rex" text]
               {:out :discard :err :discard})))

;; ---- the hub ----

(defn run
  "Run the hub. OPTS: :config, :label, :session,
  :class (the windows' class), :wm (brygga.place's window manager, nil for none)."
  [{:keys [config label session class wm grace-ms]}]
  (let [class (or class window-class)
        log (fn [& xs] (when-let [f (System/getenv "BRYGGA_LOG")] (spit f (str (str/join " " xs) "\n") :append true)))
        wm (some-> wm (assoc :log-fn log))
        sock (socket-path)
        cfg (assoc (main/load-config (or config (main/config-path)))
                   :extra-commands [main/reload-command])
        servers (mapv #(select-keys % [:label :address]) (or (seq (:servers cfg)) [{:label "local" :address nil}]))
        panes (panes-program)
        q (LinkedBlockingQueue.)
        put! (fn [ev] (.put q ev))
        now #(quot (System/nanoTime) 1000000)
        env (into {} (keep (fn [k] (when-let [v (System/getenv k)] [k v]))) ["REX_SERVER" "HOME"])
        app (atom {:m (model/new-model servers {:startup (:startup cfg) :shell (:shell cfg) :prefer-session session
                                                 :env env})
                   :conns {} :tags {} :streams {} :engine (engine/initial-state cfg)
;; Slot numbers new to this run, apart from the windows an earlier hub left.
                   :slots (assoc (slots/new-state) :next (* 1000 (mod (quot (System/currentTimeMillis) 1000) 1000000)))
                   :relays {} :sizes {} :ready {} :titles {} :wins {} :placed nil
                   ;; Where the session's windows were last (brygga.place/remember!),
                   ;; and BRYGGA_FOCUS=1 (mux-tab's start): focus them once.
                   :home (when wm (:workspace (place/remembered label)))
                   :raise? (= "1" (System/getenv "BRYGGA_FOCUS"))})
        ;; The hot paths read routes: block to its relay, slot to block.
        routes (atom {:block {} :slot {}})
        engine-io (assoc (engine/make-io cfg "brygga") :log #(log "engine" %))
        sc-exec (java.util.concurrent.Executors/newSingleThreadExecutor)
        ;; A request is sent and its tag stored under this lock, which the
        ;; reply's handler takes too, so a quick reply cannot find no tag.
        sends (Object.)
        server (atom nil)
        settle-at (+ (quot (System/nanoTime) 1000000) (or grace-ms 0))]
    (letfn [(engine-send! [msg]
              (.submit sc-exec ^Runnable
                       (fn []
                         (try
                           (let [[s msgs] (engine/settle! engine-io (:engine @app) #(engine/handle % engine-io msg))]
                             (swap! app assoc :engine s)
                             (doseq [o msgs] (put! [:engine o])))
                           (catch Throwable e
                             (log "engine" (ex-message e))
                             (when (:id msg) (put! [:engine {:op :reply :id (:id msg) :error (str "engine: " (ex-message e))}])))))))
            (rex-send! [srv method payload tag]
              (when-let [c (get-in @app [:conns srv])]
                (try (locking sends
                       (let [id ((:send! c) method payload)]
                         (swap! app assoc-in [:tags srv id] tag)))
                     (catch Exception e (log "send" method (ex-message e))))))
            (follow-events! [srv]
              (future
                (try
                  (let [deliver! (fn [ev]
                                   (.submit sc-exec ^Runnable
                                            (fn [] (try (let [ev {:op :rex/event :event ev :server (get-in @app [:m :servers srv :label])}
                                                              [s msgs] (engine/settle! engine-io (:engine @app) #(engine/deliver % engine-io ev))]
                                                          (swap! app assoc :engine s)
                                                          (doseq [o msgs] (put! [:engine o])))
                                                        (catch Throwable e (log "engine event" (ex-message e)))))))
                        c (rex/connect! (rex/socket-path (get-in @app [:m :servers srv :address])) (str label "-events")
                                        (fn [[k payload]] (when (= :event k) (deliver! payload))))]
                    ((:send! c) "session.attach_all" {:event_scope "all"})
                    (let [[old] (swap-vals! app assoc-in [:events srv] c)]
                      (some-> (get-in old [:events srv]) :ws ws/close!)))
                  (catch Exception e (log "events" (ex-message e))))))
            (remember-home! [home]
              ;; Keep the session's workspace for the next start (a restart,
              ;; a reboot), once it is known and when it changed.
              (when (and home (not= home (:home @app)))
                (swap! app assoc :home home)
                (log "home" home)
                (try (place/remember! label {:workspace home})
                     (catch Exception e (log "remember" (ex-message e))))))
            (open-window! [slot]
              ;; BRYGGA_OPEN=none (tests): the slot waits for a relay
              ;; started by hand, such as one in a pty.
              (when-not (= "none" (System/getenv "BRYGGA_OPEN"))
                (future
                  (try
                    ;; The window maps on the session's workspace, without the focus.
                    (when wm (place/open-rule! wm class (:home @app)))
                    ;; One brygga-panes process holds every window; --open starts
                    ;; it when none runs. It reads the person's Ghostty config,
                    ;; then the pane config, for the look.
                    (let [env (cond-> {"BRYGGA_PANES_CLASS" class}
                                (pane-config) (assoc "BRYGGA_PANES_CONFIG" (pane-config)))
                          {:keys [exit err]} (apply p/sh {:extra-env env} (panes-open-argv panes sock slot))]
                      (if (zero? exit)
                        (do (Thread/sleep open-wait-ms) (put! [:open-check slot]))
                        (do (log "brygga-panes open" slot exit err)
                            (Thread/sleep 2000) (put! [:open-check slot]))))
                    (catch Exception e
                      (log "new-window" slot (ex-message e))
                      (Thread/sleep 2000) (put! [:open-check slot]))))))
            (bind! [slot block]
              ;; The relay of SLOT shows BLOCK from its next p frame on.
              (let [c (get-in @app [:relays slot])
                    old (get-in @routes [:slot slot])]
                (when (and old (not= old block)) (close-stream! old))
                (swap! routes (fn [r]
                                (cond-> (assoc-in r [:slot slot] block)
                                  (and old (= c (get-in r [:block old]))) (update :block dissoc old)
                                  c (assoc-in [:block block] c))))
                (swap! app #(-> % (update :ready dissoc slot) (update :titles dissoc slot)))
                (when c (size! slot))))
            (size! [slot]
              (let [{:keys [m relays sizes]} @app
                    block (get-in @routes [:slot slot])
                    [cols rows] (get sizes slot)
                    sid (model/session-id m)]
                (when (and block cols (pos? cols) (get relays slot) sid)
                  (rex-send! (:current m) "session.own_block" {:session_id sid :block_ids [block] :mode "take"} [:ignore])
                  (rex-send! (:current m) "com.superlogical.terminal.resize"
                             {:session_id sid :block_id block :args {:columns cols :rows rows}} [:win/sized slot block]))))
            (open-stream! [srv block ticket]
              (let [c (get-in @routes [:block block])
                    s (rex/socket-path (get-in @app [:m :servers srv :address]))]
                (close-stream! block)
                (when c
                  (send! c \p (byte-array 0))
                  (try
                    (let [out! (fn [part]
                                 (if (map? part)
                                   (put! [:stream-msg block part])
                                   (when (= c (get-in @routes [:block block]))
                                     (send! c \d part))))
                          ;; Each stream's close names it: the end of the one this
                          ;; replaced arrives after it, and must not end it too.
                          id (Object.)
                          close (rex/open-stream! s ticket out! out! (fn [why] (put! [:stream-closed block why id])))]
                      (swap! app #(-> % (assoc-in [:streams block] close) (assoc-in [:stream-ids block] id))))
                    (catch Exception e (put! [:stream-closed block (ex-message e)]))))))
            (close-stream! [block]
              (when-let [close (get-in @app [:streams block])]
                (try (close) (catch Exception _))
                (swap! app update :streams dissoc block)))
            (keys! [slot ^bytes bs]
              ;; From the relay's reader thread: straight to Rex.
              (let [block (get-in @routes [:slot slot])
                    r (get-in @routes [:block block])
                    {:keys [m conns]} @app
                    c (get conns (:current m))
                    sid (model/session-id m)]
                (when-not (and r c sid) (log "keys dropped" slot block (boolean r) (boolean c) (boolean sid)))
                (when (and r c sid (pos? (alength bs)))
                  ;; Rex runs block methods on one connection side by side,
                  ;; so a write waits for the last one's reply: without
                  ;; that, quick keys reached the shell as ecoh (T261).
                  (let [done (promise)]
                    (rex-send! (:current m) "com.superlogical.terminal.write"
                               {:session_id sid :block_id block :args {:data (String. bs "UTF-8")}}
                               [:win/wrote done])
                    (when (= ::late (deref done 2000 ::late))
                      (log "keys: no reply to a write in 2 s" block))))))
            (relay! [ch]
              ;; One window's relay: its hello, then keys and sizes until it
              ;; closes. An R frame in place of the hello is make refresh
              ;; asking for the handover to a new brygga-panes (panes-reload!);
              ;; the answer is an R frame on the same connection. A D frame
              ;; is a key of segel's asking for a command by its action name
              ;; (mx.leader.t_1), as rex -C brygga do would without the
              ;; process and the trip through Rex (T421): a D frame answers
              ;; at once, so segel knows a hub took it.
              (let [in (DataInputStream. (java.io.BufferedInputStream. (Channels/newInputStream ch) 65536))
                    c {:ch ch :lock (Object.)
                       :out (DataOutputStream. (java.io.BufferedOutputStream. (Channels/newOutputStream ch) 65536))}
                    [t hello] (read-frame in)
                    ;; SLOT COLS ROWS, then brygga-panes' cell in pixels, CW CH,
                    ;; and its padding in pixels, PX PY (o9828).
                    [slot cols rows & cell] (when (= \h t) (map parse-long (str/split (String. ^bytes hello "UTF-8") #" ")))]
                (cond
                  (= \R t) (put! [:panes-reload c])
                  (= \D t) (do (put! [:do (String. ^bytes hello "UTF-8")])
                               (send! c \D (byte-array 0))
                               (.close ch))
                  (not slot) (.close ch)
                  :else
                  (let [pend (atom (byte-array 0))]
                    (put! [:hello slot [cols rows] c (drawn-grid cell)])
                    (loop []
                      (when-let [[t b] (read-frame in)]
                        (case t
                          \k (let [all (join-bytes @pend b)
                                   cut (utf8-cut all (alength all))]
                               (reset! pend (java.util.Arrays/copyOfRange all cut (alength all)))
                               (keys! slot (java.util.Arrays/copyOfRange all 0 cut)))
                          \s (let [[cols rows & cell] (map parse-long (str/split (String. ^bytes b "UTF-8") #" "))]
                               (put! [:size slot [cols rows] c (drawn-grid cell)]))
                          \c (put! [:chord slot (String. ^bytes b "UTF-8")])
                          ;; The compositor asked to close the window: the person closed it (T482).
                          \x (put! [:dismissed slot c])
                          nil)
                        (recur)))
                    (put! [:relay-closed slot c])))))
            (answer! [c text]
              ;; The R frame that ends a handover request.
              (log "panes reload" text)
              (send! c \R (.getBytes (str text) "UTF-8"))
              (try (.close ^java.nio.channels.SocketChannel (:ch c)) (catch Exception _)))
            (panes-reload! [c]
              ;; Hand every pane window to a new brygga-panes, the installed build:
              ;; retire the old one, open each slot's window again (the new
              ;; relay's hello takes the slot, so the old one's close is
              ;; ignored), and once all are found and placed, close the old
              ;; windows (:handover-close). Nothing is lost.
              (cond
                (:handover @app) (answer! c "failed: a handover is already running")
                ;; Just after a reload, the windows' relays are still coming back.
                (< (now) settle-at) (future (Thread/sleep (+ 100 (- settle-at (now)))) (put! [:panes-reload c]))
                :else
                (let [old (:relays @app)
                      how (retire-panes!)]
                  (log "panes reload" (count old) "windows, old brygga-panes" (name how))
                  (if (empty? old)
                    (answer! c (str "done 0 " (name how)))
                    (do (swap! app assoc :handover {:id (now) :old old :how how :reply c
                                                    :old-wins (set (keep #(get-in @app [:wins %]) (keys old)))
                                                    :pending (set (keys old))})
                        (doseq [slot (keys old)] (open-window! slot))
                        (let [id (get-in @app [:handover :id])]
                          (future (Thread/sleep 20000) (put! [:handover-close id]))))))))
            (serve! []
              (fs/delete-if-exists sock)
              (let [ss (doto (ServerSocketChannel/open StandardProtocolFamily/UNIX)
                         (.bind (UnixDomainSocketAddress/of sock)))]
                (reset! server ss)
                (future
                  (loop []
                    (let [ch (.accept ss)]
                      (future (try (relay! ch) (catch Exception e (log "relay" (ex-message e)))))
                      (recur))))))
            (reconcile! []
              ;; Every pane that should show has one window, named and placed.
              ;; After a reload, first wait for the windows' relays to return.
              (let [m (:m @app)
                    v (model/view m)]
                (when (and v (>= (now) settle-at))
                  (let [;; A pane with a window of its own, a Chrome pane (T240),
                        ;; gets no Ghostty window; its claim names its window.
                        claims (external/read-claims (external/claims-dir))
                        [want ext] (external/split-want (model/streamed m v) claims
                                                        #(external/own-window? (model/pane-info m %)))
                        ext-wins (select-keys claims ext)
                        ;; A new pane waits up to a second for Rex to say what runs
                        ;; in it, so a Chrome pane never flashes a Ghostty window.
                        ;; Not those there at the start or a reload, which take
                        ;; their windows back in order.
                        t (now)
                        seen (merge (select-keys (:seen @app) want)
                                    (into {} (for [b want :when (not (get-in @app [:seen b]))] [b (if (:seen @app) t 0)])))
                        held (set (filter #(and (external/undecided? (model/pane-info m %)) (< (- t (seen %)) 1000)) want))
                        _ (when (seq held) (future (Thread/sleep 250) (put! [:settled])))
                        want (vec (remove held want))
                        _ (swap! app assoc :seen seen)
                        [st acts] (slots/plan (:slots @app) want)
                        ;; While a pane waits, no free window closes: it may be the
                        ;; one that pane gets.
                        [st acts] (if (seq held)
                                    [(reduce (fn [st [k slot]] (if (= :close k) (assoc-in st [:slots slot] (get-in @app [:slots :slots slot])) st)) st acts)
                                     (remove #(= :close (first %)) acts)]
                                    [st acts])]
                    (swap! app assoc :slots st :ext-wins ext-wins)
                    (doseq [[k slot block] acts]
                      (log "slot" k slot block)
                      (case k
                        :open (open-window! slot)
                        :assign (when (or (get-in @app [:found slot]) (get-in @app [:relays slot]))
                                  (bind! slot block))
                        ;; Its window goes once the placement below has dropped
                        ;; its tab and hidden it, so segel never shows the tabs
                        ;; without it but numbered as before (T440).
                        :close (do (swap! app update :closing (fnil conj []) {:relay (get-in @app [:relays slot]) :win (get-in @app [:wins slot])})
                                   (when-let [old (get-in @routes [:slot slot])] (close-stream! old))
                                   (swap! routes update :slot dissoc slot))))
                    (doseq [[slot {:keys [block]}] (:slots st)
                            :let [c (get-in @app [:relays slot])
                                  t (window-title m block)]
                            :when (and c t (get-in @app [:found slot]) (not= t (get-in @app [:titles slot])))]
                      (log "title" slot t)
                      (send! c \w (title-bytes t))
                      (swap! app assoc-in [:titles slot] t))
                    (when wm
                      (let [wins (into ext-wins (for [[slot {:keys [block]}] (:slots st)
                                                      :let [w (get-in @app [:wins slot])] :when w]
                                                  [block w]))]
                        (let [{:keys [placed home raise?]} @app
                              raise? (and raise? (boolean (seq wins)))
                              ;; During a handover the old windows count as Rex's,
                              ;; so the focus moves to the new ones only if Rex had it.
                              pl (place/arrange wm v wins (model/focused-block m) placed
                                               {:remembered home :raise? raise? :ours (get-in @app [:handover :old-wins])
                                                :labels (tab-labels m wins)
                                                :hide (keep :win (:closing @app))})]
                          (swap! app assoc :placed pl)
                          (let [now {:session (model/session-id m) :wins wins
                                     ;; Rex's focused pane's window: mux-tab goes back to it (T301).
                                     :focus (get wins (model/focused-block m))
                                     ;; Each tab in order: the window of the pane Rex
                                     ;; remembers for it, which segel's tab keys focus (T421).
                                     :tabs (tab-windows m v wins)}]
                            (when (not= now (:published @app))
                              (publish-windows! now)
                              (swap! app assoc :published now)))
                          (when raise? (swap! app assoc :raise? false))
                          ;; Only a placement just made knows where its windows are.
                          (when-not (identical? pl placed) (remember-home! (:home (meta pl))))
                          ;; A refused join: try again soon, a few times.
                          (if (:retry (meta pl))
                            (when (< (:retries @app 0) 5)
                              (swap! app update :retries (fnil inc 0))
                              (future (Thread/sleep 400) (put! [:rearrange])))
                            (when-not (identical? pl placed) (swap! app assoc :retries 0))))))
                    ;; They stay hidden until their relays say they closed.
                    (doseq [{:keys [relay sent]} (:closing @app) :when (not sent)]
                      (some-> relay (send! \q (byte-array 0))))
                    (swap! app update :closing (fn [xs] (mapv #(assoc % :sent true) xs)))))))
            (perform! [outs]
              (doseq [[kind & xs :as o] outs]
                (when-not (= "client.keymap" (nth o 2 nil)) (log "out" (pr-str o)))
                (case kind
                  :engine (engine-send! (first xs))
                  :rex (apply rex-send! xs)
                  :open-stream (let [[srv block ticket] xs]
                                 ;; Only at the window's size: else the resize's answer asks again.
                                 (if (get-in @app [:ready (slots/slot-of (:slots @app) block)])
                                   (open-stream! srv block ticket)
                                   (log "stream waits for its window" block)))
                  :close-stream (close-stream! (first xs))
                  :clipboard (let [text (first xs)]
                               (if-let [f (System/getenv "BRYGGA_CLIPBOARD_FILE")]
                                 (spit f text)
                                 (p/process ["wl-copy" "--" text] {:out :discard :err :discard})))
                  :open (if-let [f (System/getenv "BRYGGA_OPEN_FILE")]
                          (spit f (first xs))
                          (p/process ["xdg-open" (first xs)] {:out :discard :err :discard}))
                  :paste (let [[srv session block text] xs
                               text (or text (let [{:keys [exit out]} (p/sh "wl-paste" "--no-newline")] (when (zero? exit) out)))]
                           (when (seq text)
                             (rex-send! srv "block.event" {:session_id session :block_id block
                                                           :event {:type "paste" :payload {:text text}}} [:ignore])))
                  :quit (put! [:quit "quit"])
                  :reload (put! [:quit "reload"])
                  :connect (let [[srv gen] xs
                                 s (rex/socket-path (get-in @app [:m :servers srv :address]))
                                 c (try (rex/connect! s label (fn [msg] (put! [:rex srv gen msg])))
                                        (catch Exception e (or (ex-message e) "no server")))]
                             (put! (if (map? c) [:connected srv gen c] [:connect-failed srv gen c])))
                  :conn/adopt (let [[srv gen] xs
                                    c (get-in @app [:attempts [srv gen]])]
                                (swap! app #(-> % (update :attempts dissoc [srv gen])
                                                (assoc-in [:conns srv] (assoc c :gen gen))
                                                (assoc-in [:tags srv] {})))
                                (follow-events! srv)
                                (when (and (:tailscale cfg) (model/local-server? (:m @app) srv))
                                  (future (main/tailnet-on! log))))
                  :conn/close (let [[srv gen] xs]
                                (some-> (get-in @app [:attempts [srv gen]]) :ws ws/close!)
                                (swap! app update :attempts dissoc [srv gen]))
                  :conn/drop (let [[srv gen] xs
                                   c (get-in @app [:conns srv])]
                               (when (= gen (:gen c))
                                 (try (ws/close! (:ws c)) (catch Exception _))
                                 (swap! app update :conns dissoc srv)))
                  :start-local-server (when-let [news (main/start-local! log {:tailscale (:tailscale cfg)})]
                                        (swap! app update :m update :echo #(if (seq %) (str % "; " news) news)))
                  :after (let [[ms ev] xs] (future (Thread/sleep ms) (put! ev)))
                  ;; Tiny fingers and copies read the pane's text from Rex.
                  :read-text (let [[what block] xs m (:m @app) sid (model/session-id m)]
                               (when sid
                                 (rex-send! (:current m) "com.superlogical.terminal.format"
                                            {:session_id sid :block_id block :args {:format "text"}} [:win/text what block])))
                  (log "not in the windows mode" kind))))
            (step! [f & args]
              (let [[m outs] (apply f (:m @app) args)]
                (swap! app assoc :m m)
                (perform! outs)
                (surface!)))
            (surface! []
              ;; The model's minibuffer and tiny fingers go to segel's
              ;; launcher, its echo line to a notification.
              (let [m (:m @app)
                    o (model/overlay m)
                    e (:echo m)]
                (when (and (nil? o) (seq e) (not= e (:echoed @app))) (echo! e))
                (swap! app assoc :echoed e)
                ;; An agent that starts wanting the person, in a pane not
                ;; focused: a bell in its window, which Ghostty turns into an
                ;; attention request, so the compositor marks the window urgent.
                (let [att (set (:attention m))
                      fb (model/focused-block m)]
                  (doseq [b att
                          :when (and (not (contains? (:attended @app #{}) b)) (not= b fb))
                          :let [c (get-in @routes [:block b])]
                          :when c]
                    (log "attention" b)
                    (send! c \d (.getBytes "\u0007" "UTF-8")))
                  (swap! app assoc :attended att))
                ;; The status line's other news: the server lost and back.
                (let [conn (:conn (model/server m)) was (:conn-shown @app)]
                  (when (and was (not= (= :up conn) (= :up was)))
                    (echo! (if (= :up conn)
                             (str (:label (model/server m)) " connected again")
                             (str (:label (model/server m)) " not connected, reconnecting"))))
                  (swap! app assoc :conn-shown conn))
                (when (not= (:token o) (:asked @app))
                  (swap! app assoc :asked (:token o))
                  (when o
                    ;; Tiny fingers label the tokens in the pane's window when
                    ;; the window manager says where it is; else the launcher lists them.
                    ;; A Tern pair's panes are labelled together (T272), each
                    ;; target over its own pane's window.
                    (let [[kind block targets] (:token o)
                          panes (when (= :hints kind) (distinct (cons block (map #(:block % block) targets))))
                          where (into {} (for [b panes
                                               :let [slot (slots/slot-of (:slots @app) b)
                                                     w (when slot (get-in @app [:wins slot]))
                                                     grid (when slot (get-in @app [:sizes slot]))
                                                     cell (when slot (get-in @app [:cells slot]))]
                                               :when (and w grid)]
                                           [b [w (into grid cell)]]))]
                      (future (let [placed (when wm (into {} (keep (fn [[b [w grid]]] (when-let [r (place/window-rect wm w)] [b [r grid]]))) where))
                                    [rect grid] (get placed block)
                                    rs (when rect
                                         (vec (mapcat (fn [[b [r g]]] (hints/rects (filter #(= b (:block % block)) targets) r g (padding))) placed)))
                                    _ (when rect (log "hints" (pr-str {:block block :window rect :grid grid :rects rs
                                                                          :windows (update-vals placed first)
                                                                          :texts (into {} (map (juxt :hint :text)) targets)})))
                                    a (try (if (seq rs) (ask-hints! targets rs) (ask-overlay! o))
                                           (catch Exception ex (log "overlay" (ex-message ex)) nil))]
                                (put! [:overlay (:token o) a]))))))))
            (ticket! [block]
              ;; A fresh ticket for BLOCK's stream, now that its window sized it.
              (let [m (:m @app) sid (model/session-id m)]
                (when (and sid (contains? (:streams m) block))
                  (rex-send! (:current m) "data.connect" {:session_id sid :block_id block :data_ref_id "terminal"
                                                          :subprotocol "rex.data.terminal.v1"}
                             [:ticket (:current m) block]))))
            (sized! [slot block]
              (when (= block (get-in @routes [:slot slot]))
                (let [first? (not (get-in @app [:ready slot]))]
                  (swap! app assoc-in [:ready slot] true)
                  (when first? (ticket! block)))))
            (closed! [slot c]
              (when (= c (get-in @app [:relays slot]))
                (let [block (get-in @routes [:slot slot])
                      ;; Only a window the person closed (its x frame) closes its tab; one
                      ;; lost any other way (brygga-panes or Ghostty ending, a logout)
                      ;; opens again while its pane lives.
                      dismissed? (get-in @app [:dismissed slot])]
                  (log "window closed" slot block (if dismissed? "by the person" ""))
                  (swap! routes (fn [r] (cond-> (update r :slot dissoc slot)
                                          (and block (= c (get-in r [:block block]))) (update :block dissoc block))))
                  (swap! app update :closing (fn [xs] (vec (remove (fn [x] (= c (:relay x))) xs))))
                  (swap! app #(-> % (update :relays dissoc slot) (update :ready dissoc slot) (update :titles dissoc slot) (update :found dissoc slot) (update :cells dissoc slot)
                                  (update :wins dissoc slot) (update :dismissed dissoc slot) (update :slots slots/gone slot)))
                  (when block (close-stream! block))
                  (if (and block dismissed? (some #{block} (model/streamed (:m @app) (model/view (:m @app)))))
                    (step! #(model/window-closed % block))
                    (step! model/refresh-streams)))))
            (wm-focus! [w]
              ;; The compositor focused window W: Rex focuses its pane.
              (let [{:keys [m wins slots ext-wins]} @app
                    slot (some (fn [[s x]] (when (= x w) s)) wins)
                    block (or (when slot (get-in slots [:slots slot :block]))
                              (some (fn [[b x]] (when (= x w) b)) ext-wins))
                    sid (model/session-id m)]
                (log "wm-focus" w block (if (and block sid (not= block (model/focused-block m))) "-> rex" ""))
                (when (and block sid (not= block (model/focused-block m)))
                  ;; Do not mutate :placed before Rex confirms session.focus_block:
                  ;; reconcile! runs immediately after this event and would otherwise
                  ;; see (not= full placed) and snap WM focus back to the old window.
                  (rex-send! (:current m) "session.focus_block" {:session_id sid :block_id block} [:effect]))))
            (handle! [[kind & xs]]
              (case kind
                :rex (let [[srv gen [k & more]] xs
                           live? (= gen (get-in @app [:conns srv :gen]))]
                       (case k
                         :response (let [[id result] more
                                         tag (when live? (locking sends (get-in @app [:tags srv id])))]
                                     (when tag
                                       (swap! app update-in [:tags srv] dissoc id)
                                       (case (first tag)
                                         :win/sized (sized! (nth tag 1) (nth tag 2))
                                         :win/wrote (deliver (nth tag 1) result)
                                         :win/text (let [[_ what block] tag
                                                         [cols rows] (get-in @app [:sizes (slots/slot-of (:slots @app) block)] [80 24])]
                                                      (if-let [content (:content (:ok result result))]
                                                        (step! model/text-read what (screen-lines content rows) cols)
                                                        (do (log "text" block (pr-str result))
                                                            ;; Tiny fingers wait for every pane they asked for.
                                                            (when (= :hints (first what)) (step! model/text-read what [] cols)))))
                                         (step! model/rex-response tag result))))
                         :event (when live? (step! model/rex-event srv (first more)))
                         :closed (do (log "lost" srv gen (first more))
                                     (step! model/closed srv gen (first more)))))
                :engine (step! model/engine (first xs))
                :hello (let [[slot size c cell] xs]
                         (log "hello" slot size cell)
                         (swap! app #(-> % (assoc-in [:relays slot] c) (assoc-in [:sizes slot] size) (assoc-in [:cells slot] cell)
                                         (update :titles dissoc slot)
                                         (update :slots slots/adopt slot)))
                         ;; Bind immediately on hello so Rex sizes the pane and
                         ;; streams the snapshot BEFORE brygga-panes attaches its
                         ;; first Wayland buffer (eliminates blank-tab flash!).
                         (when-let [block (get-in @app [:slots :slots slot :block])]
                           (bind! slot block))
                         ;; The window manager finds the window by xdg-toplevel-tag
                         ;; or its relay title. Re-send relay title for reload
                         ;; handovers of already-mapped windows (T277).
                         (when wm (send! c \w (title-bytes (str "brygga-slot " slot))))
                         (if wm
                           (future (put! [:win slot c (place/find-window wm class (str "brygga-slot " slot))]))
                           (put! [:win slot c nil])))
                :win (let [[slot c w] xs]
                       (when (= c (get-in @app [:relays slot]))
                         (swap! app #(cond-> (assoc-in % [:found slot] true) w (assoc-in [:wins slot] w)))
                         (when-let [block (get-in @app [:slots :slots slot :block])]
                           (when (not= block (get-in @routes [:slot slot]))
                             (bind! slot block)))
                         ;; A handover's new window: once all are here, the
                         ;; next pass closes the old ones, after reconcile!
                         ;; has placed the new ones.
                         (let [{:keys [id old pending]} (:handover @app)]
                           (when (and (contains? pending slot) (not= c (get old slot)))
                             (swap! app update-in [:handover :pending] disj slot)
                             (when (empty? (get-in @app [:handover :pending]))
                               (put! [:handover-close id]))))))
                :wm-focus (wm-focus! (first xs))
                :do (do (log "do" (first xs))
                        (step! model/perform-action (first xs) {} nil))
                ;; A keymap chord from a pane window (Ctrl+N): the model runs
                ;; its binding, or hands an unbound one to Rex as a key.
                :chord (let [[slot ch] xs k (chord-key ch)]
                         (log "chord" slot ch)
                         (when k (step! model/key k)))
                ;; Nothing to do: reconcile! after it places the windows again.
                :rearrange nil
                ;; The person moved a window: when it is one of the session's
                ;; shown windows, remember where they now are.
                ;; Read once the moves settle: a tab bar moves one window
                ;; at a time.
                :wm-moved (let [pl (:placed @app)]
                            (when (and (some #{(first xs)} (concat (:group pl) (:tiled pl)))
                                       (not (:settling @app)))
                              (swap! app assoc :settling true)
                              (future (Thread/sleep 400) (put! [:wm-settled]))))
                :wm-settled (let [pl (:placed @app)
                                  home (place/home-workspace wm (concat (:group pl) (:tiled pl)))]
                              (swap! app assoc :settling false)
                              (log "moved" home)
                              (remember-home! home))
                :size (let [[slot size c cell] xs
                            ours? (identical? c (get-in @app [:relays slot]))]
                        (when (and ours? cell) (swap! app assoc-in [:cells slot] cell))
                        (log "size" slot size (if ours? "" "from a replaced window, ignored"))
                        (when (new-size? @app slot size c)
                          (swap! app assoc-in [:sizes slot] size)
                          (size! slot)))
                :relay-closed (apply closed! xs)
                :dismissed (let [[slot c] xs]
                             (when (= c (get-in @app [:relays slot])) (swap! app assoc-in [:dismissed slot] true)))
                :panes-reload (panes-reload! (first xs))
                ;; A window asked for whose relay never said hello: brygga-panes
                ;; failed or died with the compositor (a segel restart). Its slot
                ;; held the pane, so nothing opened it again and the hub ran on
                ;; with no windows (T496); free the slot and reconcile! opens a
                ;; new one.
                :open-check (let [slot (first xs)]
                              (when (and (get-in @app [:slots :slots slot]) (not (get-in @app [:relays slot])))
                                (log "window never came" slot "opening it again")
                                (swap! app update :slots slots/gone slot)))
                :handover-close (let [{:keys [id old pending how reply]} (:handover @app)]
                                  (when (and id (= id (first xs)))
                                    (doseq [[slot c] old :when (not (contains? pending slot))]
                                      (send! c \q (byte-array 0)))
                                    (swap! app dissoc :handover)
                                    (answer! reply (if (empty? pending)
                                                     (str "done " (count old) " " (name how))
                                                     (str "failed: " (count pending) " of " (count old)
                                                          " windows did not come back from the new brygga-panes; their old windows stay")))))
                :overlay (let [[token answer] xs] (step! model/overlay-answer token answer))
                :stream-msg (let [[block msg] xs]
                              (when (= "child_exited" (:type msg))
                                (step! model/child-exited block (:exit_code msg 0))))
                :stream-closed (let [[block why id] xs]
                                 (when (and (get-in @app [:streams block])
                                            (or (nil? id) (identical? id (get-in @app [:stream-ids block]))))
                                   (swap! app update :streams dissoc block)
                                   (log "stream closed" block why)
                                   ;; Rex refusing the stream again and again (seen
                                   ;; once after a reload): wait longer each time.
                                   (let [n (if (str/includes? (str why) "rejected") (inc (get-in @app [:rejects block] 0)) 0)]
                                     (swap! app assoc-in [:rejects block] n)
                                     (if (pos? n)
                                       (future (Thread/sleep (min 5000 (* 50 (bit-shift-left 1 (min n 7)))))
                                               (put! [:stream-retry block]))
                                       (step! model/stream-closed block)))))
                :stream-retry (step! model/stream-closed (first xs))
                :revive-again (apply step! model/revive-again xs)
                :close-exited (apply step! model/close-exited xs)
                :connect (step! model/connect (first xs))
                :connected (let [[srv gen c] xs]
                             (swap! app assoc-in [:attempts [srv gen]] c)
                             (step! model/connected srv gen (:client-id c)))
                :connect-failed (let [[srv gen why] xs]
                                  (log "connect failed" srv gen why)
                                  (step! model/connect-failed srv gen why))
                nil))]
      (serve!)
      (place/events! wm #(put! [:wm-focus %]) #(put! [:wm-moved %]))
      (doseq [i (range (count servers))] (put! [:connect i]))
      (put! [:engine {:op :ready}])
      (when grace-ms (future (Thread/sleep (+ 50 grace-ms)) (put! [:settled])))
      (loop []
        (let [ev (.take q)]
          (if (= :quit (first ev))
            (do (log "quit" (second ev))
                (doseq [[_ close] (:streams @app)] (try (close) (catch Exception _)))
                (doseq [[_ c] (:events @app)] (try (ws/close! (:ws c)) (catch Exception _)))
                (doseq [[_ c] (:conns @app)] (try (ws/close! (:ws c)) (catch Exception _)))
                (some-> ^ServerSocketChannel @server .close)
                (doseq [[_ c] (:relays @app)] (try (.close ^java.nio.channels.SocketChannel (:ch c)) (catch Exception _)))
                (when (= "reload" (second ev))
                  ;; The windows outlive this process: their relays connect
                  ;; again, and the new hub shows the same panes in them. A new
                  ;; process, not an exec, which would keep every descriptor:
                  ;; a relay that connected in the last instant hung on one.
                  (let [bb (or (some-> (fs/which "snabb") str) "snabb")]
                    (p/process (into [bb "-Xmx32m"] (concat (when-let [e (System/getProperty "babashka.config")] ["--config" e])
                                                            ["windows" "--reloaded"]
                                                            (when config ["--config" config])
                                                            (when session ["--session" session])))
                               {:inherit true})))
                (shutdown-agents)
                (System/exit 0))
            (do (try (handle! ev)
                     (loop [] (when-let [e (.poll q)]
                                (if (= :quit (first e)) (.put q e) (do (handle! e) (recur)))))
                     (reconcile!)
                     (catch Throwable e
                       (log "error" (pr-str ev) (ex-message e))))
                (recur))))))))

(defn -main [& args]
  (let [opts (loop [[a b & more :as as] args o {}]
               (cond (empty? as) o
                     (= a "--session") (recur more (assoc o :session b))
                     (= a "--config") (recur more (assoc o :config b))
                     (= a "--class") (recur more (assoc o :class b))
                     ;; Exec'd by M-x Client: reload: the windows' relays connect again.
                     (= a "--reloaded") (recur (rest as) (assoc o :grace-ms 1500))
                     :else (recur (rest as) o)))]
    (run (merge {:label (or (System/getenv "BRYGGA_LABEL") "brygga")
                 :wm (place/detect)}
                opts))))
