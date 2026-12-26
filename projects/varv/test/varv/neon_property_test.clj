(ns varv.neon-property-test
  "Every task the super agent takes is done by exactly one of Gemini Neon and a
  Claude Worker, whatever utkik does. A real controller runs random starts,
  repeats, cancels and time against a small utkik that can be down, refuse,
  fail or finish a design; it keeps which tickets are live, so the check never
  reads the controller's own log to know who works."
  (:require [varv.hermetic :as hermetic]
            [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest use-fixtures]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [varv.props :as props]
            [cheshire.core :as json]
            [varv.conversation :as conversation]
            [varv.super :as super]
            [varv.super.model :as model]
            [varv.super.neon :as neon]
            [varv.super.store :as store]))

(use-fixtures :once hermetic/fixture)

(def ^:private sonnet "claude/claude-sonnet-5-5")
(def ^:private opus "claude/claude-opus-5-6")
(def ^:private pol {:worker-models [opus sonnet] :quick-model sonnet})

(def ^:private pieces
  "Text with the signal it carries."
  [["Fix the typo." nil] ["Rename a flag" nil] ["redesigned" nil] ["#neonlight" nil]
   ["Design the cache" :design-wording] ["compare both ways" :design-wording] ["What are the trade-offs?" :design-wording]
   ["keep the invariants" :protocol] ["a new wire format" :protocol] ["the TLA+ model" :protocol]
   ["a cross-repo change" :cross-repo] ["projects/kaj and projects/tern" :cross-repo]])

(def ^:private gen-task
  (gen/let [parts (gen/vector (gen/elements pieces) 0 3)
            tag (gen/frequency [[8 (gen/return nil)] [1 (gen/elements ["#neon" "#design" "#small" "#opus" "#quick" "#Sonnet"])]])
            workflow (gen/elements [:design :change :change :investigation :quick :bug-fix])
            model (gen/frequency [[8 (gen/return nil)] [1 (gen/elements [opus sonnet])]])
            backend (gen/frequency [[8 (gen/return nil)] [1 (gen/elements [:neon :claude])]])
            bench (gen/frequency [[4 (gen/return nil)] [1 (gen/return "make bench")]])]
    {:parts parts :tag tag :workflow workflow :model model :backend backend :bench bench}))

(defn- brief [{:keys [parts tag]}]
  (str/join " " (cond-> (into ["Do this."] (map first parts)) tag (conj tag))))

