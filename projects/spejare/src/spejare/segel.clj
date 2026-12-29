(ns spejare.segel
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [spejare.redact :as redact]
            [spejare.wire :as wire]))

(def ^:private timeout-ms 5000)
(def guard-margin 16)
(def noise-denom 3)

(defn- runtime-socket [env]
  (when-let [rt (not-empty (get env "XDG_RUNTIME_DIR"))]
    (let [disp-file (fs/path rt "segel-session.display")
          from-file (when (fs/regular-file? disp-file)
                      (try (not-empty (str/trim (slurp (str disp-file)))) (catch Exception _ nil)))
          candidates (keep identity
                           [(when (and from-file (not (str/includes? from-file "/")))
                              (str (fs/path rt (str "segel-" from-file ".sock"))))
                            (when-let [wl (not-empty (get env "WAYLAND_DISPLAY"))]
                              (when-not (str/includes? wl "/")
                                (str (fs/path rt (str "segel-" wl ".sock")))))])]
      (first (filter fs/exists? candidates)))))

(defn session-socket
  "Resolves the live segel IPC socket: SEGEL_SOCKET, else the runtime dir's
  segel-session.display or WAYLAND_DISPLAY socket when present, else /tmp/segel.sock."
  [env]
  (or (not-empty (get env "SEGEL_SOCKET"))
      (runtime-socket env)
      "/tmp/segel.sock"))

(defn ctl
  ([socket form] (ctl socket form true))
  ([socket form idempotent?]
   (let [reply (try
                 (wire/ask-keepalive socket (pr-str form) timeout-ms idempotent?)
                 (catch java.io.IOException e
                   (throw (ex-info (str "no segel at " socket ": " (ex-message e)) {:error :unavailable}))))
         value (try (edn/read-string reply)
                    (catch Exception _
                      (throw (ex-info "segel's answer is not EDN" {:error :unavailable}))))]
     (if (and (map? value) (:error value))
       (throw (ex-info (str "segel: " (:error value)) {:error :unavailable}))
       value))))

(def ^:private observe-form
  '(let [st (deref segel.main/wm)
         call (fn [s] (when-let [f (resolve s)] (f)))
         window-hash (fn [id] (try (:frame-hash (segel.main/frame-state id)) (catch Throwable _ nil)))]
     {:output (:output st)
      :focused (:focused st)
      :display (segel.core/socket-name)
      :cursor (segel.core/cursor-pos)
      :frame (call 'segel.main/frame-state)
      :seat (call 'segel.main/agent-seat-state)
      :windows (mapv (fn [r] (merge (select-keys (get (:windows st) (:id r)) [:title :class])
                                    (select-keys r [:id :x :y :w :h])
                                    {:hash (window-hash (:id r))}))
                     (:windows (segel.state/solve-active st)))}))

(defn observation
  "What the broker works from, out of segel's answer: the windows that show as
  :elements with scrubbed labels, bottom to top, and the frame hash, damage-seq
  and seat, nil when this segel has none. An element's :hash covers only its
  window."
  [secrets {:keys [output focused display cursor frame seat windows]}]
  {:output (mapv long output)
   :display display
   :cursor (mapv long cursor)
   :hash (:frame-hash frame)
   :damage-seq (:damage-seq frame)
   :seat seat
   :elements (vec (for [{:keys [id title class x y w h hash]} windows]
                    {:id (str "w" id)
                     :window id
                     :hash hash
                     :label (redact/scrub secrets title)
                     :class (redact/scrub secrets class)
                     :focused (= id focused)
                     :x (long x) :y (long y) :w (long w) :h (long h)}))})

(defn observe [socket secrets]
  (assoc (observation secrets (ctl socket observe-form)) :socket socket))

(defn- call-if-there
  [socket name & args]
  (let [v (ctl socket (list 'if-let ['f (list 'resolve (list 'quote name))]
                            (cons 'f (map #(list 'quote %) args))
                            :spejare/missing))]
    (if (= :spejare/missing v) {:missing name} v)))

