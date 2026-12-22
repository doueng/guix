(ns varv.voice-property-test
  "voice/resolve-target and voice/interpret over generated utterances, threads and
  Inbox selections. Voice never approves: no utterance yields a pick on an
  :action or :review ask, nor any effect when it says approve, and a pick
  always names an option the ask has."
  (:require [varv.props :as props]
            [varv.super.voice :as voice]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]))

(def ^:private phrases
  ["approve" "approved" "i approve" "I approve it" "Approve, send" "option one" "option two" "Option 3"
   "pick 1" "pick four" "option 12" "option 99999999999999999999" "the recommended one" "recommended"
   "Yes, for a week" "No" "send" "and send" ", send." "don't approve until CI passes" "look at the logs"
   "" "tee one" "T1" "T2" "T9"])

(def ^:private gen-text
  (gen/frequency
   [[4 (gen/fmap #(str/join " " %) (gen/vector (gen/elements phrases) 1 3))]
    [4 (gen/let [prefix (gen/elements ["T1 " "T2 " "tee one " ""])
                 body (gen/elements ["option one" "option two" "option one and send" "send" "send"
                                     "approve" "option 99999999999999999999" "option 12"])]
         (str prefix body))]
    [1 gen/string]]))

(defn- gen-ask
  "An ask numbered I: its id is a1, a2 ..., unique in a thread as varv makes them."
  [i]
  (gen/let [kind (gen/elements [:question :question :action :review])
            n (gen/choose 0 3)
            rec (gen/choose 0 3)
            state (gen/elements [:open :open :answered])]
    (let [options (vec (take n [{:id "y" :label "Yes, for a week"} {:id "n" :label "No"} {:id "m" :label "Maybe"}]))]
      {:id (str "a" i) :seq i :kind kind :state state :options options
       :recommended (:id (get options rec))})))

(def ^:private gen-asks
  (gen/bind (gen/choose 0 3) (fn [n] (apply gen/tuple (map gen-ask (range 1 (inc n)))))))

(def ^:private gen-draft
  (gen/frequency [[1 (gen/return nil)]
                  [2 (gen/return {:picks {"a1" "y"}})]
                  [3 (gen/return {:picks {} :answers {"a1" "yes"}})]
                  [1 (gen/return {:picks {"a2" "n"} :answers {"a1" "proceed"}})]
                  [1 (gen/return {:picks {} :note "note"})]]))

(def ^:private gen-draft-command
  "The :text and :view of a pick or a send said to a thread with one open ask
  that has options, which independent draws of the two rarely give."
  (gen/let [words (gen/elements ["send" "send" "option one" "option one and send" "option 12"])
            ask (gen-ask 1)
            draft gen-draft]
    {:text (str "T1 " words)
     :view {:asks [(assoc ask :state :open :options [{:id "y" :label "Yes, for a week"} {:id "n" :label "No"}])]
            :draft draft}}))

(def ^:private gen-case
  (gen/let [now (gen/large-integer* {:min 100000 :max 2000000000000})
            at-offset (gen/elements [0 -30000 -60000 -60001 -120000 1 nil])
            {:keys [text view]} (gen/frequency
                                 [[4 (gen/hash-map :text gen-text
                                                   :view (gen/one-of [(gen/return nil)
                                                                      (gen/hash-map :asks (gen/fmap vec gen-asks)
                                                                                    :draft gen-draft)]))]
                                  [1 gen-draft-command]])
            sel-thread (gen/elements ["T1" "T2" nil])
            sel-ask (gen/elements ["a1" "a2" nil])
            mode (gen/elements [:router :selected])]
    {:text text :now now :view view :mode mode
     :selected {:thread sel-thread :ask sel-ask :at (when at-offset (+ now at-offset))}}))

(defn- expected-send-refusal? [view]
  (let [{:keys [draft asks]} view]
    (or (nil? draft)
        (boolean (some #(and (#{:action :review} (:kind %))
                             (or (contains? (:picks draft) (:id %))
                                 (contains? (:answers draft) (:id %))))
                       asks)))))

(defn- problems [{:keys [text now view selected mode]}]
  (let [tgt (voice/resolve-target text {:selected selected :now now :target mode})
        age (when (:at selected) (- now (:at selected)))
        cursor-fresh? (and (= :selected mode) (some? (:thread selected)) (<= 0 (- now (or (:at selected) 0)) 60000))
        view (when (:thread tgt) view)
        out (voice/interpret tgt view selected)
        asks (into {} (map (juxt :id identity) (:asks view)))
        picks (filter #(= :pick (first %)) (:do out))
        sends (filter #(= :send (first %)) (:do out))
        refusal (when (seq sends) (voice/send-refusal view))
        ;; Independent check for cursor expiration
        expected-thread (or (:handle tgt) (when cursor-fresh? (:thread selected)))]
    (props/reached! :cursor-expired (and (= :selected mode) (not (:handle tgt)) (:thread selected) (some? age) (> age 60000)))
    (props/reached! :cursor-at-boundary (and (= :selected mode) (not (:handle tgt)) (:thread selected) (= age 60000)))
    (props/reached! :cursor-future (and (= :selected mode) (not (:handle tgt)) (:thread selected) (some? age) (neg? age)))
    (props/reached! :picked-question (and (seq picks) (empty? sends)))
    (props/reached! :pick-and-send (and (seq picks) (seq sends)))
    (props/reached! :send-only (and (empty? picks) (seq sends)))
    (props/reached! :refused-approve-word (and (:refuse out) (str/includes? (:refuse out) "Voice cannot approve;")))
    (props/reached! :refused-action-or-review (and (:refuse out) (str/includes? (:refuse out) "action or review")))
    (props/reached! :refused-bad-option (and (:refuse out) (= "No such option" (:refuse out))))
    (props/reached! :refused-overflow-option (and (:refuse out) (str/includes? text "99999999999999999999")))
    (props/reached! :send-refusal-answers (and (seq sends) (some? refusal) (empty? (:picks (:draft view))) (seq (:answers (:draft view)))))
    (props/reached! :say-to-router (and (nil? (:thread tgt)) (= [[:say (:text tgt)]] (:do out))))
    (cond-> []
      (not= expected-thread (:thread tgt)) (conj [:wrong-target-thread expected-thread tgt])
      (and (:refuse out) (:do out)) (conj [:refused-and-acted out])
      (and (:thread tgt) (re-matches #"(?:i )?approved?(?: .*)?" (:words tgt)) (seq (:do out)))
      (conj [:approve-said-and-acted tgt out])
      (some (fn [[_ _ _ a]] (#{:action :review} (:kind (asks a)))) picks) (conj [:picked-an-action-or-review-ask out])
      (some (fn [[_ _ n a]] (not (<= 1 n (count (:options (asks a)))))) picks) (conj [:picked-no-such-option out])
      (some (fn [[_ t]] (not= t (:thread tgt))) picks) (conj [:picked-on-another-thread out])
      ;; Exact positive oracle on :pick and :send results
      (and (seq picks) (not= (:thread tgt) (get-in out [:result :thread]))) (conj [:pick-result-thread-mismatch out])
      (and (seq picks) (not (:draft (:result out)))) (conj [:pick-result-missing-draft out])
      (and (seq sends) (not (:sent (:result out)))) (conj [:send-result-missing-sent out])
      (and (seq sends) (not= (boolean refusal) (expected-send-refusal? view)))
      (conj [:send-refusal-disagrees refusal view])
      ;; Huge option numbers on a thread must never fall through to :say
      (and (:thread tgt) (re-matches #"(?:option|pick) 9{19,}(?:\s*(?:and )?send)?" (:words tgt)) (nil? (:refuse out)))
      (conj [:overflow-option-not-refused tgt out])
      (and (not (:thread tgt)) (not= [[:say (:text tgt)]] (:do out))) (conj [:no-thread-not-to-router tgt out])
      (and (= :router mode) (not (:handle tgt)) (:thread tgt)) (conj [:the-cursor-redirected-words tgt]))))

(deftest property-voice-never-approves
  (props/check "voice interpret" 800
               (prop/for-all [c gen-case] (empty? (problems c)))
               :explain problems
               :reach #{:cursor-expired :cursor-at-boundary :cursor-future :picked-question :pick-and-send
                        :send-only :refused-approve-word :refused-action-or-review :refused-bad-option
                        :refused-overflow-option :send-refusal-answers :say-to-router}))

(deftest a-draft-with-an-action-or-review-pick-needs-the-keyboard
  (is (= "Action asks require keyboard confirmation"
         (voice/send-refusal {:draft {:picks {"a1" "y"}} :asks [{:id "a1" :kind :action}]})))
  (is (= "Action asks require keyboard confirmation"
         (voice/send-refusal {:draft {:picks {} :answers {"a1" "yes"}} :asks [{:id "a1" :kind :action}]}))
      "an answer on an action ask also needs keyboard confirmation")
  (is (= "Review asks require keyboard confirmation"
         (voice/send-refusal {:draft {:picks {"a1" "y"}} :asks [{:id "a1" :kind :review}]}))
      "voice may not send a review pick a keyboard drafted: sending it would approve")
  (is (= "Review asks require keyboard confirmation"
         (voice/send-refusal {:draft {:picks {} :answers {"a1" "lgtm"}} :asks [{:id "a1" :kind :review}]}))
      "voice may not send a review answer either")
  (is (nil? (voice/send-refusal {:draft {:picks {"a2" "y"}} :asks [{:id "a1" :kind :review} {:id "a2" :kind :question}]}))
      "an open review ask the draft does not pick is no reason")
  (is (= "No draft to send" (voice/send-refusal {:draft nil :asks []})))
  (is (nil? (voice/send-refusal {:draft {:picks {"a1" "y"}} :asks [{:id "a1" :kind :question}]}))))
