;; Deterministic stereo f32 test signals for beatdropd parity renders.
;; snabb desktop/build/beatdrop/signals.bb OUT-DIR
;; Writes interleaved little-endian float32 stereo at 48 kHz, 2 s each:
;; impulse, sweep, noise, bass (kick-like transients) and hot (+6 dBFS
;; clipped square bursts with NaN and Inf samples, to exercise NFP).
(ns beatdrop.signals
  (:require [babashka.fs :as fs]))

(def rate 48000)
(def frames (* 2 rate))

(defn- write-f32! [path f]
  (let [bb (doto (java.nio.ByteBuffer/allocate (* frames 8))
             (.order java.nio.ByteOrder/LITTLE_ENDIAN))]
    (dotimes [i frames]
      (let [[l r] (f i)]
        (.putFloat bb (float l))
        (.putFloat bb (float r))))
    (with-open [o (java.io.FileOutputStream. (str path))]
      (.write o (.array bb)))))

(defn- lcg
  "A 32-bit LCG so the noise is identical on every run and machine."
  [seed]
  (let [s (atom (long seed))]
    (fn []
      (swap! s #(bit-and (+ (* % 1664525) 1013904223) 0xffffffff))
      (- (/ (double @s) 2147483648.0) 1.0))))

(defn- impulse [i] (if (= i 1000) [0.5 0.25] [0.0 0.0]))

(defn- sweep [i]
  (let [t (/ (double i) rate) f0 20.0 f1 20000.0 d 2.0
        k (Math/log (/ f1 f0))
        ph (* 2 Math/PI f0 d (/ (- (Math/exp (* k (/ t d))) 1.0) k))
        s (* 0.5 (Math/sin ph))]
    [s (* 0.8 s)]))

(def ^:private noise-l (lcg 1))
(def ^:private noise-r (lcg 2))
(defn- noise [_] [(* 0.3 (noise-l)) (* 0.3 (noise-r))])

(defn- bass [i]
  (let [t (/ (double (mod i 12000)) rate)
        env (Math/exp (* -18.0 t))
        s (* 0.9 env (Math/sin (* 2 Math/PI (+ 45.0 (* 60.0 env)) t)))]
    [s s]))

(defn- hot [i]
  (cond (= i 5000) [##NaN 0.0]
        (= i 5001) [##Inf ##-Inf]
        (< (mod i 9600) 4800) (let [s (if (< (mod i 96) 48) 2.0 -2.0)] [s (- s)])
        :else [0.0 0.0]))

(def signals {"impulse" impulse "sweep" sweep "noise" noise "bass" bass "hot" hot})

(defn -main [& [out]]
  (when-not out
    (binding [*out* *err*] (println "usage: signals.bb OUT-DIR"))
    (System/exit 2))
  (fs/create-dirs out)
  (doseq [[n f] (sort signals)]
    (write-f32! (fs/path out (str n ".f32")) f)
    (println (str (fs/path out (str n ".f32"))))))

(when (= *file* (System/getProperty "babashka.file"))
  (apply -main *command-line-args*))
