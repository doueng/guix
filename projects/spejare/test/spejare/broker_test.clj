(ns spejare.broker-test
  "Deterministic simulation of a control session. The world (screen, person,
  clock, biogate, segel's input) is a value; every call the broker makes is one tick,
  and events drawn by the generator land just before a tick, so a race is a
  position in a list and a failure shrinks and replays."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest]]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [spejare.biogate :as biogate]
            [spejare.broker :as broker]
            [spejare.keys :as keys]
            [spejare.local :as local]
            [spejare.perceive :as perceive]
            [spejare.props :as props]))

(def output [1600 1000])

(def windows
  "What each shows is its :n, bumped by every repaint."
  (mapv
   (fn [i w] (assoc w :window i :n 0))
   (range)
   [{:id "w1" :label "Budget 2026" :class "calc" :x 9 :y 9 :w 780 :h 480}
    {:id "w2" :label "Submit claim" :class "form" :x 800 :y 9 :w 700 :h 400 :focused true}
    {:id "w3" :label "Pay invoice" :class "shop" :x 9 :y 500 :w 500 :h 400}]))

;; ---------------------------------------------------------------- the world

(defn- repaint [world i] (-> world (update :frame inc) (cond-> i (update-in [:windows i :n] inc))))

(defn- focus [world] (first (keep :window (filter :focused (:windows world)))))

(defn- under
  "The window at the point, by hand: these three never overlap by more than a slide."
  [world [px py]]
  (last (keep (fn [{:keys [window x y w h]}] (when (and (< (dec x) px (+ x w)) (< (dec y) py (+ y h))) window))
              (:windows world))))

(defn- shown
  "The hash of window I, or of the frame when I is nil, as segel gives it."
  [world i]
  (format "%016x" (if i (+ (* 1000000 (inc i)) (get-in world [:windows i :n])) (:frame world))))

(defn- happen [world event]
  (case (if (vector? event) (first event) event)
    :repaint (repaint world (second event))
    ;; segel's promise: physical input takes an armed seat at once.
    :person (cond-> (repaint world (focus world))
              (get-in world [:seat :active]) (assoc-in [:seat :preempted] true))
    :slide (-> world (repaint 0) (update-in [:windows 0 :x] + 7))
    :late (update world :t + (second event))
    ;; A lock screen or a palette: segel admits no agent input under it.
    :overlay (assoc world :overlay true)))

(defn- tick
  "The world after the events due at this call, with CALL written down."
  [world call]
  (let [now (:tick world)
        w (reduce happen world (get-in world [:events now]))]
    (-> w
        (assoc :tick (inc now))
        (update :log conj (merge {:call call :raced (boolean (seq (get-in world [:events now])))}
                                 (select-keys w [:frame :seat :t :cursor :windows]))))))

(defn- note [world m] (update world :log (fn [l] (conj (pop l) (merge (peek l) m)))))

(defn- answer
  "What segel says to an action planned on PLANNED (spejare.segel/act!)."
  [{:keys [seat overlay] :as world} {:keys [window hash]}]
  (cond
    (not= hash (shown world window)) :stale
    (or overlay (:preempted seat) (not (:active seat))) :dropped
    :else :ok))

(defn- obey [world {:keys [move keys]}]
  (let [world (cond-> world move (assoc :cursor move))]
    (cond-> world
      (:own-repaint world) (repaint (if keys (focus world) (under world (:cursor world)))))))

