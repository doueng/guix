(ns brygga.windows
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [brygga.external :as external]
            [brygga.hints :as hints]
            [brygga.keys :as keys]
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
  []
  (or (not-empty (System/getenv "BRYGGA_WINDOWS_SOCKET"))
      (str (or (System/getenv "XDG_RUNTIME_DIR") (System/getProperty "java.io.tmpdir"))
           "/brygga-windows-" (str/replace (or (System/getenv "WAYLAND_DISPLAY") "wayland-0") "/" "_") ".sock")))

(defn windows-file
  []
  (str/replace (socket-path) #"\.sock$" ".edn"))

(defn tab-windows
  [m v wins]
  (vec (for [w (:windows v)]
         {:label (str (model/tab-label m w))
          :focus (or (get wins (:focused w)) (get wins (:block (first (:tiles w)))))
          :wins (vec (keep #(get wins (:block %)) (:tiles w)))})))

(defn publish-windows!
  [now]
  (try (let [f (windows-file) tmp (str f ".tmp")]
         (spit tmp (pr-str now))
         (fs/move tmp f {:replace-existing true :atomic-move true}))
       (catch Exception _ nil)))

(defn chord-key
  [s]
  (let [s (str s)
        plus? (or (= s "+") (str/ends-with? s "++"))
        parts (if plus?
                (if (= s "+") [] (str/split (subs s 0 (- (count s) 2)) #"\+" -1))
                (str/split s #"\+" -1))
        mods (if plus? (set parts) (set (butlast parts)))
        raw-k (if plus? "+" (last parts))]
    (when (and (seq raw-k) (every? #{"ctrl" "alt" "shift" "super"} mods))
      (let [upper? (and (= 1 (count raw-k)) (Character/isUpperCase (first raw-k)))
            k (str/lower-case raw-k)
            base (keys/unshifted k)]
        (cond-> {:key (or base k)}
          (mods "ctrl") (assoc :ctrl true)
          (mods "alt") (assoc :alt true)
          (or (mods "shift") upper? (some? base)) (assoc :shift true)
          (mods "super") (assoc :super true))))))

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
  [{:keys [^java.io.OutputStream out lock]} type ^bytes payload]
  (try (locking lock (.write out (frame-bytes type payload)) (.flush out)) true
       (catch Exception _ false)))

(defn read-frame
  [^DataInputStream in]
  (try (let [t (.readUnsignedByte in)
             n (.readInt in)]
         (when (and (>= n 0) (<= n (* 64 1024 1024)))
           (let [b (byte-array n)]
             (.readFully in b)
             [(char t) b])))
       (catch java.io.IOException _ nil)))

(defn title-bytes
  ^bytes [title]
  (.getBytes (str "\u001b]2;" (str/replace (str title) #"[\u0000-\u001f\u007f]" " ") "\u0007") "UTF-8"))

(defn join-bytes ^bytes [^bytes a ^bytes b]
  (let [r (byte-array (+ (alength a) (alength b)))]
    (System/arraycopy a 0 r 0 (alength a))
    (System/arraycopy b 0 r (alength a) (alength b))
    r))

(defn utf8-cut
  [^bytes bytes n]
  (let [lead (fn [b] (let [b (bit-and 0xff b)] (cond (< b 0x80) 1 (< b 0xc0) 0 (< b 0xe0) 2 (< b 0xf0) 3 :else 4)))]
    (loop [i (dec n) back 1]
      (cond (or (neg? i) (> back 4)) n
            :else (let [l (lead (aget bytes i))]
                    (cond (zero? l) (recur (dec i) (inc back))
                          (< back l) i
                          :else n))))))

(def open-wait-ms
  (or (some-> (System/getenv "BRYGGA_OPEN_WAIT_MS") parse-long) 5000))

(defn pane-config
  []
  (let [linked (str (fs/path (or (System/getenv "XDG_CONFIG_HOME") (str (fs/home) "/.config")) "brygga" "pane"))
        here (str (fs/normalize (fs/path (fs/parent (System/getProperty "babashka.config")) ".." ".." "configs" "brygga" "pane")))]
    (some #(when (fs/exists? %) %) [here linked])))

(defn panes-program
  []
  (or (not-empty (System/getenv "BRYGGA_PANES"))
      (some-> (fs/which "brygga-panes") str)
      (let [t (some-> (System/getProperty "babashka.config") fs/parent (fs/path "target" "brygga-panes") str)]
        (when (and t (fs/executable? t)) t))
      "brygga-panes"))

(defn panes-open-argv [panes sock slot]
  [panes "--open" sock (str slot)])

(defn panes-control-path
  []
  (str (or (not-empty (System/getenv "XDG_RUNTIME_DIR")) "/tmp")
       "/brygga-panes-" (str/replace (or (not-empty (System/getenv "WAYLAND_DISPLAY")) "wayland-0") "/" "_") ".sock"))

(defn retire-panes!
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

(defn new-size?
  [app slot size c]
  (and (identical? c (get-in app [:relays slot]))
       (not= size (get-in app [:sizes slot]))))

(defn drawn-grid
  [[cw ch px py]]
  (when (and cw ch (pos? cw) (pos? ch))
    (if (and px py (>= px 0) (>= py 0)) [cw ch px py] [cw ch])))

(defn screen-lines
  [content rows]
  (let [ls (str/split (str content) #"\n" -1)
        ls (if (and (seq ls) (= "" (peek ls))) (pop ls) ls)]
    (vec (take-last (max 1 rows) ls))))

(defn- segel-request!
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
  [req]
  (segel-request! req))

(defn ask-overlay!
  [o]
  (if-let [cmd (not-empty (System/getenv "BRYGGA_PICK_CMD"))]
    (not-empty (str/trim (:out (p/sh {:in (pr-str (dissoc o :token))} "bash" "-c" cmd))))
    (let [reply (overlay-request! {:op :request :name :palette
                                   :args {:prompt (:prompt o) :free (:free o) :source "Rex" :entries (:entries o)}})]
      (when-not (:ok reply) (throw (ex-info (str "Overlay: " (:error reply)) reply)))
      (:value reply))))

(defn- config-lines
  [file seen]
  (when (and file (fs/exists? file) (not (contains? seen (str (fs/canonicalize file)))))
    (let [seen (conj seen (str (fs/canonicalize file)))]
      (mapcat (fn [l]
                (if-let [[_ f] (re-matches #"\s*config-file\s*=\s*\"?\??([^\"]+?)\"?\s*" l)]
                  (config-lines (str (fs/path (fs/parent (fs/absolutize file)) f)) seen)
                  [l]))
              (str/split-lines (slurp file))))))

(defn padding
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
  [targets rects]
  (let [args {:targets rects :style :token}
        label (if-let [cmd (not-empty (System/getenv "BRYGGA_PICK_CMD"))]
                (not-empty (str/trim (:out (p/sh {:in (pr-str {:window-hints args :texts (into {} (map (juxt :hint :text)) targets)})} "bash" "-c" cmd))))
                (let [reply (overlay-request! {:op :request :name :window-hints :args args})]
                  (when-not (:ok reply) (throw (ex-info (str "Overlay: " (:error reply)) reply)))
                  (:value reply)))]
    (some (fn [[i t]] (when (= label (:hint t)) (str i))) (map-indexed vector targets))))

(defn echo!
  [text]
  (if-let [f (System/getenv "BRYGGA_ECHO_FILE")]
    (spit f (str text "\n") :append true)
    (p/process ["notify-send" "-a" "Rex" "-t" "2500" "-h" "string:x-canonical-private-synchronous:rex-echo" "Rex" text]
               {:out :discard :err :discard})))

(defn run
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
                   :slots (assoc (slots/new-state) :next (* 1000 (mod (quot (System/currentTimeMillis) 1000) 1000000)))
                   :relays {} :sizes {} :ready {} :titles {} :wins {} :placed nil
                   :home (when wm (:workspace (place/remembered label)))
                   :raise? (= "1" (System/getenv "BRYGGA_FOCUS"))})
        routes (atom {:block {} :slot {}})
        engine-io (assoc (engine/make-io cfg "brygga") :log #(log "engine" %))
        sc-exec (java.util.concurrent.Executors/newSingleThreadExecutor)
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
              (when (and home (not= home (:home @app)))
                (swap! app assoc :home home)
                (log "home" home)
                (try (place/remember! label {:workspace home})
                     (catch Exception e (log "remember" (ex-message e))))))
            (open-window! [slot]
              (when-not (= "none" (System/getenv "BRYGGA_OPEN"))
                (future
                  (try
                    (when wm (place/open-rule! wm class (:home @app)))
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
                          id (Object.)
                          close (rex/open-stream! s ticket out! out! (fn [why] (put! [:stream-closed block why id])))]
                      (swap! app #(-> % (assoc-in [:streams block] close) (assoc-in [:stream-ids block] id))))
                    (catch Exception e (put! [:stream-closed block (ex-message e)]))))))
            (close-stream! [block]
              (when-let [close (get-in @app [:streams block])]
                (try (close) (catch Exception _))
                (swap! app update :streams dissoc block)))
            (keys! [slot ^bytes bs]
              (let [block (get-in @routes [:slot slot])
                    r (get-in @routes [:block block])
                    {:keys [m conns]} @app
                    c (get conns (:current m))
                    sid (model/session-id m)]
                (when-not (and r c sid) (log "keys dropped" slot block (boolean r) (boolean c) (boolean sid)))
                (when (and r c sid (pos? (alength bs)))
                  ;; Rex executes block methods concurrently on one connection; wait per write to keep key order.
                  (let [done (promise)]
                    (rex-send! (:current m) "com.superlogical.terminal.write"
                               {:session_id sid :block_id block :args {:data (String. bs "UTF-8")}}
                               [:win/wrote done])
                    (when (= ::late (deref done 2000 ::late))
                      (log "keys: no reply to a write in 2 s" block))))))
            (relay! [ch]
              (let [in (DataInputStream. (java.io.BufferedInputStream. (Channels/newInputStream ch) 65536))
                    c {:ch ch :lock (Object.)
                       :out (DataOutputStream. (java.io.BufferedOutputStream. (Channels/newOutputStream ch) 65536))}
                    [t hello] (read-frame in)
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
                          \x (put! [:dismissed slot c])
                          nil)
                        (recur)))
                    (put! [:relay-closed slot c])))))
            (answer! [c text]
              (log "panes reload" text)
              (send! c \R (.getBytes (str text) "UTF-8"))
              (try (.close ^java.nio.channels.SocketChannel (:ch c)) (catch Exception _)))
            (panes-reload! [c]
              (cond
                (:handover @app) (answer! c "failed: a handover is already running")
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
              (let [m (:m @app)
                    v (model/view m)]
                (when (and v (>= (now) settle-at))
                  (let [
                        claims (external/read-claims (external/claims-dir))
                        [want ext] (external/split-want (model/streamed m v) claims
                                                        #(external/own-window? (model/pane-info m %)))
                        ext-wins (select-keys claims ext)
                        t (now)
                        seen (merge (select-keys (:seen @app) want)
                                    (into {} (for [b want :when (not (get-in @app [:seen b]))] [b (if (:seen @app) t 0)])))
                        held (set (filter #(and (external/undecided? (model/pane-info m %)) (< (- t (seen %)) 1000)) want))
                        _ (when (seq held) (future (Thread/sleep 250) (put! [:settled])))
                        want (vec (remove held want))
                        _ (swap! app assoc :seen seen)
                        [st acts] (slots/plan (:slots @app) want)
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
                              pl (place/arrange wm v wins (model/focused-block m) placed
                                               {:remembered home :raise? raise? :ours (get-in @app [:handover :old-wins])
                                                :labels (tab-labels m wins)
                                                :hide (keep :win (:closing @app))})]
                          (swap! app assoc :placed pl)
                          (let [now {:session (model/session-id m) :wins wins
                                     :focus (get wins (model/focused-block m))
                                     :tabs (tab-windows m v wins)}]
                            (when (not= now (:published @app))
                              (publish-windows! now)
                              (swap! app assoc :published now)))
                          (when raise? (swap! app assoc :raise? false))
                          (when-not (identical? pl placed) (remember-home! (:home (meta pl))))
                          (if (:retry (meta pl))
                            (when (< (:retries @app 0) 5)
                              (swap! app update :retries (fnil inc 0))
                              (future (Thread/sleep 400) (put! [:rearrange])))
                            (when-not (identical? pl placed) (swap! app assoc :retries 0))))))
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
              (let [m (:m @app)
                    o (model/overlay m)
                    e (:echo m)]
                (when (and (nil? o) (seq e) (not= e (:echoed @app))) (echo! e))
                (swap! app assoc :echoed e)
                (let [att (set (:attention m))
                      fb (model/focused-block m)]
                  (doseq [b att
                          :when (and (not (contains? (:attended @app #{}) b)) (not= b fb))
                          :let [c (get-in @routes [:block b])]
                          :when c]
                    (log "attention" b)
                    (send! c \d (.getBytes "\u0007" "UTF-8")))
                  (swap! app assoc :attended att))
                (let [conn (:conn (model/server m)) was (:conn-shown @app)]
                  (when (and was (not= (= :up conn) (= :up was)))
                    (echo! (if (= :up conn)
                             (str (:label (model/server m)) " connected again")
                             (str (:label (model/server m)) " not connected, reconnecting"))))
                  (swap! app assoc :conn-shown conn))
                (when (not= (:token o) (:asked @app))
                  (swap! app assoc :asked (:token o))
                  (when o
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
              (let [{:keys [m wins slots ext-wins]} @app
                    slot (some (fn [[s x]] (when (= x w) s)) wins)
                    block (or (when slot (get-in slots [:slots slot :block]))
                              (some (fn [[b x]] (when (= x w) b)) ext-wins))
                    sid (model/session-id m)]
                (log "wm-focus" w block (if (and block sid (not= block (model/focused-block m))) "-> rex" ""))
                (when (and block sid (not= block (model/focused-block m)))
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
                         (when-let [block (get-in @app [:slots :slots slot :block])]
                           (bind! slot block))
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
                         (let [{:keys [id old pending]} (:handover @app)]
                           (when (and (contains? pending slot) (not= c (get old slot)))
                             (swap! app update-in [:handover :pending] disj slot)
                             (when (empty? (get-in @app [:handover :pending]))
                               (put! [:handover-close id]))))))
                :wm-focus (wm-focus! (first xs))
                :do (do (log "do" (first xs))
                        (step! model/perform-action (first xs) {} nil))
                :chord (let [[slot ch] xs k (chord-key ch)]
                         (log "chord" slot ch)
                         (when k (step! model/key k)))
                :rearrange nil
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
                  ;; Spawn a new process instead of exec: exec inherits listening FDs and hangs reconnecting relays.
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
                     (= a "--reloaded") (recur (rest as) (assoc o :grace-ms 1500))
                     :else (recur (rest as) o)))]
    (run (merge {:label (or (System/getenv "BRYGGA_LABEL") "brygga")
                 :wm (place/detect)}
                opts))))
