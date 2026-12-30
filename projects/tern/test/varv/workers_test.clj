(require '[clojure.string :as str] '[tern.api :as t] '[tern.main] '[tern.default] '[tern.mod.org])
(load-file "src/clj/tern/varv/md.clj")
(load-file "src/clj/tern/varv/view.clj")
(load-file "src/clj/tern/mod/varv.clj")
(require '[tern.mod.varv :as varv])
(tern.default/init!)
(t/modules! :org)
(varv/bind-keys!)
(def fails (atom []))
(def passes (atom 0))
(defn check [what ok & [info]]
  (if ok (swap! passes inc) (swap! fails conj [what info])))
(defn press [s] (doseq [k (t/parse-keys s)] (tern.main/handle-key k)))

(def dir (str (java.nio.file.Files/createTempDirectory "varv-workers" (make-array java.nio.file.attribute.FileAttribute 0))))
(doseq [w ["W3" "W9" "W12"]]
  (let [d (java.io.File. (str dir "/super-" w))]
    (.mkdirs d)
    (spit (java.io.File. d "messages.jsonl") (str "{\"role\":\"assistant\",\"content\":\"I am " w "\"}\n"))))
(alter-var-root #'varv/conversations-dir (constantly (fn [] dir)))

(def running (atom nil))
(def queued (atom false))
(defn worker [id state day] {:id id :thread "T7" :generation 1 :state state :conversation (str "super-" id)
                             :started-at (+ 1796860800000 (* day 86400000))})
(defn thread-record []
  {:id "T7" :title "glass" :worker @running :history (vec (remove #{@running} ["W3" "W9" "W12"]))
   :workers (cond-> [(worker "W9" :done 1) (worker "W12" (if @running :working :done) 2) (worker "W3" :done 0)
                     {:id "W5" :thread "T7" :generation 1 :state :cancelled :conversation nil}]
              @queued (conj {:id "W13" :thread "T7" :generation 1 :state :queued :conversation nil}))})
(alter-var-root #'varv/call! (constantly (fn [{:keys [command]}] (case command :thread (thread-record) nil))))
(alter-var-root #'varv/fetch (constantly (fn [] {:sections {:sections [{:section :working :threads [(assoc (dissoc (thread-record) :workers) :milestone-seq 1 :read-seq 1)]}]} :header "Inbox" :lines []})))
(alter-var-root #'varv/fetch-progress (constantly (fn [_] [])))
(alter-var-root #'varv/pane (let [real varv/pane] (constantly (fn [s] (if (= 'read! s) (fn [& _]) (real s))))))

(defn settle
  []
  (loop [quiet 0 n 0]
    (when (and (< quiet 5) (< n 200))
      (Thread/sleep 10)
      (let [q @t/inbox]
        (if (seq q)
          (do (reset! t/inbox clojure.lang.PersistentQueue/EMPTY)
              (doseq [f q] (f))
              (recur 0 (inc n)))
          (recur (inc quiet) (inc n)))))))

(defn buf [] (:name (t/buffer)))
(defn clip [s n] (subs s 0 (min n (count s))))
(defn details [] (varv/in-window (varv/window-of varv/thread-buf) #(tern.core/text 0 (tern.core/buf-len))))
(defn text [] (tern.core/text 0 (tern.core/buf-len)))
(defn shows [w]
  (and (= varv/transcript-buf (buf)) (varv/window-of varv/list-buf) (nil? (varv/handle-of varv/compose-buf))
       (str/includes? (text) (str "I am " w))))
(defn transcripts [] (set (filter #(str/starts-with? % "*varv T7 ") (map :name (tern.core/buffers)))))

(defn open-inbox! []
  (varv/layout-split!)
  (varv/redraw!)
  (varv/refresh!)
  (settle)
  (varv/goto-line! varv/list-buf 0)
  (varv/follow-list!)
  (settle))

(open-inbox!)
(check "the details name the latest Worker" (str/includes? (details) "** Worker  W12") (details))
(press "RET")
(settle)
(check "Enter opens the latest Worker, W12" (shows "W12") [(buf) (clip (text) 300)])
(check "the header lists the Workers in order, W12 marked"
       (re-find #"Workers  W3 done \w+ \d+ · W5 cancelled · W9 done \w+ \d+ · \[W12\] done \w+ \d+$" (second (str/split-lines (text))))
       (second (str/split-lines (text))))

(doseq [w ["W9" "W3"]]
  (press "[ w") (settle)
  (check (str "[w steps back to " w ", past W5 with no transcript") (shows w) [(buf) (clip (text) 200)])
  (check "no screen of the Worker's own" (empty? (transcripts)) (transcripts)))
(press "[ w") (settle)
(check "[w on the first stays there" (shows "W3") (buf))
(doseq [w ["W9" "W12"]]
  (press "] w") (settle)
  (check (str "]w steps on to " w) (shows w) [(buf) (clip (text) 200)]))
(press "] w") (settle)
(check "]w on the latest stays there" (shows "W12") (buf))
(check "the help lists [w and ]w in a dismissible popup"
       (do (t/run-command "varv-inbox-help")
           (let [ls (:lines @t/modal-popup)
                 ok (and (some #(str/includes? % "[ w") ls)
                         (some #(str/includes? % "] w") ls))]
             (press "<escape>")
             (and ok (nil? @t/modal-popup)))))

(reset! queued true)
(open-inbox!)
(press "RET")
(settle)
(check "Enter passes over the queued W13 to W12" (shows "W12") (buf))

(reset! running "W12")
(open-inbox!)
(check "the details name the running Worker" (str/includes? (details) "** Worker  W12") (details))
(press "RET")
(settle)
(check "Enter opens the running Worker, W12, not the queued W13" (shows "W12") (buf))
(press "] w") (settle)
(check "]w to a queued Worker says so and stays" (shows "W12") (buf))
(reset! running nil)
(press "g r") (settle)
(check "gr fetches the Workers again: W12 now done" (and (shows "W12") (str/includes? (text) "[W12] done")) (clip (text) 300))

(press "q") (settle)
(check "q gives the pane back to the details, over the list"
       (and (varv/window-of varv/thread-buf) (varv/window-of varv/list-buf) (nil? (varv/handle-of varv/transcript-buf)))
       (mapv :name (tern.core/buffers)))

(def gates (atom {}))
(defn gated [k f] (when-let [p (get @gates k)] (deref p 5000 nil)) (f))
(alter-var-root #'varv/call! (constantly (fn [{:keys [command args]}]
                                           (when (= [:thread "T7"] [command (:id args)]) (gated :worker thread-record)))))
(alter-var-root #'varv/fetch
                (constantly
                 (fn []
                   (gated :inbox
                          (fn []
                            {:sections {:sections [{:section :working :threads [{:id "T8" :title "other" :milestone-seq 1 :read-seq 1}
                                                                                (assoc (dissoc (thread-record) :workers) :milestone-seq 1 :read-seq 1)]}]}
                             :header "Inbox" :lines ["* WORKING T8 other" "beta" "* WORKING T7 glass" "alpha"]})))))

(defn on-thread! [id]
  (swap! varv/inbox dissoc :jump)
  (varv/goto! id nil)
  (settle))
(defn worker-open? []
  (and (= varv/transcript-buf (buf)) (nil? (varv/handle-of varv/compose-buf)) (str/includes? (text) "I am W12")))

(doseq [start ["T7" "T8"], held [:inbox :worker], moved (if (= :worker held) [false true] [false])
        :let [at [:split start held moved]]]
  (reset! gates {})
  (t/run-command "varv-inbox")
  (settle)
  (on-thread! start)
  (check "the cursor starts on the thread asked for" (= start (:thread (varv/here))) [at (varv/here)])
  (reset! gates {held (promise)})
  (varv/open-view! "worker T7")
  (settle)
  (check "a held Worker answer opens nothing yet" (= (= :inbox held) (worker-open?)) [at (buf)])
  (when moved (on-thread! "T8"))
  (deliver (get @gates held) true)
  (settle)
  (check "the view opens the Worker it names, unless the person has moved on" (= (not moved) (worker-open?)) [at (buf) (clip (text) 200)])
  (when-not moved
    (press "q") (settle)
    (check "q goes back to the Worker's thread" (= "T7" (:thread (varv/here))) [at (buf) (varv/here)])))

(if (seq @fails)
  (do (println "FAIL" (pr-str @fails)) (System/exit 1))
  (do (println "varv workers:" @passes "checks pass") (System/exit 0)))
