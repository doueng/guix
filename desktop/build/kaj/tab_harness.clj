;; Loaded into `segel --headless-eval` before a tab scenario; tab-focus-e2e.bb starts both.
(ns tab-harness
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [segel.core :as core]
            [segel.main :as vm]))

(def tmp (System/getenv "TAB_FOCUS_TMP"))
(def seed (parse-long (System/getenv "TAB_FOCUS_SEED")))
(def kaj-bin (System/getenv "KAJ_BIN"))
(def env {"WAYLAND_DISPLAY" (core/socket-name) "SEGEL_SOCKET" (core/ipc-path) "KAJ_SHELL" "/bin/sh" "SHELL" "/bin/sh"})

(defn pump-until! [pred ms]
  (let [deadline (+ (System/currentTimeMillis) ms)]
    (loop []
      (doseq [ev (core/step! 5)] (vm/handle-event! ev))
      (or (pred) (if (< (System/currentTimeMillis) deadline) (recur) false)))))

(defn settle! [ms] (pump-until! (constantly false) ms))

(defn ctl [& args]
  (let [pr (p/process (into [kaj-bin "ctl"] args) {:extra-env env :out :string :err :string})]
    (pump-until! #(not (.isAlive (:proc pr))) 5000)
    (str/trim (:out @pr))))

(defn tabs [] (try (:tabs (json/parse-string (ctl "status") true)) (catch Exception _ nil)))
(defn tag [pane] (str "kaj-pane-" pane))
(defn win-of [pane] (some (fn [w] (when (= (tag pane) (:tag w)) (:id w))) (vm/windows)))
(defn focused-tag [] (:tag (get (:windows @vm/wm) (vm/focused))))
(defn press! [mods code]
  (core/inject-key! mods code true)
  (core/inject-key! mods code false))
(defn typed [pane] (let [f (str tmp "/typed-" (name pane))] (if (fs/exists? f) (count (slurp f)) 0)))

(defn ready?
  "Whether PANE's typist! reads keys raw yet; the shell before it would eat them."
  [pane]
  (fs/exists? (str tmp "/ready-" (name pane))))

(defn start-kaj! []
  (p/process [kaj-bin "server"] {:extra-env env :out (str tmp "/kaj.log") :err (str tmp "/kaj.log")}))

(defn b64 [s] (.encodeToString (java.util.Base64/getEncoder) (.getBytes ^String s)))

(defn typist! [pane]
  (let [f (str tmp "/" (name pane) ".sh")]
    (spit f (str "stty raw -echo; : > " tmp "/ready-" (name pane) "; exec cat >> " tmp "/typed-" (name pane) "\n"))
    (spit (str tmp "/typed-" (name pane)) "")
    f))
