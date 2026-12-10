#!/usr/bin/env snabb
;; Tests desktop/build/greeter/segel-greeter.scm, what greetd runs as its
;; greeter (T370): with stand-ins for segel and tuigreet, a login ends it
;; with exit 0, and every way segel can fail to show the card (no ready line
;; in time, a crash before or after it, a missing binary) runs the fallback
;; instead, with the reason in the log.
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.string :as str])

(def script (str (fs/absolutize (fs/path (fs/parent *file*) "segel-greeter.scm"))))
(def guile (or (fs/which "guile") "/run/current-system/profile/bin/guile"))
(def failures (atom 0))

(defn check! [ok? what]
  (println (str (if ok? "  ok   " "  FAIL ") what))
  (when-not ok? (swap! failures inc)))

(defn stand-in [dir name body]
  (let [f (str dir "/" name)]
    (spit f (str "#!/bin/sh\n" body "\n"))
    (fs/set-posix-file-permissions f "rwxr-xr-x")
    f))

(defn run-launcher
  "Run the launcher with a segel stand-in running BODY; {:exit :ms :fallback :log :argv}."
  [body & {:keys [timeout segel] :or {timeout 3}}]
  (let [dir (str (fs/create-temp-dir {:prefix "segel-greeter-test-"}))
        seg (or segel (stand-in dir "segel" (str "echo \"$@\" > " dir "/argv\n" body)))
        fb (stand-in dir "tuigreet" (str "echo \"$@\" > " dir "/fallback"))
        t0 (System/currentTimeMillis)
        r (p/shell {:continue true :out :string :err :string}
                   guile "--no-auto-compile" script (str dir "/greeter.log") (str timeout) seg (str dir "/greeter.edn")
                   "--" fb "--time" "--cmd" "segel-session")
        read (fn [f] (when (fs/exists? (str dir "/" f)) (str/trim (slurp (str dir "/" f)))))]
    (try {:exit (:exit r) :ms (- (System/currentTimeMillis) t0) :fallback (read "fallback")
          :log (read "greeter.log") :argv (read "argv") :err (:err r)
          :alive? (when-let [pid (read "pid")] (zero? (:exit (p/shell {:continue true :err :string} "kill" "-0" pid))))}
         (finally (fs/delete-tree dir)))))

(println "segel-greeter.scm:")
(let [r (run-launcher "echo 'segel-greeter: ready'; echo 'drawing' >&2; exit 0")]
  (check! (= 0 (:exit r)) "a login (ready, then exit 0) ends the greeter with exit 0")
  (check! (nil? (:fallback r)) "…and does not run the fallback")
  (check! (re-find #"^--greeter .*/greeter\.edn$" (or (:argv r) "")) "segel runs as segel --greeter CONFIG")
  (check! (str/includes? (or (:log r) "") "drawing") "segel's stderr goes to the log"))

(let [r (run-launcher "echo 'segel-greeter: ready'; exit 3")]
  (check! (= "--time --cmd segel-session" (:fallback r)) "segel failing after it was ready runs the fallback with its arguments")
  (check! (str/includes? (or (:log r) "") "exit 3") "…and the log says how segel ended"))

(let [r (run-launcher "exit 1")]
  (check! (some? (:fallback r)) "segel exiting before its first frame runs the fallback")
  (check! (str/includes? (or (:log r) "") "before its first frame") "…and says so"))

(let [r (run-launcher "echo 'segel-greeter: ready'; kill -SEGV $$")]
  (check! (some? (:fallback r)) "segel crashing on a signal runs the fallback")
  (check! (str/includes? (or (:log r) "") "signal 11") "…and names the signal"))

(let [r (run-launcher "echo $$ > \"$(dirname \"$0\")/pid\"; exec sleep 60" :timeout 2)]
  (check! (some? (:fallback r)) "segel showing nothing in time runs the fallback")
  (check! (< (:ms r) 6000) (str "…after the timeout, not later (" (:ms r) " ms for 2 s)"))
  (check! (str/includes? (or (:log r) "") "showed nothing in 2 s") "…and says so")
  (check! (false? (:alive? r)) "…and the hung segel is killed"))

(let [r (run-launcher "" :segel "/nonexistent/segel")]
  (check! (some? (:fallback r)) "a missing segel runs the fallback"))

(if (pos? @failures)
  (do (println @failures "failed") (System/exit 1))
  (println "segel-greeter.scm: all passed"))
