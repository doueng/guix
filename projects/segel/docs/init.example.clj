(ns user.config
  (:require [segel.core :as core]
            [segel.keys :as keys]
            [segel.main :as vm]))

(core/set-visuals! {:blur true
                    :radius 11.0
                    :glass true
                    :glass-layers true})

(core/set-touchpad! {:tap true
                     :tap-button-map :lrm
                     :tap-drag true
                     :drag-lock :off
                     :dwt true})

(swap! vm/keyreg keys/register-bind "SUPER+SHIFT+P"
       {:label "Show segel performance toast"
        :on-press (fn []
                    (let [p (vm/perf)]
                      (vm/notify! "segel perf"
                                  (format "p50=%dus p99=%dus direct=%d blur=%d/%d"
                                          (:p50-us p) (:p99-us p)
                                          (:direct-scanout p)
                                          (:blur-run p) (:blur-skipped p)))))})
