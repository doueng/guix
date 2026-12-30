(require '[clojure.string :as str] '[tern.api :as t] '[tern.main] '[tern.default] '[tern.mod.org])
(load-file "src/clj/tern/varv/view.clj")
(load-file "src/clj/tern/mod/varv.clj")
(require '[tern.mod.varv :as varv])
(tern.default/init!)
(t/modules! :org)
(varv/bind-keys!)
(t/every! ::varv/follow 150 #(do (varv/follow-list!) (varv/tell-selection!) (varv/rewrap!)))
(def fails (atom []))
(def passes (atom 0))
(defn check [what ok & [info]]
  (if ok (swap! passes inc) (swap! fails conj [what info])))

(def errors (atom []))
(def real-error t/error-message)
(alter-var-root #'t/error-message (constantly (fn [& xs] (swap! errors conj (str/join " " xs)) (apply real-error xs))))
(defn deadline-errors [] (filter #(str/includes? % "deadline") @errors))

(def w552 (str/split-lines (slurp "test/varv/w552.md")))
(def ids (vec (for [i (range 500)] (str "T" (+ 1000 i)))))
(def lines (vec (mapcat (fn [id] (into [(str "* WAITING " id " a thread") "  W1 working" "** Last message from W1"]
                                       (map #(str "   " %) w552)))
                        ids)))
(def sections {:sections [{:section :waiting :threads (vec (for [id ids] {:id id :title (str "thread " id)}))}]})
(def mode (atom :ok))
(defn controller! []
  (case @mode
    :ok nil
    :slow (Thread/sleep 3000)
    :stopped (throw (ex-info "connection refused" {}))))
(alter-var-root #'varv/fetch (constantly (fn [] (controller!) {:sections sections :header "Inbox"})))
(alter-var-root #'varv/fetch-detail (constantly (fn [id] (controller!) {:id id :final (str/join "\n" w552) :final-from "W1" :progress []})))
(alter-var-root #'varv/tell-selection! (constantly (fn [])))

(defn ms [f] (let [t0 (System/nanoTime)] (f) (/ (- (System/nanoTime) t0) 1e6)))
(defn tick!
  []
  (swap! t/timers assoc-in [::varv/follow :next] 0)
  (ms #(#'tern.main/run-timers!)))
(defn posted! []
  (let [q @t/inbox]
    (reset! t/inbox clojure.lang.PersistentQueue/EMPTY)
    (doseq [f q] (try (f) (catch Throwable e (t/error-message (ex-message e)))))))
(defn run-loop!
  [ms-total]
  (let [end (+ (System/currentTimeMillis) ms-total)]
    (loop [worst 0]
      (if (< (System/currentTimeMillis) end)
        (let [t (tick!)] (posted!) (Thread/sleep 10) (recur (max worst t)))
        worst))))
(defn press [s] (doseq [k (t/parse-keys s)] (tern.main/handle-key k)))

(varv/layout-split!)
(varv/redraw!)
(varv/refresh!)
(run-loop! 3000)
(check "the Inbox loaded" (:loaded? @varv/inbox) (:loaded? @varv/inbox))
(check "it is wrapped to the window" (= (varv/text-cols) (:cols @varv/inbox)) [(varv/text-cols) (:cols @varv/inbox)])

(doseq [cols [70 100 61]]
  (reset! errors [])
  (swap! varv/inbox assoc :cols cols)
  (let [worst (run-loop! 2500)]
    (check (str "after a width change from " cols ", no tick reaches the deadline") (empty? (deadline-errors)) @errors)
    (check (str "after a width change from " cols ", each tick stays under 100 ms") (< worst 100) worst)
    (check (str "after a width change from " cols ", the text wraps to the window again")
           (and (= (varv/text-cols) (:cols @varv/inbox)) (not (:wrapping @varv/inbox))) (select-keys @varv/inbox [:cols :wrapping]))))

(reset! errors [])
(varv/goto-line! varv/list-buf 1)
(doseq [_ (range 8)] (press "j") (run-loop! 200))
(check "j through the list hits no deadline" (empty? (deadline-errors)) @errors)
(check "the thread under the cursor shows" (= (:thread (varv/here)) (:selected @varv/inbox)) [(:thread (varv/here)) (:selected @varv/inbox)])

(doseq [m [:slow :stopped]]
  (reset! mode m)
  (reset! errors [])
  (swap! varv/inbox assoc :cols 77)
  (varv/refresh!)
  (doseq [_ (range 4)] (press "j"))
  (let [worst (run-loop! 4000)]
    (check (str "varv " (name m) ": no deadline") (empty? (deadline-errors)) @errors)
    (check (str "varv " (name m) ": each tick stays under 100 ms") (< worst 100) worst)
    (check (str "varv " (name m) ": the wrap still lands") (= (varv/text-cols) (:cols @varv/inbox)) (:cols @varv/inbox))))
(reset! mode :ok)

(if (seq @fails)
  (do (println "FAIL" (pr-str @fails)) (System/exit 1))
  (do (println "varv follow deadline:" @passes "checks pass") (System/exit 0)))
