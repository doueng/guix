(ns brygga.tabswitch-bench
  "How long a tab switch takes in the windows mode, end to end on the hidden
  test display (T421): a throwaway Rex server, the hub with brygga-panes
  drawing a window per pane inside a nested segel of this checkout's config,
  as under the person's segel. Each trial types a chord with wtype into the
  nested segel and times it until segel focuses the tab's window and until
  that window has drawn (segel shows it): Ctrl+N, what roder makes of Cmd+N,
  and Super+G, Super+Return and Super+E, segel's own keys. The first visit to
  a tab is its cold switch. HOME is the server's, whose .local/bin links this
  checkout's desktop/bin, so no key reaches the person's Rex. BENCH_PANES
  runs another brygga-panes, such as Home's.

    bb bench:tabswitch [--rounds N] [--segel-config DIR] [--keep]

  prints a row per trial and a summary. --segel-config times another
  init.clj, such as the one before T421."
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
  "Every process whose command line names ROOT: this run's brygga-panes and
  helpers, never the person's."
  [root]
  (doseq [pid (keep #(parse-long (str/trim %)) (str/split-lines (str (:out (p/sh "pgrep" "-f" "--" root)))))]
    (p/sh "kill" (str pid))))

(def ^:private watch-form
  ;; In the nested segel: each focus change and each frame segel shows, with
  ;; the wall clock, which this process shares.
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
  "Each chord as presses: segel's modifier bits (router.zig: 1 Shift, 2 Ctrl,
  4 Alt, 8 Super) and an evdev key code, for tab N."
  {:ctrl-n (fn [n] [[2 (inc n)]])
   :super-g (fn [_] [[8 34]])
   :super-return (fn [_] [[8 28]])
   :super-e (fn [_] [[8 18]])
   ;; Alt+Space t N, the Rex leader tree's Tab N.
   :leader-t-n (fn [n] [[4 57] [0 20] [0 (inc n)]])
   ;; Alt+Space t l, the next tab: N is where it should land.
   :leader-next (fn [_] [[4 57] [0 20] [0 38]])
   ;; Alt+Space t h, the previous tab.
   :leader-prev (fn [_] [[4 57] [0 20] [0 35]])})

(defn- d-frame
  "The hub's D frame for ACTION: D, a 4-byte big-endian length, the name.
  Built by hand: snabb's DataOutputStream has no writeByte or writeInt."
  ^bytes [action]
  (let [b (.getBytes ^String action "UTF-8")
        n (alength b)]
    (byte-array (map unchecked-byte (concat [68 (bit-shift-right n 24) (bit-and 255 (bit-shift-right n 16)) (bit-and 255 (bit-shift-right n 8)) (bit-and 255 n)]
                                            (seq b))))))

(defn- hub-do!
  "Send the hub a D frame for ACTION, as segel's keys do; the wall clock then."
  [sock action]
  (with-open [ch (java.nio.channels.SocketChannel/open (java.net.UnixDomainSocketAddress/of ^String sock))]
    (let [out (java.nio.channels.Channels/newOutputStream ch)
          frame (d-frame action)
          t (System/currentTimeMillis)]
      (.write out frame) (.flush out)
      (.read (java.nio.channels.Channels/newInputStream ch))
      t)))

(defn- press!
  "Press CHORD for tab N; the wall clock when it went in. segel's own chords
  go through the nested segel's hardware input path (inject-key!: its router,
  its bindings, then the focused window). Ctrl+N with no segel route for it
  goes on to the pane window, whose brygga-panes sends the hub a c frame:
  that is the hub's D frame for the same command here, as the nested segel
  cannot hand a pane a keyboard with a full keymap (the display's only
  keyboard is wtype's)."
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
  "Tab N's pane Rex remembers, and segel's id of the window showing it, from
  Rex's view and the hub's windows-file."
  [{:keys [server sid hub]} n]
  (let [block (:focused_block_id (nth (:windows (api server "session.view" {:session_id sid})) (dec n)))
        addr (get-in (clojure.edn/read-string (slurp (str/replace hub #"\.sock$" ".edn"))) [:wins block])]
    [block (some->> (re-find #"^0x([0-9a-fA-F]+)$" (str addr)) second (#(Long/parseLong % 16)))]))

(defn trial!
  "Press CHORD (for tab N) and time it until segel focuses the window of the
  pane Rex remembers for tab N (in the split tab 2, its second pane);
  :rex-ok says Rex's active tab became tab N, still on that pane (segel may
  show it first and have the hub tell Rex)."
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
  "brygga-panes' log of each shown tab's first frame (T421): [slot ms alloc
  draw], in order."
  [root]
  (let [f (str root "/panes.log")]
    (vec (for [l (when (fs/exists? f) (str/split-lines (slurp f)))
               :let [[_ slot ms a d] (re-find #"slot (\S+): switch frame ([\d.]+) ms after resume \(alloc ([\d.]+), draw ([\d.]+)\)" l)]
               :when slot]
           [slot (parse-double ms) (parse-double a) (parse-double d)]))))

(defn- resumes
  "How each shown tab's window came back, from brygga-panes' log: :kept (its
  kept frame shows at once), :last or :blank (its background until it draws)."
  [root]
  (let [f (str root "/panes.log")]
    (frequencies (for [l (when (fs/exists? f) (str/split-lines (slurp f)))
                       :let [[_ how] (re-find #": resumed ?(.*)$" l)]
                       :when how]
                   (case how "showing its kept frame" :kept "showing its last frame" :last "blank" :blank :blank)))))

(def ^:private trials
  ;; Starting on tab 1, with tabs 2 and 3 never shown: their first visits are
  ;; the cold switches.
  [[:ctrl-n 2] [:ctrl-n 1] [:super-g 3]
   [:ctrl-n 1] [:ctrl-n 3] [:ctrl-n 1] [:super-g 3] [:super-return 1] [:super-e 2] [:super-g 3]
   [:leader-t-n 1] [:leader-t-n 2] [:leader-next 3] [:leader-prev 2] [:ctrl-n 1] [:ctrl-n 2] [:ctrl-n 3]])

(defn- split-tab!
  "Split tab I+1 (from 0) in two, leave Rex remembering its second pane, and
  come back to tab 1: a tab key must land on that pane, not on the first,
  which alone carries the tab's number in its title (T421 review)."
  [s panes i]
  (let [sid (:session_id (first (:sessions (api s "session.list" {}))))
        ws (:windows (api s "session.view" {:session_id sid}))
        n (count (panes))
        r (api s "session.new_split" {:session_id sid :anchor_id (:focused_block_id (nth ws i))
                                      :direction "horizontal" :side "after"
                                      :layout {:block {:flavor "com.superlogical.terminal.shell"}}})
        new (first (:block_ids r))]
    ;; Each focus once segel has settled, so the hub's echo of segel's
    ;; focus cannot undo it.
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
                         {"HOME" home "REX_SERVER" (get tenv "REX_SERVER") "REXMUX_REX" (get tenv "REXMUX_REX")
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
      ;; Tab 2 split in two, Rex remembering its second pane: a tab key must
      ;; land there, not on the first pane, which alone carries the tab's
      ;; number in its title (T421 review).
      (split-tab! s panes 1)
      ;; Tab 3 is the jj tab, labelled as repos labels it.
      (let [sid (:session_id (first (:sessions (api s "session.list" {}))))
            w3 (:window_id (nth (:windows (api s "session.view" {:session_id sid})) 2))]
        (api s "session.set_window_label" {:session_id sid :window_id w3 :label "jj demo ✓"}))
      (when-not (wait-for 10000 #(some (fn [w] (= "3 jj demo ✓" (:title w))) (panes)))
        (throw (ex-info "the jj tab's window was not retitled" {:windows (panes)})))
      ;; A screenful of coloured text in each pane, for brygga-panes to draw.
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
            ;; Last, the jj tab split too, Rex remembering its hidden second
            ;; pane: Super+G must still land there (T421 review).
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
  "Cold: the first visits to tabs 2 and 3. Warm: per chord, after round 0.
  Frames: from a shown tab's resume to its first frame, the first for each
  window and the rest."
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
     ;; Super+G to the jj tab once it is split, its remembered pane hidden.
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
        ;; As a check: every switch lands, and Rex follows it.
        (when (seq missed)
          (println "FAIL" (count missed) "switches did not land or Rex did not follow:" (pr-str missed))
          (System/exit 1)))
      (finally
        (p/sh "test-display" "--name" display "stop")
        (if keep? (println "kept" root) (fs/delete-tree root))))))
