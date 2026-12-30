(ns varv.agent-page-property-test
  "Property-based (PBT+reach) and thin real-boundary tests for the Agent Page:
  Goals, generalized :after DAG links, Desk plans, two-week fade, per-phase
  stalls, stewardship, canonical Queue ordering, real workflow gates, and the
  unified phone/web API."
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [varv.limits :as limits]
            [varv.props :as props]
            [varv.super :as super]
            [varv.super.client :as client]
            [varv.super.model :as model]
            [varv.super.workspace :as workspace]
            [varv.web :as web]
            [varv.workflow :as workflow]))

(def ^:private t0 1767225600000) ; 2026-01-01T00:00:00Z

(defn- iso [ms] (str (java.time.Instant/ofEpochMilli ms)))

(defn- commit
  "Commit CMD as PRINCIPAL on [STATE SEQ] at MS, returning [[STATE' SEQ'] RESULT]
  or [::refused error-kw]."
  [[st seq-n] principal cmd ms]
  (try
    (let [{:keys [events result]} (model/decide st principal cmd)
          [st' seq'] (reduce (fn [[s n] ev]
                               (let [n' (inc n)]
                                 [(model/fold s (assoc ev :seq n' :at (iso ms) :v (model/version-of (:kind ev)))) n']))
                             [st seq-n] events)]
      [[st' seq'] result])
    (catch clojure.lang.ExceptionInfo e
      [::refused (:error (ex-data e))])))

(defn- dag-acyclic?
  "Verify no cycle exists in STATE's :after links across threads and follow-ups."
  [state]
  (let [nodes (concat (keys (:threads state)) (keys (:followups state)))]
    (every? (fn [id]
              (let [deps (model/after-refs state (or (get-in state [:threads id])
                                                     (get-in state [:followups id])))]
                (not (model/would-cycle? state id deps))))
            nodes)))

(defn- queue-sorted?
  [{:keys [needs-you]}]
  (let [keys-seq (mapv (fn [it] [(- (:blocking-count it 0)) (:urgency it 9) (:at-ms it 0)]) needs-you)]
    (= keys-seq (vec (sort keys-seq)))))

(defn- two-level-valid?
  [state]
  (and (every? (fn [[_ g]] (nil? (:goal g))) (:goals state))
       (every? (fn [[_ t]] (or (nil? (:goal t)) (contains? (:goals state) (:goal t)))) (:threads state))
       (every? (fn [[_ f]] (or (nil? (:goal f)) (contains? (:goals state) (:goal f)))) (:followups state))))

(def ^:private gen-op
  (gen/one-of
   [(gen/fmap (fn [i] [:goal (str "Goal " i) (str "Done when " i)]) (gen/choose 1 5))
    (gen/fmap (fn [[g i]] [:file g (str "Item " i) (if (even? i) :medium :low)])
              (gen/tuple (gen/choose 0 3) (gen/choose 1 12)))
    (gen/fmap (fn [[a b]] [:link a b]) (gen/tuple (gen/choose 0 6) (gen/choose 0 6)))
    (gen/fmap (fn [i] [:plan i]) (gen/choose 1 4))
    (gen/return [:accept-plan])
    (gen/fmap (fn [i] [:capture (str "Thought " i)]) (gen/choose 1 8))
    (gen/return [:desk-try-answer])
    (gen/return [:advance-15d])
    (gen/return [:ask-and-review])
    (gen/return [:stall-and-conflict])]))

(deftest agent-page-model-invariants-property
  (props/check
   "Goal/after/queue/Desk invariants hold across arbitrary action traces"
   120
   (prop/for-all [ops (gen/vector gen-op 6 24)]
     (loop [[op & more] ops
            [st n :as cur] [model/empty-state 0]
            now t0]
       (let [q (model/queue st now {:policy {:router-enabled false}})]
         (cond
           (not (dag-acyclic? st)) false
           (not (two-level-valid? st)) false
           (not (queue-sorted? q)) false
           (not= (:calm? q) (empty? (:needs-you q))) false
           (not= (:calm? q) (some? (:calm-line q))) false
           (nil? op) true
           :else
           (let [[kind a b c] op
                 gids (vec (sort (keys (:goals st))))
                 fids (vec (sort (keys (:followups st))))
                 tids (vec (sort (keys (:threads st))))
                 pids (vec (keep #(when (= :proposed (:state (val %))) (key %)) (:plans st)))
                 all-ids (vec (concat tids fids))
                 _ (when (:calm? q) (props/reached! :calm-state true))
                 next-step
                 (case kind
                   :goal
                   (let [[c' _] (commit cur :owner {:id (str "g-" n) :command :goal! :args {:title a :done-when b}} now)]
                     [c' (+ now 1000)])

                   :file
                   (let [g (when (and (pos? a) (seq gids)) (nth gids (mod a (count gids))))
                         [c' _] (commit cur :owner {:id (str "f-" n) :command :file-followup!
                                                    :args (cond-> {:title b :why "needed" :brief "do it" :severity c}
                                                            g (assoc :goal g))} now)]
                     [(if (= ::refused c') cur c') (+ now 1000)])

                   :link
                   (if (>= (count all-ids) 2)
                     (let [x (nth all-ids (mod a (count all-ids)))
                           y (nth all-ids (mod b (count all-ids)))
                           [c' err] (commit cur :owner {:id (str "l-" n) :command :link-after! :args {:item x :after [y]}} now)]
                       (when (and (= ::refused c') (= :cycle err))
                         (props/reached! :cycle-refused true))
                       [(if (= ::refused c') cur c') (+ now 1000)])
                     [cur (+ now 1000)])

                   :plan
                   (let [[c' _] (commit cur :router
                                        {:id (str "p-" n) :command :plan-goal!
                                         :args {:title (str "Plan " a)
                                                :done-when "all checks pass"
                                                :items [{:ref "I1" :title (str "First " a) :brief "step 1"}
                                                        {:ref "I2" :title (str "Second " a) :brief "step 2" :after ["I1"]}]}}
                                        now)]
                     [(if (= ::refused c') cur c') (+ now 1000)])

                   :accept-plan
                   (if-let [pid (first pids)]
                     (let [[c' res] (commit cur :owner {:id (str "ap-" n) :command :accept-plan! :args {:id pid}} now)]
                       (when (not= ::refused c')
                         (props/reached! :plan-accepted true)
                         ;; Also verify Desk cannot accept its own plan
                         (let [[r-err r-code] (commit cur :router {:id (str "rap-" n) :command :accept-plan! :args {:id pid}} now)]
                           (assert (and (= ::refused r-err) (= :forbidden r-code))))
                         ;; Check auto-start readiness when I1 is accepted & completed
                         (when-let [r1 (first (:ready res))]
                           (let [[c1 t1] (commit c' :owner {:id (str "t-" n) :command :thread!
                                                            :args {:title "First" :goal (:goal res) :followup r1}} now)
                                 [c2 w1] (commit c1 :owner {:id (str "w-" n) :command :start-worker!
                                                            :token-hash "th" :requires []
                                                            :args {:thread t1 :workflow :quick :brief "go" :repo "/tmp" :accepts [r1]}} now)
                                 [c3 _] (commit c2 :controller {:id (str "wr-" n) :command :worker-running!
                                                                :args {:worker (:id w1) :conversation "c1" :wf-run "r1" :workspace "/tmp" :started-at now}} now)
                                 [c4 _] (commit c3 :owner {:id (str "wd-" n) :command :finish-worker!
                                                           :args {:worker (:id w1) :state-after :done :landed "abc12345"}} (+ now 5000))
                                 ready-auto (model/auto-start-ready (first c4) (+ now 5000) {})]
                             (when (seq ready-auto)
                               (props/reached! :after-satisfied-auto-start true)))))
                       [(if (= ::refused c') cur c') (+ now 1000)])
                     [cur (+ now 1000)])

                   :capture
                   (let [[c' res] (commit cur :owner {:id (str "cap-" n) :command :capture!
                                                      :policy {:router-enabled false}
                                                      :args {:text a :origin :popup}} now)]
                     (when (and (not= ::refused c') (= :loose (:to res)))
                       (props/reached! :desk-off-capture-loose true))
                     [(if (= ::refused c') cur c') (+ now 1000)])

                   :desk-try-answer
                   (let [[r1 e1] (commit cur :router {:id (str "da-" n) :command :reply! :args {:thread "T1" :picks {}}} now)
                         [r2 e2] (commit cur :router {:id (str "dp-" n) :command :approve! :args {:thread "T1" :ask "a1"}} now)]
                     (when (and (= ::refused r1) (= :forbidden e1) (= ::refused r2) (= :forbidden e2))
                       (props/reached! :desk-forbidden-on-ask true))
                     [cur (+ now 1000)])

                   :advance-15d
                   (let [later (+ now (* 15 24 3600 1000))
                         q-later (model/queue st later {:policy {:router-enabled false}})
                         faded-logs (mapcat #(filter (comp #{:faded} :kind) (:log %)) (:goals q-later))]
                     (when (seq faded-logs)
                       (props/reached! :faded-into-log true))
                     [cur later])

                   :ask-and-review
                   (let [[c1 t1] (commit cur :owner {:id (str "ar-t1-" n) :command :thread! :args {:title "Blocker"}} now)
                         [c2 t2] (commit c1 :owner {:id (str "ar-t2-" n) :command :thread! :args {:title "Review item"}} now)
                         [c3 _] (commit c2 :owner {:id (str "ar-f-" n) :command :file-followup!
                                                   :args {:title (str "Waits on " t1) :why "dep" :brief "go" :severity :low :after [t1]}} now)
                         [c4 w1] (commit c3 :owner {:id (str "ar-w1-" n) :command :start-worker!
                                                    :token-hash "h1" :requires []
                                                    :args {:thread t1 :workflow :quick :brief "b" :repo "/tmp/r1"}} now)
                         [c5 _] (commit c4 :controller {:id (str "ar-wr1-" n) :command :worker-running!
                                                        :args {:worker (:id w1) :conversation "c-ar1" :wf-run "r-ar1" :workspace "/tmp/w1" :started-at now}} now)
                         [c6 w2] (commit c5 :owner {:id (str "ar-w2-" n) :command :start-worker!
                                                    :token-hash "h2" :requires []
                                                    :args {:thread t2 :workflow :quick :brief "b" :repo "/tmp/r2"}} now)
                         [c7 _] (commit c6 :controller {:id (str "ar-wr2-" n) :command :worker-running!
                                                        :args {:worker (:id w2) :conversation "c-ar2" :wf-run "r-ar2" :workspace "/tmp/w2" :started-at now}} now)
                         [c8 _] (commit c7 [:worker (:id w2)] {:id (str "ar-rev-" n) :command :ask!
                                                               :args {:kind :review :text "Ready to land" :revision "abcd1234" :evidence-sha "e1"}} (+ now 100))
                         [c9 _] (commit c8 [:worker (:id w1)] {:id (str "ar-q-" n) :command :ask!
                                                               :args {:kind :question :text "Which rule?" :stopped true :reversibility :undoable
                                                                      :options [{:id "a" :label "A"}] :recommended "a"}} (+ now 200))
                         q9 (model/queue (first c9) (+ now 300) {})]
                     (when (and (>= (count (:needs-you q9)) 2)
                                (= t1 (:thread (first (:needs-you q9))))
                                (pos? (:blocking-count (first (:needs-you q9)))))
                       (props/reached! :blocking-beats-review true))
                     [c9 (+ now 500)])

                   :stall-and-conflict
                   (let [[c1 t1] (commit cur :owner {:id (str "sc-t1-" n) :command :thread! :args {:title "Repo work 1"}} now)
                         [c2 t2] (commit c1 :owner {:id (str "sc-t2-" n) :command :thread! :args {:title "Repo work 2"}} now)
                         [c3 w1] (commit c2 :owner {:id (str "sc-w1-" n) :command :start-worker!
                                                    :token-hash "s1" :requires []
                                                    :args {:thread t1 :workflow :quick :brief "b" :repo "/tmp/shared"}} now)
                         [c4 _] (commit c3 :controller {:id (str "sc-wr1-" n) :command :worker-running!
                                                        :args {:worker (:id w1) :conversation "c-sc1" :wf-run "r-sc1" :workspace "/tmp/ws1" :started-at now}} now)
                         [c5 w2] (commit c4 :owner {:id (str "sc-w2-" n) :command :start-worker!
                                                    :token-hash "s2" :requires []
                                                    :args {:thread t2 :workflow :quick :brief "b" :repo "/tmp/shared"}} now)
                         [c6 _] (commit c5 :controller {:id (str "sc-wr2-" n) :command :worker-running!
                                                        :args {:worker (:id w2) :conversation "c-sc2" :wf-run "r-sc2" :workspace "/tmp/ws2" :started-at now}} now)
                         [c7 _] (commit c6 :controller {:id (str "sc-h-" n) :command :health!
                                                        :args {:worker (:id w1) :at now
                                                               :health {:at now :classification :running :workflow {:status :active :phase :verify :phase-since now} :since now}}} now)
                         q-stalled (model/queue (first c7) (+ now (* 40 60 1000)) {})]
                     (when (some #(= :conflict (:kind %)) (:stewardship q-stalled))
                       (props/reached! :stewardship-conflict true))
                     (when (some #(and (= :trouble (:kind %)) (str/includes? (:text %) "verify")) (:needs-you q-stalled))
                       (props/reached! :phase-stalled true))
                     [c7 (+ now 1000)]))]
             (recur more (first next-step) (second next-step)))))))
   :reach #{:calm-state :cycle-refused :plan-accepted :after-satisfied-auto-start
            :faded-into-log :desk-forbidden-on-ask :blocking-beats-review
            :desk-off-capture-loose :stewardship-conflict :phase-stalled}))

(defn- body-stream [m]
  (java.io.ByteArrayInputStream. (.getBytes (json/generate-string m) "UTF-8")))

(deftest real-boundary-goal-plan-gates-and-phone-queue
  (let [tmp (str (fs/create-temp-dir {:prefix "varv-agent-page-"}))
        super-dir (str (fs/path tmp "super"))
        conv-dir (str (fs/path tmp "convs"))
        wf-root (str (fs/path tmp "wf"))
        _ (fs/create-dirs super-dir)
        _ (fs/create-dirs conv-dir)
        _ (fs/create-dirs wf-root)
        opened (atom [])
        launch {:workspace! (fn [_dir w] (let [d (str (fs/path tmp (str "ws-" (:id w))))] (fs/create-dirs d) d))
                :wf-start! (fn [_ws w] (str "run-" (:id w)))
                :open! (fn [m] (swap! opened conj m) (str "buf-" (:worker m)))
                :land! (fn [_] {:landed "wr3qpl0xabcdef"})
                :advance! (fn [_] {:moved true})
                :retire! (fn [_] nil)
                :release! (fn [_] nil)
                :wf-status (fn [_] :done)
                :wf-close! (fn [_] nil)
                :host-up? (constantly true)}
        srv (super/start! {:dir super-dir :conversations conv-dir :wf-root wf-root
                           :policy {:router-enabled false :projects {"guix" {:repo tmp :check "true"}}}
                           :launch launch :sessions super/stub-session-io})
        app (web/handler conv-dir (constantly "owner@ts") super-dir (constantly []) (constantly {"guix" tmp}) (str (fs/path tmp "utkik")))
        req (fn [method uri & [body]]
              (let [[path qs] (str/split uri #"\?" 2)
                    r (app (cond-> {:request-method method :uri path
                                    :headers {"tailscale-user-login" "owner@ts"
                                              "host" "box.ts.net:8443"
                                              "origin" "https://box.ts.net:8443"
                                              "content-type" "application/json"}}
                             qs (assoc :query-string qs)
                             body (assoc :body (body-stream body))))]
                (if (instance? java.io.InputStream (:body r))
                  (assoc r :body (slurp (:body r)))
                  r)))
        parse #(json/parse-string (:body %) true)]
    (try
      (testing "Desk-off capture via HTTP lands cleanly in Loose Ready to start"
        (let [cap (req :post "/api/super/capture" {:id "cap-1" :text "Popup forgets the model I picked"})
              cd (parse cap)]
          (is (= 202 (:status cap)) (:body cap))
          (is (= "loose" (:to cd)))
          (is (re-matches #"f\d+" (str (:followup cd))))
          (let [q (parse (req :get "/api/super/queue"))]
            (is (true? (:calm? q)))
            (is (= "Nothing needs you." (:calm-line q)))
            (is (= 1 (count (:ready q))))
            (is (= "Popup forgets the model I picked" (:title (first (:ready q))))))))

      (testing "Goal plan accept starts ready item and auto-starts dependent item once blocker finishes"
        (let [pid (:ok (client/call! super-dir
                                     {:command :plan-goal!
                                      :args {:title "Phone page works offline"
                                             :done-when "In airplane mode I can answer an ask."
                                             :items [{:ref "I1" :title "Cache the shell" :brief "add sw cache" :project "guix" :workflow :quick}
                                                     {:ref "I2" :title "Show queued badge" :brief "render badge" :after ["I1"] :project "guix" :workflow :quick}]}}))
              acc (req :post (str "/api/super/plans/" pid "/accept") {:id "acc-p1"})
              ad (parse acc)]
          (is (= 202 (:status acc)) (:body acc))
          (is (= "G1" (:goal ad)))
          (is (= 1 (count (:started ad))))
          (let [g (parse (req :get "/api/super/goals/G1"))
                w1 (get-in ad [:started 0 :id])]
            (is (= "Phone page works offline" (:title g)))
            (is (= 1 (count (get-in g [:waves :now]))))
            (is (= 1 (count (get-in g [:waves :next]))))
            (is (str/includes? (client/goal-text (:ok (client/call! super-dir {:command :goal :args {:id "G1"}}))) "NOW"))
            (is (str/includes? (client/ready-text (:ok (client/call! super-dir {:command :ready}))) "Popup forgets"))
            ;; Finish W1 -> I2 auto-starts automatically!
            (let [fin (client/call! super-dir {:command :finish-worker!
                                               :args {:worker w1 :state-after :done}})]
              (is (= w1 (:ok fin)) (pr-str fin))
              (let [g2 (:ok (client/call! super-dir {:command :goal :args {:id "G1"}}))]
                (is (= 2 (count (filter #(= :thread (:kind %)) (:items g2))))
                    "dependent item I2 automatically promoted to a running thread when I1 finished"))))))

      (testing "Real workflow gates come strictly from journal.edn; skipped/non-verify/observe-only never claim pass"
        (let [run-dir (fs/path wf-root "run-gates-1")
              skip-dir (fs/path wf-root "run-gates-skip")]
          (fs/create-dirs run-dir)
          (fs/create-dirs skip-dir)
          (spit (str (fs/path run-dir "journal.edn"))
                (str (pr-str {:type :start :id "run-gates-1" :workflow :change :phase :implement :check "bazel test" :at "2026-01-01T00:00:00Z"}) "\n"
                     (pr-str {:type :attest :phase :implement :visit 1
                              :results [{:kind :command :cmd "bazel test" :pass? true}
                                        {:kind :artifact :file "verify.md" :pass? true}]}) "\n"))
          (let [gs (workflow/gate-summary wf-root "run-gates-1")]
            (is (= [{:name "check" :status :pass}
                    {:name "verify" :status :pass}
                    {:name "review" :status :unknown}]
                   gs))
            (is (= "check ✓ verify ✓ review ?" (workflow/format-gates gs))))
          ;; Skipped command gate + mechanism.md artifact + observe-only fail verdict must all be :unknown, never :pass
          (spit (str (fs/path skip-dir "journal.edn"))
                (str (pr-str {:type :start :id "run-gates-skip" :workflow :bug-fix :phase :implement :check "bazel test" :repro "repro.sh" :at "2026-01-01T00:00:00Z"}) "\n"
                     (pr-str {:type :attest :phase :implement :visit 1
                              :results [{:kind :command :cmd "repro.sh" :pass? true}
                                        {:kind :command :cmd "bazel test" :skipped? true :pass? true}
                                        {:kind :artifact :file "mechanism.md" :pass? true}
                                        {:kind :verdict :observed :fail :pass? true}]}) "\n"))
          (is (= [{:name "check" :status :unknown}
                  {:name "verify" :status :unknown}
                  {:name "review" :status :unknown}]
                 (workflow/gate-summary wf-root "run-gates-skip")))
          (is (nil? (workflow/gate-summary wf-root "missing-run")))))

      (testing "Review regressions: archived prerequisite is not done, loose accept requires repo/project, :sections omits :queue by default, plan defer returns when due, loose items never silently fade"
        (let [;; 1. Archiving an unworked thread does NOT make item-done? true
              t-abandoned (:ok (client/call! super-dir {:command :thread! :args {:title "Abandoned prereq"}}))
              _ (client/call! super-dir {:command :archive! :args {:thread t-abandoned}})
              f-dep (:ok (client/call! super-dir {:command :file-followup!
                                                  :args {:title "Depends on abandoned" :why "w" :brief "b" :severity :medium
                                                         :after [t-abandoned] :auto-start true :project "guix"}}))
              q-after-arch (:ok (client/call! super-dir {:command :queue}))]
          (is (not-any? #(= f-dep (:id %)) (:ready q-after-arch))
              "archiving an unworked thread must not release downstream dependent items"))

        ;; 2. Accepting a loose item without :project or :repo refuses (never defaults to guix)
        (let [f-loose (:ok (client/call! super-dir {:command :file-followup!
                                                    :args {:title "Loose no project" :why "w" :brief "b" :severity :medium}}))
              acc-err (client/call! super-dir {:command :accept-followups! :args {:ids [f-loose]}})]
          (is (= :no-such-project (:error acc-err)) (pr-str acc-err)))

        ;; 3. Default :sections omits :queue; :include-queue true includes it
        (let [sec-default (:ok (client/call! super-dir {:command :sections}))
              sec-with-q (:ok (client/call! super-dir {:command :sections :args {:include-queue true}}))]
          (is (not (contains? sec-default :queue)))
          (is (map? (:queue sec-with-q))))

        ;; 4. Plan defer hides plan until :until date, then brings it back
        (let [p2 (:ok (client/call! super-dir {:command :plan-goal!
                                               :args {:title "Deferred plan"
                                                      :items [{:ref "I1" :title "One" :brief "b" :project "guix"}]}}))
              _ (client/call! super-dir {:command :defer-plan! :args {:id p2 :until "2099-01-01"}})
              q-def (:ok (client/call! super-dir {:command :queue}))]
          (is (not-any? #(= p2 (:id %)) (:plans q-def)))
          (client/call! super-dir {:command :defer-plan! :args {:id p2 :until "2020-01-01"}})
          (let [q-due (:ok (client/call! super-dir {:command :queue}))]
            (is (some #(= p2 (:id %)) (:plans q-due)))))

        ;; 5. Loose proposed items older than 14 days do NOT silently fade
        (let [[st1 _] (commit [model/empty-state 0] :owner
                              {:id "fl" :command :file-followup!
                               :args {:title "Old loose item" :why "w" :brief "b" :severity :medium}} t0)
              later (+ t0 (* 20 24 3600 1000))
              q-later (model/queue (first st1) later {})]
          (is (= 1 (count (:ready q-later))) "loose items without a Goal log never vanish silently")))

      (testing "UX & codec invariants: diff-stat parser, limits/label keywords, meaningful-gates anti-bloat, human blocks-labels"
        (is (= {:files 2 :adds 37 :dels 4 :total 41 :summary "+37 −4" :first-file "foo.clj"}
               (workspace/parse-diff-stat "foo.clj | 30 ++++\nbar.clj | 11 ++--\n2 files changed, 37 insertions(+), 4 deletions(-)\n")))
        (is (= {:files 1 :adds 1 :dels 0 :total 1 :summary "+1 −0"}
               (workspace/parse-diff-stat "1 file changed, 1 insertion(+), 0 deletions(-)")))
        (is (nil? (workspace/parse-diff-stat "0 changes")))
        (is (= "5-hour limit" (limits/label :five-hour)))
        (is (= "5-hour limit" (limits/label "5-hour")))
        (is (= "weekly limit" (limits/label :weekly)))
        (is (= "usage limit" (limits/label nil)))
        (let [unrun [{:name "check" :status :unknown} {:name "verify" :status :unknown} {:name "review" :status :unknown}]
              ran [{:name "check" :status :pass} {:name "verify" :status :unknown}]]
          (is (nil? (model/meaningful-gates unrun false)) "unrun gates must not clutter non-review asks")
          (is (= unrun (model/meaningful-gates unrun true)) "review asks always show gate status")
          (is (= ran (model/meaningful-gates ran false)) "real pass/fail gates always surface")))

      (testing "Web/phone root serves unified Agent Page app and /api/super/queue serves canonical queue"
        (let [root-res (req :get "/")
              q-res (req :get "/api/super/queue")
              qd (parse q-res)]
          (is (= 200 (:status root-res)))
          (is (= 200 (:status q-res)))
          (is (map? (:counts qd)))
          (is (number? (get-in qd [:counts :running])))))
      (finally
        (super/stop! srv)
        (fs/delete-tree tmp)))))
