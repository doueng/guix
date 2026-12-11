;; What must outlive make home and make switch (T292): the varv super-agent (its
;; controller, the host of the Router and Workers, the Router and each
;; Worker session), the session's Rex server, each Tern the person edits in and
;; roder. snapshot reads them from /proc; problems compares two snapshots.
;; varv's views in Tern (the Inbox, its pair pane, the popup, a Worker's view)
;; are not work in progress: their state lives in varv and they reattach, so
;; one closing during a switch is no fault (T433).
;; desktop/build/switch/survive.bb is its command line.
(ns survivors
  (:require [babashka.fs :as fs]
            [babashka.process :as process]
            [clojure.string :as str]
            [stale]))

(defn- pair? [argv a b] (boolean (some #(= [a b] %) (partition 2 1 argv))))

(defn role
  "What a process of ARGV and EXE is to the person's work, or nil: {:id :label
  :may-restart}. A Tern's TERN is its registration and TERN-INIT the person's
  init.clj. One that may restart has to run again afterwards; the rest
  must keep their process. varv-super restarts itself once idle, the controller
  restarts the Router once idle (stale refresh asks both), and roder's
  service may take a new build. Arguments are matched one by one, never argv
  as a whole, since agent prompts quote every program name."
  [{:keys [argv exe tern tern-init]}]
  (let [base (some-> (first argv) (str/replace #".*/" ""))
        id-arg (fn [] (second (drop-while #(not= "--id" %) argv)))]
    (cond (pair? argv "super" "serve") {:id "varv-super" :label "varv controller (varv-super)" :may-restart true}
          (pair? argv "super" "host") {:id "varv-host" :label "varv host (varv-host: Router and Workers)"}
          (and (pair? argv "varv.main" "acp") (= "router" (id-arg))) {:id "router" :label "varv Router session" :may-restart true}
          (pair? argv "varv.main" "acp") {:id (str "acp:" (id-arg)) :label (str "varv session " (id-arg))}
          (= "Rex server" (stale/env-holder argv)) {:id "rex-server" :label "Rex server"}
          (some-> exe (str/ends-with? "/bin/tern"))
          ;; TERN: its registration, PID.edn (T252). A varv view sets :varv,
          ;; a pair's bottom pane runs --attach, and a test's Tern reads
          ;; another init.clj than the person's TERN-INIT; none holds work.
          (when-not (or (some #{"--attach"} argv) (:varv tern)
                        (and (:init tern) tern-init (not= tern-init (:init tern))))
            {:id "tern" :label "Tern"})
          (and (= "roder" base) (= "run" (second argv))) {:id "roder" :label "roder" :may-restart true})))

(defn- read-proc [path]
  (try (String. (java.nio.file.Files/readAllBytes (fs/path path))) (catch Exception _ nil)))

(defn- start-ticks
  "Field 22 of /proc/PID/stat, so a reused pid is no survivor."
  [stat]
  (some-> stat (str/replace #"^.*\) " "") (str/split #" ") (nth 19 nil)))

(defn- tern-reg [dir pid]
  (try (let [m (read-string (slurp (str dir "/" pid ".edn")))] (when (= pid (:pid m)) m))
       (catch Exception _ nil)))

(defn- runtime-dir []
  (or (System/getenv "XDG_RUNTIME_DIR") (str "/run/user/" (str/trim (:out (process/sh "id" "-u"))))))

(defn- config-home []
  (or (not-empty (System/getenv "XDG_CONFIG_HOME")) (str (System/getProperty "user.home") "/.config")))

(defn snapshot
  "[{:pid :start :id :label :may-restart}] of the processes that matter, from
  the /proc under ROOT (\"/\" by default). Tern's registrations are read from
  TERN-DIR and the person's Tern config is TERN-INIT (defaults: the session's)."
  ([] (snapshot "/"))
  ([root] (snapshot root {:tern-dir (str (runtime-dir) "/tern") :tern-init (str (config-home) "/tern/init.clj")}))
  ([root {:keys [tern-dir tern-init]}]
   (vec (for [d (fs/list-dir (fs/path root "proc"))
              :let [pid (parse-long (str (fs/file-name d)))]
              :when pid
              :let [argv (some-> (read-proc (str d "/cmdline")) (str/split #"\x00") (->> (remove str/blank?) vec))]
              :when (seq argv)
              :let [exe (try (str (fs/read-link (str d "/exe"))) (catch Exception _ nil))
                    r (role {:argv argv :exe exe :tern-init tern-init
                              :tern (when (some-> exe (str/ends-with? "/bin/tern")) (tern-reg tern-dir pid))})]
              :when r]
          (assoc r :pid pid :start (start-ticks (read-proc (str d "/stat"))))))))

(declare problems)

(defn await-problems
  "problems of BEFORE against what runs now, waiting up to MS (30 s) for a
  controller, Router or roder that is restarting."
  [before & [ms]]
  (let [deadline (+ (System/currentTimeMillis) (or ms 30000))]
    (loop []
      (let [bad (problems before (snapshot))]
        (if (and (seq bad) (< (System/currentTimeMillis) deadline))
          (do (Thread/sleep 1000) (recur))
          bad)))))

(defn report!
  "Print BAD, the problems of BEFORE, or that every process still runs; return
  whether nothing went down."
  [before bad]
  (if (seq bad)
    (binding [*out* *err*]
      (println "survive: this run took down work in progress:")
      (doseq [l bad] (println (str "  " l)))
      (println "  (a varv session that finished its work by itself during the run is no fault)")
      false)
    (do (println (str "survive: all " (count before) " processes of the work in progress still run"))
        true)))

(defn problems
  "Lines saying what in BEFORE AFTER lost: a process that must keep running
  and did not, or a kind that may restart and has none running now."
  [before after]
  (let [alive (set (map (juxt :pid :start) after))
        ids (set (map :id after))]
    (vec (distinct
          (for [p before
                :when (if (:may-restart p) (not (ids (:id p))) (not (alive [(:pid p) (:start p)])))]
            (str (:label p) " (pid " (:pid p) ") "
                 (if (:may-restart p) "is not running" "was stopped or restarted")))))))
