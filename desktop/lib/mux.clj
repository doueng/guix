(ns mux
  (:require [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str])
  (:import [java.util Base64]))

(def kaj-pane-class "dev.engstrand.KajPane")
(def pane-class kaj-pane-class)

(def ^:dynamic *kaj* "The kaj to run: a name on PATH or a path." "kaj")

(defn kaj-pane
  ([] (kaj-pane (System/getenv)))
  ([env]
   (when (= "kaj" (get env "TERM_PROGRAM"))
     (not-empty (get env "KAJ_PANE")))))

(defn b64 [^String s]
  (.encodeToString (Base64/getEncoder) (.getBytes s "UTF-8")))

(defn kaj-ctl!
  "Invoke `kaj ctl <cmd>` and parse its JSON response (or raw text for `read`)."
  [& args]
  (let [{:keys [exit out err]} @(p/process (into [*kaj* "ctl"] args) {:out :string :err :string})]
    (when-not (zero? exit)
      (throw (ex-info (str "kaj ctl: " (str/trim (str err))) {:args args :exit exit})))
    (if (= "read" (first args))
      out
      (json/parse-string out true))))

(defn kaj-status
  "Query running `kaj` daemon status (returns nil if not running)."
  []
  (try
    (let [{:keys [exit out]} @(p/process [*kaj* "status"] {:out :string :err :string})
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
  "Ensure `kaj server` is running for the current Wayland session; wait up to 2s for kaj.sock.
  SERVER-ARGS go to a server started here: \"--empty\" for a caller about to open a window or
  tab of its own, which then gets no shell tab beside it and no focus on restored tabs."
  [& server-args]
  (or (kaj-status)
      (do
        (p/process (into [*kaj* "server"] server-args)
                   {:in nil :out :discard :err :discard
                    :extra-env {"KAJ_FOCUS" (if (some #{"--empty"} server-args) "0" "1")}})
        (loop [i 0]
          (if-let [st (kaj-status)]
            st
            (when (< i 40)
              (Thread/sleep 50)
              (recur (inc i))))))))

(defn- kaj-pid
  "The pid in kaj.pid, nil unless it still runs as kaj: a crash leaves the file behind,
  and the kernel hands old pids to other programs."
  []
  (let [pid (try (str/trim (slurp (str (System/getenv "XDG_RUNTIME_DIR") "/kaj/kaj.pid")))
                 (catch Exception _ ""))]
    (when (and (re-matches #"[1-9][0-9]*" pid)
               (= "kaj" (try (str/trim (slurp (str "/proc/" pid "/comm"))) (catch Exception _ nil))))
      (parse-long pid))))

(defn stop-kaj-server!
  "Ask the server to quit, which writes its checkpoint, and wait up to 5 s for it to go.
  `kaj ctl` exits 0 even for a command the server does not know, so only an `ok` reply
  counts; a kaj without `quit` gets SIGTERM, which takes the same way out."
  []
  (when-let [pid (kaj-pid)]
    (let [{:keys [out]} @(p/process ["timeout" "2" "kaj" "ctl" "quit"] {:out :string :err :string})]
      (when-not (:ok (try (json/parse-string out true) (catch Exception _ nil)))
        @(p/process ["kill" (str pid)] {:out :discard :err :discard})))
    (loop [i 0]
      (when (and (kaj-pid) (< i 100))
        (Thread/sleep 50)
        (recur (inc i))))))

(defn restart-kaj-server!
  "Move the server to the installed build. `kaj reload` keeps tabs, shells and scrollback.
  Only when it cannot (another state layout, or a server that stopped answering) does the
  server quit; the next one brings the tabs back from the checkpoint with fresh shells.
  Returns :already-current, :reloaded, :restarted, or :stopped (no server was running)."
  []
  (let [before (kaj-status)
        had-server? (boolean (or before (kaj-pid)))
        {:keys [exit]} @(p/process ["timeout" "15" "kaj" "reload"] {:out :inherit :err :inherit})
        after (when (zero? exit) (kaj-status))]
    (cond
      (and before after
           (= (:pid before) (:pid after))
           (= (:reloads before) (:reloads after))
           (= (:exe before) (:exe after)))
      :already-current

      (and (zero? exit) after)
      :reloaded

      :else
      (do (stop-kaj-server!)
          (if had-server? :restarted :stopped)))))

(defn kaj-send!
  "Write raw UTF-8 / VT bytes to Kaj pane PANE-ID via `kaj ctl input`."
  [pane-id text]
  (kaj-ctl! "input" (str pane-id) (b64 (str text))))

(defn program-names [fg]
  (let [argv0 (some-> (:argv0 fg) (str/replace #".*/" "") (str/replace #"^-" "") not-empty)]
    (vec (distinct (remove nil? [(:name fg) argv0])))))
