(require '[clojure.string :as str] '[tern.api :as t] '[tern.main] '[tern.default] '[tern.mod.org])
(load-file "src/clj/tern/varv/md.clj")
(load-file "src/clj/tern/varv/view.clj")
(load-file "src/clj/tern/mod/varv.clj")
(require '[tern.mod.varv :as varv])
(tern.default/init!)
(t/modules! :org)
(varv/bind-keys!)
(t/add-hook! :after-command ::varv/follow varv/follow-list!)

(def fails (atom []))
(def passes (atom 0))
(defn check [what ok & [info]]
  (if ok (swap! passes inc) (swap! fails conj [what info])))
(defn press [s] (doseq [k (t/parse-keys s)] (tern.main/handle-key k)))
(defn buf-text [name]
  (varv/in-window (varv/window-of name) #(tern.core/text 0 (tern.core/buf-len))))
(defn list-line [] (varv/cursor-line varv/list-buf))
(defn settle []
  (loop [quiet 0 n 0]
    (when (and (< quiet 5) (< n 250))
      (Thread/sleep 10)
      (let [q @t/inbox]
        (if (seq q)
          (do (reset! t/inbox clojure.lang.PersistentQueue/EMPTY)
              (doseq [f q] (f))
              (recur 0 (inc n)))
          (recur (inc quiet) (inc n)))))))
(defn drain-once []
  (let [q @t/inbox]
    (when (seq q)
      (reset! t/inbox clojure.lang.PersistentQueue/EMPTY)
      (doseq [f q] (f)))))

(def ids ["T1" "T2" "T3" "T4" "T5"])
(def stamps (atom (into {} (for [id ids] [id "2026-12-18T17:00:00Z"]))))
(def read-set (atom #{}))
(def fetch-gate (atom nil))
(def detail-gate (atom {}))
(def detail-calls (atom []))
(def detail-text (atom (into {} (for [id ids] [id (str "Report for **" id "** with `code-" id "`")]))))

(defn make-sections []
  (let [mk (fn [id]
             {:id id :title (str "Thread " id) :status :done :execution :done
              :worker (str "W" (subs id 1)) :final-from (str "W" (subs id 1))
              :milestone-seq 1 :read-seq (if (@read-set id) 1 0)
              :updated-at (get @stamps id)})]
    {:sections (vec (remove #(empty? (:threads %))
                            [{:section :new :threads (vec (for [id ids :when (not (@read-set id))] (mk id)))}
                             {:section :quiet :threads (vec (for [id ids :when (@read-set id)] (mk id)))}]))}))

(alter-var-root #'varv/fetch
                (constantly (fn []
                              (when-let [g @fetch-gate] @g)
                              {:sections (make-sections) :header "Inbox" :lines nil})))
(alter-var-root #'varv/fetch-detail
                (constantly (fn [id]
                              (swap! detail-calls conj id)
                              (when-let [g (get @detail-gate id)] @g)
                              {:id id :final (get @detail-text id) :final-from (str "W" (subs id 1))
                               :progress [(str "   12-18 17:00  finished  " id " done")]})))
(alter-var-root #'varv/tell-selection! (constantly (fn [])))
; test-hygiene: ok, a real fold default, less one heading
(alter-var-root #'tern.varv.view/default-folds (fn [f] (fn [lines split?] (set (remove #(str/ends-with? % "/History") (f lines split?))))))
(def real-pane varv/pane)
(alter-var-root #'varv/pane (constantly (fn [s] (case s
                                                  read! (fn [ts r] (swap! read-set (if r into #(apply disj %1 %2)) ts))
                                                  (real-pane s)))))

(varv/layout-split!)
(varv/redraw!)
(check "startup shows Loading… placeholder in thread pane"
       (= "Loading…" (buf-text varv/thread-buf)) (buf-text varv/thread-buf))
(check "startup shows Loading… placeholder in list pane"
       (= "Loading…" (buf-text varv/list-buf)) (buf-text varv/list-buf))

(let [g (promise)]
  (reset! detail-gate {"T1" g "T2" (promise)})
  (varv/refresh!)
  (loop [i 0]
    (when (and (< i 100) (not= "T1" (:selected @varv/inbox)))
      (Thread/sleep 10) (drain-once) (recur (inc i))))
  (let [txt (buf-text varv/thread-buf)]
    (check "T1 is selected and drawn immediately" (and (= "T1" (:selected @varv/inbox)) (str/includes? txt "T1 Thread T1")) txt)
    (check "T1 keeps a placeholder under Last message while detail loads"
           (str/includes? txt "** Last message from W1\n   …") txt)
    (check "T1 keeps a placeholder under History while detail loads"
           (str/includes? txt "** History  loading\n   …") txt))
  (deliver g true)
  (deliver (get @detail-gate "T2") true)
  (reset! detail-gate {})
  (settle)
  (let [txt (buf-text varv/thread-buf)]
    (check "once detail lands, placeholder becomes rendered Markdown"
           (and (str/includes? txt "Report for *T1* with ~code-T1~")
                (str/includes? txt "finished  T1 done"))
           txt)))

(let [before (count @detail-calls)]
  (press "j")
  (let [txt (buf-text varv/thread-buf)]
    (check "j to prefetched T2 shows T2 full detail immediately (0ms)"
           (and (= "T2" (:selected @varv/inbox))
                (= 1 (list-line))
                (str/includes? txt "Report for *T2* with ~code-T2~")
                (str/includes? txt "finished  T2 done"))
           [(:selected @varv/inbox) (list-line) txt])
    (check "prefetch avoided fetching T2 again"
           (not-any? #{"T2"} (drop before @detail-calls))
           (drop before @detail-calls)))
  (settle))

(varv/select! "T1")
(settle)
(let [fg (promise)
      dg4 (promise)]
  (reset! fetch-gate fg)
  (reset! detail-gate {"T4" dg4})
  (varv/refresh!)
  (Thread/sleep 30)
  (varv/select! "T4")
  (let [mid (buf-text varv/thread-buf)]
    (check "switching to uncached T4 immediately clears T1 and shows T4 placeholder"
           (and (str/includes? mid "T4 Thread T4")
                (str/includes? mid "** Last message from W4\n   …")
                (not (str/includes? mid "Report for *T1*")))
           mid))
  (reset! fetch-gate nil)
  (deliver fg true)
  (loop [i 0]
    (when (and (< i 80) (not= :idle @@#'varv/refreshing))
      (Thread/sleep 10) (drain-once) (recur (inc i))))
  (let [after-refresh (buf-text varv/thread-buf)]
    (check "slow refresh for T1 keeps T4 selected and list cursor on T4"
           (and (= "T4" (:selected @varv/inbox)) (= 3 (list-line)))
           [(:selected @varv/inbox) (list-line)])
    (check "slow refresh for T1 NEVER attaches T1's progress or detail to T4"
           (and (not (str/includes? after-refresh "T1 done"))
                (not (str/includes? after-refresh "Report for *T1*"))
                (str/includes? after-refresh "T4 Thread T4"))
           after-refresh))
  (reset! detail-gate {})
  (deliver dg4 true)
  (settle)
  (let [final-txt (buf-text varv/thread-buf)]
    (check "T4 then shows T4's own detail and progress"
           (and (str/includes? final-txt "Report for *T4* with ~code-T4~")
                (str/includes? final-txt "finished  T4 done"))
           final-txt)))

(let [fg (promise)]
  (reset! fetch-gate fg)
  (varv/refresh!)
  (Thread/sleep 20)
  (press "g g")
  (check "gg immediately moves selection to T1 without waiting for timer"
         (and (= 0 (list-line)) (= "T1" (:selected @varv/inbox)))
         [(list-line) (:selected @varv/inbox)])
  (reset! fetch-gate nil)
  (deliver fg true)
  (settle)
  (check "refresh landing after gg keeps selection on T1"
         (and (= 0 (list-line)) (= "T1" (:selected @varv/inbox)))
         [(list-line) (:selected @varv/inbox)]))

(reset! read-set #{})
(varv/refresh!)
(settle)
(varv/select! "T1")
(settle)
(let [fg (promise)]
  (reset! fetch-gate fg)
  (press "r")
  (Thread/sleep 40)
  (drain-once)
  (varv/select! "T4")
  (reset! fetch-gate nil)
  (deliver fg true)
  (settle)
  (check "moving to T4 after pressing r on T1 keeps T4 selected (no anchor yank)"
         (= "T4" (:selected @varv/inbox) (:thread (varv/here)))
         [(:selected @varv/inbox) (:thread (varv/here))]))

(reset! read-set #{})
(varv/refresh!)
(settle)
(varv/select! "T1")
(settle)
(let [dg (promise)]
  (swap! stamps assoc "T1" "2026-12-18T17:05:00Z")
  (swap! detail-text assoc "T1" "Updated report for **T1**")
  (reset! detail-gate {"T1" dg})
  (varv/select! "T2")
  (settle)
  (reset! detail-gate {})
  (deliver dg true)
  (varv/refresh!)
  (settle)
  (let [dg2 (promise)]
    (reset! detail-gate {"T1" dg2})
    (varv/select! "T1")
    (let [mid (buf-text varv/thread-buf)]
      (check "stale cached T1 keeps prior detail visible while refetching (no flicker to …)"
             (str/includes? mid "Report for *T1*") mid))
    (reset! detail-gate {})
    (deliver dg2 true)
    (settle)
    (let [after (buf-text varv/thread-buf)]
      (check "refetched T1 replaces stale text with updated report"
             (str/includes? after "Updated report for *T1*") after))))

(if (seq @fails)
  (do (println "FAIL" (pr-str @fails)) (System/exit 1))
  (do (println "varv inbox sync:" @passes "checks pass") (System/exit 0)))
