(ns picker-frames-scenario
  (:require [babashka.fs :as fs]
            [segel.core :as core]
            [segel.default :as defaults]
            [segel.main :as vm]))

(def out-dir (System/getenv "PICKER_OUT"))
(def frames-ms (or (some-> (System/getenv "FRAMES_MS") parse-long) 300))
(def boxes [{:x 200 :y 150 :w 500 :h 400}])
(fs/create-dirs out-dir)

(alter-var-root #'defaults/spawn! (constantly (fn [& _] nil)))

(defn pump! [ms]
  (let [deadline (+ (System/currentTimeMillis) ms)]
    (loop []
      (doseq [ev (core/step! 2)] (vm/handle-event! ev))
      (when (< (System/currentTimeMillis) deadline) (recur)))))

(defn shot! [what]
  (let [path (str out-dir "/" what ".ppm")]
    (core/screenshot! path)
    (core/render-now!)
    (pump! 10)
    path))

(pump! 200)
(core/inject-pointer! 400.0 300.0)
(pump! 100)
(def before (shot! "before"))

;; 1. Drag selection (quiet-hover before input, cutout during drag, overlay gone after)
(def drag-result (atom ::pending))
(vm/open-region-picker! {:boxes boxes :on-pick #(reset! drag-result %)})
(def t0 (System/currentTimeMillis))
(def frames
  (loop [i 0 acc []]
    (if (< (- (System/currentTimeMillis) t0) frames-ms)
      (recur (inc i) (conj acc [(shot! (format "f%03d" i)) (- (System/currentTimeMillis) t0)]))
      acc)))
(core/inject-pointer! 100.0 100.0)
(pump! 30)
(core/inject-button! 272 true)
(pump! 30)
(doseq [i (range 1 11)]
  (core/inject-pointer! (+ 100.0 (* i 20.0)) (+ 100.0 (* i 11.0)))
  (pump! 20))
(def drag (shot! "drag"))
(core/inject-button! 272 false)
(pump! 50)
(def after-drag (shot! "after-drag"))

;; Capture the dragged region as PNG via native segel.core/capture!
(def captured-png (str out-dir "/captured.png"))
(def capture-res (when (map? @drag-result)
                   (core/capture! captured-png {:region @drag-result})))

;; 2. Click selection without drag takes the predefined box under the cursor
(def click-result (atom ::pending))
(vm/open-region-picker! {:boxes boxes :on-pick #(reset! click-result %)})
(pump! 50)
(core/inject-pointer! 401.0 301.0)
(pump! 30)
(core/inject-button! 272 true)
(pump! 30)
(core/inject-button! 272 false)
(pump! 50)
(def after-click (shot! "after-click"))

;; 3. Escape cancels the picker
(def escape-result (atom ::pending))
(vm/open-region-picker! {:boxes boxes :on-pick #(reset! escape-result %)})
(pump! 50)
(core/inject-key! 0 1 true)
(pump! 30)
(core/inject-key! 0 1 false)
(pump! 50)
(def after-escape (shot! "after-escape"))

(spit (str out-dir "/facts.edn")
      (pr-str {:before before :frames frames :drag drag :output (core/output-size)
               :drag-result @drag-result
               :capture-res capture-res
               :captured-png captured-png
               :click-result @click-result
               :escape-result @escape-result
               :after {:drag after-drag :click after-click :escape after-escape}}))
