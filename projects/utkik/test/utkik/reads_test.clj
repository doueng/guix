(ns utkik.reads-test
  "The reads a surface polls: :sections, :ping and `utkik list`.

  Promises: a kept answer never differs from the threads as they are now, even
  when only the clock moved; a list row carries what a list shows and none of
  the long texts, which :thread still has; a read's cost in utkik-core round
  trips does not grow with the number of threads; the columns of `utkik list`
  line up whatever the handles. Soak: UTKIK_PROPS_SCALE=20 snabb test/run.clj
  utkik.reads-test."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [utkik.core :as core]
            [utkik.main :as main]
            [utkik.model :as model]
            [utkik.props :as props]
            [utkik.server :as server]
            [utkik.store :as store]))

(def ^:private t0 1766140000000)

(defn- expect= [what expected actual]
  (when-not (= expected actual)
    (throw (ex-info (str what ": expected " (pr-str expected) ", got " (pr-str actual)) {}))))

(defn- ok! [ctx command args]
  (let [r (server/handle ctx {:token (:token ctx) :command command :args args})]
    (when-not (contains? r :ok) (throw (ex-info (str command " refused") {:args args :response r})))
    (:ok r)))

(def ^:private wall
  "What an agent writes at length. No list row may hold it."
  (apply str (repeat 300 "WALL of text ")))

(def ^:private list-fields
  "What the surfaces draw a row from, spelled out so that dropping one from the model fails here."
  [:id :source :external-id :handle :title :preview :project :jump :work-state :trouble :updated-at :created-at
   :bucket :status :rank :unread :badge :snoozed-until :archived-at :draft])

(def ^:private list-card-fields
  [:id :short-id :kind :state :version :text :options :recommended :severity :why :due :due-at :blocking
   :stale-meta :draft])

