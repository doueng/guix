(ns picker-frames-scenario
  "Runs inside `segel --headless-eval` for desktop/build/varv-popup/picker-frames-e2e.bb: Cmd+Shift+I's
  region picker (T375) over headless segel. The pointer rests inside a window's
  box, as it does when the person presses the key; the picker starts with
  PICKER_ARGV (varv-popup --print-picker) and that box on stdin, and every
  frame of its first FRAMES_MS is saved before any input. Then a drag, saved
  mid-way, then a click on the window. Writes PICKER_OUT/facts.edn and the frames as PPM."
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
;; Where the pointer is when the key is pressed: inside the window's box.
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
;; A drag: the box it draws is the one the picker should show.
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
;; Again, and a click without a drag: it takes the window under the pointer.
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
(spit (str out-dir "/facts.edn")
      (pr-str {:before before :frames frames :drag drag :output (core/output-size)
               :exit (:exit r) :out (:out r) :err (:err r)
               :click {:exit (:exit click) :out (:out click) :err (:err click)}}))
