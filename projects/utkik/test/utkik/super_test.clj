(ns utkik.super-test
  "Utkik as super-agent base: versioned Policy, Jev tier classification with
  fail-safe to Gemini Neon, Neon Design Approval Law (specs in guix/docs),
  Opus child dispatch & design-gap escalation, obs inferred triggers across
  off/observe/auto, and PBT with reach claims."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [utkik.connector :as connector]
            [utkik.jev :as jev]
            [utkik.model :as m]
            [utkik.policy :as policy]
            [utkik.props :as props]
            [utkik.server :as server]))

(defn- temp-dir [] (str (fs/create-temp-dir {:prefix "utkik-super"})))

(defn- u [ctx command args]
  (server/handle ctx {:token (:token ctx) :command command :args args}))

(defn- with-super-daemon [opts f]
  (let [dir (temp-dir)
        spec-dir (str (fs/path dir "guix-docs"))
        _ (fs/create-dirs spec-dir)
        dispatched (atom [])
        pol (merge {:spec-dir spec-dir} (:policy opts))
        orig-agy (connector/connector :agy)
        orig-varv (connector/connector :varv)]
    (connector/register! {:source :agy :dispatch (fn [_ d] (swap! dispatched conj [:agy d]) [])})
    (connector/register! {:source :varv :dispatch (fn [_ d] (swap! dispatched conj [:varv d]) [])})
    (let [ctx (server/start! (merge {:dir dir :connectors [:agy :varv :local] :connectors? false
                                     :outbox-worker? false :policy pol}
                                    (dissoc opts :policy)))]
      (try
        (f ctx dispatched spec-dir)
        (finally
          (server/stop! ctx)
          (if orig-agy (connector/register! orig-agy) (connector/unregister! :agy))
          (if orig-varv (connector/register! orig-varv) (connector/unregister! :varv))
          (fs/delete-tree dir))))))

(deftest obs-inferred-modes-off-observe-auto
  (with-super-daemon
   {:jev-classify (fn [_ & _] {:available false :says-small false :confident false})}
   (fn [ctx dispatched _]
     (let [obs-trigger (fn [id]
                         {:id id :source :obs :actor :obs :kind :inferred
                          :severity :high :signature (str "crash:" id)
                          :title (str "wireplumber crashed (" id ")")
                          :text "auto-triage (high): wireplumber crashed 5 times"
                          :evidence "/tmp/ev.txt" :fix "restart wireplumber"})]
       (testing "default mode is :observe — emits triage card, starts no ticket or worker"
         (is (= :observe (:accept-mode (:ok (u ctx :policy {})))))
         (let [r (:ok (u ctx :ingest! (obs-trigger "w1")))]
           (is (= :observe-only (:verdict r)))
           (is (= [:obs-high-anomaly] (:matched-rules r)))
           (is (nil? (:ticket r)))
           (is (empty? @dispatched))
           (let [th (:ok (u ctx :thread {:id "obs:crash:w1"}))]
             (is (= :needs-decision (:bucket th)))
             (is (= :triage (:kind (first (:cards th))))))))

       (testing "mode :off suppresses inferred obs alerts completely"
         (u ctx :set-accept-mode! {:mode :off})
         (let [r (:ok (u ctx :ingest! (obs-trigger "w2")))]
           (is (= :reject (:verdict r)))
           (is (= :not-found (:error (u ctx :thread {:id "obs:crash:w2"}))))
           (is (empty? @dispatched))))

       (testing "explicit owner request still admits in :off mode"
         (let [r (:ok (u ctx :ingest! {:id "exp-1" :source :tern :actor :owner :kind :explicit
                                       :project "cv" :text "update job dates"}))]
           (is (= :admit-explicit (:verdict r)))
           (is (= :small-project (:tier r)))
           (is (= :varv (ffirst @dispatched)))))

       (testing "mode :auto admits obs rule as small-project Opus investigation"
         (u ctx :set-accept-mode! {:mode :auto})
         (let [r (:ok (u ctx :ingest! (obs-trigger "w3")))]
           (is (= :admit-inferred (:verdict r)))
           (is (= :small-project (:tier r)))
           (is (some? (:ticket r)))
           (is (= :varv (first (peek @dispatched))))))))))