(defn set-annotations! [socket ops]
  (call-if-there socket 'segel.main/set-annotations! (vec ops)))

(defn clear-annotations! [socket]
  (call-if-there socket 'segel.main/clear-annotations!))

(defn capture!
  "Synchronously capture a PNG or PPM of REGION (at optional :scale, :format,
  :window) to PATH via segel's native framebuffer readback."
  [socket path opts]
  (call-if-there socket 'segel.core/capture! path opts))

(defn window-damage
  "Window-local damage rects committed for WINDOW since SINCE-SEQ."
  [socket window since-seq]
  (call-if-there socket 'segel.main/window-damage window since-seq))

(defn caret-rect?
  "Whether rect {:w :h} looks like a blinking text caret (1..4 px wide,
  8..48 px tall, aspect >= 4:1)."
  [{:keys [w h]}]
  (boolean (and w h (<= 1 w 4) (<= 8 h 48) (>= h (* 4 w)))))

(defn- rects-meet? [a b]
  (and (< (:x a) (+ (:x b) (:w b)))
       (< (:x b) (+ (:x a) (:w a)))
       (< (:y a) (+ (:y b) (:h b)))
       (< (:y b) (+ (:y a) (:h a)))))

(defn- padded-rect [{:keys [x y w h]} margin]
  {:x (- x margin) :y (- y margin) :w (+ w (* 2 margin)) :h (+ h (* 2 margin))})

(defn damage-noise-only?
  "True when all damage RECTS since a basis frame (with OVERFLOWED false) leave
  TARGET-RECT (padded by guard-margin) untouched except for blinking carets, and
  total off-target dirty area is at most 1/noise-denom of WIN-RECT's area."
  [win-rect target-rect {:keys [overflowed rects]}]
  (if (or overflowed (not win-rect) (not target-rect)
          (not (pos? (:w win-rect 0))) (not (pos? (:h win-rect 0))))
    false
    (let [guard (padded-rect target-rect guard-margin)
          area (* (long (:w win-rect)) (long (:h win-rect)))]
      (loop [[r & more] rects dirty 0]
        (if-not r
          (<= (* dirty noise-denom) area)
          (cond
            (caret-rect? r) (recur more dirty)
            (rects-meet? guard r) false
            :else (recur more (+ dirty (* (long (max 0 (:w r 0))) (long (max 0 (:h r 0))))))))))))

(defn arm-agent-seat!
  "Arms the agent seat with TOKEN, biogate's for :cua.live_control. The answer
  has :refused, the reason, when segel does not take it."
  [socket token]
  (call-if-there socket 'segel.main/set-agent-seat! true token))

(defn disarm-agent-seat! [socket]
  (call-if-there socket 'segel.main/set-agent-seat! false))

(defn focus-window!
  "Focuses window ID directly in segel when supported."
  [socket win-id]
  (call-if-there socket 'segel.main/focus-window! win-id))

(defn- dispatch-form [{:keys [move click button scroll drag keys]}]
  (cond
    drag (let [{:keys [from to] btn :button} drag
               btn (or btn 272)]
           (list 'and
                 (list* 'segel.main/agent-pointer! from)
                 (list 'segel.main/agent-button! btn true)
                 (list* 'segel.main/agent-pointer! to)
                 (list 'segel.main/agent-button! btn false)))
    (and move click) (list 'and (list* 'segel.main/agent-pointer! move)
                           (list 'segel.main/agent-click! click))
    (and move scroll) (list 'and (list* 'segel.main/agent-pointer! move)
                            (list* 'segel.main/agent-scroll! scroll))
    move (list* 'segel.main/agent-pointer! move)
    click (list 'segel.main/agent-click! click)
    button (list* 'segel.main/agent-button! button)
    scroll (list* 'segel.main/agent-scroll! scroll)
    keys (list 'every? '(fn [[mods code]] (segel.main/agent-key! mods code)) (list 'quote (vec keys)))))

(defn act!
  "Runs one ACTION, {:move [x y]}, {:click button}, {:move [x y] :click button}
  or {:keys [[mods code] ...]}, through the agent seat, unless WINDOW's hash, or
  the whole frame's when WINDOW is nil, is no longer HASH. One eval, so nothing
  changes between the comparison and the input, and segel itself drops it once
  the person has touched anything.

  When ALLOW-REBASE is true on a window-scoped action with SINCE-SEQ, WIN-RECT
  and TARGET-RECT, a changed hash whose damage since SINCE-SEQ is purely
  off-target noise or a blinking caret rebases cleanly onto the fresh window
  hash. Answers :ok, :stale or :dropped."
  [socket {:keys [window hash since-seq win-rect target-rect allow-rebase]} action]
  (let [run-now (fn [expected]
                  (ctl socket
                       (list 'if (list 'not= expected (list :frame-hash (cons 'segel.main/frame-state (when window [window]))))
                             :stale
                             (list 'if (dispatch-form action) :ok :dropped))
                       false))
        first-try (run-now hash)]
    (if (and (= :stale first-try) allow-rebase window since-seq win-rect target-rect)
      (let [dmg (window-damage socket window since-seq)]
        (if (and (map? dmg) (not (:missing dmg)) (damage-noise-only? win-rect target-rect dmg))
          (let [fresh (:frame-hash (ctl socket (list 'segel.main/frame-state window)))]
            (if fresh (run-now fresh) :stale))
          :stale))
      first-try)))
