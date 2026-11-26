(ns riverwm.check
  "The river session's pass/fail checks, nested: river runs as a
  window in the hidden test display, under its own D-Bus session, with riverwm,
  Dusk, terminals, terminal Emacs, a Rex client on a throwaway server and a
  Chrome with a throwaway profile. Nothing reaches your screen or your Rex.

    test-display --name riverwm --size 1600x1000 -- bb check [OUT-DIR]

  Writes OUT-DIR/checks.edn, one map per check, and screenshots. The Asahi
  panel, the touchpad and frame pacing need the real login; they are listed
  as :needs-login."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [rexg.verify :as rv]
            [rexmux.testserver :as ts]))

(def here (str (fs/parent (fs/parent (fs/parent (fs/absolutize *file*))))))
(def checkout (str (fs/canonicalize (fs/path here ".." ".." ".."))))
(def results (atom []))

(defn check! [id pass? detail]
  (swap! results conj {:check id :pass? (boolean pass?) :detail detail})
  (println (if pass? "PASS" "FAIL") id (pr-str detail))
  pass?)

(defn wait-for [ms f]
  (loop [t 0]
    (or (try (f) (catch Exception _ nil))
        (when (< t ms) (Thread/sleep 100) (recur (+ t 100))))))

(defn rd [f] (try (String. (java.nio.file.Files/readAllBytes (fs/path f))) (catch Exception _ nil)))

