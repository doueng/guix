(ns tern.pair.owner)

(defn step
  [held owner rows]
  (cond (nil? rows) (when (and (some? held) (= owner held)) :stop)
        (nil? held) :start
        (= owner held) :resize))
