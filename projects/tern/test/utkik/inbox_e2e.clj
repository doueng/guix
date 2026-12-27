(require '[clojure.string :as str] '[tern.api :as t] '[tern.main] '[tern.default] '[tern.mod.org]
         '[tern.mod.utkik :as u] '[tern.utkik.client :as client])
(tern.default/init!)
(t/modules! :org :utkik)
(u/bind-keys!)
(def fails (atom []))
(def passes (atom 0))
(defn check [what ok & [info]]
  (if ok (swap! passes inc) (swap! fails conj [what info]))
  (println (if ok "ok  " "FAIL") what))
(defn press [s] (doseq [k (t/parse-keys s)] (tern.main/handle-key k)))

(def posted
  (java.util.concurrent.LinkedBlockingQueue.))
(add-watch t/inbox ::posted (fn [_ _ _ q] (when (seq q) (.offer posted true))))

(defn settle
  ([] (settle 150))
  ([quiet-ms]
   (loop [n 0]
     (let [q @t/inbox]
       (if (seq q)
         (do (reset! t/inbox clojure.lang.PersistentQueue/EMPTY)
             (doseq [f q] (f))
             (when (< n 3000) (recur (inc n))))
         (when (and (< n 3000) (.poll posted quiet-ms java.util.concurrent.TimeUnit/MILLISECONDS))
           (recur (inc n))))))))

(defn until [pred]
  (loop [n 0] (settle 50) (cond (pred) true (> n 100) false :else (recur (inc n)))))

(defn lines [name]
  (when-let [w (u/window-of name)]
    (u/in-window w #(vec (str/split-lines (tern.core/text 0 (tern.core/buf-len)))))))

(defn focus! [name] (tern.core/select-window! (:index (u/window-of name))))

(defn card [id sid] (some #(when (= sid (str (:short-id %))) %) (:cards (client/request! :thread {:id id}))))

(def dump (atom {}))

(t/run-command "utkik-inbox")
(check "the first frame has the thread over the list, both filled"
       (and (some #(str/includes? % "T542") (lines u/list-buf)) (some #(str/starts-with? % "* ") (lines u/thread-buf)))
       [(lines u/list-buf) (lines u/thread-buf)])
(check "the inbox loads utkik's threads" (until #(seq (:data @u/inbox))))
(until #(some (fn [l] (str/includes? l "T542")) (lines u/list-buf)))
(let [ls (lines u/list-buf)]
  (swap! dump assoc :list ls)
  (check "the list shows each source's tag"
         (every? (fn [tag] (some #(str/includes? % tag) ls)) ["[varv]" "[agy]" "[local]" "[githu]"]) ls)
  (check "T542's row counts its 2 decisions and 1 triage card"
         (some #(and (str/includes? % "T542") (str/includes? % "2? 1t")) ls) ls)
  (check "needs-decision threads come first" (str/includes? (first ls) "● [") ls))

(check "a thread is selected and shown above" (until #(some (fn [l] (str/starts-with? l "* ")) (lines u/thread-buf))))
(focus! u/list-buf)
(press "g g")
(settle)
(check "the first row's thread is the selected one" (until #(= "varv:T542" (:selected @u/inbox))) (:selected @u/inbox))
(until #(some (fn [l] (str/includes? l "[approval]")) (lines u/thread-buf)))
(let [tl (lines u/thread-buf)]
  (swap! dump assoc :thread tl)
  (check "T542's heading names bucket, source, handle and title"
         (str/starts-with? (first tl) "* NEEDS-DECISION [varv] T542 Use Tern for the inbox") (first tl))
  (check "its open cards are level-2 headings with their kinds"
         (every? (fn [k] (some #(and (str/starts-with? % "** ") (str/ends-with? (str/replace % #" …$" "") (str "[" k "]"))) tl))
                 ["choice" "approval" "triage"]) tl)
  (check "the recommended option is marked" (some #(str/includes? % "1. Yes  (recommended)") tl) tl)
  (check "the Last message renders Markdown as Org" (some #(str/includes? % "*renderer*") tl) tl))

(press "j")
(check "j selects the next row's thread" (until #(= "agy:af1f477c" (:selected @u/inbox))) (:selected @u/inbox))
(press "k")
(check "k comes back" (until #(= "varv:T542" (:selected @u/inbox))) (:selected @u/inbox))

(press "1")
(check "1 drafts option 1 in utkik" (until #(= 1 (get-in (card "varv:T542" "a1") [:draft :option]))) (card "varv:T542" "a1"))
(check "the thread pane marks the pick" (until #(some (fn [l] (str/includes? l "<- picked")) (lines u/thread-buf))) (lines u/thread-buf))

(press "A")
(check "A approves the approval card in utkik"
       (until #(not (contains? #{:open :drafted :deferred} (keyword (name (:state (card "varv:T542" "a2")))))))
       (card "varv:T542" "a2"))

(loop [n 0] (press "f") (settle) (when (and (< n 9) (not= :varv (:filter @u/inbox))) (recur (inc n))))
(let [ls (lines u/list-buf)]
  (check "f shows only varv threads" (and (some #(str/includes? % "[varv]") ls) (not-any? #(re-find #"\[(agy|local|githu)\]" %) ls)) ls))
(dotimes [_ 9] (when (:filter @u/inbox) (press "f") (settle)))
(check "f cycles back to every source" (nil? (:filter @u/inbox)) (:filter @u/inbox))

(client/request! :new-thread! {:title "Pushed from outside" :body "hello"})
(check "a change outside Tern reloads the list by push"
       (until #(some (fn [l] (str/includes? l "Pushed from outside")) (lines u/list-buf)))
       (lines u/list-buf))

(defn shown []
  (let [name-of (into {} (map (juxt :handle :name)) (tern.core/buffers))]
    (mapv (comp name-of :buffer) (sort-by :y (tern.core/windows)))))

(focus! u/list-buf)
(press "g g")
(settle)
(let [thread (lines u/thread-buf)]
  (doseq [[opener over closer] [["g ?" [u/help-buf] "q"]
                                ["i" [u/thread-buf u/compose-buf] "C-c C-k"]
                                ["g I" [u/thread-buf u/compose-buf] "C-c C-k"]]]
    (press opener)
    (check (str opener " from the list opens above it") (= (conj over u/list-buf) (shown)) (shown))
    (press closer)
    (check (str closer " is back on the thread at once, with nothing read again")
           (and (= [u/thread-buf u/list-buf] (shown)) (= thread (lines u/thread-buf)) (u/current? u/list-buf)) (shown))))

(u/select! "agy:af1f477c")
(focus! u/list-buf)
(press "T")
(check "T shows agy's transcript above the list" (= [u/transcript-buf u/list-buf] (shown)) (shown))
(press "q")
(check "q leaves the transcript for the thread" (= [u/thread-buf u/list-buf] (shown)) (shown))

(spit (or (System/getenv "UTKIK_E2E_DUMP") "/dev/null") (pr-str @dump))
(if (seq @fails)
  (do (println "FAIL" (pr-str (map first @fails))) (System/exit 1))
  (do (println "utkik inbox e2e:" @passes "checks pass") (System/exit 0)))