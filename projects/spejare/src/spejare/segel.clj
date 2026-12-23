(ns spejare.segel
  "The compositor side of the broker, over segel ctl (its Clojure socket).
  Forms are printed data: a label from a model travels as a quoted string and
  can never become code."
  (:require [clojure.edn :as edn]
            [spejare.redact :as redact]
            [spejare.wire :as wire]))

;; segel answers in one frame; one that takes this long is stuck.
(def ^:private timeout-ms 5000)

(defn ctl
  "Evaluates FORM in the segel at SOCKET. Throws when segel is unreachable or
  answers an error."
  [socket form]
  (let [reply (try
                (wire/ask socket (pr-str form) timeout-ms)
                (catch java.io.IOException e
                  (throw (ex-info (str "no segel at " socket ": " (ex-message e)) {:error :unavailable}))))
        value (try (edn/read-string reply)
                   (catch Exception _
                     (throw (ex-info "segel's answer is not EDN" {:error :unavailable}))))]
    (if (and (map? value) (:error value))
      (throw (ex-info (str "segel: " (:error value)) {:error :unavailable}))
      value)))

(def ^:private observe-form
  "One eval, so the frame hash, the seat and the layout belong together.
  resolve, because an older segel lacks some of these."
  '(let [st (deref segel.main/wm)
         call (fn [s] (when-let [f (resolve s)] (f)))]
     {:output (:output st)
      :focused (:focused st)
      :display (segel.core/socket-name)
      :cursor (segel.core/cursor-pos)
      :frame (call 'segel.main/frame-state)
      :seat (call 'segel.main/agent-seat-state)
      :windows (mapv (fn [r] (merge (select-keys (get (:windows st) (:id r)) [:title :class])
                                    (select-keys r [:id :x :y :w :h])))
                     (:windows (segel.state/solve-active st)))}))

(defn observation
  "What the broker works from, out of segel's answer: the windows that show as
  :elements with scrubbed labels, and the frame hash and seat, nil when this
  segel has none."
  [secrets {:keys [output focused display cursor frame seat windows]}]
  {:output (mapv long output)
   :display display
   :cursor (mapv long cursor)
   :hash (:frame-hash frame)
   :seat seat
   :elements (vec (for [{:keys [id title class x y w h]} windows]
                    {:id (str "w" id)
                     :label (redact/scrub secrets title)
                     :class (redact/scrub secrets class)
                     :focused (= id focused)
                     :x (long x) :y (long y) :w (long w) :h (long h)}))})

(defn observe [socket secrets]
  (observation secrets (ctl socket observe-form)))

(defn- call-if-there
  "Calls segel.main's NAME with ARGS, or answers {:missing NAME} when this
  segel build has no such function."
  [socket name & args]
  (let [v (ctl socket (list 'if-let ['f (list 'resolve (list 'quote name))]
                            (cons 'f (map #(list 'quote %) args))
                            :spejare/missing))]
    (if (= :spejare/missing v) {:missing name} v)))

(defn set-annotations! [socket ops]
  (call-if-there socket 'segel.main/set-annotations! (vec ops)))

(defn clear-annotations! [socket]
  (call-if-there socket 'segel.main/clear-annotations!))

(defn set-agent-seat! [socket active]
  (call-if-there socket 'segel.main/set-agent-seat! active))

(defn act!
  "Runs one ACTION, {:move [x y]}, {:click button} or {:keys [[mods code] ...]},
  through the agent seat, unless the frame is no longer PLANNED-HASH. One eval,
  so nothing changes between the comparison and the input, and segel itself
  drops it once the person has touched anything. Answers :ok, :stale or
  :dropped."
  [socket planned-hash {:keys [move click keys]}]
  (ctl socket
       (list 'if (list 'not= planned-hash '(:frame-hash (segel.main/frame-state)))
             :stale
             (list 'if (cond
                         move (list* 'segel.main/agent-pointer! move)
                         click (list 'segel.main/agent-click! click)
                         keys (list 'every? '(fn [[mods code]] (segel.main/agent-key! mods code)) (list 'quote (vec keys))))
                   :ok
                   :dropped))))
