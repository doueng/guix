(ns select-e2e
  "Selecting Kaj text with the pointer. Run inside `segel --headless-eval`
  (check.sh): a real headless segel and an isolated Kaj daemon on it, three
  known lines on the screen. Drag across row 1, double-click a word on row 1,
  triple-click row 2, each through segel's pointer (inject-pointer!/inject-button!),
  and click-drag row 1 on the touchpad (inject-evdev!);
  then Kaj copies the selection (Ctrl+Insert) and wl-paste reads it back.
  Prints SELECT-E2E OK, or FAILED with what each gesture selected."
  (:require [babashka.process :as p] [babashka.fs :as fs] [cheshire.core :as json]
            [clojure.string :as str] [segel.core :as core] [segel.main :as vm]))

(defn pump-until! [pred ms]
  (let [deadline (+ (System/currentTimeMillis) ms)]
    (loop [] (doseq [ev (core/step! 5)] (vm/handle-event! ev))
      (or (pred) (if (< (System/currentTimeMillis) deadline) (recur) false)))))
(defn pump! [ms] (pump-until! (constantly false) ms))

(def rt (str (fs/create-temp-dir {:prefix "select-e2e-"})))
(def home (str rt "/home"))
(fs/create-dirs home)
(def kaj-bin (or (System/getenv "KAJ_BIN") "kaj"))
(def env {"WAYLAND_DISPLAY" (core/socket-name) "SEGEL_SOCKET" (core/ipc-path) "HOME" home
          "KAJ_SOCKET" (str (System/getenv "XDG_RUNTIME_DIR") "/kaj/kaj.sock")
          "KAJ_SHELL" "/bin/sh" "SHELL" "/bin/sh" "PS1" "$ "
          "XDG_CONFIG_HOME" (str home "/.config") "XDG_STATE_HOME" (str home "/.state")})

