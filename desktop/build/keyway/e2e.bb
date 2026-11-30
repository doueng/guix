;; keyway's remaps in a real application on the hidden test display (T200): each
;; physical chord goes through `keyway sim` with remap.edn, and what keyway would
;; emit is typed with wtype into a Chrome textarea, since the test display's
;; headless sway reads no evdev device. So this checks that remap.edn's chords do
;; what the person means in Chrome: Cmd+Backspace deletes to the line start,
;; Cmd+A and Cmd+C copy, Cmd+V pastes, Caps held is Ctrl. A tapped Shift (Shift+9)
;; is left to diff.bb: wtype's keymap has one keysym per key, so it types 9. The daemon's own path (evdev, uinput) needs root; see README.
;; Run: test-display -- bb desktop/build/keyway/e2e.bb   (make verify ONLY=keyway)
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[cheshire.core :as json]
         '[clojure.string :as str])

(when-not (System/getenv "TEST_DISPLAY")
  (println "run inside test-display: test-display -- bb desktop/build/keyway/e2e.bb")
  (System/exit 2))

(def here (str (fs/parent (fs/absolutize *file*))))
(def root (str (fs/parent (fs/parent (fs/parent here)))))
(def keyway (str here "/zig-out/bin/keyway"))
(def remap (str root "/desktop/configs/keybindings/remap.edn"))
(def tmp (str (fs/create-temp-dir {:prefix "keyway-e2e"})))
(def results (atom []))

(defn check! [name ok & [detail]]
  (swap! results conj (boolean ok))
  (println (if ok "PASS" "FAIL") name (if (and detail (not ok)) (pr-str detail) "")))

(defn wait-for [ms f]
  (loop [t 0]
    (or (try (f) (catch Exception _ nil))
        (when (< t ms) (Thread/sleep 100) (recur (+ t 100))))))

(def modifiers {"LCtrl" "ctrl" "RCtrl" "ctrl" "LShift" "shift" "RShift" "shift"
                "LAlt" "alt" "RAlt" "altgr" "LGui" "logo" "RGui" "logo"})
(def keysyms {"BSpace" "BackSpace" "Space" "space"})

(defn keysym [k] (or (keysyms k) (if (re-matches #"[A-Z]" k) (str/lower-case k) k)))

(defn emitted
  "What keyway emits for the physical EVENTS, as wtype arguments."
  [events]
  (let [{:keys [out err exit]} @(p/process [keyway "sim" "-c" remap] {:in events :out :string :err :string})]
    (when-not (zero? exit) (throw (ex-info err {})))
    (vec (mapcat (fn [line]
                   (if-let [[_ ms] (re-matches #"t:(\d+)ms" line)]
                     (when (>= (parse-long ms) 5) ["-s" ms])
                     (let [[_ dir k] (re-matches #"out:(.)(.*)" line)]
                       (if-let [m (modifiers k)]
                         [(if (= dir "↓") "-M" "-m") m]
                         [(if (= dir "↓") "-P" "-p") (keysym k)]))))
                 (str/split-lines out)))))

(defn press! [events]
  (let [args (emitted events)]
    (apply p/sh "wtype" "-s" "150" args)
    args))

(defn windows []
  (->> (json/parse-string (:out (p/sh "swaymsg" "-t" "get_tree")) true)
       (tree-seq map? #(concat (:nodes %) (:floating_nodes %)))
       (filter :app_id)))

(def page
  (str "data:text/html,"
       (str/replace (java.net.URLEncoder/encode
                     (str "<title>empty</title><textarea id=t autofocus></textarea><script>"
                          "t.oninput=()=>document.title='v:'+t.value;</script>")
                     "UTF-8")
                    "+" "%20")))

(defn chrome-argv [profile]
  ;; Flatpak binds --filesystem only for a path that exists; else Chrome makes the
  ;; profile in its private /tmp on the runtime tmpfs, past our cleanup (T259).
  (fs/create-dirs profile)
  (let [flags ["--ozone-platform=wayland" (str "--user-data-dir=" profile) "--no-first-run"
               "--no-default-browser-check" "--disable-sync" "--class=keyway.chrome" page]]
    (if-let [c (some fs/which (remove nil? [(System/getenv "CHROME") "chromium"]))]
      (into [(str c)] flags)
      (into ["flatpak" "run" "--no-documents-portal" "--socket=wayland" "--nosocket=x11"
             (str "--filesystem=" profile) "com.google.Chrome"] flags))))

(defn text []
  (some-> (some #(when (str/includes? (str (:app_id %)) "chrome") %) (windows)) :name
          (str/replace #" - Google Chrome$| - Chromium$" "")
          (as-> s (when (str/starts-with? s "v:") (subs s 2)))))

(defn text-is [t] (wait-for 3000 #(= t (text))))
(defn clipboard [] (:out (p/sh "wl-paste" "--no-newline")))

(def chrome (p/process (chrome-argv (str tmp "/profile")) {:out :discard :err (str tmp "/chrome.log")}))
(try
  (check! "Chrome opens on the test display"
          (wait-for 30000 #(some (fn [w] (str/includes? (str (:app_id w)) "chrome")) (windows))))
  (Thread/sleep 1500)
  (p/sh "wtype" "-s" "150" "hello world")
  (check! "typing reaches the textarea" (text-is "hello world") (text))

  (let [args (press! "d:lmet t:10 d:bspc t:100 u:bspc t:10 u:lmet t:100")]
    (check! "Cmd+Backspace deletes to the line start (Shift+Home, Backspace)" (text-is "") [(text) args]))

  (p/sh "wtype" "-s" "150" "q")
  (let [args (press! "d:caps t:10 d:a t:10 u:a t:10 u:caps t:100")]
    (p/sh "wtype" "-s" "150" "abc")
    (check! "Caps held is Ctrl: Caps+A selects all, then typing replaces it" (text-is "abc") [(text) args]))

  (press! "d:lmet t:10 d:a t:10 u:a t:10 u:lmet t:100")
  (let [args (press! "d:lmet t:10 d:c t:10 u:c t:10 u:lmet t:100")]
    (check! "Cmd+A then Cmd+C copies (Ctrl+A, Ctrl+Insert)" (wait-for 3000 #(= "abc" (clipboard))) [(clipboard) args]))

  (press! "d:right t:10 u:right t:100")
  (let [args (press! "d:rmet t:10 d:v t:10 u:v t:10 u:rmet t:100")]
    (check! "Right Cmd+V pastes (Shift+Insert)" (text-is "abcabc") [(text) args]))

  (let [args (press! "d:caps t:300 u:caps t:100")]
    (check! "Caps held alone past 200 ms sends only Ctrl" (= ["-M" "ctrl" "-m" "ctrl"] (vec (remove #(re-matches #"-s|\d+" %) args))) args))
  (finally
    (p/destroy-tree chrome)
    (fs/delete-tree tmp)))

(println (count (filter true? @results)) "of" (count @results) "passed")
(System/exit (if (every? true? @results) 0 1))