(defn- wanted
  "Who TASK should go to by the rules the person gave, given what utkik says:
  [backend gated?]."
  [{:keys [parts tag workflow model backend bench failed]} {:keys [up? downgrade? size p]}]
  (let [neon-tag? (#{"#neon" "#design"} tag)
        strong (count (filter true? [(= :design workflow) (and (= :big_design size) (>= p 0.75)) (>= failed 2)]))
        weak (count (cond-> (set (keep second parts)) bench (conj :bench) (= :investigation workflow) (conj :investigation)))
        big? (or (pos? strong) (>= weak 2))]
    (cond model [:claude false]
          backend (if (and (= :neon backend) (not up?)) [:claude true] [backend false])
          neon-tag? (if up? [:neon false] [:claude true])
          tag [:claude false]
          (#{:quick :bug-fix} workflow) [:claude false]
          (not big?) [:claude false]
          (or (not up?) downgrade?) [:claude true]
          :else [:neon false])))

(def ^:private gen-ready
  (gen/let [up? (gen/frequency [[5 (gen/return true)] [1 (gen/return false)]])
            downgrade? (gen/frequency [[4 (gen/return false)] [1 (gen/return true)]])
            size (gen/elements [:big_design :small_project :trivial])
            p (gen/elements [0.5 0.74 0.75 0.95])]
    {:up? up? :downgrade? downgrade? :size size :p p}))

(defn- ready-of [{:keys [up? downgrade? size p]}]
  {:up? up? :down-reason (when-not up? "agy acp is not running") :downgrade? downgrade?
   :jev {:available true :choice size :probability p :confident (>= p 0.75) :size ({:big_design :big :small_project :small :trivial :trivial} size)}})

(def ^:private gen-message
  (gen/let [thread (gen/choose 0 2)
            command (gen/elements [:steer! :reply! :say!])
            parts (gen/vector (gen/elements pieces) 0 3)
            tag (gen/frequency [[5 (gen/return nil)] [2 (gen/elements ["#neon" "#design" "#small"])]])]
    [:message {:thread thread :command command :text (brief {:parts parts :tag tag}) :tag tag}]))

(def ^:private gen-op
  (gen/frequency
   [[4 gen-message]
    [6 (gen/let [thread (gen/choose 0 2) task gen-task ready gen-ready
                 ingest (gen/frequency [[6 (gen/return :ok)] [1 (gen/return :down)] [1 (gen/return :refused)] [1 (gen/return :lost)]])]
         [:start {:thread thread :task task :ready ready :ingest ingest}])]
    [2 (gen/return [:repeat])]
    [2 (gen/fmap #(vector :cancel %) (gen/choose 0 2))]
    [2 (gen/fmap #(vector :end-worker %) (gen/tuple (gen/choose 0 2) (gen/elements [:done :failed :failed])))]
    [3 (gen/fmap #(vector :design %) (gen/tuple (gen/choose 0 2) (gen/elements [:failed :awaiting-design-approval :stopped])))]
    [1 (gen/fmap #(vector :archive %) (gen/choose 0 2))]
    [2 (gen/fmap #(vector :utkik %) (gen/elements [:down :up]))]
    [4 (gen/fmap #(vector :wait %) (gen/elements [31 120 1200]))]]))

(def ^:private gen-run
  "A few steps on one thread that random ones rarely line up."
  (let [up {:up? true :downgrade? false :size :small_project :p 0.5}
        start (fn [th workflow more]
                [:start {:thread th :ready up :ingest :ok
                         :task (merge {:parts [] :tag nil :workflow workflow :model nil :backend nil :bench nil} more)}])]
    (gen/let [th (gen/choose 0 2)
              fail (gen/elements [:failed :failed :failed :done])
              phase (gen/elements [:failed :awaiting-design-approval])
              shape (gen/elements [:archived :failures :ended :designed :silence :refused :given-up :woken])
              ingest (gen/elements [:down :refused :lost])
              before (gen/elements [[(start th :quick nil) [:end-worker [th fail]]]
                                    [(start th :quick nil) [:end-worker [th fail]] [:archive th]]
                                    [(start th :design nil)]
                                    [(start th :design nil) [:design [th phase]] [:wait 31]]
                                    [(start th :design nil) [:cancel th]]])
              message (gen/fmap #(assoc-in % [1 :thread] th) gen-message)]
      (case shape
        :archived [(start th :design nil) [:archive th] (start th :design nil) [:wait 31] [:archive th] [:wait 31]]
        :failures [(start th :quick nil) [:end-worker [th :failed]] (start th :quick nil) [:end-worker [th fail]] (start th :change nil)]
        :ended [(start th :quick nil) [:cancel (mod (inc th) 3)] (start th :design nil)]
        :designed [(start th :design nil) [:design [th phase]] [:wait 31]]
        :silence [(start th :design nil) [:utkik :down] [:wait 31] [:wait 1200] [:utkik :up]]
        :refused [(assoc-in (start th :design nil) [1 :ingest] ingest)]
        :given-up [(start th :design nil) [:repeat] [:cancel th]]
        :woken (into before [message message])))))

(def ^:private gen-ops
  (gen/fmap #(into [] cat %)
            (gen/vector (gen/frequency [[1 (gen/vector gen-op 1 6)] [1 gen-run]]) 1 6)))

(defn- utkik-of
  "A utkik on atom U: {:down? :ready :ingest :tickets {id {:phase :text}}}."
  [u]
  (fn [command args]
    (let [{:keys [down? ready ingest tickets by-id]} @u]
      (cond down? {:error :down :message "utkik daemon is not running"}
            (= :neon-ready command) {:ok (ready-of ready)}
            (= :ingest! command)
            (cond (by-id (:id args)) {:ok {:ticket (by-id (:id args))}}
                  (= :down ingest) {:error :down :message "connection refused"}
                  (= :refused ingest) {:error :invalid :message "no"}
                  :else (let [t (str "UT-" (inc (count tickets)))]
                          (swap! u #(-> % (assoc-in [:tickets t] {:phase :designing :text (:text args) :id (:id args)}) (assoc-in [:by-id (:id args)] t)))
                          (if (= :lost ingest) {:error :down :message "Read timed out"} {:ok {:ticket t}})))
            (= :neon-status command) (let [t (if (:trigger args) (by-id (:trigger args)) (:ticket args))
                                           {:keys [phase]} (tickets t)]
                                       {:ok {:ticket t :phase phase :failed (when (= :failed phase) "quota")}})
            (= :stop-ticket! command) (do (swap! u assoc-in [:tickets (:ticket args) :phase] :stopped) {:ok {:phase :stopped}})))))

(defn- last-words [w] (str "Report of " (:id w) ". " (str/join " " (repeat 1000 (:id w)))))

(defn- problem
  [ops]
  (let [dir (str (fs/create-temp-dir {:prefix "varv-neon"}))
        clock (atom 1700000000000)
        u (atom {:down? false :tickets {} :by-id {}})
        c (super/init-controller!
           {:dir dir :conversations (str (fs/path dir "conv")) :now #(deref clock) :single-threaded? true :skip-lock? true
            :policy pol :notify-views! (constantly nil) :neon (utkik-of u)
            :launch {:workspace! (fn [_ w] (str (fs/create-dirs (fs/path dir "ws" (:id w)))))
                     :open! (fn [{:keys [conversation]}] (str "buf-" conversation))
                     :land! (constantly {:landed nil}) :retire! (constantly nil) :release! (constantly nil)
                     :wf-start! (constantly nil) :wf-close! (constantly nil) :wf-status (constantly :done)}})
        call (fn [id command args] (super/handle-request! c {:token (:owner-token c) :id id :command command :args args}))
        threads (mapv #(:ok (call (str "t" %) :thread! {:title "task"})) (range 3))
        _ (call "router" :register-router! {:conversation "router"})
        workers (fn [th] (filter #(= th (:thread %)) (vals (:workers @(:state c)))))
        live (fn [th] (remove #(#{:done :failed :cancelled :cancelling} (:state %)) (workers th)))
        tickets (fn [th owners] (filter #(and (= :designing (:phase (val %))) (= th (owners (:id (val %))))) (:tickets @u)))
        pass! #(super/neon-pass! c)]
    (try
      (loop [[[op arg :as step] & more] ops n 0 owners {} last-start nil]
        (if-not step
          (let [ended? #(and (= :neon (:backend %)) (nil? (:outcome %)) (not= :designing (get-in @u [:tickets (:ticket %) :phase])))]
            ;; A utkik that is back settles whatever is still owed.
            (swap! u assoc :down? false)
            (dotimes [_ 3] (swap! clock + 1200000) (pass!))
            (let [rows (neon/rows dir)]
              (cond (some ended? rows) {:never-settled (filter ended? rows)}
                    (some neon/to-withdraw? rows) {:not-withdrawn (filter neon/to-withdraw? rows)}
                    (not= (count rows) (count (distinct (map :id rows)))) {:logged-twice rows}
                    (some #(and (get-in @(:state c) [:threads % :resolved-at]) (seq (tickets % owners))) threads) :design-outlived-an-archive
                    :else (some (fn [th] (when (> (+ (count (live th)) (count (tickets th owners))) 1) {:both-work th})) threads))))
          (let [id (str "c" n)
                th (when (vector? arg) (threads (first arg)))
                [owners last-start bad]
                (case op
                  :start
                  (let [{:keys [thread task ready ingest]} arg
                        th (threads thread)
                        busy? (some #(not (model/session-ended? %)) (live th))
                        replaced? (and (seq (live th)) (not busy?))
                        archived? (get-in @(:state c) [:threads th :resolved-at])
                        failed (count (take-while #(= :failed (:state %)) (sort-by (comp - :generation) (workers th))))
                        down? (:down? @u)
                        [want gated?] (wanted (assoc task :failed failed) (cond-> ready down? (assoc :up? false)))
                        _ (swap! u assoc :ready ready :ingest ingest)
                        args (into {:thread th :brief (brief task) :workflow (:workflow task) :repo (str (fs/home)) :check "true"}
                                   (filter (comp some? val))
                                   (assoc (select-keys task [:model :backend :bench]) :repro (when (= :bug-fix (:workflow task)) "false")))
                        before (count (:tickets @u))
                        r (call id :start-worker! args)
                        neon? (= :neon want)
                        got (cond (:error r) :refused (get-in r [:ok :ticket]) :neon :else :claude)
                        expect (cond busy? :refused (and neon? (= :ok ingest)) :neon :else :claude)
                        row (neon/row dir id)
                        w (last (sort-by :generation (workers th)))]
                    (props/reached! :neon-took-it (= :neon got))
                    (props/reached! :neon-replaced-an-ended-worker (and replaced? (= :neon got)))
                    (props/reached! :neon-reopened-the-thread (and archived? (= :neon got)))
                    (props/reached! :answer-lost (and neon? (not busy?) (= :lost ingest) (not down?)))
                    (props/reached! :gated (and gated? (not busy?)))
                    (props/reached! :fell-back-at-once (and neon? (not busy?) (not= :ok ingest)))
                    (props/reached! :failed-twice-went-to-neon (and (= :neon got) (>= failed 2)))
                    [(assoc owners (str "varv-" id) th) (when-not busy? [id args got (:ok r)])
                     (cond (not= expect got) {:want expect :got got :response r}
                           (and (not busy?) (get-in @(:state c) [:threads th :resolved-at])) {:started-on-an-archived-thread r}
                           (and busy? (or row (not= before (count (:tickets @u))))) {:refused-start-left-a-trace row}
                           (and (not busy?) (not= want (:backend row))) {:want want :logged row}
                           (and (= :claude got) (not= (brief task) (:brief w))) {:brief-changed (:brief w)}
                           (and (= :claude got) (:model task) (not= (:model task) (:model w))) {:model-ignored (:model w)}
                           (and (= :neon got) (not (str/starts-with? (get-in @u [:tickets (get-in r [:ok :ticket]) :text]) (brief task)))) {:neon-brief-changed r})])
                  :repeat
                  (if-let [[id args got answer] last-start]
                    (let [n-w (count (:workers @(:state c))) n-t (count (:tickets @u))
                          settled? (:outcome (neon/row dir id))
                          r (call id :start-worker! args)]
                      (props/reached! :repeated-a-neon-start (= :neon got))
                      [owners last-start
                       (cond (and (= :neon got) settled? (:error r)) nil
                             (and (= :neon got) (not settled?) (not= (:ticket answer) (get-in r [:ok :ticket]))) {:repeat-differs r}
                             (and (= :claude got) (not= (:id answer) (get-in r [:ok :id]))) {:repeat-differs r}
                             (not= [n-w n-t] [(count (:workers @(:state c))) (count (:tickets @u))]) {:repeat-started-more r})])
                    [owners last-start nil])
                  :cancel
                  (let [th (threads arg) down? (:down? @u)
                        designs (seq (remove (fn [[t _]] (some #(and (= (get-in @u [:tickets t :id]) (str "varv-" (:id %))) (neon/to-withdraw? %)) (neon/rows dir))) (tickets th owners)))
                        r (call id :cancel! {:thread th :reason "no"})]
                    (props/reached! :cancelled-a-design designs)
                    [owners last-start
                     (when (and designs (or (:error r) (and (not down?) (some #(= :designing (get-in @u [:tickets (key %) :phase])) designs)))) {:cancel-left-a-design r})])
                  :message
                  (let [{:keys [thread command text tag]} arg
                        th (threads thread)
                        known (workers th)
                        busy (live th)
                        designing? (some #(and (= th (:thread %)) (neon/designing? %)) (neon/rows dir))
                        designed? (some #(= th (owners (:id %))) (vals (:tickets @u)))
                        archived? (get-in @(:state c) [:threads th :resolved-at])
                        {:keys [down? ready ingest]} @u
                        asked? (and (#{"#neon" "#design"} tag) (:up? ready) (not down?))
                        to-neon? (and asked? (= :ok ingest))
                        ;; utkik opened a ticket, but its answer was lost, so a Worker takes it.
                        lost? (and asked? (= :lost ingest))
                        want (cond (seq busy) :delivered
                                   designing? (if (= :say! command) :router :refused)
                                   (or (seq known) designed?) (if to-neon? :neon :claude)
                                   (= :say! command) :router
                                   :else :refused)
                        counts #(vector (count (:workers @(:state c))) (count (:tickets @u)))
                        before (counts)
                        send! #(call id command (case command
                                                  :steer! {:thread th :text text}
                                                  :reply! {:thread th :asks-version (get-in @(:state c) [:threads th :asks-version]) :picks {} :note text}
                                                  :say! {:text (str th " " text) :origin :phone}))
                        r (send!)
                        after (counts)
                        again (send!)
                        w (last (sort-by :generation (workers th)))
                        old (last (sort-by :generation known))
                        report (when (some-> (:conversation old) (->> (fs/path dir "conv")) (conversation/file :messages) fs/exists?) (str "Report of " (:id old) ". "))
                        started? (#{:claude :neon} want)]
                    (props/reached! :message-started-a-worker (= :claude want))
                    (props/reached! :message-went-to-neon (= :neon want))
                    (props/reached! :message-reopened-an-archived-thread (and started? archived?))
                    (props/reached! :message-followed-a-design (and started? (empty? known)))
                    (props/reached! :message-reached-a-live-worker (seq busy))
                    (props/reached! :message-quoted-the-last-one (and (= :claude want) report))
                    (props/reached! :message-refused-while-designing (and designing? (= :refused want)))
                    [(cond-> owners (or (= :neon want) (and lost? (= :claude want))) (assoc (str "varv-" id "-wake") th)) last-start
                     (cond (not= after (counts)) {:message-repeat-started-more r}
                           (not= (:ok r) (:ok again)) {:message-repeat-differs again :first r}
                           (not= (mapv + before (case want :claude [1 (if lost? 1 0)] :neon [0 1] [0 0])) after) {:want want :before before :after after :response r}
                           (and (= :refused want) (not (:error r))) {:message-lost-silently r}
                           (and (not= :refused want) (:error r)) {:message-refused r :want want}
                           (and started? (get-in @(:state c) [:threads th :resolved-at])) {:woke-but-still-archived r}
                           (and (= :claude want) (not (str/starts-with? (:brief w) text))) {:message-is-not-the-brief (:brief w)}
                           (and (= :claude want) report (not (str/includes? (:brief w) report))) {:last-message-missing (:brief w)}
                           (and (= :claude want) (> (count (:brief w)) (+ (count text) 3000))) {:brief-too-long (count (:brief w))}
                           (and (= :claude want) (seq known) (not= (:repo w) (:repo (last (sort-by :generation known))))) {:repo-changed w})])
                  :archive
                  (do (props/reached! :archived-a-design (seq (tickets (threads arg) owners)))
                      (call id :archive! {:thread (threads arg)})
                      [owners last-start nil])
                  :end-worker
                  (do (doseq [w (live th)]
                        (when-let [conv (:conversation w)]
                          (let [f (conversation/file (conversation/dir (str (fs/path dir "conv")) conv) :messages)]
                            (fs/create-dirs (fs/parent f))
                            (spit f (str (json/generate-string {:role :assistant :content (last-words w)}) "\n"))))
                        (call id :finish-worker! {:worker (:id w) :thread th :state-after (second arg) :followups [] :reason "r"}))
                      [owners last-start nil])
                  :design
                  (do (doseq [[t _] (tickets th owners)] (swap! u assoc-in [:tickets t :phase] (second arg)))
                      [owners last-start nil])
                  :utkik (do (swap! u assoc :down? (= :down arg)) [owners last-start nil])
                  :wait
                  (let [open (filter neon/designing? (neon/rows dir))]
                    (swap! clock + (* 1000 arg))
                    (pass!)
                    (let [after (map #(neon/row dir (:id %)) open)
                          fell (filter #(= :fell-back (:outcome %)) after)]
                      (props/reached! :fell-back-later (seq fell))
                      (props/reached! :fell-back-from-silence (and (:down? @u) (seq fell)))
                      (props/reached! :designed (some #(= :designed (:outcome %)) after))
                      [owners last-start
                       (some (fn [{:keys [worker args]}]
                               (let [w (get-in @(:state c) [:workers worker])]
                                 (when (not= (:brief args) (:brief w)) {:fallback-lost-the-brief w})))
                             fell)])))
                both (when-not (:down? @u)
                       (some (fn [th] (when (and (seq (live th)) (seq (tickets th owners))
                                                 (not-any? neon/to-withdraw? (neon/rows dir)))
                                        {:both-work th}))
                             threads))]
            (if-let [b (or bad both)]
              (assoc b :step step)
              (recur more (inc n) owners last-start)))))
      (finally (store/close! (:db c)) (fs/delete-tree dir)))))

(deftest start-worker-supersedes-existing-design-before-claude-start
  (let [dir (str (fs/create-temp-dir {:prefix "varv-neon-race"}))
        clock (atom 1700000000000)
        u (atom {:down? false :ready {:up? true :downgrade? false :size :big :p 0.9} :ingest :ok :tickets {} :by-id {}})
        seen (atom nil)
        c (super/init-controller!
           {:dir dir :conversations (str (fs/path dir "conv")) :now #(deref clock) :single-threaded? true :skip-lock? true
            :policy pol :notify-views! (constantly nil) :neon (utkik-of u)
            :launch {:workspace! (fn [_ w]
                                   (reset! seen {:row (neon/row dir "c-neon") :tickets (:tickets @u)})
                                   (str (fs/create-dirs (fs/path dir "ws" (:id w)))))
                     :open! (fn [{:keys [conversation]}] (str "buf-" conversation))
                     :land! (constantly {:landed nil}) :retire! (constantly nil) :release! (constantly nil)
                     :wf-start! (constantly nil) :wf-close! (constantly nil) :wf-status (constantly :done)}})
        call (fn [id command args] (super/handle-request! c {:token (:owner-token c) :id id :command command :args args}))]
    (try
      (let [th (:ok (call "t1" :thread! {:title "task"}))
            r1 (call "c-neon" :start-worker! {:thread th :brief "Design the cache" :workflow :design :backend :neon :repo (str (fs/home)) :check "true"})
            r2 (call "c-claude" :start-worker! {:thread th :brief "Fix it directly" :workflow :change :backend :claude :repo (str (fs/home)) :check "true"})]
        (clojure.test/is (= :neon (get-in r1 [:ok :backend])))
        (clojure.test/is (string? (get-in r2 [:ok :id])))
        (clojure.test/is (= :overridden (get-in @seen [:row :outcome]))
                         "older Neon design is already superseded before start-claude* runs")
        (clojure.test/is (= :stopped (get-in @seen [:tickets (get-in r1 [:ok :ticket]) :phase]))))
      (finally (store/close! (:db c)) (fs/delete-tree dir)))))

(deftest property-one-of-neon-and-claude-does-each-task
  (props/check "neon or claude" 500
               (prop/for-all [ops gen-ops] (nil? (problem ops)))
               :explain problem
               :reach #{:neon-took-it :neon-replaced-an-ended-worker :gated :fell-back-at-once :failed-twice-went-to-neon :repeated-a-neon-start
                        :cancelled-a-design :fell-back-later :fell-back-from-silence :designed
                        :neon-reopened-the-thread :answer-lost :archived-a-design
                        :message-started-a-worker :message-went-to-neon :message-reopened-an-archived-thread :message-followed-a-design
                        :message-reached-a-live-worker :message-refused-while-designing :message-quoted-the-last-one}))
