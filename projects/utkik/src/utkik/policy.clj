(ns utkik.policy
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str])
  (:import [java.security MessageDigest]))

(defn sha256-hex
  ^String [^String s]
  (let [md (MessageDigest/getInstance "SHA-256")
        bs (.digest md (.getBytes (str s) "UTF-8"))]
    (apply str (map #(format "%02x" (bit-and 0xff (int %))) bs))))

(defn canonical-str
  "Deterministic EDN rendering of X (maps sorted by key, sets sorted) so
  identical policies always hash to the same :policy-ver."
  [x]
  (letfn [(norm [v]
            (cond
              (map? v) (into (sorted-map-by #(compare (pr-str %1) (pr-str %2)))
                             (map (fn [[k val]] [k (norm val)])) v)
              (set? v) (into (sorted-set-by #(compare (pr-str %1) (pr-str %2)))
                             (map norm) v)
              (vector? v) (mapv norm v)
              (seq? v) (mapv norm v)
              :else v))]
    (pr-str (norm x))))

(defn default-spec-dir []
  (str (fs/path (System/getProperty "user.home") "guix" "docs")))

(defn default-policy
  "Built-in safe defaults: inferred work starts in :observe mode, Neon
  design specs live under ~/guix/docs, core systems default to :big-design,
  and smaller repos default to :small-project."
  []
  {:accept-mode :observe
   :spec-dir (default-spec-dir)
   :neon-model "Gemini Neon (Medium)"
   :neon-effort "medium"
   :escalation-model "Gemini Neon (High)"
   :escalation-effort "high"
   :jev {:threshold 0.75}
   :varv {:trivial {:workflow :quick :model "claude/claude-sonnet-5-5"}
          :small-project {:workflow :quick :model "claude/claude-sonnet-5-5"}
          :implementation {:workflow :change :model "claude/claude-opus-5-6"}}
   :budget {:daily-claude-teq 45000000
            :daily-agy-tokens 25000000
            :downgrade-at 0.70
            :pause-inferred-at 0.85
            :downgrade-varv-model "claude/claude-sonnet-5-5"
            :downgrade-neon-model "Gemini Neon (Low)"
            :downgrade-neon-effort "low"}
   :sources {:tern  {:listening true :allowed-actors #{:owner}}
             :popup {:listening true :allowed-actors #{:owner}}
             :cli   {:listening true :allowed-actors #{:owner}}
             :phone {:listening true :allowed-actors #{:owner}}
             :voice {:listening true :allowed-actors #{:owner}}
             :local {:listening true :allowed-actors #{:owner}}
             :obs   {:listening true :allowed-actors #{} :inferred true}
             :sim   {:listening true :allowed-actors #{} :inferred true}
             :dedup {:listening true :allowed-actors #{} :inferred true}}
   :rules [{:id :obs-high-anomaly
            :enabled true
            :source :obs
            :severities #{:high :medium}
            :tier :small-project
            :workflow :investigation
            :model "claude/claude-sonnet-5-5"
            :cooldown-minutes 120
            :project "guix"
            :description "Investigate high/medium obs laptop anomalies (crash loops, runaway daemons, critical disk); propose fix for approval."}
           {:id :sim-finding
            :enabled true
            :source :sim
            :severities #{:high :medium}
            :tier :small-project
            :workflow :change
            :model "claude/claude-sonnet-5-5"
            :cooldown-minutes 240
            :project "guix"
            :description "Fix deterministic simulation findings reported by sim-hunter."}
           {:id :dedup-gc
            :enabled true
            :source :dedup
            :severities #{:high :medium :low}
            :tier :small-project
            :workflow :change
            :model "claude/claude-sonnet-5-5"
            :cooldown-minutes 10080
            :project "guix"
            :description "Collapse one duplicate mechanism per layer and ratchet a structural lint rule (#2861)."}]
   :projects {"guix" {:tier :big-design :repo "~/guix"}
              "varv" {:tier :big-design :repo "~/guix" :subdir "projects/varv"}
              "utkik" {:tier :big-design :repo "~/guix" :subdir "projects/utkik"}
              "segel" {:tier :big-design :repo "~/guix" :subdir "projects/segel"}
              "kaj" {:tier :big-design :repo "~/guix" :subdir "projects/kaj"}
              "tern" {:tier :big-design :repo "~/guix" :subdir "projects/tern"}
              "malm" {:tier :big-design :repo "~/guix" :subdir "projects/malm"}
              "snabb" {:tier :big-design :repo "~/guix" :subdir "projects/snabb"}
              "virke" {:tier :big-design :repo "~/guix" :subdir "projects/virke"}
              "skal" {:tier :big-design :repo "~/guix" :subdir "projects/skal"}
              "spejare" {:tier :big-design :repo "~/guix" :subdir "projects/spejare"}
              "eko" {:tier :small-project :repo "~/guix" :subdir "projects/eko"}
              "moonshine-mini" {:tier :small-project :repo "~/guix" :subdir "projects/moonshine-mini"}
              "ane-d" {:tier :big-design :repo "~/guix" :subdir "projects/ane-d"}
              "agents-gw" {:tier :big-design :repo "~/guix" :subdir "projects/agents-gw"}
              "agents-ios" {:tier :big-design :repo "~/guix" :subdir "projects/agents-ios"}
              "second-brain" {:tier :small-project :repo "~/guix" :subdir "projects/second-brain"}
              "socratic" {:tier :small-project :repo "~/guix" :subdir "projects/socratic"}
              "oilfm" {:tier :small-project :repo "~/guix" :subdir "projects/oilfm"}
              "cv" {:tier :small-project :repo "~/projects/cv"}
              "iphone-agents" {:tier :small-project :repo "~/projects/iphone_agents"}
              "lca-lc-foundations" {:tier :small-project :repo "~/projects/langchain/lca-lc-foundations"}
              "research-lab" {:tier :small-project :repo "~/projects/langchain/research_lab"}
              "c-editor" {:tier :small-project :repo "~/src/c-editor"}
              "cljs-platformer" {:tier :small-project :repo "~/src/cljs-platformer"}
              "reader" {:tier :small-project :repo "~/projects/langchain/reader"}}})

(defn stamp-version
  [policy]
  (let [clean (dissoc policy :policy-ver)]
    (assoc clean :policy-ver (subs (sha256-hex (canonical-str clean)) 0 16))))

(defn policy-file []
  (or (System/getenv "UTKIK_POLICY_PATH")
      (str (fs/path (or (System/getenv "XDG_CONFIG_HOME")
                        (fs/path (System/getProperty "user.home") ".config"))
                    "utkik" "policy.edn"))))

(defn- deep-merge [a b]
  (if (and (map? a) (map? b))
    (merge-with deep-merge a b)
    b))

(defn load-policy
  "Loads policy from OPTS (:policy map, or :policy-path file, else
  policy-file when present), merged over default-policy and stamped with
  :policy-ver."
  ([] (load-policy {}))
  ([{:keys [policy policy-path]}]
   (let [base (default-policy)
         file-path (or policy-path (policy-file))
         from-file (when (and (nil? policy) file-path (fs/regular-file? file-path))
                     (edn/read-string (slurp (str file-path))))
         merged (cond-> base
                  from-file (deep-merge from-file)
                  policy (deep-merge policy))
         merged (update merged :spec-dir #(str (fs/expand-home (or % (default-spec-dir)))))]
     (stamp-version merged))))

(defn with-accept-mode
  [policy mode]
  (let [mode (keyword (name mode))]
    (when-not (#{:off :observe :auto} mode)
      (throw (ex-info (str "invalid accept-mode: " (pr-str mode)) {:error :invalid :allowed [:off :observe :auto]})))
    (stamp-version (assoc policy :accept-mode mode))))

(defn source-listening? [policy source]
  (boolean (get-in policy [:sources (keyword source) :listening])))

(defn actor-allowed? [policy source actor]
  (let [allowed (get-in policy [:sources (keyword source) :allowed-actors] #{})]
    (boolean (or (contains? allowed :*)
                 (contains? allowed (if (keyword? actor) actor (keyword (str actor))))))))

(defn match-rules
  [policy {:keys [source severity signature text]}]
  (let [src (some-> source keyword)
        sev (some-> severity keyword)]
    (vec (for [{:keys [id enabled severities sig-prefix pattern] rule-src :source} (:rules policy)
               :when (and (not= false enabled)
                          (or (nil? rule-src) (= src rule-src))
                          (or (nil? severities) (contains? severities sev))
                          (or (nil? sig-prefix) (and signature (str/starts-with? (str signature) sig-prefix)))
                          (or (nil? pattern) (and text (re-find (re-pattern pattern) (str text)))))]
           id))))

(defn rule-by-id [policy id]
  (some #(when (= id (:id %)) %) (:rules policy)))

(defn repo-default-big?
  "Whether PROJECT defaults to :big-design. Core repos configured as :big-design
  (or an explicit unknown repo name) fail safe to Gemini Neon. Requests with no
  project at all (nil: general questions, travel, printer/ops queries) do NOT
  default to :big-design unless tagged #design or confidently classified by Jev."
  [policy project]
  (if (or (nil? project) (str/blank? (str project)))
    false
    (let [tier (get-in policy [:projects (str project) :tier])]
      (not= :small-project tier))))

(defn infer-project
  "Best-effort project name from TEXT against POLICY's :projects map, or nil.
  Checks explicit @project / projects/<name> references first, then whole-word
  mentions of known project names (falling back to \"guix\" when make switch/home
  or multiple projects are mentioned)."
  [policy text]
  (let [s (str/lower-case (str text))
        names (->> (keys (:projects policy)) (map str) (sort-by #(- (count %))))
        explicit (some (fn [n]
                         (let [q (java.util.regex.Pattern/quote (str/lower-case n))]
                           (when (re-find (re-pattern (str "(?:^|[^a-z0-9_-])(?:@|projects/)" q "(?:$|[^a-z0-9_-])")) s)
                             n)))
                       names)]
    (or explicit
        (let [hits (vec (for [n names
                              :let [q (java.util.regex.Pattern/quote (str/lower-case n))]
                              :when (re-find (re-pattern (str "(?:^|[^a-z0-9_-])" q "(?:$|[^a-z0-9_-])")) s)]
                          n))
              guix-hit? (or (some #{"guix"} hits)
                            (boolean (re-find #"(?:^|\s)make\s+(?:switch|home|system|refresh|doctor|status|ci)\b" s)))
              non-guix (vec (remove #{"guix"} hits))]
          (cond
            (and (= 1 (count non-guix)) (not guix-hit?)) (first non-guix)
            (or guix-hit? (> (count non-guix) 1)) (when (contains? (:projects policy) "guix") "guix")
            (= 1 (count hits)) (first hits)
            :else nil)))))

(defn slugify
  [s]
  (let [clean (-> (str s)
                  str/lower-case
                  (str/replace #"[^a-z0-9]+" "-")
                  (str/replace #"^-+|-+$" ""))]
    (if (str/blank? clean) "untitled" (subs clean 0 (min 48 (count clean))))))

(defn default-spec-path
  [policy ticket-id title]
  (str (fs/path (fs/expand-home (or (:spec-dir policy) (default-spec-dir)))
                (str (str/lower-case (str ticket-id)) "-" (slugify title) "-design.html"))))

(defn spec-in-dir?
  [policy path]
  (when (and path (not (str/blank? (str path))))
    (let [root (str (fs/normalize (fs/absolutize (fs/expand-home (or (:spec-dir policy) (default-spec-dir))))))
          p (str (fs/normalize (fs/absolutize (fs/expand-home (str path)))))]
      (or (= p root) (str/starts-with? p (str root "/"))))))

(defn neon-dispatch-opts
  "Model and effort for a Gemini Neon assignment under POLICY and BUDGET.
  Escalations from an Opus implementer keep the stronger escalation model;
  ordinary design work steps down when the agy budget is throttled."
  [policy escalation? budget]
  (let [b (:budget policy)]
    (cond
      escalation?
      {:model (or (:escalation-model policy) (:neon-model policy))
       :effort (or (:escalation-effort policy) (:neon-effort policy))}
      (:downgrade-agy? budget)
      {:model (or (:downgrade-neon-model b) (:neon-model policy))
       :effort (or (:downgrade-neon-effort b) "low")}
      :else
      {:model (:neon-model policy)
       :effort (:neon-effort policy)})))

(defn varv-dispatch-opts
  "Workflow and model for a varv Worker assignment under POLICY, TIER, OPTS
  (:workflow :model :size) and BUDGET. Steps down to :downgrade-varv-model
  when the Claude budget is throttled unless an explicit model is already
  the downgrade model."
  [policy tier {:keys [workflow model size]} budget]
  (let [tier-key (if (and (= :small-project tier) (= :trivial size)) :trivial tier)
        defaults (get-in policy [:varv tier-key])
        wf (or workflow (:workflow defaults) (if (= :small-project tier) :quick :change))
        m (or model (:model defaults))
        m (if (:downgrade-varv? budget)
            (or (get-in policy [:budget :downgrade-varv-model]) m)
            m)]
    (cond-> {:workflow wf}
      m (assoc :model m))))

(defn revalidate-mandate
  "Whether MANDATE still holds under current POLICY (DeepSeek 002-authorization
  revalidation before dispatch/resume):
  - Source must still listen.
  - Explicit mandate requires actor still allowed.
  - Inferred mandate requires accept-mode :auto and every matched rule still enabled."
  [policy {:keys [source actor strength matched-rules]}]
  (and (source-listening? policy source)
       (case strength
         :explicit (actor-allowed? policy source actor)
         :inferred (and (= :auto (:accept-mode policy))
                        (seq matched-rules)
                        (every? #(let [r (rule-by-id policy %)]
                                   (and r (not= false (:enabled r))))
                                matched-rules))
         false)))