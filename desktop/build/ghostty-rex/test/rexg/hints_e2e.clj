(ns rexg.hints-e2e
  "Cmd+Y's tiny fingers in the windows mode (T272), end to end on the hidden
  test display (T200) at the laptop's scale of 1.6: a throwaway Rex server,
  the hub with rexg-panes drawing a window per pane, and a Dusk of this
  checkout's config. A pane prints a URL, a path and a hash; Cmd+Y goes
  through keyway's remaps (keyway sim, as verify:tabkeys does) and sway runs
  the command keys.lua's Cmd+Y runs in Hyprland when Rex's panes are windows.
  Dusk must then draw a label on each token, over the cells the token is
  drawn in, and typing the URL's label must copy it.

    bb verify:hints [--keep]"
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [rexg.tabkeys-e2e :as tk]
            [rexg.verify :as v]
            [rexmux.testserver :as ts]))

(def ^:private here (str (fs/parent (fs/parent (fs/parent (fs/absolutize *file*))))))
(def ^:private checkout (str (fs/canonicalize (fs/path here ".." ".." ".."))))
(def display "ghostty-rex-hints")
(def pane-class "dev.engstrand.RexPane")
(def url "https://example.com/t272-hint")
(def results (atom []))

(defn- check! [name ok & [detail]]
  (swap! results conj {:name name :ok (boolean ok) :detail detail})
  (println (if ok "PASS" "FAIL") (str "hints: " name) (if detail (str "- " detail) ""))
  ok)

(defn- wait-for [ms f]
  (loop [t 0]
    (or (try (f) (catch Exception _ nil))
        (when (< t ms) (Thread/sleep 100) (recur (+ t 100))))))

(defn- in-display [& argv] (apply p/sh "test-display" "--name" display "exec" "--" argv))

(defn- api [s method & [params]]
  (let [{:keys [exit out err]} (ts/rex! s "api" "call" method (json/generate-string (or params {})))]
    (when-not (zero? exit) (throw (ex-info (str method ": " err) {})))
    (json/parse-string out true)))

