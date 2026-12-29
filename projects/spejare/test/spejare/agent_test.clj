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
            [spejare.apps :as apps]
            [spejare.broker :as broker]
            [spejare.controls :as controls]
            [spejare.evidence :as evidence]
            [spejare.keys :as keys]
            [spejare.local :as local]
            [spejare.loop :as sloop]
            [spejare.main :as main]
            [spejare.mcp :as mcp]
            [spejare.perceive :as perceive]
            [spejare.planner :as planner]
            [spejare.props :as props]
            [spejare.risk :as risk]
            [spejare.session :as session]))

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
        (is (false? (got {:filename-glob "["})) "a malformed glob is rejected, not thrown")
        (is (false? (got {:filename-glob "**"})) "recursive globs are rejected")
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
    (is (= :usage (overrides {:approval "guide"})))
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

(deftest editor-scroll-drag-and-guard-races-are-held-to-policy
  (props/check
   "editor and guard policy" 200
   #{:editor-scroll-ok :editor-scroll-denied :editor-drag-ok :editor-drag-denied
     :drag-to-terminal-refused :drag-to-editor-refused :editor-swap-refused}
   (prop/for-all [scenario (gen/elements [:scroll-editor :drag-editor :drag-to-terminal :drag-to-editor :editor-swap])
                  deny? gen/boolean]
     (let [ed1 {:id "w3" :window 3 :label "main.clj" :class "dev.zed.Zed" :x 0 :y 600 :w 800 :h 400}
           ed2 {:id "w4" :window 4 :label "other.clj" :class "code" :x 0 :y 600 :w 800 :h 400 :focused true}
           term {:id "w2" :window 2 :label "Notes" :class "foot" :x 800 :y 0 :w 800 :h 600}
           shop {:id "w1" :window 1 :label "Shop" :class "browser" :x 0 :y 0 :w 800 :h 600 :focused true}
           shop2 {:id "w5" :window 5 :label "Docs" :class "browser" :x 800 :y 0 :w 800 :h 600}
           base-wins (case scenario
                       (:scroll-editor :drag-editor) [shop ed1]
                       (:drag-to-terminal :drag-to-editor) [shop shop2]
                       :editor-swap [(assoc ed1 :focused true)])
           world (new-world {:deny (if deny? #{:cua.submit} #{}) :wins base-wins :acts 0})
           obs! (fn []
                  (let [w @world
                        h (format "%016x" (long (:frame w)))]
                    {:output [1600 1000] :cursor (:cursor w) :hash h :seat (:seat w)
                     :elements (mapv #(assoc % :hash h) (:wins w))}))
           proposal (case scenario
                      :scroll-editor {:type "propose" :intent "scroll code"
                                      :action {:do "scroll" :target "main.clj" :dx 0 :dy -120}}
                      :drag-editor {:type "propose" :intent "select code"
                                    :action {:do "drag" :from [100 700] :to [300 700]}}
                      (:drag-to-terminal :drag-to-editor)
                      {:type "propose" :intent "drag item"
                       :action {:do "drag" :from [100 100] :to [900 100]}}
                      :editor-swap {:type "propose" :intent "type long text"
                                    :action {:do "type" :text "0123456789abcdef0123456789"}})
           port (assoc (port-of world (if (= :drag-to-terminal scenario) (vec (repeat 3 proposal)) [proposal]))
                       :observe! obs!
                       :act! (fn [planned action]
                               (let [w @world]
                                 (cond
                                   (or (not (get-in w [:seat :active])) (get-in w [:seat :preempted])) :dropped
                                   (not= (:hash planned) (:hash (obs!))) :stale
                                   :else
                                   (do
                                     (swap! world
                                            (fn [cur]
                                              (let [nxt (-> cur (update :frame inc) (update :acts inc)
                                                            (update :landed conj action))]
                                                (cond
                                                  (and (= :drag-to-terminal scenario) (:move action))
                                                  (assoc nxt :wins [shop term])
                                                  (and (= :drag-to-editor scenario) (:move action))
                                                  (assoc nxt :wins [shop (assoc ed1 :x 800 :y 0 :w 800 :h 600)])
                                                  (and (= :editor-swap scenario) (= 1 (:acts nxt)))
                                                  (assoc nxt :wins [ed2])
                                                  :else nxt))))
                                     :ok)))))
           res (sloop/drive! port {:task "t" :goal "g" :prefs {:approval :smart :speed :fastest :max-steps 4 :max-reconciles 1}})
           submits (asked @world :cua.submit)
           inputs (remove :move (:landed @world))]
       (case scenario
         :scroll-editor
         (do (props/reached! (if deny? :editor-scroll-denied :editor-scroll-ok))
             (and (= 1 (count submits))
                  (= "dev.zed.Zed" (get-in (first submits) [:payload :host]))
                  (= (if deny? 0 1) (count inputs))))

         :drag-editor
         (do (props/reached! (if deny? :editor-drag-denied :editor-drag-ok))
             (and (= 1 (count submits))
                  (= "dev.zed.Zed" (get-in (first submits) [:payload :host]))
                  (= (if deny? 0 1) (count inputs))))

         :drag-to-terminal
         (do (props/reached! :drag-to-terminal-refused)
             (and (= :off-limits-app (:refusal res)) (empty? inputs)))

         :drag-to-editor
         (do (props/reached! :drag-to-editor-refused)
             (and (= :approval-required (:refusal res)) (empty? inputs)))

         :editor-swap
         (do (props/reached! :editor-swap-refused)
             (and (= :approval-required (:refusal res))
                  (if deny? (empty? inputs) (= 1 (count inputs))))))))))

(deftest masked-title-private-window-is-refused-upfront
  (let [vault-tab {:id "w1" :window 1 :label "Bitwarden Web Vault" :class "firefox"
                   :x 0 :y 0 :w 800 :h 600 :focused true}
        masked (apps/mask vault-tab)]
    (is (= :off-limits-app (:refusal (apps/policy [masked]))))
    (let [world (new-world {})
          port (assoc (port-of world (vec (repeat 3 {:type "propose" :intent "submit" :action {:do "press" :chord "enter"}})))
                      :observe! #(let [h (format "%016x" (long (:frame @world)))]
                                   {:output [1600 1000] :cursor [10 10] :hash h :seat (:seat @world)
                                    :elements [(assoc vault-tab :hash h)]}))
          res (sloop/drive! port {:task "t" :goal "g" :prefs {:approval :smart :speed :fastest :max-steps 2 :max-reconciles 1}})]
      (is (= :off-limits-app (:refusal res)))
      (is (empty? (asked @world :cua.submit)) "no per-step biogate prompt fires for an off-limits tab")
      (is (empty? (:landed @world))))))

(deftest dsl-proposals-cannot-bypass-risk-or-screen-ocr
  (let [snap [{:id 1 :role :button :name "Pay now $20" :rect {:x 100 :y 100 :w 80 :h 30}}
              {:id 2 :role :button :name "the blue button" :rect {:x 200 :y 100 :w 80 :h 30}}]]
    (is (= :wrong-control-role (:error (controls/compile-dsl "check 1 \"Pay now $20\" on" snap)))
        "check cannot click a button or window")
    (is (= :payment-confirm (:kind (first (:steps (controls/compile-dsl "fill 1 \"Pay now $20\" = \"x\"" snap)))))
        "fill on a risky control still classifies its click")
    (let [world (new-world {:reads {{:x 200 :y 100} "Pay now $45"}})
          port (assoc (port-of world [{:type "propose" :intent "continue" :dsl "press 2 \"the blue button\""}])
                      :observe! #(assoc (obs-of @world) :controls snap))
          res (sloop/drive! port {:task "t" :goal "g" :prefs {:approval :smart :speed :fastest :max-steps 4}})
          [pay] (asked @world :cua.payment)]
      (is (= :done (:status res)))
      (is (some? pay) "OCR on a DSL button still raises a payment")
      (is (= "$45" (get-in pay [:payload :amount])))
      (is (str/starts-with? (get-in pay [:payload :action-label]) "Pay now $45")))))

(deftest warm-batch-and-second-opinion-hide-private-windows
  (let [photographed (atom 0)
        vault {:id "w1" :window 1 :label "hunter2 - KeePassXC" :class "vault"
               :x 0 :y 0 :w 800 :h 600 :focused true :hash "0000000000000001"}
        obs {:output [1600 1000] :cursor [10 10] :hash "0000000000000001"
             :elements [vault]}
        tiers {:cache (atom []) :secrets [] :d1 {:key "k" :endpoint "http://127.0.0.1:9/never" :model "m"}
               :photograph (fn [_ _] (swap! photographed inc) (.getBytes "png"))}]
    (is (= 0 (perceive/warm-batch! tiers ["alpha" "beta"] obs)))
    (is (= 0 @photographed) "warm-batch! takes no picture while a private window shows"))
  (let [opinions (atom [])
        vault {:id "w2" :window 2 :label "hunter2 - KeePassXC" :class "vault" :x 800 :y 0 :w 800 :h 600}
        shop {:id "w1" :window 1 :label "Shop" :class "browser" :x 0 :y 0 :w 800 :h 600 :focused true}
        world (new-world {})
        port (assoc (port-of world [])
                    :observe! #(let [h (format "%016x" (long (:frame @world)))]
                                 {:output [1600 1000] :cursor [10 10] :hash h :seat (:seat @world)
                                  :elements (mapv (fn [w] (assoc w :hash h)) [shop vault])})
                    :pause! (constantly nil)
                    :second-opinion (fn [ctx] (swap! opinions conj ctx) :ordinary))]
    (is (= :done (:status (broker/control! port "t" [{:do :type :keys (keys/text "hi") :label "type \"hi\""}]))))
    (is (= [["[hidden]"]] (map :nearby @opinions)) "second-opinion never sees a private window's title")))

(deftest a-slow-denial-past-the-deadline-does-not-reopen
  (let [world (new-world {:places {"pay" {:x 100 :y 100 :w 80 :h 30}}
                          :reads {{:x 100 :y 100} "Pay now $20"}})
        base (port-of world [(click "pay" "pay")])
        port (assoc base
                    :approve! (fn [rule payload]
                                (let [ok (= rule :cua.live_control)]
                                  (when-not ok (swap! world update :t + 200000))
                                  (swap! world update :approvals conj {:rule rule :payload payload :ok ok})
                                  (if ok {:ok true :token "t"} {:ok false :reason "biogate: DENIED"}))))
        res (sloop/drive! port {:task "t" :goal "g" :prefs {:approval :smart :speed :fastest :max-steps 4}})]
    (is (= :refused (:status res)))
    (is (= :approval-required (:refusal res)))
    (is (= "biogate: DENIED" (:reason res)))
    (is (= 1 (count (asked @world :cua.live_control))) "denying a payment does not ask for a fresh session")
    (is (empty? (clicks @world)))))

(deftest pause-and-cancel-during-preview-and-in-guide
  ;; 1. Pausing during preview dwell stops the step before it lands
  (let [world (new-world {})
        res (sloop/drive!
             (assoc (port-of world [(click "Shop")])
                    :sleep! (fn [ms]
                              (swap! world #(-> % (update :t + ms) (assoc :pause true))))
                    :wait-resume! (fn [why]
                                    (swap! world #(-> % (update :waits conj {:why why :landed (count (:landed %))})
                                                      (assoc :pause false)))
                                    {:op :abort :reason :user-abort}))
             {:task "t" :goal "g" :prefs {:approval :smart :speed :default :max-steps 4}})]
    (is (= :aborted (:status res)))
    (is (= [{:why :pause-requested :landed 0}] (:waits @world)))
    (is (empty? (:landed @world))))
  ;; 2. Guide honors :wait-answer! on :ask and :paused?/:wait-resume!
  (let [state (atom {:calls 0 :paused true :resumed 0 :answered 0})
        obs {:output [1600 1000] :cursor [10 10] :hash "0000000000000001"
             :elements [{:id "w1" :window 1 :label "Shop" :class "browser" :x 0 :y 0 :w 800 :h 600 :focused true :hash "0000000000000001"}]}
        port {:observe! (constantly obs)
              :locate (fn [_ o] {:tier :local :rects [(first (:elements o))]})
              :annotate! (constantly {:ok true})
              :clear! (constantly {:ok true})
              :now-ms (constantly 0)
              :paused? #(:paused @state)
              :wait-resume! (fn [why]
                              (swap! state #(-> % (assoc :paused false) (update :resumed inc)))
                              {:op :resume :note (name why)})
              :wait-answer! (fn [_]
                              (swap! state update :answered inc)
                              {:text "the second one"})
              :plan! (fn [_]
                       (let [n (:calls (swap! state update :calls inc))]
                         {:ok true
                          :text (json/generate-string
                                 (if (= 1 n)
                                   {:type "ask" :question "Which sheet?"}
                                   {:type "done" :answer "Done" :evidence {:kind "read-only"}}))}))}
        res (sloop/guide! port {:goal "g" :prefs {:max-steps 4}})]
    (is (= :done (:status res)))
    (is (= 1 (:resumed @state)))
    (is (= 1 (:answered @state))))
  ;; 3. session/run! with an unbindable socket path passes empty hooks instead of blocking promises
  (let [got (atom nil)]
    (is (= {:status :done}
           (session/run! "/nonexistent-spejare-dir/session.sock" {:goal "g"}
                         (fn [_ hooks] (reset! got hooks) {:status :done}))))
    (is (= {} @got))))

(deftest read-at-reads-around-a-pointed-cursor
  (let [obs {:output [1600 1000]}]
    (is (= {:x 408 :y 372 :w 184 :h 56}
           (perceive/read-region obs {:x 0 :y 0 :w 1600 :h 1000 :at [500 400]}))
        "a pointed window rect crops around :at")
    (is (nil? (perceive/read-region obs {:x 0 :y 0 :w 1600 :h 1000}))
        "a bare window rect without :at is too large to OCR")
    (is (= {:x 88 :y 88 :w 104 :h 54}
           (perceive/read-region obs {:x 100 :y 100 :w 80 :h 30})))))
