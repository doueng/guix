(ns varv.picker-frames-e2e
  "Cmd+Shift+I's region picker, frame by frame (T375). Pressing the key used to
  wash the screen white and outline the window under the pointer before any
  click or drag. This runs the picker varv-popup runs (--print-picker) over
  headless segel at the laptop's 2560x1600 and scale 1.6, with a window's box on
  stdin and the pointer inside it, and judges every frame from the keypress on:

  - no frame brightens the screen: the picker dims it, never washes it white;
  - until input, the overlay is one flat colour: no box;
  - a drag draws a box, and slurp prints the region dragged;
  - a click without a drag takes the window under the pointer.

    bb test:picker-frames [--keep]

  segel: VARV_SEGEL, else segel on PATH, else the system's. Frames are kept,
  as PPM, when a step fails or with --keep."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [varv.hermetic :as hermetic]))

(def ^:private scenario
  (str (fs/path (fs/parent (fs/absolutize *file*)) "picker_frames_scenario.clj")))

(defn- segel-bin []
  (or (System/getenv "VARV_SEGEL")
      (some-> (fs/which "segel") str)
      (let [v "/run/current-system/profile/bin/segel"] (when (fs/executable? v) v))))

(defn- picker-argv []
  (let [{:keys [exit out err]} (p/shell {:out :string :err :string :continue true}
                                        "bb" (str (fs/path hermetic/guix-dir "desktop" "bin" "varv-popup")) "--print-picker")]
    (when-not (zero? exit) (throw (ex-info (str "varv-popup --print-picker: " err) {})))
    (edn/read-string out)))

(defn read-ppm
  "{:w :h :px :off} of a binary PPM (P6, maxval 255)."
  [path]
  (let [bs (fs/read-all-bytes path)
        [tokens end] (loop [i 0 toks [] cur (StringBuilder.)]
                       (let [ch (char (bit-and 0xff (aget bs i)))]
                         (if (Character/isWhitespace ch)
                           (let [toks (if (pos? (.length cur)) (conj toks (str cur)) toks)]
                             (if (= 4 (count toks)) [toks (inc i)] (recur (inc i) toks (StringBuilder.))))
                           (recur (inc i) toks (.append cur ch)))))]
    {:w (parse-long (tokens 1)) :h (parse-long (tokens 2)) :px bs :off end}))

(defn samples
  "Pixels [r g b] on a grid every 16 pixels, row by row."
  [{:keys [w h px off]}]
  (vec (for [y (range 4 h 16) x (range 4 w 16)]
         (let [i (+ off (* 3 (+ x (* y w))))]
           (mapv #(bit-and 0xff (aget px (+ i %))) [0 1 2])))))

(defn- lum [[r g b]] (/ (+ r g b) 3.0))
(defn- same? [a b] (every? #(<= (abs %) 3) (map - a b)))

(defn judge
  "What is wrong with frame S (samples) next to BEFORE: :brightened when the
  picker lifts the screen toward white, :box when the overlay is up but not
  one flat colour. Empty when it is right."
  [before s]
  (let [up? (some (complement true?) (map same? before s))]
    (cond-> #{}
      (some (fn [[b f]] (> (lum f) (+ 6 (lum b)))) (map vector before s)) (conj :brightened)
      (and up? (not-every? #(same? (first s) %) s)) (conj :box))))

(defn- run! [keep?]
  (let [dir (str (fs/create-temp-dir {:prefix "picker-frames-"}))
        home (str (fs/create-dirs (fs/path dir "home")))
        out (str dir "/frames")
        argv (picker-argv)
        r (p/shell {:out :string :err :string :continue true
                    :extra-env {"HOME" home "WAYLAND_DISPLAY" "" "SEGEL_SOCKET" ""
                                "HYPRLAND_INSTANCE_SIGNATURE" "" "RODER_SOCKET" (str dir "/roder.sock")
                                "PICKER_OUT" out "PICKER_ARGV" (pr-str argv)
                                "PICKER_BOXES" "200,150 500x400"}}
                   "timeout" "90" (segel-bin) "--headless-eval" (str "(load-file " (pr-str scenario) ")"))
        facts-file (str out "/facts.edn")
        fails (atom [])
        gate! (fn [ok? what] (println (if ok? "ok  " "FAIL") what) (when-not ok? (swap! fails conj what)))]
    (println "picker:" (pr-str argv))
    (if-not (fs/exists? facts-file)
      (do (println "FAIL the scenario did not run" (:out r) (:err r)) (swap! fails conj :ran))
      (let [{:keys [before frames drag exit out err output click]} (edn/read-string (slurp facts-file))
            b (samples (read-ppm before))
            judged (for [[path ms] frames] {:path path :ms ms :up (not= b (samples (read-ppm path))) :wrong (judge b (samples (read-ppm path)))})
            up (filter :up judged)
            bad (remove (comp empty? :wrong) judged)]
        (println "output" (pr-str output) "frames" (count judged) "overlay from" (some-> (first up) :ms) "ms")
        (doseq [{:keys [ms path wrong]} (take 5 bad)] (println "   " ms "ms" (fs/file-name path) wrong))
        (gate! (seq up) "the picker's overlay is drawn within the frames recorded")
        (gate! (not-any? #(:brightened (:wrong %)) judged) "no frame brightens the screen: the overlay dims it")
        (gate! (not-any? #(:box (:wrong %)) judged) "no box before input: the overlay is one flat colour until a drag")
        (let [d (samples (read-ppm drag))]
          (gate! (and (not-every? #(same? (first d) %) d) (not (:brightened (judge b d)))) "a drag draws its box, on a dimmed screen"))
        (gate! (and (= 0 exit) (re-matches #"100,100 20[01]x11[01]\s*" (str out)))
               (str "slurp prints the region dragged (got " (pr-str (str/trim (str out))) " exit " exit " " (str/trim (str err)) ")"))
        (gate! (and (= 0 (:exit click)) (= "200,150 500x400" (str/trim (str (:out click)))))
               (str "a click takes the window under it (got " (pr-str (str/trim (str (:out click)))) " exit " (:exit click) ")"))))
    (if (or keep? (seq @fails))
      (println "frames kept in" dir)
      (fs/delete-tree dir))
    (empty? @fails)))

(defn -main [& args]
  (if-not (segel-bin)
    (println "SKIPPED: no segel (set VARV_SEGEL)")
    (System/exit (if (run! (some #{"--keep"} args)) 0 1))))
