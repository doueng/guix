#!/usr/bin/env snabb
(require '[babashka.classpath :as classpath]
         '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.string :as str])

(def root (str (fs/normalize (fs/path (fs/parent (fs/real-path *file*)) "../../.."))))
(classpath/add-classpath (str root "/desktop/lib"))
(require '[nested-segel :as nested] '[test-env :as te])

(def dir (str (fs/real-path (fs/create-temp-dir {:prefix "imgview-e2e-"}))))
(def shots (or (first *command-line-args*) (str dir "/shots")))
(def pics (str dir "/pics"))
(def failures (atom 0))
(defn check [what ok? detail]
  (println (if ok? "ok  " "FAIL") what (if ok? "" (pr-str detail)))
  (when-not ok? (swap! failures inc)))

;; Quadrants of red, green / blue, yellow; :clear and :lossy are see-through where green and blue would be.
(def small [304 208])
(def big [3000 2000])
(def half (mapv #(/ % 2) big))
(def files
  [["1.png" :png small "iVBORw0KGgoAAAANSUhEUgAAATAAAADQCAIAAAAPqqqSAAAClUlEQVR4nO3VoQ3CUABFUSBVaBSiuqq6gzMJQ3QOZBf4yb8k50zwzM27n6/1xv/bP8/ZExjgMXsAcBEkhAgSQgQJIYKEEEFCiCAhRJAQIkgIESSECBJCBAkhgoQQQUKIICFEkBAiSAgRJIQIEkIECSGChBBBQoggIUSQECJICBEkhAgSQgQJIYKEEEFCiCAhRJAQIkgIESSECBJCBAkhgoQQQUKIICFEkBAiSAgRJIQIEkIECSGChBBBQoggIUSQECJICBEkhAgSQgQJIYKEEEFCiCAhRJAQIkgIESSECBJCBAkhgoQQQUKIICFEkBAiSAgRJIQIEkIECSGChBBBQoggIUSQECJICBEkhAgSQgQJIYKEEEFCiCAhRJAQIkgIESSECBJCBAkhgoQQQUKIICFEkBAiSAgRJIQIEkIECSGChBBBQoggIUSQECJICBEkhAgSQgQJIYKEEEFCiCAhZDm27+wNDHBu79kTGMBDQoggIUSQECJICBEkhAgSQgQJIYKEEEFCiCAhRJAQIkgIESSECBJCBAkhgoQQQUKIICFEkBAiSAgRJIQIEkIECSGChBBBQoggIUSQECJICBEkhAgSQgQJIYKEEEFCiCAhRJAQIkgIESSECBJCBAkhgoQQQUKIICFEkBAiSAgRJIQIEkIECSGChBBBQoggIUSQECJICBEkhAgSQgQJIYKEEEFCiCAhRJAQIkgIESSECBJCBAkhgoQQQUKIICFEkBAiSAgRJIQIEkIECSGChBBBQoggIUSQECJICBEkhAgSQgQJIYKEEEFCiCAhRJAQIkgIESSECBJCBAkhgoQQQUKIICFEkBAiSAgRJIQIEkIECSGChBBBQoggIUSQECJICBEkhAgSQgQJIT/kVgYAFDcPSgAAAABJRU5ErkJggg=="]
   ["2.JPG" :jpg small "/9j/4AAQSkZJRgABAQAAAQABAAD/2wBDAAIBAQEBAQIBAQECAgICAgQDAgICAgUEBAMEBgUGBgYFBgYGBwkIBgcJBwYGCAsICQoKCgoKBggLDAsKDAkKCgr/2wBDAQICAgICAgUDAwUKBwYHCgoKCgoKCgoKCgoKCgoKCgoKCgoKCgoKCgoKCgoKCgoKCgoKCgoKCgoKCgoKCgoKCgr/wAARCADQATADAREAAhEBAxEB/8QAFgABAQEAAAAAAAAAAAAAAAAAAAgK/8QAFBABAAAAAAAAAAAAAAAAAAAAAP/EABgBAQEBAQEAAAAAAAAAAAAAAAAKBwgJ/8QAFBEBAAAAAAAAAAAAAAAAAAAAAP/aAAwDAQACEQMRAD8Ak9g72gAAAAAAAAAAAAAAAAAAVgy9JWAAAAAAAAAAAAAAAAAAk9qCtQAAAAAAAAAAAAAAAAABWDL0lYAAAAAAAAAAAAAAAAACT2oK1AAAAAAAAAAAAAAAAAAFYMvSVgAAAAAAAAAAAAAAAAAJPagrUAAAAAAAAAAAAAAAAAAVgy9JWAAAAAAAAAAAAAAAAAAk9qCtQAAAAAAAAAAAAAAAAABWDL0lYAAAAAAAAAAAAAAAAACT2oK1AAAAAAAAAAAAAAAAAAFYMvSVgAAAAAAAAAAAAAAAAAJPagrUAAAAAAAAAAAAAAAAAAVgy9JWAAAAAAAAAAAAAAAAAAk9qCtQAAAAAAAAAAAAAAAAABWDL0lYAAAAAAAAAAAAAAAAACT2oK1AAAAAAAAAAAAAAAAAAFYMvSVgAAAAAAAAAAAAAAAAAJPagrUAAAAAAAAAAAAAAAAAAVgy9JWAAAAAAAAAAAAAAAAAAk9qCtQAAAAAAAAAAAAAAAAABWDL0lYAAAAAAAAAAAAAAAAACT2oK1AAAAAAAAAAAAAAAAAAFYMvSVgAAAAAAAAAAAAAAAAAJPagrUAAAAAAAAAAAAAAAAAAVgy9JWAAAAAAAAAAAAAAAAAAh9SI68AAAAAAAAAAAAAAAAAAaREV7tgAAAAAAAAAAAAAAAAABm7WoOJwAAAAAAAAAAAAAAAAAGkRFe7YAAAAAAAAAAAAAAAAAAZu1qDicAAAAAAAAAAAAAAAAABpERXu2AAAAAAAAAAAAAAAAAAGbtag4nAAAAAAAAAAAAAAAAAAaREV7tgAAAAAAAAAAAAAAAAABm7WoOJwAAAAAAAAAAAAAAAAAGkRFe7YAAAAAAAAAAAAAAAAAAZu1qDicAAAAAAAAAAAAAAAAABpERXu2AAAAAAAAAAAAAAAAAAGbtag4nAAAAAAAAAAAAAAAAAAaREV7tgAAAAAAAAAAAAAAAAABm7WoOJwAAAAAAAAAAAAAAAAAGkRFe7YAAAAAAAAAAAAAAAAAAZu1qDicAAAAAAAAAAAAAAAAABpERXu2AAAAAAAAAAAAAAAAAAGbtag4nAAAAAAAAAAAAAAAAAAaREV7tgAAAAAAAAAAAAAAAAABm7WoOJwAAAAAAAAAAAAAAAAAGkRFe7YAAAAAAAAAAAAAAAAAAZu1qDicAAAAAAAAAAAAAAAAABpERXu2AAAAAAAAAAAAAAAAAAGbtag4nAAAAAAAAAAAAAAAAAAaREV7tgAAAAAAAAAAAAAAAAAB//Z"]
   ["3-big.webp" :webp big "UklGRiwCAABXRUJQVlA4TB8CAAAvt8vzAR8gECBmJEoTJkdIQHRj/B9lgSQkSDrZ/3ucNf/xUhIZiUjbpvMv+/w4IiZAFX2Nwvxvpm2bkRzJkRyFfI7o/wQABeLvP4qI2Oqvev7jP//9999///3333//+c9///3333///ffff//9999///3333///ffff//9999///3333///ffff//9999///3333///ffff//9999///3333///ffff//9999///3333///ffff//9999///3333///ffff//9999///3333///ffff//9999///3333///ffff//9999///3333///ffff//9999///3333///ffff//9999///3333///ffff//9999///3333///ffff//9999///3333///ffff//9999//+/+6qd6/uM///3333///ffff//9999///3333///ffff//9999///3333///ffff//9999///3333///ffff//9999///3333///ffff//9999///3333///ffff//9999///3333///ffff//9999///3333///ffff//9999///3333///ffff//9999///3333///ffff//9999///3333///ffff//9999///3333///ffff//9999///3333///ffff//9999///3333///ffff//9999///3333///ffff//999//uwEA"]
   ["4-lossy.webp" :lossy small "UklGRnQBAABXRUJQVlA4WAoAAAAQAAAALwEAzwAAQUxQSBoAAAABDzD/ERGCTNpm/k33jYNF9H8CkpNPGk0+aVZQOCA0AQAAkBUAnQEqMAHQAD4xGIpEIiGhEhQAIAMEs7dwuqh/QAPwA92IgPwA/YDcQABWo8sDIqWSLlkFDZIuQ8Qj1mYrYFkFCNfoPWBZBQ2SLU/WBmyRcsgobFMk1kFDZIuWQTSwhFyyBDfJJJJJJJJJJI+gSmRMbVarVarVarVas7HrMxG5GWQUNki5ZBNLCEXLIKGyRcrp+V2SLlkFDZIhYv6zMVsCyChpjDAWQUNki5ZAj8+ZitfIAAD+/zuwZxTkfbHhWvt6hvUN6jmAHP/j0f/9pqxqYoQPyeEWDAE3iCZ2xDGliEhtiGNLJV/q2r//9pwHUx/7fk8ci8L9vi3xb4t8W+LfFtwv//uIJ5VflmeuvfyPVbOCJHfURI76iJHfURGYHKQJwx7DQbohQt1DBTmRgh/CgAA="]
   ["5-clear.png" :clear small "iVBORw0KGgoAAAANSUhEUgAAATAAAADQCAYAAACAyD3FAAAC4UlEQVR4nO3WIQ7CQABEURZZjUJw/3MhUBXVmHIHkmbzN++dYNTPjM/jdd7gIs/9PWZvYF332QMA/iVgQJaAAVkCBmQJGJAlYECWgAFZAgZkCRiQJWBAloABWQIGZAkYkCVgQJaAAVkCBmQJGJAlYECWgAFZAgZkCRiQJWBAloABWQIGZAkYkCVgQJaAAVkCBmQJGJAlYECWgAFZAgZkCRiQJWBAloABWQIGZAkYkCVgQJaAAVkCBmQJGJAlYECWgAFZAgZkCRiQJWBAloABWQIGZAkYkCVgQJaAAVkCBmQJGJAlYECWgAFZAgZkCRiQJWBAloABWQIGZAkYkCVgQJaAAVkCBmQJGJAlYECWgAFZAgZkCRiQJWBAloABWQIGZAkYkCVgQJaAAVkCBmQJGJAlYECWgAFZAgZkCRiQJWBAloABWQIGZAkYkCVgQJaAAVkCBmQJGJAlYECWgAFZAgZkCRiQJWBAloABWQIGZAkYkCVgQJaAAVkCBmQJGJAlYECWgAFZY/YA1vY9tnP2BtblgQFZAgZkCRiQJWBAloABWQIGZAkYkCVgQJaAAVkCBmQJGJAlYECWgAFZAgZkCRiQJWBAloABWQIGZAkYkCVgQJaAAVkCBmQJGJAlYECWgAFZAgZkCRiQJWBAloABWQIGZAkYkCVgQJaAAVkCBmQJGJAlYECWgAFZAgZkCRiQJWBAloABWQIGZAkYkCVgQJaAAVkCBmQJGJAlYECWgAFZAgZkCRiQJWBAloABWQIGZAkYkCVgQJaAAVkCBmQJGJAlYECWgAFZAgZkCRiQJWBAloABWQIGZAkYkCVgQJaAAVkCBmQJGJAlYECWgAFZAgZkCRiQJWBAloABWQIGZAkYkCVgQJaAAVkCBmQJGJAlYECWgAFZAgZkCRiQJWBAloABWQIGZAkYkCVgQJaAAVkCBmQJGJAlYECWgAFZAgZkCRiQJWBAloABWQIGZAkYkPUDhGwIkuhPQPQAAAAASUVORK5CYII="]])
(defn write-pic! [name b64] (fs/write-bytes (str pics "/" name) (.decode (java.util.Base64/getDecoder) ^String b64)))
(fs/create-dirs pics)
(fs/create-dirs shots)
(doseq [[n _ _ b64] files] (write-pic! n b64))
(spit (str pics "/6-broken.webp") "RIFF    WEBPVP8 garbage")
(spit (str pics "/notes.txt") "not a picture")

(def v (nested/start! dir (str "imgview-" (.pid (java.lang.ProcessHandle/current)))))
(defn imgview [& args]
  (apply p/process {:extra-env (nested/env v) :out :string :err :string} (str root "/desktop/bin/imgview") args))
(defn run-imgview [& args] (select-keys @(apply imgview args) [:exit :out :err]))

(def codes {:esc 1 :one 2 :zero 11 :minus 12 :equal 13 :backspace 14 :q 16 :r 19 :p 25 :h 35 :j 36 :k 37 :l 38 :n 49 :space 57
            :up 103 :left 105 :right 106 :down 108})
(defn key! [& ks]
  (doseq [k ks]
    (nested/ctl v (list '#'segel.main/handle-event! {:kind :overlay-key :a (codes k) :b 1}))
    ;; Pictures decode in the background: wait for the one a key asked for.
    (loop [n 0]
      (when (and (< n 500) (nested/ctl v '(:loading (:viewer @segel.main/ui-state))))
        (Thread/sleep 20)
        (recur (inc n))))))
(defn plus! [] (nested/ctl v (list '#'segel.main/handle-event! {:kind :overlay-key :a (codes :equal) :b 3})))
(defn viewer [] (nested/ctl v '(some-> @segel.main/ui-state :viewer (select-keys [:index :percent :error :over-x :over-y]))))
(defn held? [] (nested/ctl v '(segel.core/viewer-held?)))
(defn words []
  (nested/ctl v '(let [s @segel.main/ui-state
                       [vw vh] (:output @segel.main/wm)]
                   (vec (keep :text (tree-seq map? :children (segel.ui/viewer-node (:viewer s) vw vh)))))))
(defn says? [& texts] (let [all (str/join "\n" (words))] (every? #(str/includes? all %) texts)))

(defn screen
  "What the nested segel shows, as {:w :h :px bytes of RGB}."
  []
  (let [bs (:out (p/shell {:extra-env {"WAYLAND_DISPLAY" (:wayland v)} :out :bytes} "grim" "-t" "ppm" "-"))
        [head w h] (re-find #"^P6\s+(\d+)\s+(\d+)\s+255\s" (String. ^bytes bs 0 (min 64 (alength ^bytes bs)) "ISO-8859-1"))]
    {:w (parse-long w) :h (parse-long h) :px bs :at (count head)}))

(def colours {:red [230 20 30] :green [20 200 40] :blue [30 60 240] :yellow [250 240 10]})

(defn areas
  "For each quadrant colour the screen shows, its pixels as {:n :x0 :x1 :y0 :y1}."
  []
  (let [{:keys [w h ^bytes px at]} (screen)
        row-text (fn [y] (String. px (int (+ at (* 3 w y))) (int (* 3 w)) "ISO-8859-1"))
        row (fn [y]
              (reduce
               (fn [m x]
                 (let [o (+ at (* 3 (+ x (* y w))))
                       r (bit-and 255 (aget px o)) g (bit-and 255 (aget px (+ o 1))) b (bit-and 255 (aget px (+ o 2)))
                       hit (some (fn [[k [cr cg cb]]] (when (and (< (abs (- r cr)) 8) (< (abs (- g cg)) 8) (< (abs (- b cb)) 8)) k)) colours)]
                   (if hit
                     (update m hit #(if % (assoc % :n (inc (:n %)) :x1 x) {:n 1 :x0 x :x1 x}))
                     m)))
               {} (range w)))
        grow (fn [y a b]
               (if a
                 {:n (+ (:n a) (:n b)) :x0 (min (:x0 a) (:x0 b)) :x1 (max (:x1 a) (:x1 b)) :y0 (:y0 a) :y1 y}
                 (assoc b :y0 y :y1 y)))]
    ;; Most rows equal the one above, and scanning all four million pixels here takes most of a minute.
    (loop [y 0, above nil, found nil, m {}]
      (if (= y h)
        m
        (let [text (row-text y)
              found (if (= text above) found (row y))]
          (recur (inc y) text found (reduce-kv (fn [m k b] (update m k #(grow y % b))) m found)))))))

(defn sized
  "Whether the quadrants AS together show a W by H picture."
  [as [w h]]
  (and (seq as)
       (<= (abs (- (inc (- (apply max (map :x1 (vals as))) (apply min (map :x0 (vals as))))) w)) 2)
       (<= (abs (- (inc (- (apply max (map :y1 (vals as))) (apply min (map :y0 (vals as))))) h)) 2)))
(defn box
  "The smallest box around the quadrants AS."
  [as]
  (when (seq as)
    (into {} (for [[k f] {:x0 min :x1 max :y0 min :y1 max}] [k (apply f (map k (vals as)))]))))
(defn drawn
  "The screen's quadrants once they satisfy OK?, else what it last showed under :never."
  [ok?]
  (let [last-seen (atom nil)]
    (or (te/eventually #(let [as (areas)] (reset! last-seen as) (when (ok? as) as)) 20000 100)
        {:never @last-seen})))
(defn shot! [n] (p/shell {:extra-env {"WAYLAND_DISPLAY" (:wayland v)}} "grim" (str shots "/" n ".png")))
(defn check-drawn [what ok?] (let [as (drawn ok?)] (check what (not (:never as)) as) as))
(def nothing? empty?)
(def quadrant-order? #(and (< (:x1 (:red %)) (:x0 (:green %))) (< (:y1 (:red %)) (:y0 (:blue %))) (< (:x1 (:blue %)) (:x0 (:yellow %)))))

(try
  (check-drawn "no picture shows before" nothing?)
  (let [r (run-imgview (str pics "/1.png"))]
    (check "imgview FILE returns at once" (= 0 (:exit r)) r))
  (check "it opens on that file, among the pictures of its folder" (says? "1.png" "304×208" "100%" "1/6") (words))
  (check-drawn "the PNG shows at its own size, the right way round" #(and (= 4 (count %)) (sized % small) (quadrant-order? %)))
  (shot! "png")
  (key! :n)
  (check "n steps to the JPEG" (says? "2.JPG" "304×208" "2/6") (words))
  (check-drawn "and it shows" #(and (= 4 (count %)) (sized % small) (quadrant-order? %)))
  (key! :space)
  (check "Space steps to the WebP" (says? "3-big.webp" "3000×2000" "3/6") (words))
  (let [fit (:percent (viewer))
        scaled (mapv #(* % (/ fit 100)) big)
        as (drawn #(and (= 4 (count %)) (quadrant-order? %)))
        side #(inc (- (apply max (map %2 (vals %1))) (apply min (map %3 (vals %1)))))]
    (check "a large picture is shrunk whole into the card, in proportion"
           (and (< fit 100) (nil? (:never as)) (< (abs (- (/ (side as :x1 :x0) (side as :y1 :y0)) 1.5)) 0.01)
                (< (abs (- (side as :x1 :x0) (first scaled))) (* 0.01 (first big))))
           [fit as])
    (shot! "webp-fit")
    (key! :equal)
    (check "= zooms in" (> (:percent (viewer)) fit) (viewer))
    (key! :minus :minus)
    (check "- zooms out" (< (:percent (viewer)) fit) (viewer))
    (key! :one)
    (check "1 shows actual size, larger than the card" (= {:percent 100 :over-x true :over-y true} (select-keys (viewer) [:percent :over-x :over-y])) (viewer))
    (let [mid (check-drawn "with the picture's middle in the card's middle"
                           #(and (= 4 (count %)) (every? (fn [a] (< (/ (abs (- (:n (:red %)) (:n a))) (:n a)) 0.03)) (vals %))))]
      (shot! "webp-100")
      (key! :left)
      (check "an arrow pans a picture wider than the card, it does not step" (= 2 (:index (viewer))) (viewer))
      (check-drawn "left shows more of the left" #(and (:red mid) (> (:n (:red %) 0) (:n (:red mid))) (< (:n (:green %) 0) (:n (:green mid)))))
      (apply key! (concat (repeat 12 :l) (repeat 12 :j)))
      (check-drawn "l and j reach the bottom right corner and stop there"
                   #(and (sized (select-keys % [:yellow]) half) (= (box mid) (box %))
                         (= [(:x1 (box %)) (:y1 (box %))] ((juxt :x1 :y1) (:yellow %)))))
      (apply key! (concat (repeat 12 :h) (repeat 6 :up) (repeat 6 :k)))
      (check-drawn "h, up and k reach the top left one"
                   #(and (sized (select-keys % [:red]) half) (= (box mid) (box %))
                         (= [(:x0 (box %)) (:y0 (box %))] ((juxt :x0 :y0) (:red %)))))
      (plus!)
      (check "+ zooms in" (= 125 (:percent (viewer))) (viewer))
      (check-drawn "and what was in the card's middle stays there"
                   (fn [as]
                     (let [{:keys [x0 x1 y0 y1]} (box mid)
                           red-side (fn [quadrant card] (- (* 1.25 quadrant) (* 0.25 (/ card 2))))]
                       (and (= (box mid) (box as))
                            (sized (select-keys as [:red]) [(red-side (first half) (inc (- x1 x0))) (red-side (second half) (inc (- y1 y0)))]))))))
    (key! :zero)
    (check "0 fits it again" (= fit (:percent (viewer))) (viewer)))
  (key! :right)
  (check "with nothing to pan the right arrow steps on" (says? "4-lossy.webp" "4/6") (words))
  (check-drawn "the lossy WebP shows without its see-through quadrants" #(and (= #{:red :yellow} (set (keys %))) (sized % small)))
  (key! :n)
  (check "the PNG with holes is next" (says? "5-clear.png" "5/6") (words))
  (check-drawn "it shows without its see-through quadrants" #(and (= #{:red :yellow} (set (keys %))) (sized % small)))
  (shot! "png-clear")
  (key! :n)
  (check "a damaged file says so and keeps the viewer open" (and (says? "6-broken.webp" "Cannot show this image" "6/6") (false? (held?))) (words))
  (check-drawn "and no old picture stays under its name" nothing?)
  (shot! "broken")
  (key! :n)
  (check "n wraps to the first" (= 0 (:index (viewer))) (viewer))
  (key! :backspace)
  (check "Backspace wraps to the last" (= 5 (:index (viewer))) (viewer))
  (key! :p)
  (check "p steps back" (= 4 (:index (viewer))) (viewer))
  (key! :n)
  (write-pic! "6-broken.webp" (last (files 0)))
  (key! :r)
  (check "r reloads a file mended on disk" (and (nil? (:error (viewer))) (says? "304×208")) (words))
  (check-drawn "and shows it" #(sized % small))
  (check "segel holds one picture" (true? (held?)) (held?))
  (key! :esc)
  (check "Esc closes the viewer and frees the picture" (and (nil? (viewer)) (false? (held?))) [(viewer) (held?)])
  (check-drawn "and nothing of it stays on screen" nothing?)

  (let [run (imgview "--wait" "--title" "A title" "--no-siblings" (str pics "/1.png"))]
    (check "--title and --no-siblings show in the header" (te/eventually #(says? "A title" "1/1")) (words))
    (key! :n)
    (check "one picture has no next, and --wait waits" (and (= 0 (:index (viewer))) (p/alive? run)) (viewer))
    (key! :q)
    (check "q closes, and --wait returns" (= 0 (:exit (deref run te/patience-ms {:exit :still-waiting}))) (viewer)))
  (let [run (imgview "--wait" (str pics "/3-big.webp"))]
    (te/eventually held?)
    (nested/ctl v '(segel.main/open-palette!))
    (check "another overlay takes the viewer's place, frees the picture and answers --wait"
           (and (= 0 (:exit (deref run te/patience-ms {:exit :still-waiting}))) (nil? (viewer)) (false? (held?))) [(viewer) (held?)])
    (nested/ctl v '(segel.main/close-overlays!)))
  (let [r (run-imgview pics)]
    (check "a folder opens on its first picture" (and (= 0 (:exit r)) (says? "1.png" "1/6")) [r (words)])
    (key! :esc))

  (doseq [[what args exit needle] [["a missing file" [(str pics "/gone.png")] 1 "gone.png: no such file"]
                                   ["a file that is no picture" [(str pics "/notes.txt")] 1 "not a PNG, JPEG or WebP"]
                                   ["the same with --wait" ["--wait" (str pics "/notes.txt")] 1 "not a PNG, JPEG or WebP"]
                                   ["no file" [] 2 "no image given"]]]
    (let [r (apply run-imgview args)]
      (check (str what " is refused with the reason") (and (= exit (:exit r)) (str/includes? (:err r) needle) (nil? (viewer)) (false? (held?))) r)))
  (let [r (p/sh {:extra-env {"SEGEL_SOCKET" (str dir "/no.sock")}} (str root "/desktop/bin/imgview") (str pics "/1.png"))]
    (check "without segel it says so" (and (= 1 (:exit r)) (str/includes? (:err r) "segel does not answer")) r))

  (let [rss #(nested/ctl v '(parse-long (second (re-find #"VmRSS:\s+(\d+)" (slurp "/proc/self/status")))))
        cycle! #(dotimes [_ %] (nested/ctl v (list 'segel.main/open-image! (str pics "/3-big.webp"))) (areas) (key! :esc))]
    (cycle! 3)
    (let [before (rss)]
      (cycle! 8)
      (let [grown (- (rss) before)]
        (check "eight more rounds of a 24 MB picture leave less than one behind" (< grown 24000) grown))))
  (finally (nested/stop! v)))
(if (first *command-line-args*) (println "screenshots:" shots) (fs/delete-tree dir))
(println (if (zero? @failures) "imgview e2e: all passed" (str "imgview e2e: " @failures " failed")))
(System/exit (min 1 @failures))
