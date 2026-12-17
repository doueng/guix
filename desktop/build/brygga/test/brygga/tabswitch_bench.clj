(ns brygga.tabswitch-bench
  (:require [babashka.fs :as fs]
            [clojure.edn]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [brygga.nested-segel :as nv]
            [brygga.verify :as v]
            [rexmux.testserver :as ts]))

(def ^:private here (str (fs/parent (fs/parent (fs/parent (fs/absolutize *file*))))))
(def ^:private checkout (str (fs/canonicalize (fs/path here ".." ".." ".."))))
(def display "brygga-tabswitch")
(def pane-class "dev.engstrand.RexPane")

(defn- wait-for [ms f]
  (loop [t 0]
    (or (try (f) (catch Exception _ nil))
        (when (< t ms) (Thread/sleep 50) (recur (+ t 50))))))

(defn- start! [root tag argv env]
  (let [f (str root "/" tag ".sh")]
    (spit f (str "#!/bin/sh\n" (str/join "\n" (for [[k x] env] (str "export " k "='" x "'")))
                 "\ncd '" here "' && exec " (str/join " " (map #(str "'" % "'") argv)) "\n"))
    (fs/set-posix-file-permissions f "rwxr-xr-x")
    (p/process {:out (str root "/" tag ".out") :err (str root "/" tag ".out")}
               "test-display" "--name" display "exec" "--" "dbus-run-session" "--" f)))

(defn- kill-ours!
  [root]
  (doseq [pid (keep #(parse-long (str/trim %)) (str/split-lines (str (:out (p/sh "pgrep" "-f" "--" root)))))]
    (p/sh "kill" (str pid))))

(def ^:private watch-form
  '(let [log (atom [])]
       (intern (create-ns 'bench) 'log log)
       (add-watch segel.main/wm :bench
                  (fn [_ _ o n]
                    (when (not= (:focused o) (:focused n))
                      (swap! log conj {:at (System/currentTimeMillis) :focus (:focused n)
                                                  :title (get-in n [:windows (:focused n) :title])}))))
       :ok))

(defn- log-since [segel t0]
  (vec (filter #(>= (:at %) t0) (nv/ctl segel '(deref bench/log)))))

(defn- title-tab [t] (some-> (re-find #"^(?:\S+ )?(\d+) " (str t)) second parse-long))

(defn- focused-tab [segel]
  (title-tab (nv/ctl segel '(get-in @segel.main/wm [:windows (:focused @segel.main/wm) :title]))))

(def chords
  {:ctrl-n (fn [n] [[2 (inc n)]])
   :super-g (fn [_] [[8 34]])
   :super-return (fn [_] [[8 28]])
   :super-e (fn [_] [[8 18]])
   :leader-t-n (fn [n] [[4 57] [0 20] [0 (inc n)]])
   :leader-next (fn [_] [[4 57] [0 20] [0 38]])
   :leader-prev (fn [_] [[4 57] [0 20] [0 35]])})

(defn- d-frame
  ^bytes [action]
  (let [b (.getBytes ^String action "UTF-8")
        n (alength b)]
    (byte-array (map unchecked-byte (concat [68 (bit-shift-right n 24) (bit-and 255 (bit-shift-right n 16)) (bit-and 255 (bit-shift-right n 8)) (bit-and 255 n)]
                                            (seq b))))))

(defn- hub-do!
  [sock action]
  (with-open [ch (java.nio.channels.SocketChannel/open (java.net.UnixDomainSocketAddress/of ^String sock))]
    (let [out (java.nio.channels.Channels/newOutputStream ch)
          frame (d-frame action)
          t (System/currentTimeMillis)]
      (.write out frame) (.flush out)
      (.read (java.nio.channels.Channels/newInputStream ch))
      t)))

(defn- press!
  [{:keys [segel hub ctrl-route?]} chord n]
  (if (and (= :ctrl-n chord) (not ctrl-route?))
    (hub-do! hub (str "mx.tab.select_" n))
    (nv/ctl segel (list* 'let ['t '(System/currentTimeMillis)]
                         (concat (for [[mods code] ((chords chord) n)
                                       f [(list 'segel.core/inject-key! mods code true)
                                          (list 'segel.core/inject-key! mods code false)]]
                                   f)
                                 ['t])))))

(defn- api [s method params]
  (let [{:keys [exit out err]} (ts/rex! s "api" "call" method (json/generate-string params))]
    (when-not (zero? exit) (throw (ex-info (str method ": " err) {})))
    (json/parse-string out true)))

(defn- tab-target
  [{:keys [server sid hub]} n]
  (let [block (:focused_block_id (nth (:windows (api server "session.view" {:session_id sid})) (dec n)))
        addr (get-in (clojure.edn/read-string (slurp (str/replace hub #"\.sock$" ".edn"))) [:wins block])]
    [block (some->> (re-find #"^0x([0-9a-fA-F]+)$" (str addr)) second (#(Long/parseLong % 16)))]))

(defn trial!
  [{:keys [segel] :as ctx} chord n]
  (let [[block win] (tab-target ctx n)
        t0 (press! ctx chord n)
        hit (wait-for 5000 #(some (fn [e] (when (= win (:focus e)) e)) (log-since segel t0)))
        rex-ok (wait-for 3000 #(let [v (api (:server ctx) "session.view" {:session_id (:sid ctx)})
                                     w (nth (:windows v) (dec n))]
                                 (and (= (:window_id w) (:active_window_id v)) (= block (:focused_block_id w)))))]
    (Thread/sleep 300)
    (cond-> {:chord chord :tab n :focus-ms (some-> hit :at (- t0)) :rex-ok (boolean rex-ok)}
      (= :ctrl-n chord) (assoc :via (if (:ctrl-route? ctx) :segel :hub)))))

(defn- switch-frames
  [root]
  (let [f (str root "/panes.log")]
    (vec (for [l (when (fs/exists? f) (str/split-lines (slurp f)))
               :let [[_ slot ms a d] (re-find #"slot (\S+): switch frame ([\d.]+) ms after resume \(alloc ([\d.]+), draw ([\d.]+)\)" l)]
               :when slot]
           [slot (parse-double ms) (parse-double a) (parse-double d)]))))

(defn- resumes
  [root]
  (let [f (str root "/panes.log")]
    (frequencies (for [l (when (fs/exists? f) (str/split-lines (slurp f)))
                       :let [[_ how] (re-find #": resumed ?(.*)$" l)]
                       :when how]
                   (case how "showing its kept frame" :kept "showing its last frame" :last "blank" :blank :blank)))))

(def ^:private trials
  [[:ctrl-n 2] [:ctrl-n 1] [:super-g 3]
   [:ctrl-n 1] [:ctrl-n 3] [:ctrl-n 1] [:super-g 3] [:super-return 1] [:super-e 2] [:super-g 3]
   [:leader-t-n 1] [:leader-t-n 2] [:leader-next 3] [:leader-prev 2] [:ctrl-n 1] [:ctrl-n 2] [:ctrl-n 3]])

(defn- split-tab!
  [s panes i]
  (let [sid (:session_id (first (:sessions (api s "session.list" {}))))
        ws (:windows (api s "session.view" {:session_id sid}))
        n (count (panes))
        r (api s "session.new_split" {:session_id sid :anchor_id (:focused_block_id (nth ws i))
                                      :direction "horizontal" :side "after"
                                      :layout {:block {:flavor "com.superlogical.terminal.shell"}}})
        new (first (:block_ids r))]
    (wait-for 20000 #(= (inc n) (count (panes))))
    (Thread/sleep 1000)
    (api s "session.focus_block" {:session_id sid :block_id new})
    (Thread/sleep 1000)
    (api s "session.focus_block" {:session_id sid :block_id (:focused_block_id (first ws))})
    (Thread/sleep 1000)
    (when-not (wait-for 5000 #(= new (:focused_block_id (nth (:windows (api s "session.view" {:session_id sid})) i))))
      (throw (ex-info (str "tab " (inc i) " did not split") {:split r})))))

(defn run! [root rounds segel-config]
  (p/sh "test-display" "--name" display "--size" "1600x1000" "start")
  (let [bin (ts/stubs! (str root "/stubs"))
        _ (fs/create-sym-link (str bin "/rex") (ts/rex-bin))
        s (ts/start! {:path-prepend bin})
        config (str root "/config.edn")
        _ (v/config! s config [{:label "shell"} {:label "varv"} {:label "jjui"}])
        home (:root s)
        _ (fs/create-dirs (fs/path home ".local" "bin"))
        _ (doseq [b ["repos" "mux-tab" "mux-terminal"]]
            (fs/create-sym-link (fs/path home ".local" "bin" b) (fs/path checkout "desktop" "bin" b)))
        hub-sock (str root "/hub.sock")
        tenv (ts/env s)
        segel (nv/start! root display segel-config
                         {"HOME" home "MUX_BACKEND" "rex" "REX_SERVER" (get tenv "REX_SERVER") "REXMUX_REX" (get tenv "REXMUX_REX")
                          "PATH" (get tenv "PATH") "BRYGGA_WINDOWS_SOCKET" hub-sock "BRYGGA_WM" "segel"})
        env0 (with-redefs [v/display display] (v/client-env s root config))
        run-dir (str (:root s) "/run")
        wd (str (fs/path (fs/parent (fs/path (get env0 "WAYLAND_DISPLAY"))) (:wayland segel)))
        _ (fs/create-sym-link (str run-dir "/" (:wayland segel)) wd)
        env (merge env0 (nv/env segel true)
                   {"BRYGGA_WINDOWS_SOCKET" hub-sock
                    "BRYGGA_WM" "segel" "BRYGGA_LOG" (str root "/hub.log") "BRYGGA_PANES_MODE" "own"
                    "BRYGGA_PANES_LOG" (str root "/panes.log")
                    "BRYGGA_PANES" (or (System/getenv "BENCH_PANES") (str (fs/path (fs/parent (v/render-bin)) "brygga-panes")))})
        hub (start! root "hub" [(str (fs/which "snabb")) "-Xmx32m" "windows"] env)
        panes #(filter (fn [w] (= pane-class (:class w))) (nv/ctl segel '(vec (segel.main/windows))))
        ctx {:segel segel :hub hub-sock}]
    (try
      (when-not (wait-for 40000 #(= 3 (count (filter (comp title-tab :title) (panes)))))
        (throw (ex-info "three pane windows did not come up" {:windows (panes)})))
      (split-tab! s panes 1)
      (let [sid (:session_id (first (:sessions (api s "session.list" {}))))
            w3 (:window_id (nth (:windows (api s "session.view" {:session_id sid})) 2))]
        (api s "session.set_window_label" {:session_id sid :window_id w3 :label "jj demo ✓"}))
      (when-not (wait-for 10000 #(some (fn [w] (= "3 jj demo ✓" (:title w))) (panes)))
        (throw (ex-info "the jj tab's window was not retitled" {:windows (panes)})))
      (let [sid (:session_id (first (:sessions (api s "session.list" {}))))]
        (doseq [w (:windows (api s "session.view" {:session_id sid}))]
          (ts/rex! s "send" "-s" sid "-b" (:focused_block_id w) "ls -la --color=always /run/current-system/profile/bin\r")))
      (Thread/sleep 2000)
      (nv/ctl segel watch-form)
      (when-not (= 1 (focused-tab segel))
        (throw (ex-info "tab 1 is not focused at the start" {:windows (panes)})))
      (when-let [ms (some-> (System/getenv "BENCH_HOLD_MS") parse-long)]
        (println "holding" root) (flush) (Thread/sleep ms))
      (let [ctx (assoc ctx :server s :sid (:session_id (first (:sessions (api s "session.list" {}))))
                       :ctrl-route? (nv/ctl segel '(boolean (some #(and (= "dev.engstrand.RexPane" (:class %)) (= :action (:kind %)))
                                                                   (:app-routes @segel.main/keyreg)))))
            rows (vec (for [r (range (inc rounds)) [c n] (if (zero? r) trials (drop 3 trials))]
                        (let [row (assoc (trial! ctx c n) :round r)] (prn row) row)))
            _ (do (trial! ctx :ctrl-n 1) (split-tab! s panes 2) (Thread/sleep 1000))
            jj-split (vec (for [[c n] [[:super-g 3] [:ctrl-n 1] [:super-g 3]]]
                            (let [row (assoc (trial! ctx c n) :round :jj-split)] (prn row) row)))]
        {:rows (into rows jj-split) :frames (switch-frames root) :resumes (resumes root)})
      (finally
        (p/destroy-tree hub)
        (kill-ours! root)
        (nv/stop! segel)
        (try (ts/stop! s) (catch Exception _ nil))))))

(defn- median [xs] (when (seq xs) (nth (sort xs) (quot (count xs) 2))))

(defn summary
  [{:keys [rows frames resumes]}]
  (let [cold (take 3 rows)
        warm (filter #(and (number? (:round %)) (pos? (:round %))) rows)
        firsts (vals (reduce (fn [m [slot :as f]] (if (m slot) m (assoc m slot f))) {} frames))
        later (remove (set firsts) frames)
        stats (fn [xs] {:n (count xs) :p50 (median xs) :max (when (seq xs) (reduce max xs))})]
    {:resumes resumes
     :rex-behind (vec (for [r rows :when (not (:rex-ok r))] (select-keys r [:chord :tab :round])))
     :cold (vec (for [r cold :when (#{2 3} (:tab r))] (select-keys r [:chord :tab :focus-ms])))
     :warm (into (sorted-map) (for [[c rs] (group-by :chord warm)] [c (stats (keep :focus-ms rs))]))
     :jj-split (vec (for [r rows :when (= :jj-split (:round r)) :when (= :super-g (:chord r))] (:focus-ms r)))
     :frame-first (stats (map second firsts))
     :frame-later (stats (map second later))
     :frame-alloc (stats (map #(nth % 2) frames))
     :frame-draw (stats (map #(nth % 3) frames))}))

(defn -main [& args]
  (let [keep? (some #{"--keep"} args)
        opt (fn [k] (second (drop-while #(not= k %) args)))
        rounds (or (some-> (opt "--rounds") parse-long) 5)
        segel-config (or (opt "--segel-config") (str checkout "/desktop/configs/segel"))
        root (str (fs/create-temp-dir {:prefix "brygga-tabswitch-"}))]
    (try
      (let [r (run! root rounds segel-config)
            missed (remove #(and (:focus-ms %) (:rex-ok %)) (:rows r))]
        (println "frames" (pr-str (:frames r)))
        (println "summary" (pr-str (summary r)))
        (when (seq missed)
          (println "FAIL" (count missed) "switches did not land or Rex did not follow:" (pr-str missed))
          (System/exit 1)))
      (finally
        (p/sh "test-display" "--name" display "stop")
        (if keep? (println "kept" root) (fs/delete-tree root))))))