(def ^:private live-states #{:open :drafted :deferred})

(defn- expected-row [t]
  (let [{:keys [ticket agy]} (:meta t)
        tags (cond-> {} ticket (assoc :ticket ticket) agy (assoc :agy (dissoc agy :log)))]
    (cond-> (assoc (select-keys t list-fields)
                   :cards (mapv #(select-keys % list-card-fields) (filter #(live-states (:state %)) (:cards t))))
      (seq tags) (assoc :meta tags))))

(defn- check-reads!
  "Compares :ping and :sections, which may answer from what they kept, with
  each thread read by itself, which never does."
  [ctx ids]
  (let [threads (mapv #(ok! ctx :thread {:id %}) ids)
        badge (reduce + 0 (map :badge threads))]
    (expect= ":ping's badge" badge (:badge (ok! ctx :ping {})))
    (doseq [args [{} {:include-archived true} {:source :obs} {:source "agy" :include-archived true}
                  {:include-archived true :full true}]
            :let [r (ok! ctx :sections args)
                  shown (filter #(and (or (nil? (:source args)) (= (keyword (:source args)) (:source %)))
                                      (or (:include-archived args) (not= :archived (:bucket %))))
                                threads)
                  got (for [s (:sections r) t (:threads s)] [(:bucket s) t])]]
      (when (< (count shown) (count threads)) (props/reached! :some-left-out))
      (expect= (str "badge of " args) badge (:badge r))
      (expect= (str "rows of " args)
               (into {} (for [t shown]
                          [(:id t) (if (:full args)
                                     (-> t (dissoc :messages) (update :cards #(filterv (comp live-states :state) %)))
                                     (expected-row t))]))
               (into {} (map (fn [[_ t]] [(:id t) t])) got))
      (expect= (str "count of " args) (count shown) (count got))
      (doseq [[bucket t] got] (expect= "a row's section" bucket (:bucket t)))
      (doseq [s (:sections r)
              [a b] (partition 2 1 (:threads s))]
        (when (< (:rank a) (:rank b)) (throw (ex-info "a lower rank comes first" {:a a :b b}))))
      (when-not (:full args)
        (when (str/includes? (pr-str r) "WALL") (throw (ex-info "a list row holds a long text" {:args args}))))
      (let [response {:ok r}]
        (expect= "the text sent" response (edn/read-string (#'server/response-text response)))))
    (let [before @core/round-trips]
      (ok! ctx :ping {})
      (ok! ctx :sections {:include-archived true})
      (expect= "round trips of a repeated read" 0 (- @core/round-trips before)))))

(def ^:private keys* ["obs:a" "obs:b" "agy:a" "cron:c"])

(def ^:private g-id (gen/elements keys*))

(def ^:private g-wait
  "Milliseconds, around the lengths of the snoozes and deferrals drawn here."
  (gen/elements [0 1 999 1000 1001 60000]))

(def ^:private step-gens
  {:thread (gen/tuple (gen/return :thread) g-id (gen/elements core/work-states) (gen/elements [nil "exit 3"]) gen/boolean)
   ;; A source keeps a card's kind: a drafted :choice turned :triage is in no state the core knows.
   :card (gen/let [id g-id
                   [short-id kind] (gen/elements [["1" :choice] ["2" :approval] ["3" :triage] ["4" :draft]])
                   severity (gen/elements [:low :medium :high])]
           [:card id short-id kind severity])
   :message (gen/tuple (gen/return :message) g-id)
   :pick (gen/tuple (gen/return :pick) g-id)
   :dismiss (gen/tuple (gen/return :dismiss) g-id)
   :defer (gen/tuple (gen/return :defer) g-id g-wait)
   :snooze (gen/tuple (gen/return :snooze) g-id g-wait)
   :archive (gen/tuple (gen/return :archive) g-id)
   :reopen (gen/tuple (gen/return :reopen) g-id)
   :read (gen/tuple (gen/return :read) g-id)
   :advance (gen/tuple (gen/return :advance) g-wait)})

(def ^:private g-episode
  "A deadline that runs out with nothing written meanwhile, which a uniform walk seldom completes."
  (gen/let [id g-id
            wait (gen/elements [1 1000 60000])
            kind (gen/elements [:snooze :defer])]
    (case kind
      :snooze [[:thread id :working nil true] [:snooze id wait] [:advance wait]]
      :defer [[:card id "9" :triage :high] [:defer id wait] [:advance wait]])))

(def ^:private g-steps
  "Swarm: each case draws which steps it uses, their weights and a length."
  (gen/let [active (gen/not-empty (gen/set (gen/elements (sort (keys step-gens)))))
            weights (gen/vector (gen/choose 1 10) (count active))
            seeded gen/boolean
            episodes (gen/vector g-episode 0 2)
            steps (let [g (gen/frequency (mapv (fn [w a] [w (step-gens a)]) weights (sort active)))]
                    (gen/frequency [[3 (gen/vector g 0 8)] [1 (gen/vector g 9 40)]]))]
    (vec (concat (when seeded (for [id keys*] [:thread id :idle nil true])) (apply concat episodes) steps))))

(defn- step! [ctx clock [op id a b c]]
  ;; A step may name an absent thread or card; the refusal must leave the reads as they were.
  (let [u #(server/handle ctx {:token (:token ctx) :command %1 :args %2})]
    (case op
      :thread (u :upsert-thread! {:id id :title (str "title of " id) :project "guix" :jump {:kind :agy :cwd "/tmp"} :work-state a :trouble b
                                  :final wall :final-from :them
                                  :meta (cond-> {:blob {:log wall}}
                                          c (assoc :ticket {:id "U1" :phase :designing}
                                                   :agy {:owner :acp :model "pro" :effort :high :mode :plan :usage 3 :log wall}))})
      :card (u :upsert-card! {:thread id :short-id a :kind b :severity c :text "go on?" :options ["yes" "no"]
                              :why "because" :details wall :evidence "/tmp/WALL.html" :blocking (not= :triage b)
                              :stale-meta {:revision "abc"}})
      :message (u :append-message! {:thread id :text "hello"})
      :pick (u :pick! {:thread id :option 1})
      :dismiss (u :dismiss! {:thread id})
      :defer (u :triage! {:thread id :decision :defer :until (+ @clock a)})
      :snooze (u :snooze! {:thread id :until (+ @clock a)})
      :archive (u :archive! {:thread id})
      :reopen (u :reopen! {:thread id})
      :read (u :read! {:thread id})
      :advance (let [due (fn [] (let [{:keys [threads cards]} @(:state ctx)
                                      out? #(and % (<= % @clock))]
                                  [(count (filter (comp out? :snoozed-until) (vals threads)))
                                   (count (filter (comp out? :due-at) (vals cards)))]))
                     [s d] (due)]
                 (swap! clock + id)
                 (let [[s' d'] (due)]
                   (when (< s s') (props/reached! :snooze-ran-out))
                   (when (< d d') (props/reached! :deferral-ran-out)))))))

(deftest kept-reads-agree-with-every-thread
  ;; kind 4: metamorphic, the whole list against its threads read one by one.
  (props/check "kept reads" 60 #{:snooze-ran-out :deferral-ran-out :some-left-out}
               (prop/for-all [steps g-steps]
                 (let [dir (str (fs/create-temp-dir {:prefix "utkik-reads"}))
                       clock (atom t0)
                       ctx (server/start! {:dir dir :connectors [] :connectors? false :outbox-worker? false
                                           :now (fn [] @clock) :policy {:spec-dir dir}})]
                   (try
                     (check-reads! ctx [])
                     (doseq [s steps]
                       (step! ctx clock s)
                       (check-reads! ctx (keys (:threads @(:state ctx)))))
                     true
                     (finally (server/stop! ctx)
                              (fs/delete-tree dir)))))))

(deftest a-read-of-many-threads-costs-a-few-round-trips
  ;; Counted, not timed: a clock would also measure the builds beside this one.
  (props/check "cost of :sections" 6 #{:a-thousand}
               (prop/for-all [n (gen/frequency [[1 (gen/elements [0 1 512 513])] [3 (gen/choose 1000 1100)]])
                              kinds (gen/vector (gen/elements core/card-kinds) 1 4)]
                 (let [db (store/open nil)]
                   (try
                     (let [commands (for [[i kind] (map vector (range n) (cycle kinds))]
                                      {:command :upsert-thread!
                                       :args {:source :obs :external-id (str "n" i) :title (str "thread " i) :final wall
                                              :meta {:log wall}
                                              :cards [{:kind kind :severity :high :text "go on?" :details wall}]}})
                           {st :state} (store/commit! db model/empty-state "seed" (model/iso t0)
                                                      #(model/decide-all % t0 commands))
                           ;; Whether a card is live is asked once per state and kind, then kept.
                           per-kind (* (count core/card-states) (count core/card-kinds))
                           before @core/round-trips
                           r (model/sections st t0 {:include-archived true})
                           trips (- @core/round-trips before)]
                       (when (<= 1000 n) (props/reached! :a-thousand))
                       (and (= n (reduce + 0 (map (comp count :threads) (:sections r))))
                            (<= trips (+ per-kind (quot (+ n 511) 512)))
                            (<= (count (pr-str r)) (+ 200 (* 1000 n)))))
                     (finally (store/close! db)))))))

(def ^:private g-listed
  (gen/let [handle (gen/one-of [(gen/elements ["U1" "123456789" "1234567890" "12345678901" "recurring:varv-super"])
                                (gen/fmap #(apply str "h" %) (gen/vector (gen/elements "abc:-") 0 40))])
            source (gen/elements [:obs :agy :ticket :a-long-source-name])
            status (gen/elements core/statuses)
            badge (gen/choose 0 2)]
    {:handle handle :source source :status status :badge badge :cards []}))

(deftest list-columns-line-up
  (props/check "utkik list" 200 #{:long-handle}
               (prop/for-all [threads (gen/vector g-listed 1 12)
                              cut (gen/choose 0 12)]
                 (let [threads (map-indexed #(assoc %2 :title (str "TITLE" %1)) threads)
                       [a b] (split-at cut threads)
                       lines (str/split-lines (main/list-text {:badge 0 :sources []
                                                               :sections [{:title "one" :threads a} {:title "two" :threads b}]}
                                                              false))
                       rows (filter #(str/includes? % "TITLE") lines)
                       column (fn [f] (map (fn [row t] (str/index-of row (str " " (f t) " "))) rows threads))]
                   (when (some #(< 10 (count (:handle %))) threads) (props/reached! :long-handle))
                   (and (= (count threads) (count rows))
                        (every? true? (map (fn [row t] (= [(:handle t) (name (:source t)) (name (:status t)) (:title t)]
                                                          (take 4 (str/split (str/trim row) #"\s+"))))
                                           rows threads))
                        (apply = (map #(str/index-of % "TITLE") rows))
                        (every? #(= 1 %) (column :handle)))))))