(deftest jev-and-neon-design-approval-law
  (let [jev-mode (atom :down)]
    (with-super-daemon
     {:jev-classify (fn [_ & _]
                      (case @jev-mode
                        :down {:available false :says-small false :confident false}
                        :low-conf (jev/interpret {:choice "small_project" :probabilities {:small_project 0.60 :big_design 0.40} :confidence 0.5} 0.75)
                        :small-ok (jev/interpret {:choice "small_project" :probabilities {:small_project 0.91 :big_design 0.09} :confidence 0.9} 0.75)
                        :big-ok (jev/interpret {:choice "big_design" :probabilities {:big_design 0.88 :small_project 0.12} :confidence 0.85} 0.75)))}
     (fn [ctx dispatched spec-dir]
       (testing "Jev down or low-confidence on core repo fails safe to Gemini Neon (:big-design)"
         (let [r1 (:ok (u ctx :ingest! {:id "t-down" :source :tern :project "utkik" :text "redesign control plane"}))]
           (is (= :big-design (:tier r1)))
           (is (= :agy (first (peek @dispatched)))))
         (reset! jev-mode :low-conf)
         (let [r2 (:ok (u ctx :ingest! {:id "t-low" :source :tern :project "guix" :text "change sched"}))]
           (is (= :big-design (:tier r2)))))

       (testing "Jev high-confidence small_project routes directly to Opus"
         (reset! jev-mode :small-ok)
         (let [r3 (:ok (u ctx :ingest! {:id "t-small" :source :tern :project "guix" :text "fix typo in README"}))]
           (is (= :small-project (:tier r3)))
           (is (= :varv (first (peek @dispatched))))))

       (testing "#design tag overrides Jev small_project"
         (let [r4 (:ok (u ctx :ingest! {:id "t-tag" :source :tern :project "cv" :text "#design overhaul layout system"}))]
           (is (= :big-design (:tier r4)))
           (let [uid (:ticket r4)]
             (testing "Opus dispatch is refused by Z3 core before Neon design is approved"
               (is (= :design-approval-required
                      (:error (u ctx :dispatch-assignment! {:ticket uid :executor-role :opus-implementer})))))

             (testing "propose-plan refuses specs outside guix/docs"
               (is (= :invalid
                      (:error (u ctx :propose-plan! {:ticket uid :spec-path "/tmp/elsewhere.html"
                                                     :spec-body "<html></html>" :summary "bad path"})))))

             (testing "Neon proposes spec in guix/docs -> approval card -> owner approves -> Opus child tickets dispatch"
               (let [spec (str (fs/path spec-dir "u4-layout-design.html"))
                     body "<html><body>Neon Design Spec</body></html>"
                     prop-res (:ok (u ctx :propose-plan! {:ticket uid :spec-path spec :spec-body body
                                                          :summary "Layout architecture"
                                                          :children [{:title "CSS tokens" :project "cv" :brief "implement tokens"}
                                                                     {:title "Templates" :project "cv" :brief "update templates"}]}))
                     sha (:spec-sha prop-res)]
                 (is (= :awaiting-design-approval (:phase prop-res)))
                 ;; Still refused before owner approves!
                 (is (= :design-approval-required
                        (:error (u ctx :dispatch-assignment! {:ticket uid :executor-role :opus-implementer :spec-sha sha}))))
                 ;; Wrong spec-sha refused on approve-design!
                 (is (= :spec-mismatch
                        (:error (u ctx :approve-design! {:ticket uid :spec-sha "deadbeef"}))))
                 ;; Owner approves via standard card approve! (same path as Tern `a` / `utkik approve U4`)
                 (let [app (:ok (u ctx :approve! {:thread uid}))]
                   (is (= :implementing (:phase app)))
                   (is (= 2 (count (:children app))))
                   (let [child (first (:children app))]
                     ;; Mismatched spec-sha on child is refused by Z3 core!
                     (is (= :spec-mismatch
                            (:error (u ctx :dispatch-assignment! {:ticket child :executor-role :opus-implementer :spec-sha "stale"}))))
                     ;; Matching spec-sha allowed!
                     (is (:ok (u ctx :dispatch-assignment! {:ticket child :executor-role :opus-implementer :spec-sha sha})))))

                 (testing "Opus escalates design gap -> returns to Neon and revokes design-approved"
                   (let [esc (:ok (u ctx :escalate-design! {:ticket uid :reason "Grid constraint conflicts with print CSS"}))]
                     (is (= :designing (:phase esc)))
                     (is (= :agy (first (peek @dispatched))))
                     (is (= :design-approval-required
                            (:error (u ctx :dispatch-assignment! {:ticket uid :executor-role :opus-implementer :spec-sha sha}))))))

                 (testing "Owner stop withdraws mandate permanently"
                   (let [st (:ok (u ctx :stop-ticket! {:ticket uid :reason "No longer needed"}))]
                     (is (= :stopped (:phase st)))
                     (is (= :withdrawn (:mandate-status st)))
                     (is (= :mandate-inactive
                            (:error (u ctx :dispatch-assignment! {:ticket uid :executor-role :neon-architect})))))))))))))))

