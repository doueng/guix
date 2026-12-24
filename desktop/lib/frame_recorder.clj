(ns frame-recorder
  "Find flicker in a transition of the desktop. Load it inside `segel
  --headless-eval`: there segel draws only when asked, so drawing after every
  step sees each state a person could, however short.

  A transition that does not flicker goes from one settled screen to the next.
  Any other screen on the way (a bare cursor, an empty grid, a black window) is
  a stray; `strays` returns those. It needs no knowledge of what the flicker
  looks like. For a transition that animates on purpose, turn the animation off
  or judge the frames with a predicate of your own."
  (:require [segel.core :as core]
            [segel.main :as vm]))

(defn step! []
  (doseq [ev (core/step! 1)] (vm/handle-event! ev)))

(defn- now-ms [] (/ (System/nanoTime) 1e6))

(def ^:private seen (atom nil))

(defn- draw!
  "The screen's hash, drawn now, and saved at PATH if it changed since the last
  call. Reading the pixels back takes 20 ms, long enough to miss a frame, so
  only a frame that repainted something is read."
  [path]
  (core/render-now!)
  (let [px (:repaint-px (core/perf))]
    (when (not= px (:px @seen))
      (core/screenshot! (or path "/dev/null"))
      (core/render-now!)
      (reset! seen {:px (:repaint-px (core/perf)) :hash (core/last-pixel-hash)}))
    (:hash @seen)))

(defn settled!
  "Steps until the screen has stayed the same for QUIET-MS, for at most MS.
  Its hash, or nil when it never settled."
  [quiet-ms ms]
  (let [end (+ (now-ms) ms)]
    (loop [h (draw! nil) since (now-ms)]
      (step!)
      (let [h' (draw! nil) t (now-ms)]
        (cond (not= h h') (when (< t end) (recur h' t))
              (>= (- t since) quiet-ms) h
              (< t end) (recur h since))))))

(defn record!
  "Runs ACT!, then steps until DONE? holds and the screen has settled, for at
  most MS. Every screen that differed from the one before it, in order, from the
  one before ACT!: [{:hash :at-ms :lasted-ms :path}]. Each is saved in DIR as a
  PPM."
  [{:keys [act! done? dir ms quiet-ms] :or {ms 10000 quiet-ms 300}}]
  (let [path #(str dir "/" (format "%03d" %) ".ppm")
        _ (reset! seen nil)
        before {:hash (draw! (path 0)) :at-ms 0.0 :path (path 0)}
        t0 (now-ms)]
    (act!)
    (loop [frames [before] since t0 done false]
      (step!)
      (let [n (count frames)
            t (now-ms)
            h (draw! (path n))
            done (or done (boolean (done?)))]
        (cond (> (- t t0) ms) (throw (ex-info "the transition never finished" {:frames frames}))
              (not= h (:hash (peek frames))) (recur (conj frames {:hash h :at-ms (- t t0) :path (path n)}) t done)
              (and done (> (- t since) quiet-ms))
              (mapv (fn [a b] (assoc a :lasted-ms (when b (- (:at-ms b) (:at-ms a)))))
                    frames (concat (rest frames) [nil]))
              :else (recur frames since done))))))

(defn strays
  "The FRAMES of `record!` between the first screen and the last. The first
  screen back again counts: it went away and came back."
  [frames]
  (vec (butlast (rest frames))))
