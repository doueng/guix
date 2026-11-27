(ns rexg.owner-verify
  "Two clients at different sizes on one pane (T248): the laptop's
  ghostty-rex in a Ghostty window on the hidden test display, and a stand-in
  for the phone's Rex app, a second control connection that attaches, asks
  for the pane as the app does (session.own_block mode request), resizes it to
  49x45 and goes, cleanly or by dropping its connection. Rex sizes a pane by
  its owner, and a pane with none by whoever resized it last.

  Checks: while the phone is attached the pane keeps the laptop's size; after
  the phone leaves the laptop still owns it at its size; and the same after
  the Rex server restarts under the client, which then connects anew. Before
  T248 the client claimed a pane only when its own size for it changed, so
  after a reconnect it owned nothing, the phone got the pane, and the pane
  kept the phone's 49x45 after the phone left. Then M-x Client: fit panes to
  this window, the workaround, takes back a pane a phone took, typing in the
  laptop's window does too, and Rex forgets a phone that dropped.

    bb verify:owner [--keep]"
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [rexg.rex :as rex]
            [rexg.ws :as ws]
            [rexg.verify :as v]
            [rexmux.testserver :as ts]))

(def ^:private here (str (fs/parent (fs/parent (fs/parent (fs/absolutize *file*))))))
(def ^:private checkout (str (fs/canonicalize (fs/path here ".." ".." ".."))))
(def display "ghostty-rex-owner")
(def app-id "dev.engstrand.Rex.owner")
(def phone-size [49 45])
(def results (atom []))

(defn- check! [name ok & [detail]]
  (swap! results conj {:name name :ok (boolean ok) :detail detail})
  (println (if ok "PASS" "FAIL") (str "owner: " name) (if detail (str "- " detail) ""))
  ok)

(defn- wait-for [ms f]
  (loop [t 0]
    (or (try (f) (catch Exception _ nil))
        (when (< t ms) (Thread/sleep 200) (recur (+ t 200))))))

(defn- in-display [& argv] (apply p/sh "test-display" "--name" display "exec" "--" argv))

(defn- api [s method & [params]]
  (let [{:keys [exit out err]} (ts/rex! s "api" "call" method (json/generate-string (or params {})))]
    (when-not (zero? exit) (throw (ex-info (str method ": " err) {})))
    (json/parse-string out true)))

(defn- size [s sid block]
  (let [r (api s "com.superlogical.terminal.size" {:session_id sid :block_id block :args {}})]
    {:size [(:columns r) (:rows r)] :owner (:owner r)}))

(defn- laptop-id
  "The connected ghostty-rex control client's ID."
  [s]
  (some #(when (and (= "ghostty-rex" (get-in % [:info :label])) (= "connected" (:connection_state %))) (:client_id %))
        (:clients (api s "client.list"))))

(defn- phone!
  "Attach as the phone's Rex app does: ask for BLOCK in line (mode request)
  and resize it to the phone's size. Returns the connection."
  [s sid block]
  (let [c (rex/connect! (rex/socket-path (:address s)) "iPhone" (fn [_]))
        send! (:send! c)]
    (send! "session.attach" {:session_id sid})
    (Thread/sleep 300)
    (send! "session.own_block" {:session_id sid :block_ids [block] :mode "request"})
    (send! "com.superlogical.terminal.resize" {:session_id sid :block_id block
                                                 :args {:columns (first phone-size) :rows (second phone-size)}})
    (Thread/sleep 1500)
    c))

(defn- leave!
  "The phone goes: CLEAN closes the connection, else it only drops, as when
  the phone sleeps or loses its network, and Rex keeps it as lost."
  [c clean]
  (if clean (ws/close! (:ws c)) (.close ^java.nio.channels.SocketChannel (:ch (:ws c)))))