(defn ticks [pid]
  (when-let [s (rd (str "/proc/" pid "/stat"))]
    (let [f (str/split (subs s (+ 2 (str/last-index-of s ")"))) #" ")]
      (+ (parse-long (nth f 11)) (parse-long (nth f 12))))))

(defn pss-mb [pid]
  (some-> (re-find #"(?m)^Pss:\s+(\d+)" (str (rd (str "/proc/" pid "/smaps_rollup")))) second parse-long (/ 1024.0)))

(defn pid-of [& args] (some-> (:out (apply p/sh "pgrep" "-n" args)) str/trim not-empty parse-long))

(defn percentile [xs q]
  (let [s (vec (sort xs))] (when (seq s) (s (min (dec (count s)) (int (* q (count s))))))))

;; ---- the session ----

(defn river-bin
  "RIVER, else river on PATH (the system profile has it), else Guix's."
  []
  (or (System/getenv "RIVER") (some-> (fs/which "river") str)
      (let [{:keys [exit out err]} (p/sh "guix" "build" "river")]
        (when-not (zero? exit) (throw (ex-info (str "guix build river failed: " err) {})))
        (str (last (str/split-lines (str/trim out))) "/bin/river"))))

(defn start-session! [out]
  (let [river (river-bin)
        env-file (str out "/session.env")
        init (str out "/init.sh")
        ;; The shipped bindings, except that nothing may start or drive your real Rex.
        config (str out "/wm.edn")]
    (spit config (pr-str (assoc (edn/read-string (slurp (str checkout "/desktop/configs/river/wm.edn")))
                                :mux {:app-id "dev.engstrand.Rex" :select "true %d" :start "true"})))
    (spit init (str "#!/bin/sh\n"
                    "env > " env-file ".tmp && mv " env-file ".tmp " env-file "\n"
                    "cd " here " && exec bb -Xmx32m wm 2>" out "/riverwm.err\n"))
    (fs/set-posix-file-permissions init "rwxr-xr-x")
    (let [proc (p/process {:out (str out "/river.log") :err (str out "/river.log")
                           :extra-env {"WLR_BACKENDS" "wayland" "RIVER" river
                                       "RIVERWM_CONFIG" config
                                       "RIVERWM_STATE_DIR" out "RIVERWM_NO_KANATA" "1"}}
                          "dbus-run-session" "--" river "-no-xwayland" "-c" init)]
      (wait-for 15000 #(fs/exists? env-file))
      (let [env (into {} (for [l (str/split-lines (slurp env-file)) :let [[k v] (str/split l #"=" 2)] :when v] [k v]))]
        {:proc proc :out out
         :env (select-keys env ["WAYLAND_DISPLAY" "DBUS_SESSION_BUS_ADDRESS" "XDG_RUNTIME_DIR" "PATH" "HOME"])}))))

(defn in-session [{:keys [env]} opts & argv]
  (apply p/process (merge {:extra-env env :out :string :err :string} opts) argv))

(defn run-in [s & argv] @(apply in-session s {} argv))

(defn wm-state [s] (some-> (rd (str (:out s) "/riverwm-state.edn")) edn/read-string))

(defn keys!
  "wtype ARGS into the session. A new wtype's first key can be lost while the
  focused surface takes its keymap, so a bare Shift goes first."
  [s & args]
  (apply run-in s "wtype" "-k" "Shift_L" "-s" "150" args)
  (Thread/sleep 300))

(defn shot! [s name]
  (let [f (str (:out s) "/" name ".png")]
    (run-in s "grim" f)
    f))

(defn terminal! [s & cmd]
  (apply in-session s {:out :discard :err :discard}
         "ghostty" "--config-default-files=false" "--gtk-single-instance=false" "--window-decoration=false"
         (when (seq cmd) (cons "-e" cmd))))

(defn windows-with [s app] (filter #(= app (:app-id %)) (:windows (wm-state s))))

;; ---- checks ----

(defn tiling-and-keys! [s]
  (terminal! s) (terminal! s)
  (let [st (wait-for 15000 #(let [st (wm-state s)] (when (= 2 (count (filter :visible? (:windows st)))) st)))]
    (check! :tiling (= 2 (count (filter :visible? (:windows st))))
            (mapv #(select-keys % [:app-id :ws :proposed]) (:windows st))))
  (shot! s "tiling")
  (keys! s "-M" "logo" "u" "-m" "logo")
  (check! :keys-workspace (wait-for 3000 #(= 2 (:ws (wm-state s)))) {:ws (:ws (wm-state s))})
  (keys! s "-M" "logo" "1" "-m" "logo")
  (check! :keys-back (= 1 (:ws (wm-state s))) {:ws (:ws (wm-state s))}))

(defn cost! [s]
  (terminal! s "sh" "-c" "while :; do date +%s.%N; sleep 0.016; done")
  (Thread/sleep 4000)
  (let [river (pid-of "-f" "bin/river -no-xwayland")
        wm (pid-of "-x" "riverwm")
        a [(ticks river) (ticks wm)] t0 (System/nanoTime)]
    (Thread/sleep 10000)
    (let [b [(ticks river) (ticks wm)] dt (/ (- (System/nanoTime) t0) 1e9)
          pct (fn [i] (/ (Math/round (* 10.0 (/ (- (b i) (a i)) dt))) 10.0))
          r {:river-cpu-pct (pct 0) :riverwm-cpu-pct (pct 1) :river-pss-mb (pss-mb river) :riverwm-pss-mb (pss-mb wm)}]
      (check! :cpu (and (< (:river-cpu-pct r) 6.0) (< (:riverwm-cpu-pct r) 1.0)) r)
      (check! :memory (< (+ (:river-pss-mb r) (:riverwm-pss-mb r)) 120) r))))

(defn latency! [s]
  (let [stats (edn/read-string (or (rd (str (:out s) "/riverwm-stats.edn")) "{}"))
        ;; The first manage creates every key binding once, at login.
        all (concat (rest (:manage stats)) (:render stats))
        r {:first-manage-ms (first (:manage stats)) :answers (count all) :p50-ms (percentile all 0.5) :p99-ms (percentile all 0.99) :max-ms (apply max 0 all)}]
    (check! :wm-latency (and (seq all) (< (:p99-ms r) 2.0)) r)))

(defn screenshot! [s]
  (let [f (shot! s "screenshot")]
    (check! :screenshot (and (fs/exists? f) (> (fs/size f) 20000)) {:bytes (when (fs/exists? f) (fs/size f))})))

(defn clipboard! [s]
  (let [text (str "riverwm clipboard " (System/currentTimeMillis))]
    (in-session s {:out :discard :err :discard} "wl-copy" text)
    (Thread/sleep 500)
    (let [got (str/trim (str (:out (run-in s "wl-paste" "-n"))))]
      (check! :clipboard (= text got) {:pasted got}))))

(defn dusk! [s]
  (in-session s {:out (str (:out s) "/dusk.log") :err (str (:out s) "/dusk.log")} (str (fs/home) "/.local/bin/dusk"))
  (let [sock (str (get-in s [:env "XDG_RUNTIME_DIR"]) "/dusk-" (get-in s [:env "WAYLAND_DISPLAY"]) ".sock")
        up (wait-for 15000 #(fs/exists? sock))]
    (check! :dusk-starts up {:socket sock})
    (Thread/sleep 1500)
    (run-in s "notify-send" "-a" "riverwm" "Notification in river" "Dusk drew this in the river session")
    (Thread/sleep 1500)
    {:notification-shot (shot! s "notification")}))

(defn launcher! [s]
  (keys! s "-M" "logo" "-k" "space" "-m" "logo")
  (Thread/sleep 3000)
  (let [f (shot! s "launcher")]
    (keys! s "-k" "Escape")
    {:launcher-shot f}))

(defn emacs! [s]
  (keys! s "-M" "logo" "-k" "3" "-m" "logo")
  (terminal! s "emacs" "-nw" "-Q" "--eval" "(progn (switch-to-buffer \"river\") (insert \"EMACS IN RIVER\"))")
  (Thread/sleep 4000)
  {:emacs-shot (shot! s "emacs")})

(defn rex! [s]
  (keys! s "-M" "logo" "-k" "4" "-m" "logo")
  (let [bin (or (System/getenv "REXMUX_REX") (some-> (fs/which "rex") str))
        ;; A loaded machine can miss the server's 10 s start window once.
        srv (try (ts/start! {:bin bin}) (catch Exception _ (ts/start! {:bin bin})))
        root (:root srv)
        config (str root "/ghostty-rex.edn")]
    (rv/config! srv config)
    (let [env (merge (ts/env srv)
                     {"REXG_CONFIG" config "REXMUX_CONFIG" config
                      "WAYLAND_DISPLAY" (str (get-in s [:env "XDG_RUNTIME_DIR"]) "/" (get-in s [:env "WAYLAND_DISPLAY"]))
                      "DBUS_SESSION_BUS_ADDRESS" (get-in s [:env "DBUS_SESSION_BUS_ADDRESS"])
                      "REXG_CLIPBOARD_FILE" (str root "/clipboard") "REXG_OPEN_FILE" (str root "/opened")})
          proc (p/process {:extra-env env :out (str root "/ghostty.log") :err (str root "/ghostty.log")}
                          (str checkout "/desktop/bin/ghostty-rex"))
          win (wait-for 20000 #(seq (windows-with s "dev.engstrand.Rex")))]
      (Thread/sleep 5000)
      (keys! s "-d" "30" "echo rex-pane-in-river" "-k" "Return")
      (Thread/sleep 2000)
      (let [f (shot! s "rex")]
        (check! :rex-window (boolean win) {:windows (count win)})
        (p/destroy-tree proc)
        (ts/stop! srv)
        {:rex-shot f}))))

(defn chrome! [s]
  (let [profile (str (fs/create-temp-dir {:prefix "riverwm-chrome"}))
        ;; Flatpak needs the portal, which only the live session bus has; the window
        ;; still goes to river, through WAYLAND_DISPLAY.
        proc (in-session s {:out (str (:out s) "/chrome.log") :err (str (:out s) "/chrome.log")
                            :extra-env (assoc (:env s) "DBUS_SESSION_BUS_ADDRESS" (System/getenv "DBUS_SESSION_BUS_ADDRESS"))}
                         "flatpak" "run" "--no-documents-portal" "--socket=wayland" "--nosocket=x11" (str "--filesystem=" profile)
                         "com.google.Chrome" "--ozone-platform=wayland" (str "--user-data-dir=" profile) "--no-first-run"
                         "--no-default-browser-check" "data:text/html,<h1 style='font-size:80px'>Chrome in river</h1>")
        win (wait-for 90000 #(seq (windows-with s "google-chrome")))]
    (check! :chrome-window (boolean win) {:ws (:ws (first win))})
    (keys! s "-M" "logo" "u" "-m" "logo")
    (Thread/sleep 2000)
    (let [f (shot! s "chrome")]
      (p/destroy-tree proc)
      (p/sh "pkill" "-f" (str "user-data-dir=" profile))
      {:chrome-shot f})))

(defn -main [& [out]]
  (let [out (str (or out (fs/create-temp-dir {:prefix "riverwm-check"})))
        _ (fs/delete-tree out)
        _ (fs/create-dirs out)
        s (start-session! out)
        shots (atom {})]
    (try
      (check! :wm-connects (wait-for 10000 #(wm-state s)) {:log (some-> (rd (str out "/riverwm.err")) str/trim not-empty)})
      (tiling-and-keys! s)
      (cost! s)
      (screenshot! s)
      (clipboard! s)
      (swap! shots merge (dusk! s))
      (swap! shots merge (launcher! s))
      (swap! shots merge (emacs! s))
      (swap! shots merge (try (rex! s) (catch Exception e (check! :rex-window false (ex-message e)) {})))
      (swap! shots merge (try (chrome! s) (catch Exception e (check! :chrome-window false (ex-message e)) {})))
      (latency! s)
      (finally
        (p/destroy-tree (:proc s))
        (p/sh "pkill" "-f" (str "RIVERWM_STATE_DIR=" out))))
    (doseq [id [:asahi-panel :touchpad :frame-pacing :daily-use]]
      (swap! results conj {:check id :pass? nil :detail :needs-login}))
    (spit (str out "/checks.edn") (pr-str {:results @results :shots @shots}))
    (println "results in" out)))
