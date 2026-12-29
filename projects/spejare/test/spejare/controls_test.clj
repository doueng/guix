(ns spejare.controls-test
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [spejare.broker :as broker]
            [spejare.controls :as controls]
            [spejare.props :as props]))

(def ^:private gen-label
  (gen/elements ["Save" "Cancel" "Email" "Search" "Submit" "Delete" "Notes" "Country" "Accept" "Back"]))

(def ^:private gen-row
  (gen/elements ["Alice" "Bob" "Carol" "Invoice 42"]))

(def ^:private gen-rect
  (gen/let [x (gen/choose 0 1200)
            y (gen/choose 0 800)
            w (gen/choose 20 240)
            h (gen/choose 16 80)]
    {:x x :y y :w w :h h}))

(def ^:private gen-ascii-text
  (gen/fmap #(apply str %)
            (gen/vector (gen/elements (vec "abcdefghijklmnopqrstuvwxyz0123456789 _-.,@")) 1 24)))

(def ^:private gen-token-chars
  (gen/fmap #(apply str %)
            (gen/vector (gen/elements (vec "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789._~+-")) 8 24)))

(deftest format-controls-never-leaks-secrets
  (props/check "format-controls redaction" 120 #{:password-role :secret-name :bearer-value :plain}
    (prop/for-all [secret-val (gen/fmap #(str "SecRet_" %) gen-token-chars)
                   kind (gen/elements [:password-role :secret-name :bearer-value :plain])
                   row (gen/one-of [(gen/return nil) gen-row])]
      (let [ctrl (case kind
                   :password-role {:id 1 :role :password :name "Login" :value secret-val :row row}
                   :secret-name {:id 1 :role :text :name "API Token" :value secret-val :row row}
                   :bearer-value {:id 1 :role :text :name "Header" :value (str "Bearer " secret-val) :row row}
                   :plain {:id 1 :role :text :name "Display Name" :value "Ada Lovelace" :row row})
            rendered (controls/format-controls [ctrl])]
        (props/reached! kind)
        (if (= :plain kind)
          (and (str/includes? rendered "Ada Lovelace")
               (or (nil? row) (str/includes? rendered (str "in \"" row "\""))))
          (and (not (str/includes? rendered secret-val))
               (str/includes? rendered "[redacted]")))))))

(deftest dsl-strict-index-name-and-row-verification
  (props/check "dsl resolution" 150 #{:press :fill :enter :check-change :check-noop :wrong-id :wrong-name :ambiguous :wrong-row}
    (prop/for-all [r1 gen-rect
                   r2 gen-rect
                   r3 gen-rect
                   val gen-ascii-text
                   case-kind (gen/elements [:press :fill :enter :check-change :check-noop
                                            :wrong-id :wrong-name :ambiguous :wrong-row])]
      (let [snap [{:id 1 :role :button :name "Save" :rect r1}
                  {:id 2 :role :text :name "Email" :value "" :rect r2}
                  {:id 3 :role :checkbox :name "Subscribe" :checked true :rect r3}
                  {:id 4 :role :button :name "Delete" :row "Alice" :rect r1}
                  {:id 5 :role :button :name "Delete" :row "Bob" :rect r2}]
            cx1 (+ (:x r1) (quot (:w r1) 2))
            cy1 (+ (:y r1) (quot (:h r1) 2))
            script (case case-kind
                     :press "press 1 \"Save\""
                     :fill (str "fill 2 \"Email\" = \"" val "\"")
                     :enter (str "enter 2 \"Email\" = \"" val "\"")
                     :check-change "check 3 \"Subscribe\" off"
                     :check-noop "check 3 \"Subscribe\" on"
                     :wrong-id "press 99 \"Save\""
                     :wrong-name "press 1 \"Delete\""
                     :ambiguous "press 4 \"Delete\""
                     :wrong-row "press 4 \"Delete\" in \"Bob\"")
            res (controls/compile-dsl script snap)]
        (props/reached! case-kind)
        (case case-kind
          :press (and (:ok res)
                      (= 1 (count (:steps res)))
                      (= (str cx1 "," cy1) (:target (first (:steps res))))
                      (= :pointer-click (:kind (first (:steps res)))))
          :fill (and (:ok res) (= 4 (count (:steps res))) (= :type (:do (last (:steps res)))))
          :enter (and (:ok res) (= 5 (count (:steps res))) (= :form-submit (:kind (last (:steps res)))))
          :check-change (and (:ok res) (= 1 (count (:steps res))))
          :check-noop (and (:ok res) (empty? (:steps res)) (:noop (first (:meta res))))
          :wrong-id (and (not (:ok res)) (= :unknown-control-index (:error res)))
          :wrong-name (and (not (:ok res)) (= :control-name-mismatch (:error res)))
          :ambiguous (and (not (:ok res)) (= :ambiguous-control (:error res)))
          :wrong-row (and (not (:ok res)) (= :control-row-mismatch (:error res))))))))

(defn- fake-broker-port
  "Minimal deterministic port for broker/control! to exercise spejare-gate approval rules."
  [approvals-log allow-rules]
  (let [obs {:output [1600 1000]
             :hash "0123456789abcdef"
             :seat {:active true :preempted false}
             :elements [{:id "w1" :window 0 :label "Checkout" :class "chrome"
                         :x 0 :y 0 :w 1600 :h 1000 :focused true :hash "0123456789abcdef"}]}]
    {:observe! (constantly obs)
     :locate (fn [target _]
               (let [[_ x y] (re-matches #"(\d+),(\d+)" (str target))]
                 {:tier :literal :rects (if x [{:x (parse-long x) :y (parse-long y) :w 1 :h 1}] [])}))
     :arm! (constantly {:ok true})
     :disarm! (constantly {:ok true})
     :act! (constantly :ok)
     :approve! (fn [rule payload]
                 (swap! approvals-log conj {:rule rule :payload payload})
                 (if (contains? allow-rules rule)
                   {:ok true :token (apply str (repeat 384 "a"))}
                   {:ok false :reason (str "denied " (name rule))}))
     :now-ms (constantly 1000)
     :pause! (constantly nil)
     :audit! (constantly nil)}))

(deftest password-and-buy-enforce-biogate-commitment-boundaries
  (let [snap [{:id 1 :role :password :name "Account Password" :rect {:x 100 :y 100 :w 200 :h 32}}
              {:id 2 :role :button :name "Place Order" :rect {:x 400 :y 500 :w 160 :h 40}}]
        secret "S3cr3t!Pass99"]
    ;; 1. password refuses without secret-resolver
    (let [missing (controls/compile-dsl "password 1 \"Account Password\"" snap)]
      (is (false? (:ok missing)))
      (is (= :secret-unavailable (:error missing))))

    ;; 2. password requires :cua.credential biogate approval and never puts raw secret in labels/payloads
    (let [compiled (controls/compile-dsl "password 1 \"Account Password\"" snap
                                         {:secret-resolver (constantly secret)})
          denied-log (atom [])
          denied-res (broker/control! (fake-broker-port denied-log #{:cua.live_control}) "t-cred-deny" (:steps compiled))
          ok-log (atom [])
          ok-res (broker/control! (fake-broker-port ok-log #{:cua.live_control :cua.credential}) "t-cred-ok" (:steps compiled))]
      (is (:ok compiled))
      (is (not-any? #(str/includes? (pr-str (:label %)) secret) (:steps compiled)))
      (is (= :refused (:status denied-res)))
      (is (= :approval-required (:refusal denied-res)))
      (is (some #(= :cua.credential (:rule %)) @denied-log))
      (is (not (str/includes? (pr-str @denied-log) secret)))
      (is (= :done (:status ok-res)))
      (is (some #(= :cua.credential (:rule %)) @ok-log))
      (is (not (str/includes? (pr-str @ok-log) secret))))

    ;; 3. buy requires :cua.payment biogate approval carrying item label and parsed amount
    (let [compiled (controls/compile-dsl "buy 2 \"Place Order\" = \"2x Mechanical Keyboard $149.99\"" snap)
          denied-log (atom [])
          denied-res (broker/control! (fake-broker-port denied-log #{:cua.live_control}) "t-pay-deny" (:steps compiled))
          ok-log (atom [])
          ok-res (broker/control! (fake-broker-port ok-log #{:cua.live_control :cua.payment}) "t-pay-ok" (:steps compiled))
          pay-req (some #(when (= :cua.payment (:rule %)) (:payload %)) @ok-log)]
      (is (:ok compiled))
      (is (= :refused (:status denied-res)))
      (is (= :approval-required (:refusal denied-res)))
      (is (= :done (:status ok-res)))
      (is (= "$149.99" (:amount pay-req)))
      (is (str/includes? (:action-label pay-req) "2x Mechanical Keyboard")))))
