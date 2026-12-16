(ns rexmux.proto)

(def to-engine #{:hello :context :commands/invoke :eval :ping})
(def to-client #{:ready :commands/changed :reply :effects :render :agents :log :pong})

(defn op-ok? [direction op]
  (contains? (if (= direction :to-engine) to-engine to-client) op))

