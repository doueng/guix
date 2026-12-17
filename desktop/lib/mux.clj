(ns mux
  (:require [babashka.process :as p]
            [clojure.edn :as edn]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def window-class "dev.engstrand.Rex")
(def pane-class "dev.engstrand.RexPane")
(def kaj-pane-class "dev.engstrand.KajPane")
(def rex-client "brygga")

(defn mux-backend
  "Active multiplexer backend toggle (:rex default during migration, :kaj opt-in
  via MUX_BACKEND=kaj or ~/.config/kaj/config.edn {:mux-backend :kaj})."
  []
  (or (some-> (System/getenv "MUX_BACKEND") str/trim not-empty keyword)
      (try
        (let [cfg (str (System/getProperty "user.home") "/.config/kaj/config.edn")]
          (when (.exists (java.io.File. cfg))
            (:mux-backend (edn/read-string (slurp cfg)))))
        (catch Exception _ nil))
      :rex))

(defn kaj-ctl!
  "Invoke `kaj ctl <cmd>` and parse its JSON response."
  [& args]
  (let [{:keys [exit out err]} @(p/process (into ["kaj" "ctl"] args) {:out :string :err :string})]
    (when-not (zero? exit)
      (throw (ex-info (str "kaj ctl: " (str/trim (str err))) {:args args :exit exit})))
    (json/parse-string out true)))

(defn kaj-status
  "Query running `kaj` daemon status (returns nil if not running)."
  []
  (try
    (let [{:keys [exit out]} @(p/process ["kaj" "status"] {:out :string :err :string})
          parsed (when (zero? exit) (json/parse-string out true))]
      (when (:ok parsed) parsed))
    (catch Exception _ nil)))

(defn kaj-windows
  "Read `$XDG_RUNTIME_DIR/kaj/windows.edn` published by the running `kaj` daemon."
  []
  (let [rdir (or (System/getenv "XDG_RUNTIME_DIR") (System/getProperty "java.io.tmpdir"))
        path (str rdir "/kaj/windows.edn")]
    (try (edn/read-string (slurp path)) (catch Exception _ nil))))

(defn ensure-kaj-server!
  "Ensure `kaj server` is running for the current Wayland session; wait up to 2s for kaj.sock."
  []
  (or (kaj-status)
      (do
        (p/process ["kaj" "server"]
                   {:in nil :out :discard :err :discard
                    :extra-env {"KAJ_FOCUS" "1"}})
        (loop [i 0]
          (if-let [st (kaj-status)]
            st
            (when (< i 40)
              (Thread/sleep 50)
              (recur (inc i))))))))

(defn hub-windows []
  (let [sock (or (not-empty (System/getenv "BRYGGA_WINDOWS_SOCKET"))
                 (str (or (System/getenv "XDG_RUNTIME_DIR") (System/getProperty "java.io.tmpdir"))
                      "/brygga-windows-" (str/replace (or (System/getenv "WAYLAND_DISPLAY") "wayland-0") "/" "_") ".sock"))]
    (try (edn/read-string (slurp (str/replace sock #"\.sock$" ".edn"))) (catch Exception _ nil))))

(defn rex-block
  ([] (rex-block (System/getenv)))
  ([env]
   (when (= "rex" (get env "TERM_PROGRAM"))
     (not-empty (get env "REX_BLOCK")))))

;; Rex >= 0.1.0-preview.25 only sets REX_BLOCK in panes, not REX_SESSION.
(def rex-session
  (memoize
   (fn []
     (or (not-empty (System/getenv "REX_SESSION"))
         (when-let [block (rex-block)]
           (let [{:keys [exit out]} @(p/process ["rex" "--autostart=false" "block" "inspect" block "--json"]
                                                {:out :string :err :string})]
             (when (zero? exit) (not-empty (:session_id (json/parse-string out true))))))))))

(defn rex-call! [method params]
  (let [argv (cond-> ["rex" "api" "call"]
               (rex-session) (into ["-s" (rex-session)])
               true (into [method (json/generate-string params)]))
        {:keys [exit out err]} @(p/process argv {:out :string :err :string})]
    (when-not (zero? exit)
      (throw (ex-info (str "rex " method ": " (str/trim (str err))) {:method method :exit exit})))
    (json/parse-string out true)))

(defn rex-view [] (rex-call! "session.view" {}))

(defn active-window [view]
  (let [ws (:windows view)]
    (or (some #(when (= (:active_window_id view) (:window_id %)) %) ws) (first ws))))

(defn rex-foreground [block]
  (get-in (rex-call! "block.method" {:block_id block :method "process"}) [:foreground :name]))

(defn program-names [fg]
  (let [argv0 (some-> (:argv0 fg) (str/replace #".*/" "") (str/replace #"^-" "") not-empty)]
    (vec (distinct (remove nil? [(:name fg) argv0])))))

(defn rex-foreground-names [block]
  (program-names (:foreground (rex-call! "block.method" {:block_id block :method "process"}))))

(defn rex-focus! [direction]
  (let [view (rex-view)]
    (if (:zoomed_block_id (active-window view))
      false
      (let [after (rex-call! "session.focus_direction" {:direction direction})]
        (> (long (:revision after 0)) (long (:revision view 0)))))))

(defn rex-send-key! [block chord]
  (let [argv (cond-> ["rex" "send-key" "-b" block] (rex-session) (into ["-s" (rex-session)]) true (conj chord))
        {:keys [exit err]} @(p/process argv {:out :string :err :string})]
    (when-not (zero? exit)
      (throw (ex-info (str "rex send-key: " (str/trim (str err))) {:block block :chord chord})))))
