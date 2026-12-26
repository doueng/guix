(ns varv.super.neon
  "Whether a task goes to Gemini Neon, the Architect utkik runs over agy, or to
  a Claude Worker, and the log of those choices. `choose` is pure: the
  controller (varv.super) gathers the facts, asks utkik and acts.

  The log is <dir>/neon.ednl, one EDN map a line. A line names the start-worker!
  command it is about in :id, and a later line adds to what earlier ones say, so
  a row is a decision with whatever became of it. It sits outside the event log,
  so an older controller still folds that."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(def default-policy
  "policy.edn's :neon, merged over this. A task goes to Neon when the :weights of
  the signals it shows add up to :at, so 0.5 needs a second signal to agree:
  words in a brief are often incidental, and a wrong pick costs the person a
  spec to read. Jev counts at a probability of :jev-at. Only :workflows are
  weighed; the others must land code or reproduce a failure, which Neon does
  not do. After :unreachable-minutes without utkik a Claude Worker takes over."
  {:enabled true
   :at 1.0
   :jev-at 0.75
   :failures 2
   :weights {:design-workflow 1.0 :jev-big-design 1.0 :failed-before 1.0
             :analysis-workflow 0.5 :design-wording 0.5 :protocol 0.5 :cross-repo 0.5 :optimizable 0.5}
   :workflows #{:design :change :investigation}
   :unreachable-minutes 15
   :check-seconds 30})

(defn settings
  "The Neon settings of policy POL."
  [pol]
  (let [own (:neon pol)]
    (assoc (merge default-policy own) :weights (merge (:weights default-policy) (:weights own)))))

