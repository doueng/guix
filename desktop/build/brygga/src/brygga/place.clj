(ns brygga.place
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [brygga.model :refer [pair-label]]))

(defn detect []
  (let [want (System/getenv "BRYGGA_WM")]
    (cond (= "none" want) nil
          (or (= "segel" want) (and (nil? want) (not-empty (System/getenv "SEGEL_SOCKET")))) {:kind :segel}
          (or (= "sway" want) (and (nil? want) (not-empty (System/getenv "SWAYSOCK")))) {:kind :sway}
          :else nil)))

(defn- below-of [view wins t]
  (let [owner (some-> t :tiles first :block)]
    (first (for [{:keys [block]} (rest (:tiles t))
                 :let [{:keys [rows owner-b]} (let [p (pair-label (get-in view [:labels block]))]
                                                {:rows (:rows p) :owner-b (:owner p)})]
                 :when (and rows (wins block) (= owner-b owner))]
             {:window (wins block) :rows rows}))))

(defn placement [view wins focus]
  (let [tabs (:windows view)
        active (or (some #(when (= (:id %) (:active view)) %) tabs) (first tabs))
        firsts (keep #(some-> % :tiles first :block) tabs)
        rest-of (fn [t] (keep #(wins (:block %)) (rest (:tiles t))))
        below (below-of view wins active)
        tab-layouts (into {}
                          (for [t tabs
                                :let [pw (some-> t :tiles first :block wins)]
                                :when pw
                                :let [tb (below-of view wins t)]]
                            [pw (cond-> {:tiled (vec (rest-of t))}
                                  tb (assoc :below tb))]))]
    (cond-> {:group (vec (keep wins firsts))
             :active (some-> active :tiles first :block wins)
             :tiled (set (rest-of active))
             :hidden (set (mapcat rest-of (remove #(= % active) tabs)))
             :focus (or (wins focus) (some-> active :tiles first :block wins))
             :tab-layouts tab-layouts}
      below (assoc :below below))))

(defn- segel-socket []
  (or (not-empty (System/getenv "SEGEL_SOCKET")) "/tmp/segel.sock"))

(defonce ^:private segel-conn (atom nil))
(defonce ^:private segel-lock (Object.))
(defonce ^:private segel-tag-map (atom {}))
(defonce ^:private segel-tag-waiters (atom {}))

(defn- close-segel-conn! []
  (when-let [{:keys [ch]} @segel-conn]
    (try (.close ^java.io.Closeable ch) (catch Exception _ nil)))
  (reset! segel-conn nil))

(defn- open-segel-conn! [sock]
  (let [ch (java.nio.channels.SocketChannel/open (java.net.UnixDomainSocketAddress/of sock))
        out (java.nio.channels.Channels/newOutputStream ch)
        in (java.io.BufferedReader. (java.io.InputStreamReader. (java.nio.channels.Channels/newInputStream ch) "UTF-8"))
        c {:path sock :ch ch :out out :in in}]
    (reset! segel-conn c)
    c))

(defn- segel-ctl [expr]
  (locking segel-lock
    (let [sock (segel-socket)
          payload (.getBytes (str expr "\n") "UTF-8")
          try-once (fn []
                     (let [{:keys [path ch out in] :as cur} @segel-conn
                           {:keys [out in]} (if (and cur (= path sock) (.isOpen ^java.nio.channels.Channel ch))
                                              cur
                                              (do (close-segel-conn!) (open-segel-conn! sock)))]
                       (.write ^java.io.OutputStream out payload)
                       (.flush ^java.io.OutputStream out)
                       (let [line (.readLine ^java.io.BufferedReader in)]
                         (if (nil? line)
                           (do (close-segel-conn!) ::eof)
                           (str/trim line)))))]
      (let [res (try (try-once) (catch Exception _ (close-segel-conn!) ::eof))]
        (if (= res ::eof)
          (let [res2 (try-once)]
            (if (= res2 ::eof) "" res2))
          res)))))

(defn- segel-id [w]
  (cond
    (integer? w) (long w)
    (string? w) (if-let [[_ hex] (re-find #"^0x([0-9a-fA-F]+)$" w)]
                  (Long/parseLong hex 16)
                  (parse-long w))
    :else nil))

(defn- segel-clients []
  (into {} (for [c (json/parse-string (segel-ctl "[:hyprctl \"clients\"]") true)]
             [(:address c) {:class (:class c) :title (:title c) :tag (:tag c)
                            :workspace (get-in c [:workspace :id])
                            :ws-name (get-in c [:workspace :name])}])))

(defn- sway-tree []
  (json/parse-string (:out (p/sh "swaymsg" "-t" "get_tree")) true))

(defn- sway-windows []
  (filter :app_id (tree-seq map? #(concat (:nodes %) (:floating_nodes %)) (sway-tree))))

(defn- sway-workspaces []
  (into {} (for [ws (tree-seq map? :nodes (sway-tree)) :when (= "workspace" (:type ws))
                 n (tree-seq map? #(concat (:nodes %) (:floating_nodes %)) ws) :when (:app_id n)]
             [(str (:id n)) (:name ws)])))

(defn- sway-msg! [cmd]
  (let [{:keys [out]} (p/sh "swaymsg" cmd)]
    (not (str/includes? (str out) "\"success\": false"))))

(defn- find-segel-window [class title]
  (let [lookup (fn []
                 (or (get @segel-tag-map title)
                     (some (fn [[a c]]
                             (when (and (= class (:class c))
                                        (or (= title (:tag c)) (= title (:title c))))
                               a))
                           (segel-clients))))
        p (promise)]
    (swap! segel-tag-waiters update title (fnil conj #{}) p)
    (try
      (loop [i 0]
        (let [w (try (lookup) (catch Exception _ nil))]
          (or w
              (when (< i 25)
                (or (deref p 200 nil)
                    (recur (inc i)))))))
      (finally
        (swap! segel-tag-waiters update title disj p)))))

(defn find-window [wm class title]
  (if (= :segel (:kind wm))
    (find-segel-window class title)
    (loop [i 0]
      (let [w (try (case (:kind wm)
                     :sway (some #(when (and (= class (:app_id %)) (= title (:name %))) (str (:id %))) (sway-windows))
                     :fake (get @(:titles wm) title)
                     nil)
                   (catch Exception _ nil))]
        (or w (when (< i 25) (Thread/sleep 200) (recur (inc i))))))))

(defn- special? [ws] (str/starts-with? (str ws) "special"))

(defn workspaces [wm]
  (try (case (:kind wm)
         :segel (into {} (for [[a c] (segel-clients)] [a (:ws-name c)]))
         :sway (sway-workspaces)
         :fake (or (some-> (:workspaces wm) deref) {})
         {})
       (catch Exception _ {})))

(defn home-workspace
  ([wm wins] (home-workspace wm wins nil))
  ([wm wins wsm]
   (let [wsm (or wsm (workspaces wm))
         names (keep #(let [n (get wsm %)] (when (and n (not (special? n))) n)) wins)
         counts (frequencies names)]
     (or (when (seq names) (reduce (fn [best n] (if (> (counts n) (counts best)) n best)) names))
         (when (= :fake (:kind wm)) (some-> (:home wm) str))))))

(defn focused-window [wm]
  (try (case (:kind wm)
         :segel (:address (json/parse-string (segel-ctl "[:hyprctl \"activewindow\"]") true))
         :sway (some #(when (:focused %) (str (:id %))) (sway-windows))
         :fake (:focused wm)
         nil)
       (catch Exception _ nil)))

(defn shown-workspace [wm]
  (try (case (:kind wm)
         :segel (:name (json/parse-string (segel-ctl "[:hyprctl \"activeworkspace\"]") true))
         :fake (:shown wm)
         nil)
       (catch Exception _ nil)))

(defn focused-ours? [wm wins]
  (if (and (= :fake (:kind wm)) (not (contains? wm :focused)))
    true
    (let [f (focused-window wm)]
      (or (contains? (set wins) f)
          (and (nil? f)
               (when-let [ws (shown-workspace wm)]
                 (let [wsm (workspaces wm)] (boolean (some #(= ws (get wsm %)) wins)))))))))

(defn- sway-window-rect [id]
  (let [t (sway-tree)
        scales (into {} (for [o (json/parse-string (:out (p/sh "swaymsg" "-t" "get_outputs" "-r")) true)]
                          [(:name o) (:scale o 1)]))]
    (first (for [out (:nodes t) :when (= "output" (:type out))
                 n (tree-seq map? #(concat (:nodes %) (:floating_nodes %)) out)
                 :when (= id (str (:id n)))
                 :let [{ox :x oy :y} (:rect out) r (:rect n) wr (:window_rect n)]]
             {:x (+ (- (:x r) ox) (:x wr 0)) :y (+ (- (:y r) oy) (:y wr 0))
              :w (:width wr (:width r)) :h (:height wr (:height r)) :scale (get scales (:name out) 1)}))))

(defn window-rect [wm w]
  (try (case (:kind wm)
         :segel (let [c (some #(when (= w (:address %)) %) (json/parse-string (segel-ctl "[:hyprctl \"clients\"]") true))
                      m (first (json/parse-string (segel-ctl "[:hyprctl \"monitors\"]") true))]
                  (when (and c m)
                    (let [[x y] (:at c) [cw ch] (:size c)]
                      {:x (- x (:x m 0)) :y (- y (:y m 0)) :w cw :h ch :scale (:scale m 1)})))
         :sway (sway-window-rect w)
         :fake (get (:rects wm) w)
         nil)
       (catch Exception _ nil)))

(defn memory-file []
  (str (fs/path (or (System/getenv "XDG_STATE_HOME") (str (fs/home) "/.local/state")) "brygga" "placement.edn")))

(defn remembered [label]
  (get (try (edn/read-string (slurp (memory-file))) (catch Exception _ nil)) label))

(defn remember! [label place]
  (let [f (memory-file)
        all (or (try (edn/read-string (slurp f)) (catch Exception _ nil)) {})]
    (when (not= place (get all label))
      (fs/create-dirs (fs/parent f))
      (let [tmp (str f ".tmp")]
        (spit tmp (pr-str (assoc all label place)))
        (fs/move tmp f {:replace-existing true :atomic-move true})))))

(defn open-rule! [wm class home]
  (when home
    (let [re (str "^" (str/replace class "." "\\.") "$")
          sway-re (str "^" class "$")]
      (case (:kind wm)
        :segel (when-let [ws (parse-long (str home))]
                 (try (segel-ctl
                       (pr-str (list 'do
                                     (list 'segel.main/set-rule!
                                           {:name "brygga-home" :class re :workspace ws :no-focus true})
                                     (list 'segel.main/set-rule!
                                           {:name "brygga-await" :class re :title "^brygga-slot " :await-place true})
                                     (list 'segel.main/set-rule!
                                           {:name "brygga-await-tag" :class re :tag "^brygga-slot " :await-place true}))))
                      (catch Exception _ nil)))
        :sway (do (sway-msg! (str "assign [app_id=\"" sway-re "\"] workspace " home))
                  (sway-msg! (str "no_focus [app_id=\"" sway-re "\"]")))
        :fake (swap! (:log wm) conj [:open-rule home])
        nil))))

(def cell-px (or (some-> (System/getenv "BRYGGA_CELL_PX") parse-double) 16.0))
(def pane-pad-px (or (some-> (System/getenv "BRYGGA_PANE_PAD_PX") parse-double) 6.0))

(defn below-px [rows] (long (Math/ceil (+ pane-pad-px (* cell-px rows)))))

(defn- arrange-segel-legacy [wm full prev wins ours remembered raise? base-spec]
  (let [ours? (or raise? (focused-ours? wm (concat (vals wins) ours)))
        known (into (set (:group prev)) (concat (:tiled prev) (:hidden prev)))
        shown (vec (concat (:group full) (:tiled full)))
        wsm (workspaces wm)
        home (or (home-workspace wm (filter known shown) wsm)
                 remembered
                 (home-workspace wm shown wsm)
                 (shown-workspace wm)
                 "1")
        ws (or (parse-long (str home)) 1)
        spec (assoc base-spec :workspace ws :ours? (boolean ours?))
        ok? (try
              (let [reply (segel-ctl (pr-str (list 'segel.main/reconcile-rex! spec)))
                    parsed (try (edn/read-string reply) (catch Exception _ nil))]
                (if (and (map? parsed) (:error parsed))
                  (do (when-let [log (:log-fn wm)] (log "wm" (pr-str [:reconcile-rex! spec]) (:error parsed)))
                      false)
                  (do (when-let [log (:log-fn wm)] (log "wm" (pr-str [:reconcile-rex! spec]) "ok"))
                      true)))
              (catch Exception e
                (when-let [log (:log-fn wm)] (log "wm" (pr-str [:reconcile-rex! spec]) (ex-message e)))
                false))]
    (if ok?
      (with-meta full {:home (str ws) :retry false})
      (with-meta (or prev {}) {:home (str ws) :retry true}))))

(defn- arrange-segel [wm full prev wins ours remembered raise?]
  (let [known (into (set (:group prev)) (concat (:tiled prev) (:hidden prev)))
        base-spec {:tabs (vec (keep segel-id (:group full)))
                   :active (some-> (:active full) segel-id)
                   :tiled (vec (keep segel-id (:tiled full)))
                   :hidden (vec (keep segel-id (concat (:hidden full) (:closing full))))
                   :focus (some-> (:focus full) segel-id)
                   :below (when-let [{:keys [window rows]} (:below full)]
                            (when-let [id (segel-id window)] {:window id :px (below-px rows)}))
                   :tab-layouts (into {}
                                      (for [[pw {:keys [tiled below]}] (:tab-layouts full)
                                            :let [pid (segel-id pw)]
                                            :when pid
                                            :let [tids (vec (keep segel-id tiled))
                                                  b (when-let [{:keys [window rows]} below]
                                                      (when-let [bid (segel-id window)]
                                                        {:window bid :px (below-px rows)}))]]
                                        [pid (cond-> {:tiled tids} b (assoc :below b))]))
                   :labels (into {} (for [[w l] (:labels full) :let [id (segel-id w)] :when id] [id l]))
                   :raise? (boolean raise?)}
        auto-spec (assoc base-spec
                         :known (vec (keep segel-id known))
                         :ours (vec (keep segel-id (concat (vals wins) ours)))
                         :remembered remembered)
        res (try
              (let [reply (segel-ctl (pr-str (list 'segel.main/reconcile-rex-auto! auto-spec)))
                    parsed (try (edn/read-string reply) (catch Exception _ nil))]
                (cond
                  (and (map? parsed) (:ok parsed))
                  (do (when-let [log (:log-fn wm)] (log "wm" (pr-str [:reconcile-rex-auto! auto-spec]) "ok"))
                      {:ok true :home (str (or (:home parsed) remembered "1"))})

                  (and (map? parsed) (string? (:error parsed))
                       (str/includes? (:error parsed) "reconcile-rex-auto!"))
                  ::legacy

                  (and (map? parsed) (:error parsed))
                  (do (when-let [log (:log-fn wm)] (log "wm" (pr-str [:reconcile-rex-auto! auto-spec]) (:error parsed)))
                      {:ok false})

                  :else
                  (do (when-let [log (:log-fn wm)] (log "wm" (pr-str [:reconcile-rex-auto! auto-spec]) "ok"))
                      {:ok true :home (str (or remembered "1"))})))
              (catch Exception e
                (when-let [log (:log-fn wm)] (log "wm" (pr-str [:reconcile-rex-auto! auto-spec]) (ex-message e)))
                {:ok false}))]
    (cond
      (= res ::legacy) (arrange-segel-legacy wm full prev wins ours remembered raise? base-spec)
      (:ok res) (with-meta full {:home (:home res) :retry false})
      :else (with-meta (or prev {}) {:home (str (or remembered "1")) :retry true}))))

(defn- arrange-simple [wm full prev wins ours remembered raise?]
  (let [ours? (or raise? (focused-ours? wm (concat (vals wins) ours)))
        known (into (set (:group prev)) (concat (:tiled prev) (:hidden prev)))
        shown (vec (concat (:group full) (:tiled full)))
        wsm (workspaces wm)
        home (or (home-workspace wm (filter known shown) wsm) remembered (home-workspace wm shown wsm))
        moves (when home
                (for [w (remove known shown) :when (not= (str home) (get wsm w))]
                  [:move w (str home)]))
        focus-changed? (or raise? (not= (:focus full) (:focus prev)) (not= (:active full) (:active prev)))
        acts (cond-> (vec moves)
               (and ours? (:focus full) focus-changed?) (conj [:focus (:focus full)]))]
    (when-let [log (:log-fn wm)]
      (when (seq acts) (log "place" (if ours? "with Rex focused" "while away"))))
    (doseq [[k a b :as act] acts]
      (try
        (case (:kind wm)
          :sway (case k
                  :move (sway-msg! (str "[con_id=" a "] move container to workspace " b))
                  :focus (sway-msg! (str "[con_id=" a "] focus")))
          :fake (swap! (:log wm) conj act)
          nil)
        (catch Exception _ nil)))
    (with-meta full {:home (or (home-workspace wm shown) home) :retry false})))

(defn arrange
  ([wm view wins focus prev] (arrange wm view wins focus prev nil))
  ([wm view wins focus prev {:keys [remembered raise? ours labels hide]}]
   (let [full (cond-> (placement view wins focus)
                (seq labels) (assoc :labels labels)
                (seq hide) (assoc :closing (vec hide)))]
     (cond
       (and (= full prev) (not raise?)) prev
       (= :segel (:kind wm)) (arrange-segel wm full prev wins ours remembered raise?)
       :else (arrange-simple wm full prev wins ours remembered raise?)))))

(defn events!
  ([wm on-focus] (events! wm on-focus (fn [_])))
  ([wm on-focus on-move]
   (when (= :sway (:kind wm))
     (future
       (try
         ;; Direct sway IPC socket: swaymsg -m buffers events in its stdout pipe.
         (let [ch (java.nio.channels.SocketChannel/open (java.net.UnixDomainSocketAddress/of (System/getenv "SWAYSOCK")))
               out (java.nio.channels.Channels/newOutputStream ch)
               in (java.io.DataInputStream. (java.nio.channels.Channels/newInputStream ch))
               le (fn [^long n] (let [b (java.nio.ByteBuffer/allocate 4)] (.order b java.nio.ByteOrder/LITTLE_ENDIAN) (.putInt b (int n)) (.array b)))
               payload (.getBytes "[\"window\"]" "UTF-8")]
           (.write out (.getBytes "i3-ipc" "US-ASCII"))
           (.write out ^bytes (le (alength payload)))
           (.write out ^bytes (le 2))
           (.write out payload)
           (.flush out)
           (loop []
             (let [hdr (byte-array 14)
                   _ (.readFully in hdr)
                   bb (doto (java.nio.ByteBuffer/wrap hdr) (.order java.nio.ByteOrder/LITTLE_ENDIAN))
                   n (.getInt bb 6)
                   body (byte-array n)]
               (.readFully in body)
               (let [ev (json/parse-string (String. body "UTF-8") true)]
                 (when (= "move" (:change ev))
                   (on-move (str (get-in ev [:container :id])))))
               (recur))))
         (catch Exception _ nil))))
   (when (= :segel (:kind wm))
     (future
       (loop []
         (when-not (.isInterrupted (Thread/currentThread))
           (try
             (with-open [ch (java.nio.channels.SocketChannel/open (java.net.UnixDomainSocketAddress/of (segel-socket)))]
               (let [out (java.nio.channels.Channels/newOutputStream ch)
                     rd (java.io.BufferedReader. (java.io.InputStreamReader. (java.nio.channels.Channels/newInputStream ch) "UTF-8"))]
                 (.write out (.getBytes ":subscribe\n" "UTF-8"))
                 (.flush out)
                 (loop []
                   (when-let [l (.readLine rd)]
                     (let [ev (try (edn/read-string l) (catch Exception _ nil))]
                       (when (map? ev)
                         (case (:event ev)
                           :window-focus (when-let [id (:id ev)] (on-focus (format "0x%x" id)))
                           :window-move (when-let [id (:id ev)] (on-move (format "0x%x" id)))
                           :window-map
                           (when-let [id (:id ev)]
                             (let [addr (format "0x%x" id)
                                   keys-to-wake (keep identity [(:tag ev)
                                                                (when (and (string? (:title ev))
                                                                           (str/starts-with? (:title ev) "brygga-slot "))
                                                                  (:title ev))])]
                               (doseq [k keys-to-wake]
                                 (swap! segel-tag-map assoc k addr)
                                 (doseq [p (get @segel-tag-waiters k)]
                                   (deliver p addr)))))
                           :window-unmap
                           (when-let [id (:id ev)]
                             (let [addr (format "0x%x" id)]
                               (swap! segel-tag-map (fn [m] (into {} (remove #(= addr (val %)) m))))))
                           nil)))
                     (recur)))))
             (catch Exception _ nil))
           (try (Thread/sleep 1000) (catch InterruptedException _ nil))
           (recur)))))))
