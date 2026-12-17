(ns rexmux.agents-test
  (:require [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [rexmux.agents :as a]
            [rexmux.props :refer [trials]]))

(deftest a-real-rex-event-becomes-a-blocked-agent
  (let [evs (map #(json/parse-string % true) (remove str/blank? (str/split-lines (slurp "test/fixtures/events-blocked.ndjson"))))
        s (reduce a/report a/empty-state (keep a/from-event evs))
        [row] (a/attention s)]
    (is (= ["blocked" "question" "pi" "Which file?"] ((juxt :state :kind :app :msg) row)))))

(def blocks ["b1" "b2" "b3" "b4"])
(def servers ["local" "far" nil])
(def sessions ["s1" "s2"])

(def gen-step
  (gen/one-of
   [(gen/let [b (gen/elements blocks)
              srv (gen/elements servers)
              sess (gen/elements sessions)
              id (gen/elements ["" "x" "y"])
              rec (gen/frequency
                   [[5 (gen/let [st (gen/elements (conj a/states "clear" "bogus"))
                                 msg (gen/elements [nil "" "hi" "line1\nline2" 42])]
                         {:state st :app "pi" :msg msg})]
                    [1 (gen/return nil)]])]
      [:report {:session sess :server srv :block b :id id :record rec}])
    (gen/fmap (fn [b] [:focus b]) (gen/elements blocks))
    (gen/fmap (fn [b] [:close b]) (gen/elements blocks))
    (gen/fmap (fn [b] [:next-blocked b]) (gen/elements (conj blocks nil)))
    (gen/fmap (fn [b] [:next-attention b]) (gen/elements (conj blocks nil)))]))

(defn- apply-step [{:keys [state focus]} [kind x]]
  (case kind
    :report {:state (a/report state x) :focus focus}
    :focus {:state (a/focused state x) :focus x}
    :close {:state (a/block-closed state x) :focus focus}
    :next-blocked (let [n (a/next-blocked state x)] {:state (cond-> state n (a/focused (:block n))) :focus (or (:block n) focus)})
    :next-attention (let [n (a/next-attention state x)] {:state (cond-> state n (a/focused (:block n))) :focus (or (:block n) focus)})))

(defn- blocked [state] (set (keep (fn [[b e]] (when (= "blocked" (:state (a/status e))) b)) (:blocks state))))

(deftest blocked-agents-stay-in-attention-and-are-reachable
  (let [seen (atom #{})
        r (tc/quick-check
           (trials 400)
           (prop/for-all [steps (gen/vector gen-step 0 40)]
             (let [{:keys [state focus]} (reduce apply-step {:state a/empty-state :focus nil} steps)
                   bl (blocked state)
                   att (a/attention state)
                   att-blocks (mapv :block att)
                   lst (a/listing state)
                   visited-bl (loop [cur focus n (count bl) acc #{}]
                                (if (zero? n) acc
                                    (let [nb (a/next-blocked state cur)] (recur (:block nb) (dec n) (conj acc (:block nb))))))
                   visited-att (loop [cur focus n (count att) acc #{}]
                                 (if (zero? n) acc
                                     (let [na (a/next-attention state cur)] (recur (:block na) (dec n) (conj acc (:block na))))))]
               (doseq [[k x] steps :when (= k :report)]
                 (when (nil? (:record x)) (swap! seen conj :nil-record))
                 (when (= "far" (:server x)) (swap! seen conj :multi-server)))
               (doseq [row lst]
                 (swap! seen conj (:state row))
                 (when (= "done" (:state row))
                   (swap! seen conj (if (:seen? row) :done-seen :done-unseen))))
               (and (every? (set att-blocks) bl)
                    (= bl (disj visited-bl nil))
                    (= (set att-blocks) (disj visited-att nil))
                    (or (seq att) (nil? (a/next-attention state focus)))
                    (= (sort-by (juxt #(a/rank (:state %)) :block) att) att)
                    (= (sort-by (juxt #(a/rank (:state %) 99) :block) lst) lst)
                    (= (set (keys (:blocks state))) (set (map :block lst)))
                    (every? #(boolean? (:seen? %)) lst)
                    (every? #(string? (a/line %)) lst)
                    (every? #(not (#{"idle" "working"} (:state %))) att)))))]
    (is (:pass? r) (pr-str (select-keys r [:seed :shrunk])))
    (is (empty? (remove @seen #{"blocked" "error" "working" "idle" :done-seen :done-unseen :nil-record :multi-server}))
        (str "missing reach: " (pr-str (vec (remove @seen #{"blocked" "error" "working" "idle" :done-seen :done-unseen :nil-record :multi-server})))))))

(deftest property-from-event-decodes-supported-events-and-ignores-others
  (let [gen-ev (gen/one-of
                [(gen/let [sid (gen/elements sessions) b (gen/elements blocks) id (gen/elements ["" "1"]) st (gen/elements a/states)]
                   [:changed {:payload {:session_id sid :event {:type "block_event"
                                                                :payload {:name "program_status_changed" :block_id b
                                                                          :payload {:id id :record {:state st}}}}}}])
                 (gen/let [sid (gen/elements sessions) b (gen/elements blocks) id (gen/elements ["" "1"])]
                   [:removed {:payload {:session_id sid :event {:type "block_event"
                                                                :payload {:name "program_status_removed" :block_id b
                                                                          :payload {:id id}}}}}])
                 (gen/let [sid (gen/elements sessions) b (gen/elements blocks)]
                   [:closed {:payload {:session_id sid :event {:type "block_closed" :payload {:block_id b}}}}])
                 (gen/let [t (gen/elements ["other" "window_changed" nil])]
                   [:other {:payload {:session_id "s1" :event {:type t :payload {:name "other"}}}}])])
        seen (atom #{})
        r (tc/quick-check
           (trials 200)
           (prop/for-all [[kind ev] gen-ev]
             (swap! seen conj kind)
             (let [res (a/from-event ev)]
               (case kind
                 :changed (and (map? res) (some? (:record res)) (some? (:block res)))
                 :removed (and (map? res) (contains? res :record) (nil? (:record res)))
                 :closed (true? (:closed res))
                 :other (nil? res)))))]
    (is (:pass? r) (pr-str (select-keys r [:seed :shrunk])))
    (is (= #{:changed :removed :closed :other} @seen))))

(deftest focusing-done-marks-it-seen-but-blocked-stays
  (let [s (-> a/empty-state
              (a/report {:block "b1" :record {:state "done"}})
              (a/report {:block "b2" :record {:state "blocked"}}))]
    (is (= ["b2" "b1"] (map :block (a/attention s))))
    (is (= ["b2"] (map :block (a/attention (-> s (a/focused "b1") (a/focused "b2"))))))))

(deftest unknown-state-is-ignored-and-clear-removes
  (let [s (a/report a/empty-state {:block "b1" :record {:state "working"}})]
    (is (= s (a/report s {:block "b1" :record {:state "sleeping"}})))
    (is (= a/empty-state (a/report s {:block "b1" :record {:state "clear"}})))))

(deftest unfocused-transition-to-done-resets-seen-and-status-tiebreaks-deterministically
  (let [s (-> a/empty-state
              (a/report {:block "b1" :id "1" :record {:state "working"}})
              (a/focused "b1")
              (a/focused "b2")
              (a/report {:block "b1" :id "1" :record {:state "done"}}))]
    (is (= ["b1"] (map :block (a/attention s))) "unfocused block transitioning to done requests attention"))
  (let [r1 {"a" {:state "blocked" :msg "first"} "b" {:state "blocked" :msg "second"}}
        r2 (array-map "b" {:state "blocked" :msg "second"} "a" {:state "blocked" :msg "first"})]
    (is (= (a/status {:records r1}) (a/status {:records r2})) "status tie-breaker is independent of map order"))
  (is (string? (a/line {:state "done" :app "pi" :msg 42 :block "block:123456"})) "non-string :msg does not throw"))
