;; The HUD over a headless segel: runs inside `segel --headless-eval`
;; (test/hud.sh drives it). A dictation's pill must be on screen at the
;; bottom centre while eko listens (accent bars), show the transcribing
;; dots after the stop, and be gone with the session. Writes
;; $EKO_HUD_OUT/facts.edn.
(ns hud-e2e
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [segel.core :as core]
            [segel.default :as defaults]
            [segel.main :as vm]))

(def out-dir (System/getenv "EKO_HUD_OUT"))
(def eko (System/getenv "EKO_BIN"))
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
    (pump! 150)
    path))

(defn read-ppm [path]
  (let [bs (fs/read-all-bytes path)
        [tokens end] (loop [i 0 toks [] cur (StringBuilder.)]
                       (let [ch (char (bit-and 0xff (aget bs i)))]
                         (if (Character/isWhitespace ch)
                           (let [toks (if (pos? (.length cur)) (conj toks (str cur)) toks)]
                             (if (= 4 (count toks)) [toks (inc i)] (recur (inc i) toks (StringBuilder.))))
                           (recur (inc i) toks (.append cur ch)))))
        [_ w h _] tokens]
    {:w (parse-long w) :h (parse-long h) :px bs :off end}))

(defn rgb [{:keys [w px off]} x y]
  (let [i (+ off (* 3 (+ x (* y w))))]
    (mapv #(bit-and 0xff (aget px (+ i %))) [0 1 2])))

(defn count-in-band
  "Pixels in the bottom-centre band (where the pill sits) that PRED takes."
  [img pred]
  (let [{:keys [w h]} img]
    (count (for [y (range (- h (quot h 10)) h 2) x (range (- (quot w 2) 150) (+ (quot w 2) 150) 2)
                 :when (pred (rgb img x y))]
             1))))

;; Catppuccin accent #cba6f7 and current #89b4fa, within a margin.
(defn near [[r g b] [r0 g0 b0]] (every? #(< (abs %) 24) [(- r r0) (- g g0) (- b b0)]))
(def accent? #(near % [0xcb 0xa6 0xf7]))
(def current? #(near % [0x89 0xb4 0xfa]))

(defn run [& args]
  (p/process (into [eko "dictation"] args)
             {:out :string :err :string
              :extra-env {"WAYLAND_DISPLAY" (core/socket-name)}}))

(pump! 200)
(def before (read-ppm (shot! "before")))
(def start (run "start"))
(pump! 1500)
(def listening (read-ppm (shot! "listening")))
;; The fake recorder stays open: the stop's tail and the transcription
;; take a few hundred ms, the dots show meanwhile.
(def stop (run "stop" "--print"))
(pump! 60)
(def transcribing (read-ppm (shot! "transcribing")))
(let [deadline (+ (System/currentTimeMillis) 10000)]
  (while (and (p/alive? stop) (< (System/currentTimeMillis) deadline)) (pump! 50)))
(pump! 300)
(def after (read-ppm (shot! "after")))
(def r (deref stop 2000 nil))

(spit (str out-dir "/facts.edn")
      (pr-str {:accent-before (count-in-band before accent?)
               :accent-listening (count-in-band listening accent?)
               :current-transcribing (count-in-band transcribing current?)
               :accent-after (count-in-band after accent?)
               :current-after (count-in-band after current?)
               :stop-exit (:exit r) :stop-out (:out r) :stop-err (:err r)
               :output (core/output-size)}))
