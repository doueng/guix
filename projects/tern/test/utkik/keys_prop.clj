(require '[clojure.edn :as edn] '[clojure.java.io :as io] '[clojure.string :as str]
         '[clojure.test.check :as tc] '[clojure.test.check.generators :as gen] '[clojure.test.check.properties :as prop]
         '[tern.api :as t] '[tern.main] '[tern.default] '[tern.mod.org] '[tern.mod.utkik :as u] '[tern.mod.varv :as varv] '[tern.pair :as pair] '[tern.utkik.client :as client])

(when (some #(str/blank? (System/getenv %)) ["UTKIK_DATA_DIR" "AGY_BRAIN_DIR" "AGY_SUMMARIES_DB" "XDG_DATA_HOME" "TERN_VARV_SRC"])
  (println "FAIL: set UTKIK_DATA_DIR, AGY_BRAIN_DIR, AGY_SUMMARIES_DB and XDG_DATA_HOME to paths in an empty directory, so this never talks to your utkik or varv or reads your agy, and TERN_VARV_SRC to projects/varv/src")
  (System/exit 1))

(tern.default/init!)
(t/modules! :org)
(u/bind-keys!)

(def env-panes (System/getenv "TERN_UTKIK_PANES"))
(def standalone (not (str/blank? (System/getenv "TERN_UTKIK"))))

(def threads (atom []))
(def requests (atom []))

(def can-fork (atom true))

(def late
  (atom nil))

(def refuse-reads (atom false))

(defn row [t]
  (-> (dissoc t :messages)
      (update :cards (fn [cs] (mapv #(dissoc % :details :evidence) (filter #(= :open (:state %)) cs))))))

(defn answer [{:keys [command args]}]
  (swap! requests conj [command args])
  (case command
    :sections {:ok {:seq (hash @threads) :badge 1 :sections [{:bucket :active :threads (mapv #(if (= [:live false] [(:full args) (= :archived (:bucket %))]) % (row %)) @threads)}]}}
    :thread (let [r (if @refuse-reads {:error :busy :message "no"} {:ok (some #(when (= (:id args) (:id %)) %) @threads)})
                  [{:keys [taken go]}] (reset-vals! late nil)]
              (when go (deliver taken true) (deref go 5000 nil))
              r)
    :policy {:ok {:accept-mode :observe}}
    :fork-thread! (if @can-fork {:ok {:thread (:thread args)}} {:error :unknown-command :message "unknown command :fork-thread!"})
    {:ok {}}))

(let [ss (java.net.ServerSocket. 0 50 (java.net.InetAddress/getByName "127.0.0.1"))]
  (spit (io/file (client/data-dir) "port") (str (.getLocalPort ss)))
  (spit (io/file (client/data-dir) "token") "t")
  (future
    (loop []
      (let [c (.accept ss)]
        (future
          (with-open [s c
                      in (io/reader (.getInputStream s))
                      out (io/writer (.getOutputStream s))]
            (.write out (str (pr-str (answer (edn/read-string (.readLine in)))) "\n"))
            (.flush out))))
      (recur))))

(def posted (java.util.concurrent.LinkedBlockingQueue.))
(def posts (atom 0))
(add-watch t/inbox ::posted (fn [_ _ old q]
                              (when (> (count q) (count old)) (swap! posts inc))
                              (when (seq q) (.offer posted true))))

(defn work!
  [pred]
  (loop []
    (let [[q] (reset-vals! t/inbox clojure.lang.PersistentQueue/EMPTY)]
      (doseq [f q] (f))
      (cond (seq q) (recur)
            (pred) true
            (.poll posted 5000 java.util.concurrent.TimeUnit/MILLISECONDS) (recur)
            :else false))))

(defn asked [command] (count (filter #(= command (first %)) @requests)))

(defn idle?
  []
  (and (= :idle @@#'u/refreshing) (not (:running @@#'u/loader)) (nil? (:wanted @@#'u/loader))))

(defn settle!
  ([] (work! idle?))
  ([command n]
   (work! #(and (some #{:sections} (drop-while (complement #{command}) (map first (drop n @requests)))) (idle?)))))

(def bad-frames (atom []))

(defn text-of [name] (when-let [w (u/window-of name)] (u/in-window w #(tern.core/text 0 (tern.core/buf-len)))))

(defn screen
  []
  (let [name-of (into {} (map (juxt :handle :name)) (tern.core/buffers))]
    {:windows (mapv (comp name-of :buffer) (sort-by :index (tern.core/windows)))
     :current (:name (t/buffer))
     :line (first (tern.core/line-col))}))

(defn frame
  "What the next frame shows: every window from the top, the cursor, and each view's text."
  []
  [(screen) (into {} (map (juxt identity text-of)) (:windows (screen)))])

(defn frame-broke
  "What the frame after KEY shows that no frame may."
  [key]
  (let [bufs (into {} (map (juxt :handle identity)) (tern.core/buffers))
        shown (mapv (comp bufs :buffer) (sort-by :y (tern.core/windows)))
        styled #{u/list-buf u/thread-buf u/help-buf u/transcript-buf}
        texts (keep text-of [u/list-buf u/thread-buf])]
    (cond (not= u/list-buf (:name (peek shown))) [:list-not-at-the-bottom key (mapv :name shown)]
          (not= (count shown) (if (u/window-of u/compose-buf) 3 2)) [:windows key (mapv :name shown)]
          (some #(and (styled (:name %)) (not (:doc %))) shown) [:unstyled key (mapv (juxt :name :doc) shown)]
          (some #(re-find #"(?m)^(?:Loading…|   …)$" %) texts) [:placeholder key texts])))

(defn watch-frame! [key]
  (when @u/listener (when-let [b (frame-broke key)] (swap! bad-frames conj b))))

(defn press!
  [s]
  (doseq [k (t/parse-keys s)] (tern.main/handle-key k))
  (t/run-hook :after-command)
  (watch-frame! s))

(def crews (atom {}))
(def varv-requests (atom []))
(def steer-error (atom nil))
(def hold (atom nil))

(defn varv-answer [{:keys [command args]}]
  (case command
    :thread (do (some-> @hold (deref 5000 nil))
                {:ok {:id (:id args) :workers (get @crews (:id args) [])}})
    :steer! (do (swap! varv-requests conj args)
                (if-let [e @steer-error] {:error e :message "nobody to tell"} {:ok {:worker "W-told"}}))
    {:ok {}}))

(varv/load-varv!)
((requiring-resolve 'varv.super.client/register-local!) ((requiring-resolve 'varv.super.client/super-dir)) #'varv-answer "t")

(defn landed!
  [n]
  (let [ok? (work! #(> @posts n))]
    (settle!)
    ok?))

(defn typing [] {:screen (screen) :mode (tern.core/mode) :cursor (tern.core/cursor) :text (tern.core/text 0 (tern.core/buf-len))})

(defn push!
  [ts]
  (reset! threads ts)
  (u/refresh!)
  (settle!))

(def gen-card
  (gen/let [kind (gen/elements [:approval :choice :draft :triage]) n (gen/choose 0 3)
            state (gen/frequency [[5 (gen/return :open)] [1 (gen/return :resolved)]])]
    {:kind kind :state state :text "Q" :options (vec (for [i (range n)] (str "o" i)))}))

(def gen-mark (gen/choose 100000 999999))

(def design-spec (io/file (System/getenv "UTKIK_DATA_DIR") "design.org"))
(spit design-spec "* A design\n")

(def gen-threads
  (gen/let [n (gen/choose 1 6)
            cards (gen/frequency [[5 (gen/vector (gen/one-of [(gen/vector gen-card 0 3)
                                                              (gen/return [{:kind :approval :state :open :text "Q" :options []}
                                                                           {:kind :choice :state :open :text "Q" :options ["a" "b"]}])]) n)]
                                  [1 (gen/return (vec (repeat n [{:kind :approval :state :open :text "Q" :options ["a"]}])))]])
            buckets (gen/vector (gen/elements [:needs-decision :active :quiet :archived]) n)
            sources (gen/vector (gen/elements [:varv :agy]) n)
            word (gen/elements ["alpha" "beta" "gamma"])
            mark gen-mark]
    (vec (for [i (range n)]
           {:id (str (name (sources i)) ":T" i) :external-id (str "T" i) :handle (str "T" i) :source (sources i) :status :working :unread false
            :badge (count (filter #(and (= :open (:state %)) (not= :triage (:kind %))) (cards i)))
            :bucket (if (zero? i) :active (buckets i))
            :title (str word " " i) :messages [] :updated-at (str (.plusSeconds (java.time.Instant/parse "2026-12-01T00:00:00Z") mark))
            :cards (vec (map-indexed (fn [j c]
                                        (let [m (str mark "-" i "-" j)]
                                          (cond-> (assoc c :short-id (str (inc j)) :details (str "details-" m))
                                            (= :approval (:kind c)) (assoc :evidence (str "/evidence-" m) :stale-meta {:spec-path (str design-spec)}))))
                                     (cards i)))}))))

(def gen-transcript
  (gen/tuple (gen/return :transcript) (gen/vector (gen/tuple gen-mark gen/boolean) 0 3) (gen/vector (gen/tuple gen-mark gen/boolean) 1 3) (gen/one-of [(gen/return nil) gen-threads])
             (gen/elements ["T" "RET"]) (gen/vector (gen/elements ["RET" "O" "a"]) 0 3)
             (gen/hash-map :crew (gen/vector (gen/frequency [[4 (gen/return true)] [1 (gen/return false)]]) 0 4)
                           :open-with-O gen/boolean
                           :move (gen/frequency [[3 (gen/return nil)] [1 (gen/elements ["j" "k" "n"])]])
                           :rollover gen/boolean
                           :steps (gen/vector (gen/elements ["[ w" "] w" "g r"]) 0 5)
                           :message (gen/elements [nil "hello" "two words" "hello" "two words"])
                           :send (gen/frequency [[4 (gen/return "C-n")] [1 (gen/elements ["C-c C-k" "C-c C-c"])]])
                           :refused (gen/elements [nil nil :no-worker :not-running])
                           :leave (gen/elements ["q" "j" "k"]))))

(def gen-quiet-edit (gen/tuple (gen/return :quiet-edit) gen/nat gen/boolean gen/boolean gen-mark))

(def gen-step
  (gen/one-of [(gen/tuple (gen/return :help) (gen/one-of [(gen/return nil) gen-threads]))
               (gen/tuple (gen/return :compose) gen-threads (gen/elements ["" "hello" "two words"]) (gen/elements ["C-c C-k" "C-c C-c" "C-n"]) gen/boolean
                          (gen/frequency [[3 (gen/return 0)] [1 (gen/return 4000)]]))
               (gen/tuple (gen/return :pick) (gen/elements ["1" "2" "9" "."]))
               (gen/tuple (gen/return :key) (gen/elements ["o" "j" "k" "n" "p" "TAB" "S-TAB"]))
               (gen/tuple (gen/return :design))
               (gen/tuple (gen/return :archived))
               gen-transcript gen-transcript gen-transcript gen-transcript
               (gen/tuple (gen/return :fork) gen/boolean)
               (gen/tuple (gen/return :attach) (gen/vector (gen/elements ["a.png" "b c.txt" "none.txt"]) 1 3))
               (gen/tuple (gen/return :search) (gen/elements [:index :index :no-index]))
               (gen/tuple (gen/return :late) gen-threads)
               gen-quiet-edit gen-quiet-edit
               (gen/tuple (gen/return :refused-read) gen/nat)
               (gen/tuple (gen/return :push) gen-threads)]))

(def gen-steps
  (gen/let [n? gen/boolean steps (gen/vector gen-step 1 12)]
    (cond->> steps n? (into [[:key "n"]]))))

(defn crowd
  [n]
  (for [i (range n)]
    {:id (str "varv:Q" i) :external-id (str "Q" i) :handle (str "Q" i) :source :varv :status :working :unread false :bucket :quiet
     :title (str "quiet " i) :messages [] :updated-at "2026-12-20T12:00:00Z" :cards []}))

(def reach (atom {}))
(defn saw! [k hit] (when hit (swap! reach update k (fnil inc 0))) true)

(defn open [t] (filter #(= :open (:state %)) (:cards t)))

(defn details-broke
  []
  (let [shows (filter #(= (:selected @u/inbox) (:id %)) @threads)
        want (disj (set (mapcat (juxt :details :evidence) (mapcat open shows))) nil)
        got (set (re-seq #"(?:details|/evidence)-\d+-\d+-\d+" (str/join "\n" (:thread-lines @u/inbox))))]
    (saw! :approval-shown (some #(= :approval (:kind %)) (mapcat open shows)))
    (saw! :archived-shown (some #(= :archived (:bucket %)) shows))
    (when-not (= want got) [:details {:want want :got got}])))

(defn stale
  "What the view of the thread ID says otherwise than utkik does."
  [id]
  (let [parts (juxt :bucket :status :draft (comp #(mapv :details %) open))
        real (parts (some #(when (= id (:id %)) %) @threads))
        got (parts (u/thread-of id))]
    (when-not (= real got) [:stale id {:want real :got got}])))

(defn edit-quietly
  "T after a change that utkik does not count as an update: a draft, an archive or reopen, a card's details."
  [t move? mark]
  (cond-> (-> (assoc t :draft {:text (str "draft-" mark)} :status (if (even? mark) :quiet :working))
              (update :cards (fn [cs] (vec (map-indexed (fn [j c] (assoc c :details (str "details-" mark "-0-" j))) cs)))))
    move? (update :bucket #(if (= :archived %) :quiet :archived))))

(defn pickable [t] (set (for [c (open t) :when (and (#{:choice :draft} (:kind c)) (seq (:options c)))] (:short-id c))))

(def brain (System/getenv "AGY_BRAIN_DIR"))
(def summaries (System/getenv "AGY_SUMMARIES_DB"))

(defn write-steps!
  [external-id entries]
  (let [f (io/file brain external-id ".system_generated/logs/transcript.jsonl")]
    (io/make-parents f)
    (spit f (str/join (for [[mark input?] entries]
                        (str (if input?
                               (str "{\"type\":\"USER_INPUT\",\"content\":\"<USER_REQUEST>said-" mark "</USER_REQUEST>\"}")
                               (str "{\"type\":\"PLANNER_RESPONSE\",\"status\":\"DONE\",\"content\":\"said-" mark "\"}"))
                             "\n")))
          :append true)))

(defn index!
  []
  (io/delete-file summaries true)
  (t/sh "/" "sqlite3" "-init" "/dev/null" summaries
        (str "create table conversation_summaries (conversation_id text, title text, preview text, last_modified_time text, workspace_uris text);"
             "create virtual table conversations_fts using fts5(conversation_id unindexed, title, user_body);"
             "insert into conversation_summaries values ('elsewhere', 'only-agy-has-this', '', '2026-12-20 12:00:00+00:00', '[]');"
             "insert into conversations_fts values ('T0', '', 'a walrus'), ('elsewhere', '', 'walruses');")))

(defn typing-at-prompts!
  [lines f]
  (let [ks (atom (mapcat #(concat (map str %) ["RET"]) lines))]
    ;; test-hygiene: ok, a prompt reads the terminal itself, and this Tern has none
    (with-redefs [tern.core/read-key (fn [_] (let [[k] (first (swap-vals! ks rest))] (first (t/parse-keys (if (= " " k) "SPC" (or k "ESC"))))))]
      (f))))

(defn said [] (second (tern.core/message-state)))

(defn on-heading?
  []
  (or (u/current? u/list-buf) (str/starts-with? (str (tern.core/line-text (first (tern.core/line-col)))) "* ")))

(defn page-key-broke
  [th k]
  (let [n (count @requests)
        text (text-of u/transcript-buf)
        command ({"O" :open! "a" :archive!} k)]
    (typing-at-prompts! ["yes"] #(press! k))
    (if command (settle! command n) (settle!))
    (let [sent (filter (comp #{:open! :archive!} first) (drop n @requests))]
      (saw! [:page-key k] true)
      (saw! :archive-dismisses-cards (some (comp :dismiss second) sent))
      (cond (not= (if command [[command (:id th)]] []) (map (juxt first (comp :thread second)) sent)) [:page-key k th sent]
            (not (u/current? u/transcript-buf)) [:page-key-left k (screen)]
            (not= text (text-of u/transcript-buf)) [:page-key-changed k]))))

(defn worker-file [conv] (io/file (varv/conversations-dir) conv "messages.jsonl"))

(defn say-in!
  [conv entries]
  (io/make-parents (worker-file conv))
  (spit (worker-file conv)
        (str/join (for [[mark input?] entries] (str "{\"role\":\"" (if input? "user" "assistant") "\",\"content\":\"said-" mark "\"}\n")))
        :append true))

(defn hire!
  [thread crew]
  (doseq [f (reverse (file-seq (io/file (varv/conversations-dir))))] (io/delete-file f true))
  (let [workers (vec (map-indexed (fn [i has?] {:id (str "W" (inc i)) :thread thread :state :done :started-at (inc i)
                                                :conversation (when has? (str "super-" thread "-W" (inc i)))})
                                  crew))]
    (reset! crews {thread workers})
    (doseq [{:keys [id conversation]} workers :when conversation]
      (io/make-parents (worker-file conversation))
      (spit (worker-file conversation) (str "{\"role\":\"assistant\",\"content\":\"I-am-" id "\"}\n")))
    (filterv :conversation workers)))

(defn thread-under [] (:selected @u/inbox))

(defn worker-screen-broke
  "The Worker's page over an untouched list: nothing of varv's own windows."
  [before]
  (let [reading (mapv #(if (= u/list-buf %) % u/transcript-buf) (:windows before))]
    (cond (not= reading (:windows (screen))) [:worker-windows before (screen)]
          (some #(str/starts-with? (str (:name %)) "*varv") (tern.core/buffers)) [:varv-buffer (map :name (tern.core/buffers))])))

(defn message-broke
  [thread {:keys [message send refused]} before]
  (let [n (count @requests) told (count @varv-requests)
        write! (fn [] (press! "i") (:kind (:composing @u/inbox)))
        kind (write!)
        _ (tern.core/feed-keys message)
        p @posts]
    (reset! steer-error refused)
    (press! send)
    (when (= "C-n" send) (landed! p))
    (settle!)
    (let [new (drop told @varv-requests)
          ours (filter (comp #{:note! :answer! :ingest! :send!} first) (drop n @requests))
          sent? (= "C-n" send)
          back (when (and sent? refused)
                 (let [said (said)] (write!) (let [t (tern.core/text 0 (tern.core/buf-len))] (press! "C-c C-k") [said (str/trim t)])))]
      (saw! :worker-told (and sent? (not refused)))
      (saw! :worker-refused back)
      (cond (not= :worker kind) [:worker-composer kind]
            (not= new (if sent? [{:thread thread :text message}] [])) [:steered new message]
            (seq ours) [:steer-went-to-utkik ours]
            (and back (not (str/includes? (str (first back)) "not sent"))) [:refusal-unsaid back]
            (and back (not= message (second back))) [:refused-text-lost back]
            (u/handle-of u/compose-buf) [:worker-composer-stays]
            (not (u/current? u/transcript-buf)) [:worker-composer-left (screen)]
            :else (worker-screen-broke before)))))

(defn steps-broke
  [workers steps before]
  (loop [[k & more] steps i (dec (count workers))]
    (when k
      (let [i (-> (+ i (case k "[ w" -1 "] w" 1 0)) (max 0) (min (dec (count workers))))
            p @posts]
        (press! k)
        (landed! p)
        (saw! [:worker-step k] true)
        (or (when-not (every? #(str/includes? (str (text-of u/transcript-buf)) %)
                              ;; A page read after a rollover starts at the newest conversation, past the Worker's first words.
                              (cond-> [(str "[" (:id (workers i)) "]")]
                                (not (.exists (io/file (varv/conversations-dir) (:conversation (workers i)) "continued-in"))) (conj (str "I-am-" (:id (workers i))))))
              [:worker-step k (:id (workers i)) (text-of u/transcript-buf)])
            (worker-screen-broke before)
            (recur more i))))))

(defn leave-broke
  [leave before id]
  (if (not= "q" leave)
    (do (when-not (u/current? u/list-buf) (press! "o"))
        (press! leave)
        (settle!)
        (let [moved? (not= id (:selected @u/inbox))]
          (saw! :worker-left-by-moving moved?)
          (or (when (not= moved? (nil? (u/handle-of u/transcript-buf))) [:worker-under-move moved? (screen)])
              (when moved? (when (not= (:windows before) (:windows (screen))) [:worker-moved-windows before (screen)]))
              (when-not moved? (press! "o") (press! "q") (settle!) nil))))
    (do (press! "q")
        (settle!)
        (cond (u/handle-of u/transcript-buf) [:worker-stays]
              (not= (dissoc before :line) (dissoc (screen) :line)) [:worker-moved before (screen)]))))

(defn worker-broke
  [{:keys [id external-id]} opener before [a b c] {:keys [crew open-with-O move rollover steps message leave] :as plan}]
  (let [workers (hire! external-id crew)
        conv (:conversation (peek workers))
        marks (fn [entries] (map #(str "said-" (first %)) entries))
        n (count @requests)
        go (promise)]
    (when conv (say-in! conv a))
    (reset! hold go)
    (press! (if open-with-O "O" opener))
    (when move (press! move))
    (settle!)
    (let [stayed? (= id (thread-under))
          waiting (screen)
          p @posts]
      (deliver go true)
      (let [landed? (landed! p)]
        (reset! hold nil)
        (saw! :worker-fetch-late (and conv (not stayed?)))
        (saw! :worker-none (and stayed? (nil? conv)))
        (cond (not landed?) [:worker-fetch-lost]
              (some (comp #{:open!} first) (drop n @requests)) [:worker-jumped]
              (or (not conv) (not stayed?))
              (cond (u/handle-of u/transcript-buf) [:worker-over stayed? conv]
                    (not= (dissoc waiting :line) (dissoc (screen) :line)) [:worker-none-moved waiting (screen)]
                    (and stayed? (not (str/includes? (str (said)) "no Worker with a transcript"))) [:worker-none-unsaid (said)])
              :else
              (or (when-not (u/current? u/transcript-buf) [:worker-not-shown (screen)])
                  (when-not (settle! :read! n) [:worker-unread id])
                  (worker-screen-broke before)
                  (do (when rollover
                        (spit (io/file (varv/conversations-dir) conv "continued-in") (str conv "-next"))
                        (io/make-parents (worker-file (str conv "-next"))))
                      (say-in! (if rollover (str conv "-next") conv) b)
                      (dotimes [_ 2] (u/tail-transcript!))
                      (when c (push! (mapv #(assoc %1 :status (if (= :working (:status %1)) :done :working)) @threads)))
                      (saw! [:worker-rollover rollover] true)
                      (saw! :worker-under-push c)
                      (let [text (str (text-of u/transcript-buf))]
                        (cond (not (str/includes? text (str "I-am-" (:id (peek workers))))) [:worker-latest (:id (peek workers)) text]
                              (not= (marks (concat a b)) (re-seq #"said-\d+" text)) [:worker-lost a b text]
                              (not= (first (tern.core/line-col)) (dec (tern.core/line-count))) [:worker-left-behind text])))
                  (worker-screen-broke before)
                  (when message (message-broke external-id plan before))
                  (steps-broke workers steps before)
                  (leave-broke leave before id)))))))

(defn step!
  [[op a b c goto crowded :as step]]
  (case op
    :help (let [before (do (u/redraw!) (screen))]
            (press! "g ?")
            (let [help? (u/current? u/help-buf) wraps (:wrap (t/buffer))
                  old (map :title @threads)]
              (when a (push! (mapv #(assoc %1 :title (:title %2)) @threads (cycle a))))
              (saw! :reload-under-help (and a (not= old (map :title @threads))))
              (press! "q")
              (cond (not help?) [:no-help before]
                    (not wraps) [:help-not-wrapped]
                    (u/handle-of u/help-buf) [:help-stays]
                    (not= before (screen)) [:help-moved before (screen)])))
    :compose (when (:thread (u/here))
               (press! "i")
               (tern.core/feed-keys b)
               (let [before (typing)
                     command (if (= :answer (:kind (:composing @u/inbox))) :answer! (if (= "C-n" c) :note! :answer!))]
                 (when goto (u/goto! (:id (first a))))
                 (push! (into a (crowd crowded)))
                 (let [after (typing)
                       title (:title (first a))
                       n (count @requests)]
                   (press! c)
                   (cond (= "C-c C-k" c) nil
                         (seq b) (settle! command n)
                         (= "C-n" c) (press! "C-c C-k"))
                   (settle!)
                   (saw! :typed-under-push (seq b))
                   (saw! :goto-under-composer goto)
                   (saw! :crowd-under-composer (pos? crowded))
                   (cond (not= u/compose-buf (get-in before [:screen :current])) [:no-composer before]
                         (not= before after) [:composer-disturbed before after]
                         (u/handle-of u/compose-buf) [:composer-stays]
                         (not-any? #(str/includes? (str (text-of %)) title) [u/list-buf]) [:push-lost title]))))
    :pick (let [th (some #(when (= (:thread (u/here)) (:id %)) %) @threads)
                n (count @requests)]
            (press! a)
            (if (and (not= "." a) (seq (pickable th))) (settle! :pick! n) (settle!))
            (let [picks (for [[cmd args] (drop n @requests) :when (= :pick! cmd)] args)]
              (saw! :approval-first (and (= :approval (:kind (first (open th)))) (seq (pickable th))))
              (saw! :nothing-to-pick (and th (empty? (pickable th))))
              (cond (not-every? #(contains? (pickable th) (:card %)) picks) [:pick-refused th picks]
                    (and (not= "." a) (not= (if (seq (pickable th)) 1 0) (count picks))) [:picks th picks])))
    :key (do (press! a)
             (let [now (frame) live? (some #(and (= (:selected @u/inbox) (:id %)) (not= :archived (:bucket %))) @threads)]
               (settle!)
               (saw! :settled-at-once live?)
               (when (and live? (not= now (frame))) [:drawn-twice a now (frame)])))
    :design (when (some #(= :approval (:kind %)) (open (some #(when (= (:thread (u/here)) (:id %)) %) @threads)))
              (let [before (screen)]
                (press! "R")
                (let [there (:name (t/buffer))]
                  (press! "q")
                  (saw! :design true)
                  (cond (not (str/ends-with? (str there) "design.org")) [:design-not-shown there]
                        (not= before (screen)) [:design-moved before (screen)]
                        (get-in @t/keymaps [[:buffer there] (t/parse-keys "q")]) [:design-keeps-q there]))))
    :archived (when-let [l (first (keep-indexed #(when (= :archived %2) %1) (:list-ids @u/inbox)))]
                (when-not (u/current? u/list-buf) (press! "o"))
                (u/goto-line! u/list-buf l)
                (press! "RET")
                (press! "j")
                (settle!)
                nil)
    :transcript
    (when-let [th (some #(when (= (:thread (u/here)) (:id %)) %) @threads)]
      (let [before (do (u/redraw!) (settle!) (screen))
            file (io/file brain (:external-id th) ".system_generated/logs/transcript.jsonl")
            marks (fn [entries] (map #(str "said-" (first %)) entries))
            [opener page-keys plan] (drop 4 step)
            opener (if (on-heading?) opener "T")
            agy? (= :agy (:source th))
            n (count @requests)]
        (io/delete-file file true)
        (when (seq a) (write-steps! (:external-id th) a))
        (when agy? (press! opener) (settle!))
        (saw! [:opened-by opener (:source th)] true)
        (if-not agy?
          (worker-broke th opener before [a b c] plan)
          (let [first-text (str (text-of u/transcript-buf))
                here? (u/current? u/transcript-buf)
                jumped? (some #(= :open! (first %)) (drop n @requests))
                key-broke (when here? (some #(page-key-broke th %) page-keys))]
            (write-steps! (:external-id th) b)
            (u/tail-transcript!)
            (when c (push! (mapv #(assoc %1 :status (if (= :working (:status %1)) :done :working)) @threads)))
            (let [text (str (text-of u/transcript-buf))
                  at-end? (= (first (tern.core/line-col)) (dec (tern.core/line-count)))]
              (press! "q")
              (settle!)
              (saw! :transcript (seq a))
              (saw! :transcript-from-nothing (empty? a))
              (saw! :transcript-under-push c)
              (cond (not here?) [:no-transcript (screen)]
                    jumped? [:left-utkik opener th]
                    key-broke key-broke
                    (not-every? #(str/includes? first-text %) (marks a)) [:transcript-start-lost a first-text]
                    (not= (marks (concat a b)) (re-seq #"said-\d+" text)) [:transcript-lost a b text]
                    (not at-end?) [:transcript-left-behind text]
                    (u/handle-of u/transcript-buf) [:transcript-stays]
                    (not= (dissoc before :line) (dissoc (screen) :line)) [:transcript-moved before (screen)]))))))
    :fork
    (when-let [th (some #(when (= (:thread (u/here)) (:id %)) %) @threads)]
      (reset! can-fork a)
      (let [before (screen) n (count @requests)]
        (press! "C")
        (work! #(and (or (not= :agy (:source th)) (not (str/starts-with? (str (said)) "forking"))) (idle?)))
        (let [asked (filter #(= :fork-thread! (first %)) (drop n @requests))]
          (saw! [:fork (:source th) a] true)
          (cond (not= (vec asked) (if (= :agy (:source th)) [[:fork-thread! {:thread (:id th)}]] [])) [:fork-asked asked th]
                (not (str/includes? (str (said)) (cond (not= :agy (:source th)) "only an agy thread" a (str "forked " (:id th)) :else "cannot fork"))) [:fork-said (said)]
                (and (not a) (not= before (screen))) [:fork-moved before (screen)]))))
    :attach
    (when-let [th (some #(when (= (:thread (u/here)) (:id %)) %) @threads)]
      (let [dir (str (System/getenv "UTKIK_DATA_DIR") "/files")
            paths (map #(str dir "/" %) a)
            n (count @requests)]
        (doseq [f ["a.png" "b c.txt"]] (io/make-parents (io/file dir f)) (spit (io/file dir f) "x"))
        (press! "i")
        (when (= u/compose-buf (:name (t/buffer)))
          (tern.core/feed-keys "see")
          (typing-at-prompts! paths #(doseq [_ paths] (press! "C-c C-a")))
          (press! "C-n")
          (settle! (if (some #{:note!} (map first (drop n @requests))) :note! :sections) n)
          (work! #(some (comp #{:note! :send!} first) (drop n @requests)))
          (settle!)
          (let [new (drop n @requests)
                sent (some (fn [[cmd args]] (when (#{:note! :send!} cmd) args)) new)
                text (str (some (fn [[cmd args]] (when (#{:note! :answer!} cmd) (:text args))) new))
                want (when (= :agy (:source th)) (seq (distinct (remove #(str/ends-with? % "none.txt") paths))))]
            (saw! :attached want)
            (saw! :attached-to-an-answer (and want (some (comp #{:send!} first) new)))
            (saw! :attach-refused (not= (count want) (count (distinct paths))))
            (cond (not= want (seq (:attachments sent))) [:attached want sent]
                  (not (str/starts-with? text (str (when (some (comp #{:note!} first) new) (get-in th [:draft :text])) "see"))) [:attach-text text]
                  (not= (set want) (set (filter #(str/includes? text %) paths))) [:attach-unnamed want text])))))
    :search
    (do (if (= :index a) (index!) (io/delete-file summaries true))
        (typing-at-prompts! ["walrus"] #(press! "F"))
        (settle!)
        (let [shown (set (map :id (tern.utkik.view/rows (u/shown-data))))
              want (if (= :index a) #{"agy:elsewhere" "agy:T0"} #{})
              text (str (text-of u/list-buf))
              told (said)]
          (saw! [:search a] true)
          (press! "f")
          (dotimes [_ 4] (when (:filter @u/inbox) (press! "f")))
          (settle!)
          (cond (not= want shown) [:search a want shown]
                (and (= :index a) (not (str/includes? text "only-agy-has-this"))) [:hit-not-drawn text]
                (not= (= :no-index a) (str/includes? (str told) "cannot be read")) [:search-said a told]
                (or (:query @u/inbox) (:filter @u/inbox)) [:search-stays (screen) (select-keys @u/inbox [:query :filter])]
                (not= (set (map :id @threads)) (set (map :id (tern.utkik.view/rows (u/shown-data))))) [:inbox-lost])))
    :late (when-let [archived (some #(when (= :archived (:bucket %)) (:id %)) @threads)]
            (let [{:keys [taken go] :as l} {:taken (promise) :go (promise)}]
              (reset! late l)
              (swap! u/inbox update :full-cache dissoc archived)
              (u/select! archived)
              (let [took? (deref taken 5000 false)]
                (reset! threads a)
                (u/refresh!)
                (let [reloaded? (work! #(= :idle @@#'u/refreshing))]
                  (deliver go true)
                  (settle!)
                  (saw! :late-read (and took? reloaded?))
                  (when-not (and took? reloaded?) [:late-read-stuck took? reloaded?])))))
    :quiet-edit
    (let [[_ i move? stay? mark] step
          archived (keep-indexed #(when (= :archived (:bucket %2)) %1) @threads)
          i (if (and (even? i) (seq archived)) (nth archived (mod (quot i 2) (count archived))) (mod i (count @threads)))
          id (:id (@threads i))
          was (:bucket (@threads i))]
      (swap! u/inbox assoc :show-archived true)
      (u/redraw!)
      (u/select! id)
      (settle!)
      (when-not stay? (u/select! (:id (peek @threads))) (settle!))
      (swap! threads update i edit-quietly move? mark)
      (u/refresh!)
      (settle!)
      (u/select! id)
      (settle!)
      (saw! (into [:quiet-edit] (map #(if (= :archived %) :archived :live)) [was (:bucket (@threads i))]) true)
      (stale id))
    :refused-read
    (let [ids (keep #(when (= :archived (:bucket %)) (:id %)) @threads)]
      (when (seq ids)
        (let [id (nth ids (mod a (count ids)))]
          (swap! u/inbox #(-> (update % :full-cache dissoc id) (assoc :show-archived true)))
          (u/redraw!)
          (reset! refuse-reads true)
          (u/select! id)
          (let [ended? (settle!)
                shown (:thread-shown @u/inbox)]
            (reset! refuse-reads false)
            (u/refresh!)
            (settle!)
            (saw! :refused-read true)
            (cond (not ended?) [:refused-read-never-ends id]
                  (not= id shown) [:refused-read-shows-another id shown]
                  :else (stale id))))))
    :push (do (push! a) nil)))

(def views [u/list-buf u/thread-buf u/compose-buf u/help-buf u/transcript-buf])

(defn quit-broke
  [reading owner]
  (remove-watch pair/state ::moves)
  (when reading (u/refresh!))
  (reset! pair/state (when owner {:owner owner :rows 11 :focused 0 :backend :kaj}))
  (press! "q")
  (settle!)
  (t/run-hook :after-command)
  (saw! [:pane-at-quit owner] owner)
  (cond (not= (when (= :varv owner) :varv) (:owner @pair/state)) [:pane owner (:owner @pair/state)]
        (some u/handle-of views) [:views-stay (filter u/handle-of views)]
        @u/listener [:still-listening]
        (tern.core/quit?) [:quit-the-editor]))

(defn run-broke [start steps reading owner]
  (remove-watch pair/state ::moves)
  (reset! pair/state {:owner :utkik :rows 11 :focused 0 :backend :kaj})
  (reset! bad-frames [])
  (add-watch pair/state ::moves (fn [_ _ _ st] (swap! bad-frames conj [:pair-moved st])))
  (reset! threads start)
  (t/run-command "utkik-inbox")
  (watch-frame! "inbox")
  (settle!)
  (or (details-broke)
      (some #(or (step! %) (details-broke) (first @bad-frames)) steps)
      (when-not standalone (quit-broke reading owner))))

(def trials (* 90 (max 1 (or (some-> (System/getenv "TERN_PBT_SCALE") parse-long) 1))))

(def result
  (tc/quick-check trials
                  (prop/for-all [start gen-threads steps gen-steps reading gen/boolean
                                 owner (gen/elements [nil :utkik :varv])]
                    (if-let [broke (run-broke start steps reading owner)]
                      (do (println "broke" (pr-str broke)) false)
                      true))
                  {:seed (or (some-> (System/getenv "PROP_SEED") parse-long) 837)}))

(def missed (remove @reach (into [:reload-under-help :typed-under-push :goto-under-composer :crowd-under-composer :approval-first :nothing-to-pick
                                  :late-read :refused-read [:quiet-edit :archived :archived] [:quiet-edit :archived :live] [:quiet-edit :live :archived] :approval-shown :archived-shown :settled-at-once :design
                                  :transcript :transcript-from-nothing :transcript-under-push [:opened-by "RET" :varv] [:opened-by "T" :varv]
                                  :worker-fetch-late :worker-none :worker-told :worker-refused :worker-left-by-moving :worker-under-push
                                  [:worker-rollover true] [:worker-rollover false] [:worker-step "[ w"] [:worker-step "] w"] [:worker-step "g r"]
                                  [:opened-by "RET" :agy] [:page-key "RET"] [:page-key "O"] [:page-key "a"] :archive-dismisses-cards [:fork :agy true] [:fork :agy false] [:fork :varv true]
                                  :attached :attached-to-an-answer :attach-refused [:search :index] [:search :no-index]]
                                 (when-not standalone [[:pane-at-quit :utkik] [:pane-at-quit :varv]]))))

(def panes-broke
  (let [from-env (u/panes?)]
    (cond (not= from-env (not= "0" env-panes)) [:env env-panes from-env]
          (not (do (u/panes! true) (u/panes?))) [:panes!-true]
          (do (u/panes! false) (u/panes?)) [:panes!-false])))

(def quit-missed
  (when standalone
    (t/run-command "utkik-inbox")
    (settle!)
    (press! "q")
    (when-not (tern.core/quit?) [:q-did-not-quit (screen)])))

(if (and (:pass? result) (empty? missed) (nil? panes-broke) (nil? quit-missed))
  (do (println "utkik keys:" trials "runs pass" (pr-str @reach)) (System/exit 0))
  (do (println "FAIL utkik keys seed" (:seed result) "shrunk" (pr-str (get-in result [:shrunk :smallest]))
               "threw" (some-> result :shrunk :result-data :clojure.test.check.properties/error Throwable->map (select-keys [:cause :trace]) (update :trace #(vec (take 8 %))) pr-str)
               "reach missed" (pr-str missed) "panes" (pr-str panes-broke) "quit" (pr-str quit-missed)
               "replay: PROP_SEED=" (:seed result))
      (System/exit 1)))
