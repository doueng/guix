;; What must outlive make home and make switch (T292): the bbh super-agent (its
;; controller, the host of the Router and Workers, its Emacs, the Router and each
;; Worker session), the session's Rex server, each Tern (the bbh Inbox) and
;; keyway. snapshot reads them from /proc; problems compares two snapshots.
;; desktop/build/switch/survive.bb is its command line.
(ns survivors
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [stale]))

(defn- pair? [argv a b] (boolean (some #(= [a b] %) (partition 2 1 argv))))

(defn role
  "What a process of ARGV and EXE is to the person's work, or nil: {:id :label
  :may-restart}. One that may restart has to run again afterwards; the rest
  must keep their process. bbh-super restarts itself once idle, the controller
  restarts the Router once idle (stale refresh asks both), and keyway's
  service may take a new build. Arguments are matched one by one, never argv
  as a whole, since agent prompts quote every program name."
  [{:keys [argv exe]}]
  (let [base (some-> (first argv) (str/replace #".*/" ""))
        id-arg (fn [] (second (drop-while #(not= "--id" %) argv)))]
    (cond (pair? argv "super" "serve") {:id "bbh-super" :label "bbh controller (bbh-super)" :may-restart true}
          (pair? argv "super" "host") {:id "bbh-host" :label "bbh host (bbh-host: Router and Workers)"}
          (and (re-find #"^\.?emacs" (or base "")) (some #{"--fg-daemon=bbh-super"} argv))
          {:id "bbh-emacs" :label "bbh Emacs (bbh-emacs)"}
          (and (pair? argv "bbh.main" "acp") (= "router" (id-arg))) {:id "router" :label "bbh Router session" :may-restart true}
          (pair? argv "bbh.main" "acp") {:id (str "acp:" (id-arg)) :label (str "bbh session " (id-arg))}
          (= "Rex server" (stale/env-holder argv)) {:id "rex-server" :label "Rex server"}
          (some-> exe (str/ends-with? "/bin/tern")) {:id "tern" :label "Tern (bbh Inbox)"}
          (and (= "keyway" base) (= "run" (second argv))) {:id "keyway" :label "keyway" :may-restart true})))

(defn- read-proc [path]
  (try (String. (java.nio.file.Files/readAllBytes (fs/path path))) (catch Exception _ nil)))

(defn- start-ticks
  "Field 22 of /proc/PID/stat, so a reused pid is no survivor."
  [stat]
  (some-> stat (str/replace #"^.*\) " "") (str/split #" ") (nth 19 nil)))

(defn snapshot
  "[{:pid :start :id :label :may-restart}] of the processes that matter, from
  the /proc under ROOT (\"/\" by default)."
  ([] (snapshot "/"))
  ([root]
   (vec (for [d (fs/list-dir (fs/path root "proc"))
              :let [pid (parse-long (str (fs/file-name d)))]
              :when pid
              :let [argv (some-> (read-proc (str d "/cmdline")) (str/split #"\x00") (->> (remove str/blank?) vec))]
              :when (seq argv)
              :let [exe (try (str (fs/read-link (str d "/exe"))) (catch Exception _ nil))
                    r (role {:argv argv :exe exe})]
              :when r]
          (assoc r :pid pid :start (start-ticks (read-proc (str d "/stat"))))))))

(declare problems)

(defn await-problems
  "problems of BEFORE against what runs now, waiting up to MS (30 s) for a
  controller, Router or keyway that is restarting."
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
      (println "  (a bbh session that finished its work by itself during the run is no fault)")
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