(def ^:private design-words
  #"(?i)\b(design|architect(ure)?|compar(e|ison)|trade-?offs?|analy[sz]e|analysis|which approach|options for)\b")

(def ^:private protocol-words
  #"(?i)\b(protocols?|state machines?|invariants?|wire format|malm|quint|tla\+?)(?!\w)")

(def ^:private cross-repo-words
  #"(?i)\b(cross-repo(sitory)?|(several|multiple|both|across) (the )?repo(s|sitories))\b")

(defn- tag?
  [text names]
  (boolean (re-find (re-pattern (str "(?i)(^|\\s)#(" (str/join "|" names) ")(?![\\w-])")) (str text))))

(defn- override
  "What the person asked for outright, as [backend why model-tier], or nil."
  [{:keys [model backend title brief]}]
  (let [text (str title "\n" brief)
        backend (some-> backend keyword)]
    (cond model [:claude ":model"]
          (#{:neon :claude} backend) [backend ":backend"]
          (tag? text ["design" "neon"]) [:neon "tag"]
          (tag? text ["quick" "sonnet"]) [:claude "tag" :quick]
          (tag? text ["small" "opus"]) [:claude "tag" :opus])))

(defn untagged?
  "Whether TEXT carries no tag that settles who takes its task."
  [text]
  (nil? (override {:brief text})))

(defn signals
  "The signs that a task wants a design first, each with what showed it."
  [pol {:keys [title brief workflow bench failed ready]}]
  (let [{:keys [jev-at failures]} (settings pol)
        text (str title "\n" brief)
        {:keys [choice probability]} (:jev ready)
        repos (distinct (map second (re-seq #"projects/([\w-]+)" text)))]
    (into {} (filter (comp some? val))
          {:design-workflow (when (= :design workflow) workflow)
           :analysis-workflow (when (= :investigation workflow) workflow)
           :jev-big-design (when (and (= :big_design (keyword choice)) (>= (or probability 0) jev-at)) probability)
           :failed-before (when (>= (or failed 0) failures) failed)
           :design-wording (first (re-find design-words text))
           :protocol (first (re-find protocol-words text))
           :cross-repo (or (first (re-find cross-repo-words text)) (when (next repos) (vec repos)))
           :optimizable (when-not (str/blank? (str bench)) bench)})))

(defn- weighed?
  [pol {:keys [workflow accepts repro]}]
  (and ((:workflows (settings pol)) workflow) (not accepts) (not repro)))

(defn asks-utkik?
  "Whether the choice for a task depends on what utkik says: how agy is doing,
  and how big Jev thinks the task is."
  [pol {:keys [accepts] :as task}]
  (let [[backend] (override task)]
    (boolean (and (not accepts)
                  (or (= :neon backend) (and (nil? backend) (weighed? pol task)))))))

(defn choose
  "Who does a task: {:backend :neon or :claude, :source, :why, :signals :score},
  and :model when a Claude Worker should not run on the default one. :source is
  :override (the person said), :signals, :default, or :gate when Neon would have
  been picked but cannot take it. The task is start-worker!'s :title :brief
  :workflow :model :backend :bench :repro :accepts, with :failed, how many
  Workers failed on the thread in a row, and :ready, utkik's :neon-ready."
  [pol {:keys [accepts ready] :as task}]
  (let [{:keys [at weights]} (settings pol)
        [backend by tier] (override task)
        models (:worker-models pol)
        quick (some #{(:quick-model pol)} models)
        found (signals pol task)
        score (reduce + 0.0 (map #(get weights % 0) (keys found)))
        because (str/join ", " (map name (keys found)))
        {:keys [up? down-reason downgrade? jev]} ready
        pick (fn [backend source why & [model]]
               (cond-> {:backend backend :source source :why why :signals found :score score}
                 model (assoc :model model)))]
    (cond accepts (pick :claude :default "accepted follow-ups need a Worker")
          (= :claude backend) (pick :claude :override by
                                    (case tier :quick quick :opus (some #(when (str/includes? % "opus") %) models) nil))
          (and (= :neon backend) up?) (pick :neon :override by)
          (= :neon backend) (pick :claude :gate (str "asked for Neon, but " (or down-reason "utkik did not answer")))
          (not (weighed? pol task)) (pick :claude :default "the workflow needs a Worker")
          (and (>= score at) (not up?)) (pick :claude :gate (str because "; but " (or down-reason "utkik did not answer")))
          (and (>= score at) downgrade?) (pick :claude :gate (str because "; but the agy budget is past its downgrade line"))
          (>= score at) (pick :neon :signals because)
          (and quick (= :trivial (:size jev)) (:confident jev)) (pick :claude :signals "Jev: trivial" quick)
          :else (pick :claude :default (if (seq found) (str "only " because) "no design signal")))))

(defn failed-in-a-row
  "How many of THREAD's latest Workers failed, back to the last that did not."
  [state thread]
  (count (take-while #(= :failed (get-in state [:workers % :state]))
                     (rseq (vec (get-in state [:threads thread :history]))))))

(defn log-file [dir] (str (fs/path dir "neon.ednl")))

(def ^:private lock (Object.))

(defn record!
  "Add ENTRY, a map with the :id of its decision, to DIR's log."
  [dir entry]
  (locking lock
    (spit (log-file dir) (str (pr-str entry) "\n") :append true))
  entry)

(defn rows
  "DIR's decisions, oldest first, each with all its lines say. A line cut short
  by a crash is skipped."
  [dir]
  (let [entries (when (fs/exists? (log-file dir))
                  (keep #(try (let [m (edn/read-string %)] (when (map? m) m)) (catch Exception _ nil))
                        (str/split-lines (slurp (log-file dir)))))
        by-id (reduce (fn [m e] (update m (:id e) merge (dissoc e :event))) {} entries)]
    (mapv by-id (distinct (map :id entries)))))

(defn row [dir id]
  (some #(when (= id (:id %)) %) (rows dir)))

(defn designing?
  "Whether Neon still has ROW's task."
  [{:keys [backend outcome]}]
  (and (= :neon backend) (nil? outcome)))

(defn to-withdraw?
  "Whether utkik may still work on ROW's task though it went elsewhere: it has a
  ticket, or :lost-ms says when its answer to the hand-off was lost."
  [{:keys [ticket lost-ms outcome withdrawn]}]
  (boolean (and (or ticket lost-ms) (#{:fell-back :overridden :stopped :dropped :failed} outcome) (not withdrawn))))

(defn listing
  "DIR's last LIMIT (default 20) decisions, oldest first, without their briefs,
  each with the :state and :landed of the Worker of STATE that took it."
  [dir state limit]
  (mapv (fn [{:keys [worker] :as r}]
          (let [w (get-in state [:workers worker])]
            (cond-> (dissoc r :args :principal)
              w (assoc :worker-state (:state w) :landed (:landed w)))))
        (take-last (or limit 20) (rows dir))))
