(ns rexmux.proto
  "The message ops exchanged in-process between brygga and rexmux.engine.")

(def to-engine #{:hello :context :commands/invoke :eval :ping})
(def to-client #{:ready :commands/changed :reply :effects :render :agents :log :pong})

(defn op-ok?
  "True when OP may travel in DIRECTION (:to-engine or :to-client)."
  [direction op]
  (contains? (if (= direction :to-engine) to-engine to-client) op))

