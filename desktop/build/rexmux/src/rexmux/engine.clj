(ns rexmux.engine
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [rexmux.agents :as agents]
            [rexmux.commands :as commands]
            [rexmux.registry :as reg]
            [rexmux.rex :as rex]))

(defn config-path []
  (or (System/getenv "REXMUX_CONFIG")
      (str (fs/path (or (System/getenv "XDG_CONFIG_HOME") (fs/path (System/getProperty "user.home") ".config")) "brygga" "config.edn"))))

(def default-config
  {:servers [{:label "local" :address nil}]
   :leader-file nil
   :leader-prefix nil
   :term-nav false
   :extensions-dir nil})

(defn- expand-home [p] (if (and (string? p) (str/starts-with? p "~/")) (str (fs/path (fs/home) (subs p 2))) p))

(defn read-config [path]
  (-> (merge default-config (when (and path (fs/exists? path)) (edn/read-string (slurp path))))
      (update :leader-file expand-home)
      (update :extensions-dir expand-home)))

(defn load-extensions [dir]
  (if (and dir (fs/directory? dir))
    (reduce (fn [{:keys [cmds errors]} f]
              (try {:cmds (into cmds (let [v (load-file (str f))] (when (vector? v) v))) :errors errors}
                   (catch Exception e {:cmds cmds :errors (conj errors (str (fs/file-name f) ": " (ex-message e)))})))
            {:cmds [] :errors []} (sort (map str (fs/glob dir "*.clj"))))
    {:cmds [] :errors []}))

(defn build-registry [help config]
  (let [leader (when-let [f (:leader-file config)] (when (fs/exists? f) (edn/read-string (slurp f))))
        ext (load-extensions (:extensions-dir config))]
    {:registry (reg/merge-sources (reg/api-commands help)
                                  (reg/leader-commands leader (:leader-prefix config))
                                  commands/all
                                  (when (:term-nav config) commands/term-nav-commands)
                                  (:extra-commands config)
                                  (:cmds ext))
     :errors (:errors ext)}))

(defn initial-state [config]
  {:ctx {} :config config
   :servers (:servers config) :agents agents/empty-state :registry {} :enabled nil})

