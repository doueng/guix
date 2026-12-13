(ns brygga.windows-verify
  "The windows mode end to end (brygga.windows, T225): the hub on the
  hidden test display (a headless sway) against a throwaway Rex server, one
  Ghostty process holding a window per pane. bb verify runs it after the
  one-window checks; bb verify:windows runs it alone.

  Checks: the startup tabs open one window each in one Ghostty process,
  each pane sized to its window and named after its tab; typing in a window
  reaches its pane, and Ghostty's answer to the pane's question does not;
  Super+G's rex -C brygga do mx.tab.select_3 focuses tab 3's window; a
  closed window parks its pane, whose program goes on, and M-x Windows:
  show every pane opens it again; a split opens a window; a project switch
  repoints the windows; M-x Client: reload keeps them; a Kitty graphics
  image reaches the window; tiny fingers and a prompt for text go to the
  launcher (BRYGGA_PICK_CMD stands in for segel) and echoes to notifications;
  an agent blocked in an unfocused pane makes its window urgent; switching
  back to a session takes under 300 ms; Cmd+F (desktop/bin/winhint) lists a
  hidden session's pane and picking it shows that session and focuses its
  window (T273); a hub started before Rex answers
  rex api list (the login race, T259) still runs Cmd+Return's mx.tab.select_1
  once Rex is up. Measured: echo and first paint through a relay
  in a pty, the switch's paint time, and memory per window."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [brygga.verify :as v]
            [rexmux.testserver :as ts]))

(def ^:private here (str (fs/parent (fs/parent (fs/parent (fs/absolutize *file*))))))
(def display "brygga-windows")
(def class "dev.engstrand.RexPane")
(def results (atom []))
;; bb verify:panes: the same checks with brygga-panes drawing the windows (T232
;; step 4) in place of the shared Ghostty and its relays.
(defn- panes? [] (or (= "own" (System/getProperty "brygga.panes")) (= "own" (System/getenv "BRYGGA_PANES_MODE"))))
(def measured (atom {}))
(def ^:private green-png
  "A 4 by 4 green PNG."
  "iVBORw0KGgoAAAANSUhEUgAAAAQAAAAECAIAAAAmkwkpAAAAP0lEQVR4AQE0AMv/AAD/AAD/AAD/AAD/AAAA/wAA/wAA/wAA/wAAAP8AAP8AAP8AAP8AAAD/AAD/AAD/AAD/AJ6jD/EEPA7HAAAAAElFTkSuQmCC")
(def ^:private placeholder
  "U+10EEEE, the cell a Kitty image's virtual placement is drawn in."
  (String. (Character/toChars 0x10EEEE)))

(defn- check! [name ok & [detail]]
  (swap! results conj {:name name :ok (boolean ok) :detail detail})
  (println (if ok "PASS" "FAIL") (str "windows: " name) (if detail (str "- " detail) ""))
  ok)

(defn- measure! [k v] (swap! measured assoc k v) (println "MEASURE" k (pr-str v)) v)

(defn- wait-for [ms f]
  (loop [t 0]
    (or (try (f) (catch Exception _ nil))
        (when (< t ms) (Thread/sleep 100) (recur (+ t 100))))))

(defn- in-display [& argv] (apply p/sh "test-display" "--name" display "exec" "--" argv))

(defn- vpointer
  "target/vpointer, the virtual mouse (test/brygga/vpointer.c): the hidden
  display's seat has no pointer, so sway's cursor commands reach no client."
  []
  (let [vp (str (fs/path (fs/parent (v/render-bin)) "vpointer"))]
    (when-not (fs/exists? vp) @(p/process {:dir here :inherit true} "snabb" "build"))
    vp))

(defn- keys! [& ks]
  (apply in-display "wtype" "-k" "Shift_L" "-s" "150"
         (mapcat (fn [k] (concat (if (string? k) [k] ["-k" (second k)]) ["-s" "100"])) ks))
  (Thread/sleep 300))

(defn- api [s method & [params]]
  (let [{:keys [exit out err]} (ts/rex! s "api" "call" method (json/generate-string (or params {})))]
    (when-not (zero? exit) (throw (ex-info (str method ": " err) {})))
    (json/parse-string out true)))

