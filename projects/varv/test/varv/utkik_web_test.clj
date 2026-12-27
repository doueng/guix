(ns varv.utkik-web-test
  "The promises of varv.web's /api/utkik and the page's half of it: one decision
  lands on the card the phone showed or on none, patches rebuild the inbox the
  server has, and a stream lost in any way comes back. The daemon is the oracle
  for which decisions a card takes."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [clojure.test :refer [deftest use-fixtures]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [varv.hermetic :as hermetic]
            [varv.props :as props]
            [varv.utkik :as utkik]
            [varv.web :as web]
            [varv.web.utkik :as view])
  (:import [java.net InetAddress ServerSocket Socket]))

(def ^:private login "owner@example.com")

(def ^:private core-bin
  "utkik-core: Bazel's, this checkout's, or the installed utkik's."
  (delay (first (filter #(some-> % fs/exists?)
                        [(System/getenv "UTKIK_CORE_BIN")
                         (str (fs/absolutize "../utkik/build/utkik-core"))
                         (some-> (fs/which "utkik") fs/canonicalize fs/parent fs/parent (fs/path "build" "utkik-core") str)]))))

(def ^:private ^:dynamic *daemon* "The daemon's directory." nil)
(def ^:private ^:dynamic *relay* "{:dir :before}, the way the phone's server reaches the daemon." nil)

