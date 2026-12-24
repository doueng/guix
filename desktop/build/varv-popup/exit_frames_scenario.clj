(ns exit-frames-scenario
  "Runs in `segel --headless-eval` (exit-frames-e2e.bb): opens Tern's popup in
  a Kaj of its own, closes it, and writes every screen on the way to
  $EXIT_OUT/facts.edn. It takes the ways out in turn: ESC, and C-c C-k."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]
            [segel.core :as core]
            [segel.default :as defaults]
            [segel.main :as vm]))

(load-file (System/getenv "EXIT_RECORDER"))
(alias 'rec 'frame-recorder)

(def out (System/getenv "EXIT_OUT"))
(def kaj (System/getenv "KAJ_BIN"))
(def tern (System/getenv "TERN_BIN"))
(def class "dev.engstrand.VarvPopup")

(alter-var-root #'defaults/spawn! (constantly (fn [& _] nil)))

(def env {"WAYLAND_DISPLAY" (core/socket-name) "SEGEL_SOCKET" (core/ipc-path)
          "KAJ_SOCKET" (str (System/getenv "XDG_RUNTIME_DIR") "/kaj/kaj.sock")
          "KAJ_SHELL" "/bin/sh" "SHELL" "/bin/sh"})

(defn pump-until! [what ms pred]
  (let [end (+ (System/currentTimeMillis) ms)]
    (loop []
      (rec/step!)
      (cond (pred) true
            (< (System/currentTimeMillis) end) (recur)
            :else (throw (ex-info (str "timed out waiting for " what) {}))))))

(defn popup [] (some (fn [[_ w]] (when (= class (:class w)) w)) (:windows @vm/wm)))

(def codes {:esc 1 :ctrl 29 :c 46 :k 37 :a 30})
(defn key! [k down?] (core/inject-key! 0 (codes k) down?))
(defn tap! [k] (key! k true) (key! k false))
(defn chord! [k] (key! :ctrl true) (tap! k) (key! :ctrl false))

(def server (p/process [kaj "server" "--empty"] {:extra-env env :out (str out "/kaj.log") :err (str out "/kaj.log")}))
(pump-until! "kaj" 10000 #(fs/exists? (env "KAJ_SOCKET")))

(defn exit-frames [way close!]
  (let [dir (str (fs/create-dirs (fs/path out (name way))))
        ctl (p/process [kaj "ctl" "window.new" "--class" class "--title" "popup"
                        "--env" "TERN_VARV=popup" "--env" (str "TERN_VARV_SRC=" (System/getenv "TERN_VARV_SRC"))
                        "--wait" "--" tern]
                       {:extra-env env :out (str dir "/ctl.log") :err (str dir "/ctl.log")})]
    (pump-until! "the popup's window" 20000 popup)
    (rec/settled! 1500 20000)
    ;; ESC closes from Normal state only.
    (tap! :a)
    (rec/settled! 300 5000)
    (tap! :esc)
    (rec/settled! 1000 5000)
    (let [frames (rec/record! {:act! close! :done? #(nil? (popup)) :dir dir})]
      (pump-until! "kaj ctl's reply" 5000 #(not (p/alive? ctl)))
      {:way way :frames frames :strays (rec/strays frames)})))

(def result
  (try
    {:exits [(exit-frames :esc #(tap! :esc))
             (exit-frames :discard #(do (chord! :c) (chord! :k)))]}
    (catch Throwable e {:error (str (ex-message e) " " (pr-str (ex-data e)))})
    (finally (p/destroy-tree server))))
(spit (str out "/facts.edn") (pr-str result))
