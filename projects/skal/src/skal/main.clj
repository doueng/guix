(ns skal.main
  (:require [babashka.ffi :as ffi]
            [skal.state :as st]))

(defn- pv [sym] @(ns-resolve 'skal.prompt sym))

(defn- libc [sym args ret & xs] (apply (ffi/cfn sym args ret) xs))

(def version "0.1.0")

(defn- setup-user-ns! []
  (binding [*ns* (create-ns 'user)]
    (refer-clojure)
    (require '[skal.api :refer :all]
             '[clojure.string :as str]
             '[clojure.set :as set]
             '[clojure.pprint :refer [pprint]])
    (doseq [s '[*1 *2 *3 *4 *5 *6 *7 *8 *9 *10 *e]] (intern *ns* s nil))))

(defn config-file [] (str (st/xdg-dir "XDG_CONFIG_HOME" ".config" false) "/init.clj"))

(defn- complain!
  [msg]
  (when-let [early (and (find-ns 'skal.prompt) (pv 'early))]
    (when (some? @early) (reset! early nil) (println)))
  (binding [*out* *err*] (println msg)))

(defn- load-config! []
  (let [f (config-file)]
    (when (.exists (java.io.File. ^String f))
      (try (binding [*ns* (the-ns 'user)] (load-file f))
           (catch Throwable e (complain! (str "skal: error in " f ": " (ex-message e))))))))

(defn- run-lines
  [lines]
  (let [eval-line (requiring-resolve 'skal.run/eval-line)
        print-value (requiring-resolve 'skal.run/print-value)]
    (loop [[l & more] lines buf ""]
      (if (nil? l)
        @st/last-exit
        (let [line (if (= "" buf) l (str buf "\n" l))]
          (if ((requiring-resolve 'skal.parse/incomplete?) line)
            (recur more line)
            (let [r (try (eval-line line #(print-value % nil)) (catch Throwable e e))]
              (cond (and (instance? clojure.lang.ExceptionInfo r) (contains? (ex-data r) :skal/exit))
                    (:skal/exit (ex-data r))
                    (instance? Throwable r)
                    (do ((requiring-resolve 'skal.run/print-error) r line)
                        (reset! st/last-exit (or (:exit (ex-data r)) 1))
                        (recur more ""))
                    :else (recur more "")))))))))

(defn- echo-off!
  []
  (let [arena (ffi/global-arena)
        saved (ffi/alloc arena 64)
        quiet (ffi/alloc arena 64)]
    (when (and (zero? (libc "tcgetattr" [:int :pointer] :int 0 saved))
               (zero? (libc "tcgetattr" [:int :pointer] :int 0 quiet)))
      ;; struct termios: c_lflag at byte 12; ECHO is 0x8.
      (ffi/write quiet :int (bit-and-not (ffi/read quiet :int 12) 0x8) 12)
      (libc "tcsetattr" [:int :int :pointer] :int 0 0 quiet)
      (fn [] (libc "tcsetattr" [:int :int :pointer] :int 0 0 saved)))))

(defn- hangup-on-exit!
  []
  (when-let [f (and (find-ns 'skal.exec) (resolve 'skal.exec/hangup-all!))] (f)))

(defn- restore-values!
  [path]
  (try ((requiring-resolve 'skal.sgtg2/restore-values!) path)
       (catch Throwable e (complain! (str "skal: values not restored from " path ": " (ex-message e))))))

(def ^:private SIGQUIT 3)
(def ^:private SIGTSTP 20)
(def ^:private SIGTTIN 21)
(def ^:private SIGTTOU 22)

(defn- interactive!
  [values]
  (let [_ (reset! st/keymap (future (require 'skal.keycache) ((resolve 'skal.keycache/prepared))))
        restore (echo-off!)
        _ (require 'skal.prompt)
        _ (reset! (pv 'restore-tty) restore)
        _ ((pv 'print-early!))
        _ (when (get @st/env "OSC7577_TOKEN")
            (when-let [s ((requiring-resolve 'skal.resume/report) true)] (print s) (flush)))
        _ (setup-user-ns!)
        _ (when values (restore-values! values))
        _ (require 'skal.repl)]
    (reset! st/tty 0)
    (let [sig-ign (ffi/segment 1)]
      (doseq [s [SIGTSTP SIGTTOU SIGTTIN SIGQUIT]]
        (libc "signal" [:int :pointer] :pointer s sig-ign)))
    (libc "setpgid" [:int :int] :int 0 0)
    (reset! st/shell-pgid (libc "getpgrp" [] :int))
    (libc "tcsetpgrp" [:int :int] :int 0 @st/shell-pgid)
    (.addShutdownHook (Runtime/getRuntime) (Thread. ^Runnable hangup-on-exit!))
    (load-config!)
    (try ((requiring-resolve 'skal.repl/repl))
         (finally ((pv 'restore-tty!))))))

(defn- become!
  "Turns this process into the program exec named (skal.exec/become!).
  Returns an exit code only when the kernel refuses it."
  [{:keys [argv] :as opts}]
  (flush)
  (try ((requiring-resolve 'skal.posix/exec!) argv opts)
       (catch Exception e (complain! (str "skal: " (ex-message e))) 126)))

(defn -main [& args]
  (reset! st/env (into (sorted-map) (System/getenv)))
  (reset! st/cwd (System/getProperty "user.dir"))
  (when (seq args) (setup-user-ns!))
  (let [code (case (first args)
               ("-v" "--version") (do (println "skal" version) 0)
               "--restore-values" (if (= 1 (libc "isatty" [:int] :int 0))
                                    (interactive! (second args))
                                    0)
               "-c" (do (load-config!) (run-lines (clojure.string/split-lines (or (second args) ""))))
               nil (if (= 1 (libc "isatty" [:int] :int 0))
                     (interactive! nil)
                     (do (setup-user-ns!) (run-lines (line-seq (java.io.BufferedReader. *in*)))))
               (run-lines (clojure.string/split-lines (slurp (first args)))))
        code (if (map? code) (become! code) code)]
    (shutdown-agents)
    (System/exit (or code 0))))
