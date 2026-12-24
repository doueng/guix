(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[cheshire.core :as json]
         '[clojure.string :as str])

(when-not (System/getenv "TEST_DISPLAY")
  (println "run inside test-display: make verify ONLY=clipboard-e2e")
  (System/exit 2))

(def root (str (fs/parent (fs/parent (fs/parent (fs/parent (fs/absolutize *file*)))))))
(def tmp (str (fs/create-temp-dir {:prefix "clipboard-e2e"})))
(def results (atom []))
(def procs (atom []))

(defn check! [name ok & [detail]]
  (swap! results conj (boolean ok))
  (println (if ok "PASS" "FAIL") name (if (and detail (not ok)) (pr-str detail) "")))

(defn wait-for [ms f]
  (loop [t 0]
    (or (try (f) (catch Exception _ nil))
        (when (< t ms) (Thread/sleep 100) (recur (+ t 100))))))

(defn spawn! [& cmd]
  (let [pr (p/process (vec cmd) {:out :discard :err (str tmp "/" (fs/file-name (first cmd)) ".log")})]
    (swap! procs conj pr)
    pr))

(defn windows []
  (->> (json/parse-string (:out (p/sh "swaymsg" "-t" "get_tree")) true)
       (tree-seq map? #(concat (:nodes %) (:floating_nodes %)))
       (filter :app_id)))

(defn window [app] (some #(when (= app (:app_id %)) %) (windows)))
(defn focus! [app] (p/sh "swaymsg" (str "[app_id=\"" app "\"] focus")))
;; The pause lets wtype's fresh virtual keyboard load its keymap before the first key.
(defn keys! [& args] (apply p/sh "wtype" "-s" "150" args))
(def cmd-c ["-M" "ctrl" "-k" "Insert" "-m" "ctrl"])
(def cmd-v ["-M" "shift" "-k" "Insert" "-m" "shift"])
(def cmd-x ["-M" "shift" "-k" "Delete" "-m" "shift"])
(def caps-c ["-M" "ctrl" "c" "-m" "ctrl"])

(defn clipboard [] (:out (p/sh "wl-paste" "--no-newline")))
(defn wl-copy! [text] @(p/process ["wl-copy" "--type" "text/plain"] {:in text :out :discard :err :discard}))
(defn token [what] (str what "-" (System/nanoTime)))
(defn clipboard-is [t] (wait-for 3000 #(= t (clipboard))))

(defn switch-to! [app] (focus! "clip.other") (Thread/sleep 150) (focus! app))

(def page
  (str "data:text/html,"
       (str/replace (java.net.URLEncoder/encode
                     (str "<title>empty</title><textarea id=t autofocus></textarea><script>"
                          "t.oninput=()=>document.title='v:'+t.value;"
                          "window.set=s=>{t.value=s;document.title='v:'+s}</script>")
                     "UTF-8")
                    "+" "%20")))

(defn chrome-argv [profile]
  ;; Flatpak binds --filesystem only for a path that exists; else Chrome makes the
  ;; profile in its private /tmp on the runtime tmpfs, past our cleanup.
  (fs/create-dirs profile)
  (let [flags ["--ozone-platform=wayland" (str "--user-data-dir=" profile) "--no-first-run"
               "--no-default-browser-check" "--disable-sync" "--class=clip.chrome" page]]
    (if-let [c (some fs/which (remove nil? [(System/getenv "CHROME") "chromium"]))]
      (into [(str c)] flags)
      (into ["flatpak" "run" "--no-documents-portal" "--socket=wayland" "--nosocket=x11"
             (str "--filesystem=" profile) "com.google.Chrome"] flags))))

(defn chrome-text [] (some-> (some #(when (str/includes? (str (:app_id %)) "chrome") %) (windows)) :name
                             (str/replace #" - Google Chrome$| - Chromium$" "")
                             (as-> s (when (str/starts-with? s "v:") (subs s 2)))))
(defn chrome-app [] (some #(when (str/includes? (str (:app_id %)) "chrome") (:app_id %)) (windows)))

;; The chords roder sends for Cmd+C and Cmd+V. foot's own primary-paste holds Shift+Insert and
;; it refuses a second binding of the same chord.
(defn foot! [class & cmd]
  (apply spawn! (concat ["foot" "--config=/dev/null" (str "--app-id=" class)
                         "--override=key-bindings.primary-paste=none"
                         "--override=key-bindings.clipboard-copy=Control+Insert"
                         "--override=key-bindings.clipboard-paste=Shift+Insert" "--"] cmd)))

;; foot's search leaves its match selected. The headless seat has no pointer to drag with, and foot
;; has no select-all key.
(defn select-in-foot [text]
  ["-M" "ctrl" "-M" "shift" "r" "-m" "shift" "-m" "ctrl" text "-k" "Return"])

(def interrupted (str tmp "/interrupted"))

(try
  (let [profile (str tmp "/chrome")]
    (fs/create-dirs profile)
    (foot! "clip.other" "sh" "-c" "echo FOOT-SELECTION; sleep 600")
    (apply spawn! (chrome-argv profile))
    (foot! "clip.sigint" "sh" "-c" (str "trap 'echo INT > " interrupted "; exit' INT; while :; do sleep 0.1; done"))
    (check! "windows opened (Chrome and two foot)"
            (wait-for 60000 #(every? (set (map :app_id (windows))) ["clip.chrome" "clip.other" "clip.sigint"]))
            (map :app_id (windows)))
    (Thread/sleep 1500))

  (let [chrome (chrome-app) t (token "chrome")]
    (switch-to! chrome)
    (keys! t)
    (check! "Chrome takes typing" (wait-for 3000 #(= t (chrome-text))) (chrome-text))
    (switch-to! chrome)
    (apply keys! (concat ["-M" "ctrl" "a" "-m" "ctrl"] cmd-c))
    (check! "Cmd+C in Chrome copies, right after a focus switch" (clipboard-is t) (clipboard)))

  (let [t (token "wl")]
    (wl-copy! t)
    (switch-to! (chrome-app))
    (apply keys! (concat ["-M" "ctrl" "a" "-m" "ctrl"] cmd-v))
    (check! "Cmd+V in Chrome pastes the clipboard" (wait-for 3000 #(= t (chrome-text))) (chrome-text)))

  (let [t (token "cut")]
    (switch-to! (chrome-app))
    (apply keys! (concat ["-M" "ctrl" "a" "-m" "ctrl" t "-M" "ctrl" "a" "-m" "ctrl"] cmd-x))
    (check! "Cmd+X in Chrome cuts" (and (clipboard-is t) (wait-for 3000 #(= "" (chrome-text)))) [(clipboard) (chrome-text)]))

  (switch-to! (chrome-app))
  (focus! "clip.other")
  (apply keys! (concat (select-in-foot "FOOT-SELECTION") cmd-c))
  (check! "Cmd+C in foot copies foot's own selection" (clipboard-is "FOOT-SELECTION") (clipboard))

  (switch-to! "clip.sigint")
  (apply keys! caps-c)
  (check! "Ctrl+C in a terminal still interrupts the program" (wait-for 3000 #(fs/exists? interrupted)))
  (finally
    (run! #(p/destroy-tree %) @procs)
    (fs/delete-tree tmp {:force true})))

(let [rs @results]
  (println (count (filter true? rs)) "of" (count rs) "passed")
  (shutdown-agents)
  (System/exit (if (every? true? rs) 0 1)))
