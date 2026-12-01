#!/usr/bin/env bb
;; The differential test: the same key sequences through kanata's simulator with
;; desktop/kanata.kbd and through `keyway sim` with remap.edn, which must emit the
;; same events in the same order. The sequences are kanata-test.bb's recorded
;; cases and random ones from a fixed seed. Random sequences leave out three
;; orders where keyway differs from kanata by design:
;;   - a key released while a tap-hold decides: kanata holds the release back
;;     until the tap-hold resolves (up to 200 ms); keyway sends it at once
;;   - two Cmd or Alt chords held at once: kanata releases their shared Ctrl
;;     when the first ends; keyway counts presses and keeps it down
;;   - a tap-hold tapped while another decides: kanata makes it a hold
;;   - another event within a Cmd+Backspace macro's 40 ms: kanata starts a macro
;;     a tick or two late, so the event lands on the other side of a step
;; It also reports how much later kanata emits each event than keyway.
;; Usage: bb desktop/build/keyway/diff.bb KEYWAY KANATA_SIM [N]
(require '[babashka.fs :as fs] '[babashka.process :as p] '[clojure.edn :as edn] '[clojure.string :as str])

(def root (str (fs/parent (fs/parent (fs/parent (fs/parent (fs/absolutize *file*)))))))
(def kbd (str root "/desktop/kanata.kbd"))
(def remap (str root "/desktop/configs/keybindings/remap.edn"))
(def keyway (first *command-line-args*))
(def kanata-sim (second *command-line-args*))
(def n (or (some-> (nth *command-line-args* 2 nil) parse-long) 300))
(when-not (and keyway kanata-sim)
  (binding [*out* *err*] (println "usage: diff.bb KEYWAY KANATA_SIM [N]"))
  (System/exit 2))

(defn timed
  "[[ms event] ...] from a simulator's output lines."
  [out]
  (loop [[l & ls] (str/split-lines out) t 0 acc []]
    (cond (nil? l) acc
          (str/starts-with? l "t:") (recur ls (+ t (parse-long (subs l 2 (- (count l) 2)))) acc)
          (str/starts-with? l "out:") (recur ls t (conj acc [t (subs l 4)]))
          :else (recur ls t acc))))

(defn run [cmd file]
  (let [{:keys [exit out err]} @(p/process (conj cmd file) {:out :string :err :string})]
    (when-not (zero? exit) (throw (ex-info (str (first cmd) " failed: " err) {})))
    (timed out)))

(def kanata-cmd [kanata-sim "-c" kbd "-s"])
(def keyway-cmd [keyway "sim" "-c" remap])

