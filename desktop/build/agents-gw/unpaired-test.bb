#!/usr/bin/env snabb
;; The real agents-gw under a throwaway Shepherd: until a phone is paired the
;; service stays stopped instead of respawning, and once one is, it starts.
(require '[babashka.classpath :as classpath] '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.string :as str])

(def root (str (fs/parent (fs/parent (fs/parent (fs/parent (fs/real-path *file*)))))))
(classpath/add-classpath (str root "/desktop/lib"))
(require '[test-env :as te])

(defn build [& args]
  (str/trim (:out (apply p/shell {:out :string :dir root} "guix" "build" "-L" "modules" args))))
(def conf (build "-f" "desktop/build/agents-gw/service.scm"))
(def gw (str (build "-e" "(@ (engstrand packages agents-gw) agents-gw)") "/bin/agents-gw"))

(def scratch (te/scratch! "agw"))
(def home (str (:root scratch) "/home"))
(def log (str (:root scratch) "/shepherd.log"))
(def env (merge (te/isolate (dissoc (into {} (System/getenv)) "AGENTS_GW_CONFIG" "KAJ_SOCK") scratch)
                {"HOME" home "XDG_STATE_HOME" (str home "/.local/state") "XDG_CONFIG_HOME" (str home "/.config")
                 "AGENTS_GW_PORT" (str (te/free-port))}))
(fs/create-dirs (str home "/.local/state"))
(fs/create-dirs (str home "/.config"))

(defn run [& args] (p/sh args {:continue true :env env}))
(defn herd [& args] (apply run "herd" args))
(defn said [] (if (fs/exists? log) (slurp log) ""))
(defn times [text] (count (re-seq (re-pattern text) (said))))
(defn running? [] (str/includes? (:out (herd "status" "agents-gw")) "It is running"))
(defn refused?
  "Whether start number N ended in a refusal. A respawn first means it did not."
  [n]
  (te/eventually #(or (pos? (times "Respawning agents-gw")) (= n (times "Service agents-gw failed to start"))))
  (and (= n (times "Service agents-gw failed to start")) (zero? (times "Respawning agents-gw")) (not (running?))))

(def results (atom []))
(defn check [name ok] (swap! results conj [name (boolean ok)]))
(def shepherd (p/process {:env env :out :write :out-file (fs/file (str log ".out")) :err :out}
                         "shepherd" "--config" conf "--logfile" log))
(try
  (check "unpaired: Shepherd leaves it stopped and does not respawn it" (refused? 1))
  (check "unpaired: the log says what to run" (str/includes? (said) "then agents-gw pair"))
  (check "unpaired: serve exits 78" (= 78 (:exit (run gw "serve"))))
  (run gw "pair" "iphone" (str/join (repeat 64 "a")))
  (herd "start" "agents-gw")
  (check "a phone but no laptop key: still stopped" (refused? 2))
  (run gw "keygen")
  (herd "start" "agents-gw")
  (check "paired: it runs and answers" (te/eventually #(and (running?) (zero? (:exit (run gw "status"))))))
  (finally
    (herd "stop" "root")
    (te/stop! shepherd)
    (when-not (every? second @results) (println (said)))
    (fs/delete-tree (:root scratch))))

(doseq [[n ok] @results] (println (if ok "ok  " "FAIL") n))
(System/exit (if (every? second @results) 0 1))
