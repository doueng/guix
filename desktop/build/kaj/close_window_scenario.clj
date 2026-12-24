;; Runs inside `segel --headless-eval`; close-window-e2e.bb starts it and says what it checks.
(ns close-window-scenario
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [segel.core :as core]
            [segel.main :as vm]))

(def tmp (System/getenv "CLOSE_WINDOW_TMP"))
(def seed (parse-long (System/getenv "CLOSE_WINDOW_SEED")))
(def kaj-bin (System/getenv "KAJ_BIN"))
(def env {"WAYLAND_DISPLAY" (core/socket-name) "SEGEL_SOCKET" (core/ipc-path) "KAJ_SHELL" "/bin/sh" "SHELL" "/bin/sh"})
(def rnd (java.util.Random. seed))
(defn draw [n] (.nextInt rnd n))

(defn pump-until! [pred ms]
  (let [deadline (+ (System/currentTimeMillis) ms)]
    (loop []
      (doseq [ev (core/step! 5)] (vm/handle-event! ev))
      (or (pred) (if (< (System/currentTimeMillis) deadline) (recur) false)))))

(defn settle! [ms] (pump-until! (constantly false) ms))
(defn must! [ok what] (when-not ok (throw (ex-info what {}))) ok)

(defn ctl [& args]
  (let [pr (p/process (into [kaj-bin "ctl"] args) {:extra-env env :out :string :err :string})]
    (pump-until! #(not (.isAlive (:proc pr))) 5000)
    (str/trim (:out @pr))))

(defn tabs [] (:tabs (try (json/parse-string (ctl "status") true) (catch Exception _ nil))))
(defn classes [] (set (map :class (vm/windows))))
(defn of-class [c] (some #(when (= c (:class %)) (:id %)) (vm/windows)))
(defn win-of [pane] (some #(when (= (str "kaj-pane-" pane) (:tag %)) (:id %)) (vm/windows)))

(def kaj-class "dev.engstrand.KajPane")
;; A window of the kaj server's that is in no tab, as Emacs and the popup have.
(def tabless "org.example.Tabless")
(def others ["google-chrome" "org.example.Plain" tabless])

(def clients (atom []))
(defn open-other! [c]
  (when-not (of-class c)
    (if (= c tabless)
      (ctl "window.new" "--class" c "--" "sleep" "600")
      (swap! clients conj (p/process ["foot" "--config=/dev/null" (str "--app-id=" c) "sleep" "600"]
                                     {:extra-env env :out (str tmp "/foot.log") :err (str tmp "/foot.log")})))
    (must! (pump-until! #(of-class c) 10000) (str c " opens"))))

(defn shell-pids [] (map parse-long (re-seq #"\d+" (str/join " " (map (comp slurp str) (fs/glob tmp "pid-*"))))))
(defn alive?
  "Whether PID still runs. Kaj leaves the programs of closed tabs as zombies, which have ended."
  [pid]
  (let [stat (try (slurp (str "/proc/" pid "/stat")) (catch java.io.IOException _ nil))]
    (boolean (and stat (not (re-find #"\) Z " stat))))))

(defn open-kaj!
  "N tabs, the last one a pair when PAIR?; each program leaves its pid behind. The first
  is a working agent, which Kaj's own close-tab refuses to close."
  [n pair?]
  (doseq [f (fs/glob tmp "pid-*")] (fs/delete f))
  (doseq [i (range n)]
    (ctl "tab.new" "--" "sh" "-c" (str (when (zero? i) "printf '\\033]7501;working\\007'; ") "echo $$ > " tmp "/pid-" i "; exec sleep 600")))
  (must! (pump-until! #(let [ts (tabs)] (and (= n (count ts)) (= 2 (:guard (first ts))))) 5000) (str n " tabs open, the first a working agent"))
  (when pair?
    (spit (str tmp "/pair.sh") (str "echo $$ > " tmp "/pid-pair; exec sleep 600\n"))
    (ctl "pair.open" (str (:id (last (tabs)))) "8" "sh" (str tmp "/pair.sh")))
  (let [want (cond-> n pair? inc)
        ids (fn [] (let [ts (tabs)] (cond-> (mapv :id ts) pair? (conj (:pair_id (last ts))))))]
    (must! (pump-until! #(= want (count (filter win-of (ids))) (count (shell-pids))) 5000) "every pane has a window and a program")
    (settle! 300)
    (ids)))

(defn focus! [id]
  (vm/focus! id)
  (must! (pump-until! #(= id (vm/focused)) 2000) (str "window " id " gets the keyboard"))
  (settle! 100))

(defn alt-w! []
  (core/inject-key! 4 17 true)
  (core/inject-key! 4 17 false))

(def targets [:chrome :plain :tabless :tab :pair])

(defn round
  "Alt+W on TARGET with N Kaj tabs open: what went wrong, or nil."
  [target n]
  (doseq [c others] (open-other! c))
  (let [pair? (or (= :pair target) (zero? (draw 2)))
        panes (open-kaj! n pair?)
        kaj? (contains? #{:tab :pair} target)
        gone (case target :chrome "google-chrome" :plain "org.example.Plain" :tabless tabless kaj-class)
        pids (shell-pids)
        want (disj (conj (set others) kaj-class) gone)
        kaj-wins #(count (filter (fn [w] (= kaj-class (:class w))) (vm/windows)))]
    (focus! (case target
              :tab (win-of (nth panes (draw n)))
              :pair (win-of (peek panes))
              (of-class gone)))
    (alt-w!)
    (pump-until! #(= want (classes)) 3000)
    ;; Long enough for a window that should have stayed to go.
    (settle! 400)
    (let [fault (cond
                  (not= want (classes)) (str "windows left: " (pr-str (sort (classes))) ", Kaj panes " (kaj-wins))
                  (and kaj? (not (pump-until! #(not-any? alive? pids) 5000))) "a Kaj shell outlived its window"
                  (and kaj? (seq (tabs))) "kaj kept a tab"
                  (and (not kaj?) (not= (count panes) (kaj-wins))) "a Kaj pane closed too"
                  (and (not kaj?) (not-every? alive? pids)) "a Kaj shell ended")]
      (doseq [t (tabs)] (ctl "tab.close" (str (:id t)) "--force"))
      (must! (pump-until! #(zero? (kaj-wins)) 5000) "the round's tabs close")
      fault)))

(def kaj (p/process [kaj-bin "server" "--empty"] {:extra-env env :out (str tmp "/kaj.log") :err (str tmp "/kaj.log")}))

(try
  (must! (nil? (:error-msg @vm/ui-state)) (str "init.clj loads: " (:error-msg @vm/ui-state)))
  (must! (pump-until! #(str/includes? (ctl "status") "\"ok\":true") 10000) "kaj answers")
  (let [plan (concat (for [t targets] [t (+ 2 (draw 3))])
                     (repeatedly 5 #(vector (nth targets (draw (count targets))) (inc (draw 4)))))
        faults (doall (for [[target n] plan
                            :let [fault (round target n)]]
                        (do (println (if fault "FAIL" "PASS") "Alt+W on" (name target) "with" n "Kaj tabs" (str (when fault (str "- " fault))))
                            fault)))]
    ;; The next Cmd+Return or Cmd+B asks the same server for a tab.
    (ctl "focus")
    (must! (pump-until! #(= kaj-class (get-in @vm/wm [:windows (vm/focused) :class])) 5000) "Kaj opens again after its window closed")
    (println (if (every? nil? faults) "CLOSE-WINDOW-E2E OK" "CLOSE-WINDOW-E2E FAILED")))
  (catch Throwable e
    (println "CLOSE-WINDOW-E2E FAILED:" (ex-message e))
    (println (ctl "status")))
  (finally
    (doseq [c @clients] (p/destroy-tree c))
    (p/destroy-tree kaj)
    (pump-until! #(not (.isAlive (:proc kaj))) 5000)))
