(ns rexg.panes-compare
  "Gate 3a's second half (T232 step 4, docs/own-compositor.html): fish,
  Emacs, jj and pi look the same drawn by rexg-panes as by Ghostty. One
  throwaway Rex server holds a session with a tab for each; the windows
  hub shows it first through Ghostty, then through rexg-panes, on the hidden
  display at the panel's scale of 1.6 with the person's Ghostty config
  copied into the test HOME. Each window is captured in both and compared
  pixel by pixel; the PNGs stay in the run's folder for a look."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [rexg.verify :as v]
            [rexmux.testserver :as ts]))

(def ^:private here (str (fs/parent (fs/parent (fs/parent (fs/absolutize *file*))))))
(def display "ghostty-rex-panes-compare")
(def class "dev.engstrand.RexPane")

(defn- in-display [& argv] (apply p/sh "test-display" "--name" display "exec" "--" argv))

(defn- wait-for [ms f]
  (loop [t 0]
    (or (try (f) (catch Exception _ nil))
        (when (< t ms) (Thread/sleep 200) (recur (+ t 200))))))

(defn- windows []
  (let [t (json/parse-string (:out (in-display "swaymsg" "-t" "get_tree")) true)]
    (vec (for [n (tree-seq map? #(concat (:nodes %) (:floating_nodes %)) t) :when (= class (:app_id n))]
           {:title (:name n) :rect (:rect n)}))))

(defn- ppm
  "A PPM file's width, height and RGB bytes."
  [path]
  (let [b (fs/read-all-bytes path)
        hdr (loop [i 0 nl 0] (if (= nl 3) i (recur (inc i) (if (= 10 (aget b i)) (inc nl) nl))))
        [w h] (map parse-long (rest (re-seq #"\d+" (String. b 0 (int hdr)))))]
    {:w w :h h :off hdr :b b}))

(defn- diff
  "How far apart two captures of a window are: the mean difference per
  color channel (0 to 255) and the share of pixels that differ visibly."
  [a b]
  (let [{w :w h :h ba :b oa :off} (ppm a) {w2 :w h2 :h bb :b ob :off} (ppm b)]
    (if (or (not= w w2) (not= h h2))
      {:size [[w h] [w2 h2]]}
      (let [n (* w h)]
        (loop [i 0 sum 0 vis 0]
          (if (= i n)
            {:mean (/ (Math/round (* 100.0 (/ sum (* 3.0 n)))) 100.0) :visible-share (/ (Math/round (* 10000.0 (/ vis (double n)))) 100.0)}
            (let [o (* 3 i)
                  d (+ (Math/abs (- (bit-and 0xff (aget ba (+ oa o))) (bit-and 0xff (aget bb (+ ob o)))))
                       (Math/abs (- (bit-and 0xff (aget ba (+ oa o 1))) (bit-and 0xff (aget bb (+ ob o 1)))))
                       (Math/abs (- (bit-and 0xff (aget ba (+ oa o 2))) (bit-and 0xff (aget bb (+ ob o 2))))))]
              (recur (inc i) (+ sum d) (if (> d 96) (inc vis) vis)))))))))

(defn- capture-all!
  "Each pane window's capture, named after its tab, as PPM and PNG."
  [root tag]
  (into {} (for [{:keys [title rect]} (windows)
                 :let [label (second (re-find #"(?:^|\s)\d+ (\S+)" (str title)))
                       g (str (:x rect) "," (:y rect) " " (:width rect) "x" (:height rect))
                       f (str root "/" tag "-" label)]
                 :when label]
             (do (in-display "grim" "-t" "ppm" "-g" g (str f ".ppm"))
                 (in-display "grim" "-g" g (str f ".png"))
                 [label (str f ".ppm")]))))

(defn- demo-files!
  "What the tabs show: a fish script of colors and styles, a Clojure file
  for Emacs, and a jj repository with fixed authors and times."
  [root]
  (spit (str root "/demo.fish")
        (str "set_color normal; echo 'fish: colors and styles'\n"
             "for c in black red green yellow blue magenta cyan white brblack brred brgreen bryellow brblue brmagenta brcyan brwhite; set_color $c; printf '%s ' $c; end; set_color normal; echo\n"
             "printf '\\e[1mbold\\e[0m \\e[3mitalic\\e[0m \\e[4munderline\\e[0m \\e[4:3mcurly\\e[0m \\e[9mstrike\\e[0m \\e[2mfaint\\e[0m \\e[7minverse\\e[0m\\n'\n"
             "for i in (seq 16 51); printf '\\e[48;5;%sm  ' $i; end; printf '\\e[0m\\n'\n"
             "printf '╭──────────╮\\n│ box │ ██▀▄ │\\n╰──────────╯ ü€→ ✓\\n'\n"
             "ls -la --color=always " (str (fs/path (fs/home) ".guix-home" "profile")) " | head -6\n"))
  (spit (str root "/demo.clj")
        "(ns demo.core\n  \"A file for Emacs to color.\"\n  (:require [clojure.string :as str]))\n\n(defn greet\n  \"Say hello to NAME.\"\n  [name]\n  (str \"Hello, \" name \"!\")) ; a comment\n\n(def answer 42)\n")
  (let [repo (str root "/repo")
        env {"JJ_USER" "Test" "JJ_EMAIL" "test@example.com" "JJ_TIMESTAMP" "2026-11-26T12:00:00+01:00"
             "JJ_RANDOMNESS_SEED" "7" "HOME" root "JJ_CONFIG" (str root "/jj.toml")}]
    (spit (str root "/jj.toml") "[ui]\ncolor = \"always\"\npaginate = \"never\"\n")
    (fs/create-dirs repo)
    (p/sh {:dir repo :env env} "jj" "git" "init")
    (doseq [m ["first: a file" "second: more" "third: the last"]]
      (spit (str repo "/f.txt") (str m "\n") :append true)
      (p/sh {:dir repo :env env} "jj" "commit" "-m" m))
    repo))

(defn- start-hub!
  "The hub inside the display, on a D-Bus session of its own, which
  Ghostty's +new-window needs (as rexg.windows-verify starts it)."
  [root env session tag]
  (let [f (str root "/hub-" tag ".sh")]
    (spit f (str "#!/bin/sh\n" (str/join "\n" (for [[k x] env] (str "export " k "='" x "'")))
                 "\ncd '" here "' && exec '" (fs/which "bb") "' -Xmx32m windows " (when session (str "--session '" session "'")) " 2>>'" root "/hub-" tag ".err'\n"))
    (fs/set-posix-file-permissions f "rwxr-xr-x")
    (p/process {:out (str root "/hub-" tag ".out") :err (str root "/hub-" tag ".out")}
               "test-display" "--name" display "exec" "--" "dbus-run-session" "--" f)))

(defn- main-session [s]
  (some (fn [x] (when (= "main" (:label x)) x))
        (:sessions (json/parse-string (:out (ts/rex! s "api" "call" "session.list" "{}")) true))))

(defn run! [root]
  (let [bin (ts/stubs! (str root "/stubs"))
        s (ts/start! {:path-prepend bin})
        config (str root "/config.edn")
        _ (v/config! s config)
        repo (demo-files! root)
        emacs (str (fs/path (fs/home) ".guix-home" "profile" "bin" "emacs"))
        _ (spit config (pr-str (assoc (read-string (slurp config))
                                      :startup {:label "main" :cwd (:root s)
                                                :windows [{:label "fish" :command ["fish" "-C" (str "source " root "/demo.fish")]}
                                                          {:label "emacs" :command [emacs "-nw" "-Q" (str root "/demo.clj")]}
                                                          {:label "jj" :command ["fish" "-C" (str "cd " repo "; env JJ_CONFIG=" root "/jj.toml jj log")]}
                                                          {:label "pi" :command [(str (fs/path (fs/home) ".guix-home" "profile" "bin" "pi"))]}]})))
        ;; The person's Ghostty look, for both: Ghostty and rexg-panes read it.
        gdir (str (:root s) "/config/ghostty")
        _ (fs/create-dirs gdir)
        _ (fs/copy (str (fs/path (fs/home) ".config" "ghostty" "config")) (str gdir "/config") {:replace-existing true})
        _ (when (fs/exists? (fs/path (fs/home) ".config" "ghostty" "themes"))
            (fs/copy-tree (str (fs/path (fs/home) ".config" "ghostty" "themes")) (str gdir "/themes") {:replace-existing true}))
        _ (in-display "swaymsg" "output * scale 1.6")
        wd (str/trim (:out (in-display "sh" "-c" "printf %s \"$WAYLAND_DISPLAY\"")))
        wd (if (str/starts-with? wd "/") wd (str (System/getenv "XDG_RUNTIME_DIR") "/" wd))
        base (merge (v/client-env s root config)
                    {"WAYLAND_DISPLAY" wd "GHOSTTY_REX_WINDOWS_SOCKET" (str root "/hub.sock") "GHOSTTY_REX_WM" "sway"
                     "REXG_LOG" (str root "/hub.log") "COLORTERM" "truecolor"})
        session (atom nil)
        shots (atom {})]
    (try
      (doseq [[tag extra] [["ghostty" {"GHOSTTY_REX_PANES" "ghostty"}]
                           ["panes" {"GHOSTTY_REX_PANES" "own" "REXG_PANES_LOG" (str root "/panes.log")
                                     "REXG_PANES" (str (fs/path (fs/parent (v/render-bin)) "rexg-panes"))}]]]
        (let [hub (start-hub! root (merge base extra) @session tag)]
          (try
            (when-not @session
              (reset! session (:session_id (wait-for 20000 #(main-session s)))))
            (wait-for 60000 #(and (= 4 (count (windows))) (every? (fn [w] (re-find #"^\d+ " (str (:title w)))) (windows))))
            (println tag "windows:" (pr-str (map :title (windows))))
            ;; The programs draw and settle; pi may reach for the network.
            (Thread/sleep 9000)
            (swap! shots assoc tag (capture-all! root tag))
            (finally
              (p/destroy-tree hub)
              (in-display "pkill" "-f" (str "class=" class))
              (in-display "pkill" "-f" "rexg-render --relay")
              (in-display "pkill" "-f" "rexg-panes --open")
              (Thread/sleep 1500)))))
      (let [g (get @shots "ghostty") o (get @shots "panes")
            r (into (sorted-map) (for [k (keys g) :when (get o k)] [k (diff (get g k) (get o k))]))]
        (doseq [[k d] r] (println "COMPARE" k (pr-str d)))
        (spit (str root "/compare.edn") (pr-str r))
        r)
      (finally (try (ts/stop! s) (catch Exception _ nil))))))

(defn -main [& _]
  (let [root (str (fs/create-temp-dir {:prefix "ghostty-rex-panes-compare-"}))]
    (println "panes compare in" root)
    (let [r (try (run! root) (finally (p/sh "test-display" "--name" display "stop")))
          ;; The gate: all four panes captured in both, and under 1% of each
          ;; window's pixels visibly different.
          ok? (and (= 4 (count r)) (every? #(< (:visible-share %) 1.0) (vals r)))]
      (println "captures in" root)
      (println (if ok? "PASS" "FAIL") "panes: fish, Emacs, jj and pi look the same as in Ghostty -" (pr-str r))
      (when-not ok? (System/exit 1)))))