(def recorded
  (let [src (slurp (str root "/desktop/build/keybindings/kanata-test.bb"))]
    (for [[label input] (edn/read-string (str "[" (second (re-find #"(?s)\(def cases\s*\[(.*?)\]\)\n" src)) "]"))]
      [label (str (str/join " t:10 " (str/split input #" ")) " t:600")])))

;; The Cmd chords Hyprland binds as Super (T259): each must reach it as Super
;; held around the key, from both remappers, in every app layer. Cmd+Space is
;; the launcher, Cmd+Return, E, D and G the terminal's tabs, Cmd+B and Y Rex.
(def cmd-chords
  (for [layer ["base" "terminal" "intellij"]
        [meta gui] [["lmet" "LGui"] ["rmet" "RGui"]]
        [k out] [["spc" "Space"] ["e" "E"] ["ret" "Enter"] ["d" "D"] ["g" "G"] ["b" "B"] ["y" "Y"]]]
    {:label (str "Cmd chord " layer " " meta "+" k)
     :events (str "ls:" layer " t:10 d:" meta " t:10 d:" k " t:10 u:" k " t:10 u:" meta " t:600")
     :expect [(str "↓" gui) (str "↓" out) (str "↑" out) (str "↑" gui)]}))

(def alphabet ["caps" "lsft" "rsft" "lalt" "ralt" "lmet" "rmet" "c" "v" "x" "z" "a" "w" "t" "bspc"
               "3" "4" "h" "l" "f" "left" "spc" "sleep" "e" "ret" "d" "g"])
(def modkeys #{"caps" "lsft" "rsft" "lalt" "ralt" "lmet" "rmet"})
(def tap-holds #{"caps" "lsft" "rsft"})
(def gaps [1 3 10 10 10 40 150 199 200 201 250])

(defn pick [^java.util.Random rng v] (nth v (.nextInt rng (count v))))

(defn sequence-of
  "LEN random events in kanata-sim's format, leaving out the orders above."
  [rng len]
  (loop [i 0 down [] acc [] pending nil]
    (if (= i len)
      (let [down (if pending (cons (first pending) (remove #{(first pending)} down)) down)]
        (str/join " " (concat acc (mapcat (fn [k] [(str "u:" k) "t:10"]) down) ["t:600"])))
      (let [r (.nextInt rng 100)
            g (pick rng gaps)
            age (fn [[k t :as p]] (when (and p (<= (+ t g) 200)) [k (+ t g)]))
            chord-held (some #{"lmet" "rmet" "lalt" "ralt"} down)]
        (cond
          (< r 5) (recur (inc i) down (conj acc (str "ls:" (pick rng ["base" "terminal" "intellij"]))) pending)
          (and (seq down) (< r 45))
          (let [k (pick rng down)]
            (if (and pending (not= k (first pending)))
              (recur i down acc pending)
              (recur (inc i) (vec (remove #{k} down)) (conj acc (str "u:" k) (str "t:" g))
                     (when-not (= k (first pending)) (age pending)))))
          :else
          (let [k (pick rng alphabet)]
            (if (or (some #{k} down)
                    (and chord-held (not (modkeys k)) (seq (remove modkeys down)))
                    (and pending (tap-holds k)))
              (recur i down acc pending)
              (recur (inc i) (conj down k) (conj acc (str "d:" k) (str "t:" (if (= k "bspc") (max g 50) g)))
                     (when (tap-holds k) (age [k 0]))))))))))

(def rng (java.util.Random. 259))
(def cases (concat recorded (map (juxt :label :events) cmd-chords)
                    (for [i (range n)] [(str "random " i) (sequence-of rng 14)])))
(def file (str (fs/create-temp-file {:suffix ".sim"})))

(def results
  (doall
   (for [[label events] cases]
     (do (spit file events)
         (let [k (run kanata-cmd file) w (run keyway-cmd file)]
           {:label label :events events :same (= (map second k) (map second w))
            :kanata k :keyway w})))))
(fs/delete-if-exists file)

(def expected (into {} (map (juxt :label :expect)) cmd-chords))
(def failed (concat (remove :same results)
                    ;; Agreeing is not enough for these: both must send Super.
                    (for [{:keys [label keyway] :as r} results
                          :let [want (expected label)]
                          :when (and want (not= want (mapv second keyway)))]
                      (assoc r :label (str label ", wanted " (str/join " " want))))))
(doseq [{:keys [label events kanata keyway]} (take 5 failed)]
  (println "DIFFERS:" label "\n  input " events
           "\n  kanata" (str/join " " (map second kanata))
           "\n  keyway" (str/join " " (map second keyway))))

(let [lags (for [{:keys [same kanata keyway]} results :when same
                 [[tk] [tw]] (map vector kanata keyway)] (- tk tw))
      lags (sort lags)
      at #(nth lags (min (dec (count lags)) (int (* % (count lags)))))]
  (println (format "%d sequences (%d recorded, %d Cmd chords), %d events: %d differ"
                   (count results) (count recorded) (count cmd-chords) (count lags) (count failed)))
  (println (format "kanata emits later than keyway by: median %d ms, p90 %d ms, p99 %d ms, max %d ms; %.0f%% of events later"
                   (at 0.5) (at 0.9) (at 0.99) (last lags)
                   (* 100.0 (/ (count (filter pos? lags)) (max 1 (count lags))))))
  (when (some neg? lags)
    (println (format "keyway emits later on %d events, by at most %d ms" (count (filter neg? lags)) (- (first lags))))))

(System/exit (if (seq failed) 1 0))