(defn- session [s label] (some #(when (= label (:label %)) %) (:sessions (api s "session.list"))))
(defn- view [s sid] (api s "session.view" {:session_id sid}))
(defn- capture [s sid block] (:out (ts/rex! s "capture" "-s" sid "-b" block "--trim")))
(defn- block-size [s sid block]
  (let [r (api s "block.method" {:session_id sid :block_id block :method "size"})] [(:columns r) (:rows r)]))
(defn- tabs [s sid] (vec (for [w (:windows (view s sid))] {:label (:label w) :block (:focused_block_id w) :id (:window_id w)})))
(defn- foreground [s sid block]
  (get-in (api s "block.method" {:session_id sid :block_id block :method "process"}) [:foreground :name]))

(defn- windows
  "The pane windows on the display: {:id :title :focused :rect}."
  []
  (let [t (json/parse-string (:out (in-display "swaymsg" "-t" "get_tree")) true)]
    (vec (for [n (tree-seq map? #(concat (:nodes %) (:floating_nodes %)) t) :when (= class (:app_id n))]
           {:id (:id n) :title (:name n) :focused (:focused n) :rect (:rect n) :pid (:pid n) :urgent (:urgent n)}))))

(defn- window-titled [prefix] (some #(when (str/starts-with? (str (:title %)) prefix) %) (windows)))

(defn- pss
  "PSS in kB of PID, from smaps_rollup."
  [pid]
  (some->> (when pid (:out (p/sh "cat" (str "/proc/" pid "/smaps_rollup"))))
           (re-find #"(?m)^Pss:\s+(\d+)") second parse-long))

(defn- pids-of [pattern]
  (keep #(some-> (re-find #"^\d+" (str/trim %)) parse-long)
        (str/split-lines (str (:out (p/sh "pgrep" "-f" "--" pattern))))))

(defn- pty-relay!
  "brygga-render --relay as slot SLOT in a COLSxROWS pty made by script(1), as
  a window would run it, collecting what it writes with times."
  [env sock slot cols rows]
  (let [proc (p/process {:env env :err :discard}
                        "script" "-qfec" (str "stty cols " cols " rows " rows "; exec " (get env "BRYGGA_RENDER") " --relay " sock " " slot) "/dev/null")
        out (java.io.ByteArrayOutputStream.)
        marks (atom [])
        now #(quot (System/nanoTime) 1000000)]
    (future (let [in (:out proc) buf (byte-array 65536)]
              (loop [] (let [n (.read ^java.io.InputStream in buf)]
                         (when (pos? n)
                           (locking out (.write out buf 0 n) (swap! marks conj [(now) (.size out)]))
                           (recur))))))
    {:proc proc :in (:in proc) :now now
     :size #(locking out (.size out))
     :text #(locking out (String. (.toByteArray out) "UTF-8"))
     :wait (fn [t0 pos needle ms]
             (loop []
               (let [b (locking out (.toByteArray out))
                     t (String. ^bytes b (int pos) (int (- (alength ^bytes b) pos)) "ISO-8859-1")
                     i (str/index-of t needle)]
                 (cond i (- (some (fn [[tm sz]] (when (> sz (+ pos i)) tm)) @marks) t0)
                       (> (- (now) t0) ms) nil
                       :else (do (Thread/sleep 2) (recur))))))}))

(defn- type! [{:keys [in]} s] (.write ^java.io.OutputStream in (.getBytes ^String s "UTF-8")) (.flush ^java.io.OutputStream in))

(defn- median [xs] (when (seq xs) (nth (sort xs) (quot (count xs) 2))))
(defn- pct [xs q] (when (seq xs) (nth (sort xs) (min (dec (count xs)) (int (* q (count xs)))))))

(defn- echo-times
  "Type N letters into the relay's pty one at a time and time each echo."
  [{:keys [now size wait] :as r} n]
  (vec (for [i (range n)
             :let [c (str (char (+ 97 (mod i 26)))) t0 (now) pos (size)]]
         (do (type! r c) (wait t0 pos c 2000)))))

(defn- pixel
  "The [r g b] at X Y on the display."
  [x y]
  (let [f (str (fs/create-temp-file {:suffix ".ppm"}))]
    (in-display "grim" "-t" "ppm" "-g" (str x "," y " 1x1") f)
    (let [b (fs/read-all-bytes f) n (alength b)]
      (fs/delete f)
      (mapv #(bit-and 0xff (aget b (- n (- 3 %)))) (range 3)))))

(defn- start-hub! [root env]
  (let [f (str root "/hub.sh")]
    (spit f (str "#!/bin/sh\n" (str/join "\n" (for [[k x] env] (str "export " k "='" x "'")))
                 "\ncd '" here "' && '" (fs/which "snabb") "' -Xmx32m windows 2>>'" root "/hub.err'\n"
                 ;; The session bus lives on after a reload, which starts a new hub.
                 "sleep 100000\n"))
    (fs/set-posix-file-permissions f "rwxr-xr-x")
    (p/process {:out (str root "/hub.out") :err (str root "/hub.out")}
               "test-display" "--name" display "exec" "--" "dbus-run-session" "--" f)))


(defn- echo-phase!
  "Echo and first paint through the relay, timed in a pty: a second hub on
  a session of one shell tab, which opens no window (BRYGGA_OPEN=none),
  so the relay started by hand for its slot 1 shows the pane."
  [root s env check!]
  (let [{:keys [session_id]} (api s "session.create" {:label "echo" :initial_windows [{:window_label "sh" :layout {:block {:flavor "com.superlogical.terminal.shell" :options {:command ["bash" "--norc" "--noprofile"] :cwd (:root s)}}}}]})
        sock2 (str root "/hub2.sock")
        env2 (merge env {"BRYGGA_WINDOWS_SOCKET" sock2 "BRYGGA_OPEN" "none" "BRYGGA_WM" "none"
                         "BRYGGA_LOG" (str root "/hub2.log")})
        hub2 (p/process {:env env2 :dir here :out (str root "/hub2.out") :err (str root "/hub2.out")}
                        (str (fs/which "snabb")) "-Xmx32m" "windows" "--session" session_id)]
    (try
      (let [slot (wait-for 20000 #(second (re-find #"slot :open (\d+)" (:out (p/sh "cat" (str root "/hub2.log"))))))
            _ (check! "a second hub reserves a slot for the echo session" slot)
            r (pty-relay! env2 sock2 slot 120 30)
            t0 ((:now r))
            painted ((:wait r) t0 0 "$ " 5000)]
        (measure! :first-paint-ms painted)
        (check! "a relay paints its pane within 300 ms" (and painted (< painted 300)) (str painted " ms"))
        (Thread/sleep 1000)
        (let [times (vec (remove nil? (echo-times r 360)))]
          (measure! :echo-ms {:median (median times) :p90 (pct times 0.9) :n (count times)})
          (check! "echo: 360 keys come back" (= 360 (count times)) (count times)))
        (measure! :pss-kb-echo {:hub (pss (.pid ^Process (:proc hub2))) :relay (pss (first (pids-of (str "--relay " sock2))))})
        (p/destroy-tree (:proc r)))
      (finally (p/destroy-tree hub2)))))

(defn- login-race-phase!
  "T259: at login the hub started while the Rex server was still coming up;
  its engine's rex api list failed, and from then on every rex -C brygga
  do (Cmd+Return, Cmd+E, Alt+Space) answered no action. A hub whose rex api
  list fails until a flag file exists must still perform mx.tab.select_N, and
  pick up Rex's own commands once Rex answers."
  [root s env check!]
  (let [flag (str root "/rex-up")
        stub (str root "/late-rex")
        label "brygga-late"
        sock3 (str root "/hub3.sock")
        log (str root "/hub3.log")
        _ (spit stub (str "#!/bin/sh\n"
                          "case \" $* \" in *' api list '*) [ -e '" flag "' ] || { echo 'no server yet' >&2; exit 1; };; esac\n"
                          "exec '" (:bin s) "' \"$@\"\n"))
        _ (fs/set-posix-file-permissions stub "rwxr-xr-x")
        env3 (merge env {"BRYGGA_WINDOWS_SOCKET" sock3 "BRYGGA_OPEN" "none" "BRYGGA_WM" "none"
                         "BRYGGA_LOG" log "BRYGGA_LABEL" label "REXMUX_REX" stub})
        hub3 (p/process {:env env3 :dir here :out (str root "/hub3.out") :err (str root "/hub3.out")}
                        (str (fs/which "snabb")) "-Xmx32m" "windows")
        actions #(count (:actions (json/parse-string (:out (ts/rex! s "-C" label "actions" "--json")) true)))]
    (try
      (check! "login race: the hub's rex api list fails while Rex is not up"
              (wait-for 20000 #(str/includes? (slurp log) "rex api list failed")))
      (let [before (wait-for 10000 #(let [n (actions)] (when (pos? n) n)))]
        (check! "login race: the hub still declares its own commands" before)
        ;; Rex is up: the very first Cmd+Return works, with no hub restart.
        (spit flag "")
        (let [{:keys [exit err]} (ts/rex! s "-C" label "do" "mx.tab.select_1")]
          (check! "login race: once Rex is up, the first rex -C brygga do mx.tab.select_1 (Cmd+Return) works"
                  (zero? exit) err))
        (check! "login race: and the hub adds Rex's commands"
                (wait-for 10000 #(< before (actions))) [before (actions)]))
      (finally (p/destroy-tree hub3)))))

(defn- log-ms
  "The times of brygga-panes' latency lines KIND in LOG past offset FROM."
  [log from kind]
  (let [t (try (slurp log) (catch Exception _ ""))]
    (vec (keep #(some-> (re-find (re-pattern (str "^lat " kind " ([0-9.]+) ms")) %) second parse-double)
               (str/split-lines (subs t (min from (count t))))))))

(defn- panes-echo-phase!
  "Our part of a keypress in brygga-panes, from its own log: a key's way from
  Wayland to the hub's socket, and Rex's bytes' way from the socket to a
  committed frame; and the whole round trip through Rex. Typed with wtype
  into tab 1's window, one letter at a time."
  [root s env]
  (let [log (str root "/panes.log")
        from (count (try (slurp log) (catch Exception _ "")))
        n 200]
    (in-display "swaymsg" "[title=\"^1 \"] focus")
    (Thread/sleep 500)
    (doseq [chunk (partition-all 50 (range n))]
      (apply in-display "wtype" (mapcat (fn [i] [(str (char (+ 97 (mod i 26)))) "-s" "60"]) chunk))
      (in-display "wtype" "-M" "ctrl" "u" "-m" "ctrl")
      (Thread/sleep 300))
    (Thread/sleep 500)
    (let [in (log-ms log from "key-in") rt (log-ms log from "key-to-frame")
          outs (let [t (try (slurp log) (catch Exception _ ""))]
                 (vec (keep #(when-let [[_ w d v] (re-find #"^lat out wait ([0-9.]+) draw ([0-9.]+) vsync (\d)" %)]
                               {:wait (parse-double w) :draw (parse-double d) :vsync (= v "1")})
                            (str/split-lines (subs t (min from (count t)))))))
          ;; The wait counts only for frames that did not wait for the
          ;; compositor's frame callback: that wait is the display's, not ours.
          wake (mapv :wait (remove :vsync outs)) draw (mapv :draw outs)
          sw (when (and (seq in) (seq wake) (seq draw)) (+ (median in) (median wake) (median draw)))]
      (measure! :panes-latency-ms {:key-in {:median (median in) :p90 (pct in 0.9) :n (count in)}
                                   :wake {:median (median wake) :p90 (pct wake 0.9) :n (count wake)}
                                   :draw {:median (median draw) :p90 (pct draw 0.9) :n (count draw)}
                                   :vsync-waits (count (filter :vsync outs))
                                   :key-to-frame {:median (median rt) :p90 (pct rt 0.9) :n (count rt)}})
      (check! "brygga-panes: every typed key reaches the hub" (>= (count in) n) (count in))
      (check! "brygga-panes: our part of a keypress is under 3 ms at the median (gate 3a)" (and sw (< sw 3.0)) (str sw " ms")))))

(defn run!
  "The windows checks, logs and screenshots in ROOT."
  [root]
  (let [bin (ts/stubs! (str root "/stubs"))
        s (ts/start! {:path-prepend bin})
        config (str root "/config.edn")
        _ (v/config! s config)
        _ (in-display "true")
        wd (str/trim (:out (in-display "sh" "-c" "printf %s \"$WAYLAND_DISPLAY\"")))
        wd (if (str/starts-with? wd "/") wd (str (System/getenv "XDG_RUNTIME_DIR") "/" wd))
        sock (str root "/hub.sock")
        ;; The launcher stands in: it logs each question and picks the URL (by
        ;; its label when tiny fingers label the window), else types t225-name
        ;; into a prompt for text, else takes the first row.
        pick (str root "/pick.bb")
        _ (spit pick (str "(require '[clojure.edn :as edn] '[clojure.string :as str])\n"
                          "(let [o (edn/read-string (slurp *in*))]\n"
                          "  (spit " (pr-str (str root "/picks.edn")) " (str (pr-str o) \"\\n\") :append true)\n"
                          "  (println (cond (:window-hints o) (some (fn [[l t]] (when (str/includes? t \"example.com\") l)) (:texts o))\n"
                          "                 (:free o) \"t225-name\"\n"
                          "                 :else (:value (or (first (filter #(str/includes? (:label %) \"example.com\") (:entries o))) (first (:entries o)))))))\n"))
        env (merge (v/client-env s root config)
                   {"WAYLAND_DISPLAY" wd "BRYGGA_WINDOWS_SOCKET" sock "BRYGGA_WM" "sway"
                    "BRYGGA_LOG" (str root "/hub.log")
                    "BRYGGA_PICK_CMD" (str "bb " pick) "BRYGGA_ECHO_FILE" (str root "/echo.txt")
                    "BRYGGA_CLIPBOARD_FILE" (str root "/clipboard.txt") "BRYGGA_OPEN_FILE" (str root "/opened.txt")}
                   (if-not (panes?)
                     {"BRYGGA_PANES_MODE" "ghostty"}
                     {"BRYGGA_PANES_MODE" "own" "BRYGGA_PANES_LOG" (str root "/panes.log")
                      "BRYGGA_PANES" (str (fs/path (fs/parent (v/render-bin)) "brygga-panes"))}))
        slurp? #(try (slurp %) (catch Exception _ ""))
        do! (fn [& args] (apply ts/rex! s "-C" "brygga" "do" args))
        shot! #(in-display "grim" (str root "/" % ".png"))
        t-start (System/currentTimeMillis)
        hub (start-hub! root env)]
    (try
      (let [sid (:session_id (wait-for 20000 #(session s "main")))
            _ (check! "the hub makes the startup session" sid)
            ts (wait-for 10000 #(let [t (tabs s sid)] (when (= 3 (count t)) t)))
            ws (wait-for 20000 #(let [w (windows)] (when (= 3 (count w)) w)))]
        (check! "each startup tab opens a window of class dev.engstrand.RexPane" ws (pr-str (map :title (windows))))
        (measure! :startup-windows-ms (- (System/currentTimeMillis) t-start))
        (Thread/sleep 2000)
        (if (panes?)
          (measure! :panes-pss-kb-3-windows (pss (first (pids-of (str "brygga-panes --open " sock)))))
          (measure! :ghostty-pss-kb-3-windows (pss (first (pids-of (str "--class=" class " --gtk"))))))
        (check! "the windows are one Ghostty process" (= 1 (count (distinct (map :pid (windows))))) (pr-str (distinct (map :pid (windows)))))
        (check! "each window is named after its tab: 1 shell .. 3 jjui"
                (wait-for 10000 #(= #{"1 " "2 varv" "3 jjui"}
                                    (set (map (fn [w] (if (str/starts-with? (:title w) "1 ") "1 " (:title w))) (windows)))))
                (pr-str (map :title (windows))))
        (check! "each stub's pane shows in its window and is sized to it"
                (wait-for 15000 #(every? (fn [{:keys [block]}] (let [[c r] (block-size s sid block)] (and (< c 80) (> r 24)))) ts))
                (pr-str (map #(block-size s sid (:block %)) ts)))
        (shot! "01-startup")
        ;; Typing into tab 1's window.
        (in-display "swaymsg" "[title=\"^1 \"] focus")
        (Thread/sleep 500)
        (let [shell (:block (first ts))]
          ;; printf runs alike in skal (the shipped shell, T274), fish and bash, and
          ;; only its output holds win-42.
          (keys! "printf win-%s%s 4 2" [:key "Return"])
          (check! "typing in a window reaches its pane" (wait-for 5000 #(str/includes? (capture s sid shell) "win-42"))
                  (pr-str (take-last 3 (str/split-lines (str (capture s sid shell))))))
          (keys! "bash --norc -c 'printf \"\\033[c\"; read -rs -d c r; sleep 1; echo da-answered'" [:key "Return"])
          (wait-for 6000 #(str/includes? (capture s sid shell) "da-answered"))
          (Thread/sleep 800)
          (let [tail (last (str/split-lines (capture s sid shell)))]
            (check! "Ghostty's answer to the pane's question is not typed into it"
                    (and (str/includes? (capture s sid shell) "da-answered") (not (re-find #"\d;\d+c|\?6" tail))) (pr-str tail)))
          ;; Kitty graphics pass straight through: a 40x40 red square at the top left.
          (ts/rex! s "send" "-s" sid "-b" shell "clear; printf '\\033_Ga=T,f=24,s=1,v=1,c=8,r=4;/wAA\\033\\\\'; sleep 5\r")
          (Thread/sleep 1500)
          (shot! "02-kitty-image")
          (let [{:keys [x y]} (:rect (window-titled "1 "))
                px (pixel (+ x 12) (+ y 12))]
            (check! "a Kitty graphics image reaches the window (pictures pass through)" (and (> (first px) 200) (< (second px) 60)) (pr-str px)))
          (Thread/sleep 4000)
          ;; As varv's Emacs shows a picture: a PNG file in a virtual placement,
          ;; drawn where the pane prints its placeholder cells (4 by 2).
          (let [png (str root "/green.png")
                _ (fs/write-bytes png (.decode (java.util.Base64/getDecoder) ^String green-png))
                path64 (.encodeToString (java.util.Base64/getEncoder) (.getBytes ^String png "UTF-8"))
                esc (fn [& xs] (apply str (map #(if (= % :esc) "\u001b" %) xs)))
                cells (fn [row] (esc :esc "[38;2;0;0;77m" (apply str (for [c ["\u0305" "\u030d" "\u030e" "\u0310"]] (str placeholder row c))) :esc "[0m\n"))
                out (str root "/kitty-png.out")]
            (spit out (str (esc :esc "_Ga=d,d=A" :esc "\\" :esc "_Ga=T,U=1,i=77,c=4,r=2,f=100,t=f,q=2;" path64 :esc "\\")
                           (cells "\u0305") (cells "\u030d")))
            (ts/rex! s "send" "-s" sid "-b" shell (str "clear; cat " out "; sleep 5\r"))
            (Thread/sleep 1500)
            (shot! "02-kitty-png")
            (let [{:keys [x y]} (:rect (window-titled "1 "))
                  px (pixel (+ x 12) (+ y 12))]
              (check! "a PNG file in placeholder cells shows in the window (varv's inline images)" (and (> (second px) 200) (< (first px) 60) (< (nth px 2) 60)) (pr-str px)))
            (Thread/sleep 4000))
          ;; Mouse selection in brygga-panes: a double click selects a word, Cmd+C
          ;; (Ctrl+Insert from roder) copies it, and Shift+Insert pastes it at
          ;; the prompt. (Ghostty's windows select by Ghostty's own code.)
          (when (panes?)
            (ts/rex! s "send" "-s" sid "-b" shell "clear; echo copy-me-t225 rest\r")
            (Thread/sleep 1000)
            (let [{:keys [x y]} (:rect (window-titled "1 "))]
              (in-display (vpointer) "at" (str (+ x 25)) (str (+ y 10)) "click" "2")
              (Thread/sleep 300)
              (shot! "02-selection")
              ;; A first Shift lets the new virtual keyboard settle, as in keys!.
              (in-display "wtype" "-k" "Shift_L" "-s" "150" "-M" "ctrl" "-k" "Insert" "-m" "ctrl")
              (Thread/sleep 300)
              (in-display "wtype" "-k" "Shift_L" "-s" "150" "-M" "shift" "-k" "Insert" "-m" "shift")
              (Thread/sleep 800)
              ;; The prompt line may wrap in a narrow window.
              (let [text (str/replace (str (capture s sid shell)) #"\r?\n" "")]
                (check! "a double click selects a word, Cmd+C copies it and Shift+Insert pastes it"
                        ;; The pasted word follows the echo's output at the prompt, whatever skal's prompt prints.
                        (re-find #"copy-me-t225 rest.*copy-me-t225\s*$" text) (pr-str (subs text (max 0 (- (count text) 60))))))
              (in-display "wtype" "-k" "Shift_L" "-s" "150" "-M" "ctrl" "u" "-m" "ctrl")
              (Thread/sleep 300)))
          ;; Tiny fingers: the hub reads the pane's text from Rex and asks the launcher.
          (ts/rex! s "send" "-s" sid "-b" shell "clear; echo https://example.com/t225\r")
          (Thread/sleep 800)
          (do! "mx.hints.open")
          (check! "tiny fingers label the pane's URL over its window"
                  (wait-for 5000 #(str/includes? (slurp? (str root "/picks.edn")) "https://example.com/t225")))
          (check! "picking it copies it" (wait-for 5000 #(= "https://example.com/t225" (slurp? (str root "/clipboard.txt")))))
          (check! "the echo line shows as a notification" (wait-for 3000 #(str/includes? (slurp? (str root "/echo.txt")) "Copied")))
          ;; A command that needs an argument, as Alt+Space TAB r or the launcher run it.
          (do! "mx.tab.rename")
          (check! "a prompt for text opens in the launcher and its answer renames the tab"
                  (wait-for 6000 #(= "t225-name" (:label (first (tabs s sid)))))
                  (pr-str (map :label (tabs s sid))))
          (check! "the renamed tab's window is titled after it" (wait-for 5000 #(window-titled "1 t225-name")))
          ;; Super+G.
          (do! "mx.tab.select_3")
          (check! "rex -C brygga do mx.tab.select_3 focuses tab 3's window"
                  (wait-for 5000 #(str/starts-with? (str (:title (some (fn [w] (when (:focused w) w)) (windows)))) "3 jjui"))
                  (pr-str (map (juxt :title :focused) (windows))))
          ;; An agent in an unfocused pane starts wanting the person: its window turns urgent.
          (ts/rex! s "send" "-s" sid "-b" shell "sh -c \"printf '\\033]7501;state=blocked:app=pi\\033\\\\'; sleep 6\"\r")
          (check! "an agent blocked in an unfocused pane rings its window"
                  (wait-for 6000 #(str/includes? (slurp? (str root "/hub.log")) (str "attention " shell))))
          (check! "and the compositor (here sway) marks that window urgent"
                  (wait-for 4000 #(:urgent (window-titled "! 1 "))) (pr-str (map (juxt :title :urgent) (windows))))
          ;; Rex forgets the status when its program ends.
          (wait-for 10000 #(window-titled "1 "))
          ;; Closing a window parks its pane.
          (in-display "swaymsg" "[title=\"^3 jjui\"] kill")
          (check! "a closed window stays closed" (do (Thread/sleep 1500) (not (window-titled "3 jjui"))))
          (check! "its pane and program go on in Rex" (= "jjui" (:label (nth (tabs s sid) 2))) (pr-str (map :label (tabs s sid))))
          (do! "mx.windows.show")
          (check! "M-x Windows: show every pane opens it again" (wait-for 8000 #(window-titled "3 jjui")))
          ;; A split opens a window.
          (api s "session.focus_window" {:session_id sid :window_id (:id (first ts))})
          (Thread/sleep 400)
          (do! "mx.pane.split_right")
          (check! "a split opens a fourth window" (wait-for 8000 #(= 4 (count (windows)))) (pr-str (map :title (windows))))
          (Thread/sleep 1500)
          (let [hub-pid (first (pids-of "snabb -Xmx32m windows"))
                gh (first (pids-of (str "--class=" class)))
                relays (pids-of "brygga-render --relay")]
            (if (panes?)
              (let [pp (first (pids-of (str "brygga-panes --open " sock)))]
                (measure! :pss-kb {:hub (pss hub-pid) :panes (pss pp) :windows (count (windows))})
                (check! "brygga-panes holds four windows in under 60 MB" (< (or (pss pp) 1e9) 61440) (str (pss pp) " kB")))
              (do (measure! :pss-kb {:hub (pss hub-pid) :ghostty (pss gh) :relays (mapv pss relays) :windows (count (windows))})
                  (check! "each relay stays under 3 MB" (every? #(< (or (pss %) 0) 3072) relays) (pr-str (mapv pss relays))))))
          (shot! "03-split")
          ;; The hub reloads; the windows stay and work.
          (let [before (set (map :id (windows)))]
            (do! "mx.client.reload")
            (Thread/sleep 6000)
            (check! "M-x Client: reload keeps every window" (= before (set (map :id (windows)))) (pr-str [before (map :id (windows))]))
            (in-display "swaymsg" "[title=\"^1 \"] focus")
            (Thread/sleep 400)
            (keys! "printf after-%s%s 4 2" [:key "Return"])
            (check! "typing works after the reload" (wait-for 5000 #(str/includes? (capture s sid shell) "after-42"))
                    (pr-str (take-last 3 (str/split-lines (str (capture s sid shell)))))))
          ;; A project switch repoints the windows.
          (let [project (str (:root s) "/projects/demo")
                _ (fs/create-dirs project)
                t0 (System/currentTimeMillis)]
            (do! "mx.session.open_project" (str "dir=" project))
            (let [sid2 (:session_id (wait-for 20000 #(session s "demo")))]
              (check! "a project switch makes the project's session" sid2)
              (check! "its tabs show in the same windows"
                      (wait-for 15000 #(and (= 3 (count (windows))) (some (fn [w] (str/includes? (:title w) "demo")) (windows))))
                      (pr-str (map :title (windows))))
              (measure! :project-switch-ms (- (System/currentTimeMillis) t0))
              (shot! "04-project")
              (let [t1 (System/currentTimeMillis)]
                (do! "mx.session.last")
                (check! "Alt+Space TAB ` goes back" (wait-for 10000 #(window-titled "1 t225-name"))
                        (pr-str (map :title (windows))))
                ;; Back to a session that exists: the switch the 300 ms budget is for
                ;; (the one above also makes the session and starts its programs).
                (measure! :switch-back-ms (- (System/currentTimeMillis) t1))
                (check! "switching back to an existing session repaints within 300 ms" (< (:switch-back-ms @measured) 300)
                        (str (:switch-back-ms @measured) " ms")))
              ;; Cmd+F (T273): the demo session's panes have no window now, so
              ;; winhint lists them; picking one shows its session and focuses it.
              (let [winhint (fn [& args]
                              (apply in-display "env" (concat (for [[k x] (merge env {"XDG_STATE_HOME" (str root "/state")
                                                                                      "XDG_DATA_HOME" (str root "/data")})]
                                                                 (str k "=" x))
                                                              [(str (fs/which "snabb")) (str (fs/normalize (fs/path here ".." ".." "bin" "winhint")))]
                                                              args)))
                    listed (:out (winhint "--list"))
                    tab1 (:block (first (tabs s sid2)))]
                (check! "Cmd+F lists the hidden session's panes by name" (str/includes? listed "demo › 1") listed)
                (let [r (winhint "--pick" "demo › 1")]
                  (check! "Cmd+F picks one" (zero? (:exit r)) (str/trim (str (:out r) (:err r)))))
                (check! "picking it shows its session in the windows"
                        (wait-for 10000 #(some (fn [w] (str/includes? (:title w) "demo")) (windows)))
                        (pr-str (map :title (windows))))
                (check! "and focuses its pane"
                        (wait-for 5000 #(= tab1 (:focused_block_id (some (fn [w] (when (= (:window_id w) (:active_window_id (view s sid2))) w))
                                                                         (:windows (view s sid2))))))
                        (pr-str (view s sid2)))
                (check! "and its window has the focus"
                        (wait-for 5000 #(str/starts-with? (str (:title (some (fn [w] (when (:focused w) w)) (windows)))) "1 "))
                        (pr-str (map (juxt :title :focused) (windows))))))))
        (p/destroy-tree hub)
        (Thread/sleep 1000)
        (if (panes?) (panes-echo-phase! root s env) (echo-phase! root s env check!))
        (login-race-phase! root s env check!))
      (finally
        (p/destroy-tree hub)
        (in-display "pkill" "-f" (str "class=" class))
        (in-display "pkill" "-f" "brygga-render --relay")
        (in-display "pkill" "-f" "brygga-panes --open")
        (try (ts/stop! s) (catch Exception _ nil))))))

(defn -main [& args]
  (let [root (str (fs/create-temp-dir {:prefix "brygga-windows-"}))]
    (println "windows run in" root)
    (try (run! root) (catch Throwable e (check! "the run" false (or (ex-message e) (str e)))))
    (p/sh "test-display" "--name" display "stop")
    (let [failed (remove :ok @results)]
      (spit (str root "/results.edn") (pr-str {:results @results :measured @measured}))
      (println (format "windows: %d checks, %d failed; logs in %s" (count @results) (count failed) root))
      (when (and (empty? failed) (not (some #{"--keep"} args))) (fs/delete-tree root))
      (System/exit (if (empty? failed) 0 1)))))
