(ns rexmux.proto
  "The messages between brygga (the client) and its command engine
  (rexmux.sidecar), passed in-process. Every message has :op and :seq.
  Each direction numbers its messages 1, 2, 3, ... The receiver delivers a
  message only when its :seq is the next one expected, drops a repeat, and
  reports a gap, so nothing is lost or delivered twice without notice. A
  request has an :id, and gets exactly one :reply with that :id.")

(def to-engine #{:hello :context :commands/invoke :effect/result :panel/event :eval :ping})
(def to-client #{:ready :commands/changed :reply :effects :render :agents :log :pong})

;; Sender: {:next n}. Receiver: {:expect n}.

(def sender {:next 1})
(def receiver {:expect 1})

(defn stamp
  "[sender' msg-with-seq]."
  [s msg]
  [(update s :next inc) (assoc msg :seq (:next s))])

(defn accept
  "[receiver' verdict] for MSG: :deliver when :seq is the one expected,
  :duplicate when it is older, or {:gap [first-missing last-missing]} when
  messages were skipped. A gap still delivers MSG and moves on, so one lost
  message does not stall the link; the gap is reported, never hidden."
  [r {:keys [seq]}]
  (let [e (:expect r)]
    (cond (not (integer? seq)) [r :invalid]
          (= seq e) [(assoc r :expect (inc seq)) :deliver]
          (< seq e) [r :duplicate]
          :else [(assoc r :expect (inc seq)) {:gap [e (dec seq)]}])))

;; Pending requests: {id :pending}. A reply to an unknown id is an error.

(defn await-reply [pending id] (assoc pending id :pending))

(defn settle
  "[pending' verdict]: :ok for the first reply to a pending ID, :unexpected
  otherwise (a second reply, or one nobody asked for)."
  [pending id]
  (if (contains? pending id) [(dissoc pending id) :ok] [pending :unexpected]))

(defn op-ok?
  "True when OP may travel in DIRECTION (:to-engine or :to-client)."
  [direction op]
  (contains? (if (= direction :to-engine) to-engine to-client) op))

