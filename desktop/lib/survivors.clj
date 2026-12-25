(ns survivors
  (:require [babashka.classpath :as classpath]
            [babashka.fs :as fs]
            [session]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [stale]))

(classpath/add-classpath (str (fs/normalize (fs/path (fs/parent (fs/real-path *file*)) ".." ".." "projects" "varv" "src"))))
(require '[varv.sysenv :as sysenv])

(defn- pair? [argv a b] (boolean (some #(= [a b] %) (partition 2 1 argv))))

(defn role [{:keys [argv exe tern tern-init test-kaj?]}]
  (let [base (some-> (first argv) (str/replace #".*/" ""))
        id-arg (fn [] (second (drop-while #(not= "--id" %) argv)))]
    (cond (pair? argv "super" "serve") {:id "varv-super" :label "varv controller (varv-super)" :may-restart true}
          (pair? argv "super" "host") ;; It restarts itself only once no Worker runs; a Worker it took along is a problem of its own.
          {:id "varv-host" :label "varv host (varv-host: Router and Workers)" :may-restart true}
          (and (pair? argv "varv.main" "acp") (= "router" (id-arg))) {:id "router" :label "varv Router session" :may-restart true}
          (pair? argv "varv.main" "acp") {:id (str "acp:" (id-arg)) :label (str "varv session " (id-arg))}
          (= "kaj server" (stale/env-holder argv)) (when-not test-kaj? {:id "kaj-server" :label "kaj server"})
          (some-> exe (str/ends-with? "/bin/tern"))
          (when-not (or (some #{"--attach"} argv) (:varv tern)
                        (and (:init tern) tern-init (not= tern-init (:init tern))))
            {:id "tern" :label "Tern"})
          (and (= "roder" base) (= "run" (second argv))) {:id "roder" :label "roder" :may-restart true})))

(defn- read-proc [path]
  (try (String. (java.nio.file.Files/readAllBytes (fs/path path))) (catch Exception _ nil)))

(defn- start-ticks [stat]
  (some-> stat (str/replace #"^.*\) " "") (str/split #" ") (nth 19 nil)))

(defn- tern-reg [dir pid]
  (try (let [m (read-string (slurp (str dir "/" pid ".edn")))] (when (= pid (:pid m)) m))
       (catch Exception _ nil)))

(defn- runtime-dir []
  (session/runtime-dir))

(defn- other-session?
  "Whether the process in proc directory D runs in a runtime directory other
  than RUN-DIR, as the kaj server of a test does."
  [d run-dir]
  (let [own (some->> (read-proc (str d "/environ")) (re-find #"(?:^|\x00)XDG_RUNTIME_DIR=([^\x00]+)") second)]
    (boolean (and own (not= own run-dir)))))

(defn- super-db []
  (str (fs/path (sysenv/app-dir (or (not-empty (System/getenv "XDG_DATA_HOME")) (fs/expand-home "~/.local/share")))
                "super" "super.db")))

(defn- ask-varv
  "The rows of QUERY in varv's DB, or nil, with a warning, when it cannot be read."
  [db query]
  (when (fs/exists? db)
    ;; Loading varv.sqlite loads libsqlite3, whose lack must not stop a switch.
    (try (let [[open query* close!] (map requiring-resolve '[varv.sqlite/open varv.sqlite/query varv.sqlite/close!])
               c (open db {:read-only true})]
           (try (query* c query) (finally (close! c))))
         (catch Throwable e
           (binding [*out* *err*] (println "survive: cannot read varv's record" db "-" (ex-message e)))))))

(defn- last-event [db]
  (:seq (first (ask-varv db "select coalesce(max(seq), 0) as seq from events"))))

(defn finished-sessions
  "The ids of the BEFORE sessions whose Worker finished, by varv's own record in
  DB: varv ends those sessions itself. A Worker that varv had to resume since
  the snapshot lost its session at work, even if it finished afterwards."
  ([before] (finished-sessions before (super-db)))
  ([before db]
   (let [workers (into {} (keep (fn [{:keys [id] :as p}] (some-> (re-matches #"acp:super-(W\d+)" id) second (vector p)))) before)
         events (when (seq workers)
                  (for [{:keys [seq kind data]}
                        (ask-varv db "select seq, kind, data from events where kind in ('worker-finished', 'worker-resumed')")
                        :let [p (workers (:id (edn/read-string {:default (fn [_ v] v)} data)))]
                        :when p]
                    {:session (:id p) :kind kind :during? (> seq (:seq p 0))}))
         sessions (fn [pred] (set (map :session (filter pred events))))]
     (reduce disj (sessions #(= "worker-finished" (:kind %)))
             (sessions #(and (= "worker-resumed" (:kind %)) (:during? %)))))))

(defn- config-home []
  (or (not-empty (System/getenv "XDG_CONFIG_HOME")) (str (System/getProperty "user.home") "/.config")))

(defn snapshot
  ([] (snapshot "/"))
  ([root] (snapshot root {:run-dir (runtime-dir) :tern-init (str (config-home) "/tern/init.clj") :db (super-db)}))
  ([root {:keys [run-dir tern-init db]}]
   (let [found
         (vec (for [d (fs/list-dir (fs/path root "proc"))
                    :let [pid (parse-long (str (fs/file-name d)))]
                    :when pid
                    :let [argv (some-> (read-proc (str d "/cmdline")) (str/split #"\x00") (->> (remove str/blank?) vec))]
                    :when (seq argv)
                    :let [exe (try (str (fs/read-link (str d "/exe"))) (catch Exception _ nil))
                          r (role {:argv argv :exe exe :tern-init tern-init :test-kaj? (other-session? d run-dir)
                                    :tern (when (some-> exe (str/ends-with? "/bin/tern")) (tern-reg (str run-dir "/tern") pid))})]
                    :when r]
               (assoc r :pid pid :start (start-ticks (read-proc (str d "/stat"))))))
         newest (when (some #(str/starts-with? (:id %) "acp:") found) (last-event db))]
     (mapv #(cond-> % (and newest (str/starts-with? (:id %) "acp:")) (assoc :seq newest)) found))))

(declare problems)

(defn await-problems [before & [ms]]
  (let [deadline (+ (System/currentTimeMillis) (or ms 30000))]
    (loop []
      (let [after (snapshot)
            ;; varv records a finish before it ends the session, so a record read after the processes explains each gone one.
            bad (problems before after (finished-sessions before))]
        (if (and (seq bad) (< (System/currentTimeMillis) deadline))
          (do (Thread/sleep 1000) (recur))
          bad)))))

(defn report! [before bad]
  (if (seq bad)
    (binding [*out* *err*]
      (println "survive: this run took down work in progress:")
      (doseq [l bad] (println (str "  " l)))
      false)
    (do (println (str "survive: none of the " (count before) " processes of the work in progress was lost"))
        true)))

(defn problems
  "What of BEFORE is missing from AFTER, but for the sessions whose ids FINISHED holds."
  [before after finished]
  (let [alive (set (map (juxt :pid :start) after))
        ids (set (map :id after))]
    (vec (distinct
          (for [p before
                :when (if (:may-restart p) (not (ids (:id p))) (not (alive [(:pid p) (:start p)])))
                :when (not (finished (:id p)))]
            (str (:label p) " (pid " (:pid p) ") "
                 (if (:may-restart p) "is not running" "was stopped or restarted")))))))
