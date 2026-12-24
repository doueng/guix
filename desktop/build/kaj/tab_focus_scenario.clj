;; Runs inside `segel --headless-eval`; tab-focus-e2e.bb starts it and says what it checks.
(ns tab-focus-scenario
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [segel.core :as core]
            [segel.main :as vm]
            [segel.state :as state]))

(def tmp (System/getenv "TAB_FOCUS_TMP"))
(def seed (parse-long (System/getenv "TAB_FOCUS_SEED")))
(def kaj-bin (System/getenv "KAJ_BIN"))
(def env {"WAYLAND_DISPLAY" (core/socket-name) "SEGEL_SOCKET" (core/ipc-path) "KAJ_SHELL" "/bin/sh" "SHELL" "/bin/sh"})

(defn pump-until! [pred ms]
  (let [deadline (+ (System/currentTimeMillis) ms)]
    (loop []
      (doseq [ev (core/step! 5)] (vm/handle-event! ev))
      (or (pred) (if (< (System/currentTimeMillis) deadline) (recur) false)))))

(defn settle! [ms] (pump-until! (constantly false) ms))

(defn ctl [& args]
  (let [pr (p/process (into [kaj-bin "ctl"] args) {:extra-env env :out :string :err :string})]
    (pump-until! #(not (.isAlive (:proc pr))) 5000)
    (str/trim (:out @pr))))

(defn tabs [] (try (:tabs (json/parse-string (ctl "status") true)) (catch Exception _ nil)))
(defn tag [pane] (str "kaj-pane-" pane))
(defn win-of [pane] (some (fn [w] (when (= (tag pane) (:tag w)) (:id w))) (vm/windows)))
(defn focused-tag [] (:tag (get (:windows @vm/wm) (vm/focused))))
(defn press! [mods code]
  (core/inject-key! mods code true)
  (core/inject-key! mods code false))
(defn typed [pane] (let [f (str tmp "/typed-" (name pane))] (if (fs/exists? f) (count (slurp f)) 0)))

;; The model. :at what shows, :tab Kaj's active tab, :pane the Inbox pane that last had the keyboard.

(def start {:at :inbox :tab :inbox :pane :list})

(defn show [m tab] (assoc m :at tab :tab tab))

(defn next-state [m op]
  (case op
    :to-list (assoc (show m :inbox) :pane :list)
    :to-thread (assoc (show m :inbox) :pane :thread)
    :chrome (assoc m :at :chrome)
    ;; From another app these come back to Kaj's active tab, whichever it is.
    :cmd-e (show m (if (= :chrome (:at m)) (:tab m) :inbox))
    ;; A click on a tab in the bar.
    :click-shell (show m :shell)
    :click-inbox (show m :inbox)
    :cmd-return (show m (if (= :chrome (:at m)) (:tab m) :shell))
    ;; Two tabs, and the steps stop at either end.
    (:ctrl-1 :leader-prev :alt-comma) (show m :shell)
    (:ctrl-2 :leader-next :alt-dot) (show m :inbox)))

(defn keyboard [m] (case (:at m) :chrome nil :shell :shell (:pane m)))

(defn ops-from [m]
  (cond-> [:cmd-e :cmd-return :to-list :to-thread]
    (= :chrome (:at m)) (into [:cmd-e :cmd-e])
    (not= :chrome (:at m)) (into [:click-shell :click-inbox :chrome :chrome :ctrl-1 :ctrl-2 :leader-prev :leader-next :alt-comma :alt-dot])))

(defn returns [walk]
  (set (for [[from op to] walk
             :when (and (not= :inbox (:at from)) (= :list (keyboard to)) (not= :to-list op))]
         [op (:at from)])))

(defn leaves-list [walk]
  (set (for [[from op to] walk :when (and (= :list (keyboard from)) (= :shell (:at to)))] op)))

(def must-reach #{[:cmd-e :chrome] [:cmd-e :shell] [:ctrl-2 :shell] [:leader-next :shell] [:alt-dot :shell] [:click-inbox :shell]})

(defn draw-walk [rnd]
  (loop [m start walk []]
    (if (= 40 (count walk))
      walk
      (let [ops (ops-from m)
            op (nth ops (.nextInt rnd (count ops)))
            m' (next-state m op)]
        (recur m' (conj walk [m op m']))))))

;; The model alone decides which walks reach every way back, so aiming costs no real steps.
(def walk
  (let [rnd (java.util.Random. seed)]
    (first (filter #(and (every? (returns %) must-reach) (every? (leaves-list %) [:leader-prev :alt-comma])) (repeatedly #(draw-walk rnd))))))

(def kaj (p/process [kaj-bin "server"] {:extra-env env :out (str tmp "/kaj.log") :err (str tmp "/kaj.log")}))

(defn b64 [s] (.encodeToString (java.util.Base64/getEncoder) (.getBytes ^String s)))

(defn typist! [pane]
  (let [f (str tmp "/" (name pane) ".sh")]
    (spit f (str "stty raw -echo; exec cat >> " tmp "/typed-" (name pane) "\n"))
    (spit (str tmp "/typed-" (name pane)) "")
    f))

(defn setup! []
  (assert (pump-until! #(= 1 (count (tabs))) 10000) "kaj starts with a tab")
  (let [shell (:id (first (tabs)))
        _ (ctl "input" (str shell) (b64 (str "exec sh " (typist! :shell) "\r")))
        _ (ctl "tab.new")
        _ (assert (pump-until! #(= 2 (count (tabs))) 5000) "a second tab opens")
        thread (:id (second (tabs)))
        _ (ctl "input" (str thread) (b64 (str "exec sh " (typist! :thread) "\r")))
        _ (ctl "pair.open" (str thread) "8" "sh" (typist! :list))
        _ (assert (pump-until! #(pos? (or (:pair_id (second (tabs))) 0)) 5000) "the pair pane opens")
        panes {:shell shell :thread thread :list (:pair_id (second (tabs)))}]
    (assert (pump-until! #(every? win-of (vals panes)) 5000) "segel has a window for every pane")
    (ctl "pair.focus" (str (:list panes)))
    (assert (pump-until! #(= (tag (:list panes)) (focused-tag)) 5000) "the list gets the keyboard")
    (settle! 500)
    panes))

(defn leader-tab!
  "Alt+Space, t, then the key with evdev CODE (h 35, l 38)."
  [code]
  (doseq [[mods k] [[4 57] [0 20] [0 code]]]
    (press! mods k)
    (settle! 60)))

(defn- tab-pill-center
  "Center [x y] of the tab-bar pill for window MID in the current solved layout."
  [mid]
  (some (fn [{:keys [x y w h members]}]
          (let [idx (.indexOf ^java.util.List (vec members) mid)]
            (when (>= idx 0)
              (let [n (max 1 (count members))
                    gap 6
                    pill-w (max 20 (/ (double (- w (* gap (dec n)))) n))]
                [(+ x (* idx (+ pill-w gap)) (/ pill-w 2.0))
                 (+ y (/ (double h) 2.0))]))))
        (:tab-bars (state/solve-active @vm/wm))))

(defn click-tab!
  "Click the bar's entry for the tab whose own window is PANE's via real pointer injection."
  [panes pane]
  (let [mid (win-of (panes pane))
        [x y] (tab-pill-center mid)]
    (assert (and x y) (str "no tab bar pill found for " pane " (win " mid ")"))
    (core/inject-pointer! x y)
    (core/inject-button! 272 true)
    (core/inject-button! 272 false)))

(defn act! [panes op]
  (case op
    :to-list (ctl "pair.focus" (str (:list panes)))
    :to-thread (ctl "pair.focus" (str (:thread panes)))
    :chrome (press! 8 22)
    :cmd-e (press! 8 18)
    :click-shell (click-tab! panes :shell)
    :click-inbox (click-tab! panes :thread)
    :cmd-return (press! 8 28)
    :ctrl-1 (press! 2 2)
    :ctrl-2 (press! 2 3)
    :leader-prev (leader-tab! 35)
    :leader-next (leader-tab! 38)
    :alt-comma (press! 4 51)
    :alt-dot (press! 4 52)))

(defn step-fault
  "Do OP and type k: nil when the pane the model names got it, else what happened."
  [panes op want]
  (act! panes op)
  (pump-until! #(= (some-> want panes tag) (focused-tag)) 2000)
  (settle! 150)
  (if (nil? want)
    (when-let [t (focused-tag)] (str t " kept the focus"))
    (let [before (into {} (map (juxt identity typed)) (keys panes))
          got (fn [] (first (filter #(< (before %) (typed %)) (keys panes))))]
      (press! 0 37)
      (pump-until! got 2000)
      (when (not= want (got)) (str "k went to " (or (got) "no pane") ", not " want)))))

(def faults (atom []))
(try
  (assert (nil? (:error-msg @vm/ui-state)) (str "init.clj loads: " (:error-msg @vm/ui-state)))
  (let [panes (setup!)]
    (doseq [[i [from op to]] (map-indexed vector walk)]
      (when-let [fault (step-fault panes op (keyboard to))]
        (swap! faults conj [op (:at from) fault])
        (println (str "FAIL step " i " " op " from " (:at from) ": " fault))
        ;; Put the keyboard where the model has it, so each later fault is its own.
        (when-let [want (keyboard to)]
          (ctl "pair.focus" (str (panes want)))
          (settle! 300)))))
  (println "ways back to the list:" (pr-str (sort (map vec (returns walk)))))
  (println (if (empty? @faults)
             (str "TAB-FOCUS-E2E OK (" (count walk) " steps)")
             (str "TAB-FOCUS-E2E FAILED " (pr-str (frequencies @faults)))))
  (catch Throwable e
    (println "TAB-FOCUS-E2E FAILED:" (ex-message e))
    (println (ctl "status")))
  (finally
    (p/destroy-tree kaj)
    (pump-until! #(not (.isAlive (:proc kaj))) 5000)))