(def ^:private t0 1766140000000)

(def ^:private g-obs-steps
  "Swarm over two signatures: each case draws which steps it uses, their
  weights and a length."
  (let [g-sig (gen/elements ["crash:a" "oom"])
        gens {:fire (gen/tuple (gen/return :fire) g-sig (gen/elements [:high :medium]) (gen/elements ["it crashed" "it crashed again"]))
              :dismiss (gen/tuple (gen/return :dismiss) g-sig)
              :defer (gen/tuple (gen/return :defer) g-sig (gen/elements [1 1000 60000]))
              :accept (gen/tuple (gen/return :accept) g-sig)
              :advance (gen/tuple (gen/return :advance) (gen/elements [0 1 999 1000 60000 86400000]))}]
    (gen/let [active (gen/set (gen/elements (sort (keys gens))))
              weights (gen/vector (gen/choose 1 10) (inc (count active)))
              numbered (gen/elements [0 0 1 3])
              ;; A repeat while put off needs two steps first, which a uniform walk seldom takes.
              start (gen/frequency [[2 (gen/return [])]
                                    [1 (gen/let [sig g-sig ms (gen/elements [1 1000 60000])]
                                         [[:fire sig :high "it crashed"] [:defer sig ms] [:fire sig :high "it crashed again"]])]])
              steps (let [g (gen/frequency (mapv (fn [w a] [w (gens a)]) weights (cons :fire (sort active))))]
                      (gen/frequency [[3 (gen/vector g 1 10)] [1 (gen/vector g 11 40)]]))]
      {:numbered numbered :steps (into start steps)})))

