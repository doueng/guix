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

(press "f")
(until #(= :varv (:filter @u/inbox)))
(let [ls (lines u/list-buf)]
  (check "f shows only varv threads" (and (some #(str/includes? % "[varv]") ls) (not-any? #(re-find #"\[(agy|local|githu)\]" %) ls)) ls))
(dotimes [_ 3] (press "f") (settle))
(check "f cycles back to every source" (nil? (:filter @u/inbox)) (:filter @u/inbox))

(client/request! :new-thread! {:title "Pushed from outside" :body "hello"})
(check "a change outside Tern reloads the list by push"
       (until #(some (fn [l] (str/includes? l "Pushed from outside")) (lines u/list-buf)))
       (lines u/list-buf))

(press "g v")
(check "gv opens the outline view" (until #(seq (lines u/outline-buf))))
(let [ol (lines u/outline-buf)]
  (swap! dump assoc :outline ol)
  (check "the outline holds each source's thread heading"
         (every? (fn [tag] (some #(and (str/starts-with? % "* ") (str/includes? % tag)) ol)) ["[varv]" "[agy]" "[local]"]) ol))
(let [whole (for [s (:sections (client/request! :sections {:full true})) th (:threads s)] th)
      n (count (filter #(not (str/blank? (str (:details %)))) (mapcat :cards whole)))]
  (check "gv has the Details of every open card that has any"
         (until #(<= n (count (filter (fn [l] (str/starts-with? l "*** Details")) (lines u/outline-buf))))) n))

(spit (or (System/getenv "UTKIK_E2E_DUMP") "/dev/null") (pr-str @dump))
(if (seq @fails)
  (do (println "FAIL" (pr-str (map first @fails))) (System/exit 1))
  (do (println "utkik inbox e2e:" @passes "checks pass") (System/exit 0)))