(defn- relay!
  [dir relay-dir]
  (let [ss (ServerSocket. 0 50 (InetAddress/getLoopbackAddress))
        before (atom nil)]
    (spit (str (fs/path relay-dir "port")) (str (.getLocalPort ss)))
    (fs/copy (fs/path dir "token") relay-dir)
    (future
      (loop []
        (when-let [s (try (.accept ss) (catch java.io.IOException _ nil))]
          (with-open [s s
                      in (io/reader (.getInputStream s))
                      out (io/writer (.getOutputStream s))]
            (when-let [line (.readLine in)]
              (let [[[n f]] (swap-vals! before (fn [[n f]] (when (and n (pos? n)) [(dec n) f])))]
                (when (= 0 n) (f)))
              (with-open [d (Socket. "127.0.0.1" (int (parse-long (str/trim (slurp (str (fs/path dir "port")))))))
                          din (io/reader (.getInputStream d))
                          dout (io/writer (.getOutputStream d))]
                (.write dout (str line "\n"))
                (.flush dout)
                (.write out (str (.readLine din) "\n"))
                (.flush out))))
          (recur))))
    {:dir relay-dir :before before :close #(.close ss)}))

(use-fixtures :once
  (fn [run]
    (fs/with-temp-dir [tmp {:prefix "varv-utkik-web"}]
      (let [dir (str (fs/create-dir (fs/path tmp "utkik")))
            daemon (p/process {:out (fs/file tmp "serve.log") :err :out
                               :extra-env {"UTKIK_DATA_DIR" dir "UTKIK_CONNECTORS" "local" "UTKIK_PORT" "0"
                                           "UTKIK_CORE_BIN" (str @core-bin)
                                           "UTKIK_POLICY_PATH" (str (fs/path dir "policy.edn"))}}
                              "snabb" "-cp" (str (fs/absolutize "../utkik/src")) "-m" "utkik.main" "serve")]
        (try
          (when-not (hermetic/wait-for #(:ok (utkik/call dir :ping {})))
            (throw (ex-info (str "utkik did not start: " (slurp (fs/file tmp "serve.log"))) {})))
          (doseq [n [1 2]]
            (utkik/call dir :upsert-thread! {:source :obs :external-id (str "quiet-" n) :title "Quiet" :work-state :idle}))
          (let [relay (relay! dir (str (fs/create-dir (fs/path tmp "relay"))))]
            (try (binding [*daemon* dir *relay* relay] (run))
                 (finally ((:close relay)))))
          (finally (p/destroy-tree daemon) (deref daemon 5000 nil)))))))

(defn- ok! [command args]
  (let [{:keys [ok] :as r} (utkik/call *daemon* command args)]
    (when (:error r) (throw (ex-info (str command ": " (pr-str r)) r)))
    ok))

(defn- phone
  [app method uri & [query body]]
  (let [{:keys [status body]} (app {:uri uri :request-method method :query-string query
                                    :headers {"tailscale-user-login" login "host" "varv.test" "origin" "https://varv.test"
                                              "content-type" "application/json"}
                                    :body (when body (java.io.ByteArrayInputStream. (.getBytes (json/generate-string body) "UTF-8")))})]
    [status (json/parse-string body true)]))

(def ^:private gen-slot (gen/choose 0 3))
(def ^:private gen-kind (gen/elements [:choice :approval :triage :draft]))
(def ^:private gen-action
  (gen/frequency [[6 (gen/elements ["pick" "answer" "approve" "accept" "defer" "dismiss"])]
                  [6 (gen/return :offered)]]))

(def ^:private gen-op
  (gen/frequency
   [[4 (gen/tuple (gen/return :upsert) gen-slot gen-kind)]
    [2 (gen/tuple (gen/return :draft-elsewhere) gen-slot)]
    [1 (gen/tuple (gen/return :dismiss-elsewhere) gen-slot)]
    [3 (gen/tuple (gen/return :look) gen-slot)]
    [7 (gen/tuple (gen/return :decide) gen-slot gen-action gen/nat
                  (gen/frequency [[3 (gen/return nil)] [1 (gen/return :before-tap)] [3 (gen/choose 0 2)]])
                  (gen/frequency [[5 (gen/return true)] [1 (gen/return false)]]))]]))

(def ^:private offered {:pick "pick" :edit-draft "answer" :approve "approve" :accept "accept" :defer "defer" :dismiss "dismiss"})
(def ^:private decided #{:dispatched :resolved :dismissed :deferred})

(defn- run-ops
  [ops]
  (let [app (web/handler "/nonexistent" (constantly login) "/nonexistent" (constantly {}) (constantly {}) (:dir *relay*))
        trial (str (random-uuid))
        texts (atom 0)
        kinds (atom {})
        shown (atom {})
        tid #(str "obs:" trial "-" %)
        truth (fn [slot id] (some #(when (= id (:id %)) %) (:cards (ok! :thread {:id (tid slot)}))))
        upsert! (fn [slot kind]
                  (swap! kinds assoc slot kind)
                  (ok! :upsert-thread!
                       {:source :obs :external-id (str trial "-" slot) :title (str "Thread " slot) :work-state :idle
                        :cards [{:id (str "c-" (name kind)) :kind kind :severity :high :options ["A" "B"]
                                 :state :open :text (str "Question " (swap! texts inc))}]}))
        reword! (fn [slot card]
                  (ok! :upsert-card! {:thread (tid slot) :id (:short-id card)
                                      :text (str "Question " (swap! texts inc))}))
        look! (fn [slot]
                (when (@kinds slot)
                  (swap! shown assoc slot
                         (last (:cards (second (phone app :get "/api/utkik/thread" (str "id=" (tid slot)))))))))
        decide! (fn [slot action n race look?]
                  (when look? (look! slot))
                  (when-let [seen (@shown slot)]
                    (let [allowed (set (keep offered (view/actions seen)))
                          action (if (= :offered action) (if (seq allowed) (nth (sort allowed) (mod n (count allowed))) "dismiss") action)
                          _ (when (= :before-tap race) (reword! slot seen))
                          before (truth slot (:id seen))
                          raced? (atom false)
                          race (if (and (int? race) (#{"dismiss" "defer"} action)) 0 race)
                          _ (reset! (:before *relay*) (when (int? race) [race (bound-fn [] (reset! raced? true) (reword! slot seen))]))
                          [status answer] (phone app :post "/api/utkik/decide" nil
                                                 {:thread (tid slot) :card (:id seen) :version (:version seen)
                                                  :action action :option 2 :text "in my own words"})
                          _ (reset! (:before *relay*) nil)
                          after (truth slot (:id seen))
                          same? (= (:text seen) (:text before))
                          why {:action action :status status :answer answer :seen seen :before before :after after :raced @raced?}]
                      (props/reached! :landed (= 200 status))
                      (props/reached! :raced (and @raced? (allowed action)))
                      (props/reached! :outdated (not same?))
                      (props/reached! :not-offered (and same? (not (allowed action))))
                      (cond
                        (and (= 200 status) (not= (:text seen) (:text after))) [:decided-a-card-never-shown why]
                        (and (= 200 status) (not (decided (:state after)))) [:said-done-but-was-not why]
                        (and (not= 200 status) (not (decided (:state before))) (decided (:state after))) [:decided-but-said-not why]
                        (and (not= 200 status) (not= :drafted (:state before)) (= :drafted (:state after))) [:half-made-decision why]
                        (and (not @raced?) (= (:version seen) (:version before)) (not= (= 200 status) (contains? allowed action)))
                        [:page-and-utkik-disagree why]))))
        patches (atom {})
        refresh! (fn []
                   (some (fn [query]
                           (let [[_ now] (phone app :get "/api/utkik/inbox" query)
                                 held (get @patches query)
                                 p (some-> held (view/patch now) json/generate-string (json/parse-string true))]
                             (swap! patches assoc query now)
                             (props/reached! :patched (seq (:upsert p)))
                             (props/reached! :cut (some :more (:sections now)))
                             (when (and held (not= now (view/patched held p))) [:patch-lost-something query])))
                         ["limit=1" "limit=500"]))]
    (try
      (refresh!)
      (reduce (fn [_ [op slot a b c d]]
                (when-let [broken (or (case op
                                        :upsert (do (upsert! slot a) nil)
                                        :draft-elsewhere (do (utkik/call *daemon* :pick! {:thread (tid slot) :option 1}) nil)
                                        :dismiss-elsewhere (do (utkik/call *daemon* :dismiss! {:thread (tid slot)}) nil)
                                        :look (do (look! slot) nil)
                                        :decide (decide! slot a b c d))
                                      (refresh!))]
                  (reduced (conj broken op))))
              nil ops)
      (finally (doseq [slot (keys @kinds)] (ok! :archive! {:thread (tid slot)}))))))

(deftest a-decision-lands-on-the-card-shown-or-on-none
  (props/check "utkik decisions" 40
               (prop/for-all [ops (gen/vector gen-op 12 30)] (nil? (run-ops ops)))
               :fast 14
               :explain run-ops
               :reach #{:landed :raced :outdated :not-offered :patched :cut}))

(def ^:private limits {:connect-ms 4000 :quiet-ms 15000})

(def ^:private gen-weather
  "What each second brings: whether the page is seen, what a connect attempt
  comes to, and whether an open stream speaks, is silent or breaks."
  (gen/vector (gen/hash-map :seconds (gen/choose 1 25)
                            :wanted? (gen/frequency [[4 (gen/return true)] [1 (gen/return false)]])
                            :connect (gen/elements [:opens :hangs :fails])
                            :talk (gen/elements [:speaks :silent :breaks]))
              1 10))

(defn- ride
  [weather]
  (reduce (fn [[most link now] {:keys [wanted? connect talk]}]
            (let [now (+ now 1000)
                  lost {:phase :closed :retry-at (+ now 2000)}
                  link (case (:phase link)
                         :connecting (case (:fate link) :opens (assoc link :phase :open :at now) :hangs link :fails lost)
                         :open (case (if (:dead? link) :silent talk)
                                 :speaks (assoc link :heard now) :silent (assoc link :dead? true) :breaks lost)
                         link)
                  streams (if (= :closed (:phase link)) 0 1)]
              (case (view/link-step link now wanted? limits)
                :open [(max most (inc streams)) {:phase :connecting :at now :fate connect} now]
                :close [most (if wanted? lost {:phase :closed}) now]
                [most link now])))
          [0 {:phase :closed} 0] weather))

(deftest a-lost-stream-comes-back
  (props/check "utkik stream" 300
               (prop/for-all [spells gen-weather]
                 (let [weather (mapcat #(repeat (:seconds %) %) spells)
                       fair (repeat 30 {:wanted? true :connect :opens :talk :speaks})
                       away (repeat 2 {:wanted? false :connect :hangs :talk :silent})
                       [_ stormy] (ride weather)
                       [most after] (ride (concat weather fair))
                       [_ gone] (ride (concat weather away))]
                   (props/reached! :hanging (= :connecting (:phase stormy)))
                   (props/reached! :lost (:retry-at stormy))
                   (and (= 1 most) (= :open (:phase after)) (some? (:heard after)) (= :closed (:phase gone)))))
               :reach #{:hanging :lost}))

(def ^:private gen-batch-thread
  (gen/let [n (gen/choose 1 50)
            live-count (gen/frequency [[6 (gen/return 1)] [2 (gen/return 2)]])
            kind (gen/elements [:approval :choice :triage])
            text (gen/elements ["Land T10 into master" "Do not land yet" "Approve deploy" "Merge PR" "Pick a name"])
            rec (gen/elements [nil 1])]
    {:id (str "varv:T" n) :source "varv" :handle (str "T" n) :live-count live-count
     :ask {:id (str "c" n) :version 1 :kind kind :state :open :text text
           :options ["Land it" "Wait before merging"] :recommended rec}}))

(deftest property-compress-batches-partitions-threads-safely
  (props/check "utkik batch compression" 250
               (prop/for-all [threads (gen/vector gen-batch-thread 0 12)]
                 (let [uniq (vec (vals (into {} (map (juxt :id identity)) threads)))
                       {:keys [batches rest]} (view/compress-batches uniq)
                       batched-ids (mapv :thread (mapcat :items batches))
                       rest-ids (mapv :id rest)]
                   (props/reached! :has-land (some #(= :land (:ask %)) batches))
                   (props/reached! :has-approve (some #(= :approve (:ask %)) batches))
                   (props/reached! :doubt-not-batched
                                   (some #(and (re-find #"(?i)\bnot\b|\bwait\b" (str (get-in % [:ask :text])))
                                               (not (some #{(:id %)} batched-ids)))
                                         uniq))
                   (props/reached! :multi-card-not-batched
                                   (some #(and (> (:live-count %) 1)
                                               (not (some #{(:id %)} batched-ids)))
                                         uniq))
                   (and (every? #(>= (count (:items %)) 2) batches)
                        (= (count batched-ids) (count (distinct batched-ids)))
                        (= (set (map :id uniq)) (into (set batched-ids) rest-ids))
                        (not-any? (set batched-ids) rest-ids))))
               :reach #{:has-land :has-approve :doubt-not-batched :multi-card-not-batched}))
