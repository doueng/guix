(ns picker-frames-scenario
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [segel.core :as core]
            [segel.default :as defaults]
            [segel.main :as vm]))

(def out-dir (System/getenv "PICKER_OUT"))
(def argv (edn/read-string (System/getenv "PICKER_ARGV")))
(def boxes (or (System/getenv "PICKER_BOXES") ""))
(def frames-ms (or (some-> (System/getenv "FRAMES_MS") parse-long) 600))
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
(def proc (p/process argv {:in boxes :out :string :err :string
                           :extra-env {"WAYLAND_DISPLAY" (core/socket-name)}}))
(def t0 (System/currentTimeMillis))
(def frames
  (loop [i 0 acc []]
    (if (< (- (System/currentTimeMillis) t0) frames-ms)
      (recur (inc i) (conj acc [(shot! (format "f%03d" i)) (- (System/currentTimeMillis) t0)]))
      acc)))
(core/inject-pointer! 100.0 100.0)
(pump! 50)
(core/inject-button! 272 true)
(pump! 40)
(doseq [i (range 1 11)]
  (core/inject-pointer! (+ 100.0 (* i 20.0)) (+ 100.0 (* i 11.0)))
  (pump! 30))
(def drag (shot! "drag"))
(core/inject-button! 272 false)
(let [deadline (+ (System/currentTimeMillis) 5000)]
  (while (and (p/alive? proc) (< (System/currentTimeMillis) deadline)) (pump! 50)))
(when (p/alive? proc) (p/destroy proc))
(def r (deref proc 2000 nil))
(def after-drag (shot! "after-drag"))
;; The second picker in one session is a new client in the dead one's
;; slot, its wl_surface the same id: it must get wl_pointer.enter before
;; any motion (slurp dereferences the entered output on motion).
(def click
  (let [proc (p/process argv {:in boxes :out :string :err :string
                              :extra-env {"WAYLAND_DISPLAY" (core/socket-name)}})]
    (pump! 400)
    (core/inject-pointer! 401.0 301.0)
    (pump! 50)
    (core/inject-button! 272 true)
    (pump! 40)
    (core/inject-button! 272 false)
    (let [deadline (+ (System/currentTimeMillis) 5000)]
      (while (and (p/alive? proc) (< (System/currentTimeMillis) deadline)) (pump! 50)))
    (when (p/alive? proc) (p/destroy proc))
    (deref proc 2000 nil)))
(def after-click (shot! "after-click"))
;; Escape cancels a third: slurp exits non-zero and takes its overlay along.
(def escape
  (let [proc (p/process argv {:in boxes :out :string :err :string
                              :extra-env {"WAYLAND_DISPLAY" (core/socket-name)}})]
    (pump! 400)
    (core/inject-key! 0 1 true)
    (pump! 40)
    (core/inject-key! 0 1 false)
    (let [deadline (+ (System/currentTimeMillis) 5000)]
      (while (and (p/alive? proc) (< (System/currentTimeMillis) deadline)) (pump! 50)))
    (when (p/alive? proc) (p/destroy proc))
    (deref proc 2000 nil)))
(pump! 200)
(def after-escape (shot! "after-escape"))
(spit (str out-dir "/facts.edn")
      (pr-str {:before before :frames frames :drag drag :output (core/output-size)
               :exit (:exit r) :out (:out r) :err (:err r)
               :click {:exit (:exit click) :out (:out click) :err (:err click)}
               :escape {:exit (:exit escape) :out (:out escape)}
               :after {:drag after-drag :click after-click :escape after-escape}}))
