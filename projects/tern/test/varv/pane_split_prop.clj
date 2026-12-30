(require '[clojure.string :as str] '[tern.api :as t] '[tern.main] '[tern.default] '[tern.mod.org]
         '[clojure.test.check :as tc] '[clojure.test.check.generators :as gen] '[clojure.test.check.properties :as prop])
(load-file "src/clj/tern/varv/view.clj")
(load-file "src/clj/tern/mod/varv.clj")
(require '[tern.mod.varv :as varv])
(tern.default/init!)
(t/modules! :org)
(varv/bind-keys!)

;; Promise: varv asks Kaj for a pane of its own at the bottom only while the
;; screen really is stacked there, so the three columns are never cut across;
;; and the Router gives back the layout it was opened from.
;; Replay: PROP_SEED=<seed>. Soak: PROPS_SCALE=20.

(def thread {:id "T1" :title "one" :asks []})
;; The varv controller is another process: these are its answers.
(alter-var-root #'varv/listen! (constantly (fn [])))
(alter-var-root #'varv/refresh! (constantly (fn [& _])))
(alter-var-root #'varv/read-transcript!
                (constantly (fn [name tr]
                              (swap! varv/transcripts assoc name (assoc tr :msgs []))
                              (varv/show! name "a transcript" "org" :wrap true :glass true))))
(swap! varv/inbox assoc :loaded? true :selected "T1" :threads-by-id {"T1" thread}
       :sections {:badge 1 :sections [{:section :you :threads [thread]}]})

(defn stacked! []
  (varv/close-transcript!)
  (t/ex! "only")
  (swap! varv/inbox assoc :view :split)
  (varv/layout-split!)
  (varv/redraw!))

(defn outline! []
  (swap! varv/inbox assoc :view :outline)
  (t/run-command "varv-inbox"))

(defn step! [[op n]]
  (case op
    :columns (t/run-command "varv-agent-page")
    :stacked (stacked!)
    :outline (outline!)
    :router (t/run-command "varv-router")
    :leave (when-let [w (varv/window-of varv/router-buf)]
             (tern.core/select-window! (:index w))
             (t/run-command "varv-transcript-quit"))
    :write (when-not (varv/window-of varv/router-buf)
             (varv/compose! {:kind :note :thread "T1"})
             (t/keys! "<Esc>"))
    :focus (let [ws (tern.core/windows)] (tern.core/select-window! (:index (nth ws (mod n (count ws))))))))

(defn model [{:keys [base router] :as m} [op]]
  (case op
    (:columns :stacked :outline) {:base op :router false}
    :router (assoc m :router true)
    :leave (assoc m :router false)
    m))

(defn full-width-cut? []
  (let [ws (tern.core/windows)
        cols (second (tern.core/size))]
    (boolean (some #(and (pos? (:y %)) (zero? (:x %)) (= cols (:w %))) ws))))

(defn columns? []
  (let [[m l d] (map varv/window-of [varv/map-buf varv/list-buf varv/thread-buf])]
    (boolean (and m l d (< (:x m) (:x l) (:x d)) (= (:y m) (:y l) (:y d))))))

(def reached (atom {}))
(defn reach! [k] (swap! reached update k (fnil inc 0)))

(defn problem [before {:keys [base router]} [op]]
  (let [rows (varv/pane-rows)
        want? (or router (= :stacked base))]
    (reach! (if router [:router base] base))
    (when (and (= :leave op) (:router before)) (reach! [:left-router base]))
    (when (= :write op) (reach! [:write base]))
    (cond (not= want? (boolean rows)) [:pane rows :want want?]
          (and rows (not (full-width-cut?))) [:pane-without-a-stack rows]
          (and (= :columns base) (not router) (not (columns?))) [:columns-gone (tern.core/windows)])))

(defn run-case [ops]
  (stacked!)
  (loop [m {:base :stacked :router false} [op & more] (seq ops)]
    (when op
      (step! op)
      (let [m' (model m op)]
        (if-let [p (problem m m' op)] {:op op :model m' :problem p} (recur m' more))))))

(def gen-ops
  (gen/let [weights (gen/vector (gen/choose 1 6) 7)
            size (gen/elements [3 12 30])
            ops (gen/vector (gen/tuple (gen/frequency (mapv (fn [w op] [w (gen/return op)]) weights
                                                            [:columns :stacked :outline :router :leave :write :focus]))
                                       (gen/choose 0 5))
                            1 size)]
    ops))

(let [seed (or (some-> (System/getenv "PROP_SEED") parse-long) (System/currentTimeMillis))
      n (* 500 (or (some-> (System/getenv "PROPS_SCALE") parse-long) 1))
      r (tc/quick-check n (prop/for-all [ops gen-ops] (nil? (run-case ops))) :seed seed)
      small (first (get-in r [:shrunk :smallest]))
      missed (remove @reached [:columns :stacked :outline [:router :columns] [:router :stacked] [:router :outline]
                               [:left-router :columns] [:left-router :stacked] [:left-router :outline]
                               [:write :columns] [:write :stacked]])]
  (cond (not (:pass? r)) (println "FAIL varv pane split: PROP_SEED=" seed (pr-str small) (pr-str (when small (run-case small))) (pr-str (:result r)))
        (seq missed) (println "FAIL varv pane split never reached" (pr-str missed) "PROP_SEED=" seed)
        :else (println "varv pane split:" n "runs, seed" seed (pr-str @reached)))
  (System/exit (if (and (:pass? r) (empty? missed)) 0 1)))
