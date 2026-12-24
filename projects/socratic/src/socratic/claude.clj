(ns socratic.claude
  "Claude Code as the tutor's model, run the way bbh runs it: one long-lived
  `claude -p` per session with stream-json in and out, no tools, on the
  user's own Claude login. A process idle for ten minutes is ended; the next
  turn resumes its session from disk."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str])
  (:import [java.util.concurrent LinkedBlockingQueue TimeUnit]))

(defonce ^:private procs (atom {}))

(def idle-ms (* 10 60 1000))

(defonce ^{:doc "The command to run instead of claude, for tests: a vector."} program (atom nil))

(defn- command [{:keys [model system-file session-id resume?]}]
  (concat (or @program [(or (System/getenv "SOCRATIC_CLAUDE") "claude")])
          ["-p" "--input-format" "stream-json" "--output-format" "stream-json"
           "--verbose" "--include-partial-messages"
           "--tools" "" "--strict-mcp-config" "--setting-sources" ""
           "--system-prompt-snapshot" "off" "--system-prompt-file" system-file
           "--model" model]
          (if resume? ["--resume" session-id] ["--session-id" session-id])))

(defn- start! [opts dir]
  (fs/create-dirs dir)
  (let [proc (apply p/process {:dir (str dir) :err :string
                               :extra-env {"DISABLE_AUTOUPDATER" "1" "DISABLE_AUTO_COMPACT" "1"}}
                    (command opts))
        queue (LinkedBlockingQueue.)]
    (future
      (try
        (doseq [line (line-seq (io/reader (:out proc)))]
          (.put queue (try (json/parse-string line true) (catch Exception _ {:type "unparsed" :line line}))))
        (catch Exception _ nil)
        (finally (.put queue {:type ::exit}))))
    {:proc proc :in (io/writer (:in proc)) :queue queue :opts opts :last (System/currentTimeMillis)
     :lock (Object.)}))

(defn stop! [sid]
  (when-let [{:keys [proc]} (get @procs sid)]
    (swap! procs dissoc sid)
    (p/destroy-tree proc)))

(defn running? [sid] (some-> (get @procs sid) :proc p/alive?))

(defn ensure!
  "A live process for session SID, started with OPTS when there is none:
  {:model :system-file :session-id :resume? :dir}."
  [sid opts]
  (locking procs
    (let [cur (get @procs sid)]
      (if (and cur (p/alive? (:proc cur)) (= (dissoc (:opts cur) :resume?) (dissoc opts :resume?)))
        cur
        (do (when cur (stop! sid))
            (let [c (start! opts (:dir opts))]
              (swap! procs assoc sid c)
              c))))))

(defn- send-user! [^java.io.Writer w text]
  (.write w (str (json/generate-string {:type "user" :message {:role "user" :content [{:type "text" :text text}]}}) "\n"))
  (.flush w))

(defn turn!
  "Send TEXT to session SID and block until the reply ends. ON-TEXT gets the
  reply so far after each delta. Returns {:text} or {:error}."
  [sid opts text on-text & {:keys [timeout-ms] :or {timeout-ms 240000}}]
  (let [c (ensure! sid opts)]
    (locking (:lock c)
      (swap! procs assoc-in [sid :last] (System/currentTimeMillis))
      (try (send-user! (:in c) text)
           (catch Exception e (stop! sid) (throw (ex-info "claude is not running" {:cause (ex-message e)}))))
      (let [deadline (+ (System/currentTimeMillis) timeout-ms)
            sb (StringBuilder.)]
        (loop []
          (let [left (- deadline (System/currentTimeMillis))
                m (when (pos? left) (.poll ^LinkedBlockingQueue (:queue c) left TimeUnit/MILLISECONDS))]
            (cond
              (nil? m) (do (stop! sid) {:error "The tutor took too long to answer."})
              (= ::exit (:type m)) (do (swap! procs dissoc sid)
                                       {:error (str "The tutor stopped: "
                                                    (let [e (str/trim (str (some-> (:proc c) deref :err)))]
                                                      (if (seq e) (subs e 0 (min 300 (count e))) "no message")))})
              (= "text_delta" (get-in m [:event :delta :type]))
              (do (.append sb (get-in m [:event :delta :text])) (on-text (str sb)) (recur))
              (= "result" (:type m))
              (do (swap! procs assoc-in [sid :last] (System/currentTimeMillis))
                  (if (:is_error m)
                    {:error (str "The tutor failed: " (or (:result m) (:subtype m)))}
                    {:text (let [t (str sb)] (if (seq t) t (str (:result m))))}))
              :else (recur))))))))

(defn reap!
  "End processes idle longer than idle-ms."
  []
  (let [now (System/currentTimeMillis)]
    (doseq [[sid {:keys [last]}] @procs
            :when (> (- now last) idle-ms)]
      (stop! sid))))

(defn stop-all! [] (doseq [sid (keys @procs)] (stop! sid)))
