(ns spejare.agent-test
  "What holds for every front end, because all of them hand their steps to one
  broker under one risk classifier and one app policy."
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [spejare.agent :as agent]
            [spejare.controls :as controls]
            [spejare.evidence :as evidence]
            [spejare.local :as local]
            [spejare.loop :as sloop]
            [spejare.main :as main]
            [spejare.mcp :as mcp]
            [spejare.perceive :as perceive]
            [spejare.planner :as planner]
            [spejare.props :as props]
            [spejare.risk :as risk]))

(def ^:private windows
  [{:id "w1" :window 1 :label "Shop" :class "browser" :x 0 :y 0 :w 800 :h 600 :focused true}
   {:id "w2" :window 2 :label "Notes" :class "foot" :x 800 :y 0 :w 800 :h 600}])

(defn- new-world [m]
  (atom (merge {:frame 1 :t 0 :plans 0 :seat {:active false :preempted false} :cursor [5 5]
                :approvals [] :landed [] :opinions [] :waits [] :places {} :deny #{}}
               m)))

(defn- obs-of [w]
  (let [h (format "%016x" (long (:frame w)))]
    {:output [1600 1000] :cursor (:cursor w) :hash h :seat (:seat w)
     :elements (mapv #(assoc % :hash h) windows)}))

(defn- port-of
  "A desktop of two windows, a shop and a terminal, and a planner that says
  REPLIES in turn and then that it is done."
  [world replies]
  {:observe! #(obs-of @world)
   :locate (fn [target obs]
             (if-let [r (get (:places @world) target)]
               {:tier :test :rects [r]}
               (perceive/locate {:secrets []} target obs nil)))
   :read-at (fn [_ rect] (get (:reads @world) (select-keys rect [:x :y])))
   :annotate! (constantly {:ok true})
   :clear! (constantly {:ok true})
   :arm! (fn [_] (swap! world assoc :seat {:active true :preempted false}) {:active true})
   :disarm! (fn [] (swap! world assoc :seat {:active false :preempted false}) {:active false})
   :approve! (fn [rule payload]
               (let [ok (not ((:deny @world) rule))]
                 (swap! world update :approvals conj {:rule rule :payload payload :ok ok})
                 (cond-> {:ok ok} ok (assoc :token "t"))))
   :act! (fn [planned action]
           (let [w @world]
             (cond
               (or (not (get-in w [:seat :active])) (get-in w [:seat :preempted])) :dropped
               (not= (:hash planned) (:hash (obs-of w))) :stale
               :else (do (swap! world #(cond-> (-> % (update :frame inc) (update :landed conj action))
                                         (:person-after-first? %) (assoc-in [:seat :preempted] true)))
                         :ok))))
   :second-opinion (when (:ask-opinion @world)
                     (fn [context] (swap! world update :opinions conj context) :ordinary))
   :now-ms #(:t (swap! world update :t + 10))
   :sleep! #(swap! world update :t + %)
   :audit! (constantly nil)
   :paused? #(boolean (:pause @world))
   :plan! (fn [_]
            (let [n (:plans (swap! world (fn [w] (cond-> (update w :plans inc)
                                                   (= (:jump-at w) (:plans w)) (update :t + 200000)))))]
              {:ok true
               :text (json/generate-string (get replies (dec n) {:type "done" :answer "done" :evidence {:kind "hash-change"}}))}))})

(defn- click [target & [intent]]
  {:type "propose" :intent (or intent target) :action {:do "click" :target target}})

(defn- drive [world replies & [more]]
  (sloop/drive! (merge (port-of world replies) more)
                {:task "t" :goal "g" :prefs {:approval :smart :speed :fastest :max-steps 8}}))

(defn- clicks [w] (filter :click (:landed w)))
(defn- asked [w rule] (filter #(= rule (:rule %)) (:approvals w)))

(deftest the-screen-decides-what-a-click-commits
  (let [button {:x 100 :y 100 :w 80 :h 30}
        places {"the blue button" button}
        reads {{:x 100 :y 100} "Pay now $20"}]
    (let [world (new-world {:places places :reads reads})
          result (drive world [(click "the blue button" "continue")])
          [pay] (asked @world :cua.payment)]
      (is (= :done (:status result)))
      (is (some? pay) "a planner that calls a Pay button blue still pays")
      (is (= "$20" (get-in pay [:payload :amount])))
      (is (str/starts-with? (get-in pay [:payload :action-label]) "Pay now $20")
          "the person is shown the screen's words before the planner's")
      (is (= 1 (count (clicks @world)))))
    (let [world (new-world {:places places :reads reads :deny #{:cua.payment}})
          result (drive world [(click "the blue button" "continue")])]
      (is (= :approval-required (:refusal result)))
      (is (empty? (clicks @world)) "a denied payment is not clicked"))
    (let [world (new-world {:places places})
          result (drive world [(click "the blue button" "continue")])]
      (is (= :done (:status result)))
      (is (empty? (asked @world :cua.payment)) "an ordinary button stays ordinary"))
    (let [world (new-world {:places places})]
      (drive world [(click "the blue button" "buy the ticket")])
      (is (= "unknown" (get-in (first (asked @world :cua.payment)) [:payload :amount]))
          "the planner's own intent raises a click, and an amount nobody read is called unknown"))))

(deftest a-planner-touches-no-terminal
  (let [world (new-world {})
        result (drive world (vec (repeat 6 (click "Notes"))))]
    (is (= :refused (:status result)))
    (is (= :off-limits-app (:refusal result)))
    (is (empty? (:landed @world)) "not even the pointer goes there")
    (is (false? (get-in @world [:seat :active])))))

(deftest a-pause-holds-the-loop-until-the-person-resumes
  (let [world (new-world {:pause true})
        result (drive world [(click "Shop")]
                      {:wait-resume! (fn [why]
                                       (swap! world #(-> % (update :waits conj {:why why :seat (:seat %) :landed (count (:landed %))})
                                                         (assoc :pause false)))
                                       {:op :resume})})
        [wait] (:waits @world)]
    (is (= :done (:status result)))
    (is (= {:why :pause-requested :seat {:active false :preempted false} :landed 0} wait)
        "nothing was sent before the pause, and the seat was given back for it")
    (is (= 2 (count (asked @world :cua.live_control))) "going on takes a new approval")
    (is (= 1 (count (clicks @world))))))

(deftest the-person-taking-over-ends-a-run-nobody-can-resume
  (let [world (new-world {:person-after-first? true})
        result (drive world [(click "Shop")])]
    (is (= :refused (:status result)))
    (is (= :human-preempted (:refusal result)))
    (is (empty? (clicks @world)))
    (is (false? (get-in @world [:seat :active])))))

(deftest a-session-that-ran-out-is-asked-for-again
  (let [world (new-world {:jump-at 0})
        result (drive world [(click "Shop") (click "Shop")])]
    (is (= :done (:status result)))
    (is (= 2 (count (asked @world :cua.live_control))) "the person approves the second two minutes")
    (is (= 1 (count (clicks @world))))))

(deftest choosing-from-a-list-still-asks-before-enter
  (let [snap [{:id 1 :role :combo :name "Country" :rect {:x 10 :y 10 :w 100 :h 20}}]
        {:keys [ok steps]} (controls/compile-dsl "choose 1 \"Country\" = \"Sweden\"" snap)]
    (is ok)
    (is (= [:pointer-click :key-type :form-submit] (mapv :kind steps)))))

(def ^:private order {:pointer-click 0 :form-submit 1 :payment-confirm 2})

(deftest words-only-raise-a-click
  (props/check "risk words" 300 #{:pointer-click :form-submit :payment-confirm :raised}
               (prop/for-all [texts (gen/vector (gen/elements ["the blue button" "Save" "Send" "delete all" "Pay now"
                                                               "Sort order" "continue" nil "" "Transfer funds"])
                                                0 4)
                              more (gen/elements ["ok" "Submit" "Buy" nil])]
                 (let [before (apply risk/click-kind texts)
                       after (apply risk/click-kind (conj texts more))]
                   (props/reached! before)
                   (when (< (order before) (order after)) (props/reached! :raised))
                   (<= (order before) (order after))))))

(deftest a-window-asked-for-as-a-window-needs-no-model
  (let [elements [{:id "w1" :label "Budget 2026" :class "calc"}
                  {:id "w2" :label "Budget notes" :class "term"}
                  {:id "w3" :label "Mail" :class "chrome"}]]
    (is (= "w3" (:id (local/named-window "circle the mail window" elements))))
    (is (= "w1" (:id (local/named-window "the budget 2026 window" elements))))
    (is (nil? (local/named-window "circle the budget window" elements)) "two windows fit")
    (is (nil? (local/named-window "click mail" elements)) "it did not say window")
    (is (nil? (local/named-window "the save button in the mail window" elements)) "it names more than the window")
    (is (nil? (local/named-window "the \"mail\" window" elements)) "quoted text is for the tiers that read")
    (is (= {:tier :local :rects [(nth elements 2)]}
           (perceive/locate {:secrets [] :jev {:key "k" :endpoint "http://127.0.0.1:9/never"}}
                            "circle the mail window" {:output [1600 1000] :elements elements} nil))
        "and Jev is not asked")))

(def ^:private gen-json-value
  (gen/one-of [(gen/elements [nil true 5 1.5 1e308 "" "click" "propose" "done" "left" [] {} [1 2] ["a" "b"] [1 2 3]])
               gen/string-ascii]))

(deftest a-planner-reply-of-any-shape-is-a-turn
  (props/check "planner replies" 400 #{:propose :ask :done :guide :invalid}
               (prop/for-all [type (gen/frequency [[3 (gen/elements ["propose" "ask" "done" "guide" "Propose"])] [1 gen-json-value]])
                              do (gen/frequency [[2 (gen/elements ["click" "drag" "scroll" "window"])] [1 gen-json-value]])
                              button gen-json-value
                              from gen-json-value
                              to gen-json-value
                              kind gen-json-value
                              extra gen-json-value]
                 (let [turn (planner/parse-turn
                             (json/generate-string {:type type :intent extra :question extra :answer extra :target extra
                                                    :shape kind :evidence {:kind kind}
                                                    :action {:do do :button button :from from :to to :target extra
                                                             :dx extra :dy extra}}))]
                   (props/reached! (:type turn))
                   (and (contains? #{:propose :ask :done :guide :invalid} (:type turn))
                        (every? #(or (nil? %) (and (= 2 (count %)) (every? integer? %)))
                                [(get-in turn [:action :from]) (get-in turn [:action :to])]))))))

(deftest evidence-is-checked-against-what-the-host-kept
  (let [before {:elements [{:label "Inbox" :class "mail"}]}
        after {:elements [{:label "Inbox" :class "mail"} {:label "Message sent" :class "mail"}]}
        ledger {:actions 2 :initial-text (evidence/observation-text before)}
        match #(:verified (evidence/verify-claim {} ledger after {:kind :control-match :text %}))]
    (is (true? (match "message sent")))
    (is (false? (match ".")) "a pattern is only its own characters")
    (is (false? (match "se")) "two characters name nothing")
    (is (false? (match "Inbox")) "what was there before is no news")
    (is (false? (match "absent"))))
  (let [dir (fs/create-temp-dir {:prefix "spejare-dl-"})
        elsewhere (fs/create-temp-dir {:prefix "spejare-elsewhere-"})]
    (try
      (spit (str (fs/path elsewhere "report.pdf")) "x")
      (let [start (- (System/currentTimeMillis) 5000)
            ledger {:actions 1 :started-wall-ms start :download-dir (str dir)}
            got #(:verified (evidence/verify-claim {} ledger {} (merge {:kind :download} %)))]
        (is (false? (got {:filename-glob "*"})))
        (is (false? (got {:filename-glob "*" :dir (str elsewhere)})) "the planner does not pick the folder")
        (is (false? (got {:filename-glob (str "../" (fs/file-name elsewhere) "/*")})) "nor climb out of it")
        (spit (str (fs/path dir "report.pdf")) "x")
        (is (true? (got {:filename-glob "*.pdf"})))
        (is (false? (:verified (evidence/verify-claim {} (assoc ledger :started-wall-ms (+ (System/currentTimeMillis) 60000))
                                                      {} {:kind :download :filename-glob "*.pdf"})))
            "a file older than the task is not its download"))
      (finally (fs/delete-tree dir) (fs/delete-tree elsewhere)))))

(deftest a-slip-in-an-option-is-an-error
  (let [overrides #(try (#'main/pref-overrides %) (catch clojure.lang.ExceptionInfo e (:error (ex-data e))))]
    (is (= {:privacy :local-only :approval :per-step} (overrides {:privacy "local-only" :approval "Per-Step"})))
    (is (= :usage (overrides {:privacy "local"})))
    (is (= :usage (overrides {:approval "perstep"})))
    (is (= :usage (overrides {:speed "fast"})))
    (is (= :usage (overrides {:max-steps "0"})))
    (is (= :usage (overrides {:max-steps "many"})))))

(deftest only-what-went-wrong-is-put-on-the-screen
  (is (nil? (main/notice {:status :drawn})))
  (is (nil? (main/notice {:status :done :actions 2})))
  (is (= "refused: target-unclear (2 places match: budget)"
         (main/notice {:status :refused :refusal :target-unclear :reason "2 places match: budget"})))
  (is (string? (main/notice {:status :nothing-found})))
  (is (string? (main/notice {:status :nothing-said}))))

(deftest escalating-keeps-what-already-commits
  (is (= [:credential-inject] (map :kind (agent/escalate {:do :type :keys [[0 30]] :kind :credential-inject :label "inject"}))))
  (is (= [:payment-confirm] (map :kind (agent/escalate {:do :click :kind :payment-confirm}))))
  (is (= [:form-submit] (map :kind (agent/escalate {:do :click :kind :pointer-click}))))
  (is (= ["fill \"Pin\" (1/2)" "fill \"Pin\" (2/2)"]
         (map :label (agent/escalate {:do :type :keys (vec (repeat 20 [0 30])) :kind :key-type :label "fill \"Pin\""})))
      "text that must not be shown is typed in numbered pieces"))

(deftest the-second-opinion-reads-what-an-agent-types
  (let [world (new-world {:ask-opinion true})
        ctx {:env {} :port (constantly (assoc (port-of world []) :pause! (constantly nil)))}
        line (json/generate-string {:jsonrpc "2.0" :id 1 :method "tools/call"
                                    :params {:name "type" :arguments {:text "hello there"}}})
        reply (binding [*err* (java.io.StringWriter.)] (mcp/answer ctx line))]
    (is (false? (get-in reply [:result :isError])))
    (is (= ["type \"hello there\""] (map :step (:opinions @world))))))