(def local-ops #{:spawn :notify :workspace/create})

(defn- enabled-ids [registry ctx]
  (set (keep #(when (reg/enabled? % ctx) (:id %)) (vals registry))))

(defn catalogue-msg [state]
  (let [{:keys [layer actions]} (reg/keymap-layer (:registry state))]
    {:op :commands/changed
     :commands (reg/catalogue (:registry state) (:ctx state))
     :keymap layer :actions actions
     :conflicts (reg/key-conflicts (:registry state))}))

(defn agents-msg [state]
  {:op :agents :rows (agents/listing (:agents state)) :attention (mapv :block (agents/attention (:agents state)))})

(defn- world [state io]
  {:agents (:agents state) :servers (:servers state) :registry (:registry state)
   :rex (:rex io)})

(defn- with-ctx [state ctx]
  (let [old (:block-id (:ctx state))
        blk (:block-id ctx)]
    (cond-> (assoc state :ctx ctx)
      (and blk (not= old blk)) (update :agents agents/focused blk))))

(defn- run-command [state io {:keys [id command args ctx]}]
  (let [ctx (or ctx (:ctx state))
        cid (if (keyword? command) command (keyword (str/replace (str command) #"^:" "")))
        res (reg/invoke (:registry state) (assoc ctx :world (world state io)) cid args)
        own? #(#{:engine/reload :spawn :workspace/create} (first %))
        reload? (some #(= :engine/reload (first %)) (:effects res))
        ops (vec (for [[kind spec] (:effects res) :when (#{:spawn :workspace/create} kind)] (assoc spec :op kind :for id)))
        res (cond-> res (some own? (:effects res)) (update :effects (fn [es] (vec (remove own? es)))))]
    {:reply (when-not (some #(= :workspace/create (:op %)) ops) (merge {:op :reply :id id} res))
     :reload? reload? :spawns ops}))

(defn attention-notes [ctx before after]
  (let [old (set (map :block (agents/attention before)))]
    (vec (for [{:keys [block state app msg] :as row} (agents/attention after)
               :when (and (not (old block)) (not= block (:block-id ctx)))]
           {:op :notify
            :summary (str (or app "agent") " " ({"blocked" "needs you" "error" "failed" "done" "is done"} state state))
            :body (str (when-not (str/blank? msg) (str msg "\n")) "Alt+Space u goes there: " (agents/line row))}))))

(defn- try-help [io state]
  (try ((:load-help io) (first (:servers state)))
       (catch Exception e
         (when-let [log (:log io)] (log (str "rex api list failed, retrying later: " (ex-message e))))
         nil)))

(defn- retry-help [state io]
  (if-not (:help-missing state)
    [state []]
    (if-let [help (try-help io state)]
      (let [{:keys [registry]} (build-registry help (:config state))
            s (-> state (assoc :registry registry) (dissoc :help-missing))
            s (assoc s :enabled (enabled-ids registry (:ctx s)))]
        [s [(catalogue-msg s)]])
      [state []])))

(defn deliver [state io msg]
  (let [[state early] (if (= :hello (:op msg)) [state []] (retry-help state io))
        [state msgs]
        (case (:op msg)
         :hello (let [help (try-help io state)
                           {:keys [registry errors]} (build-registry help (:config state))
                                    synced (reduce agents/report agents/empty-state (when-let [f (:resync io)] (f)))
                                    s (cond-> (assoc state :registry registry :client-id (:client-id msg) :ctx (or (:ctx msg) {})
                                                     :agents synced)
                                        (nil? help) (assoc :help-missing true)
                                        help (dissoc :help-missing))
                                s (assoc s :enabled (enabled-ids registry (:ctx s)))]
                     [s (concat [(catalogue-msg s) (agents-msg s)]
                                (for [e errors] {:op :log :level :error :text e}))])
          :context (let [s (with-ctx state (:ctx msg))
                         en (enabled-ids (:registry s) (:ctx s))
                         changed? (not= en (:enabled state))
                         s (assoc s :enabled en)]
                     [s (cond-> [] changed? (conj (catalogue-msg s))
                                (not= (:agents s) (:agents state)) (conj (agents-msg s)))])
          :commands/invoke (let [{:keys [reply reload? spawns]} (run-command state io msg)]
                             (if reload?
                               (let [{:keys [registry errors]} (build-registry ((:load-help io) (first (:servers state))) (:config state))
                                     s (assoc state :registry registry)]
                                 [s (concat spawns
                                            [(update reply :effects (fnil conj []) [:ui/message "Reloaded commands and keys."])
                                             (catalogue-msg s)]
                                            (for [e errors] {:op :log :level :error :text e}))])
                               [state (cond-> spawns reply (conj reply))]))
          :workspace/created [state [(if (:error msg)
                                       {:op :reply :id (:for msg) :error (:error msg)}
                                       {:op :reply :id (:for msg) :effects (commands/workspace-window msg)})]]
          :rex/event (let [r (agents/from-event (:event msg))
                           a (:agents state)
                           a2 (cond (nil? r) a
                                    (:closed r) (agents/block-closed a (:block r))
                                    :else (agents/report a (assoc r :server (:server msg))))
                           s (assoc state :agents a2)]
                       [s (cond-> (attention-notes (:ctx state) a a2) (not= a a2) (conj (agents-msg s)))])
          :eval [state [{:op :reply :id (:id msg)
                         :value (try (pr-str (load-string (:code msg))) (catch Exception e (str "error: " (ex-message e))))}]]
          :ping [state [{:op :pong :id (:id msg)}]]
          [state [{:op :log :level :warn :text (str "unknown op " (:op msg))}]])]
    [state (into early msgs)]))

(defn handle [state io msg]
  (deliver state io msg))

(defn spawn-env [env address path]
  (cond-> (assoc env "PATH" (str (when-not (str/blank? path) (str path ":")) commands/bin-dir))
    address (assoc "REX_SERVER" address)))

;; JVM ProcessBuilder resolves bare executables on parent PATH, not child env PATH.
(defn resolve-argv [[program & args :as argv] env]
  (if-let [found (and (not (str/includes? program "/"))
                      (fs/which program {:paths (str/split (get env "PATH" "") #":")}))]
    (into [(str found)] args)
    argv))

(defn spawn-spec [config {:keys [server argv env]} path]
  (let [address (:address (or (some #(when (= server (:label %)) %) (:servers config))
                              (first (:servers config))))
        env (spawn-env (or env {}) address path)]
    {:argv (resolve-argv argv env) :env env}))

(defn perform! [io msgs]
  (let [[failed results]
        (reduce (fn [[failed results] m]
                  (try
                    (case (:op m)
                      :spawn (do ((:spawn! io) m) [failed results])
                      :notify (do (when-let [notify (:notify io)] (notify (:summary m) (:body m))) [failed results])
                      :workspace/create [failed (conj results (-> m (dissoc :op) (assoc :op :workspace/created
                                                                                       :dir ((:workspace! io) (:cwd m) (:name m)))))]
                      [failed results])
                    (catch Throwable e
                      (let [why (str (name (:op m)) " " (or (first (:argv m)) (:summary m) (:name m)) ": " (ex-message e))]
                        (when-let [log (:log io)] (log why))
                        (case (:op m)
                          :spawn [(cond-> failed (some? (:for m)) (assoc (:for m) why)) results]
                          :workspace/create [failed (conj results {:op :workspace/created :for (:for m) :error why})]
                          [failed results])))))
                [{} []] msgs)]
    [(vec (for [m msgs :when (not (local-ops (:op m)))]
            (if-let [why (and (= :reply (:op m)) (get failed (:id m)))]
              (-> m (select-keys [:op :id]) (assoc :error why))
              m)))
     results]))

(defn settle! [io state f]
  (loop [[s msgs] (f state) acc []]
    (let [[window results] (perform! io msgs)
          acc (into acc window)]
      (if (seq results)
        (recur (reduce (fn [[s out] r] (let [[s o] (deliver s io r)] [s (into out o)])) [s []] results) acc)
        [s acc]))))

(defn make-io [config app]
  {:load-help rex/help
   :log (fn [text] (binding [*out* *err*] (println (str app " engine: " text))))
   :notify (fn [summary body]
             (babashka.process/process ["notify-send" (str "--app-name=" app) summary body]
                                       {:out :discard :err :discard}))
   :spawn! (fn [spec]
             (let [{:keys [argv env]} (spawn-spec config spec (System/getenv "PATH"))]
               (babashka.process/process argv {:extra-env env :out :discard :err :discard})))
   :resync (fn [] (vec (for [srv (:servers config)
                             r (try (rex/program-statuses srv) (catch Exception _ []))]
                         (assoc r :server (:label srv)))))
   :rex {:capture (fn [session block] (rex/capture (first (:servers config)) session block))
         :cwd (fn [session block]
                (let [p (rex/call (first (:servers config)) "block.method" {:session_id session :block_id block :method "process"})]
                  (or (get-in p [:foreground :cwd]) (get-in p [:child :cwd]))))
         :sessions (fn [] (rex/sessions (first (:servers config))))}
   :workspace! (fn [cwd name]
                 (let [dir (str (fs/path (fs/parent (or cwd ".")) name))]
                   (babashka.process/shell {:dir cwd :out :string :err :string} "jj" "workspace" "add" "--name" name dir)
                   dir))})

