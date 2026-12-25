;; The Utkik inbox's keys in a real Tern, as a property over random runs of
;; them, against a loopback stand-in for `utkik serve` (the one-line EDN
;; protocol, the external transport seam). Promises, each checked at its step:
;;   - g? then q gives back the windows, buffers and cursor there were, also
;;     when the inbox reloads while the help shows
;;   - while the composer is typed in, a push from utkik changes neither the
;;     current window, the mode, the text nor the cursor, nor does a goto; what
;;     it brought shows once the composer closes
;;   - 1-9 only ever ask utkik to pick on a choice or draft card with options
;;   - in gv, moving and folding keys stay in the outline
;;   - gv reads the inbox again only to get whole threads for the outline
;;   - the split view's thread, and in gv each thread that decides or works,
;;     shows the details of its open cards as utkik has them now and the
;;     evidence of its approvals, though a :sections row has neither
;;   - q closes the views and the Kaj pane they opened (never another view's)
;;     and stops listening, and a read then under way brings nothing back;
;;     started as `utkik inbox` (TERN_UTKIK), q quits Tern
;;   - T shows an agy thread's transcript in the thread's place, with all of
;;     it that agy has written, stays at its end as it grows and through a
;;     push, and q gives the view back as it was
;;   - C asks utkik to fork an agy thread, and only that; a utkik that cannot
;;     says so and leaves the inbox as it was
;;   - C-c C-a puts files on what an agy thread is sent, only files that
;;     exist, by absolute path; what is sent names them in its text too
;;   - F also shows the agy conversations whose text holds the word, those
;;     utkik does not have included; f brings the inbox back, and with no
;;     index the search still finds utkik's own
;;   - TERN_UTKIK_PANES is read from the environment Tern runs in, not the one
;;     its heap image was built in, and (panes! ...) wins over it
;; Run it once in each environment (check.sh does); it makes its own data dir:
;;   d=$(mktemp -d); UTKIK_DATA_DIR=$d AGY_BRAIN_DIR=$d/brain AGY_SUMMARIES_DB=$d/summaries.db TERN_LEADER=/dev/null rel/tern --eval '(load-file "test/utkik/keys_prop.clj")'
;;   the same with TERN_UTKIK=inbox TERN_UTKIK_PANES=0
;; PROP_SEED replays a failure; TERN_PBT_SCALE multiplies the trials.
(require '[clojure.edn :as edn] '[clojure.java.io :as io] '[clojure.string :as str]
         '[clojure.test.check :as tc] '[clojure.test.check.generators :as gen] '[clojure.test.check.properties :as prop]
         '[tern.api :as t] '[tern.main] '[tern.default] '[tern.mod.org] '[tern.mod.utkik :as u] '[tern.pair :as pair] '[tern.utkik.client :as client])

(when (some #(str/blank? (System/getenv %)) ["UTKIK_DATA_DIR" "AGY_BRAIN_DIR" "AGY_SUMMARIES_DB"])
  (println "FAIL: set UTKIK_DATA_DIR, AGY_BRAIN_DIR and AGY_SUMMARIES_DB to paths in an empty directory, so this never talks to your utkik or reads your agy")
  (System/exit 1))

(tern.default/init!)
(t/modules! :org)
(u/bind-keys!)

(def env-panes (System/getenv "TERN_UTKIK_PANES"))
(def standalone (not (str/blank? (System/getenv "TERN_UTKIK"))))

;;; The stand-in: answers from @threads and logs each request. As in utkik,
;;; a :sections row lacks each card's :details and :evidence unless asked :full.

(def threads (atom []))
(def requests (atom []))

(def can-fork "Whether this utkik knows :fork-thread!." (atom true))

(def late
  "nil, or {:taken :go}, promises: the next :thread read takes its answer now
  and sends it once :go is delivered."
  (atom nil))

(defn row [t]
  (-> (dissoc t :messages)
      (update :cards (fn [cs] (mapv #(dissoc % :details :evidence) (filter #(= :open (:state %)) cs))))))

(defn answer [{:keys [command args]}]
  (swap! requests conj [command args])
  (case command
    :sections {:ok {:badge 1 :sections [{:bucket :active :threads (mapv (if (:full args) identity row) @threads)}]}}
    :thread (let [r {:ok (some #(when (= (:id args) (:id %)) %) @threads)}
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

;;; Driving Tern: its keys, and its main loop's posted work.

(def posted (java.util.concurrent.LinkedBlockingQueue.))
(add-watch t/inbox ::posted (fn [_ _ _ q] (when (seq q) (.offer posted true))))

(defn work!
  "Runs what is posted until PRED holds; false when nothing comes for 5 s."
  [pred]
  (loop []
    (let [q @t/inbox]
      (reset! t/inbox clojure.lang.PersistentQueue/EMPTY)
      (doseq [f q] (f))
      (cond (seq q) (recur)
            (pred) true
            (.poll posted 5000 java.util.concurrent.TimeUnit/MILLISECONDS) (recur)
            :else false))))

(defn asked [command] (count (filter #(= command (first %)) @requests)))

(defn idle?
  "Whether every request Tern sent was answered and drawn."
  []
  (and (= :idle @@#'u/refreshing) (not (:running @@#'u/loader)) (nil? (:wanted @@#'u/loader))))

(defn settle!
  "Until Tern is idle; with COMMAND, until it has also asked that since the
  first N requests and read the inbox after, as every owner action does."
  ([] (work! idle?))
  ([command n]
   (work! #(and (some #{:sections} (drop-while (complement #{command}) (map first (drop n @requests)))) (idle?)))))
(defn press!
  "Types S, with the hook Tern runs after a command, under its deadline."
  [s]
  (doseq [k (t/parse-keys s)] (tern.main/handle-key k))
  (t/run-hook :after-command))

(defn text-of [name] (when-let [w (u/window-of name)] (u/in-window w #(tern.core/text 0 (tern.core/buf-len)))))

(defn screen
  "What the person sees and where they are: each window's buffer, the current
  one and its cursor's line."
  []
  (let [name-of (into {} (map (juxt :handle :name)) (tern.core/buffers))]
    {:windows (mapv (comp name-of :buffer) (sort-by :index (tern.core/windows)))
     :current (:name (t/buffer))
     :line (first (tern.core/line-col))}))

(defn typing [] {:screen (screen) :mode (tern.core/mode) :cursor (tern.core/cursor) :text (tern.core/text 0 (tern.core/buf-len))})

(defn push!
  "utkik's threads are TS now, and it pushes that."
  [ts]
  (reset! threads ts)
  (u/refresh!)
  (settle!))

;;; Runs.

(def gen-card
  (gen/let [kind (gen/elements [:approval :choice :draft :triage]) n (gen/choose 0 3)
            state (gen/frequency [[5 (gen/return :open)] [1 (gen/return :resolved)]])]
    {:kind kind :state state :text "Q" :options (vec (for [i (range n)] (str "o" i)))}))

(def gen-mark (gen/choose 100000 999999))

(def gen-threads
  (gen/let [n (gen/choose 1 6)
            ;; Half the threads open with an approval above a card to pick on;
            ;; in one inbox of six no thread has a card to pick on.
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
            ;; One live thread at least, so the list always has a row.
            :bucket (if (zero? i) :active (buckets i))
            :title (str word " " i) :messages [] :updated-at "2026-12-21T12:00:00Z"
            :cards (vec (map-indexed (fn [j c]
                                        (let [m (str mark "-" i "-" j)]
                                          (cond-> (assoc c :short-id (str (inc j)) :details (str "details-" m))
                                            (= :approval (:kind c)) (assoc :evidence (str "/evidence-" m)))))
                                     (cards i)))}))))

(def gen-step
  (gen/one-of [(gen/tuple (gen/return :help) (gen/one-of [(gen/return nil) gen-threads]))
               (gen/tuple (gen/return :compose) gen-threads (gen/elements ["" "hello" "two words"]) (gen/elements ["C-c C-k" "C-c C-c" "C-n"]) gen/boolean
                          (gen/frequency [[3 (gen/return 0)] [1 (gen/return 4000)]]))
               (gen/tuple (gen/return :pick) (gen/elements ["1" "2" "9" "."]))
               (gen/tuple (gen/return :key) (gen/elements ["o" "j" "k" "n" "p" "TAB" "S-TAB"]))
               (gen/tuple (gen/return :view))
               (gen/tuple (gen/return :transcript) (gen/vector (gen/tuple gen-mark gen/boolean) 0 3) (gen/vector (gen/tuple gen-mark gen/boolean) 1 3) (gen/one-of [(gen/return nil) gen-threads]))
               (gen/tuple (gen/return :fork) gen/boolean)
               (gen/tuple (gen/return :attach) (gen/vector (gen/elements ["a.png" "b c.txt" "none.txt"]) 1 3))
               (gen/tuple (gen/return :search) (gen/elements [:index :index :no-index]))
               (gen/tuple (gen/return :late) gen-threads)
               (gen/tuple (gen/return :push) gen-threads)]))

;; Half the runs start with n, which in the outline is pressed before there is a list.
(def gen-steps
  (gen/let [n? gen/boolean steps (gen/vector gen-step 1 12)]
    (cond->> steps n? (into [[:key "n"]]))))

(defn crowd
  "N quiet threads: with four thousand a redraw outlasts a hook's deadline."
  [n]
  (for [i (range n)]
    {:id (str "varv:Q" i) :external-id (str "Q" i) :handle (str "Q" i) :source :varv :status :working :unread false :bucket :quiet
     :title (str "quiet " i) :messages [] :updated-at "2026-12-20T12:00:00Z" :cards []}))

(def reach (atom {}))
(defn saw! [k hit] (when hit (swap! reach update k (fnil inc 0))) true)

(defn open [t] (filter #(= :open (:state %)) (:cards t)))

(defn details-broke
  "nil when the view shows the card details and evidence it should, else what
  it shows and what it should."
  []
  (let [outline? (= :outline (:view @u/inbox))
        shows (if outline?
                (filter (comp #{:needs-decision :active} :bucket) @threads)
                (filter #(= (:selected @u/inbox) (:id %)) @threads))
        want (set (mapcat (juxt :details :evidence) (mapcat open shows)))
        want (disj want nil)
        live (set (mapcat (juxt :details :evidence) (mapcat open @threads)))
        lines (get @u/inbox (if outline? :outline-lines :thread-lines))
        got (set (re-seq #"(?:details|/evidence)-\d+-\d+-\d+" (str/join "\n" lines)))
        approval? (some #(= :approval (:kind %)) (mapcat open shows))]
    (saw! :approval-in-split (and approval? (not outline?)))
    (saw! :approval-in-outline (and approval? outline?))
    ;; The outline also shows quiet threads that are waiting or selected.
    (when-not (if outline? (and (every? got want) (every? live got)) (= want got)) [:details outline? {:want want :got got}])))

(defn pickable [t] (set (for [c (open t) :when (and (#{:choice :draft} (:kind c)) (seq (:options c)))] (:short-id c))))

;;; agy's files, in the directories the environment names.

(def brain (System/getenv "AGY_BRAIN_DIR"))
(def summaries (System/getenv "AGY_SUMMARIES_DB"))

(defn write-steps!
  "Appends [mark input?] ENTRIES to EXTERNAL-ID's transcript, as agy does."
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
  "An index where conversation T0 and one utkik does not have hold the word
  walrus; when utkik has no agy T0, only agy has that one too."
  []
  (io/delete-file summaries true)
  (t/sh "/" "sqlite3" "-init" "/dev/null" summaries
        (str "create table conversation_summaries (conversation_id text, title text, preview text, last_modified_time text, workspace_uris text);"
             "create virtual table conversations_fts using fts5(conversation_id unindexed, title, user_body);"
             "insert into conversation_summaries values ('elsewhere', 'only-agy-has-this', '', '2026-12-20 12:00:00+00:00', '[]');"
             "insert into conversations_fts values ('T0', '', 'a walrus'), ('elsewhere', '', 'walruses');")))

(defn typing-at-prompts!
  "Runs F with LINES typed at the prompts it opens, one each."
  [lines f]
  (let [ks (atom (mapcat #(concat (map str %) ["RET"]) lines))]
    ;; test-hygiene: ok, a prompt reads the terminal itself, and this Tern has none
    (with-redefs [tern.core/read-key (fn [_] (let [[k] (first (swap-vals! ks rest))] (first (t/parse-keys (if (= " " k) "SPC" (or k "ESC"))))))]
      (f))))

(defn said [] (second (tern.core/message-state)))

(defn step!
  "Runs one step; nil when its promise held, else what broke."
  [[op a b c goto crowded]]
  (case op
    ;; Drawn first: any redraw puts the list's cursor on the selected thread.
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
                 ;; `utkik goto` from another program lays the views out anew.
                 (when goto (u/goto! (:id (first a))))
                 (push! (into a (crowd crowded)))
                 (let [after (typing)
                       title (:title (first a))
                       n (count @requests)]
                   (press! c)
                   (cond (= "C-c C-k" c) nil
                         (seq b) (settle! command n)
                         ;; C-n sends no empty text; the box stays for more.
                         (= "C-n" c) (press! "C-c C-k"))
                   (settle!)
                   (saw! :typed-under-push (seq b))
                   (saw! :goto-under-composer goto)
                   (saw! :crowd-under-composer (pos? crowded))
                   (cond (not= u/compose-buf (get-in before [:screen :current])) [:no-composer before]
                         (not= before after) [:composer-disturbed before after]
                         (u/handle-of u/compose-buf) [:composer-stays]
                         (not-any? #(str/includes? (str (text-of %)) title) [u/list-buf u/outline-buf]) [:push-lost title]))))
    :pick (let [th (some #(when (= (:thread (u/here)) (:id %)) %) @threads)
                n (count @requests)]
            (press! a)
            (if (and (not= "." a) (seq (pickable th))) (settle! :pick! n) (settle!))
            (let [picks (for [[cmd args] (drop n @requests) :when (= :pick! cmd)] args)]
              (saw! :approval-first (and (= :approval (:kind (first (open th)))) (seq (pickable th))))
              (saw! :nothing-to-pick (and th (empty? (pickable th))))
              (cond (not-every? #(contains? (pickable th) (:card %)) picks) [:pick-refused th picks]
                    (and (not= "." a) (not= (if (seq (pickable th)) 1 0) (count picks))) [:picks th picks])))
    :key (let [outline? (u/current? u/outline-buf)]
           (saw! :next-without-a-list (and outline? (#{"n" "p"} a) (not (u/handle-of u/list-buf))
                                           (some #(= :needs-decision (:bucket %)) @threads)))
           (press! a)
           (settle!)
           (when (and outline? (not (u/current? u/outline-buf))) [:left-the-outline a (screen)]))
    :view (let [n (asked :sections)
                whole? (:full (second (last (filter #(= :sections (first %)) @requests))))]
            (press! "g v")
            (settle!)
            (let [outline? (u/current? u/outline-buf)
                  slim? (and outline? (not whole?))]
              (saw! :outline outline?)
              (saw! :gv-without-a-read (not slim?))
              (when (not= (asked :sections) (if slim? (inc n) n)) [:view-reads (- (asked :sections) n) slim?])))
    :transcript
    (when-let [th (some #(when (= (:thread (u/here)) (:id %)) %) @threads)]
      (let [before (do (u/redraw!) (settle!) (screen))
            file (io/file brain (:external-id th) ".system_generated/logs/transcript.jsonl")
            marks (fn [entries] (map #(str "said-" (first %)) entries))]
        (io/delete-file file true)
        (when (seq a) (write-steps! (:external-id th) a))
        (press! "T")
        (settle!)
        (if (not= :agy (:source th))
          (cond (u/handle-of u/transcript-buf) [:transcript-of (:source th)]
                (not= before (screen)) [:transcript-moved before (screen)])
          (let [first-text (str (text-of u/transcript-buf))
                here? (u/current? u/transcript-buf)]
            (write-steps! (:external-id th) b)
            (u/tail-transcript!)
            ;; The same threads, so q can be held to the very same screen.
            (when c (push! (mapv #(assoc %1 :status (if (= :working (:status %1)) :done :working)) @threads)))
            (let [text (str (text-of u/transcript-buf))
                  at-end? (= (first (tern.core/line-col)) (dec (tern.core/line-count)))]
              (press! "q")
              (settle!)
              (saw! :transcript (seq a))
              (saw! :transcript-from-nothing (empty? a))
              (saw! :transcript-under-push c)
              (cond (not here?) [:no-transcript (screen)]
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
                  (not (str/starts-with? text "see")) [:attach-text text]
                  (not= (set want) (set (filter #(str/includes? text %) paths))) [:attach-unnamed want text])))))
    :search
    (do (if (= :index a) (index!) (io/delete-file summaries true))
        (typing-at-prompts! ["walrus"] #(press! "F"))
        (settle!)
        (let [shown (set (map :id (tern.utkik.view/rows (u/shown-data))))
              want (if (= :index a) #{"agy:elsewhere" "agy:T0"} #{})
              text (str (text-of u/list-buf) (text-of u/outline-buf))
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
    ;; The selected thread's read is answered from before a push and comes after it.
    :late (when (= :split (:view @u/inbox))
            (let [{:keys [taken go] :as l} {:taken (promise) :go (promise)}]
              (reset! late l)
              (u/select! (:selected @u/inbox))
              (let [took? (deref taken 5000 false)]
                (reset! threads a)
                (u/refresh!)
                (let [reloaded? (work! #(= :idle @@#'u/refreshing))]
                  (deliver go true)
                  (settle!)
                  (saw! :late-read (and took? reloaded?))
                  (when-not (and took? reloaded?) [:late-read-stuck took? reloaded?])))))
    :push (do (push! a) nil)))

(def views [u/list-buf u/thread-buf u/outline-buf u/compose-buf u/help-buf u/transcript-buf])

(defn quit-broke
  "q in the inbox of an editing Tern, with a read under way when READING and
  a Kaj pane that view OWNER opened (nil: none): nil, or what it left behind."
  [reading owner]
  (when reading (u/refresh!))
  (reset! pair/state (when owner {:owner owner :rows 11 :focused 0 :backend :kaj}))
  (press! "q")
  (settle!)
  (u/sync-pane!)
  (saw! [:pane-at-quit owner] owner)
  (cond (not= (when (= :varv owner) :varv) (:owner @pair/state)) [:pane owner (:owner @pair/state)]
        (some u/handle-of views) [:views-stay (filter u/handle-of views)]
        @u/listener [:still-listening]
        (tern.core/quit?) [:quit-the-editor]))

(defn run-broke [view start steps reading owner]
  (reset! pair/state nil)
  (reset! threads start)
  (swap! u/inbox assoc :view view)
  (t/run-command "utkik-inbox")
  (settle!)
  (or (details-broke)
      (some #(or (step! %) (details-broke)) steps)
      (when-not standalone (quit-broke reading owner))))

(def trials (* 60 (max 1 (or (some-> (System/getenv "TERN_PBT_SCALE") parse-long) 1))))

(def result
  (tc/quick-check trials
                  (prop/for-all [view (gen/elements [:split :outline]) start gen-threads steps gen-steps reading gen/boolean
                                 owner (gen/elements [nil :utkik :varv])]
                    (if-let [broke (run-broke view start steps reading owner)]
                      (do (println "broke" (pr-str broke)) false)
                      true))
                  {:seed (or (some-> (System/getenv "PROP_SEED") parse-long) 837)}))

(def missed (remove @reach (into [:reload-under-help :typed-under-push :goto-under-composer :crowd-under-composer :approval-first :nothing-to-pick :outline
                                  :gv-without-a-read :late-read :approval-in-split :approval-in-outline
                                  :transcript :transcript-from-nothing :transcript-under-push [:fork :agy true] [:fork :agy false] [:fork :varv true]
                                  :attached :attached-to-an-answer :attach-refused [:search :index] [:search :no-index]]
                                 (when-not standalone [:next-without-a-list [:pane-at-quit :utkik] [:pane-at-quit :varv]]))))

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
