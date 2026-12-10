#!/usr/bin/env snabb
;; rex-sandbox end to end (T356): run starts a throwaway Rex server, the command
;; drives its pane with rexctl, and the server and its directory are gone after;
;; stop refuses anything it did not start, such as the person's socket.
(require '[babashka.fs :as fs] '[babashka.process :as p] '[cheshire.core :as json] '[clojure.string :as str])
(def bin (str (fs/normalize (fs/path (fs/parent (fs/real-path *file*)) ".." ".." "bin"))))
(def sandbox (str bin "/rex-sandbox"))
(def rexctl (str bin "/rexctl"))
(def fails (atom 0))
(defn check [what ok?] (println (if ok? "ok  " "FAIL") what) (when-not ok? (swap! fails inc)))

(def before (set (map str (fs/glob (fs/temp-dir) "rex-sandbox-*"))))
(def inner
  (str "(require '[babashka.process :as p] '[cheshire.core :as json])"
       "(let [pane (System/getenv \"REX_SANDBOX_PANE\")"
       "      r (json/parse-string (:out (p/sh \"" rexctl "\" \"run\" pane \"echo sandbox-$((40+2))\" \"--wait\")) true)"
       "      w (p/sh \"" rexctl "\" \"wait\" pane \"--prompt\" \"--timeout\" \"5000\")"
       "      x (json/parse-string (:out (p/sh \"" rexctl "\" \"exec\" \"--tab\" \"--\" \"sh\" \"-c\" \"exit 3\")) true)]"
       "  (System/exit (if (and (re-find #\"sandbox-42\" (:output r)) (zero? (:exit w)) (= 3 (:exit x))) 0 1)))"))
(def r (p/sh sandbox "run" "--" "snabb" "-e" inner))
(check "run drives the sandbox pane with rexctl and exits 0" (zero? (:exit r)))
(check "run leaves no sandbox behind" (= before (set (map str (fs/glob (fs/temp-dir) "rex-sandbox-*")))))
(let [live (str "unix://" (System/getenv "XDG_RUNTIME_DIR") "/rex/rex.sock")
      s (p/sh sandbox "stop" live)]
  (check "stop refuses an address it did not start" (and (= 1 (:exit s)) (str/includes? (:err s) "not a recorded sandbox"))))
(let [rec (json/parse-string (:out (p/sh sandbox "start" "--session" "t")) true)
      listed (json/parse-string (:out (p/sh sandbox "ls")) true)
      _ (p/sh sandbox "stop" (:root rec))]
  (check "start records the sandbox and ls lists it" (some #(= (:root rec) (:root %)) listed))
  (check "stop removes it" (not (fs/exists? (:root rec)))))
(System/exit (if (zero? @fails) 0 1))