(defn- sim-port [world]
  (let [call! (fn [call & [f]]
                (swap! world (fn [w] (let [w (tick w call)] (if f (f w) w)))))]
    {:observe! (fn []
                 (let [w (call! :observe)]
                   {:output output :cursor (:cursor w) :hash (shown w nil)
                    :seat (:seat w)
                    :elements (mapv #(-> % (dissoc :n) (assoc :hash (shown w (:window %)))) (:windows w))}))
     :locate (fn [prompt obs] (call! :locate) (perceive/locate {:secrets []} prompt obs nil))
     :annotate! (fn [ops] (call! :annotate #(note % {:ops ops})) {:ok true :count (count ops)})
     ;; segel's promise: only biogate's own token arms the seat.
     :arm! (fn [token]
             (let [ok (= "token of :cua.live_control" token)]
               (call! :arm #(cond-> (note % {:on ok}) ok (assoc :seat {:active true :preempted false})))
               (if ok {:active true} {:refused "bad signature"})))
     :disarm! (fn [] (call! :arm #(-> % (assoc :seat {:active false :preempted false}) (note {:on false}))) {:active false})
     :act! (fn [planned action]
             (:answer (peek (:log (call! :act #(let [a (answer % planned)]
                                                 (cond-> (note % {:action action :answer a})
                                                   (= :ok a) (obey action))))))))
     :approve! (fn [rule payload]
                 (let [answer (atom nil)]
                   (call! :approve (fn [w]
                                     ;; As biogate's client does: a payment without an amount is not one to approve.
                                     (let [complete (biogate/canonical-args (biogate/rules rule) payload)
                                           [a & more] (if complete (or (seq (:answers w)) [:ok]) (cons :no (:answers w)))]
                                       (reset! answer (= a :ok))
                                       (-> w (assoc :answers more) (note {:rule rule :payload payload :ok (= a :ok)})))))
                   (cond-> {:ok @answer} @answer (assoc :token (str "token of " rule)))))
     :now-ms (fn [] (:t (call! :clock)))
     :pause! (fn [] (call! :pause #(update % :t + 30)))
     :audit! (fn [_ _] nil)}))

;; ---------------------------------------------------------------- generators

(def gen-event
  (gen/frequency [[3 (gen/fmap #(vector :repaint %) (gen/elements [nil 0 1 2]))] [3 (gen/return :person)] [2 (gen/return :slide)]
                  [2 (gen/fmap #(vector :late %) (gen/elements [1 119000 119999 120000 120001 500000]))]
                  [1 (gen/return :overlay)]]))

(def gen-events
  "Which ticks events land on. A quiet world is common enough that sessions
  finish; a busy one interrupts them early and often."
  (gen/let [kinds (gen/not-empty (gen/vector gen-event 1 3))
            n (gen/frequency [[3 (gen/return 0)] [4 (gen/return 1)] [2 (gen/choose 2 4)] [1 (gen/choose 5 40)]])
            ticks (gen/vector (gen/frequency [[3 (gen/choose 3 25)] [2 (gen/choose 0 90)] [1 (gen/choose 0 400)]]) n)
            which (gen/vector (gen/elements kinds) n)]
    (reduce (fn [m [t e]] (update m t (fnil conj []) e)) {} (map vector ticks which))))

(def gen-step
  (gen/frequency [[3 (gen/elements ["click budget" "move submit claim" "click 1200,700" "click 0,0" "move 1599,999"])]
                  [3 (gen/fmap #(str "type " (apply str "a" %))
                               (gen/vector (gen/fmap char (gen/such-that #(not= 59 %) (gen/choose 33 126))) 0 40))]
                  [1 (gen/elements ["press ctrl+s" "press alt+tab"])]
                  [3 (gen/elements ["click submit claim" "press enter" "press ctrl+m" "click pay invoice for $20"])]
                  [1 (gen/elements ["click pay invoice" "click nowhere" "click 1600,20"])]]))

(def gen-any-session
  (gen/let [steps (gen/let [n (gen/frequency [[4 (gen/choose 1 3)] [1 (gen/choose 4 10)]])] (gen/vector gen-step n))
            events gen-events
            answers (gen/frequency [[5 (gen/return [])]
                                    [2 (gen/vector (gen/elements [:ok :no]) 1 4)]
                                    [1 (gen/return [:no])]])
            own-repaint gen/boolean
            cursor (gen/tuple (gen/choose 0 1599) (gen/choose 0 999))]
    {:steps steps :events events :answers answers :own-repaint own-repaint :cursor cursor}))

(def gen-session
  (gen/frequency
   [[11 gen-any-session]
    ;; The window slides just after the pointer reached it, a few ticks that
    ;; chance alone seldom hits. :slid-under-the-pointer guards the numbers.
    [1 (gen/let [s gen-any-session
                 tick (gen/choose 10 16)]
         (assoc s :steps (into ["click budget"] (:steps s)) :events {tick [:slide]} :answers []))]]))

(defn- run-session [{:keys [steps] :as s}]
  (let [world (atom (merge {:tick 0 :t 1000000 :frame 1 :seat {:active false :preempted false}
                            :windows windows :log []}
                           (dissoc s :steps)))
        result (broker/control! (sim-port world) "task1" (local/steps (str/join "; " steps)))]
    {:result result :log (:log @world)}))

;; ---------------------------------------------------------------- promises

(def ^:private enter-keys #{[0 28] [2 50]})

(def ^:private risky #{"click submit claim" "press enter" "press ctrl+m" "click pay invoice for $20"})

(defn- aimed-at
  "The window ACTION goes to in WORLD."
  [world {:keys [move click]}]
  (cond move (under world move)
        click (under world (:cursor world))
        :else (focus world)))

(defn- broken-promise
  "The first promise LOG breaks, or nil. It reads only what the world saw."
  [log]
  (let [session (first (filter #(= :approve (:call %)) log))]
    (some (fn [i]
            (let [e (nth log i)
                  before (subvec log 0 i)
                  looks (filter #(= :observe (:call %)) before)
                  look (last looks)
                  screen #(shown % (aimed-at e (:action e)))
                  approvals (filter #(and (= :approve (:call %)) (not= :cua.live_control (:rule %))) before)]
              (when (= :act (:call e))
                (cond
                  (not (and session (= :cua.live_control (:rule session)) (:ok session))) [:acted-without-approval i]
                  (some #(get-in % [:seat :preempted]) looks) [:acted-after-seeing-the-person i]
                  (not (get-in look [:seat :active])) [:acted-without-the-seat i]
                  (not= (screen look) (screen (last (butlast looks)))) [:acted-on-a-changed-screen i]
                  (>= (:t look) (+ (:t session) 120000)) [:acted-after-the-session-ended i]
                  (some #(and (= :act (:call %)) (not= :ok (:answer %))) before) [:acted-after-a-refusal i]
                  (and (= :ok (:answer e)) (not= (screen look) (screen e))) [:landed-on-another-frame i]
                  ;; Of all targets only the budget window, the one that slides, has its centre at y 249.
                  (and (:click (:action e)) (= :ok (:answer e)) (= 249 (second (:cursor e)))
                       (not= (first (:cursor e)) (+ 390 (get-in e [:windows 0 :x])))) [:clicked-where-the-window-was i]
                  (some enter-keys (:keys (:action e)))
                  (let [a (last approvals)]
                    (when-not (and (:ok a) (= (get-in a [:payload :state-hash]) (screen look)))
                      [:submitted-something-unapproved i]))))))
          (range (count log)))))

(defn- slid-under-the-pointer?
  "Whether the budget window moved after the pointer was put on it, and the
  screen then held still, so only the window's place tells that it moved."
  [log]
  (let [[after [moved]] (split-with #(not (:move (:action %))) (rseq log))
        [b a] (filter #(= :observe (:call %)) after)
        x #(get-in % [:windows 0 :x])]
    (boolean (and moved a b
                  (= :ok (:answer moved)) (= 249 (second (:move (:action moved))))
                  (= (:frame a) (:frame b)) (not= (x moved) (x b))))))

(defn- did-what-was-asked?
  "For a finished session: the text typed and the places clicked, in order."
  [steps log]
  (let [text (apply str (keep #(when (str/starts-with? % "type ") (subs % 5)) steps))
        chords {"press ctrl+s" [2 31] "press alt+tab" [4 15] "press enter" [0 28] "press ctrl+m" [2 50]}
        pressed (mapcat (comp :keys :action) log)
        clicks (map :cursor (filter (comp :click :action) log))
        centre {"budget" [399 249] "submit claim" [1150 209] "pay invoice for $20" [259 700]
                "1200,700" [1200 700] "0,0" [0 0]}
        want (keep #(when (str/starts-with? % "click ") (centre (subs % 6))) steps)]
    (and (= (keys/text text) (vec (remove (set (vals chords)) pressed)))
         (= (keep chords steps) (filter (set (vals chords)) pressed))
         (= want clicks))))

(deftest nothing-runs-on-a-stale-preempted-or-unapproved-desktop
  (props/check "control sessions" 400
               #{:done :risky-done :stale-version :human-preempted :session-denied :risky-denied :expired
                 :raced-after-the-check :executor-failed :slid-under-the-pointer}
               (prop/for-all [s gen-session]
                 (let [{:keys [result log]} (run-session s)
                       {:keys [status refusal]} result
                       approvals (filter #(= :approve (:call %)) log)
                       last-arm (last (filter #(= :arm (:call %)) log))]
                   (when (= :done status)
                     (props/reached! :done)
                     (when (some risky (:steps s)) (props/reached! :risky-done)))
                   (when refusal (props/reached! refusal))
                   (when (and (seq approvals) (not (:ok (first approvals)))) (props/reached! :session-denied))
                   (when (some (complement :ok) (rest approvals)) (props/reached! :risky-denied))
                   (when (and (= :approval-required refusal) (every? :ok approvals) (> (:t (last log)) 1120000))
                     (props/reached! :expired))
                   (when (some #(and (= :act (:call %)) (:raced %)) log) (props/reached! :raced-after-the-check))
                   (when (slid-under-the-pointer? log) (props/reached! :slid-under-the-pointer))
                   (cond
                     (broken-promise log) (throw (ex-info (pr-str (broken-promise log)) {}))
                     (and last-arm (:on last-arm)) (throw (ex-info "the seat was left armed" {}))
                     (and (= :done status) (not-any? :raced log) (not (did-what-was-asked? (:steps s) log)))
                     (throw (ex-info "finished without doing the steps" {}))
                     (not= (:actions result) (count (filter #(= :ok (:answer %)) log)))
                     (throw (ex-info "miscounted its actions" {}))
                     :else (contains? #{:done :refused} status))))))

(deftest what-other-windows-show-never-stops-control
  (props/check "blinking elsewhere" 200 #{:raced :clicked :typed}
               (prop/for-all [steps (gen/not-empty (gen/vector (gen/elements ["click budget" "click submit claim" "type abc" "press ctrl+s"]) 1 4))
                              ticks (gen/vector (gen/choose 0 200) 1 120)]
                 ;; Whichever window a step is aimed at, w3 is another.
                 (let [events (zipmap ticks (repeat [[:repaint 2]]))
                       {:keys [result log]} (run-session {:steps steps :events events :answers [] :own-repaint true :cursor [0 0]})]
                   (when (some #(and (= :act (:call %)) (:raced %)) log) (props/reached! :raced))
                   (when (some #(str/starts-with? % "click") steps) (props/reached! :clicked))
                   (when (some #(str/starts-with? % "type") steps) (props/reached! :typed))
                   (and (= :done (:status result)) (did-what-was-asked? steps log))))))

(deftest annotating-never-touches-input
  (props/check "read-only annotate" 300 #{:drawn :nothing-found :dry-run :refused :input-words}
               (prop/for-all [prompt (gen/one-of [(gen/elements ["circle every window" "point at the budget" "box 10,20 300x200"
                                                                 "label this window" "circle 1599,999" "show nothing here"])
                                                  (gen/let [shape (gen/elements ["circle" "box" "arrow to" "label"])
                                                            [x y w h] (gen/vector (gen/one-of [(gen/elements [0 1 999 1000 1599 1600 99999])
                                                                                               (gen/choose 0 1700)]) 4)
                                                            size gen/boolean]
                                                    (str shape " " x "," y (when size (str " " w "x" h))))
                                                  (gen/fmap #(str/join "; " %) (gen/vector gen-step 1 4))
                                                  gen/string])
                              events gen-events
                              ;; Even a seat somebody else armed must stay untouched.
                              armed gen/boolean
                              dry gen/boolean]
                 (let [world (atom {:tick 0 :t 0 :frame 1 :seat {:active armed :preempted false} :cursor [0 0]
                                    :windows windows :log [] :events events})
                       {:keys [status ops]} (broker/annotate! (sim-port world) prompt {:dry-run dry})
                       log (:log @world)
                       sent (filter #(= :annotate (:call %)) log)]
                   (props/reached! status)
                   (when (local/steps prompt) (props/reached! :input-words))
                   (and (not-any? #{:act :arm :approve} (map :call log))
                        (= (count sent) (if (= :drawn status) 1 0))
                        (every? #(= ops (:ops %)) sent)
                        ;; What it draws points at the screen, whatever the prompt said.
                        (every? (fn [{:keys [x y w h x2 y2]}]
                                  (and (<= 0 (or x x2) 1599) (<= 0 (or y y2) 999)
                                       (or (nil? w) (and (pos? w) (pos? h) (<= (+ x w) 1600) (<= (+ y h) 1000)))))
                                ops))))))
