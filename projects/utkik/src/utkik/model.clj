(ns utkik.model
  "Pure Jido-style `cmd(state, signal) -> {:state :events :directives :reply}` engine.
   Zero I/O: all invariants are enforced by the Z3-verified Malm/Zig core (`utkik.core`)."
  (:require [clojure.string :as str]
            [utkik.core :as core]))

(def default-providers
  {:replay {:id :replay :label "Replay" :role :general :healthy true :rate-limited false
            :can-workspace false :can-fork true :can-steer true :can-stream true}
   :agy    {:id :agy :label "Antigravity" :role :architect :healthy true :rate-limited false
            :can-workspace false :can-fork true :can-steer false :can-stream true}
   :varv   {:id :varv :label "Varv (Claude + Agy)" :role :implementer :healthy true :rate-limited false
            :can-workspace true :can-fork false :can-steer true :can-stream true}
   :claude {:id :claude :label "Claude CLI" :role :implementer :healthy true :rate-limited false
            :can-workspace true :can-fork false :can-steer false :can-stream true}
   :pi     {:id :pi :label "Pi" :role :fast :healthy true :rate-limited false
            :can-workspace true :can-fork false :can-steer false :can-stream true}})

(def empty-state
  {:seq 0
   :policy {:accept-mode :auto
            :frozen false
            :daily-loop-cap 12
            :loop-modes {:idea-forge :auto}
            :default-provider :auto
            :architect-provider :varv
            :implementer-provider :varv
            :sources {:desk  {:enabled true :owner true}
                      :cli   {:enabled true :owner true}
                      :web   {:enabled true :owner true}
                      :phone {:enabled true :owner true}
                      :tern  {:enabled true :owner true}
                      :popup {:enabled true :owner true}
                      :voice {:enabled true :owner true}
                      :local {:enabled true :owner true}
                      :agy   {:enabled true :owner false :inferred true}
                      :sensor {:enabled true :owner false :inferred true}
                      :obs   {:enabled true :owner false :inferred true}
                      :sim   {:enabled true :owner false :inferred true}
                      :dedup {:enabled true :owner false :inferred true}
                      :second-brain {:enabled true :owner false :inferred true}}
            :rules [{:id :obs-anomaly :source :obs :severities #{:high :medium} :provider :varv}
                    {:id :sim-finding :source :sim :severities #{:high :medium} :provider :varv}
                    {:id :dedup-gc :source :dedup :severities #{:high :medium :low} :provider :varv}
                    {:id :agy-hook :source :agy :severities #{:high :medium :low} :provider :agy}
                    {:id :sensor-stuck :source :sensor :severities #{:high :medium} :provider :agy}
                    {:id :idea-forge :source :second-brain :severities #{:high :medium :low} :provider :replay}]}
   :providers default-providers
   :desk []
   :pending-proposal nil
   :missions {}
   :loops {}
   :fleet-snapshot {:updated-at nil :agy [] :varv [] :hooks {}}
   :signals []
   :next-mission 1
   :next-run 1
   :next-gate 1
   :next-loop 1
   :next-directive 1})

(defn- append-bounded [v x limit]
  (let [v2 (conj (vec v) x)]
    (if (> (count v2) limit) (subvec v2 (- (count v2) limit)) v2)))

(defn active-run [mission]
  (when-let [rid (:active-run-id mission)]
    (some #(when (= rid (:id %)) %) (:runs mission))))

(defn mission-flags [mission]
  (let [gate (:gate mission)
        open-gate? (and gate (= :open (:state gate)))
        active? (boolean (when-let [r (active-run mission)]
                           (contains? #{:starting :running} (:status r))))
        failed? (or (= :failed (:phase mission))
                    (and (not active?)
                         (= :failed (:status (last (:runs mission))))))]
    {:has-open-gate open-gate?
     :has-failed-run failed?
     :has-active-run active?
     :has-queued-prompt (boolean (seq (:queue mission)))
     :archived (boolean (:archived mission))}))

(defn mission-attention [mission]
  (let [flags (mission-flags mission)
        open-gates (if (:has-open-gate flags) 1 0)]
    (core/classify-attention flags open-gates)))

(defn sorted-missions
  [state & [{:keys [include-archived]}]]
  (->> (vals (:missions state))
       (map (fn [m] (merge m (mission-attention m))))
       (filter #(or include-archived (not= :archived (:attention %))))
       (sort-by (fn [m] [(- (:rank m)) (- (long (or (:updated-at m) 0)))]))
       vec))

(defn sorted-loops [state]
  (->> (vals (:loops state))
       (sort-by (fn [l] [(- (long (or (:started-at l) 0))) (:id l)]))
       vec))

(defn loops-today-count [state now-ms]
  (let [day-ms (* 24 3600 1000)
        cutoff (- (long (or now-ms (System/currentTimeMillis))) day-ms)]
    (count (filter #(>= (long (or (:started-at %) 0)) cutoff) (vals (:loops state))))))

(defn loop-scorecard
  "Measures whether autonomous loops are earning owner attention."
  [state & [now-ms]]
  (let [ls (vals (:loops state))
        pitched (filter #(or (:mission-id %) (= :pitched (:outcome %)) (= :awaiting-gate (:status %))) ls)
        accepted (count (filter #(= :accepted (:gate-outcome %)) ls))
        parked (count (filter #(= :parked (:gate-outcome %)) ls))
        dismissed (count (filter #(= :dismissed (:gate-outcome %)) ls))
        decided (+ accepted parked dismissed)
        active-ms-vals (keep :active-ms ls)]
    {:total (count ls)
     :running (count (filter #(= :running (:status %)) ls))
     :awaiting-gate (count (filter #(= :awaiting-gate (:status %)) ls))
     :pitched (count pitched)
     :dropped (count (filter #(= :dropped (:outcome %)) ls))
     :retry-exhausted (count (filter #(= :retry-exhausted (:outcome %)) ls))
     :frozen-stopped (count (filter #(= :frozen (:outcome %)) ls))
     :failed (count (filter #(= :failed (:status %)) ls))
     :gate-accepted accepted
     :gate-parked parked
     :gate-dismissed dismissed
     :acceptance-rate (if (pos? decided) (double (/ accepted decided)) nil)
     :avg-active-ms (if (seq active-ms-vals) (quot (reduce + 0 active-ms-vals) (count active-ms-vals)) 0)
     :today-count (loops-today-count state now-ms)
     :daily-cap (long (get-in state [:policy :daily-loop-cap] 12))}))

(defn fleet-counts [state]
  (let [ms (vals (:missions state))
        atts (map (comp :attention mission-attention) ms)]
    {:total (count ms)
     :needs-you (count (filter #{:needs-you} atts))
     :stuck (count (filter #{:stuck} atts))
     :working (count (filter #{:working} atts))
     :quiet (count (filter #{:quiet} atts))
     :archived (count (filter #{:archived} atts))}))

;; --- Pure Event Folding ---

(defn- update-run [runs rid f]
  (mapv (fn [r] (if (= rid (:id r)) (f r) r)) runs))

(defn- add-timeline [m entry]
  (update m :timeline append-bounded entry 200))

(defn fold
  [state {:keys [seq at kind subject signal-id data]}]
  (let [s (assoc state :seq (max (long (or (:seq state) 0)) (long (or seq 0))))]
    (case kind
      :signal/recorded
      (update s :signals append-bounded data 200)

      :desk/entry
      (let [s1 (update s :desk append-bounded (assoc data :at at :signal-id signal-id) 300)]
        (cond
          (not (str/blank? (str (:proposed-cmd data))))
          (assoc s1 :pending-proposal (:proposed-cmd data))

          (= :human (:from data))
          (assoc s1 :pending-proposal nil)

          :else s1))

      :policy/mode-set
      (assoc-in s [:policy :accept-mode] (:mode data))

      :policy/frozen-set
      (assoc-in s [:policy :frozen] (boolean (:frozen data)))

      :policy/loop-mode-set
      (assoc-in s [:policy :loop-modes (:loop-id data)] (:mode data))

      :policy/default-provider-set
      (assoc-in s [:policy :default-provider] (:provider data))

      :provider/health-set
      (update-in s [:providers (:provider data)] merge (dissoc data :provider))

      :sensor/fleet-synced
      (update s :fleet-snapshot #(merge % data {:updated-at at}))

      :sensor/agy-hook-seen
      (let [{:keys [conversation-id phase cwd title]} data]
        (assoc-in s [:fleet-snapshot :hooks conversation-id]
                  {:handle (subs (str conversation-id) 0 (min 8 (count (str conversation-id))))
                   :conversation-id conversation-id
                   :source "agy"
                   :status (case (keyword phase) :stop "idle" :tool "waiting" "working")
                   :cwd cwd
                   :title (or title (str "agy " (subs (str conversation-id) 0 (min 8 (count (str conversation-id))))))
                   :updated-at at}))

      :mission/created
      (let [{:keys [id title project cwd phase provider loop-id]} data
            m {:id id
               :title title
               :project project
               :cwd cwd
               :phase (or phase :idle)
               :preferred-provider provider
               :loop-id loop-id
               :archived false
               :created-at at
               :updated-at at
               :runs []
               :active-run-id nil
               :queue []
               :gate nil
               :timeline [{:at at :kind :created :from (if loop-id :system :human) :text title}]
               :checkpoints []}]
        (-> s
            (assoc-in [:missions id] m)
            (update :next-mission #(max (inc (or % 1)) (inc (or (parse-long (subs id 1)) 0))))))

      :mission/phase-changed
      (update-in s [:missions subject]
                 (fn [m]
                   (when m
                     (-> m
                         (assoc :phase (:phase data) :updated-at at)
                         (add-timeline {:at at :kind :phase :from :utkik
                                        :text (str "Phase -> " (name (:phase data))
                                                   (when-let [r (:reason data)] (str " (" r ")")))})))))

      :mission/archived
      (update-in s [:missions subject] #(when % (assoc % :archived (boolean (:archived data)) :updated-at at)))

      :mission/prompt-queued
      (update-in s [:missions subject]
                 (fn [m]
                   (when m
                     (-> m
                         (update :queue conj {:id (:id data) :text (:text data) :at at :signal-id signal-id})
                         (assoc :updated-at at)
                         (add-timeline {:at at :kind :queued :from :human :text (str "[queued] " (:text data))})))))

      :mission/queue-popped
      (update-in s [:missions subject]
                 (fn [m]
                   (when m
                     (-> m
                         (update :queue #(vec (rest %)))
                         (assoc :updated-at at)))))

      :run/created
      (let [{:keys [run-id provider model route-reason role prompt workspace]} data
            run {:id run-id
                 :provider provider
                 :model model
                 :route-reason route-reason
                 :role (or role :worker)
                 :prompt prompt
                 :workspace workspace
                 :status :starting
                 :started-at at
                 :settled-at nil
                 :output ""
                 :error nil
                 :external-ref nil}
            tag (str (name provider) (when model (str "/" model)) " · " (name (or role :worker)))
            p-line (str/trim (str/replace (str prompt) #"\s+" " "))
            p-short (if (> (count p-line) 140) (str (subs p-line 0 139) "…") p-line)]
        (-> s
            (update-in [:missions subject]
                       (fn [m]
                         (when m
                           (-> m
                               (update :runs conj run)
                               (assoc :active-run-id run-id :updated-at at)
                               (add-timeline {:at at :kind :run-start :from :utkik :run-id run-id :provider provider
                                              :text (str "Started " run-id " [" tag "]: " p-short
                                                         (when route-reason (str " (" route-reason ")")))})))))
            (update :next-run #(max (inc (or % 1)) (inc (or (parse-long (subs run-id 1)) 0))))))

      :run/started
      (update-in s [:missions subject]
                 (fn [m]
                   (when m
                     (-> m
                         (update :runs update-run (:run-id data)
                                 #(assoc % :status :running :external-ref (or (:external-ref data) (:external-ref %))))
                         (assoc :updated-at at)))))

      :run/delta
      (update-in s [:missions subject]
                 (fn [m]
                   (when m
                     (-> m
                         (update :runs update-run (:run-id data)
                                 #(update % :output str (:chunk data)))
                         (assoc :updated-at at)))))

      :run/steered
      (update-in s [:missions subject]
                 (fn [m]
                   (when m
                     (-> m
                         (assoc :updated-at at)
                         (add-timeline {:at at :kind :steer :from :human :run-id (:run-id data)
                                        :text (:text data)})))))

      :run/settled
      (update-in s [:missions subject]
                 (fn [m]
                   (when m
                     (let [rid (:run-id data)
                           out (:output data)
                           summary (or (:summary data)
                                       (let [t (str/trim (str out))]
                                         (if (> (count t) 280) (str (subs t 0 279) "…") t)))]
                       (-> m
                           (update :runs update-run rid
                                   #(assoc % :status :done :settled-at at
                                           :output (if (not (str/blank? out)) out (:output %))))
                           (assoc :active-run-id (when (not= rid (:active-run-id m)) (:active-run-id m))
                                  :updated-at at)
                           (cond-> (:checkpoint data)
                             (update :checkpoints conj (assoc (:checkpoint data) :at at :run-id rid)))
                           (add-timeline {:at at :kind :run-done :from :agent :run-id rid :provider (:provider data)
                                          :text summary}))))))

      :run/failed
      (update-in s [:missions subject]
                 (fn [m]
                   (when m
                     (let [rid (:run-id data)]
                       (-> m
                           (update :runs update-run rid
                                   #(assoc % :status :failed :settled-at at :error (:error data)))
                           (assoc :active-run-id (when (not= rid (:active-run-id m)) (:active-run-id m))
                                  :updated-at at)
                           (add-timeline {:at at :kind :run-failed :from :system :run-id rid :provider (:provider data)
                                          :text (str "Failed: " (:error data))}))))))

      :run/cancelled
      (update-in s [:missions subject]
                 (fn [m]
                   (when m
                     (let [rid (:run-id data)]
                       (-> m
                           (update :runs update-run rid
                                   #(assoc % :status :cancelled :settled-at at))
                           (assoc :active-run-id (when (not= rid (:active-run-id m)) (:active-run-id m))
                                  :updated-at at)
                           (add-timeline {:at at :kind :run-cancelled :from :utkik :run-id rid
                                          :text (str "Cancelled " rid)}))))))

      :gate/opened
      (let [{:keys [id kind title details options recommended spec
                    varv-thread varv-ask-id varv-asks-version varv-options]} data
            g (cond-> {:id id :version 1 :kind kind :state :open
                       :title title :details details :options (vec options) :recommended recommended
                       :spec spec :answer nil :opened-at at :resolved-at nil}
                varv-thread (assoc :varv-thread varv-thread)
                varv-ask-id (assoc :varv-ask-id varv-ask-id)
                varv-asks-version (assoc :varv-asks-version varv-asks-version)
                (clojure.core/seq varv-options) (assoc :varv-options (vec varv-options)))]
        (-> s
            (update-in [:missions subject]
                       (fn [m]
                         (when m
                           (-> m
                               (assoc :gate g :updated-at at)
                               (add-timeline {:at at :kind :gate-open :from :agent
                                              :text (str "[" (name kind) "] " title)})))))
            (update :next-gate #(max (inc (or % 1)) (inc (or (parse-long (subs id 1)) 0))))))

      :gate/resolved
      (let [{:keys [state action text option gate-outcome]} data
            lid (get-in s [:missions subject :loop-id])
            s1 (update-in s [:missions subject]
                          (fn [m]
                            (when m
                              (-> m
                                  (update :gate #(when % (assoc % :state state :version (inc (:version %))
                                                                :answer {:action action :text text :option option}
                                                                :resolved-at at)))
                                  (assoc :updated-at at)
                                  (add-timeline {:at at :kind :gate-resolved :from :human
                                                 :text (str (name action)
                                                            (when (not (str/blank? (str text))) (str ": " text)))})))))]
        (if (and lid (contains? (:loops s1) lid) gate-outcome)
          (update-in s1 [:loops lid] assoc
                     :gate-outcome gate-outcome
                     :status :done
                     :updated-at at)
          s1))

      :loop/started
      (let [{:keys [id kind title source dedup-key backend limits]} data
            rec {:id id
                 :kind (or kind :idea-forge)
                 :title (or title (name (or kind :idea-forge)))
                 :source source
                 :dedup-key dedup-key
                 :backend backend
                 :limits limits
                 :status :running
                 :outcome nil
                 :gate-outcome nil
                 :mission-id nil
                 :reason nil
                 :active-ms 0
                 :tokens 0
                 :retries 0
                 :steps []
                 :started-at at
                 :updated-at at
                 :settled-at nil}]
        (-> s
            (assoc-in [:loops id] rec)
            (update :next-loop #(max (inc (or % 1)) (inc (or (parse-long (subs id 1)) 0))))))

      :loop/step-finished
      (update-in s [:loops subject]
                 (fn [l]
                   (when l
                     (-> l
                         (update :steps conj (select-keys data [:idx :node :status :verdict :summary :elapsed-ms :tokens :has-artifact :at]))
                         (assoc :active-ms (long (or (:active-ms data) (:active-ms l) 0))
                                :retries (long (or (:retries data) (:retries l) 0))
                                :updated-at at)
                         (update :tokens (fnil + 0) (long (or (:tokens data) 0)))))))

      :loop/settled
      (update-in s [:loops subject]
                 (fn [l]
                   (when l
                     (assoc l
                            :status (:status data)
                            :outcome (:outcome data)
                            :mission-id (or (:mission-id data) (:mission-id l))
                            :pitch-title (or (:pitch-title data) (:pitch-title l))
                            :reason (:reason data)
                            :active-ms (long (or (:active-ms data) (:active-ms l) 0))
                            :tokens (long (or (:tokens data) (:tokens l) 0))
                            :settled-at at
                            :updated-at at))))

      s)))

;; --- Pure Command / Directive Construction ---

(defn- ev [signal kind subject data]
  {:at (:at signal)
   :kind kind
   :subject subject
   :signal-id (:id signal)
   :causation-id (:causation-id signal)
   :correlation-id (:correlation-id signal)
   :data data})

(defn- dir [state signal lane kind subject payload]
  (let [n (:next-directive state 1)]
    [{:id (format "dir-%s-%04d" (:id signal) n)
      :lane lane
      :kind kind
      :subject subject
      :payload (assoc payload
                      :signal-id (:id signal)
                      :correlation-id (:correlation-id signal))}
     (update state :next-directive (fnil inc 1))]))

(defn- apply-events [state events]
  (reduce fold state events))

(def ^:private deep-research-re
  #"(?i)\b(?:/explain|explain|research|investigate|architecture|architect|design|plan\s+first|review|audit|compare|first\s+impressions|analy[sz]e|philosophy|deep\s+dive|benchmark|profile|spec)\b")

(def ^:private build-error-re
  #"(?i)(?:build\s+summary|transitive\s+failure|compile\s+exe|exit-status:\s*[1-9]|failed\s+with\s+status|make:\s*\*\*\*|cannot\s+build\s+derivation|phase\s+`[^`]+'\s+failed|\bfix\s+w*warnings?\b|WARNING:|\bstack\s*trace\b|\btraceback\b|\bexception\b)")

(def ^:private repo-impl-re
  #"(?i)\b(?:fix|implement|refactor|build|create|add|remove|delete|migrate|convert|port|make\s+doctor|button|iphone|phone|app|ui|window|bug|test|service|endpoint|schema|land|ship|patch|rewrite|replace|split|merge)\b")

(defn sanitize-mission-title
  "Derives a single-line, compact mission title from RAW (<= 96 chars) so multi-line
   build logs or command outputs stay in :prompt instead of blowing up titles and lists."
  [raw]
  (let [lines (->> (str/split-lines (str (or raw "")))
                   (map #(str/trim (str/replace % #"\s+" " ")))
                   (remove str/blank?))
        lead (or (first lines) "Untitled mission")]
    (if (> (count lead) 96)
      (str (subs lead 0 95) "…")
      lead)))

(defn- lead-text
  "First non-blank line (up to 240 chars) for intent/research keyword routing so
   pasted build paths like `-profile.drv` never hijack routing."
  [title prompt]
  (let [s (first (remove str/blank? [title prompt]))
        line (some->> (str/split-lines (str (or s "")))
                      (map str/trim)
                      (remove str/blank?)
                      first)]
    (if (and line (> (count line) 240))
      (subs line 0 240)
      (or line ""))))

(defn- provider-eligible? [state pid req]
  (when-let [caps (get-in state [:providers pid])]
    (boolean (:ok (core/can-use-provider caps req)))))

(def ^:private model-aliases
  {"neon-high"   "gemini-4-neon-high"
   "neon-xhigh"  "gemini-4-neon-xhigh"
   "neon-med"    "gemini-4-neon-medium"
   "neon-medium" "gemini-4-neon-medium"
   "neon-low"    "gemini-4-neon-low"
   "carbon-high" "gemini-4-carbon-high"
   "carbon-med"  "gemini-4-carbon-medium"
   "carbon-low"  "gemini-4-carbon-low"
   "helium-high" "gemini-helium-high"
   "helium-med"  "gemini-helium-medium"
   "helium-low"  "gemini-helium-low"})

(def ^:private claude-short-models
  {"opus"            "claude-opus-5-6"
   "opus-5-6"        "claude-opus-5-6"
   "opus-5-5"        "claude-opus-5-5"
   "sonnet"          "claude-sonnet-5-5"
   "fable"           "claude-fable-5-2"})

(defn resolve-model-alias [m]
  (when-let [s (some-> m str str/trim not-empty)]
    (let [low (str/lower-case s)]
      (cond
        (contains? model-aliases low) (get model-aliases low)
        (str/starts-with? low "agy/")
        (let [sub (subs low 4)]
          (str "agy/" (get model-aliases sub (subs s 4))))
        (str/starts-with? low "claude/")
        (let [sub (subs low 7)]
          (str "claude/" (get claude-short-models sub (subs s 7))))
        :else s))))

(defn- agy-model? [m]
  (when-let [low (some-> m str str/lower-case)]
    (or (str/starts-with? low "agy/")
        (str/starts-with? low "gemini-"))))

(defn- claude-model? [m]
  (when-let [low (some-> m str str/lower-case)]
    (or (str/starts-with? low "claude/")
        (contains? #{"opus" "sonnet" "haiku" "fable"} low))))

(defn- strip-agy-prefix [m]
  (when-let [s (some-> m str not-empty)]
    (if (str/starts-with? (str/lower-case s) "agy/") (subs s 4) s)))

(defn- strip-claude-prefix [m]
  (when-let [s (some-> m str not-empty)]
    (let [low (str/lower-case s)]
      (cond
        (str/starts-with? low "claude/claude-opus") "opus"
        (str/starts-with? low "claude/claude-sonnet") "sonnet"
        (str/starts-with? low "claude/claude-haiku") "haiku"
        (str/starts-with? low "claude/") (subs s 7)
        :else s))))

(defn- varv-model-for [req-model role fast?]
  (if-let [s (some-> req-model str not-empty)]
    (let [low (str/lower-case s)]
      (cond
        (or (str/starts-with? low "agy/") (str/starts-with? low "claude/")) s
        (str/starts-with? low "gemini-") (str "agy/" s)
        (contains? claude-short-models low) (str "claude/" (get claude-short-models low))
        (str/starts-with? low "claude-") (str "claude/" s)
        :else s))
    (cond
      (= :architect role) "agy/gemini-4-neon-high"
      fast? "claude/claude-sonnet-5-5"
      :else "claude/claude-opus-5-6")))

(defn auto-route-task
  "Automatically chooses the best healthy {:provider :model :reason} for a task.
   Honors explicit @provider[/model] overrides, #fast mode, and :replay test mode.
   Routes both Claude and Antigravity (agy/*) workspace tasks through varv when healthy,
   falling back cleanly to standalone agy / claude / pi CLIs when varv is unavailable."
  [state {:keys [requested requested-model fast? role prompt title needs-workspace]
          :or {role :worker needs-workspace false fast? false}}]
  (let [req {:needs-workspace needs-workspace :needs-fork false :needs-steer false}
        def-p (get-in state [:policy :default-provider])
        req-model (resolve-model-alias requested-model)
        text (str (or title "") " " (or prompt ""))
        pick (fn [candidates]
               (or (some (fn [[pid model reason]]
                           (when (provider-eligible? state pid req)
                             {:provider pid :model model :reason reason}))
                         candidates)
                   (some (fn [pid]
                           (when (provider-eligible? state pid req)
                             {:provider pid :model nil :reason (str "fallback -> " (name pid))}))
                         [:claude :agy :varv :pi :replay])
                   (throw (ex-info "No eligible provider matches required capabilities"
                                   {:error :provider-unavailable :requested requested :req req}))))]
    (cond
      (and requested (not= :auto requested))
      (let [m (case requested
                :varv (varv-model-for req-model role fast?)
                :agy (or (strip-agy-prefix req-model)
                         (cond fast? "gemini-4-neon-low"
                               (= :architect role) "gemini-4-neon-high"
                               :else "gemini-4-neon-medium"))
                :claude (or (strip-claude-prefix req-model)
                            (cond fast? "sonnet"
                                  (re-find deep-research-re text) "opus"
                                  :else "sonnet"))
                req-model)
            fallbacks (if (or (= :agy requested) (agy-model? m))
                        [[:agy (or (strip-agy-prefix m) "gemini-4-neon-medium") "fallback -> standalone agy"]
                         [:claude "opus" "fallback -> claude/opus"]
                         [:pi nil "fallback -> pi"]]
                        [[:claude (or (strip-claude-prefix m) "sonnet") "fallback -> claude"]
                         [:agy "gemini-4-neon-medium" "fallback -> agy/neon-medium"]
                         [:pi nil "fallback -> pi"]])]
        (pick (into [[requested m (str "explicit @" (name requested) (when m (str "/" m)))]] fallbacks)))

      (= :replay def-p)
      (pick [[:replay req-model "replay mode"]])

      (and def-p (not= :auto def-p))
      (let [m (case def-p
                :varv (varv-model-for req-model role fast?)
                :agy (or (strip-agy-prefix req-model)
                         (if (= :architect role) "gemini-4-neon-high" "gemini-4-neon-medium"))
                :claude (or (strip-claude-prefix req-model) (if fast? "sonnet" "opus"))
                req-model)]
        (pick [[def-p m (str "default provider " (name def-p))]
               [:claude "sonnet" "fallback -> claude/sonnet"]
               [:agy "gemini-4-neon-medium" "fallback -> agy/neon-medium"]
               [:pi nil "fallback -> pi"]]))

      (agy-model? req-model)
      (let [vm (varv-model-for req-model role fast?)
            am (strip-agy-prefix req-model)]
        (pick [[:varv vm (str "auto: agy model in isolated jj workspace -> varv (" vm ")")]
               [:agy am (str "auto fallback: standalone agy (" am ")")]
               [:claude "opus" "auto fallback -> claude opus"]
               [:pi nil "auto fallback -> pi"]]))

      (and (claude-model? req-model) (str/starts-with? (str/lower-case req-model) "claude/"))
      (pick [[:varv req-model (str "auto: claude model in isolated jj workspace -> varv (" req-model ")")]
             [:claude (strip-claude-prefix req-model) "auto fallback -> claude CLI"]
             [:agy "gemini-4-neon-medium" "auto fallback -> agy Neon"]
             [:pi nil "auto fallback -> pi"]])

      fast?
      (pick [[:claude (or (strip-claude-prefix req-model) "sonnet") "fast mode -> claude sonnet"]
             [:pi req-model "fast mode -> pi"]
             [:agy (or (strip-agy-prefix req-model) "gemini-4-neon-low") "fast mode -> agy Neon (Low)"]])

      (and (not= :architect role) (re-find build-error-re text))
      (let [vm (varv-model-for (or req-model "opus") role fast?)]
        (pick [[:varv vm (str "auto: build/error fix in isolated jj workspace -> varv (" vm ")")]
               [:claude (or (strip-claude-prefix req-model) "opus") "auto fallback: build/error fix -> claude opus"]
               [:agy "gemini-4-neon-medium" "auto fallback -> agy Neon"]
               [:pi nil "auto fallback -> pi"]]))

      (or (= :architect role) (re-find deep-research-re (lead-text title prompt)))
      (let [agy-m (if (= :architect role) "gemini-4-neon-high" "gemini-4-neon-medium")
            vm (str "agy/" agy-m)]
        (pick [[:varv vm (str "auto: design/research in isolated jj workspace -> varv (" vm ")")]
               [:agy agy-m "auto fallback: design/research -> standalone agy Neon"]
               [:claude (or (strip-claude-prefix req-model) "opus") "auto fallback: design/research -> claude opus"]
               [:pi nil "auto fallback -> pi"]]))

      (or (= :implementer role) (re-find repo-impl-re text))
      (let [vm (varv-model-for (or req-model "opus") role fast?)]
        (pick [[:varv vm (str "auto: repo implementation in isolated jj workspace -> varv (" vm ")")]
               [:claude (or (strip-claude-prefix req-model) "opus") "auto: direct repo implementation -> claude opus"]
               [:agy "gemini-4-neon-medium" "auto fallback -> agy Neon"]
               [:pi nil "auto fallback -> pi"]]))

      :else
      (let [vm (varv-model-for (or req-model "opus") role fast?)]
        (pick [[:varv vm (str "auto: isolated jj workspace -> varv (" vm ")")]
               [:claude (or (strip-claude-prefix req-model) "sonnet") "auto fallback: general task -> claude sonnet"]
               [:pi req-model "auto fallback: fast lightweight -> pi"]
               [:agy "gemini-4-neon-low" "auto fallback -> agy Neon (Low)"]])))))

(def ^:private work-verb-re
  #"(?i)^(?:please\s+)?(?:build|create|write|implement|fix|refactor|edit|update|add|remove|delete|migrate|convert|port|deploy|test|debug|investigate|audit|optimize|clean\s*up|setup|set\s+up|configure|install|land|ship|make|generate|draft|design|rewrite|replace|rename|move|split|merge|run)\b")

(def ^:private chat-lead-re
  #"(?i)^(?:what|why|how|who|where|when|which|explain|summarize|summary|describe|tell\s+me|can\s+you\s+(?:explain|tell|summarize|help|check|compare)|could\s+you\s+(?:explain|tell|summarize)|help|hi|hello|hey|yo|thanks|thank\s+you|compare|is\s+|are\s+|does\s+|do\s+|did\s+|was\s+|were\s+|will\s+|would\s+|should\s+)")

(defn parse-desk-text
  [state text]
  (let [t (str/trim (str text))
        low (str/lower-case t)
        single-line? (not (str/includes? t "\n"))
        mission-ids (set (keys (:missions state)))
        ;; Only bind a mission target when addressed at the start or in a short single-line command
        m-ref-raw (or (some-> (re-find #"(?i)^@?(M\d+)\b" t) second str/upper-case)
                      (when single-line?
                        (some-> (re-find #"(?i)^/?(?:show|open|inspect|detail|details|timeline|runs|approve|lgtm|ship|accept|dismiss|reject|skip|revise|answer|reply|cancel|stop|kill|abort|retry|restart|rerun|reopen|unarchive|archive)\s+@?(M\d+)\b" t)
                                second str/upper-case)))
        m-ref (when (contains? mission-ids m-ref-raw) m-ref-raw)
        [_ p-str m-str] (re-find #"(?i)@(?:provider\s+)?(replay|agy|varv|claude|pi)(?:/([a-z0-9._/-]+))?\b" t)
        p-ref (some-> p-str str/lower-case keyword)
        model-ref (resolve-model-alias m-str)
        is-fast? (boolean (re-find #"(?i)#fast\b" low))
        force-chat? (boolean (re-find #"(?i)#chat\b" low))
        force-mission? (boolean (re-find #"(?i)#mission\b" low))
        clean-text (-> t
                       (str/replace #"(?i)@(?:provider\s+)?(replay|agy|varv|claude|pi)(?:/[a-z0-9._/-]+)?\b" "")
                       (str/replace #"(?i)#(?:fast|chat|mission)\b" "")
                       (str/replace #"^[,:\s-]+" "")
                       str/trim)
        ;; Ops commands are STRICTLY anchored single-line commands so pasted logs never hijack
        is-status? (and single-line?
                        (boolean (re-matches #"(?i)^/?(?:status|fleet|list|ls|external|what'?s\s+(?:running|stuck|waiting|happening|up|on my plate)\??|show\s+(?:missions|status|fleet|all))$" low)))
        is-inspect? (boolean (and m-ref single-line? (re-find #"(?i)^/?(?:show|open|inspect|detail|details|timeline|runs|what'?s?\s+(?:up\s+with|is|happening\s+with))\b" low)))
        is-retry? (boolean (and m-ref single-line? (re-find #"(?i)^(?:M\d+\s+)?/?(?:retry|restart|rerun)\b" low)))
        is-restart-stuck? (and single-line? (nil? m-ref)
                               (boolean (re-matches #"(?i)^/?(?:restart|retry|resume)\s+(?:all\s+)?(?:stuck|failed|threads|runs|missions)$" low)))
        is-sync? (and single-line?
                      (boolean (re-matches #"(?i)^/?(?:sync|refresh)(?:\s+fleet)?$" low)))
        is-mode? (when single-line?
                   (when-let [[_ m] (re-matches #"(?i)^/?(?:mode|policy)\s+(off|observe|auto)$" low)]
                     (keyword m)))
        is-freeze? (and single-line? (boolean (re-matches #"(?i)^/?freeze$" low)))
        is-unfreeze? (and single-line? (boolean (re-matches #"(?i)^/?unfreeze$" low)))
        is-default-prov? (when single-line?
                           (when-let [[_ p] (re-matches #"(?i)^/?(?:use|default)\s+(auto|replay|agy|varv|claude|pi)$" low)]
                             (keyword p)))
        ;; Mission-control verbs are anchored to short single-line commands
        is-approve? (and single-line? (boolean (re-find #"(?i)^(?:M\d+\s+)?/?(?:approve|lgtm|ship|accept)\b" low)))
        is-dismiss? (and single-line? (boolean (re-find #"(?i)^(?:M\d+\s+)?/?(?:dismiss|reject|skip)\b" low)))
        is-cancel? (and single-line? (boolean (re-find #"(?i)^(?:M\d+\s+)?/?(?:cancel|stop|kill|abort)\b" low)))
        is-reopen? (and single-line? (boolean (re-find #"(?i)^(?:M\d+\s+)?/?(?:reopen|unarchive)\b" low)))
        is-archive? (and single-line? (boolean (re-find #"(?i)^(?:M\d+\s+)?/?(?:archive)\b" low)))
        is-orchestrate? (boolean (or (re-find #"(?i)#design\b" low)
                                     (re-find #"(?i)\bdesign\s+(?:then|and\s+then|before)\s+(?:build|implement)\b" low)
                                     (re-find #"(?i)\b(?:propose|plan)\s+first\b" low)))
        explicit-mission? (boolean (or p-ref
                                       force-mission?
                                       is-orchestrate?
                                       (re-find #"(?i)^/(?:mission|run|work|do)\b" low)
                                       (re-find work-verb-re clean-text)))
        open-gate-missions (vec (for [m (sorted-missions state)
                                      :when (= :needs-you (:attention m))]
                                  (:id m)))
        inferred-gate-target (when (and (nil? m-ref) (or is-approve? is-dismiss?) (= 1 (count open-gate-missions)))
                               (first open-gate-missions))
        target (or m-ref inferred-gate-target)
        is-ops? (boolean (or is-status? is-restart-stuck? is-sync? is-mode? is-freeze? is-unfreeze? is-default-prov?))
        first-line (first (str/split-lines clean-text))
        word-count (count (remove str/blank? (str/split clean-text #"\s+")))
        ambiguous-short? (and single-line? (<= word-count 3) (not (re-find build-error-re clean-text)))
        is-chat? (boolean (and (nil? target)
                               (not is-ops?)
                               (or force-chat?
                                   (and (not explicit-mission?)
                                        (or ambiguous-short?
                                            (str/ends-with? (str/trim (str first-line)) "?")
                                            (str/ends-with? clean-text "?")
                                            (re-find chat-lead-re clean-text))))))]
    {:raw t
     :clean (str/trim (str/replace clean-text #"(?i)^/(?:mission|run|work|do)\s+" ""))
     :target target
     :provider p-ref
     :model model-ref
     :is-fast is-fast?
     :is-ops is-ops?
     :is-chat is-chat?
     :op-kind (cond
                is-restart-stuck? :restart-stuck
                is-freeze? :freeze
                is-unfreeze? :unfreeze
                is-mode? :set-mode
                is-default-prov? :set-default-provider
                is-sync? :sync-fleet
                is-status? :status
                :else nil)
     :mode is-mode?
     :default-provider is-default-prov?
     :is-approve is-approve?
     :is-inspect is-inspect?
     :is-retry is-retry?
     :is-dismiss is-dismiss?
     :is-cancel is-cancel?
     :is-reopen is-reopen?
     :is-archive is-archive?
     :explicit-orchestrate is-orchestrate?
     :explicit-spawn (boolean (and (nil? target) (not is-ops?) (not is-chat?)))}))

(defn- format-status-summary [state]
  (let [c (fleet-counts state)
        ms (sorted-missions state)
        mode (get-in state [:policy :accept-mode])
        def-p (get-in state [:policy :default-provider])
        header (format "Fleet: %d need you · %d stuck · %d working · %d quiet  (mode:%s default:%s)"
                       (:needs-you c) (:stuck c) (:working c) (:quiet c) (name mode) (name def-p))
        lines (for [m (take 10 ms)]
                (let [g (case (:attention m) :needs-you "●" :stuck "✖" :working "◐" :quiet "·" "▪")
                      last-r (last (:runs m))
                      ptag (if last-r (str "[" (name (:provider last-r)) "]") "[—]")
                      gate-hint (when (= :open (get-in m [:gate :state]))
                                  (str "  <- " (name (get-in m [:gate :kind])) ": " (get-in m [:gate :title])))]
                  (format "  %s %-4s %-10s %-10s %s%s"
                          g (:id m) ptag (name (:phase m)) (sanitize-mission-title (:title m)) (or gate-hint ""))))
        ext (:fleet-snapshot state)
        ext-line (when (or (:updated-at ext) (seq (:hooks ext)))
                   (format "Sensors: agy:%d  varv:%d  hooks:%d"
                           (count (:agy ext)) (count (:varv ext)) (count (:hooks ext))))]
    (str/join "\n" (concat [header] (when (seq lines) lines) (when ext-line [ext-line])))))

(defn- loop-dedup-active? [state dedup-key]
  (when dedup-key
    (boolean (some #(and (= dedup-key (:dedup-key %))
                         (contains? #{:running :awaiting-gate} (:status %)))
                   (vals (:loops state))))))

(defn- loop-cooldown-active? [state dedup-key cooldown-ms now-ms]
  (when (and dedup-key (pos? (long (or cooldown-ms 0))))
    (let [cutoff (- (long now-ms) (long cooldown-ms))]
      (boolean (some #(and (= dedup-key (:dedup-key %))
                           (> (long (or (:started-at %) 0)) cutoff))
                     (vals (:loops state)))))))

(defn- admit-or-throw! [state signal]
  (let [src-cfg (get-in state [:policy :sources (:source signal)] {:enabled false :owner false})
        rules (get-in state [:policy :rules])
        sev (get-in signal [:data :severity])
        matched-rule (some (fn [r]
                             (when (and (= (:source r) (:source signal))
                                        (or (nil? sev) (contains? (:severities r) sev)))
                               r))
                           rules)
        loop-id (get-in signal [:data :loop-kind])
        loop-mode (if loop-id
                    (get-in state [:policy :loop-modes (keyword loop-id)] :auto)
                    :auto)
        dedup-key (get-in signal [:data :dedup-key])
        cooldown-ms (get-in signal [:data :cooldown-ms])
        now-ms (long (or (:at signal) (System/currentTimeMillis)))
        daily-cap (long (get-in state [:policy :daily-loop-cap] 12))
        cap-hit? (and (= :loop/trigger (:type signal))
                      (>= (loops-today-count state now-ms) daily-cap))
        verdict (core/admit-signal {:source-enabled (boolean (:enabled src-cfg))
                                    :actor-owner (and (boolean (:owner src-cfg)) (= :owner (:actor signal)))
                                    :is-explicit (boolean (:explicit? signal))
                                    :accept-mode (get-in state [:policy :accept-mode])
                                    :loop-accept-mode loop-mode
                                    :rule-matched (boolean (or matched-rule (= :loop/trigger (:type signal))))
                                    :frozen (boolean (get-in state [:policy :frozen]))
                                    :dedup-active (boolean (loop-dedup-active? state dedup-key))
                                    :cooldown-active (boolean (loop-cooldown-active? state dedup-key cooldown-ms now-ms))
                                    :daily-cap-hit (boolean cap-hit?)})]
    {:verdict verdict :rule matched-rule}))

(defn- start-run-for-mission
  [state signal mid {:keys [provider model reason role prompt cwd needs-workspace resume-thread reply-ask]
                     :or {role :worker needs-workspace false}}]
  (let [m (get-in state [:missions mid])
        route (if (and provider reason)
                {:provider provider :model model :reason reason}
                (auto-route-task state {:requested (or provider (:preferred-provider m))
                                        :requested-model model
                                        :role role :prompt prompt :title (:title m)
                                        :needs-workspace needs-workspace}))
        {:keys [provider model reason]} route
        rid (str "R" (:next-run state))
        e-run (ev signal :run/created mid {:run-id rid :provider provider :model model
                                          :route-reason reason :role role :prompt prompt})
        s1 (apply-events state [e-run])
        [d-start s2] (dir s1 signal :provider :provider/start mid
                          (cond-> {:run-id rid :mission-id mid :provider provider :model model :role role :prompt prompt
                                   :cwd (or cwd (:cwd m)) :mission-title (:title m)}
                            resume-thread (assoc :resume-thread resume-thread)
                            reply-ask (assoc :reply-ask reply-ask)))]
    {:state s2 :events [e-run] :directives [d-start] :run-id rid :provider provider :model model :reason reason}))

(defn- handle-steer-mission
  [state signal mid parsed]
  (let [m (get-in state [:missions mid])]
    (when-not m
      (throw (ex-info (str "Unknown mission: " mid) {:error :not-found :mission mid})))
    (let [owner? (= :owner (:actor signal))
          gate (:gate m)
          open-gate? (and gate (= :open (:state gate)))]
      (cond
        (:is-inspect parsed)
        (let [runs-txt (str/join "\n"
                                 (for [r (:runs m)]
                                   (format "  %s [%s · %s] %s%s"
                                           (:id r) (name (:provider r)) (name (:role r)) (name (:status r))
                                           (when (:error r) (str " — " (:error r))))))
              g-txt (when open-gate? (str "\n  OPEN GATE [" (name (:kind gate)) "]: " (:title gate)))
              reply (str (:id m) " (" (name (:phase m)) ") — " (:title m) g-txt
                         (when-not (str/blank? runs-txt) (str "\n" runs-txt)))
              e1 (ev signal :desk/entry nil {:from :utkik :mission-id mid :text reply})]
          {:state (apply-events state [e1]) :events [e1] :directives [] :reply reply})

        (:is-retry parsed)
        (let [last-r (last (:runs m))
              prompt (or (:prompt last-r) (:title m))
              prev-p (:provider last-r)
              prov (or (:provider parsed)
                       (when (and prev-p
                                  (not= :failed (:status last-r))
                                  (provider-eligible? state prev-p {:needs-workspace false :needs-fork false :needs-steer false}))
                         prev-p))
              mres (core/step-mission (:phase m) :start-run owner?)
              e-ph (when (:ok mres) (ev signal :mission/phase-changed mid {:phase (:ok mres) :reason "retried by owner"}))
              s0 (if e-ph (apply-events state [e-ph]) state)
              res (start-run-for-mission s0 signal mid {:provider prov :model (:model parsed) :role (or (:role last-r) :worker) :prompt prompt})
              tag (str (name (:provider res)) (when (:model res) (str "/" (:model res))))
              reply (str "Retried " mid " -> " (:run-id res) " [" tag "] — " (:reason res))
              e-d (ev signal :desk/entry nil {:from :utkik :mission-id mid :text reply})
              s1 (apply-events (:state res) [e-d])]
          {:state s1 :events (vec (concat (when e-ph [e-ph]) (:events res) [e-d]))
           :directives (:directives res) :reply reply})

        (:is-cancel parsed)
        (let [res (core/step-mission (:phase m) :cancel-mission owner?)]
          (when-let [e (:error res)]
            (throw (ex-info (str "Cannot cancel " mid ": " (name e)) {:error e})))
          (let [ar (active-run m)
                e1 (ev signal :mission/phase-changed mid {:phase (:ok res) :reason "cancelled by owner"})
                e2 (ev signal :desk/entry nil {:from :utkik :mission-id mid
                                               :text (str "Cancelled " mid (when ar (str " (stopping " (:id ar) ")")))})
                s1 (apply-events state [e1 e2])
                [dirs s2] (if ar
                            (let [[d sx] (dir s1 signal :control :provider/cancel mid
                                              {:run-id (:id ar) :provider (:provider ar)})]
                              [[d] sx])
                            [[] s1])]
            {:state s2 :events [e1 e2] :directives dirs :reply (str "Cancelled " mid)}))

        (:is-archive parsed)
        (let [e1 (ev signal :mission/archived mid {:archived true})
              e2 (ev signal :desk/entry nil {:from :utkik :mission-id mid :text (str "Archived " mid)})
              s1 (apply-events state [e1 e2])]
          {:state s1 :events [e1 e2] :directives [] :reply (str "Archived " mid)})

        (:is-reopen parsed)
        (let [res (core/step-mission (:phase m) :reopen-mission owner?)]
          (when-let [e (:error res)]
            (throw (ex-info (str "Cannot reopen " mid ": " (name e)) {:error e})))
          (let [e1 (ev signal :mission/phase-changed mid {:phase (:ok res) :reason "reopened"})
                e2 (ev signal :mission/archived mid {:archived false})
                e3 (ev signal :desk/entry nil {:from :utkik :mission-id mid :text (str "Reopened " mid)})
                s1 (apply-events state [e1 e2 e3])]
            {:state s1 :events [e1 e2 e3] :directives [] :reply (str "Reopened " mid)}))

        (and open-gate? (or (:is-approve parsed) (:is-dismiss parsed) (not= :approval (:kind gate))))
        (let [action (cond (:is-dismiss parsed) :dismiss
                           (:is-approve parsed) :approve
                           :else :reply)
              gres (core/step-gate (:state gate) (:kind gate) action (:version gate) (:version gate) owner?)]
          (when-let [e (:error gres)]
            (throw (ex-info (str "Gate refused (" (name e) "): " mid) {:error e})))
          (let [answer-text (str/trim (str/replace (str (:clean parsed))
                                                   #"(?i)^/?(?:approve|lgtm|ship|accept|dismiss|reject|skip|answer|reply)\s*(?:@?M\d+)?\s*[:,-]?\s*" ""))
                park? (and (= :resolved (:ok gres))
                           (= :triage (:kind gate))
                           (boolean (re-find #"(?i)^park\b" answer-text)))
                gate-outcome (when (= :triage (:kind gate))
                               (cond
                                 (= :dismissed (:ok gres)) :dismissed
                                 park? :parked
                                 (= :resolved (:ok gres)) :accepted
                                 :else nil))
                e-gate (ev signal :gate/resolved mid (cond-> {:state (:ok gres) :action action
                                                              :text (when-not (str/blank? answer-text) answer-text)}
                                                       gate-outcome (assoc :gate-outcome gate-outcome)))
                s0 (apply-events state [e-gate])
                verb (case action :approve "Approved" :dismiss "Dismissed" :reply "Answered" (str/capitalize (name action)))]
            (cond
              (and (= :resolved (:ok gres)) (= :awaiting-approval (:phase m)))
              (let [mres (core/step-mission (:phase m) :approve-plan owner?)]
                (when-let [e (:error mres)]
                  (throw (ex-info (str "Mission transition refused: " (name e)) {:error e})))
                (let [e-ph (ev signal :mission/phase-changed mid {:phase (:ok mres) :reason "plan approved"})
                      s1 (apply-events s0 [e-ph])
                      def-p (get-in state [:policy :default-provider])
                      impl-prov (or (:provider parsed)
                                    (when (= :replay def-p) :replay)
                                    (get-in state [:policy :implementer-provider]))
                      prompt (str "Implement the approved plan for " mid " (" (:title m) ").\n"
                                  (when-let [sp (:spec gate)] (str "Plan:\n" sp "\n"))
                                  (when-not (str/blank? answer-text) (str "Owner note: " answer-text)))
                      {:keys [state events directives run-id provider]}
                      (start-run-for-mission s1 signal mid {:provider impl-prov :role :implementer :prompt prompt})
                      reply (str "Approved " mid " -> dispatched " run-id " [" (name provider) "] on same mission.")
                      e-d (ev signal :desk/entry nil {:from :utkik :mission-id mid :text reply})
                      s2 (apply-events state [e-d])]
                  {:state s2 :events (vec (concat [e-gate e-ph] events [e-d]))
                   :directives directives :reply reply}))

              park?
              (let [e-arch (ev signal :mission/archived mid {:archived true})
                    reply (str "Parked & archived " mid ".")
                    e-d (ev signal :desk/entry nil {:from :utkik :mission-id mid :text reply})
                    s1 (apply-events s0 [e-arch e-d])]
                {:state s1 :events [e-gate e-arch e-d] :directives [] :reply reply})

              (and (= :resolved (:ok gres)) (= :triage (:kind gate)))
              (let [mres (core/step-mission (:phase m) :start-run owner?)
                    e-ph (when (:ok mres) (ev signal :mission/phase-changed mid {:phase (:ok mres) :reason "triage accepted"}))
                    s1 (if e-ph (apply-events s0 [e-ph]) s0)
                    prompt (if-let [sp (:spec gate)]
                             (str (:title m) "\n\n" sp)
                             (:title m))
                    {:keys [state events directives run-id provider]}
                    (start-run-for-mission s1 signal mid {:provider (:provider parsed) :role :worker :prompt prompt})
                    reply (str "Accepted " mid " -> started " run-id " [" (name provider) "]")
                    e-d (ev signal :desk/entry nil {:from :utkik :mission-id mid :text reply})
                    s2 (apply-events state [e-d])]
                {:state s2
                 :events (vec (concat [e-gate] (when e-ph [e-ph]) events [e-d]))
                 :directives directives
                 :reply reply})

              (and (= :dismissed (:ok gres)) (= :triage (:kind gate)))
              (let [e-arch (ev signal :mission/archived mid {:archived true})
                    reply (str "Dismissed & archived " mid ".")
                    e-d (ev signal :desk/entry nil {:from :utkik :mission-id mid :text reply})
                    s1 (apply-events s0 [e-arch e-d])]
                {:state s1 :events [e-gate e-arch e-d] :directives [] :reply reply})

              (and (= :resolved (:ok gres)) (contains? #{:question :escalation} (:kind gate)))
              (let [last-r (last (:runs m))
                    ar (active-run m)
                    reply-body (if (str/blank? answer-text) "Proceed with recommended option" answer-text)
                    target-prov (or (:provider parsed) (:provider last-r))
                    varv-thread (or (:varv-thread gate)
                                    (when (= :varv (:provider last-r)) (:external-ref last-r)))
                    live-varv? (boolean (and varv-thread
                                             (= :varv target-prov)
                                             ar
                                             (contains? #{:starting :running} (:status ar))
                                             (= :varv (:provider ar))
                                             (= varv-thread (:external-ref ar))))]
                (cond
                  live-varv?
                  (let [reply (str "Answered " mid " (" reply-body ") -> replied live on " varv-thread ".")
                        e-d (ev signal :desk/entry nil {:from :utkik :mission-id mid :text reply})
                        s1 (apply-events s0 [e-d])
                        [d s2] (dir s1 signal :provider :provider/reply-ask mid
                                    {:run-id (:id ar) :provider :varv :external-ref varv-thread
                                     :ask-id (:varv-ask-id gate) :action action :answer reply-body})]
                    {:state s2 :events [e-gate e-d] :directives [d] :reply reply})

                  (and varv-thread (= :varv target-prov))
                  (let [prompt (str "Continue " mid " (" (:title m) ").\n"
                                    "Question: " (:title gate) "\n"
                                    "Owner answer: " reply-body)
                        mres (core/step-mission (:phase m) :start-run owner?)
                        e-ph (when (:ok mres) (ev signal :mission/phase-changed mid {:phase (:ok mres) :reason "question answered"}))
                        s1 (if e-ph (apply-events s0 [e-ph]) s0)
                        {:keys [state events directives run-id]}
                        (start-run-for-mission s1 signal mid
                                               {:provider :varv
                                                :model (:model parsed)
                                                :role (or (:role last-r) :worker)
                                                :prompt prompt
                                                :resume-thread varv-thread
                                                :reply-ask {:ask-id (:varv-ask-id gate)
                                                            :action action
                                                            :answer reply-body}})
                        reply (str "Answered " mid " (" reply-body ") -> resumed " varv-thread " (" run-id ").")
                        e-d (ev signal :desk/entry nil {:from :utkik :mission-id mid :text reply})
                        s2 (apply-events state [e-d])]
                    {:state s2
                     :events (vec (concat [e-gate] (when e-ph [e-ph]) events [e-d]))
                     :directives directives
                     :reply reply})

                  :else
                  (let [prompt (str "Continue " mid " (" (:title m) ").\n"
                                    "Question: " (:title gate) "\n"
                                    "Owner answer: " reply-body)
                        mres (core/step-mission (:phase m) :start-run owner?)
                        e-ph (when (:ok mres) (ev signal :mission/phase-changed mid {:phase (:ok mres) :reason "question answered"}))
                        s1 (if e-ph (apply-events s0 [e-ph]) s0)
                        {:keys [state events directives run-id provider]}
                        (start-run-for-mission s1 signal mid {:provider target-prov
                                                              :model (:model parsed)
                                                              :role (or (:role last-r) :worker)
                                                              :prompt prompt})
                        reply (str "Answered " mid " (" reply-body ") -> resumed " run-id " [" (name provider) "].")
                        e-d (ev signal :desk/entry nil {:from :utkik :mission-id mid :text reply})
                        s2 (apply-events state [e-d])]
                    {:state s2
                     :events (vec (concat [e-gate] (when e-ph [e-ph]) events [e-d]))
                     :directives directives
                     :reply reply})))

              (and (= :dismissed (:ok gres)) (:varv-thread gate) (:varv-ask-id gate))
              (let [reply (str verb " gate on " mid " (" (:varv-thread gate) ").")
                    e-d (ev signal :desk/entry nil {:from :utkik :mission-id mid :text reply})
                    s1 (apply-events s0 [e-d])
                    [d s2] (dir s1 signal :provider :provider/reply-ask mid
                                {:provider :varv :external-ref (:varv-thread gate)
                                 :ask-id (:varv-ask-id gate) :action :dismiss :answer answer-text})]
                {:state s2 :events [e-gate e-d] :directives [d] :reply reply})

              :else
              (let [reply (str verb " gate on " mid ".")
                    e-d (ev signal :desk/entry nil {:from :utkik :mission-id mid :text reply})
                    s1 (apply-events s0 [e-d])]
                {:state s1 :events [e-gate e-d] :directives [] :reply reply}))))

        (and open-gate? (= :approval (:kind gate)) (= :awaiting-approval (:phase m)))
        (let [gres (core/step-gate (:state gate) :approval :dismiss (:version gate) (:version gate) owner?)]
          (when-let [e (:error gres)]
            (throw (ex-info (str "Gate refused (" (name e) "): " mid) {:error e})))
          (let [mres (core/step-mission (:phase m) :start-design owner?)]
            (when-let [e (:error mres)]
              (throw (ex-info (str "Mission transition refused: " (name e)) {:error e})))
            (let [feedback (str/trim (str/replace (str (:clean parsed)) #"(?i)^(?:@?M\d+\s*)?/?(?:revise|changes?)\s*(?:@?M\d+)?\s*[:,-]?\s*" ""))
                  feedback (if (str/blank? feedback) "Revise the proposed plan" feedback)
                  e-gate (ev signal :gate/resolved mid {:state (:ok gres) :action :dismiss :text feedback})
                  e-ph (ev signal :mission/phase-changed mid {:phase (:ok mres) :reason "revision requested"})
                  s1 (apply-events state [e-gate e-ph])
                  def-p (get-in state [:policy :default-provider])
                  arch-p (or (:provider parsed)
                             (when (= :replay def-p) :replay)
                             (get-in state [:policy :architect-provider]))
                  prompt (str "Revise the plan for " mid " (" (:title m) ").\n"
                              (when-let [sp (:spec gate)] (str "Previous plan:\n" sp "\n"))
                              "Owner revision notes: " feedback)
                  {:keys [state events directives run-id provider]}
                  (start-run-for-mission s1 signal mid {:provider arch-p :model (:model parsed) :role :architect :prompt prompt})
                  reply (str "Revising " mid " -> dispatched " run-id " [" (name provider) " · architect].")
                  e-d (ev signal :desk/entry nil {:from :utkik :mission-id mid :text reply})
                  s2 (apply-events state [e-d])]
              {:state s2
               :events (vec (concat [e-gate e-ph] events [e-d]))
               :directives directives
               :reply reply})))

        :else
        (let [ar (active-run m)
              active? (boolean (and ar (contains? #{:starting :running} (:status ar))))
              caps (when ar (get-in state [:providers (:provider ar)]))
              delivery (core/select-delivery active? (boolean (:can-steer caps)) false)
              msg (str/trim (str/replace (:clean parsed) #"(?i)^@?M\d+\s*[:,-]?\s*" ""))
              msg (if (str/blank? msg) (:clean parsed) msg)]
          (case delivery
            :steer-live
            (let [e1 (ev signal :run/steered mid {:run-id (:id ar) :text msg})
                  reply (str "Steered " mid "/" (:id ar) " [" (name (:provider ar)) "] live.")
                  e2 (ev signal :desk/entry nil {:from :utkik :mission-id mid :text reply})
                  s1 (apply-events state [e1 e2])
                  [d s2] (dir s1 signal :provider :provider/steer mid
                              {:run-id (:id ar) :provider (:provider ar) :text msg})]
              {:state s2 :events [e1 e2] :directives [d] :reply reply})

            :queue-after-turn
            (let [qid (str "Q-" (:id signal))
                  e1 (ev signal :mission/prompt-queued mid {:id qid :text msg})
                  reply (str "Queued follow-up on " mid " (" (name (:provider ar)) " queues until " (:id ar) " settles).")
                  e2 (ev signal :desk/entry nil {:from :utkik :mission-id mid :text reply})
                  s1 (apply-events state [e1 e2])]
              {:state s1 :events [e1 e2] :directives [] :reply reply})

            :start-turn
            (let [mres (core/step-mission (:phase m) :start-run owner?)
                  e-ph (when (:ok mres) (ev signal :mission/phase-changed mid {:phase (:ok mres) :reason "follow-up turn"}))
                  s0 (if e-ph (apply-events state [e-ph]) state)
                  {:keys [state events directives run-id provider]}
                  (start-run-for-mission s0 signal mid {:provider (:provider parsed) :model (:model parsed) :role :worker :prompt msg})
                  reply (str "Started follow-up " run-id " [" (name provider) "] on " mid ".")
                  e-d (ev signal :desk/entry nil {:from :utkik :mission-id mid :text reply})
                  s1 (apply-events state [e-d])]
              {:state s1
               :events (vec (concat (when e-ph [e-ph]) events [e-d]))
               :directives directives
               :reply reply})))))))

(defn- handle-ops
  [state signal parsed]
  (case (:op-kind parsed)
    :status
    (let [reply (format-status-summary state)
          e1 (ev signal :desk/entry nil {:from :utkik :text reply})
          s1 (apply-events state [e1])]
      {:state s1 :events [e1] :directives [] :reply reply})

    :set-mode
    (let [m (:mode parsed)
          e1 (ev signal :policy/mode-set nil {:mode m})
          reply (str "Accept mode -> " (name m))
          quiet? (not= :desk/message (:type signal))
          e2 (when-not quiet? (ev signal :desk/entry nil {:from :utkik :text reply}))
          evs (vec (remove nil? [e1 e2]))]
      {:state (apply-events state evs) :events evs :directives [] :reply reply})

    (:freeze :unfreeze)
    (let [fr (= :freeze (:op-kind parsed))
          e1 (ev signal :policy/frozen-set nil {:frozen fr})
          reply (if fr "Autonomous loops FROZEN (in-flight steps finish; no new steps/triggers)."
                    "Autonomous loops UNFROZEN.")
          quiet? (not= :desk/message (:type signal))
          e2 (when-not quiet? (ev signal :desk/entry nil {:from :utkik :text reply}))
          evs (vec (remove nil? [e1 e2]))]
      {:state (apply-events state evs) :events evs :directives [] :reply reply})

    :set-default-provider
    (let [p (:default-provider parsed)
          e1 (ev signal :policy/default-provider-set nil {:provider p})
          reply (str "Default provider -> " (name p))
          quiet? (not= :desk/message (:type signal))
          e2 (when-not quiet? (ev signal :desk/entry nil {:from :utkik :text reply}))
          evs (vec (remove nil? [e1 e2]))]
      {:state (apply-events state evs) :events evs :directives [] :reply reply})

    :sync-fleet
    (let [reply "Syncing external fleet sensors…"
          [d s2] (dir state signal :sensor :sensor/sync-fleet nil {})]
      {:state s2 :events [] :directives [d] :reply reply})

    :restart-stuck
    (let [stuck (filterv #(= :stuck (:attention %)) (sorted-missions state))]
      (if (empty? stuck)
        (let [reply "No stuck missions to restart."
              e1 (ev signal :desk/entry nil {:from :utkik :text reply})]
          {:state (apply-events state [e1]) :events [e1] :directives [] :reply reply})
        (let [{:keys [state events directives restarted]}
              (reduce (fn [{:keys [state events directives restarted]} m]
                        (let [mid (:id m)
                              last-r (last (:runs m))
                              prompt (or (:prompt last-r) (:title m))
                              mres (core/step-mission (:phase m) :start-run true)
                              e-ph (when (:ok mres) (ev signal :mission/phase-changed mid {:phase (:ok mres) :reason "restarted by desk"}))
                              s0 (if e-ph (apply-events state [e-ph]) state)
                              res (start-run-for-mission s0 signal mid {:provider nil :role (:role last-r) :prompt prompt})]
                          {:state (:state res)
                           :events (into events (concat (when e-ph [e-ph]) (:events res)))
                           :directives (into directives (:directives res))
                           :restarted (conj restarted (str mid "/" (:run-id res) " [" (name (:provider res))
                                                           (when (:model res) (str "/" (:model res))) "]"))}))
                      {:state state :events [] :directives [] :restarted []}
                      stuck)
              reply (str "Restarted " (count restarted) " stuck mission(s): " (str/join ", " restarted))
              e-d (ev signal :desk/entry nil {:from :utkik :text reply})
              s2 (apply-events state [e-d])]
          {:state s2 :events (conj events e-d) :directives directives :reply reply})))))

(defn- handle-spawn-mission
  [state signal {:keys [title project cwd provider model fast? orchestrate? prompt]}]
  (let [mid (str "M" (:next-mission state))
        short-title (sanitize-mission-title (or title prompt))
        full-prompt (or prompt title short-title)
        phase (if orchestrate? :designing :running)
        role (if orchestrate? :architect :worker)
        route (auto-route-task state {:requested provider :requested-model model :fast? (boolean fast?)
                                      :role role :prompt full-prompt :title short-title})
        e-m (ev signal :mission/created mid {:id mid :title short-title :project project :cwd cwd
                                             :phase phase :provider (:provider route)})
        s0 (apply-events state [e-m])
        {:keys [state events directives run-id provider model reason]}
        (start-run-for-mission s0 signal mid {:provider (:provider route) :model (:model route) :reason (:reason route)
                                              :role role :prompt full-prompt :cwd cwd})
        tag (str (name provider) (when model (str "/" model)) " · " (name role))
        reply (format "Opened %s (%s) -> %s [%s] — %s"
                      mid short-title run-id tag reason)
        e-d (ev signal :desk/entry nil {:from :utkik :mission-id mid :text reply})
        s1 (apply-events state [e-d])]
    {:state s1
     :events (vec (concat [e-m] events [e-d]))
     :directives directives
     :mission-id mid
     :run-id run-id
     :reply reply}))

(def ^:private confirm-proposal-re
  #"(?i)^(?:go|yes|yep|yeah|do\s+it|proceed|run\s+it|run\s+that|ok|okay|sure)[.!]?$")

(defn extract-proposed-cmd
  "Extracts an optional confirmable desk command from an orchestrator reply.
   Returns {:text cleaned-text :proposed-cmd cmd-or-nil}."
  [reply]
  (let [raw (str/trim (str (or reply "")))]
    (if-let [m (re-find #"(?im)^[ \t]*PROPOSED_CMD:[ \t]*`?([^\n`]+?)`?[ \t]*$" raw)]
      (let [cmd (str/trim (second m))
            cleaned (str/trim (str/replace raw #"(?im)\n?[ \t]*PROPOSED_CMD:[ \t]*`?[^\n`]+?`?[ \t]*$" ""))]
        {:text (if (str/blank? cleaned)
                 (str "Proposed command (reply `go` to run): `" cmd "`")
                 (str cleaned "\n\nReply `go` to run: `" cmd "`"))
         :proposed-cmd (not-empty cmd)})
      (if-let [m2 (re-find #"(?is)\*\*(?:recommended command|run this on the desk)[^*]*\*\*[^\n]*\n+`([^\n`]+)`" raw)]
        {:text raw :proposed-cmd (not-empty (str/trim (second m2)))}
        {:text raw :proposed-cmd nil}))))

(defn cmd
  "Pure Jido `cmd(state, signal)` entrypoint.
   Returns {:state next-state :events [...] :directives [...] :reply ...}."
  [state signal]
  (let [{:keys [verdict rule]} (admit-or-throw! state signal)]
    (when (= :reject verdict)
      (throw (ex-info (str "Signal rejected by Z3 policy gate: " (:type signal) " from " (:source signal))
                      {:error :policy-rejected :signal signal})))
    (let [e-sig (when (not= :run/delta (:type signal))
                  (ev signal :signal/recorded (:subject signal) (dissoc signal :data)))
          s0 (if e-sig (apply-events state [e-sig]) state)
          out
          (case (:type signal)
            :desk/message
            (let [{:keys [text project cwd provider model orchestrate fast chat mission]} (:data signal)
                  pending-prop (:pending-proposal s0)
                  open-gates? (boolean (some #(= :needs-you (:attention %)) (sorted-missions s0)))
                  confirm-prop? (and (not (str/blank? (str pending-prop)))
                                     (nil? provider) (nil? model) (nil? mission)
                                     (not orchestrate) (not fast) (not (true? chat))
                                     (not open-gates?)
                                     (boolean (re-matches confirm-proposal-re (str/trim (str text)))))
                  effective-text (if confirm-prop? pending-prop text)
                  parsed (parse-desk-text s0 effective-text)
                  ov-provider (or (some-> provider keyword) (:provider parsed))
                  ov-model (or (resolve-model-alias model) (:model parsed))
                  ov-orch (or (boolean orchestrate) (:explicit-orchestrate parsed))
                  ov-fast (or (boolean fast) (:is-fast parsed))
                  ov-target (or (when (and mission (contains? (:missions s0) (str mission))) (str mission))
                                (:target parsed))
                  ov-chat (cond
                            (true? chat) true
                            (false? chat) false
                            confirm-prop? false
                            (or ov-orch ov-target (and ov-provider (not= :auto ov-provider))) false
                            :else (:is-chat parsed))
                  parsed' (assoc parsed
                                 :provider ov-provider
                                 :model ov-model
                                 :target ov-target
                                 :is-fast ov-fast
                                 :explicit-orchestrate ov-orch
                                 :is-chat ov-chat
                                 :explicit-spawn (boolean (and (nil? ov-target) (not (:is-ops parsed)) (not ov-chat))))
                  silent-op? (and (:is-ops parsed') (= :sync-fleet (:op-kind parsed')))
                  e-human (when-not silent-op? (ev signal :desk/entry nil {:from :human :text text}))
                  s1 (if e-human (apply-events s0 [e-human]) s0)
                  res (if (:is-chat parsed')
                        (let [[d s2] (dir s1 signal :provider :desk/chat nil
                                          {:text (:clean parsed')
                                           :provider (or ov-provider (get-in s1 [:policy :default-provider]))
                                           :model ov-model
                                           :cwd cwd})]
                          {:state s2 :events [] :directives [d] :reply "Thinking…"})
                        (let [intent (core/classify-intent {:targets-mission (boolean (:target parsed'))
                                                            :is-ops (:is-ops parsed')
                                                            :explicit-orchestrate (:explicit-orchestrate parsed')
                                                            :explicit-spawn (:explicit-spawn parsed')})]
                          (case intent
                            :ops (handle-ops s1 signal parsed')
                            :steer-mission (handle-steer-mission s1 signal (:target parsed') parsed')
                            :orchestrate (handle-spawn-mission s1 signal {:title (:clean parsed')
                                                                          :prompt (:clean parsed')
                                                                          :project project :cwd cwd
                                                                          :provider (:provider parsed')
                                                                          :model (:model parsed')
                                                                          :fast? (:is-fast parsed')
                                                                          :orchestrate? true})
                            :spawn-run (handle-spawn-mission s1 signal {:title (:clean parsed')
                                                                        :prompt (:clean parsed')
                                                                        :project project :cwd cwd
                                                                        :provider (:provider parsed')
                                                                        :model (:model parsed')
                                                                        :fast? (:is-fast parsed')
                                                                        :orchestrate? false}))))]
              (if e-human (update res :events #(into [e-human] %)) res))

            :desk/reply
            (let [{:keys [text proposed-cmd]} (extract-proposed-cmd (get-in signal [:data :text] ""))
                  e1 (when-not (str/blank? text)
                       (ev signal :desk/entry nil (cond-> {:from :utkik :text text}
                                                    proposed-cmd (assoc :proposed-cmd proposed-cmd))))]
              (if e1
                {:state (apply-events s0 [e1]) :events [e1] :directives [] :reply text}
                {:state s0 :events [] :directives [] :reply :ok}))

            :mission/create
            (let [{:keys [title prompt project cwd provider orchestrate?]} (:data signal)]
              (handle-spawn-mission s0 signal {:title title :prompt (or prompt title)
                                               :project project :cwd cwd :provider provider
                                               :orchestrate? (boolean orchestrate?)}))

            :mission/steer
            (let [mid (:subject signal)
                  text (get-in signal [:data :text])]
              (handle-steer-mission s0 signal mid (assoc (parse-desk-text s0 text) :target mid :clean text)))

            :mission/cancel
            (handle-steer-mission s0 signal (:subject signal) {:is-cancel true :clean "cancel"})

            :mission/reopen
            (handle-steer-mission s0 signal (:subject signal) {:is-reopen true :clean "reopen"})

            :mission/archive
            (handle-steer-mission s0 signal (:subject signal) {:is-archive true :clean "archive"})

            :mission/propose-plan
            (let [mid (:subject signal)
                  m (get-in s0 [:missions mid])
                  {:keys [summary spec]} (:data signal)
                  mres (core/step-mission (:phase m) :propose-plan false)]
              (when-let [e (:error mres)]
                (throw (ex-info (str "Cannot propose plan on " mid ": " (name e)) {:error e})))
              (let [gid (str "G" (:next-gate s0))
                    e1 (ev signal :mission/phase-changed mid {:phase (:ok mres) :reason "plan proposed"})
                    e2 (ev signal :gate/opened mid {:id gid :kind :approval :title (str "Approve plan for " mid)
                                                    :details summary :spec spec :options ["Approve & build" "Revise"]})
                    reply (str "● " mid " needs approval: " summary " (reply 'approve " mid "' to launch)")
                    e3 (ev signal :desk/entry nil {:from :utkik :mission-id mid :gate-ref gid :text reply})
                    s1 (apply-events s0 [e1 e2 e3])]
                {:state s1 :events [e1 e2 e3] :directives [] :reply reply}))

            :mission/escalate
            (let [mid (:subject signal)
                  m (get-in s0 [:missions mid])
                  {:keys [reason]} (:data signal)
                  mres (core/step-mission (:phase m) :escalate-gap false)]
              (when-let [e (:error mres)]
                (throw (ex-info (str "Cannot escalate " mid ": " (name e)) {:error e})))
              (let [e1 (ev signal :mission/phase-changed mid {:phase (:ok mres) :reason (str "escalated: " reason)})
                    s1 (apply-events s0 [e1])
                    def-p (get-in s1 [:policy :default-provider])
                    arch-p (if (= :replay def-p) :replay (get-in s1 [:policy :architect-provider]))
                    res (start-run-for-mission s1 signal mid
                                               {:provider arch-p :role :architect
                                                :prompt (str "Design gap escalated on " mid ": " reason)})
                    reply (str "Escalated " mid " back to architect (" (:run-id res) " [" (name (:provider res)) "]): " reason)
                    e2 (ev signal :desk/entry nil {:from :utkik :mission-id mid :text reply})
                    s2 (apply-events (:state res) [e2])]
                {:state s2 :events (vec (concat [e1] (:events res) [e2]))
                 :directives (:directives res) :reply reply}))

            :gate/open
            (let [mid (:subject signal)
                  {:keys [kind title details options recommended spec
                          varv-thread varv-ask-id varv-asks-version varv-options]} (:data signal)
                  gid (str "G" (:next-gate s0))
                  e1 (ev signal :gate/opened mid
                         (cond-> {:id gid :kind (or kind :question) :title title
                                  :details details :options (or options [])
                                  :recommended recommended :spec spec}
                           varv-thread (assoc :varv-thread varv-thread)
                           varv-ask-id (assoc :varv-ask-id varv-ask-id)
                           varv-asks-version (assoc :varv-asks-version varv-asks-version)
                           (seq varv-options) (assoc :varv-options (vec varv-options))))
                  reply (str "● " mid " asks: " title)
                  e2 (ev signal :desk/entry nil {:from :utkik :mission-id mid :gate-ref gid :text reply})
                  s1 (apply-events s0 [e1 e2])]
              {:state s1 :events [e1 e2] :directives [] :reply reply})

            :gate/resolve
            (let [mid (:subject signal)
                  m (get-in s0 [:missions mid])
                  gate (:gate m)
                  {:keys [action text expected-version]} (:data signal)
                  act (keyword action)
                  exp (or expected-version (:version gate) 1)
                  owner? (= :owner (:actor signal))
                  gres (core/step-gate (or (:state gate) :resolved) (or (:kind gate) :question)
                                       act exp (or (:version gate) 0) owner?)]
              (when-let [e (:error gres)]
                (throw (ex-info (str "Gate action refused: " (name e)) {:error e})))
              (handle-steer-mission s0 signal mid
                                    {:target mid
                                     :clean (or text (name act))
                                     :is-approve (= :approve act)
                                     :is-dismiss (= :dismiss act)}))

            :run/started
            (let [e1 (ev signal :run/started (:subject signal) (:data signal))]
              {:state (apply-events s0 [e1]) :events [e1] :directives [] :reply :ok})

            :run/delta
            (let [e1 (ev signal :run/delta (:subject signal) (:data signal))]
              {:state (apply-events s0 [e1]) :events [e1] :directives [] :reply :ok})

            :run/settled
            (let [mid (:subject signal)
                  {:keys [run-id provider output summary proposed-plan question keep-open-gate]} (:data signal)
                  e-set (ev signal :run/settled mid (:data signal))
                  s1 (apply-events s0 [e-set])
                  m1 (get-in s1 [:missions mid])]
              (cond
                (and proposed-plan (= :designing (:phase m1)))
                (let [mres (core/step-mission :designing :propose-plan false)
                      gid (str "G" (:next-gate s1))
                      e-ph (ev signal :mission/phase-changed mid {:phase (:ok mres) :reason "design proposed"})
                      e-g (ev signal :gate/opened mid {:id gid :kind :approval
                                                       :title (str "Approve design for " mid)
                                                       :details (or summary "Design ready for approval")
                                                       :spec proposed-plan
                                                       :options ["Approve & build" "Request changes"]})
                      reply (str "● " mid " design ready (" run-id "). Approve to build.")
                      e-d (ev signal :desk/entry nil {:from :utkik :mission-id mid :gate-ref gid :text reply})
                      s2 (apply-events s1 [e-ph e-g e-d])]
                  {:state s2 :events [e-set e-ph e-g e-d] :directives [] :reply reply})

                question
                (let [gid (str "G" (:next-gate s1))
                      e-g (ev signal :gate/opened mid
                              (cond-> {:id gid :kind :question
                                       :title (:title question)
                                       :details (:details question)
                                       :options (or (:options question) [])
                                       :recommended (:recommended question)}
                                (:varv-thread question) (assoc :varv-thread (:varv-thread question))
                                (:varv-ask-id question) (assoc :varv-ask-id (:varv-ask-id question))
                                (:varv-asks-version question) (assoc :varv-asks-version (:varv-asks-version question))
                                (seq (:varv-options question)) (assoc :varv-options (vec (:varv-options question)))))
                      reply (str "● " mid " asks: " (:title question))
                      e-d (ev signal :desk/entry nil {:from :utkik :mission-id mid :gate-ref gid :text reply})
                      s2 (apply-events s1 [e-g e-d])]
                  {:state s2 :events [e-set e-g e-d] :directives [] :reply reply})

                (or keep-open-gate (= :open (get-in m1 [:gate :state])))
                {:state s1 :events [e-set] :directives [] :reply :ok}

                (seq (:queue m1))
                (let [next-q (first (:queue m1))
                      e-pop (ev signal :mission/queue-popped mid {:id (:id next-q)})
                      s2 (apply-events s1 [e-pop])
                      res (start-run-for-mission s2 signal mid {:provider provider :role :worker :prompt (:text next-q)})
                      reply (str "✓ " mid "/" run-id " settled; auto-started queued follow-up " (:run-id res) ".")
                      e-d (ev signal :desk/entry nil {:from :utkik :mission-id mid :text reply})
                      s3 (apply-events (:state res) [e-d])]
                  {:state s3
                   :events (vec (concat [e-set e-pop] (:events res) [e-d]))
                   :directives (:directives res)
                   :reply reply})

                :else
                (let [ev-fin (cond (= :running (:phase m1)) :finish-run
                                   (= :designing (:phase m1)) :finish-run
                                   :else nil)
                      mres (when ev-fin (core/step-mission (:phase m1) ev-fin false))
                      e-ph1 (when (:ok mres) (ev signal :mission/phase-changed mid {:phase (:ok mres)}))
                      s2 (if e-ph1 (apply-events s1 [e-ph1]) s1)
                      mres2 (when (= :verifying (:ok mres)) (core/step-mission :verifying :pass-verify false))
                      e-ph2 (when (:ok mres2) (ev signal :mission/phase-changed mid {:phase (:ok mres2)}))
                      s3 (if e-ph2 (apply-events s2 [e-ph2]) s2)
                      result (str/trim (or (first (remove str/blank? [output summary])) "Done."))
                      reply (str "✓ " mid " finished (" run-id " [" (name provider) "]):"
                                 (if (str/includes? result "\n") "\n\n" " ") result)
                      e-d (ev signal :desk/entry nil {:from :utkik :mission-id mid :text reply})
                      s4 (apply-events s3 [e-d])]
                  {:state s4
                   :events (vec (remove nil? [e-set e-ph1 e-ph2 e-d]))
                   :directives []
                   :reply reply})))

            :run/failed
            (let [mid (:subject signal)
                  m (get-in s0 [:missions mid])
                  {:keys [run-id provider error]} (:data signal)
                  e-f (ev signal :run/failed mid (:data signal))
                  mres (core/step-mission (:phase m) :fail-run false)
                  e-ph (when (:ok mres) (ev signal :mission/phase-changed mid {:phase (:ok mres)}))
                  reply (str "✖ " mid " failed (" run-id " [" (name provider) "]): " error)
                  e-d (ev signal :desk/entry nil {:from :utkik :mission-id mid :text reply})
                  s1 (apply-events s0 (remove nil? [e-f e-ph e-d]))]
              {:state s1 :events (vec (remove nil? [e-f e-ph e-d])) :directives [] :reply reply})

            :run/cancelled
            (let [e1 (ev signal :run/cancelled (:subject signal) (:data signal))]
              {:state (apply-events s0 [e1]) :events [e1] :directives [] :reply :ok})

            :policy/set-mode
            (handle-ops s0 signal {:op-kind :set-mode :mode (keyword (get-in signal [:data :mode]))})

            :policy/set-frozen
            (handle-ops s0 signal {:op-kind (if (get-in signal [:data :frozen]) :freeze :unfreeze)})

            :policy/set-loop-mode
            (let [lk (keyword (or (get-in signal [:data :loop-id]) :idea-forge))
                  m (keyword (get-in signal [:data :mode]))
                  e1 (ev signal :policy/loop-mode-set nil {:loop-id lk :mode m})]
              {:state (apply-events s0 [e1]) :events [e1] :directives []
               :reply (str "Loop " (name lk) " mode -> " (name m))})

            :loop/trigger
            (let [{:keys [loop-kind title items earlier-pitches dedup-key backend limits repo-root focus-path db-path]} (:data signal)
                  lk (keyword (or loop-kind :idea-forge))]
              (case verdict
                :observe-only
                (let [mid (str "M" (:next-mission s0))
                      gid (str "G" (:next-gate s0))
                      t (or title (str "Run " (name lk)))
                      e1 (ev signal :mission/created mid {:id mid :title t :phase :idle :provider :replay})
                      e2 (ev signal :gate/opened mid {:id gid :kind :triage :title (str "Observe: " t)
                                                      :details "Loop triggered in observe mode; accept to run."
                                                      :options ["Accept" "Dismiss"]})
                      reply (str "● [observe] " mid " loop trigger: " t)
                      e3 (ev signal :desk/entry nil {:from :system :mission-id mid :gate-ref gid :text reply})
                      s1 (apply-events s0 [e1 e2 e3])]
                  {:state s1 :events [e1 e2 e3] :directives [] :reply reply :mission-id mid :verdict :observe-only})

                (let [lid (str "L" (:next-loop s0))
                      t (or title (str (name lk) " run"))
                      e1 (ev signal :loop/started lid {:id lid :kind lk :title t
                                                       :source (:source signal) :dedup-key dedup-key
                                                       :backend backend :limits limits})
                      s1 (apply-events s0 [e1])
                      [d s2] (dir s1 signal :provider :loop/run-idea-forge lid
                                  {:loop-id lid :loop-kind lk :title t :items items
                                   :earlier-pitches (or earlier-pitches
                                                        (vec (keep :pitch-title (vals (:loops s1)))))
                                   :backend backend :limits limits
                                   :repo-root repo-root :focus-path focus-path :db-path db-path})]
                  {:state s2 :events [e1] :directives [d]
                   :loop-id lid :verdict verdict
                   :reply (str "Started loop " lid " (" (name lk) ")")})))

            :loop/step
            (let [e1 (ev signal :loop/step-finished (:subject signal) (:data signal))]
              {:state (apply-events s0 [e1]) :events [e1] :directives [] :reply :ok})

            :loop/complete
            (let [lid (:subject signal)
                  {:keys [outcome verdict pitch critic reason active-ms tokens]} (:data signal)]
              (if (and (= :pitched outcome) (map? pitch))
                (let [mid (str "M" (:next-mission s0))
                      gid (str "G" (:next-gate s0))
                      ptitle (str (:title pitch))
                      spec (str (when (:target_project pitch) (str "Project: " (:target_project pitch) "\n"))
                                (when (:rationale pitch) (str (:rationale pitch) "\n"))
                                (when (seq (:reasons critic))
                                  (str "\nCritic (" (or (:score critic) "?") "/10): " (str/join "; " (:reasons critic)))))
                      e-m (ev signal :mission/created mid {:id mid :title ptitle
                                                           :project (:target_project pitch)
                                                           :phase :idle :provider :auto :loop-id lid})
                      e-g (ev signal :gate/opened mid {:id gid :kind :triage
                                                       :title (str "Idea pitch (" lid "): " ptitle)
                                                       :details (or (:rationale pitch) "")
                                                       :spec spec
                                                       :options ["Build (spawn mission)" "Park"]
                                                       :recommended "Park"})
                      e-l (ev signal :loop/settled lid {:status :awaiting-gate :outcome :pitched
                                                        :mission-id mid :pitch-title ptitle
                                                        :active-ms active-ms :tokens tokens})
                      reply (str "● " lid " pitched " mid ": " ptitle)
                      e-d (ev signal :desk/entry nil {:from :system :mission-id mid :gate-ref gid :text reply})
                      s1 (apply-events s0 [e-m e-g e-l e-d])]
                  {:state s1 :events [e-m e-g e-l e-d] :directives [] :mission-id mid :loop-id lid :reply reply})
                (let [st (case outcome
                           :dropped :dropped
                           :retry-exhausted :dropped
                           :frozen :cancelled
                           :failed)]
                  (let [e-l (ev signal :loop/settled lid {:status st :outcome outcome
                                                          :pitch-title (:title pitch)
                                                          :reason reason
                                                          :active-ms active-ms :tokens tokens})
                        s1 (apply-events s0 [e-l])]
                    {:state s1 :events [e-l] :directives [] :loop-id lid
                     :reply (str "Loop " lid " ended (" (name outcome) ")"
                                 (when reason (str ": " reason)))}))))

            :provider/health
            (let [e1 (ev signal :provider/health-set nil (:data signal))]
              {:state (apply-events s0 [e1]) :events [e1] :directives [] :reply :ok})

            :sensor/request-sync
            (let [[d s1] (dir s0 signal :sensor :sensor/sync-fleet nil {})]
              {:state s1 :events [] :directives [d] :reply "Syncing external fleet sensors…"})

            :sensor/fleet-sync
            (let [e1 (ev signal :sensor/fleet-synced nil (:data signal))
                  {:keys [agy varv]} (:data signal)
                  reply (format "Fleet synced: %d agy · %d varv active items."
                                (count agy) (count varv))]
              {:state (apply-events s0 [e1]) :events [e1] :directives [] :reply reply})

            :sensor/agy-hook
            (let [e1 (ev signal :sensor/agy-hook-seen nil (:data signal))]
              {:state (apply-events s0 [e1]) :events [e1] :directives [] :reply :ok})

            :sensor/anomaly
            (let [{:keys [title details]} (:data signal)
                  mid (str "M" (:next-mission s0))]
              (case verdict
                :observe-only
                (let [gid (str "G" (:next-gate s0))
                      e1 (ev signal :mission/created mid {:id mid :title title :phase :idle :provider (:provider rule)})
                      e2 (ev signal :gate/opened mid {:id gid :kind :triage :title (str "Triage: " title)
                                                      :details (str details " (observe mode; accept to dispatch)")
                                                      :options ["Accept" "Dismiss"]})
                      reply (str "● [observe] " mid " anomaly: " title " (approve/accept to run)")
                      e3 (ev signal :desk/entry nil {:from :system :mission-id mid :gate-ref gid :text reply})
                      s1 (apply-events s0 [e1 e2 e3])]
                  {:state s1 :events [e1 e2 e3] :directives [] :reply reply :mission-id mid :verdict :observe-only})

                :admit-inferred
                (assoc (handle-spawn-mission s0 signal {:title title :prompt (str title "\n" details)
                                                        :provider (:provider rule) :orchestrate? false})
                       :verdict :admit-inferred))))]
      (if e-sig (update out :events #(into [e-sig] %)) out))))
