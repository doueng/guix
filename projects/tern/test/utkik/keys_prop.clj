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
;;   - TERN_UTKIK_PANES is read from the environment Tern runs in, not the one
;;     its heap image was built in, and (panes! ...) wins over it
;; Run it once in each environment (check.sh does); it makes its own data dir:
;;   d=$(mktemp -d); UTKIK_DATA_DIR=$d TERN_LEADER=/dev/null rel/tern --eval '(load-file "test/utkik/keys_prop.clj")'
;;   the same with TERN_UTKIK=inbox TERN_UTKIK_PANES=0
;; PROP_SEED replays a failure; TERN_PBT_SCALE multiplies the trials.
(require '[clojure.edn :as edn] '[clojure.java.io :as io] '[clojure.string :as str]
         '[clojure.test.check :as tc] '[clojure.test.check.generators :as gen] '[clojure.test.check.properties :as prop]
         '[tern.api :as t] '[tern.main] '[tern.default] '[tern.mod.org] '[tern.mod.utkik :as u] '[tern.pair :as pair] '[tern.utkik.client :as client])

(when (str/blank? (System/getenv "UTKIK_DATA_DIR"))
  (println "FAIL: set UTKIK_DATA_DIR to an empty directory, so this never talks to your utkik")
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
            word (gen/elements ["alpha" "beta" "gamma"])
            mark gen-mark]
    (vec (for [i (range n)]
           {:id (str "varv:T" i) :handle (str "T" i) :source :varv :status :working :unread false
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
    {:id (str "varv:Q" i) :handle (str "Q" i) :source :varv :status :working :unread false :bucket :quiet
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

(def views [u/list-buf u/thread-buf u/outline-buf u/compose-buf u/help-buf])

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
                                  :gv-without-a-read :late-read :approval-in-split :approval-in-outline]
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
               "reach missed" (pr-str missed) "panes" (pr-str panes-broke) "quit" (pr-str quit-missed)
               "replay: PROP_SEED=" (:seed result))
      (System/exit 1)))