(defn- session [s label] (some #(when (= label (:label %)) %) (:sessions (api s "session.list"))))

(defn- sway-windows []
  (let [t (json/parse-string (:out (in-display "swaymsg" "-t" "get_tree")) true)]
    (vec (for [n (tree-seq map? #(concat (:nodes %) (:floating_nodes %)) t) :when (:app_id n)]
           {:app (:app_id n) :title (:name n) :focused (:focused n)}))))

(defn- dusk-bin []
  (or (System/getenv "DUSK_BIN")
      (first (filter fs/executable? [(str checkout "/desktop/build/dusk/target/release/dusk")
                                     "/home/engstrand/guix/desktop/build/dusk/target/release/dusk"]))))

(defn yank-command
  "What keys.lua's Cmd+Y runs when Rex's panes are windows of their own."
  []
  (second (re-find #"function M.mux_yank\(\)(?s:.*?)hl\.exec_cmd\(\"([^\"]+)\"\)"
                   (slurp (str checkout "/desktop/configs/hypr/keys.lua")))))

(defn- screenshot
  "The display as {:w :h :px bytes}, from grim's PPM."
  [root tag]
  (let [f (str root "/" tag ".ppm")]
    (in-display "grim" "-t" "ppm" f)
    (in-display "grim" (str root "/" tag ".png"))
    (let [b (fs/read-all-bytes f)
          ;; P6, then width, height and maxval, each ended by one whitespace byte.
          [off fields] (loop [i 2 fields [] cur ""]
                         (let [c (char (bit-and 0xff (aget b i)))]
                           (cond (Character/isWhitespace c)
                                 (let [fields (if (seq cur) (conj fields cur) fields)]
                                   (if (= 3 (count fields)) [(inc i) fields] (recur (inc i) fields "")))
                                 :else (recur (inc i) fields (str cur c)))))
          [w h] (map parse-long fields)]
      {:w w :h h :off off :px b})))

(defn- rgb [{:keys [w off px]} x y]
  (let [i (+ off (* 3 (+ x (* y w))))]
    (mapv #(bit-and 0xff (aget ^bytes px (+ i %))) (range 3))))

(defn- region
  "The colors in a screenshot's rect, in physical pixels at SCALE."
  [shot {:keys [x y w h]} scale]
  (let [s (double scale)]
    (for [py (range (int (* y s)) (int (* (+ y h) s))) px (range (int (* x s)) (int (* (+ x w) s)))]
      (rgb shot px py))))

(defn- bright? [[r g b]] (> (+ r g b) 600))
(defn- labelled? [[r g b]] (and (> r 160) (> b 200) (< g 200) (> b g)))

(defn- start! [root tag argv env]
  (let [f (str root "/" tag ".sh")]
    (spit f (str "#!/bin/sh\n" (str/join "\n" (for [[k x] env] (str "export " k "='" x "'")))
                 "\ncd '" here "' && exec " (str/join " " (map #(str "'" % "'") argv)) "\n"))
    (fs/set-posix-file-permissions f "rwxr-xr-x")
    (p/process {:out (str root "/" tag ".out") :err (str root "/" tag ".out")}
               "test-display" "--name" display "exec" "--" "dbus-run-session" "--" f)))

(defn- kill-ours!
  "Every process whose command line names ROOT: this run's rexg-panes and
  helpers, never the person's."
  [root]
  (doseq [pid (keep #(parse-long (str/trim %)) (str/split-lines (str (:out (p/sh "pgrep" "-f" "--" root)))))]
    (p/sh "kill" (str pid))))

(defn- cmd-y!
  "Press Cmd+Y as keyway passes it on, and return the tiny fingers the hub
  asks for: {:rects :texts :window :grid}, from its log's Nth hints line."
  [root n]
  (apply in-display "wtype" "-k" "Shift_L" "-s" "150" (tk/emitted "d:lmet t:10 d:y t:10 u:y t:10 u:lmet t:100"))
  (some-> (wait-for 8000 #(nth (filter (fn [l] (str/starts-with? l "hints ")) (str/split-lines (slurp (str root "/hub.log")))) n nil))
          (subs (count "hints ")) edn/read-string))

(defn- url-rect [{:keys [rects texts]}]
  (let [label (some (fn [[l t]] (when (= url t) l)) texts)]
    (some #(when (= label (:label %)) %) rects)))

(defn run! [root]
  (when-not (tk/keyway-bin) (throw (ex-info "keyway not found: make build NAME=keyway, or install it" {})))
  (when-not (dusk-bin) (throw (ex-info "Dusk is not built: make build NAME=dusk" {})))
  ;; Dusk draws with the GPU (GPUI), which the headless sway offers only
  ;; through its GLES2 renderer.
  (p/sh {:extra-env {"WLR_RENDERER" "gles2"}} "test-display" "--name" display "--size" "1600x1000" "start")
  (in-display "swaymsg" "output * scale 1.6")
  (let [bin (ts/stubs! (str root "/stubs"))
        _ (fs/create-sym-link (str bin "/rex") (ts/rex-bin))
        s (ts/start! {:path-prepend bin})
        config (str root "/config.edn")
        _ (v/config! s config [{:label "shell"}])
        ;; The test XDG_RUNTIME_DIR holds the display's socket under its own
        ;; name, so Dusk's socket, named after it, lands there too.
        wd (with-redefs [v/display display] (get (v/client-env s root config) "WAYLAND_DISPLAY"))
        run-dir (str (:root s) "/run")
        _ (fs/create-sym-link (str run-dir "/" (fs/file-name wd)) wd)
        env (merge (with-redefs [v/display display] (v/client-env s root config))
                   {"WAYLAND_DISPLAY" (str (fs/file-name wd)) "GHOSTTY_REX_WINDOWS_SOCKET" (str root "/hub.sock")
                    "GHOSTTY_REX_WM" "sway" "REXG_LOG" (str root "/hub.log") "GHOSTTY_REX_PANES" "own"
                    "REXG_PANES_LOG" (str root "/panes.log")
                    "REXG_PANES" (str (fs/path (fs/parent (v/render-bin)) "rexg-panes"))})
        cmd (yank-command)
        yank (str root "/yank.sh")
        _ (spit yank (str "#!/bin/sh\n" (str/join "\n" (for [[k x] env] (str "export " k "='" x "'")))
                          "\nexec " cmd " >>'" root "/yank.out' 2>&1\n"))
        _ (fs/set-posix-file-permissions yank "rwxr-xr-x")
        hub (start! root "hub" [(str (fs/which "bb")) "-Xmx32m" "windows"] env)
        dusk (atom nil)
        panes #(filter (fn [w] (= pane-class (:app w))) (sway-windows))
        clip (str root "/clipboard")]
    (try
      (check! "keys.lua's Cmd+Y runs a command when Rex's panes are windows" (= "rex -C ghostty-rex do mx.hints.open" cmd) cmd)
      (in-display "swaymsg" (str "bindsym Mod4+y exec " yank))
      (let [keys (tk/emitted "d:lmet t:10 d:y t:10 u:y t:10 u:lmet t:100")]
        (check! "keyway passes Cmd+Y on as Super+Y"
                (= ["-m" "logo" "-p" "y" "-p" "y" "-m" "logo"] (map str/lower-case (remove #{"-s" "10" "100"} keys))) (pr-str keys)))
      (let [sid (:session_id (wait-for 30000 #(session s "main")))]
        (check! "the hub makes the session" sid)
        (check! "a window for the shell pane" (wait-for 30000 #(= 1 (count (panes)))) (pr-str (sway-windows)))
        (Thread/sleep 1500)
        (let [block (:focused_block_id (first (:windows (api s "session.view" {:session_id sid}))))]
          (ts/rex! s "send" "-s" sid "-b" block (str "clear; printf '\\n%s\\n/tmp/t272/notes.txt  1a2b3c4d5e6f\\n' " url "\r"))
          (wait-for 5000 #(str/includes? (str (:out (ts/rex! s "capture" "-s" sid "-b" block "--trim"))) "1a2b3c4d5e6f"))
          (Thread/sleep 1200)
          ;; At the laptop's 1.6, where rexg-panes' cells are fractions of a
          ;; logical pixel: each label's box must hold its token's text.
          (let [shot (screenshot root "01-scale-1.6")
                asked (cmd-y! root 0)
                target (url-rect asked)
                scale (get-in asked [:window :scale] 1.6)
                above (assoc target :y (- (:y target) (:h target)))]
            (check! "Cmd+Y opens tiny fingers with a label on the URL, the path and the hash"
                    (every? (set (vals (:texts asked))) [url "/tmp/t272/notes.txt" "1a2b3c4d5e6f"])
                    (or (pr-str asked) (slurp (str root "/yank.out"))))
            (check! "at scale 1.6 the URL's label box sits on its text, and the blank row above has none"
                    (and target (some bright? (region shot target scale)) (not-any? bright? (region shot above scale)))
                    (pr-str {:target target :window (:window asked)})))
          ;; Dusk draws nothing at a scale other than 1 on the headless sway
          ;; (wp_viewport.set_destination is refused), so the rest is at 1.
          (in-display "swaymsg" "output * scale 1")
          (reset! dusk (start! root "dusk" [(dusk-bin) "--config" (str checkout "/desktop/configs/dusk/config.clj")
                                             "--runtime" (str checkout "/desktop/build/dusk/runtime") "--no-notifications"] env))
          (check! "Dusk starts on the hidden display" (wait-for 30000 #(re-find #"loaded" (slurp (str root "/dusk.out"))))
                  (slurp (str root "/dusk.out")))
          (Thread/sleep 2000)
          (let [shot (screenshot root "02-before")
                asked (cmd-y! root 1)
                target (url-rect asked)]
            (Thread/sleep 1500)
            (let [after (screenshot root "03-hints")
                  chip (assoc target :w (min 14 (:w target)))]
              (check! "at scale 1 the URL's label box sits on its text" (and target (some bright? (region shot target 1))) (pr-str target))
              (check! "Dusk draws the URL's label on its first cells" (some labelled? (region after chip 1))
                      (pr-str (take 6 (distinct (region after chip 1)))))
              (apply in-display "wtype" "-k" "Shift_L" "-s" "150" (mapcat (fn [c] ["-k" (str c) "-s" "80"]) (:label target)))
              (check! "typing its label copies the URL" (wait-for 5000 #(= url (slurp clip)))
                      (when (fs/exists? clip) (slurp clip)))
              (Thread/sleep 800)
              (check! "the labels are gone after the pick" (not-any? labelled? (region (screenshot root "04-after") chip 1)))))))
      (finally
        (p/destroy-tree hub) (some-> @dusk p/destroy-tree)
        (kill-ours! root)
        (try (ts/stop! s) (catch Exception _ nil))
        (p/sh "test-display" "--name" display "stop"))))
  (every? :ok @results))

(defn -main [& args]
  (let [root (str (fs/create-temp-dir {:prefix "ghostty-rex-hints-"}))
        ok (try (run! root) (catch Throwable e (check! "the run" false (or (ex-message e) (str e)))))]
    (spit (str root "/results.edn") (pr-str @results))
    (println (format "hints: %d checks, %d failed; logs in %s" (count @results) (count (remove :ok @results)) root))
    (when (and ok (not (some #{"--keep"} args))) (fs/delete-tree root))
    (System/exit (if ok 0 1))))
