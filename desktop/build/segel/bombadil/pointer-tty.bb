#!/usr/bin/env snabb
;; Bombadil SUT for mouse and touchpad behaviour (T615): a headless segel
;; (segel-native) with real Google Chrome on a throwaway profile, driven by
;; raw Apple-touchpad evdev frames through segel.core/inject-evdev! over
;; segel ctl, so input takes the same path as on the laptop (evdev -> segel's
;; touchpad classifier and acceleration -> wl_pointer -> Chrome -> DOM).
;; Each key is one action; the screen shows PTR UP/DOWN, one BAD line per
;; broken promise (sticky) and the last ACT. pointer-tty.ts holds the properties.
;;
;;   c  click the red target found in segel's screenshot (windowed or fullscreen)
;;   f  toggle fullscreen          m  one-finger glide to a random spot
;;   s  two-finger scroll, fingers up    S  fingers down (natural scroll)
;;   r  two-finger tap             R  two-finger physical click
;;   p  pinch out                  P  pinch in
;;   a  slow and fast one-finger glides of the same finger distance
(require '[babashka.fs :as fs]
         '[babashka.process :as p]
         '[clojure.edn :as edn]
         '[clojure.java.io :as io]
         '[clojure.string :as str])

(defn arg [flag] (second (drop-while #(not= flag %) *command-line-args*)))

(def segel-bin (or (arg "--segel") (System/getenv "SEGEL_BIN") "segel"))
(def root (let [parent (str (fs/absolutize (or (arg "--root") (str (fs/create-temp-dir {:prefix "pointer-tty-"})))))]
            (fs/create-dirs parent)
            (str (fs/create-temp-dir {:dir parent :prefix "run-"}))))
(def rng (java.util.Random. (Long/parseLong (or (arg "--seed") "1"))))
(def runtime (str root "/run"))
(def sock (str runtime "/segel.sock"))
(def profile (str (fs/home) "/.var/app/com.google.Chrome/pointer-tty-" (fs/file-name root)))
(def logf (io/writer (str root "/tty.log") :append true))

(defn log! [& xs]
  (locking logf (.write logf (str (System/currentTimeMillis) " " (str/join " " xs) "\n")) (.flush logf)))

(defn own! [proc]
  (spit (str root "/pids") (str (.pid ^Process (:proc proc)) "\n") :append true)
  proc)

(def base-env
  (-> (into {} (System/getenv))
      (dissoc "WAYLAND_DISPLAY" "DISPLAY" "SWAYSOCK" "SEGEL_SOCKET" "WAYLAND_SOCKET")
      ;; The session's runtime dir (Chrome's flatpak needs its bus and portals);
      ;; segel takes a free wayland-N there and its ctl socket stays in ROOT.
      (assoc "XDG_CONFIG_HOME" (str root "/config")
             "XDG_STATE_HOME" (str root "/state")
             "RODER_SOCKET" (str runtime "/roder.sock")
             "SEGEL_LISTEN_SOCKET" sock "SEGEL_SOCKET" sock
             "SEGEL_NO_AUTOSTART" "1")))

(def segel (atom nil))
(def segel-exit (atom nil))

(defn ctl [expr]
  (if-not (and @segel (p/alive? @segel))
    {:ctl-error :down}
    (let [proc (p/process [segel-bin "ctl" expr] {:env base-env :out :string :err :string :in nil})
          r (deref proc 6000 nil)]
      (cond (nil? r) (do (p/destroy proc) {:ctl-error :timeout})
            (not (zero? (:exit r))) {:ctl-error (str/trim (str (:err r)))}
            :else (try (edn/read-string {:default (fn [_ v] v)} (:out r)) (catch Exception _ {:ctl-raw (:out r)}))))))

;; The laptop's touchpad settings (desktop/configs/segel/init.clj), and the
;; planted bugs PTR_MUTANT=natural|tapmap swaps in to show a property can fail.
(def touchpad {:tap true :tap-button-map :lrm :tap-drag false :drag-lock :off :three-finger-drag true :natural-scroll true
               :pointer-speed 0.55 :scroll-speed 1.0 :scroll-axis-lock true :dwt true :dwt-ms 180})
(def mutants {"natural" {:natural-scroll false} "tapmap" {:tap-button-map :lmr}})

(defn start-segel! []
  (doseq [d [runtime (str root "/config") (str root "/state")]] (fs/create-dirs d))
  (fs/set-posix-file-permissions runtime "rwx------")
  (let [proc (own! (p/process [segel-bin "--headless"] {:env base-env :dir root :in nil
                                                          :out (str root "/segel.out") :err (str root "/segel.err")}))]
    (reset! segel proc)
    (future (let [r @proc] (reset! segel-exit (:exit r)) (log! "segel exited" (:exit r))))
    (loop [i 0] (when (and (< i 150) (not (fs/exists? sock)) (p/alive? proc)) (Thread/sleep 100) (recur (inc i)))) ; test-hygiene: ok, readiness poll for segel's ctl socket
    (ctl (str "(do (segel.core/set-touchpad! " (pr-str (merge touchpad (mutants (System/getenv "PTR_MUTANT")))) ") (segel.core/set-cursor! {:size 20.0 :hide-on-type true :hide-idle-ms 0}) :ok)"))))

;; The page: one red 24 px target at a time at seeded spots, a tall body to
;; scroll, and DOM telemetry in its title (xdg_toplevel.title, read over ctl).
(def html
  (str "<!doctype html><html><head><title>READY</title></head>"
       "<body style='margin:0;height:400vh;background:linear-gradient(#fff,#ddd)'>"
       "<div id='t' style='position:fixed;width:24px;height:24px;background:#f00'></div><script>"
       "let s=" (.nextInt rng 100000) ",g=0,i=0,last='none',wn=0,wy=0,wx=0,cn=0,cb=-1;const t=document.getElementById('t');"
       "function rnd(){s=(s*1103515245+12345)%2147483648;return s/2147483648;}"
       "let tx=0,ty=0;function show(){tx=Math.round(20+rnd()*(innerWidth-40));ty=Math.round(20+rnd()*(innerHeight-40));t.style.left=(tx-12)+'px';t.style.top=(ty-12)+'px';g++;t.style.background='rgb(255,0,'+60*(g%4)+')';}"
       "function report(){document.title='PT:'+i+':'+last+':'+[wn,Math.round(wy),Math.round(wx)].join(',')+':'+cn+','+cb+':'+(visualViewport?visualViewport.scale.toFixed(3):1)+':'+innerWidth+','+innerHeight+':'+g;}"
       "addEventListener('mousedown',e=>{if(e.button!==0)return;last=[e.clientX,e.clientY,tx,ty,g].join(',');i++;show();report();});"
       "addEventListener('contextmenu',e=>{e.preventDefault();cn++;cb=e.button;report();});"
       "addEventListener('wheel',e=>{if(e.ctrlKey)return;wn++;wy+=e.deltaY;wx+=e.deltaX;report();},{passive:true});"
       "addEventListener('resize',()=>{show();report();});visualViewport&&visualViewport.addEventListener('resize',report);"
       "show();report();</script></body></html>"))

(def chrome (atom nil))
(defn start-chrome! []
  (fs/create-dirs (str profile "/Default"))
  (reset! chrome (own! (p/process ["flatpak" "run" "com.google.Chrome" "--ozone-platform=wayland"
                                   "--enable-features=TouchpadOverscrollHistoryNavigation"
                                   (str "--user-data-dir=" profile) "--no-first-run" "--no-default-browser-check"
                                   (str "data:text/html;base64," (.encodeToString (java.util.Base64/getEncoder) (.getBytes ^String html "UTF-8")))]
                                  {:env (assoc base-env "WAYLAND_DISPLAY" (ctl "(segel.core/socket-name)")) :out (str root "/chrome.out") :err (str root "/chrome.err")}))))

(defn stop-chrome! []
  (when @chrome (p/destroy-tree @chrome))
  (doseq [pid (str/split-lines (:out (p/sh "pgrep" "-f" profile))) :when (re-matches #"\d+" pid)] (p/sh "kill" pid))
  (fs/delete-tree profile))

;; ---- what Chrome and segel report ----
(defn snap []
  (ctl "(let [w (first (segel.core/scene-windows)) c (segel.core/cursor-info)] {:win w :title (:title (first (segel.main/windows))) :cur (first (:cursors c)) :out (segel.core/output-size)})"))

(defn telem [title]
  (when-let [[_ i last wn wy wx cn cb sc iw ih g]
             (re-find #"PT:(\d+):([^:]*):(\d+),(-?\d+),(-?\d+):(\d+),(-?\d+):([\d.]+):(\d+),(\d+):(\d+)" (str title))]
    {:clicks (parse-long i) :last last :wheel-n (parse-long wn) :wheel-y (parse-long wy) :wheel-x (parse-long wx)
     :ctx-n (parse-long cn) :ctx-button (parse-long cb) :zoom (parse-double sc) :inner [(parse-long iw) (parse-long ih)] :gen (parse-long g)}))

(defn wait-telem [pred ms]
  (let [end (+ (System/currentTimeMillis) ms)]
    (loop []
      (let [t (telem (:title (snap)))]
        (if (or (and t (pred t)) (> (System/currentTimeMillis) end)) t (do (Thread/sleep 80) (recur))))))) ; test-hygiene: ok, readiness poll of Chrome's title over ctl

;; ---- evdev frames, as an Apple SPI trackpad sends them ----
(def EV_SYN 0) (def EV_KEY 1) (def EV_ABS 3)
(def BTN_LEFT 0x110) (def BTN_TOUCH 0x14a) (def BTN_TOOL_FINGER 0x145) (def BTN_TOOL_DOUBLETAP 0x14d)
(def ABS_MT_SLOT 0x2F) (def ABS_MT_TOUCH_MAJOR 0x30) (def ABS_MT_TOUCH_MINOR 0x31)
(def ABS_MT_POSITION_X 0x35) (def ABS_MT_POSITION_Y 0x36) (def ABS_MT_TRACKING_ID 0x39)
(def clock (atom 10000))

(defn frame
  "One SYN_REPORT of CONTACTS ({:slot :id :x :y}, :id -1 lifts) at T ms, plus EXTRA key events."
  [t contacts & [extra]]
  (let [down (count (remove #(neg? (:id %)) contacts))]
    (-> (vec (mapcat (fn [{:keys [slot id x y]}]
                       (if (neg? id)
                         [[t EV_ABS ABS_MT_SLOT slot] [t EV_ABS ABS_MT_TRACKING_ID -1]]
                         [[t EV_ABS ABS_MT_SLOT slot] [t EV_ABS ABS_MT_TRACKING_ID id]
                          [t EV_ABS ABS_MT_POSITION_X x] [t EV_ABS ABS_MT_POSITION_Y y]
                          [t EV_ABS ABS_MT_TOUCH_MAJOR 900] [t EV_ABS ABS_MT_TOUCH_MINOR 800]]))
                     contacts))
        (into extra)
        (into [[t EV_KEY BTN_TOUCH (if (pos? down) 1 0)] [t EV_KEY BTN_TOOL_FINGER (if (= down 1) 1 0)]
               [t EV_KEY BTN_TOOL_DOUBLETAP (if (= down 2) 1 0)] [t EV_SYN 0 0]]))))

(defn inject!
  "Send FRAMES (fn of a start time -> [[t contacts extra] ...]) in time order,
  each frame when its time comes (evdev timestamps on segel's clock)."
  [frames]
  (let [t0 (swap! clock + 2000)
        fs (frames t0)]
    (swap! clock + 2000)
    (loop [[[t cs extra] & more] fs prev t0]
      (when t
        (Thread/sleep (max 0 (- t prev))) ; test-hygiene: ok, evdev frame pacing: each frame at its timestamp
        (ctl (str "(segel.core/inject-evdev! :touchpad " (pr-str (frame t cs extra)) ")"))
        (recur more t)))))

(defn two [t x1 y1 x2 y2 & [extra]] [t [{:slot 0 :id 1 :x x1 :y y1} {:slot 1 :id 2 :x x2 :y y2}] extra])
(defn lift2 [t] [t [{:slot 0 :id -1} {:slot 1 :id -1}]])
(defn one [t x y] [t [{:slot 0 :id 3 :x x :y y}]])
(defn lift1 [t] [t [{:slot 0 :id -1}]])

;; ---- outcomes: a broken promise stays on screen (BAD kind detail) ----
(def bad (atom (sorted-map)))
;; how often each promise was actually judged (the REACH line)
(def reach (atom (sorted-map :click-win 0 :click-fs 0 :scroll-up 0 :scroll-down 0 :tap 0 :rclick 0
                             :pinch-out 0 :pinch-in 0 :accel 0)))
(defn reached! [k] (swap! reach update k inc))
(defn bad! [kind & detail] (swap! bad assoc kind (str/join " " (map pr-str detail))) (log! "BAD" kind (pr-str detail)))

(defn red-box
  "Bounding box of the target inside the area plus its generation (the page
  tints it blue 60 per step, mod 4), nil when none, :partial while the
  screenshot is still being written."
  [path [rx ry rw rh]]
  (let [bs (fs/read-all-bytes path)
        [hdr w h] (when (>= (count bs) 32) (re-find #"^P6\s+(\d+)\s+(\d+)\s+255\s" (String. bs 0 32 "ISO-8859-1")))
        w (some-> w parse-long) off (count hdr)]
    (if (or (nil? hdr) (< (count bs) (+ off (* 3 w (parse-long h)))))
      :partial
      (let [at (fn [x y c] (bit-and 0xff (aget bs (+ off c (* 3 (+ x (* y w)))))))
            hits (for [y (range ry (+ ry rh)) x (range rx (+ rx rw))
                       :when (and (> (at x y 0) 220) (< (at x y 1) 40))] [x y])]
        (when (seq hits)
          (let [x0 (apply min (map first hits)) y0 (apply min (map second hits))
                x1 (apply max (map first hits)) y1 (apply max (map second hits))]
            [x0 y0 x1 y1 (mod (Math/round (/ (at (quot (+ x0 x1) 2) (quot (+ y0 y1) 2) 2) 60.0)) 4)]))))))

(defn shot-box
  "Ask segel for a frame and return its red-box once the file is whole."
  [path area]
  (fs/delete-if-exists path)
  (ctl (str "(do (segel.core/screenshot! " (pr-str path) ") (segel.core/render-now!) :ok)"))
  (loop [j 0]
    (let [b (if (fs/exists? path) (red-box path area) :partial)]
      (if (and (= :partial b) (< j 60))
        (do (Thread/sleep 50) (recur (inc j))) ; test-hygiene: ok, readiness poll until segel has written the screenshot
        (when-not (= :partial b) b)))))

(defn find-target
  "The drawn target and the output scale, once a frame shows the target the
  page last placed (same generation) and the next frame agrees; nil after
  ~40 frames without one."
  []
  (let [{:keys [win out]} (snap) s (nth out 2) path (str root "/shot.ppm")
        area [(long (* (:x win) s)) (long (* (:y win) s)) (long (* (:w win) s)) (long (* (:h win) s))]]
    (loop [i 0 prev nil]
      (let [g (:gen (telem (:title (snap))) -1)
            b (shot-box path area)
            b (when (and b (= (mod g 4) (b 4))) b)]
        (cond (and b (= b prev)) [b s g]
              (>= i 40) nil
              :else (recur (inc i) b))))))

(declare pinch!)

(defn unzoom!
  "Pinch back to 1x: a zoomed page may hide the target, and its click
  position is not the drawn one's at 1x. True once at 1x."
  []
  (loop [i 0]
    (let [z (:zoom (telem (:title (snap))) 1.0)]
      (cond (< z 1.0005) true
            (>= i 6) false
            :else (do (pinch! false) (recur (inc i)))))))

(defn click!
  "Click the centre of the drawn target and judge where the page saw it.
  A click whose target the page re-placed after we located it (a late
  resize) proves nothing about the pointer: locate again, up to 3 times."
  []
  (let [zoomed? (not (unzoom!))]
    (loop [n 0]
      (do
        (if-let [[b s g] (when-not zoomed? (find-target))]
          (let [lx (/ (+ (b 0) (b 2) 1) 2.0 s) ly (/ (+ (b 1) (b 3) 1) 2.0 s)]
            (ctl (str "(segel.core/inject-pointer! " lx " " ly ")"))
            (ctl "(do (segel.core/inject-button! 272 true) (segel.core/inject-button! 272 false) :ok)")
            ;; Chrome's title lags: a report of an older target (gen < g) is
            ;; an earlier click, so wait for this one's.
            (let [gen-of #(some-> (:last %) (str/split #",") (get 4) parse-long)
                  t (wait-telem #(>= (or (gen-of %) -1) g) 3000)
                  [cx cy tx ty tg] (map parse-long (str/split (str (:last t)) #","))
                  fs? (boolean (:fullscreen (:win (snap))))]
              (cond (not (and t (>= (or tg -1) g))) (do (bad! "click-lost" [lx ly]) "lost")
                    (not= tg g) (if (< n 2) (recur (inc n)) (do (bad! "target-unstable" {:found g :clicked tg}) :unstable))
                    :else
                    (let [d [(if fs? :fs :win) (- cx tx) (- cy ty)]]
                      (reached! (if fs? :click-fs :click-win))
                      (when (or (> (abs (- cx tx)) 1.5) (> (abs (- cy ty)) 1.5))
                        (bad! "click-off" {:dx (- cx tx) :dy (- cy ty) :fullscreen fs? :at [lx ly] :box b :cursor (select-keys (:cur (snap)) [:x :y])}))
                      d))))
          (if zoomed?
            :still-zoomed
            (do (bad! "target-missing") "no target")))))))

(defn quiet-telem
  "Telemetry once no wheel event came for 700 ms (Chrome's fling from the
  last gesture has ended), or after 6 s."
  []
  (let [end (+ (System/currentTimeMillis) 6000)]
    (loop [prev (telem (:title (snap))) since (System/currentTimeMillis)]
      (Thread/sleep 100) ; test-hygiene: ok, readiness poll: wheel events stop arriving
      (let [t (telem (:title (snap))) now (System/currentTimeMillis)]
        (cond (> now end) t
              (not= (:wheel-n t) (:wheel-n prev)) (recur t now)
              (> (- now since) 700) t
              :else (recur prev since))))))

(defn scroll! [up?]
  (let [t0 (quiet-telem)
        dy (if up? -60 60)]
    (inject! (fn [t] (concat (for [i (range 25)] (two (+ t (* i 10)) -800 (+ -2400 (* i dy)) 800 (+ -2400 (* i dy))))
                             [(lift2 (+ t 260))])))
    (let [t (do (wait-telem #(> (:wheel-n %) (:wheel-n t0 0)) 1500) (quiet-telem))
          moved (- (:wheel-y t 0) (:wheel-y t0 0))]
      (cond (not (and t (> (:wheel-n t) (:wheel-n t0 0)))) (do (bad! "scroll-lost" (if up? :up :down)) "lost")
            :else (do (reached! (if up? :scroll-up :scroll-down))
                      ;; natural scrolling: fingers up move the content up, so the page scrolls down
                      (when (if up? (<= moved 0) (>= moved 0)) (bad! "scroll-direction" {:fingers (if up? :up :down) :deltaY moved}))
                      moved)))))

(defn right! [physical?]
  (let [t0 (quiet-telem)]
    (inject! (fn [t] (if physical?
                       [(two t -700 -2500 700 -2500) (two (+ t 40) -700 -2500 700 -2500 [[(+ t 40) EV_KEY BTN_LEFT 1]])
                        (two (+ t 110) -700 -2500 700 -2500 [[(+ t 110) EV_KEY BTN_LEFT 0]]) (lift2 (+ t 160))]
                       [(two t -700 -2500 700 -2500) (two (+ t 30) -700 -2500 700 -2500) (lift2 (+ t 80))])))
    (let [t (wait-telem #(> (:ctx-n %) (:ctx-n t0 0)) 1500)
          kind (if physical? "right-click" "right-tap")]
      (cond (not (and t (> (:ctx-n t) (:ctx-n t0 0)))) (do (bad! (str kind "-lost")) "lost")
            :else (do (reached! (if physical? :rclick :tap))
                      (if (= 2 (:ctx-button t)) :secondary (do (bad! (str kind "-button") (:ctx-button t)) (:ctx-button t))))))))

(defn pinch! [out?]
  (let [t0 (quiet-telem)
        z0 (:zoom t0 1.0)]
    (inject! (fn [t] (concat (for [i (range 25) :let [d (if out? (+ 500 (* i 40)) (- 1500 (* i 40)))]]
                               (two (+ t (* i 12)) (- d) -2500 d -2500))
                             [(lift2 (+ t 320))])))
    (let [t (wait-telem #(not= (:zoom %) z0) 1500)
          z (:zoom t z0)]
      ;; judged only away from the clamp (Chrome zooms 1x..5x)
      (cond (and out? (< z0 4.99)) (do (reached! :pinch-out) (when (<= z z0) (bad! "pinch-out-no-zoom" z0 z)) [z0 z])
            (and (not out?) (> z0 1.001)) (do (reached! :pinch-in) (when (>= z z0) (bad! "pinch-in-no-zoom" z0 z)) [z0 z])
            :else [:clamped z0 z]))))

(defn cursor-x [] (double (or (:x (:cur (snap))) 0)))

(defn glide! [steps step-ms dx]
  (inject! (fn [t] (concat (for [i (range (inc steps))] (one (+ t (* i step-ms)) (+ -3000 (* i dx)) -2500))
                           [(lift1 (+ t (* (inc steps) step-ms)))]))))

(defn accel! []
  ;; The same 2400 units of finger travel, slow then fast, from the left.
  (let [{:keys [win]} (snap)]
    (ctl (str "(segel.core/inject-pointer! " (+ (:x win) 20.0) " " (+ (:y win) 300.0) ")"))
    (let [x0 (cursor-x) _ (glide! 30 16 80) x1 (cursor-x)]
      (ctl (str "(segel.core/inject-pointer! " (+ (:x win) 20.0) " " (+ (:y win) 300.0) ")"))
      (let [y0 (cursor-x) _ (glide! 4 16 600) y1 (cursor-x)
            slow (- x1 x0) fast (- y1 y0)]
        (reached! :accel)
        (cond (<= slow 1) (do (bad! "glide-no-motion" slow) [slow fast])
              ;; macOS acceleration: a quick flick goes farther than a slow drag of the same finger path
              (< fast (* 1.25 slow)) (do (bad! "no-acceleration" {:slow slow :fast fast}) [slow fast])
              :else [slow fast])))))

(defn move! []
  (glide! 6 16 (- (.nextInt rng 400) 200))
  (:cur (snap)))

(defn toggle-fullscreen!
  "Toggle fullscreen and return once Chrome's page has the new size."
  []
  (let [fs0 (boolean (:fullscreen (:win (snap)))) inner0 (:inner (telem (:title (snap))))]
    (ctl "(segel.main/toggle-fullscreen!)")
    (let [t (wait-telem #(not= (:inner %) inner0) 5000)]
      (if (= (:inner t) inner0)
        (do (bad! "fullscreen-no-resize" {:from fs0 :inner inner0}) :no-resize)
        [(if fs0 :windowed :fullscreen) (:inner t)]))))

(defn act! [k]
  (case k
    \c (click!)
    \f (toggle-fullscreen!)
    \s (scroll! true) \S (scroll! false)
    \r (right! false) \R (right! true)
    \p (pinch! true) \P (pinch! false)
    \a (accel!)
    \m (move!)
    :unbound))

(def last-action (atom "start"))
;; ctl timeouts in a row: a hung segel stays hung, one slow answer under load is not a hang
(def misses (atom 0))
(def last-screen (atom nil))

(defn draw! []
  (let [alive (and @segel (p/alive? @segel))
        s (when alive (snap))
        n (if (:ctl-error s) (swap! misses inc) (reset! misses 0))
        lines (cond (not alive) [(str "PTR DOWN exit=" @segel-exit)]
                    (>= n 2) [(str "PTR HUNG " (:ctl-error s))]
                    (:ctl-error s) [(str "PTR SLOW " (:ctl-error s))]
                    :else (into [(str "PTR UP chrome=" (boolean (telem (:title s))) " fs=" (boolean (:fullscreen (:win s)))
                                      " " (some-> (telem (:title s)) (select-keys [:clicks :wheel-n :ctx-n :zoom])))
                                 (str "REACH " (str/join " " (map (fn [[k n]] (str (name k) "=" n)) @reach)))]
                                (map (fn [[k v]] (str "BAD " k " " v)) @bad)))
        out (conj lines (str "ACT " @last-action))]
    (when (not= out @last-screen)
      (reset! last-screen out)
      (print (str "\u001b[H\u001b[2J" (str/join "\r\n" out) "\r\n"))
      (flush))))

(defn cleanup! []
  (try (stop-chrome!) (catch Exception _ nil))
  (when @segel (try (p/destroy-tree @segel) (catch Exception _ nil))))

(defn -main []
  (.addShutdownHook (Runtime/getRuntime) (Thread. ^Runnable cleanup!))
  (p/shell {:in :inherit :out :inherit :err :string :continue true} "stty" "raw" "-echo")
  (start-segel!)
  ;; test-hygiene: ok, screen refresh tick for Bombadil, not a wait
  (future (loop [] (Thread/sleep 1000) (try (draw!) (catch Exception e (log! "draw" (ex-message e)))) (recur)))
  (start-chrome!)
  (wait-telem some? 45000)
  (log! "up" (pr-str (snap)))
  (draw!)
  (let [in System/in]
    (loop []
      (let [b (.read in)]
        (when (>= b 0)
          (let [k (char b)
                r (try (act! k) (catch Exception e (log! "act" k (ex-message e)) (str "error " (ex-message e))))]
            (log! "key" (pr-str k) "->" (pr-str r))
            (reset! last-action (str k " " (let [r (pr-str r)] (subs r 0 (min 90 (count r))))))
            (try (draw!) (catch Exception e (log! "draw" (ex-message e))))
            (recur)))))))

(-main)
