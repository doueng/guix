(ns varv.super.voice
  "Spoken input shares the Inbox's selection and versioned drafts. No paste."
  (:require [varv.sysenv :as sysenv]
            [varv.utkik-client :as utkik]
            [varv.super.client :as client] [varv.super.model :as model]
            [varv.super.pane :as pane] [babashka.fs :as fs] [babashka.process :as p] [clojure.string :as str]))

(defn- call! [request]
  (let [{:keys [ok error message] :as response} (client/call! request)]
    (when error (throw (ex-info (or message (name error)) response)))
    ok))

(defn- infer-project-name [text projects]
  (let [s (str/lower-case (str text))
        names (remove #(= "guix" %) (map name (keys projects)))]
    (or (some (fn [p]
                (when (re-find (re-pattern (str "(?:^|[^a-z0-9-])" (java.util.regex.Pattern/quote p) "(?:$|[^a-z0-9-])")) s)
                  p))
              names)
        "guix")))

(defn- capture-direct!
  "When varv's Router is disabled, capture spoken input directly as a Proofroom
  Thread + Worker in super.db (no utkik daemon required)."
  [origin text]
  (let [projects (try (:ok (client/call! {:command :projects :args {}})) (catch Exception _ {}))
        project (infer-project-name text projects)
        title (let [l (str/trim (or (first (str/split-lines (str text))) ""))]
                (if (> (count l) 96) (str (subs l 0 93) "…") l))
        tid (call! {:command :thread! :args {:title title}})
        wid (call! {:command :start-worker!
                    :args {:thread tid :workflow :change :project project
                           :brief (str "[" (name origin) "] " text)}})]
    {:to :proofroom :thread tid :worker wid :project project}))

(defn- say-or-ingest!
  [origin text]
  (try
    (call! {:command :say! :args {:origin origin :text text}})
    (catch clojure.lang.ExceptionInfo e
      (let [err (:error (ex-data e))
            [handle] (model/parse-handle text)]
        (if (or (= :router-disabled err) (and (nil? handle) (= :down err)))
          (capture-direct! origin text)
          (throw e))))))

(defn- plain
  [s]
  (-> (str/lower-case (str s)) (str/replace #"[^\p{L}\p{N}\s]" " ") (str/replace #"\s+" " ") str/trim))

(defn- pick-number
  [ask words]
  (let [options (map-indexed vector (:options ask))
        [_ n] (re-matches #"(?:option|pick) (one|two|three|four|[1-9][0-9]*)" words)]
    (cond n (or ({"one" 1 "two" 2 "three" 3 "four" 4} n) (parse-long n) 0)
          (#{"recommended" "the recommended one"} words)
          (or (some (fn [[i o]] (when (= (:recommended ask) (:id o)) (inc i))) options) 0)
          :else (some (fn [[i o]] (when (= words (plain (:label o))) (inc i))) options))))

(defn resolve-target
  "Which thread spoken TEXT is for, and its words: the thread its handle
  names, else, only for TARGET :selected, the thread the Inbox cursor
  SELECTED ({:thread :ask :at}) in the minute before NOW, so a cursor resting
  on a row cannot redirect what you say. {:text :handle :thread :words}."
  [text {:keys [selected now target]}]
  (let [text (str/trim (str text))
        [handle rest] (model/parse-handle text)
        age (- now (or (:at selected) 0))]
    {:text text :handle handle
     :thread (or handle (when (and (= :selected target) (<= 0 age 60000)) (:thread selected)))
     :words (plain (if handle rest text))}))

(defn interpret
  "What to do for TARGET (from resolve-target) given VIEW, its thread as the
  controller shows it (nil when there is none), and SELECTED, the Inbox
  cursor. {:do [effect ...] :result r} or {:refuse message :data {...}}. An
  effect is [:pick thread n ask-id], [:send thread] or [:say text]. Voice
  never approves: not with words, and no pick on an action or review ask."
  [{:keys [text handle thread words]} view selected]
  (let [[_ pick-words] (re-matches #"(.*?)\s*(?:and )?send" words)
        send? (some? pick-words)
        pick-words (if send? pick-words words)
        open (sort-by :seq (filter #(= :open (:state %)) (:asks view)))
        ask (or (when (= thread (:thread selected)) (some #(when (= (:ask selected) (:id %)) %) open)) (last open))
        n (when (and thread (seq pick-words)) (pick-number ask pick-words))
        refuse (fn [message data] {:refuse message :data data})]
    (cond
      (and handle (nil? view)) (refuse "No such thread" {:thread handle})
      (and thread (re-matches #"(?:i )?approved?(?: .*)?" words))
      (refuse "Voice cannot approve; press A in the inbox or tap Approve" {:thread thread})

      (and thread n)
      (cond (or (nil? ask) (#{:action :review} (:kind ask))) (refuse "Voice cannot approve action or review asks" {:thread thread})
            (not (<= 1 n (count (:options ask)))) (refuse "No such option" {:thread thread})
            :else {:do (cond-> [[:pick thread n (:id ask)]] send? (conj [:send thread]))
                   :result (cond-> {:thread thread :draft true :option n} send? (assoc :sent true))})

      (and thread send? (str/blank? pick-words))
      {:do [[:send thread]] :result {:thread thread :sent true}}

      :else {:do [[:say (if (and thread (not handle)) (str thread " " text) text)]]})))

(defn send-refusal
  "Why VIEW's draft may not be sent by voice, or nil: there is none, or it
  picks or answers an action or review ask, which needs the keyboard, as
  voice never approves."
  [{:keys [draft asks]}]
  (if-let [kind (some #(when (and (#{:action :review} (:kind %))
                                  (or (contains? (:picks draft) (:id %))
                                      (contains? (:answers draft) (:id %))))
                         (:kind %))
                      asks)]
    (str (str/capitalize (name kind)) " asks require keyboard confirmation")
    (when-not draft "No draft to send")))

(defn- send-draft!
  [thread]
  (when-let [why (send-refusal (call! {:command :thread :args {:id thread}}))]
    (throw (ex-info why {:thread thread})))
  (pane/send! thread))

(defn submit!
  "Act on one spoken utterance TEXT for the thread it names: pick an option,
  send the draft, or both in one breath (\"option two, send\"); anything else
  is a message. With no spoken handle the message goes to the Router. Only
  TARGET :selected uses the thread your Inbox cursor selected in the last
  minute; resolve-target and interpret decide, this performs."
  [text & {:keys [target] :or {target :router}}]
  (when-not (str/blank? text)
    (pane/with-state-lock!
      (fn []
        (let [{:keys [selected]} (pane/client-state)
              tgt (resolve-target text {:selected selected :now (System/currentTimeMillis) :target target})
              view (when (:thread tgt) (call! {:command :thread :args {:id (:thread tgt)}}))
              {:keys [refuse data result] effects :do} (interpret tgt view selected)]
          (when refuse (throw (ex-info refuse data)))
          (reduce (fn [r [kind & xs]]
                    (case kind
                      :pick (let [[thread n ask] xs] (pane/pick! thread n :ask ask) r)
                      :send (do (send-draft! (first xs)) r)
                      :say (say-or-ingest! :voice (first xs))))
                  result effects))))))

(defn eko!
  "Dictation runs on eko (T446), with nothing resident: dictation start,
  stop --print (exit 4 when nothing was said)."
  [& args]
  (apply p/shell {:out :string :err :string :continue true} "eko" args))

(defn stop! [& {:keys [target]}]
  (let [{:keys [exit out err]} (eko! "dictation" "stop" "--print")]
    (case exit
      0 (submit! out :target target)
      4 {:silence true}
      (throw (ex-info (str "eko failed: " err) {:exit exit})))))

(defn- say-dir []
  (str (fs/path (or (sysenv/getenv "XDG_RUNTIME_DIR") (str (fs/temp-dir))) "varv-say")))

(defn request-stop!
  "End dictation TAKE: leave a stop request for the process recording it,
  which stops eko only after its own start returned. segel runs the press
  and the release as two processes, and on a quick tap the release can run
  first."
  [take & {:keys [dir] :or {dir (say-dir)}}]
  (fs/create-dirs dir)
  (spit (str (fs/path dir (str (fs/file-name take) ".stop"))) "")
  {:stopping take})

(defn take!
  "Record dictation TAKE: start eko, wait for its stop request, then stop and
  submit what was said. Requests older than a day are left from takes whose
  start failed, and are removed."
  [take & {:keys [dir poll-ms wait-ms target] :or {dir (say-dir) poll-ms 20 wait-ms 600000}}]
  (fs/create-dirs dir)
  (doseq [old (fs/glob dir "*.stop")
          :when (< (.toMillis (fs/last-modified-time old)) (- (System/currentTimeMillis) 86400000))]
    (fs/delete-if-exists old))
  (let [stop-file (fs/path dir (str (fs/file-name take) ".stop"))
        {:keys [exit err]} (eko! "dictation" "start")]
    (when-not (zero? exit)
      (fs/delete-if-exists stop-file)
      (throw (ex-info err {:exit exit})))
    (loop [waited 0]
      (when (and (not (fs/exists? stop-file)) (< waited wait-ms))
        (Thread/sleep (long poll-ms))
        (recur (+ waited poll-ms))))
    (fs/delete-if-exists stop-file)
    (stop! :target target)))

(defn typed!
  "Typed TEXT from FROM, a say! origin such as :rex: a message to the thread
  it names, else the Router (or utkik when varv's Router is disabled), with
  none of the spoken-word handling."
  [from text]
  (when-not (str/blank? text)
    (say-or-ingest! from (str/trim text))))

(defn -main
  "varv say [--selected] start|stop [TAKE] | TEXT, or varv say
  --from ORIGIN TEXT for typed text, such as rexmux's. Words go to the thread
  they name or the Router; --selected acts on the Inbox selection instead."
  [& args]
  (try
    (let [target (when (some #{"--selected"} args) :selected)
          args (remove #{"--selected"} args)
          [flag from & typed] args]
      (prn (case (if (= "--from" flag) "--from" (first args))
             "--from" (typed! (keyword from) (str/join " " typed))
             "start" (if-let [take (second args)]
                       (take! take :target target)
                       (let [{:keys [exit err]} (eko! "dictation" "start")]
                         (when-not (zero? exit) (throw (ex-info err {:exit exit}))) {:recording true}))
             "stop" (if-let [take (second args)] (request-stop! take) (stop! :target target))
             (submit! (if (seq args) (str/join " " args) (slurp *in*)) :target target))))
    (catch Exception e
      (binding [*out* *err*] (println "varv say:" (ex-message e)))
      (System/exit 1))))
