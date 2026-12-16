(ns rexmux.props)

(defn trials [n] (* n (or (some-> (System/getenv "PROPS_SCALE") parse-long) 1)))