(defn- start-window! [s root config sid]
  (let [script (v/attach-script! s root config)
        wd (str/trim (:out (in-display "sh" "-c" "printf %s \"$WAYLAND_DISPLAY\"")))
        wd (if (str/starts-with? wd "/") wd (str (System/getenv "XDG_RUNTIME_DIR") "/" wd))]
    ;; attach-script! names verify's display; this run's is its own.
    (spit script (str/replace (slurp script) #"export WAYLAND_DISPLAY='[^']*'" (str "export WAYLAND_DISPLAY='" wd "'")))
    (p/process {:out (str root "/ghostty.log") :err (str root "/ghostty.log")}
               "test-display" "--name" display "exec" "--"
               "ghostty" "--config-default-files=false" (str "--config-file=" checkout "/desktop/configs/ghostty-rex/ghostty")
               "--gtk-single-instance=false" (str "--class=" app-id) "--font-size=11" "--window-decoration=false"
               "-e" script "--session" sid)))

(defn- phase!
  "The phone attaches to BLOCK, then leaves (CLEAN or dropped). WHAT names
  the phase in each check."
  [s sid block laptop what clean]
  (let [me (wait-for 20000 #(laptop-id s))
        ok? #(let [z (size s sid block)] (when (and (= laptop (:size z)) (= me (:owner z))) z))]
    (check! (str what ": before the phone, the laptop owns the pane at its size")
            (wait-for 15000 ok?) (pr-str (size s sid block)))
    (let [c (phone! s sid block)]
      (check! (str what ": while the phone is attached the pane keeps the laptop's size")
              (ok?) (pr-str (size s sid block)))
      (leave! c clean)
      (check! (str what ": after the phone " (if clean "detaches" "drops its connection") " the pane has the laptop's size")
              (wait-for 10000 ok?) (pr-str (size s sid block))))))

(defn run! [root]
  (let [bin (ts/stubs! (str root "/stubs"))
        s0 (ts/start! {:root (str root "/srv") :restore true :path-prepend bin})
        config (str root "/config.edn")
        _ (v/config! s0 config)
        _ (ts/rex! s0 "new" "phone" "--keep-open" "--shell" "none" "--" "sh")
        sid (:session_id (some #(when (= "phone" (:label %)) %) (:sessions (api s0 "session.list"))))
        block (first (keep :block_id (tree-seq coll? seq (:windows (api s0 "session.view" {:session_id sid})))))
        s (atom s0)
        win (atom nil)]
    (p/sh "test-display" "--name" display "--size" "1200x800" "start")
    (try
      (reset! win (start-window! @s root config sid))
      ;; The laptop's size: what its client asked for once it is up.
      (let [laptop (:size (wait-for 20000 #(let [z (size @s sid block)] (when (and (:owner z) (not= [80 24] (:size z))) z))))]
        (check! "the laptop's window sizes the pane" (and laptop (not= phone-size laptop)) (pr-str laptop))
        (phase! @s sid block laptop "attached" true)
        (phase! @s sid block laptop "phone asleep" false)
        ;; The Rex server restarts under the client (rex-restart, T219): the
        ;; client connects anew, with a new client ID and no pane of its own.
        (ts/kill! @s)
        (reset! s (ts/start! {:root (:root @s) :restore true :path-prepend bin}))
        (check! "after a server restart the client connects again" (wait-for 30000 #(laptop-id @s)))
        (Thread/sleep 3000)
        (phase! @s sid block laptop "after a restart" true)
        (phase! @s sid block laptop "after a restart, phone asleep" false)
        ;; The workaround: a phone that takes the pane outright, then M-x
        ;; Client: fit panes to this window takes it back.
        (let [c (rex/connect! (rex/socket-path (:address @s)) "iPhone" (fn [_]))]
          ((:send! c) "session.attach" {:session_id sid})
          (Thread/sleep 300)
          ((:send! c) "session.own_block" {:session_id sid :block_ids [block] :mode "take"})
          ((:send! c) "com.superlogical.terminal.resize" {:session_id sid :block_id block :args {:columns 49 :rows 45}})
          (check! "a phone that takes the pane sizes it" (wait-for 5000 #(= phone-size (:size (size @s sid block)))) (pr-str (size @s sid block)))
          (let [{:keys [exit err]} (ts/rex! @s "-C" "ghostty-rex" "do" "mx.client.fit")]
            (check! "rex -C ghostty-rex do mx.client.fit answers ok" (zero? exit) err))
          (check! "M-x Client: fit panes takes the pane back at the laptop's size"
                  (wait-for 10000 #(let [z (size @s sid block)] (and (= laptop (:size z)) (= (laptop-id @s) (:owner z)))))
                  (pr-str (size @s sid block)))
          ;; The phone takes it again; typing in the laptop's window takes it back.
          ((:send! c) "session.own_block" {:session_id sid :block_ids [block] :mode "take"})
          ((:send! c) "com.superlogical.terminal.resize" {:session_id sid :block_id block :args {:columns 49 :rows 45}})
          (wait-for 5000 #(= phone-size (:size (size @s sid block))))
          (in-display "wtype" "-k" "Shift_L" "-s" "150" "x")
          (check! "typing in the laptop's window takes the pane back at its size"
                  (wait-for 10000 #(let [z (size @s sid block)] (and (= laptop (:size z)) (= (laptop-id @s) (:owner z)))))
                  (pr-str (size @s sid block)))
          ;; A phone that drops without a goodbye is kept for a while to come back;
          ;; Rex itself forgets it later, and it owned nothing meanwhile.
          (leave! c false)
          (check! "Rex drops a phone that lost its connection"
                  (wait-for 180000 #(not-any? (fn [cl] (= "iPhone" (get-in cl [:info :label]))) (:clients (api @s "client.list"))))
                  (pr-str (map (juxt #(get-in % [:info :label]) :connection_state) (:clients (api @s "client.list")))))))
      (catch Throwable e (check! "no exception" false (ex-message e)))
      (finally
        (when-let [w @win] (p/destroy-tree w) (deref w 3000 nil))
        (in-display "pkill" "-f" (str "class=" app-id))
        (p/sh "test-display" "--name" display "stop")
        (try (ts/stop! @s) (catch Exception _))))
    (every? :ok @results)))

(defn -main [& args]
  (let [root (str (fs/create-temp-dir {:prefix "ghostty-rex-owner-"}))
        ok (run! root)]
    (spit (str root "/results.edn") (pr-str @results))
    (println (format "owner: %d checks, %d failed; logs in %s" (count @results) (count (remove :ok @results)) root))
    (when (and ok (not (some #{"--keep"} args))) (fs/delete-tree root))
    (System/exit (if ok 0 1))))
