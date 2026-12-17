(ns rexmux.proto)

(def to-engine #{:hello :context :commands/invoke :eval :ping})
(def to-client #{:ready :commands/changed :reply :effects :render :agents :log :pong})

(defn op-ok? [direction op]
  (case direction
    :to-engine (contains? to-engine op)
    :to-client (contains? to-client op)
    false))