(defn run-cmd [argv]
  (let [pr (p/process argv {:extra-env env :out :string :err :string})]
    (pump-until! #(not (.isAlive (:proc pr))) 5000)
    (when (.isAlive (:proc pr)) (p/destroy pr))
    (let [r @pr] (str (:out r) (:err r)))))
(defn ctl [& args] (str/trim (run-cmd (into [kaj-bin "ctl"] args))))
(defn status [] (try (json/parse-string (ctl "status") true) (catch Exception _ nil)))
(defn paste [] (run-cmd ["wl-paste" "--no-newline"]))
(defn say [& xs] (apply println "  " xs) (flush))

;; The M1's Apple SPI trackpad, fed as segel's scroll_cursor_e2e.clj feeds it.
(def EV_SYN 0) (def EV_KEY 1) (def EV_ABS 3)
(def BTN_LEFT 0x110) (def BTN_TOUCH 0x14a) (def BTN_TOOL_FINGER 0x145)
(defn finger
  "One touchpad frame at T ms: one finger at (X, Y) pad units, or lifted when X is nil;
  CLICK 1/0 presses or releases the pad's physical button in the same frame."
  [t x y & [click]]
  (-> (if x
        [[t EV_ABS 0x2f 0] [t EV_ABS 0x39 7] [t EV_ABS 0x35 x] [t EV_ABS 0x36 y]
         [t EV_ABS 0x30 900] [t EV_ABS 0x31 800] [t EV_KEY BTN_TOUCH 1] [t EV_KEY BTN_TOOL_FINGER 1]]
        [[t EV_ABS 0x2f 0] [t EV_ABS 0x39 -1] [t EV_KEY BTN_TOUCH 0] [t EV_KEY BTN_TOOL_FINGER 0]])
      (cond-> click (conj [t EV_KEY BTN_LEFT click]))
      (conj [t EV_SYN 0 0])))
(defn pad! [frames]
  (doseq [f frames]
    (when (nil? (core/inject-evdev! :touchpad f)) (throw (ex-info "inject-evdev! needs a headless segel" {})))
    (pump! 8)))

(def lines ["first-line-here" "hello wonderful-world" "third line of text"])
(def kaj (p/process [kaj-bin "server"] {:extra-env env :out (str rt "/kaj.out") :err (str rt "/kaj.err")}))
(try
  (assert (pump-until! #(seq (:tabs (status))) 8000) "kaj starts")
  (let [{:keys [id]} (first (:tabs (status)))
        b64 #(.encodeToString (java.util.Base64/getEncoder) (.getBytes ^String %))]
    (ctl "input" (str id) (b64 (str "clear; printf '" (str/join "\\n" lines) "\\n'\r")))
    (assert (pump-until! #(str/includes? (ctl "read" (str id)) (last lines)) 5000) "the lines show")
    (pump! 300)
    (let [{:keys [x y w h]} (first (core/scene-windows))
          ;; Kaj sizes its grid to the slot after it maps: ask once the lines show.
          {:keys [cols rows]} (first (:tabs (status)))
          ;; Cell (col, row) as logical px: the slot holds cols x rows cells (and a little padding).
          cw (/ (double w) cols) ch (/ (double h) rows)
          at (fn [col row] (core/inject-pointer! (+ x (* (+ col 0.5) cw)) (+ y (* (+ row 0.5) ch))))
          btn (fn [down?] (core/inject-button! 0x110 down?) (pump! 20))
          copied (fn [] (let [pr (p/process ["wl-copy" "NOTHING"] {:extra-env env :out (str rt "/wl-copy.out") :err (str rt "/wl-copy.out")})]
                     ;; wl-copy forks a server that keeps the selection: wait for the parent only.
                         (pump-until! #(not (.isAlive (:proc pr))) 3000))
                   (pump! 100)
                   (core/inject-key! 2 110 true) (core/inject-key! 2 110 false) (pump! 500) (paste))
          drag (do (at 0 1) (pump! 50) (btn true)
                   (doseq [c (range 1 (+ 4 (count (nth lines 1))))] (at c 1) (pump! 10))
                   (btn false) (copied))
          _ (pump! 700)
          word (do (at 9 1) (pump! 50) (btn true) (btn false) (btn true) (btn false) (copied))
          _ (pump! 700)
          line (do (at 3 2) (pump! 50) (dotimes [_ 3] (btn true) (btn false)) (copied))
          _ (pump! 700)
          ;; The pad pressed down under row 1's first cell and dragged right: what the person does.
          pad (do (at 0 1) (pump! 50)
                  (pad! (concat [(finger 1000 -2000 -2000) (finger 1016 -2000 -2000 1)]
                                (for [i (range 1 30)] (finger (+ 1016 (* i 12)) (+ -2000 (* i 60)) -2000))
                                [(finger 1400 -260 -2000 0) (finger 1416 nil nil)]))
                  (pump! 200) (copied))
          got {:drag drag :word word :line line :pad pad}
          want {:drag (nth lines 1) :word "wonderful-world" :line (nth lines 2)
                ;; Pad acceleration sets where the drag ends: it must start at row 1's first cell and cross the space.
                :pad (if (and (> (count pad) (count "hello ")) (str/starts-with? (nth lines 1) pad)) pad "hello w…")}]
      (say "cell" (format "%.1fx%.1f" cw ch) "slot" [x y w h] "grid" [cols rows])
      (doseq [k [:drag :word :line :pad]] (say k "selected" (pr-str (get got k)) "want" (pr-str (get want k))))
      (println (if (= got want) "SELECT-E2E OK"
                 (str "SELECT-E2E FAILED: " (str/join ", " (for [k [:drag :word :line :pad] :when (not= (get got k) (get want k))] (name k))) " selected the wrong text")))))
  (catch Throwable e (println "SELECT-E2E FAILED:" (ex-message e)) (println (slurp (str rt "/kaj.err"))))
  (finally (p/destroy-tree kaj)
           (pump-until! #(not (.isAlive (:proc kaj))) 5000)
           (fs/delete-tree rt)))