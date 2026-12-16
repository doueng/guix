(ns rexdrive
  (:require [babashka.classpath :as cp]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def here (str (fs/parent (fs/parent (fs/absolutize *file*)))))
(def lua (str (fs/path here "rexdrive.lua")))
(cp/add-classpath (str (fs/path here ".." "rexmux" "test")))
(require '[rexmux.testserver :as ts])

(defn server!
  ([] (server! {}))
  ([opts] (ts/start! (merge {:bin (or (System/getenv "REXMUX_REX") (some-> (fs/which "rex") str) (ts/rex-bin))} opts))))

(defn stop! [srv] (ts/stop! srv))

(defn rex! [srv & args] (apply ts/rex! srv args))

(defn- golden-file [dir scenario snap] (str (fs/path dir (str scenario "." snap ".txt"))))

(defn- update? [] (= "1" (System/getenv "REXDRIVE_UPDATE")))

(defn- step->json [golden scenario [op & args]]
  (if (and (= op :expect) golden (not (update?)))
    (let [f (golden-file golden scenario (first args))]
      (into ["expect" (first args) (when (fs/exists? f) (slurp f))] (rest args)))
    (into [(name op)] args)))

;; Rex terminals take no env map; wrap with env(1).
(defn- command [{:keys [cmd env clear-env]}]
  (if (or (seq env) clear-env)
    (into (if clear-env ["env" "-i"] ["env"]) (concat (for [[k v] env] (str (name k) "=" v)) cmd))
    cmd))

(defn run! [srv {:keys [name cwd size steps timeout keep golden shell close-on-exit] :as scenario}]
  (let [f (str (fs/create-temp-file {:prefix "rexdrive-" :suffix ".json"}))
        args (cond-> {:name name :steps (mapv #(step->json golden name %) steps)}
               (:cmd scenario) (assoc :cmd (command scenario))
               shell (assoc :shell (clojure.core/name shell)) close-on-exit (assoc :close_on_exit true)
               cwd (assoc :cwd cwd) size (assoc :size size)
               timeout (assoc :timeout timeout) keep (assoc :keep true))]
    (spit f (json/generate-string args))
    (try
      (let [t0 (System/nanoTime)
            {:keys [exit out err]} (ts/rex! srv "do" lua "--args" (str "@" f))
            ms (quot (- (System/nanoTime) t0) 1000000)]
        (if (zero? exit)
          (assoc (json/parse-string out true) :wall-ms ms)
          {:name name :ok false :error (str/trim (str err out)) :wall-ms ms}))
      (finally (fs/delete-if-exists f)))))

(defn run-all! [srv scenarios & {:keys [parallel] :or {parallel 1}}]
  (if (<= parallel 1)
    (mapv #(run! srv %) scenarios)
    (let [pool (java.util.concurrent.Executors/newFixedThreadPool parallel)]
      (try (mapv deref (mapv (fn [s] (.submit pool ^Callable #(run! srv s))) scenarios))
           (finally (.shutdown pool))))))

(defn golden! [dir {:keys [name snaps]}]
  (fs/create-dirs dir)
  (vec (for [[k got] snaps
             :let [f (golden-file dir name (clojure.core/name k))]
             :when (do (when (or (update?) (not (fs/exists? f))) (spit f got)) true)
             :let [want (slurp (str f))]
             :when (not= want got)]
         {:snap (clojure.core/name k) :file (str f) :want want :got got})))

(defn events!
  "Record session SID events into {:events atom :stop! fn}, returning once connected."
  [srv sid]
  (let [proc (p/process {:env (ts/env srv) :err :discard}
                        (:bin srv) "--autostart=false" "-S" (:address srv) "events" "-s" sid "--json")
        pid (.pid ^Process (:proc proc))
        seen (atom []) ready (promise)]
    (future
      (with-open [r (java.io.BufferedReader. (java.io.InputStreamReader. (:out proc)))]
        (doseq [line (line-seq r)]
          (let [ev (get-in (json/parse-string line true) [:payload :event])]
            (if (and (= "client_connected" (:type ev)) (= pid (get-in ev [:payload :principal :pid])))
              (deliver ready true)
              (swap! seen conj ev))))))
    (when-not (deref ready 5000 nil)
      (p/destroy-tree proc)
      (throw (ex-info "rex events did not connect" {:sid sid})))
    {:events seen :stop! #(do (p/destroy-tree proc) (deref proc 2000 nil))}))

(defn active-windows [events]
  (vec (keep #(when (= "active_window_changed" (:type %)) (get-in % [:payload :window_id])) events)))

(defn report [{:keys [name ok steps error wall-ms ms failed]}]
  (println (if ok "ok  " "FAIL") name (str wall-ms " ms") (if ms (str "(steps " ms " ms)") ""))
  (when error (println "  " error))
  (doseq [{:keys [i step ok detail screen] ms' :ms} steps
          :when (or (not ok) (System/getenv "REXDRIVE_VERBOSE"))]
    (println (format "  %2d %-5s %5d ms  %s" i (if ok "ok" "FAIL") ms' (pr-str step)))
    (when-not ok
      (println "     " (pr-str detail))
      (println (str/join "\n" (map #(str "     | " %) (str/split-lines (or screen "")))))))
  (boolean ok))
