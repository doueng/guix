(load-file "test/patience.clj")

(ns idle-mbt
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str]
            [segel.core :as core]
            [segel.default :as defaults]
            [segel.main :as vm]
            [segel.patience :as patience]))

(def client-bin (or (System/getenv "PRESENCE_CLIENT") "build/presence_client"))
(def itf-dir (or (System/getenv "IDLE_ITF_DIR") "build/idle-itf"))
(def tick-ms (parse-long (or (System/getenv "IDLE_TICK_MS") "500")))
(def max-tick-ms (* 8 tick-ms))

(alter-var-root #'defaults/spawn! (constantly (fn [& _] nil)))
(def env {"WAYLAND_DISPLAY" (core/socket-name) "SEGEL_SOCKET" (core/ipc-path)})
(def clients (atom {}))

(defn drain! []
  (doseq [{:keys [rdr lines]} (vals @clients)]
    (while (.ready rdr) (swap! lines conj (.readLine rdr)))))

(defn step! []
  (doseq [ev (core/step! 2)] (vm/handle-event! ev))
  (drain!))

(defn now-ms [] (System/currentTimeMillis))

(defn pump-until! [t] (loop [] (step!) (when (< (now-ms) t) (recur))))

(defn wait-line! [c line] (patience/until step! #(some #{line} @(:lines c))))

(def counter (atom 0))

(defn spawn! [w]
  (let [title (str "idle-mbt-" w "-" (swap! counter inc))
        proc (p/process [client-bin title] {:extra-env env :err :inherit})
        out (java.io.BufferedWriter. (java.io.OutputStreamWriter. (:in proc)))
        c {:proc proc :title title :lines (atom [])
           :rdr (java.io.BufferedReader. (java.io.InputStreamReader. (:out proc)))
           :send! (fn [s] (.write out (str s "\n")) (.flush out))}]
    (swap! clients assoc w c)
    (when-not (wait-line! c "ready")
      (println "idle mbt: client" w "never drew") (System/exit 1))
    (patience/until step! (fn [] (some #(= title (:title %)) (vm/windows))))
    c))

(defn quit-all!
  "Close every client and wait until segel has let their windows go."
  []
  (let [titles (set (map :title (vals @clients)))]
    (doseq [c (vals @clients)] ((:send! c) "quit") (p/destroy (:proc c)))
    (reset! clients {})
    (patience/until step! (fn [] (not-any? #(titles (:title %)) (vm/windows))))))

(defn win-id [w]
  (let [t (:title (@clients w))]
    (some #(when (= t (:title %)) (:id %)) (vm/windows))))

(defn itf [v]
  (cond (map? v) (cond (contains? v "#bigint") (parse-long (v "#bigint"))
                       (contains? v "#map") (into {} (for [[k x] (v "#map")] [(itf k) (itf x)]))
                       (contains? v "#set") (set (map itf (v "#set")))
                       (contains? v "#tup") (mapv itf (v "#tup"))
                       (contains? v "tag") (when (= "Some" (v "tag")) (itf (v "value")))
                       :else (into {} (for [[k x] v] [(keyword k) (itf x)])))
        (vector? v) (mapv itf v)
        :else v))

(defn read-trace [f]
  (mapv itf (get (json/parse-string (slurp (str f))) "states")))

(defn observed-idle
  "Client 1's notifications: {k idle?} from its last idled/resumed lines."
  []
  (reduce (fn [m line]
            (if-let [[_ ev k] (re-matches #"(idled|resumed) (\d+)" line)]
              (assoc m (parse-long k) (= ev "idled"))
              m))
          {0 false 1 false 2 false}
          @(:lines (@clients 1))))

(defn model-idle [s] (into {} (for [[k n] (:notes s)] [k (:idle n)])))

(defn sync!
  "Wait until client C has handled all sent to it so far, and segel's answers."
  [c]
  (let [n (swap! counter inc)]
    ((:send! c) (str "sync " n))
    (wait-line! c (str "synced " n))))

(def lag (atom 0))
(defn due! [t] (swap! lag max (- (now-ms) t)))

(defn act! [s]
  (let [{:keys [w k]} (:mbt::nondetPicks s)]
    (case (:mbt::actionTaken s)
      "input" (do ((:send! (@clients 1)) "move") (sync! (@clients 1)))
      "inhibit" ((:send! (@clients w)) "inhibit")
      "uninhibit" ((:send! (@clients w)) "uninhibit")
      "switchWs" (vm/switch-workspace! k)
      "moveWin" (vm/move-window-to-workspace! (win-id w) k)
      nil)))

(defn run-trace [states tick-ms]
  (reset! lag 0)
  (quit-all!)
  (vm/switch-workspace! 1)
  (let [c1 (spawn! 1) c2 (spawn! 2)]
    (vm/move-window-to-workspace! (win-id 1) 1)
    (vm/move-window-to-workspace! (win-id 2) 2)
    (vm/switch-workspace! 1)
    (patience/for-ms step! 300)
    (sync! c2)
    (doseq [[k n] (:notes (first states))]
      ((:send! c1) (str "notify " k " " (* tick-ms (:timeout n)) " " (if (:obeys n) 1 0))))
    (sync! c1)
    (let [t0 (now-ms)
          check (fn [s i]
                  (let [t (+ t0 (* tick-ms (inc (:now s))) (- (quot tick-ms 4)))]
                    (pump-until! t)
                    (sync! c1)
                    (due! t))
                  (let [o (observed-idle) m (model-idle s)]
                    (when (not= o m) {:at i :now (:now s) :model m :observed o})))]
      (loop [i 1 prev (first states)]
        (if (>= i (count states))
          (check prev (dec i))
          (let [s (states i)]
            (if (= "tick" (:mbt::actionTaken s))
              (or (check prev (dec i))
                  (do (pump-until! (+ t0 (* tick-ms (:now s))))
                      (recur (inc i) s)))
              (do (act! s)
                  (let [_ (patience/until step! #(= (:inhibited (core/idle-state)) (:inhibited s)))
                        st (core/idle-state)]
                    (due! (+ t0 (* tick-ms (:now s))))
                    (if (not= (:inhibited st) (:inhibited s))
                      {:at i :now (:now s) :model-inhibited (:inhibited s) :segel st}
                      (recur (inc i) s)))))))))))

(defn judge
  "Where segel and the model part on STATES, or nil."
  [f states]
  (loop [tick tick-ms]
    (let [bad (run-trace states tick)]
      (if (and bad (>= @lag (quot tick 4)) (< tick max-tick-ms))
        (do (println "  late" (fs/file-name f) "by" @lag "ms at tick" tick "ms, again at" (* 2 tick) (pr-str bad))
            (recur (* 2 tick)))
        bad))))

(defn describe [states]
  (mapv (fn [s] (let [{:keys [w k]} (:mbt::nondetPicks s)]
                  (str (:mbt::actionTaken s) (when w (str " w" w)) (when (#{"switchWs" "moveWin"} (:mbt::actionTaken s)) (str " ws" k)))))
        states))

(def files (sort (map str (fs/glob itf-dir (or (System/getenv "IDLE_ONLY") "*.itf.json")))))
(when (empty? files) (println "idle mbt: no traces in" itf-dir) (System/exit 1))
(println "idle mbt:" (count files) "traces, tick" tick-ms "ms")
(let [all-states (mapcat read-trace files)
      seen {:idle (some #(some :idle (vals (:notes %))) all-states)
            :inhibited (some :inhibited all-states)
            :hidden-inhibitor (some #(and (seq (:inhibitors %)) (not (:inhibited %))) all-states)
            :input-idle-while-inhibited (some #(and (:inhibited %) (:idle ((:notes %) 1))) all-states)}]
  (when-not (every? val seen)
    (println "idle mbt: the traces miss" (pr-str (keep #(when-not (val %) (key %)) seen)))
    (System/exit 1)))
(def failures
  (vec (keep (fn [f]
               (let [states (read-trace f)
                     bad (judge f states)]
                 (when bad
                   (println "  FAIL" (fs/file-name f) (pr-str bad))
                   (println "       actions:" (pr-str (describe states)))
                   (println "       client 1:" (pr-str (filterv #(re-find #"idled|resumed" %) @(:lines (@clients 1)))))
                   f)))
             files)))
(quit-all!)
(step!)
(if (empty? failures)
  (println "  ok   segel's idle notifications follow the Quint model" (str "(" (count files) " traces)"))
  (do (println "idle mbt: FAILED" (count failures) "of" (count files)) (System/exit 1)))
