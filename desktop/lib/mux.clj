(ns mux
  "The terminal multiplexer, Ghostty with the brygga client on a Rex
  server (T207, T236), and how a program finds the Rex pane it runs in."
  (:require [babashka.process :as p]
            [clojure.edn :as edn]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def window-class "The window class of the brygga window." "dev.engstrand.Rex")

(def pane-class "The class of brygga's pane windows: pop-outs, and every pane in windows mode (T225)." "dev.engstrand.RexPane")

(def rex-client "The client label brygga connects with, for rex -C LABEL do." "brygga")

(defn hub-windows
  "What the windows mode's hub publishes beside its socket
  (brygga.windows/windows-file): {:session id :wins {block window} :focus
  window}, :focus the window of Rex's focused pane; nil without a hub."
  []
  (let [sock (or (not-empty (System/getenv "BRYGGA_WINDOWS_SOCKET"))
                 (str (or (System/getenv "XDG_RUNTIME_DIR") (System/getProperty "java.io.tmpdir"))
                      "/brygga-windows-" (str/replace (or (System/getenv "WAYLAND_DISPLAY") "wayland-0") "/" "_") ".sock"))]
    (try (edn/read-string (slurp (str/replace sock #"\.sock$" ".edn"))) (catch Exception _ nil))))

(defn rex-block
  "The Rex block the caller runs in: REX_BLOCK, when TERM_PROGRAM says Rex is
  the innermost terminal (a terminal nested inside Rex sets its own).
  ENV, a map of environment variables, defaults to the process's."
  ([] (rex-block (System/getenv)))
  ([env]
   (when (= "rex" (get env "TERM_PROGRAM"))
     (not-empty (get env "REX_BLOCK")))))
(def rex-session
  "The Rex session the caller runs in: REX_SESSION when set, else the session
  holding its pane (rex-block). Rex since 0.1.0-preview.25 sets only REX_BLOCK
  in a pane (T378). Nil outside Rex."
  (memoize
   (fn []
     (or (not-empty (System/getenv "REX_SESSION"))
         (when-let [block (rex-block)]
           (let [{:keys [exit out]} @(p/process ["rex" "--autostart=false" "block" "inspect" block "--json"]
                                                {:out :string :err :string})]
             (when (zero? exit) (not-empty (:session_id (json/parse-string out true))))))))))

(defn rex-call!
  "Call Rex API METHOD on the caller's session with PARAMS (a map); returns
  the parsed result. Throws with Rex's message on failure."
  [method params]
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

(defn rex-foreground
  "The name of the program in the foreground of BLOCK."
  [block]
  (get-in (rex-call! "block.method" {:block_id block :method "process"}) [:foreground :name]))

(defn program-names
  "The names a foreground process FG of Rex's process method goes by: its
  executable's :name, and its argv[0] without folders or a login shell's -.
  skal runs as bb with argv[0] skal (exec -a), so its name is bb."
  [fg]
  (let [argv0 (some-> (:argv0 fg) (str/replace #".*/" "") (str/replace #"^-" "") not-empty)]
    (vec (distinct (remove nil? [(:name fg) argv0])))))

(defn rex-foreground-names
  "program-names of the program in the foreground of BLOCK."
  [block]
  (program-names (:foreground (rex-call! "block.method" {:block_id block :method "process"}))))

(defn rex-focus!
  "Move focus DIRECTION from the focused block. True when it moved; false at
  the layout's edge or when the window is zoomed, where Rex leaves the
  revision as it was."
  [direction]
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
