#!/usr/bin/env snabb
(require '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.edn :as edn])

(def repo (str (fs/parent (fs/parent (fs/parent (fs/parent (fs/real-path *file*)))))))

(def ^:private scenario
  (str (fs/path repo "desktop" "build" "varv-popup" "picker_frames_scenario.clj")))

(defn- segel-bin []
  (or (System/getenv "VARV_SEGEL")
      (let [b (str (fs/path repo "bazel-bin" "projects" "segel" "segel_soft"))]
        (when (fs/executable? b) b))
      (some-> (fs/which "segel") str)
      (let [v "/run/current-system/profile/bin/segel"] (when (fs/executable? v) v))))

(defn read-ppm
  [path]
  (let [bs (fs/read-all-bytes path)
        [tokens end] (loop [i 0 toks [] cur (StringBuilder.)]
                       (let [ch (char (bit-and 0xff (aget bs i)))]
                         (if (Character/isWhitespace ch)
                           (let [toks (if (pos? (.length cur)) (conj toks (str cur)) toks)]
                             (if (= 4 (count toks)) [toks (inc i)] (recur (inc i) toks (StringBuilder.))))
                           (recur (inc i) toks (.append cur ch)))))]
    {:w (parse-long (tokens 1)) :h (parse-long (tokens 2)) :px bs :off end}))

(defn- png-header-dims [path]
  (when (fs/exists? path)
    (let [bs (fs/read-all-bytes path)]
      (when (and (>= (alength bs) 24)
                 (= (mapv #(bit-and 0xff (aget bs %)) (range 8))
                    [0x89 0x50 0x4e 0x47 0x0d 0x0a 0x1a 0x0a]))
        (let [u32 (fn [off]
                    (bit-or (bit-shift-left (bit-and 0xff (aget bs off)) 24)
                            (bit-shift-left (bit-and 0xff (aget bs (+ off 1))) 16)
                            (bit-shift-left (bit-and 0xff (aget bs (+ off 2))) 8)
                            (bit-and 0xff (aget bs (+ off 3)))))]
          [(u32 16) (u32 20)])))))

(def ^:private cursor-at [400 300])

(defn- cursor-patch? [w [cx cy] x y]
  (let [k (/ w 1600.0)]
    (and (<= (* k (- cx 8)) x (* k (+ cx 48))) (<= (* k (- cy 8)) y (* k (+ cy 48))))))

(defn samples
  ([img] (samples img nil))
  ([{:keys [w h px off]} extra-cur]
   (vec (for [y (range 4 h 16) x (range 4 w 16)
              :when (and (not (cursor-patch? w cursor-at x y))
                         (or (nil? extra-cur) (not (cursor-patch? w extra-cur x y))))]
          (let [i (+ off (* 3 (+ x (* y w))))]
            (mapv #(bit-and 0xff (aget px (+ i %))) [0 1 2]))))))

(defn- lum [[r g b]] (/ (+ r g b) 3.0))
(defn- same? [a b] (every? #(<= (abs %) 3) (map - a b)))

(defn judge
  [before s]
  (let [up? (some (complement true?) (map same? before s))]
    (cond-> #{}
      (some (fn [[b f]] (> (lum f) (+ 6 (lum b)))) (map vector before s)) (conj :brightened)
      (and up? (not-every? #(same? (first s) %) s)) (conj :box))))

(defn- run-picker! [keep?]
  (let [dir (str (fs/create-temp-dir {:prefix "picker-frames-"}))
        home (str (fs/create-dirs (fs/path dir "home")))
        out (str dir "/frames")
        r (p/shell {:out :string :err :string :continue true
                    :extra-env {"HOME" home "WAYLAND_DISPLAY" "" "SEGEL_SOCKET" "" "RODER_SOCKET" (str dir "/roder.sock")
                                "PICKER_OUT" out}}
                   "timeout" "90" (segel-bin) "--headless-eval" (str "(load-file " (pr-str scenario) ")"))
        facts-file (str out "/facts.edn")
        fails (atom [])
        gate! (fn [ok? what] (println (if ok? "ok  " "FAIL") what) (when-not ok? (swap! fails conj what)))]
    (if-not (fs/exists? facts-file)
      (do (println "FAIL the scenario did not run" (:out r) (:err r)) (swap! fails conj :ran))
      (let [{:keys [before frames drag output drag-result capture-res captured-png click-result escape-result after]}
            (edn/read-string (slurp facts-file))
            b (samples (read-ppm before))
            judged (for [[path ms] frames] {:path path :ms ms :up (not= b (samples (read-ppm path))) :wrong (judge b (samples (read-ppm path)))})
            up (filter :up judged)
            bad (remove (comp empty? :wrong) judged)
            [_ _ scale] output
            [ew eh] [(Math/round (* (double scale) 200)) (Math/round (* (double scale) 110))]]
        (println "output" (pr-str output) "frames" (count judged) "overlay from" (some-> (first up) :ms) "ms")
        (doseq [{:keys [ms path wrong]} (take 5 bad)] (println "   " ms "ms" (fs/file-name path) wrong))
        (gate! (seq up) "the native picker's overlay is drawn within the frames recorded")
        (gate! (not-any? #(:brightened (:wrong %)) judged) "no frame brightens the screen: the overlay dims it")
        (gate! (not-any? #(:box (:wrong %)) judged) "no box before input: the overlay is one flat colour until a drag")
        (let [b-drag (samples (read-ppm before) [300 210])
              d (samples (read-ppm drag) [300 210])]
          (gate! (and (not-every? #(same? (first d) %) d) (not (:brightened (judge b-drag d)))) "a drag draws its box, on a dimmed screen"))
        (gate! (= {:x 100 :y 100 :w 200 :h 110} drag-result)
               (str "native picker returns the region dragged (got " (pr-str drag-result) ")"))
        (gate! (and (map? capture-res) (= [ew eh] (png-header-dims captured-png)))
               (str "segel.core/capture! writes a valid PNG of the dragged region (got " (pr-str capture-res) ", png " (pr-str (png-header-dims captured-png)) ")"))
        (gate! (= {:x 200 :y 150 :w 500 :h 400} click-result)
               (str "a click without drag takes the predefined box under it (got " (pr-str click-result) ")"))
        (gate! (nil? escape-result)
               (str "Escape cancels the picker (got " (pr-str escape-result) ")"))
        (let [mean #(/ (reduce + (map lum %)) (count %))
              m0 (mean b)]
          (doseq [[k path] (sort after)]
            (let [m (mean (samples (read-ppm path)))]
              (gate! (< (abs (- m m0)) 2.0)
                     (format "the overlay is gone after the %s picker exits (mean %.1f, before %.1f)" (name k) m m0)))))))
    (if (or keep? (seq @fails))
      (println "frames kept in" dir)
      (fs/delete-tree dir))
    (empty? @fails)))

(if-not (segel-bin)
  (println "SKIPPED: no segel (set VARV_SEGEL)")
  (System/exit (if (run-picker! (some #{"--keep"} *command-line-args*)) 0 1)))
