(ns utkik.connector
  "The connector boundary: one registry entry per :source. A connector is a
  map, and every key but :source is optional:

    :source     the keyword its threads carry (:local, :varv, :agy, ...)
    :dispatch   (fn [ctx decision] commands) carries an owner decision out
    :prepare-thread (fn [ctx args] args') does a new thread's I/O, such as
                starting the session at its source, before :new-thread runs
                under the store lock, and returns the args :new-thread gets
    :new-thread (fn [state args] commands) creates a thread of this source
    :fork-thread (fn [ctx thread args] args') copies THREAD's session at its
                source, and returns the args :new-thread gets for the copy
    :attachments true when :dispatch takes a decision's :attachments itself;
                any other connector gets their paths at the end of :text
    :start      (fn [ctx] handle) starts a background connector
    :stop       (fn [handle]) stops it
    :quota      (fn [handle]) the provider's live quota as last read, without
                asking now: {:at epoch-ms :pools utkik.conn.agy-server/parse-usage's}
                or {:at epoch-ms :error text}, nil before the first reading
    :down       (fn [handle]) why it could not take new work now, as text, or nil

  A decision is {:action :send|:approve|:accept|:defer|:dismiss|:note|:cancel|:archive|:reopen|:open
  :thread id :card card :text str :attachments [absolute path] :draft map
  :jump map :request-id str}. A decision whose outcome utkik does not know,
  after a crash or a timeout, is dispatched again with the same :request-id, by
  which a source can tell that it carried it out before. It reaches a
  connector only after utkik.core validated it and the store committed it.
  :dispatch and :new-thread return inbound commands, such as
  {:command :resolve-card! :args {...}}, which the daemon runs. ctx is
  {:call (fn [command args] response) :options {source map} :handles atom}:
  :call is an in-process request to the daemon, :options each connector's
  own settings (utkik.server/start! :connector-opts), :handles an atom of
  {source handle} for the connectors that started.
  A source with no :dispatch only gets its decisions recorded as events, which
  a script can follow with :wait."
  (:require [clojure.string :as str]))

(defonce ^:private registry (atom {}))

(defn register!
  [c]
  (when-not (keyword? (:source c)) (throw (ex-info "a connector needs a :source keyword" {:connector c})))
  (swap! registry assoc (:source c) c)
  c)

(defn unregister! [source] (swap! registry dissoc source) nil)

(defn connector [source] (get @registry (some-> source keyword)))

(defn sources [] (sort (keys @registry)))

(defn text-with-paths
  [text attachments]
  (str/join "\n" (cons text (map #(str "Attached file: " %) attachments))))

(defn dispatch!
  "Carries DECISION out through the connector of SOURCE. Returns the inbound
  commands it answers with ([] when SOURCE has no :dispatch)."
  [source ctx {:keys [attachments] :as decision}]
  (let [{f :dispatch takes-files :attachments} (connector source)]
    (if f
      (vec (f ctx (cond-> decision
                    (and (seq attachments) (not takes-files))
                    (-> (dissoc :attachments) (update :text text-with-paths attachments)))))
      [])))

(defn prepare-thread
  "ARGS for SOURCE's :new-thread after its :prepare-thread, or ARGS as they
  are when it has none. It runs outside the store lock, so a slow source
  holds up only this request."
  [source ctx args]
  (if-let [f (:prepare-thread (connector source))]
    (f ctx args)
    args))

(defn new-thread
  "The commands that create a thread of SOURCE from ARGS against STATE.
  Refuses a source whose connector cannot create threads."
  [source state args]
  (if-let [f (:new-thread (connector source))]
    (vec (f state args))
    (throw (ex-info (str "source " (pr-str source) " cannot create threads here")
                    {:error :unsupported :source source}))))

(defn fork-thread
  "The :new-thread args for a copy of THREAD (a :thread read), made at its
  source with ARGS. Runs outside the store lock, as prepare-thread does."
  [ctx {:keys [source] :as thread} args]
  (if-let [f (:fork-thread (connector source))]
    (f ctx thread args)
    (throw (ex-info (str "source " (pr-str source) " cannot fork threads")
                    {:error :unsupported :source source}))))

(defn parse-sources
  "A set of source keywords from X: a comma-separated string (UTKIK_CONNECTORS,
  \"local,varv\") or a collection of keywords or strings. nil for nil."
  [x]
  (cond (nil? x) nil
        (string? x) (set (map keyword (remove str/blank? (map str/trim (str/split x #",")))))
        :else (set (map keyword x))))

(defn start-connectors!
  "Starts every registered connector that has a :start, only those in
  ENABLED when given. Returns {source handle}. One that throws is reported
  and skipped."
  ([ctx] (start-connectors! ctx nil))
  ([ctx enabled]
   (into {}
         (for [{:keys [source start]} (vals @registry)
               :when (and start (or (nil? enabled) (contains? enabled source)))
               :let [h (try (start ctx)
                            (catch Exception e
                              (binding [*out* *err*] (println "utkik: connector" source "failed to start:" (ex-message e)))
                              ::failed))]
               :when (not= ::failed h)]
           [source h]))))

(defn down-reason
  "Why connector SOURCE could not take new work now, or nil when it can."
  [ctx source]
  (let [h (get @(:handles ctx) source)
        f (:down (connector source))]
    (cond (nil? h) (str (name source) " is not running")
          f (f h))))

(defn quota
  [ctx]
  (some (fn [[source h]] (when-let [f (:quota (connector source))] (f h))) @(:handles ctx)))

(defn stop-connectors!
  [handles]
  (doseq [[source h] handles
          :let [stop (:stop (connector source))]
          :when stop]
    (try (stop h)
         (catch Exception e
           (binding [*out* *err*] (println "utkik: connector" source "failed to stop:" (ex-message e))))))
  nil)
