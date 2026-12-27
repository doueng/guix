(ns tern.pair
  (:require [clojure.string :as str]
            [tern.api :as t]
            [tern.pair.owner :as owner]
            [tern.reload :as reload]))

(defonce state
  (atom nil))

(defn info [] (tern.core/pair))

(defn attached? [] (some? (:conn @state)))

(defn rex-block [] (not-empty (System/getenv "REX_BLOCK")))

(defn kaj-pane [] (not-empty (System/getenv "KAJ_PANE")))

(defn available? [] (boolean (or (rex-block) (kaj-pane))))

(defn- rex!
  [& args]
  (apply t/sh "/" "rex" "--autostart=false" args))

(defn- kaj!
  [& args]
  (apply t/sh "/" "kaj" "ctl" args))

(defn- in-session [args]
  (if-let [s (not-empty (System/getenv "REX_SESSION"))] (into (vec args) ["-s" s]) args))

(defn- exe []
  (str (.toRealPath (.toPath (java.io.File. "/proc/self/exe")) (make-array java.nio.file.LinkOption 0))))

(defn label
  [rows owner]
  (str "tern-pair:" rows ":" owner))

(defn- json [s] (try ((requiring-resolve 'cheshire.core/parse-string) (str s)) (catch Throwable _ nil)))

(defn- leftovers
  [owner]
  (let [{:keys [exit out]} (apply rex! (in-session ["block" "ls" "--json"]))]
    (when (zero? exit)
      (for [b (get (json out) "blocks")
            :let [l (str (get b "label"))]
            :when (and (str/starts-with? l "tern-pair:") (str/ends-with? l (str ":" owner)))]
        (get b "block_id")))))

(defn- block-of
  [out]
  (first (get (json out) "block_ids")))

(defn- kaj-pane-of
  [out]
  (or (some-> (get (json out) "pane_id") str)
      (second (re-find #"\"pane_id\"\s*:\s*(\d+)" (str out)))))

(declare closed!)

(defn- serve!
  [l]
  (future
    (loop []
      (when-let [c (try (tern.core/pair-accept! l) (catch Throwable _ nil))]
        (when-let [old (:conn @state)] (when (not= old c) (try (tern.core/pair-detach! old) (catch Throwable _ nil))))
        (swap! state assoc :conn c)
        (some-> (:ready @state) (deliver true))
        (tern.core/wake!)
        (future (loop [] (when (and (= c (:conn @state)) (tern.core/pair-input!)) (recur))))
        (future (loop [] (if (tern.core/pair-conn! c) (recur) (t/post! #(closed! c)))))
        (when (= l (:listen @state)) (recur))))))

(defn start!
  [rows & [on-done owner]]
  (let [done (fn [ok] (when on-done (t/post! #(on-done ok))))]
    (cond
      (attached?) (done true)
      (or (:listen @state) (not (available?))) (done false)
      :else
      (let [backend (if (rex-block) :rex :kaj)
            path (str (reload/run-dir) "/pair-" (or (:pid @reload/me) (rand-int 1000000)) ".sock")
            _ (.mkdirs (java.io.File. (reload/run-dir)))
            l (tern.core/pair-listen! path)]
        (reset! state {:listen l :path path :rows rows :focused 0 :backend backend :owner owner :ready (promise)})
        (serve! l)
        (future
          (let [{:keys [exit out err]}
                (if (= :rex backend)
                  (do
                    (doseq [b (leftovers (rex-block))] (apply rex! (in-session ["block" "close" b])))
                    (apply rex! (concat (in-session ["split" "-b" (rex-block) "--split=below" "--ratio" "25" "--focus=false"
                                                     "--shell=none" "--label" (label rows (rex-block)) "--json"])
                                        ["--" (exe) "--attach" path])))
                  (kaj! "pair.open" (kaj-pane) (str rows) "--" (exe) "--attach" path))
                b (when (zero? exit)
                    (if (= :rex backend) (block-of out) (kaj-pane-of out)))]
            (if b
              (do (swap! state assoc :block b)
                  (loop [i 0]
                    (cond (attached?) (done true)
                          (< i 50) (do (Thread/sleep 100) (recur (inc i)))
                          :else (done false))))
              (do (some-> (:ready @state) (deliver false))
                  (t/post! #(t/error-message (str "pair: " (name backend) " split: " (str/trim (str err out)))))
                  (done false)))))))))

(defn start-sync!
  "start!, then waits up to TIMEOUT-MS for the pane, so that the next frame already draws on both; true when it is there."
  [rows owner timeout-ms]
  (start! rows nil owner)
  (some-> (:ready @state) (deref timeout-ms false))
  (attached?))

(defn- release!
  [{:keys [conn listen path]}]
  (tern.core/pair-detach! conn)
  (when listen (try (tern.core/pair-close! listen) (catch Throwable _ nil)))
  (when path (.delete (java.io.File. (str path)))))

(defn stop!
  []
  (when-let [st @state]
    (reset! state nil)
    (release! st)))

(defn- closed!
  [c]
  (when (= c (:conn @state))
    (let [owner (:owner @state)]
      (stop!)
      (t/run-hook :pair-closed owner))))

(defn want-rows!
  [rows]
  (let [{:keys [block backend] :as st} @state]
    (when (and block (not= rows (:rows st)))
      (swap! state assoc :rows rows)
      (if (= :kaj backend)
        (future (kaj! "pair.rows" block (str rows)))
        (future (apply rex! (in-session ["block" "rename" block (label rows (rex-block))])))))))

(defn sync!
  [who rows]
  (let [st @state]
    (case (owner/step (when st (or (:owner st) ::pair)) who rows)
      :stop (stop!)
      :start (start! rows nil who)
      :resize (want-rows! rows)
      nil)))

(defonce ^:private focusing (atom {:running false :wanted nil}))

(defn- focus-host! [{:keys [t backend pane]}]
  (tern.core/expect-focus! t)
  (if (= :kaj backend)
    (kaj! "pair.focus" pane)
    (apply rex! (in-session ["block" "focus" pane]))))

(defn one-at-a-time!
  "Runs F on V in the background. A V that comes while F runs waits, and only the newest one that waited runs: two calls at once could end in either order."
  [job f v]
  (let [[old] (swap-vals! job #(if (:running %) (assoc % :wanted [v]) (assoc % :running true)))]
    (when-not (:running old)
      (future
        (loop [v v]
          (try (f v) (catch Throwable e (t/post! #(t/error-message (str "pair: " (or (ex-message e) e))))))
          (let [[{[v' :as next] :wanted}] (swap-vals! job #(if (:wanted %) (assoc % :wanted nil) (assoc % :running false)))]
            (when next (recur v'))))))))

(defn- focus-pane!
  [t]
  (let [{:keys [block backend]} @state]
    (when-let [pane (if (zero? t) (if (= :kaj backend) (kaj-pane) (rex-block)) block)]
      (swap! state assoc :focused t)
      (tern.core/expect-focus! t)
      (one-at-a-time! focusing focus-host! {:t t :backend backend :pane pane}))))

(defn- first-window-on
  [t split]
  (let [on? (fn [w] (= t (if (>= (:y w) split) 1 0)))
        ws (filter on? (tern.core/windows))]
    (or (some #(when (= (:index %) (get-in @state [:last t])) %) ws) (first ws))))

(defn before-key!
  []
  (when (attached?)
    (when-let [{:keys [screen key-from split]} (info)]
      (swap! state assoc :focused key-from)
      (when (not= screen key-from)
        (when-let [w (first-window-on key-from split)]
          (tern.core/select-window! (:index w)))))))

(defn after-key!
  []
  (when (attached?)
    (when-let [{:keys [screen]} (info)]
      (swap! state assoc-in [:last screen] (tern.core/window))
      (when (not= screen (:focused @state))
        (focus-pane! screen)))))

(t/command! "pair" "Draw the screen's bottom windows in a Rex pane below this one (:pair ROWS)."
            #(start! (or (some-> t/*args* str/trim parse-long) 12)))
(t/command! "pair-stop" "Close the pair's pane: one terminal again." stop!)
