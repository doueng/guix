;; Runs inside `segel --headless-eval`; tab-focus-e2e.bb starts it and says what it checks.
(ns tab-move-scenario
  (:require [babashka.process :as p]
            [segel.core :as core]
            [segel.main :as vm]
            [segel.state :as state]
            [tab-harness :refer [b64 ctl focused-tag press! pump-until! ready? seed settle! start-kaj!
                                 tabs tag typed typist! win-of]]))

;; The model. :order the tabs left to right, :tab the one shown, :mode whether H and L alone
;; still move it, :typed how many keys each tab's program has read.

(def names [:a :b :c :d])
(def start {:order names :tab :d :mode false :typed (zipmap names (repeat 0))})

(defn place [m] (.indexOf ^java.util.List (:order m) (:tab m)))

(defn move
  "The tab N places right (left when negative), stopping at either end."
  [{:keys [order tab] :as m} n]
  (let [others (vec (remove #{tab} order))
        i (max 0 (min (count others) (+ (place m) n)))]
    (assoc m :mode true :order (vec (concat (take i others) [tab] (drop i others))))))

(defn next-state [{:keys [mode tab] :as m} op]
  (case op
    (:prefix-H :H) (if (or mode (= :prefix-H op)) (move m -1) (update-in m [:typed tab] inc))
    (:prefix-L :L) (if (or mode (= :prefix-L op)) (move m 1) (update-in m [:typed tab] inc))
    :prefix-HHH (move m -3)
    :LLL (move m 3)
    ;; The key that ends the mode is not typed.
    (:escape :k) (if mode (assoc m :mode false) (update-in m [:typed tab] inc))
    :wait (assoc m :mode false)
    :previous-tab (assoc m :tab (nth (:order m) (max 0 (dec (place m)))))))

(defn ops-from [m]
  (if (:mode m)
    [:H :H :H :L :L :L :LLL :escape :k :wait]
    [:prefix-H :prefix-L :prefix-HHH :H :L :k :previous-tab :previous-tab]))

(defn seen [walk]
  (set (for [[from op _] walk]
         [op (:mode from) (condp = (place from) 0 :first (dec (count names)) :last :middle)])))

(def must-reach
  (into #{[:H true :first] [:L true :last] [:prefix-H false :first] [:prefix-L false :last]}
        (for [op [:H :L]] [op true :middle])))

(def must-do
  "Each way out of the mode, the same keys outside it, and presses with no pause between."
  [[:escape true] [:k true] [:wait true] [:k false] [:H false] [:L false] [:prefix-HHH false] [:LLL true]])

(defn draw-walk [rnd]
  (loop [m start walk []]
    (if (= 40 (count walk))
      walk
      (let [ops (ops-from m)
            op (nth ops (.nextInt rnd (count ops)))
            m' (next-state m op)]
        (recur m' (conj walk [m op m']))))))

;; The model alone decides which walks are worth running, so aiming costs no real steps.
(def walk
  (let [rnd (java.util.Random. seed)]
    (first (filter (fn [w]
                     (let [s (seen w)]
                       (and (every? s must-reach)
                            (every? (set (map (partial take 2) s)) must-do))))
                   (repeatedly #(draw-walk rnd))))))

(def kaj (start-kaj!))

(defn bar
  "The windows of segel's tab bar, left to right."
  []
  (:members (first (:tab-bars (state/solve-active @vm/wm)))))

(defn setup! []
  (assert (pump-until! #(= 1 (count (tabs))) 10000) "kaj starts with a tab")
  (doseq [n (range 2 (inc (count names)))]
    (ctl "tab.new")
    (assert (pump-until! #(= n (count (tabs))) 5000) "another tab opens"))
  (let [panes (zipmap names (map :id (tabs)))]
    (doseq [[n pane] panes]
      (ctl "input" (str pane) (b64 (str "exec sh " (typist! n) "\r"))))
    (assert (pump-until! #(every? win-of (vals panes)) 5000) "segel has a window for every tab")
    (assert (pump-until! #(every? ready? names) 10000) "every tab's program reads keys")
    (assert (pump-until! #(= (map (comp win-of panes) names) (bar)) 5000) "the bar has every tab")
    (assert (pump-until! #(= (tag (:d panes)) (focused-tag)) 5000) "the last tab has the keyboard")
    (settle! 500)
    panes))

(defn shifted!
  "CODES with Shift held, as a keyboard sends them, and no pause between."
  [& codes]
  (core/inject-key! 0 42 true)
  (run! #(press! 1 %) codes)
  (core/inject-key! 1 42 false))

(defn prefix! [] (press! 4 57) (press! 0 20))

(defn act! [op]
  (case op
    :prefix-H (do (prefix!) (shifted! 35))
    :prefix-L (do (prefix!) (shifted! 38))
    :prefix-HHH (do (prefix!) (shifted! 35 35 35))
    :LLL (shifted! 38 38 38)
    :H (shifted! 35)
    :L (shifted! 38)
    :escape (press! 0 1)
    :k (press! 0 37)
    :wait (settle! (+ vm/leader-repeat-ms 50))
    :previous-tab (press! 4 51)))

(defn observed
  "What the model claims, read from Kaj, segel's tab bar, the keyboard focus and the panes."
  [panes]
  (let [by-pane (into {} (map (fn [[n pane]] [pane n])) panes)
        by-win (into {} (map (fn [[n pane]] [(win-of pane) n])) panes)
        by-tag (into {} (map (fn [[n pane]] [(tag pane) n])) panes)]
    {:order (mapv (comp by-pane :id) (tabs))
     :bar (mapv by-win (bar))
     :tab (by-tag (focused-tag))
     :panel (mapv first (:rows (:leader-panel @vm/ui-state)))
     :typed (into {} (map (juxt identity typed)) names)}))

(defn wanted [{:keys [order tab mode typed]}]
  {:order order :bar order :tab tab :panel (if mode ["H" "L"] []) :typed typed})

(defn step-fault
  "Do OP: nil when what shows matches model state TO, also a moment later, else both."
  [panes op to]
  (act! op)
  ;; The walk runs slower than a person, so only :wait lets the mode's time run out.
  (when (= :wait op) (vm/expire-leader!))
  (let [want (wanted to)
        same? #(= want (observed panes))]
    (pump-until! same? 10000)
    (settle! 100)
    (let [got (observed panes)]
      (when (not= want got) {:want want :got got}))))

(try
  (assert (nil? (:error-msg @vm/ui-state)) (str "init.clj loads: " (:error-msg @vm/ui-state)))
  (let [panes (setup!)
        ;; A fault leaves the tabs where the model does not have them, so the walk ends there.
        fault (first (keep-indexed (fn [i [_ op to]] (when-let [f (step-fault panes op to)] [i op f])) walk))]
    (println "steps:" (pr-str (frequencies (map second walk))))
    (println (if fault
               (str "TAB-MOVE-E2E FAILED step " (pr-str fault) " after " (pr-str (mapv second (take (first fault) walk))))
               (str "TAB-MOVE-E2E OK (" (count walk) " steps)"))))
  (catch Throwable e
    (println "TAB-MOVE-E2E FAILED:" (ex-message e))
    (println (ctl "status")))
  (finally
    (p/destroy-tree kaj)
    (pump-until! #(not (.isAlive (:proc kaj))) 5000)))