(deftest a-signature-keeps-one-triage-card
  ;; kind 4, twin: the live card each signature should have. Promise: an
  ;; anomaly that repeats is one decision, however often it fires, one put off
  ;; stays put off, one dismissed stays away for a day, and one decided is
  ;; asked again only when it fires again.
  (props/check
   "one card per obs signature" 60 #{:repeated :fired-while-deferred :fired-after-decision :fired-while-dismissed :numbered-before}
   (prop/for-all [{:keys [numbered steps]} g-obs-steps]
     (let [clock (atom t0)
            twin (atom {})
            quiet-until (atom {})
            k (atom 0)]
       (with-super-daemon
        {:now (fn [] @clock) :jev-classify (fn [_ & _] {:available false :says-small false :confident false})}
        (fn [ctx _ _]
          ;; The log of a daemon from before: a numbered card for each firing, with a boolean :due.
          (dotimes [i numbered]
            (u ctx :upsert-thread! {:id "obs:oom" :title "oom"
                                    :cards [{:short-id (str (inc i)) :kind :triage :severity :high :text "oom" :due true
                                             :blocking false :stale-meta {:trigger (str "old" i) :matched-rules [:obs-high-anomaly]}}]}))
          (every?
           (fn [[op sig a b]]
             (let [state (get @twin sig)
                   old (when (= "oom" sig) numbered)
                   thread #(:ok (u ctx :thread {:id (str "obs:" sig)}))]
               (case op
                 :advance (do (swap! clock + sig) true)
                 :fire
                 (let [quiet? (and (= :decided state) (< @clock (get @quiet-until sig 0)))
                        live #(count (filter (comp #{:open :deferred} :state) %))
                       before (live (:cards (thread)))
                       r (:ok (u ctx :ingest! {:id (str "t" (swap! k inc)) :source :obs :actor :obs :kind :inferred
                                               :severity a :signature sig :title b :text b}))
                       cards (:cards (thread))
                       card (first (filter #(= (:card r) (:id %)) cards))]
                   (cond (pos? (or old 0)) (props/reached! :numbered-before)
                         (= :open state) (props/reached! :repeated)
                         (= :deferred state) (props/reached! :fired-while-deferred)
                         quiet? (props/reached! :fired-while-dismissed)
                          (= :decided state) (props/reached! :fired-after-decision))
                   (swap! twin assoc sig (if (or quiet? (= :deferred state)) :deferred :open))
                   (and (= (max 1 before) (live cards))
                        (<= (count cards) (inc (or old 0)))
                        (= b (:text card))
                        (nil? (:due card))
                        (or (pos? (or old 0)) (= (get @twin sig) (:state card)))))
                 (let [r (u ctx :triage! (cond-> {:thread (str "obs:" sig) :decision op}
                                           (= :defer op) (assoc :until (+ @clock a))))]
                   (when (and (:ok r) state)
                     (swap! twin assoc sig (if (= :defer op) :deferred :decided))
                     (swap! quiet-until assoc sig (if (= :dismiss op) (+ @clock m/dismiss-quiet-ms) 0)))
                   (or (some? old) (= (contains? #{:open :deferred} state) (contains? r :ok)))))))
           steps)))))))

(deftest override-tags-stay-out-of-titles
  ;; kind 4, round trip: words with tags strewn among them give the words back.
  (props/check
   "title without tags" 80 #{:big :small :looks-like-a-tag :only-tags}
   (prop/for-all [tag (gen/elements ["#design" "#neon" "#small" "#opus"])
                  words (gen/vector (gen/elements ["Refactor" "the" "inbox" "#design-system" "#smaller" "C#" "issue#design" "#42"]) 0 6)
                  at (gen/vector (gen/choose 0 6) 1 3)
                  in-title gen/boolean]
     (with-super-daemon
      {:jev-classify (fn [_ & _] {:available false :says-small false :confident false})}
      (fn [ctx _ _]
        (let [tagged (reduce (fn [ws i] (let [[a b] (split-at i ws)] (vec (concat a [tag] b)))) words at)
              text (str/join " " tagged)
              r (:ok (u ctx :ingest! (cond-> {:source :tern :project "cv" :text text} in-title (assoc :title text))))
              t (:ok (u ctx :ticket {:id (:ticket r)}))
              title (str/join " " words)
              big (contains? #{"#design" "#neon"} tag)
              spec (get-in t [:mandate :scope :spec-path])]
          (props/reached! (if big :big :small))
          (when (some #{"#design-system" "#smaller"} words) (props/reached! :looks-like-a-tag))
          (when (empty? words) (props/reached! :only-tags))
          (and (= (if big :big-design :small-project) (:tier r))
               ;; With nothing but tags, the tags are the only name there is.
               (= (if (seq words) title text) (:title t))
               (= big (some? spec))
               (or (not big) (empty? words)
                   (str/ends-with? spec (str "/u1-" (policy/slugify title) "-design.html"))))))))))

(deftest policy-expands-tilde-spec-dir
  (let [pol (policy/load-policy {:policy {:spec-dir "~/guix/docs"}})
        expected (str (fs/path (System/getProperty "user.home") "guix" "docs"))]
    (is (= expected (:spec-dir pol)))
    (is (true? (policy/spec-in-dir? pol (str expected "/u1-test-design.html"))))
    (is (true? (policy/spec-in-dir? pol "~/guix/docs/u1-test-design.html")))
    (is (false? (policy/spec-in-dir? pol "/tmp/escape.html")))))

(deftest super-ticket-mandate-property
  (props/check
   "Neon Design Law, obs mode gates, and stopped-mandate finality hold under arbitrary event sequences"
   60
   #{:opus-blocked-unapproved :obs-observed :obs-admitted :design-approved :escalated :stopped-terminal}
   (prop/for-all [ops (gen/vector
                       (gen/frequency
                        [[2 (gen/tuple (gen/return :mode) (gen/elements [:off :observe :auto]))]
                         [2 (gen/return [:obs])]
                         [3 (gen/return [:big])]
                         [3 (gen/return [:try-opus])]
                         [3 (gen/return [:propose])]
                         [3 (gen/return [:approve])]
                         [3 (gen/return [:escalate])]
                         [1 (gen/return [:stop])]])
                       10 24)]
     (with-super-daemon
      {:jev-classify (fn [_ & _] {:available false :says-small false :confident false})}
      (fn [ctx _ spec-dir]
        (let [big-id (atom nil)
              n (atom 0)
              ok (atom true)]
          (doseq [op ops]
            (let [k (swap! n inc)]
              (case (first op)
                :mode (u ctx :set-accept-mode! {:mode (second op)})
                :obs (let [mode (:accept-mode (:ok (u ctx :policy {})))
                           r (:ok (u ctx :ingest! {:id (str "o" k) :source :obs :actor :obs :kind :inferred
                                                   :severity :high :signature (str "s" k) :text "crash"}))]
                       (when (= :observe mode)
                         (when (not= :observe-only (:verdict r)) (reset! ok false))
                         (props/reached! :obs-observed))
                       (when (= :auto mode)
                         (when (not= :admit-inferred (:verdict r)) (reset! ok false))
                         (props/reached! :obs-admitted))
                       (when (= :off mode)
                         (when (not= :reject (:verdict r)) (reset! ok false))))
                :big (when-not @big-id
                       (let [r (:ok (u ctx :ingest! {:id (str "b" k) :source :tern :project "utkik" :text "big arch"}))]
                         (reset! big-id (:ticket r))))
                :try-opus (when-let [uid @big-id]
                            (let [t (:ok (u ctx :ticket {:id uid}))
                                  r (u ctx :dispatch-assignment! {:ticket uid :executor-role :opus-implementer
                                                                  :spec-sha (get-in t [:mandate :scope :spec-sha])})]
                              (when (and (= :active (get-in t [:mandate :status]))
                                         (not (get-in t [:mandate :design-approved])))
                                (when (not= :design-approval-required (:error r)) (reset! ok false))
                                (props/reached! :opus-blocked-unapproved))
                              (when (= :withdrawn (get-in t [:mandate :status]))
                                (when (not= :mandate-inactive (:error r)) (reset! ok false))
                                (props/reached! :stopped-terminal))))
                :propose (when-let [uid @big-id]
                           (u ctx :propose-plan! {:ticket uid
                                                  :spec-path (str (fs/path spec-dir (str uid "-v" k "-design.html")))
                                                  :spec-body (str "spec-" k)
                                                  :summary "plan"}))
                :approve (when-let [uid @big-id]
                           (when (:ok (u ctx :approve-design! {:ticket uid}))
                             (props/reached! :design-approved)))
                :escalate (when-let [uid @big-id]
                            (when (:ok (u ctx :escalate-design! {:ticket uid :reason "gap"}))
                              (props/reached! :escalated)))
                :stop (when-let [uid @big-id]
                        (u ctx :stop-ticket! {:ticket uid :reason "done"})))))
          @ok))))))

(deftest token-routing-obs-cooldown-and-budget-governor
  (let [clock (atom t0)]
    (with-super-daemon
     {:now (fn [] @clock)
      :jev-classify (fn [_ & _] (jev/interpret {:choice "trivial"
                                                :probabilities {:trivial 0.85 :small_project 0.10 :big_design 0.05}
                                                :confidence 0.85} 0.75))}
     (fn [ctx dispatched spec-dir]
       (testing "Jev :trivial and #quick route to :quick + Sonnet; :big-design uses Neon Medium and escalation uses Neon High"
         (let [r1 (:ok (u ctx :ingest! {:id "tr-1" :source :tern :project "guix" :text "fix typo in Makefile"}))
               [src1 d1] (peek @dispatched)]
           (is (= :small-project (:tier r1)))
           (is (= :varv src1))
           (is (= :quick (:workflow d1)))
           (is (= "claude/claude-sonnet-5-5" (:model d1))))
         (let [r2 (:ok (u ctx :ingest! {:id "tr-2" :source :tern :project "guix" :text "#design new bus protocol"}))
               [src2 d2] (peek @dispatched)]
           (is (= :big-design (:tier r2)))
           (is (= :agy src2))
           (is (= "Gemini Neon (Medium)" (:model d2)))
           (is (= "medium" (:effort d2)))
           (let [uid (:ticket r2)
                 spec (str (fs/path spec-dir "u2-bus-design.html"))]
             (u ctx :propose-plan! {:ticket uid :spec-path spec :spec-body "<html></html>" :summary "bus"})
             (u ctx :approve! {:thread uid})
             (let [[src-impl d-impl] (peek @dispatched)]
               (is (= :varv src-impl))
               (is (= :change (:workflow d-impl)))
               (is (= "claude/claude-opus-5-6" (:model d-impl))))
             (u ctx :escalate-design! {:ticket uid :reason "invariant gap"})
             (let [[src-esc d-esc] (peek @dispatched)]
               (is (= :agy src-esc))
               (is (= "Gemini Neon (High)" (:model d-esc)))
               (is (= "high" (:effort d-esc)))))))

       (testing "obs auto-mode deduplicates active ticket and enforces rule cooldown"
         (u ctx :set-accept-mode! {:mode :auto})
         (let [mk (fn [id] {:id id :source :obs :actor :obs :kind :inferred :severity :high
                            :signature "crash:varv-super" :text "varv-super crashed"})
               r1 (:ok (u ctx :ingest! (mk "obs-c1")))
               r2 (:ok (u ctx :ingest! (mk "obs-c2")))]
           (is (= :admit-inferred (:verdict r1)))
           (is (= :throttled (:verdict r2)))
           (is (= :active-ticket (:throttle-reason r2)))
           ;; Stop the ticket, but still within 120m cooldown -> throttled by :cooldown
           (u ctx :stop-ticket! {:ticket (:ticket r1) :reason "done"})
           (swap! clock + (* 30 60 1000))
           (let [r3 (:ok (u ctx :ingest! (mk "obs-c3")))]
             (is (= :throttled (:verdict r3)))
             (is (= :cooldown (:throttle-reason r3))))
           ;; Advance past 120m cooldown -> admits again
           (swap! clock + (* 100 60 1000))
           (let [r4 (:ok (u ctx :ingest! (mk "obs-c4")))]
             (is (= :admit-inferred (:verdict r4))))))

       (testing "budget governor downgrades models at 70% and pauses auto-inferred at 85%"
         ;; 75% of 45M Claude daily cap = 33.75M teq -> downgrade-varv? true, pause-inferred? false
         (u ctx :record-usage! {:provider :claude :teq 34000000})
         (u ctx :record-usage! {:provider :agy :tokens 18000000})
         (let [b (:ok (u ctx :budget {}))]
           (is (true? (:downgrade-varv? b)))
           (is (true? (:downgrade-agy? b)))
           (is (false? (:pause-inferred? b))))
         (let [r (:ok (u ctx :ingest! {:id "bd-1" :source :tern :project "guix" :text "#design another spec"}))
               [_ d-agy] (peek @dispatched)]
           (is (= "Gemini Neon (Low)" (:model d-agy)))
           (is (= "low" (:effort d-agy)))
           (let [uid (:ticket r)
                 spec (str (fs/path spec-dir "u-bd-design.html"))]
             (u ctx :propose-plan! {:ticket uid :spec-path spec :spec-body "<html></html>" :summary "s"})
             (u ctx :approve! {:thread uid})
             (let [[_ d-varv] (peek @dispatched)]
               (is (= "claude/claude-sonnet-5-5" (:model d-varv))))))
         ;; Push past 85% -> auto-inferred degrades to :observe-only
         (u ctx :record-usage! {:provider :claude :teq 6000000})
         (is (true? (:pause-inferred? (:ok (u ctx :budget {})))))
         (let [r (:ok (u ctx :ingest! {:id "obs-bp" :source :obs :actor :obs :kind :inferred
                                       :severity :high :signature "disk:full" :text "disk 95%"}))]
           (is (= :observe-only (:verdict r)))
           (is (true? (:budget-paused r)))))))))