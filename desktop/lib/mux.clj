(ns mux
  (:require [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.string :as str])
  (:import [java.util Base64]))

(def kaj-pane-class "dev.engstrand.KajPane")
(def pane-class kaj-pane-class)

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
  (let [{:keys [exit out err]} @(p/process (into ["kaj" "ctl"] args) {:out :string :err :string})]
    (when-not (zero? exit)
      (throw (ex-info (str "kaj ctl: " (str/trim (str err))) {:args args :exit exit})))
    (if (= "read" (first args))
      out
      (json/parse-string out true))))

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

(defn kaj-send!
  "Write raw UTF-8 / VT bytes to Kaj pane PANE-ID via `kaj ctl input`."
  [pane-id text]
  (kaj-ctl! "input" (str pane-id) (b64 (str text))))

(defn program-names [fg]
  (let [argv0 (some-> (:argv0 fg) (str/replace #".*/" "") (str/replace #"^-" "") not-empty)]
    (vec (distinct (remove nil? [(:name fg) argv0])))))
